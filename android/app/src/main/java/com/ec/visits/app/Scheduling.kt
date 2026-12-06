package com.ec.visits.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.ec.visits.app.core.AppConfig
import com.ec.visits.app.core.AppHealthKind
import com.ec.visits.app.core.TrackDecision
import com.ec.visits.app.core.TrackingPolicy
import java.time.ZoneId

/**
 * Window-start and heartbeat alarms are exact (setExactAndAllowWhileIdle): an inexact alarm can
 * fire long after 07:00 and does not let the app start its foreground service from the background.
 * USE_EXACT_ALARM (13+) / SCHEDULE_EXACT_ALARM (12L and below) are declared; when exact alarms are
 * not allowed the inexact call is used and the status screen says so.
 */
object Alarms {
    const val ACTION_WINDOW_START = "com.ec.visits.action.WINDOW_START"
    const val ACTION_HEARTBEAT = "com.ec.visits.action.HEARTBEAT"
    const val ACTION_SYNC_RETRY = "com.ec.visits.action.SYNC_RETRY"
    private const val RC_WINDOW = 11
    private const val RC_HEARTBEAT = 12
    private const val RC_SYNC_RETRY = 13

    private fun pending(ctx: Context, action: String, requestCode: Int): PendingIntent {
        val i = Intent(ctx, AlarmReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            ctx, requestCode, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** True when the platform lets this app set exact alarms. */
    fun canUseExact(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return try {
            am.canScheduleExactAlarms()
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun set(ctx: Context, atMs: Long, pi: PendingIntent, exact: Boolean) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val store = SecureStore.get(ctx)
        if (exact && canUseExact(ctx)) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
                if (store.exactAlarmsDenied) store.exactAlarmsDenied = false
                return
            } catch (e: SecurityException) {
                L.w("exact alarm refused; using inexact", e)
            } catch (e: RuntimeException) {
                L.w("exact alarm failed; using inexact", e)
            }
        }
        if (exact && !store.exactAlarmsDenied) store.exactAlarmsDenied = true
        try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        } catch (e: RuntimeException) {
            L.w("alarm not set", e)
        }
    }

    fun scheduleWindowStart(ctx: Context, atMs: Long) {
        set(ctx, atMs, pending(ctx, ACTION_WINDOW_START, RC_WINDOW), true)
    }

    fun scheduleNextWindowStart(ctx: Context, cfg: AppConfig) {
        val next = cfg.window.nextStartMs(System.currentTimeMillis(), ZoneId.systemDefault()) ?: return
        scheduleWindowStart(ctx, next)
    }

    fun scheduleHeartbeat(ctx: Context, atMs: Long) {
        set(ctx, atMs, pending(ctx, ACTION_HEARTBEAT, RC_HEARTBEAT), true)
    }

    /** One-shot upload retry after a failed end-of-day sync (inexact is fine here). */
    fun scheduleSyncRetry(ctx: Context, atMs: Long) {
        set(ctx, atMs, pending(ctx, ACTION_SYNC_RETRY, RC_SYNC_RETRY), false)
    }

    /** While tracking is switched off: re-check the server config (inexact, every 6 h). */
    fun scheduleConfigCheck(ctx: Context, atMs: Long) {
        set(ctx, atMs, pending(ctx, ACTION_CONFIG_CHECK, RC_CONFIG_CHECK), false)
    }

    fun cancelConfigCheck(ctx: Context) {
        cancel(ctx, ACTION_CONFIG_CHECK, RC_CONFIG_CHECK)
    }

    fun cancelHeartbeat(ctx: Context) {
        cancel(ctx, ACTION_HEARTBEAT, RC_HEARTBEAT)
    }

    /** Window start + heartbeat (tracking switched off by the manager). Upload retries are kept. */
    fun cancelTrackingAlarms(ctx: Context) {
        cancel(ctx, ACTION_WINDOW_START, RC_WINDOW)
        cancel(ctx, ACTION_HEARTBEAT, RC_HEARTBEAT)
    }

