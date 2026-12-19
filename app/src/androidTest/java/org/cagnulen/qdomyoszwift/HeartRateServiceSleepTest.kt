package org.cagnulen.qdomyoszwift

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Asleep, HeartRateService closes (no notification left on the watch) and the phone's next
 * message opens it again. With an older phone app it stays, because nothing would reopen it.
 */
@RunWith(AndroidJUnit4::class)
class HeartRateServiceSleepTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.BODY_SENSORS,
        Manifest.permission.ACTIVITY_RECOGNITION,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS
    )

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() {
        context.stopService(Intent(context, HeartRateService::class.java))
        waitFor { !running() }
    }

    @Suppress("DEPRECATION")
    private fun running(): Boolean =
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
            .getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == HeartRateService::class.java.name }

    private fun waitFor(condition: () -> Boolean): Boolean {
        repeat(50) {
            if (condition()) return true
            Thread.sleep(100)
        }
        return condition()
    }

    private fun start(action: String) {
        context.startForegroundService(
            Intent(context, HeartRateService::class.java).setAction(action)
        )
        assertTrue("service did not wake for $action", waitFor { HeartRateService.isAwake })
        // let the capability check answer, then say which kind of phone app this is
        Thread.sleep(1500)
    }

    private fun setPhoneDrives(drives: Boolean) {
        val companion = HeartRateService::class.java.getDeclaredField("instance")
        companion.isAccessible = true
        val service = companion.get(null) as HeartRateService
        val method = HeartRateService::class.java.getDeclaredMethod(
            "setPhoneDrives", Boolean::class.javaPrimitiveType, String::class.java
        )
        method.isAccessible = true
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            method.invoke(service, drives, "test")
        }
    }

    private fun goToSleep() {
        val field = HeartRateService::class.java.getDeclaredField("instance")
        field.isAccessible = true
        val service = field.get(null) as HeartRateService
        val method = HeartRateService::class.java.getDeclaredMethod("goToSleep")
        method.isAccessible = true
        InstrumentationRegistry.getInstrumentation().runOnMainSync { method.invoke(service) }
    }

    @Test
    fun asleep_closesTheService_andTheNextStartReopensIt() {
        start(HeartRateService.ACTION_START)
        HeartRateService.command(HeartRateService.ACTION_SLEEP)
        assertTrue("service still running while asleep", waitFor { !running() })

        start(HeartRateService.ACTION_START)
        assertTrue(running())
    }

    @Test
    fun startRightAfterSleep_isNotLost() {
        repeat(10) {
            start(HeartRateService.ACTION_START)
            HeartRateService.command(HeartRateService.ACTION_SLEEP)
            if (!HeartRateService.command(HeartRateService.ACTION_START))
                context.startForegroundService(
                    Intent(context, HeartRateService::class.java).setAction(HeartRateService.ACTION_START)
                )
            Thread.sleep(500)
            assertTrue("start lost in round $it", waitFor { HeartRateService.isAwake && running() })
        }
    }

    private fun service(): HeartRateService {
        val field = HeartRateService::class.java.getDeclaredField("instance")
        field.isAccessible = true
        return field.get(null) as HeartRateService
    }

    private fun onMain(block: () -> Unit) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    @Test
    fun startQueuedBehindTheDestroy_isNotLost() {
        start(HeartRateService.ACTION_START)
        var taken = false
        onMain {
            context.stopService(Intent(context, HeartRateService::class.java))
            // the main thread is busy here, so the system's destroy waits in its queue
            Thread.sleep(1000)
            // the service still looks alive: the command lands behind the destroy
            taken = HeartRateService.command(HeartRateService.ACTION_START)
        }
        assertTrue("the command did not reach the closing service", taken)
        Thread.sleep(1500)
        assertTrue("start lost", waitFor { HeartRateService.isAwake && running() })
    }

    @Test
    fun startFromAThreadThatStillHoldsTheClosedService_isNotLost() {
        start(HeartRateService.ACTION_START)
        // command() on the listener's thread: it has picked up the service ...
        val held = service()
        HeartRateService.command(HeartRateService.ACTION_SLEEP)
        assertTrue(waitFor { !running() })
        // the system drops its record first, onDestroy follows
        Thread.sleep(1000)
        // ... and delivers only after the service has closed
        if (!held.queue(HeartRateService.ACTION_START))
            context.startForegroundService(
                Intent(context, HeartRateService::class.java).setAction(HeartRateService.ACTION_START)
            )
        Thread.sleep(1500)
        assertTrue("start lost", waitFor { HeartRateService.isAwake && running() })
    }

    @Test
    fun keepAliveQueuedBehindAStopOnTheWatch_doesNotReopenIt() {
        start(HeartRateService.ACTION_START)
        onMain {
            HeartRateService.setStoppedByHand(context, true)
            context.stopService(Intent(context, HeartRateService::class.java))
            Thread.sleep(1000)
            HeartRateService.command(HeartRateService.ACTION_WAKE)
        }
        Thread.sleep(2000)
        assertFalse("STOP on the watch was undone", running())
    }

    @Test
    fun asleepWithAnOlderPhoneApp_keepsTheService() {
        start(HeartRateService.ACTION_START)
        setPhoneDrives(false)
        goToSleep()
        Thread.sleep(2000)
        assertTrue("service closed with nothing to reopen it", running())
        assertFalse(HeartRateService.isAwake)
    }
}
