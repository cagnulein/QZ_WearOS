package org.cagnulen.qdomyoszwift

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/**
 * Phone QZ sends /qz/hr/start when a workout starts, /qz/hr/wake every minute while it goes on
 * and /qz/hr/sleep when it ends. Play Services delivers these even while the watch
 * app is in the background.
 */
class PhoneCommandListener : WearableListenerService() {

    override fun onMessageReceived(event: MessageEvent) {
        val action = when (event.path) {
            "/qz/hr/start" -> HeartRateService.ACTION_START
            "/qz/hr/wake" -> HeartRateService.ACTION_WAKE
            "/qz/hr/sleep" -> HeartRateService.ACTION_SLEEP
            else -> return
        }
        Log.d(TAG, "phone says ${event.path}")
        // Check before forwarding to a service that may still be shutting down.
        if (action == HeartRateService.ACTION_WAKE && HeartRateService.stoppedByHand(this)) {
            Log.d(TAG, "stopped on the watch, keep-alive ignored")
            return
        }
        if (HeartRateService.command(action)) return
        if (action == HeartRateService.ACTION_SLEEP) return

        // Service not running (asleep, watch rebooted, or STOP pressed on the watch): try to
        // start it. Android may refuse a foreground start from the background; then QZ has to
        // be opened on the watch once.
        HeartRateService.startFromPhone(this, action)
    }

    companion object {
        private const val TAG = "PhoneCommandListener"
    }
}
