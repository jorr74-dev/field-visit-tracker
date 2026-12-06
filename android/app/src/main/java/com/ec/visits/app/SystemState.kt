package com.ec.visits.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.ec.visits.app.core.AppHealthKind
import com.ec.visits.app.core.HeartbeatInputs
import com.ec.visits.app.core.TimeUtil
import com.ec.visits.app.core.WireEvents
import com.ec.visits.engine.SamplingMode
import com.ec.visits.engine.TrackerState
import java.time.ZoneId
import java.util.UUID

/** Reads permission / device state from the system. Nothing here is assumed. */
object SystemProbe {
    fun granted(ctx: Context, perm: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    fun hasFine(ctx: Context): Boolean = granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)

    /** Android 8/9 have no separate background permission: fine location covers it. */
    fun hasBackground(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 29) granted(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) else hasFine(ctx)

    fun hasActivityRecognition(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 29) granted(ctx, Manifest.permission.ACTIVITY_RECOGNITION) else true

    fun hasNotificationPermission(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 33) granted(ctx, Manifest.permission.POST_NOTIFICATIONS) else true

    fun notificationsEnabled(ctx: Context): Boolean = try {
        NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    } catch (e: RuntimeException) {
        false
    }

    fun locationEnabled(ctx: Context): Boolean {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return try {
            LocationManagerCompat.isLocationEnabled(lm)
        } catch (e: RuntimeException) {
            false
        }
    }

    fun batteryOptExempt(ctx: Context): Boolean {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return try {
            pm.isIgnoringBatteryOptimizations(ctx.packageName)
        } catch (e: RuntimeException) {
            false
        }
    }

    /** Null when the system cannot report it (sent as null, not guessed). */
    fun batteryPct(ctx: Context): Int? {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
        val v = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (v in 0..100) v else null
    }

    fun heartbeatInputs(ctx: Context, inWindow: Boolean, queueDepth: Int): HeartbeatInputs {
        val s = TrackingStatus.current
        return HeartbeatInputs(
            batteryPct = batteryPct(ctx),
            locationEnabled = locationEnabled(ctx),
            finePermission = hasFine(ctx),
            backgroundPermission = hasBackground(ctx),
            batteryOptimizationExempt = batteryOptExempt(ctx),
            trackingActive = s.trackingActive,
            inWorkWindow = inWindow,
            samplingMode = if (s.trackingActive) s.mode else null,
            appVersion = BuildConfig.VERSION_NAME,
            queueDepth = queueDepth,
            stepSensor = hasStepSensor(ctx),
            hotspotFilterActive = SecureStore.get(ctx).hotspotBssids.isNotEmpty() || s.hotspotDropping,
        )
    }

    fun hasStepSensor(ctx: Context): Boolean {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? android.hardware.SensorManager ?: return false
        return sm.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_DETECTOR) != null
    }
}

/** In-process snapshot of the tracking service for the UI and heartbeats (written by the service only). */
object TrackingStatus {
    data class Snap(
        val trackingActive: Boolean = false,
        val extension: Boolean = false,
        val mode: SamplingMode? = null,
        val state: TrackerState? = null,
        val siteId: String? = null,
        val siteName: String? = null,
        val insideSinceMs: Long? = null,
        val visitId: String? = null,
        val lastFixMs: Long? = null,
        val activityRecognition: Boolean = false,
        val gnss: Boolean = false,
        val outboxWriteFailing: Boolean = false,
        /** F8: the connected Wi-Fi (hotspot or metered) is being dropped from scans right now. */
        val hotspotDropping: Boolean = false,
    )

    @Volatile
    var current: Snap = Snap()
}

/** Events the app itself creates (HEALTH, HEARTBEAT, REP_CONFIRM) go into the same outbox. */
object AppEvents {
    fun health(ctx: Context, kind: AppHealthKind, detail: String?) {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val m = WireEvents.health(id, now, TimeUtil.tzOffsetMin(now), kind, detail)
        enqueue(ctx, id, WireEvents.TYPE_HEALTH, now, WireEvents.toJson(m))
    }

