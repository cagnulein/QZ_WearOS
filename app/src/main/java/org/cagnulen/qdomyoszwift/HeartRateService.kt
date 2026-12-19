package org.cagnulen.qdomyoszwift

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable


class HeartRateService : Service(), SensorEventListener {

    companion object {
        private const val CHANNEL_ID = "HeartRateServiceChannel"
        private const val NOTIFICATION_ID = 1

        @JvmStatic
        var heartrate: Int = 0

        // Awake = sensor on, wake lock held, heart rate sent every second.
        // Asleep = the service closes, so no notification or watch-face icon is left behind;
        // PhoneCommandListener starts it again on the phone's next message.
        // ACTION_START: a workout started on the phone; ACTION_WAKE: keep-alive while it goes on
        const val ACTION_START = "org.cagnulen.qdomyoszwift.HR_START"
        const val ACTION_WAKE = "org.cagnulen.qdomyoszwift.HR_WAKE"
        const val ACTION_SLEEP = "org.cagnulen.qdomyoszwift.HR_SLEEP"

        // STOP pressed on the watch: the phone's keep-alive wakes must not start the service again,
        // only the start of the next workout does. Kept on disk because STOP ends the service.
        private const val PREFS = "qz_heart_rate"
        private const val KEY_STOPPED_BY_HAND = "stopped_by_hand"

        @JvmStatic
        fun setStoppedByHand(context: Context, stopped: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_STOPPED_BY_HAND, stopped).apply()
        }

        @JvmStatic
        fun stoppedByHand(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_STOPPED_BY_HAND, false)

        /** True while the service has the sensor on and sends heart rate. */
        @JvmStatic
        val isAwake: Boolean
            get() = instance?.awake == true

        // How long one wake from the phone lasts. Phone QZ repeats it every minute
        // while you walk, so if the phone goes quiet the watch falls asleep by itself.
        private const val PHONE_WAKE_MS = 3 * 60 * 1000L
        // Opening QZ on the watch by hand keeps it awake this long.
        private const val MANUAL_WAKE_MS = 5 * 60 * 1000L

        @Volatile
        private var instance: HeartRateService? = null

        // Wear OS capability that phone QZ declares when it sends /qz/hr/wake and /qz/hr/sleep
        // (res/values/wear.xml of the phone app). Checked at run time, so an older phone app,
        // or one downgraded after using the new protocol, puts the watch back in legacy mode:
        // awake from the moment the service starts, with no sleep of its own, as before. The
        // phone and watch apps are released independently.
        const val PHONE_CAPABILITY = "qz_hr_wake_sleep"
        private const val START_RESTART = "restart"
        private const val START_MANUAL = "manual"

        /** Called from PhoneCommandListener. Returns false if the service is not running or closing. */
        @JvmStatic
        fun command(action: String): Boolean {
            val svc = instance ?: return false
            return svc.queue(action)
        }

        /** Starts the service for a message from the phone. Android may refuse it. */
        @JvmStatic
        fun startFromPhone(context: Context, action: String) {
            try {
                val intent = Intent(context, HeartRateService::class.java).setAction(action)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
                Log.d("HeartRateService", "started for $action")
            } catch (e: Exception) {
                Log.w("HeartRateService", "could not start from the background", e)
            }
        }