    private fun cancel(ctx: Context, action: String, requestCode: Int) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            am.cancel(pending(ctx, action, requestCode))
        } catch (e: RuntimeException) {
            L.w("alarm not cancelled", e)
        }
    }

    const val ACTION_CONFIG_CHECK = "com.ec.visits.action.CONFIG_CHECK"
    private const val RC_CONFIG_CHECK = 14
}

/** Server `tracking_enabled` (manager not tracked, or tracking switched off for this rep). */
object TrackingSwitch {
    const val CONFIG_CHECK_INTERVAL_MS = 6L * 3_600_000L

    fun enabled(ctx: Context): Boolean = ConfigStore.load(ctx).trackingEnabled

    /**
     * Aligns alarms with [cfg]. Off: cancel window/heartbeat alarms and re-check config every 6 h
     * (the running service stops itself on its next evaluation; the outbox keeps uploading until
     * empty). On: restore the alarms; if it was off before, try to start tracking.
     */
    fun apply(ctx: Context, cfg: AppConfig, wasEnabled: Boolean) {
        val app = ctx.applicationContext
        if (!cfg.trackingEnabled) {
            Alarms.cancelTrackingAlarms(app)
            Alarms.scheduleConfigCheck(app, System.currentTimeMillis() + CONFIG_CHECK_INTERVAL_MS)
            // N10: a visit left open in the stored engine state is closed as a tracking gap
            // (a running service does this itself on its next evaluation).
            try {
                TrackingService.closeOpenVisitWhileStopped(app)
            } catch (e: RuntimeException) {
                L.w("closing the open visit failed", e)
            }
        } else {
            Alarms.cancelConfigCheck(app)
            Alarms.scheduleNextWindowStart(app, cfg)
            Heartbeat.ensureScheduled(app)
            if (!wasEnabled) ServiceStarter.startIfAppropriate(app, "tracking_switched_on")
        }
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val action = intent.action
        val pending = goAsync()
        Background.run {
            try {
                when (action) {
                    Alarms.ACTION_WINDOW_START -> {
                        ServiceStarter.startIfAppropriate(app, "window_start")
                        Heartbeat.ensureScheduled(app)
                    }
                    Alarms.ACTION_HEARTBEAT -> Heartbeat.onAlarm(app)
                    Alarms.ACTION_SYNC_RETRY -> {
                        SyncManager.init(app)
                        SyncManager.requestSync(true)
                    }
                    Alarms.ACTION_CONFIG_CHECK -> {
                        SyncManager.init(app)
                        SyncManager.requestRefresh(true)
                        SyncManager.requestSync(false)
                        // If the refresh fails, keep checking every 6 h while switched off.
                        if (!TrackingSwitch.enabled(app)) {
                            Alarms.scheduleConfigCheck(app, System.currentTimeMillis() + TrackingSwitch.CONFIG_CHECK_INTERVAL_MS)
                        }
                    }
                    else -> Unit
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** TIME_SET / TIMEZONE_CHANGED: window instants computed in the old clock or zone are recomputed. */
class TimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_TIME_CHANGED && action != Intent.ACTION_TIMEZONE_CHANGED) return
        val app = context.applicationContext
        val pending = goAsync()
        Background.run {
            try {
                if (SecureStore.get(app).isEnrolled && TrackingSwitch.enabled(app)) {
                    Alarms.scheduleNextWindowStart(app, ConfigStore.load(app))
                    Heartbeat.ensureScheduled(app)
                    // If the change moved us into the work window, start now.
                    if (!TrackingStatus.current.trackingActive) ServiceStarter.startIfAppropriate(app, "time_changed")
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** HEARTBEAT every heartbeat_interval_s inside the work window, independent of the tracking service. */
object Heartbeat {
    /** First heartbeat of a window comes shortly after the start, once the service had a chance to start. */
    private const val FIRST_DELAY_MS = 60_000L

    fun ensureScheduled(ctx: Context) {
        val app = ctx.applicationContext
        val store = SecureStore.get(app)
        if (!store.isEnrolled) return
        val cfg = ConfigStore.load(app)
        if (!cfg.trackingEnabled) {
            Alarms.cancelHeartbeat(app)
            return
        }
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val interval = cfg.heartbeatIntervalS * 1000L
        val at: Long = if (cfg.window.isInWindow(now, zone)) {
            maxOf(now + 5_000L, store.lastHeartbeatMs + interval)
        } else {
            val next = cfg.window.nextStartMs(now, zone) ?: return
            next + FIRST_DELAY_MS
        }
        Alarms.scheduleHeartbeat(app, at)
    }

    fun onAlarm(ctx: Context) {
        val app = ctx.applicationContext
        val store = SecureStore.get(app)
        if (!store.isEnrolled) return
        val cfg = ConfigStore.load(app)
        if (!cfg.trackingEnabled) {
            // Switched off: no heartbeats, no collection; only finish uploading what is queued.
            Alarms.cancelHeartbeat(app)
            SyncManager.init(app)
            SyncManager.requestSync(false)
            return
        }
        val now = System.currentTimeMillis()
        val inWindow = cfg.window.isInWindow(now, ZoneId.systemDefault())
        // Inexact alarms can fire a little early relative to the interval; allow one minute of slack.
        if (inWindow && now - store.lastHeartbeatMs >= cfg.heartbeatIntervalS * 1000L - 60_000L) {
            enqueueNow(app, inWindow)
        }
        HealthMonitor.check(app)
        if (inWindow && !TrackingStatus.current.trackingActive) ServiceStarter.startIfAppropriate(app, "heartbeat")
        SyncManager.init(app)
        SyncManager.requestSync(false)
        ensureScheduled(app)
    }

    fun enqueueNow(ctx: Context, inWindow: Boolean) {
        val app = ctx.applicationContext
        val depth = try {
            Outbox.get(app).pendingCount()
        } catch (e: RuntimeException) {
            0
        }
        AppEvents.heartbeat(app, SystemProbe.heartbeatInputs(app, inWindow, depth))
        SecureStore.get(app).lastHeartbeatMs = System.currentTimeMillis()
    }
}

/** Starts the foreground service only when enrolled, permitted and inside the window (or finishing a visit). */
object ServiceStarter {
    fun startIfAppropriate(ctx: Context, reason: String): Boolean {
        val app = ctx.applicationContext
        val store = SecureStore.get(app)
        if (!store.isEnrolled) return false
        val cfg = ConfigStore.load(app)
        if (!cfg.trackingEnabled) return false
        if (!SystemProbe.hasFine(app) || !SystemProbe.hasBackground(app)) {
            HealthMonitor.check(app)
            return false
        }
        val now = System.currentTimeMillis()
        val decision = TrackingPolicy.decide(cfg.window, now, ZoneId.systemDefault(), store.visitOpenHint)
        if (decision == TrackDecision.STOP) {
            Alarms.scheduleNextWindowStart(app, cfg)
            return false
        }
        val i = Intent(app, TrackingService::class.java).putExtra(TrackingService.EXTRA_REASON, reason)
        return try {
            ContextCompat.startForegroundService(app, i)
            Notifications.cancelStartBlocked(app)
            true
        } catch (e: IllegalStateException) {
            // Android 12+: background start not allowed (e.g. battery optimisation still on).
            L.w("foreground service start refused", e)
            reportStartRefused(app, "Android refused to start tracking from the background ($reason)")
            false
        } catch (e: SecurityException) {
            L.w("foreground service start refused", e)
            reportStartRefused(app, "Android refused to start tracking ($reason)")
            false
        }
    }

    private const val REFUSED_REPORT_INTERVAL_MS = 3_600_000L

    /**
     * Start refused for a reason other than a missing permission: show the start-blocked notice and
     * record HEALTH START_REFUSED (at most once an hour).
     */
    fun reportStartRefused(ctx: Context, detail: String) {
        val app = ctx.applicationContext
        Notifications.showStartBlocked(app)
        val store = SecureStore.get(app)
        val now = System.currentTimeMillis()
        if (now - store.lastStartRefusedReportMs < REFUSED_REPORT_INTERVAL_MS) return
        store.lastStartRefusedReportMs = now
        AppEvents.health(app, AppHealthKind.START_REFUSED, detail)
    }
}