    fun heartbeat(ctx: Context, inputs: HeartbeatInputs) {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val m = WireEvents.heartbeat(id, now, TimeUtil.tzOffsetMin(now), inputs)
        enqueue(ctx, id, WireEvents.TYPE_HEARTBEAT, now, WireEvents.toJson(m))
    }

    fun repConfirm(ctx: Context, visitId: String, siteId: String) {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val m = WireEvents.repConfirm(id, now, TimeUtil.tzOffsetMin(now), visitId, siteId)
        enqueue(ctx, id, WireEvents.TYPE_REP_CONFIRM, now, WireEvents.toJson(m))
    }

    private fun enqueue(ctx: Context, id: String, type: String, tMs: Long, json: String) {
        try {
            Outbox.get(ctx).enqueue(id, type, tMs, json)
        } catch (e: RuntimeException) {
            L.w("outbox enqueue failed", e)
            return
        }
        SyncManager.notifyEnqueued()
    }
}

/**
 * Emits HEALTH LOCATION_DISABLED / PERMISSION_REVOKED once per state change. Location on/off is
 * only watched inside the work window or while tracking (off-hours settings are the rep's own).
 */
object HealthMonitor {
    @Synchronized
    fun check(ctx: Context) {
        val app = ctx.applicationContext
        val store = SecureStore.get(app)
        if (!store.isEnrolled) return
        // Tracking switched off by the manager: nothing about the device is collected.
        if (!ConfigStore.load(app).trackingEnabled) return
        val perms = listOf(
            Pair("ACCESS_FINE_LOCATION", SystemProbe.hasFine(app)),
            Pair("ACCESS_BACKGROUND_LOCATION", SystemProbe.hasBackground(app)),
            Pair("ACTIVITY_RECOGNITION", SystemProbe.hasActivityRecognition(app)),
        )
        for ((name, ok) in perms) {
            if (ok) {
                if (!store.permSeen(name)) store.setPermSeen(name, true)
                if (store.revokedReported(name)) store.setRevokedReported(name, false)
            } else if (store.permSeen(name) && !store.revokedReported(name)) {
                AppEvents.health(app, AppHealthKind.PERMISSION_REVOKED, name)
                store.setRevokedReported(name, true)
            }
        }
        checkLocationSwitch(app, store)
    }

    /**
     * The service was asked to start (so permission was held when the request was made) but
     * location permission is gone by the time it runs: report PERMISSION_REVOKED once per state change.
     */
    @Synchronized
    fun reportPermissionMissingAtStart(ctx: Context) {
        val app = ctx.applicationContext
        val store = SecureStore.get(app)
        if (!store.isEnrolled) return
        val perms = listOf(
            Pair("ACCESS_FINE_LOCATION", SystemProbe.hasFine(app)),
            Pair("ACCESS_BACKGROUND_LOCATION", SystemProbe.hasBackground(app)),
        )
        for ((name, ok) in perms) {
            if (!ok && !store.revokedReported(name)) {
                AppEvents.health(app, AppHealthKind.PERMISSION_REVOKED, "$name missing when tracking started")
                store.setRevokedReported(name, true)
            }
        }
    }

    private fun checkLocationSwitch(app: Context, store: SecureStore) {
        val cfg = ConfigStore.load(app)
        val now = System.currentTimeMillis()
        val relevant = TrackingStatus.current.trackingActive || cfg.window.isInWindow(now, ZoneId.systemDefault())
        if (relevant) {
            val on = SystemProbe.locationEnabled(app)
            val reported = store.reportedLocationOff
            if (!on && !reported) {
                AppEvents.health(app, AppHealthKind.LOCATION_DISABLED, null)
                store.reportedLocationOff = true
            } else if (on && reported) {
                store.reportedLocationOff = false
            }
        }
    }
}