        @JvmStatic
        fun sendHeartRateToPhone(context: Context) {
            val dataClient: DataClient = Wearable.getDataClient(context)

            val putDataMapRequest = PutDataMapRequest.create("/qz")
            putDataMapRequest.dataMap.putInt("heart_rate", heartrate)

            // asynchronous: nothing waits on the task, so a slow data layer can't pile up threads
            val task: Task<DataItem> = dataClient.putDataItem(putDataMapRequest.asPutDataRequest())
            task.addOnSuccessListener { dataItem ->
                Log.d("sendHeartRateToPhone", "Sending heart rate was successful: $dataItem")
            }
            task.addOnFailureListener { e ->
                Log.w("sendHeartRateToPhone", "Sending heart rate failed", e)
            }
        }
    }

    private var sensorManager: SensorManager? = null
    private var heartRateSensor: Sensor? = null

    private lateinit var wakeLock: PowerManager.WakeLock
    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var awake = false
    // set first thing in onDestroy: callbacks still queued (capability answers, phone messages)
    // must not turn the sensor or the wake lock back on
    @Volatile
    private var destroyed = false
    // asleep and waiting for the system to end the service; a new start revives it
    @Volatile
    private var closing = false
    // phone messages posted to the main thread and not handled yet. Also the lock that keeps
    // queue() from accepting a message once the service is closing or destroyed
    private val queued = java.util.ArrayDeque<String>()
    private var lastStartId = 0
    private var awakeUntil = 0L
    // null until the first capability check answers; true = a phone app that wakes the watch
    private var phoneDrives: Boolean? = null
    // what started the service, applied once phoneDrives is known
    private var pendingStart: String? = null
    // The listener reports only phones in range: a phone out of Bluetooth range is not a
    // downgraded app, so look again at every paired phone (FILTER_ALL) before switching modes
    private val capabilityListener = CapabilityClient.OnCapabilityChangedListener { _ ->
        handler.post { if (!destroyed) checkPhoneCapability("capability changed") }
    }

    // Runnable that sends heart rate every 1 second while awake
    private val sendHeartRateRunnable = object : Runnable {
        override fun run() {
            if (destroyed || !awake) return
            if (System.currentTimeMillis() > awakeUntil) {
                Log.d("HeartRateService", "No wake from the phone in time, going to sleep")
                goToSleep()
                return
            }
            sendHeartRateToPhone(this@HeartRateService)
            handler.postDelayed(this, 1000) // Schedule next update in 1 second
        }
    }

    /**
     * Hands a phone message to the main thread. False once the service is closing or destroyed:
     * the caller then starts it again. Called from the listener's thread.
     */
    internal fun queue(action: String): Boolean = synchronized(queued) {
        if (closing || destroyed) return false
        queued.add(action)
        handler.post {
            synchronized(queued) { queued.poll() }
            handle(action)
        }
        true
    }

    /** What the phone still wants from messages the destroy overtook; null = nothing. */
    private fun unhandledStart(): String? {
        val left = synchronized(queued) { queued.toList().also { queued.clear() } }
        val afterSleep = left.drop(left.lastIndexOf(ACTION_SLEEP) + 1)
        return when {
            ACTION_START in afterSleep -> ACTION_START
            ACTION_WAKE in afterSleep && !stoppedByHand(this) -> ACTION_WAKE
            else -> null
        }
    }

    private fun handle(action: String) {
        if (destroyed) return
        // Recheck on the main thread: STOP may have happened after the listener queued this.
        if (action == ACTION_WAKE && stoppedByHand(this)) return
        if (closing) {
            // queued just before the service closed: it needs a foreground start again
            if (action != ACTION_SLEEP) startFromPhone(this, action)
            return
        }
        if (action == ACTION_START) setStoppedByHand(this, false)
        // a message from the phone means its app speaks the protocol
        setPhoneDrives(true, "message from the phone")
        when (action) {
            ACTION_SLEEP -> goToSleep()
            else -> wakeUp(PHONE_WAKE_MS)
        }
    }

    private fun applyStart(reason: String) {
        if (destroyed) return
        val drives = phoneDrives == true
        when (reason) {
            ACTION_SLEEP -> goToSleep()
            ACTION_WAKE -> if (!stoppedByHand(this)) wakeUp(PHONE_WAKE_MS) else Unit
            ACTION_START -> wakeUp(PHONE_WAKE_MS)
            // restarted by the system after a kill (null intent): close until the phone asks,
            // or awake as before with an older phone app
            START_RESTART -> if (drives) goToSleep() else wakeUpForever()
            // opened by hand
            else -> if (drives) wakeUp(MANUAL_WAKE_MS) else wakeUpForever()
        }
    }

    // Legacy mode: awake until the service is stopped, as before
    private fun wakeUpForever() {
        awakeUntil = Long.MAX_VALUE
        startSensing()
    }

    private fun setPhoneDrives(drives: Boolean, why: String) {
        if (destroyed) return
        val before = phoneDrives
        phoneDrives = drives
        if (before == drives) return
        Log.d("HeartRateService", "phone app wakes the watch: $drives ($why)")
        if (before == null) {
            pendingStart?.let { applyStart(it) }
            pendingStart = null
            return
        }
        if (drives) {
            // legacy -> phone mode: the endless legacy deadline must not carry over
            if (awake && awakeUntil > System.currentTimeMillis() + MANUAL_WAKE_MS)
                awakeUntil = System.currentTimeMillis() + PHONE_WAKE_MS
        } else if (awake) {
            // phone app downgraded: back to legacy, awake until stopped, as before
            awakeUntil = Long.MAX_VALUE
        }
    }

    private fun checkPhoneCapability(why: String = "capability check") {
        Wearable.getCapabilityClient(this)
            .getCapability(PHONE_CAPABILITY, CapabilityClient.FILTER_ALL)
            .addOnSuccessListener { info: CapabilityInfo ->
                setPhoneDrives(info.nodes.isNotEmpty(), why)
            }
            .addOnFailureListener { e ->
                Log.w("HeartRateService", "capability check failed, legacy mode", e)
                setPhoneDrives(false, "capability check failed")
            }
    }

    private fun wakeUp(forMs: Long) {
        val now = System.currentTimeMillis()
        // in phone mode a deadline far beyond any wake (left from legacy mode) is dropped
        val current = if (awakeUntil > now + MANUAL_WAKE_MS) 0L else awakeUntil
        awakeUntil = maxOf(current, now + forMs)
        startSensing()
    }

    private fun startSensing() {
        if (destroyed || awake) return
        awake = true
        if (!wakeLock.isHeld) wakeLock.acquire()
        val manager = sensorManager
            ?: (getSystemService(SENSOR_SERVICE) as SensorManager).also { sensorManager = it }
        // null if BODY_SENSORS is missing or there is no sensor; the service stays up anyway
        val sensor = manager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        heartRateSensor = sensor
        if (sensor == null) {
            Log.w("HeartRateService", "Heart rate sensor unavailable (permission denied or no sensor)")
        } else {
            val success = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            Log.d("HeartRateService", "sensor registered: $success")
        }
        handler.removeCallbacks(sendHeartRateRunnable)
        handler.post(sendHeartRateRunnable)
        updateNotification()
        Log.d("HeartRateService", "Awake")
    }

    private fun goToSleep() {
        awakeUntil = 0L
        if (!awake) {
            closeIfPhoneDrives()
            return
        }
        awake = false
        handler.removeCallbacks(sendHeartRateRunnable)
        sensorManager?.unregisterListener(this)
        heartrate = 0
        // tell the phone the reading is gone, so it does not keep a stale number
        sendHeartRateToPhone(this@HeartRateService)
        if (wakeLock.isHeld) wakeLock.release()
        Log.d("HeartRateService", "Asleep")
        closeIfPhoneDrives()
    }

    // Only a phone app that wakes the watch can bring the service back, so with an older one
    // (or one not known yet) it stays.
    private fun closeIfPhoneDrives() {
        if (phoneDrives != true) {
            updateNotification()
            return
        }
        if (closing) return
        synchronized(queued) { closing = true }
        // messages from now on start the service again instead of reaching this one
        if (instance === this) instance = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // with the id, a start that is already on its way keeps the service alive
        stopSelf(lastStartId)
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, createNotification())
        } catch (e: Exception) {
            Log.e("HeartRateService", "notification update failed", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        // Acquire wake lock to keep CPU running even when screen is off
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "QZ:HeartRateMonitoring"
        )
        wakeLock.setReferenceCounted(false)
        instance = this
        Wearable.getCapabilityClient(this).addListener(capabilityListener, PHONE_CAPABILITY)
        checkPhoneCapability()
    }

    override fun onDestroy() {
        synchronized(queued) { destroyed = true }
        super.onDestroy()
        if (instance === this) instance = null
        awake = false
        Wearable.getCapabilityClient(this).removeListener(capabilityListener)

        // Stop periodic heart rate updates and drop anything still queued
        handler.removeCallbacksAndMessages(null)

        // Release wake lock
        if (wakeLock.isHeld) {
            wakeLock.release()
            Log.d("HeartRateService", "Wake lock released")
        }

        sensorManager?.unregisterListener(this)

        // a start that was still queued behind this destroy would be lost: start again for it
        unhandledStart()?.let { startFromPhone(applicationContext, it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        closing = false
        instance = this
        startForegroundCompat()

        val reason = when {
            intent == null -> START_RESTART
            intent.action == ACTION_SLEEP || intent.action == ACTION_WAKE ||
                intent.action == ACTION_START -> intent.action!!
            else -> START_MANUAL
        }
        // A WAKE may have been queued as a service start just before manual STOP.
        if (reason == ACTION_WAKE && stoppedByHand(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // opened by hand or a new workout: a STOP pressed earlier no longer applies
        if (reason == START_MANUAL || reason == ACTION_START) setStoppedByHand(this, false)
        if (reason != START_MANUAL && reason != START_RESTART) setPhoneDrives(true, "started by the phone")
        if (phoneDrives == null) {
            // the capability check started in onCreate answers in a moment
            pendingStart = reason
            updateNotification()
        } else {
            applyStart(reason)
        }

        return START_STICKY
    }

    /**
     * Su Android 14+ il tipo "connectedDevice" richiede BLUETOOTH_CONNECT concesso a runtime e
     * "health" richiede BODY_SENSORS/ACTIVITY_RECOGNITION: se l'utente li nega, startForeground
     * con quel tipo lancia SecurityException. Scegliamo il tipo in base a cio' che abbiamo
     * davvero, con un ultimo fallback senza tipo, cosi' l'Ongoing Activity viene pubblicata
     * comunque invece di far crashare la app.
     */
    private fun startForegroundCompat() {
        val notification = createNotification()
        val type = when {
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT) ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            hasPermission(Manifest.permission.BODY_SENSORS) ||
                hasPermission(Manifest.permission.ACTIVITY_RECOGNITION) ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
            else -> null
        }
        if (type != null) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
                Log.d("HeartRateService", "startForeground with type=$type")
                return
            } catch (e: Exception) {
                Log.e("HeartRateService", "startForeground failed with type=$type", e)
            }
        }
        try {
            startForeground(NOTIFICATION_ID, notification)
            Log.d("HeartRateService", "startForeground without explicit type")
        } catch (e: Exception) {
            Log.e("HeartRateService", "startForeground failed", e)
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Heart Rate Service"
            val descriptionText = "Monitoring heart rate"
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager: NotificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        val text = if (awake) "Sending heart rate to QZ" else "Asleep until QZ on the phone starts a walk"
        val notificationBuilder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("QZ heart rate")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setSmallIcon(R.drawable.ic_run)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)

        // This is the service that's actually running for the whole duration of a workout
        // (started as soon as the app opens, see MainActivity.onAllPermissionsGranted), unlike
        // ExerciseService which the exercise-tracking UI never calls into. Registering the
        // Ongoing Activity here is what makes the watch face indicator / recent-apps chip show
        // up during real usage.
        val ongoingActivity = OngoingActivity.Builder(applicationContext, NOTIFICATION_ID, notificationBuilder)
            .setStaticIcon(R.drawable.ic_run)
            .setTouchIntent(pendingIntent)
            .setStatus(Status.Builder().addTemplate(text).build())
            .build()
        ongoingActivity.apply(applicationContext)

        return notificationBuilder.build()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        Log.d("HeartRateService", "onSensorChanged")
        Log.d("HeartRateService", "Sensor type: ${event?.sensor?.type}")
        if (event?.sensor?.type == Sensor.TYPE_HEART_RATE) {
            heartrate = event.values[0].toInt()
            Log.d("HeartRateService", "Heart rate: $heartrate")
        }
    }

    override fun onAccuracyChanged(p0: Sensor?, p1: Int) {

    }
}
