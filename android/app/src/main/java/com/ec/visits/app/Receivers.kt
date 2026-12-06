package com.ec.visits.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.ec.visits.app.core.AppHealthKind
import com.ec.visits.engine.Activity
import com.ec.visits.engine.ActivityUpdate
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

/** BOOT_COMPLETED / MY_PACKAGE_REPLACED: the only exported receiver. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        Background.run {
            try {
                val store = SecureStore.get(app)
                if (store.isEnrolled && !TrackingSwitch.enabled(app)) {
                    // Switched off by the manager: no events; finish uploading and keep checking config.
                    store.serviceRunning = false
                    Alarms.scheduleConfigCheck(app, System.currentTimeMillis() + TrackingSwitch.CONFIG_CHECK_INTERVAL_MS)
                    SyncManager.init(app)
                    SyncManager.requestSync(false)
                } else if (store.isEnrolled) {
                    // A boot or update is reported as BOOT, not as an unclean SERVICE_RESTARTED.
                    store.serviceRunning = false
                    val detail = if (action == Intent.ACTION_BOOT_COMPLETED) "device boot" else "app updated"
                    AppEvents.health(app, AppHealthKind.BOOT, detail)
                    HealthMonitor.check(app)
                    Heartbeat.ensureScheduled(app)
                    ServiceStarter.startIfAppropriate(app, "boot")
                    SyncManager.init(app)
                    SyncManager.requestSync(false)
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** Receives Activity Recognition transition results (PendingIntent from this app; not exported). */
class ActivityTransitionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.ec.visits.action.ACTIVITY_TRANSITION"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!ActivityTransitionResult.hasResult(intent)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        // Boot-relative times are passed through; the service converts them on its single timebase.
        val updates = ArrayList<TrackingService.RawActivity>()
        for (ev in result.transitionEvents) {
            if (ev.transitionType != ActivityTransition.ACTIVITY_TRANSITION_ENTER) continue
            updates.add(TrackingService.RawActivity(ev.elapsedRealTimeNanos, map(ev.activityType)))
        }
        if (updates.isNotEmpty()) TrackingService.deliverActivityTransitions(updates)
    }

    private fun map(type: Int): Activity = when (type) {
        DetectedActivity.IN_VEHICLE -> Activity.IN_VEHICLE
        DetectedActivity.ON_FOOT, DetectedActivity.WALKING, DetectedActivity.RUNNING -> Activity.ON_FOOT
        DetectedActivity.STILL -> Activity.STILL
        else -> Activity.UNKNOWN
    }
}
