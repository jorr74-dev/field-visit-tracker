package com.ec.visits.app

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import java.net.Inet4Address
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import android.app.KeyguardManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.ec.visits.app.core.AppConfig
import com.ec.visits.app.core.DeviceUseTracker
import com.ec.visits.app.core.HotspotFilter
import com.ec.visits.app.core.StepBatcher
import com.ec.visits.app.core.AppHealthKind
import android.provider.Settings
import com.ec.visits.app.core.ActivityStamping
import com.ec.visits.app.core.GnssMath
import com.ec.visits.app.core.SavedTimebase
import com.ec.visits.app.core.Timebase
import com.ec.visits.app.core.TimebasePolicy
import com.ec.visits.app.core.TrackDecision
import com.ec.visits.app.core.TrackingPolicy
import com.ec.visits.engine.Activity
import com.ec.visits.engine.ActivityUpdate
import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.GnssSnapshot
import com.ec.visits.engine.LocationFix
import com.ec.visits.engine.SamplingMode
import com.ec.visits.engine.Site
import com.ec.visits.engine.VisitEngine
import com.ec.visits.engine.VisitStatus
import com.ec.visits.engine.WifiObservation
import com.ec.visits.engine.WifiScan
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.time.ZoneId
import java.util.Locale

/**
 * Foreground service (type location) that owns the [VisitEngine]. Every engine call, sensor
 * callback, outbox insert and snapshot happens on one worker HandlerThread.
 *
 * Engine time: every input is stamped from SystemClock.elapsedRealtime* plus one boot-to-wall
 * offset ([Timebase]) captured once per service start, so inputs never look stale to each other.
 * Wall-clock time (System.currentTimeMillis) is used only for the work window and bookkeeping.
 */
class TrackingService : Service() {

    /** Raw activity transition: boot-relative time from the event, mapped activity. */
    class RawActivity(val elapsedNanos: Long, val activity: Activity)

    companion object {
        const val EXTRA_REASON = "reason"

        private const val TICK_MS = 30_000L
        private const val PERSIST_INTERVAL_MS = 60_000L
        private const val GNSS_MIN_INTERVAL_MS = 5_000L
        private const val WIFI_SCAN_MIN_INTERVAL_MS = 30_000L
        private const val WIFI_RESULT_MAX_AGE_US = 60_000_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60_000L
        private const val WAKE_LOCK_REFRESH_MS = 60_000L
        private const val FUTURE_STATE_TOLERANCE_MS = 10L * 60_000L
        private const val SKEW_SAVE_INTERVAL_MS = 60_000L
        private const val NO_ACCURACY_M = 50f
        private const val AR_REQUEST_CODE = 41
        private const val VISIT_LOG_RETENTION_MS = 7L * 86_400_000L
        private const val STEP_MAX_REPORT_LATENCY_US = 5_000_000

        @Volatile
        private var instance: TrackingService? = null

        /** From [ActivityTransitionReceiver] (main thread). Dropped when the service is not running. */
        fun deliverActivityTransitions(updates: List<RawActivity>) {
            val s = instance ?: return
            s.onWorker { s.onActivityTransitions(updates) }
        }

        /**
         * F8: re-enrolment as a different rep. Clears the engine state, outbox, local visit list and
         * site list. When the service is running this happens on its worker thread (the only writer
         * of engine state and engine events), and this call waits for it (max 10 s). Background
         * thread only. Returns false when it could not complete.
         */
        fun discardPreviousEnrolment(ctx: Context): Boolean {
            val app = ctx.applicationContext
            val s = instance
            if (s == null) {
                return discardLocalData(app, null)
            }
            val done = java.util.concurrent.CountDownLatch(1)
            var ok = false
            s.onWorker {
                try {
                    ok = discardLocalData(app, s)
                } finally {
                    done.countDown()
                }
            }
            return done.await(10, java.util.concurrent.TimeUnit.SECONDS) && ok
        }

        private fun discardLocalData(app: Context, running: TrackingService?): Boolean {
            val cfg = ConfigStore.load(app)
            val fresh = VisitEngine(cfg.engine, emptyList())
            return try {
                Outbox.get(app).discardAllForNewEnrolment(EngineStateStore.encode(fresh.snapshot()))
                SiteStore.delete(app)
                val store = SecureStore.get(app)
                store.sitesVersion = -1L
                store.clearOpenAtStop()
                store.visitOpenHint = false
                if (running != null) {
                    running.engine = fresh
                    running.sites = emptyList()
                    running.siteNames = emptyMap()
                    running.pendingWrite.clear()
                    running.extensionVisitId = null
                    running.extensionStartEngineMs = null
                    running.updateStatusAndNotification()
                }
                true
            } catch (e: RuntimeException) {
                L.w("previous enrolment data not discarded", e)
                false
            }
        }

        /**
         * N10 while the service is not running: tracking was switched off and the stored engine
         * snapshot still has an open visit. Close it locally as a tracking gap (VISIT_CLOSED queued)
         * and store a fresh snapshot. A running service does this itself on its next evaluation.
         * Background thread only.
         */
        fun closeOpenVisitWhileStopped(ctx: Context) {
            if (instance != null) return
            val app = ctx.applicationContext
            val state = EngineStateStore.load(app) ?: return
            if (state.visit == null) return
            val cfg = ConfigStore.load(app)
            val siteList = SiteStore.load(app)
            val eng = VisitEngine(cfg.engine, siteList)
            try {
                eng.restore(state)
            } catch (e: RuntimeException) {
                L.w("engine restore failed; open visit not closed", e)
                return
            }
            val store = SecureStore.get(app)
            val saved = if (store.timebaseBootCount >= 0) SavedTimebase(store.timebaseOffsetMs, store.timebaseBootCount) else null
            val elapsed = SystemClock.elapsedRealtime()
            val tb = TimebasePolicy.atServiceStart(saved, currentBootCount(app), System.currentTimeMillis(), elapsed)
            // Tracking switched off: normal status rule (F8 M1).
            val events = EngineCompat.closeOpenVisitNow(eng, tb.fromElapsedMs(elapsed), null)
            val names = HashMap<String, String>()
            for (s in siteList) names[s.siteId] = s.name.ifBlank { s.siteId }
            try {
                // Events and the post-close snapshot commit together.
                Outbox.get(app).recordEngineEvents(events, { id -> names[id] ?: id }, EngineStateStore.encode(eng.snapshot()))
            } catch (e: RuntimeException) {
                L.w("closing the open visit could not be saved", e)
                return
            }
            store.clearOpenAtStop()
            store.visitOpenHint = false
            SyncManager.notifyEnqueued()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null

    @Volatile
    private var worker: Handler? = null

    private lateinit var store: SecureStore
    private lateinit var outbox: Outbox

    @Volatile
    private var foreground = false

    @Volatile
    private var lastStartId = 0

    @Volatile
    private var stopping = false

    // ---- worker-thread state
    private var engine: VisitEngine? = null
    private var timebase: Timebase? = null
    private var config: AppConfig = AppConfig.DEFAULT
    private var sites: List<Site> = emptyList()
    private var siteNames: Map<String, String> = emptyMap()
    private var sensorsOn = false
    private var locationMode: SamplingMode? = null
    private var gnssRegistered = false
    private var lastGnssElapsedMs = 0L
    private var wifiReceiverRegistered = false
    private var lastScanRequestElapsedMs = 0L
    private var arRequested = false
    private var arActive = false
    private var lastPersistMs = 0L
    private var lastFixMs: Long? = null
    private var lastSkewSavedMs = 0L
    private var lastNotifKey: String? = null
    private var extensionVisitId: String? = null

    /** F8 (H3): engine-time instant the current after-hours extension began (end of the window). */
    private var extensionStartEngineMs: Long? = null
    private var restartReported = false
    private var lastWakeAcquireMs = 0L
    private var gnssRegisteredAtElapsedMs = 0L

    /** Engine events not yet in the outbox because a write failed; written first next time. */
    private val pendingWrite = ArrayList<EngineEvent>()
    private var outboxWriteFailing = false

    private var fused: FusedLocationProviderClient? = null
    private var locationManager: LocationManager? = null
    private var wifiManager: WifiManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // ------------------------------------------------------------------ lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = SecureStore.get(this)
        outbox = Outbox.get(this)
        Notifications.ensureChannels(this)
        val t = HandlerThread("ec-tracking")
        t.start()
        workerThread = t
        worker = Handler(t.looper)
        fused = LocationServices.getFusedLocationProviderClient(this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ECVisits:tracking")
        wl?.setReferenceCounted(false)
        wakeLock = wl
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (!foreground) {
            if (!SystemProbe.hasFine(this)) {
                // Permission vanished between the start request and now.
                stopWithoutTracking(startId, permissionMissing = true)
                return START_NOT_STICKY
            }
            if (!goForeground()) {
                // Refused for another reason (e.g. a sticky restart blocked on Android 12+).
                stopWithoutTracking(startId, permissionMissing = !SystemProbe.hasFine(this))
                return START_NOT_STICKY
            }
        }
        val stickyRestart = intent == null
        onWorker { startOnWorker(stickyRestart) }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        val h = worker
        if (h != null) {
            h.removeCallbacks(tick)
            h.post {
                stopSensors()
                persist(System.currentTimeMillis())
                if (SyncManager.listener === syncListener) SyncManager.listener = null
                TrackingStatus.current = TrackingStatus.Snap()
            }
        }
        workerThread?.quitSafely()
        store.serviceRunning = false
        foreground = false
        super.onDestroy()
    }

    /** Main thread. Android 14: type location requires the location permission, so this may throw. */
    private fun goForeground(): Boolean {
        if (foreground) return true
        val n = Notifications.tracking(this, TrackingStatus.current)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(Notifications.ID_TRACKING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(Notifications.ID_TRACKING, n)
            }
            foreground = true
            true
        } catch (e: SecurityException) {
            L.w("startForeground refused", e)
            false
        } catch (e: IllegalStateException) {
            L.w("startForeground not allowed", e)
            false
        } catch (e: IllegalArgumentException) {
            L.w("startForeground rejected", e)
            false
        }
    }

    /**
     * Main thread. startForegroundService() obliges us to call startForeground() or the app is
     * killed with ForegroundServiceDidNotStartInTimeException. Without location permission the
     * location type is refused on Android 14+, so use the permission-free shortService type there,
     * then stop at once. Older versions do not check the type's permission. Then report HEALTH.
     */
    private fun stopWithoutTracking(startId: Int, permissionMissing: Boolean) {
        val n: Notification = Notifications.minimal(this)
        try {
            when {
                Build.VERSION.SDK_INT >= 34 ->
                    startForeground(Notifications.ID_TRACKING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
                Build.VERSION.SDK_INT >= 29 ->
                    startForeground(Notifications.ID_TRACKING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                else -> startForeground(Notifications.ID_TRACKING, n)
            }
        } catch (e: RuntimeException) {
            L.w("minimal startForeground failed", e)
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: RuntimeException) {
            L.w("stopForeground failed", e)
        }
        foreground = false
        val app = applicationContext
        Background.run {
            if (permissionMissing) {
                HealthMonitor.reportPermissionMissingAtStart(app)
            } else {
                ServiceStarter.reportStartRefused(app, "Android did not allow tracking to run in the foreground")
            }
            HealthMonitor.check(app)
        }
        stopSelf(startId)
    }

    private fun onWorker(block: () -> Unit) {
        val h = worker ?: return
        h.post {
            try {
                block()
            } catch (e: RuntimeException) {
                L.w("tracking step failed", e)
            }
        }
    }

    // ------------------------------------------------------------------ time

    /**
     * Set once per service start: the offset saved earlier in the same boot is reused
     * ([TimebasePolicy.atServiceStart]); a new one is captured and saved after a reboot.
     */
    private fun timebase(): Timebase {
        val existing = timebase
        if (existing != null) return existing
        val boot = bootCount()
        val saved = if (store.timebaseBootCount >= 0) SavedTimebase(store.timebaseOffsetMs, store.timebaseBootCount) else null
        val tb = TimebasePolicy.atServiceStart(saved, boot, System.currentTimeMillis(), SystemClock.elapsedRealtime())
        timebase = tb
        if (boot != null) store.saveTimebase(tb.wallMinusElapsedMs, boot)
        return tb
    }

    /** Settings.Global.BOOT_COUNT, or null when the platform does not report it. */
    private fun bootCount(): Int? = try {
        val v = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
        if (v >= 0) v else null
    } catch (e: RuntimeException) {
        null
    }

    /**
     * The wall clock moved more than 60 s away from the timebase (e.g. wrong at boot, then fixed by
     * the network) and no visit is open: re-capture. The engine is restarted fresh, because its
     * stored times use the old offset and a backward jump would make every new input look stale.
     * While a visit is open the old offset is kept until the visit closes.
     */
    private fun maybeRecaptureTimebase() {
        val tb = timebase ?: return
        val eng = engine ?: return
        val wall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val visitOpen = eng.currentStatus().visitId != null
        if (!TimebasePolicy.shouldRecapture(tb, wall, elapsed, visitOpen)) return
        if (pendingWrite.isNotEmpty()) return // flush first; events carry the old offset
        val fresh = Timebase.capture(wall, elapsed)
        timebase = fresh
        val boot = bootCount()
        if (boot != null) store.saveTimebase(fresh.wallMinusElapsedMs, boot)
        store.timebaseRecapturedAtMs = wall
        L.w("tracking timebase re-captured after a wall-clock change")
        val newEngine = VisitEngine(config.engine, sites)
        // F8: keep the vehicle latch (a rep sitting in a parked car stays latched).
        try {
            EngineCompat.carryVehicleLatch(newEngine, eng.snapshot())
        } catch (e: RuntimeException) {
            L.w("vehicle latch not carried over", e)
        }
        engine = newEngine
        EngineStateStore.save(this, newEngine.snapshot())
        if (sensorsOn) {
            locationMode = null
            applyMode()
            // The fresh engine has no device-use state: report the current one again.
            sendDeviceUse(deviceUse.onStart(isInteractive(), isKeyguardLocked()))
        }
    }

    /** "Now" on the engine timebase. */
    private fun engineNow(): Long = timebase().fromElapsedMs(SystemClock.elapsedRealtime())

    // ------------------------------------------------------------------ worker: start / stop

    private fun startOnWorker(stickyRestart: Boolean) {
        stopping = false
        timebase()
        if (engine == null) {
            loadConfigAndSites()
            val eng = VisitEngine(config.engine, sites)
            restoreInto(eng)
            engine = eng
            val unclean = store.serviceRunning
            if ((stickyRestart || unclean) && !restartReported) {
                restartReported = true
                AppEvents.health(
                    this, AppHealthKind.SERVICE_RESTARTED,
                    if (stickyRestart) "restarted by the system" else "previous run did not stop cleanly",
                )
            }
            try {
                VisitLog.get(this).prune(System.currentTimeMillis() - VISIT_LOG_RETENTION_MS)
            } catch (e: RuntimeException) {
                L.w("visit log prune failed", e)
            }
        }
        store.serviceRunning = true
        store.migrateHotspotsOnce()
        SyncManager.init(this)
        SyncManager.listener = syncListener
        SyncManager.requestRefresh(true)
        SyncManager.requestSync(false)
        HealthMonitor.check(this)
        Heartbeat.ensureScheduled(this)
        val h = worker ?: return
        h.removeCallbacks(tick)
        // Let the engine apply elapsed time first (closes a long-stale visit as TRACKING_GAP), so a
        // stale "visit open" hint cannot keep tracking alive outside the window.
        val restored = engine
        if (restored != null) record(restored, restored.onTick(engineNow()))
        evaluate(System.currentTimeMillis())
        if (!stopping) h.postDelayed(tick, TICK_MS)
    }

    private fun loadConfigAndSites() {
        config = ConfigStore.load(this)
        sites = SiteStore.load(this)
        siteNames = namesOf(sites)
    }

    private fun namesOf(list: List<Site>): Map<String, String> {
        val m = HashMap<String, String>()
        for (s in list) m[s.siteId] = s.name.ifBlank { s.siteId }
        return m
    }

    private fun restoreInto(eng: VisitEngine) {
        val st = EngineStateStore.load(this) ?: return
        val newest = st.newestFixMs
        if (newest != null && newest > engineNow() + FUTURE_STATE_TOLERANCE_MS) {
            L.w("engine state is from the future (clock change); starting fresh")
            return
        }
        try {
            eng.restore(st)
        } catch (e: RuntimeException) {
            L.w("engine restore failed; starting fresh", e)
        }
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (stopping) return
            try {
                val wallNow = System.currentTimeMillis()
                val first = engine
                if (first != null && pendingWrite.isNotEmpty()) record(first, emptyList())
                maybeRecaptureTimebase()
                val eng = engine
                if (eng != null && sensorsOn) record(eng, eng.onTick(engineNow()))
                if (sensorsOn) maybeScanWifi()
                HealthMonitor.check(this@TrackingService)
                evaluate(wallNow)
                if (wallNow - lastPersistMs >= PERSIST_INTERVAL_MS) persist(wallNow)
            } catch (e: RuntimeException) {
                L.w("tick failed", e)
            }
            if (!stopping) worker?.postDelayed(this, TICK_MS)
        }
    }

    /** Applies the work-window policy (wall clock, tablet-local), then the sampling mode. */
    private fun evaluate(wallNow: Long) {
        val eng = engine ?: return
        if (!SystemProbe.hasFine(this) || !SystemProbe.hasBackground(this)) {
            HealthMonitor.check(this)
            // Data really is lost from here on: close as TRACKING_GAP.
            stopTrackingAndService(VisitStatus.TRACKING_GAP)
            return
        }
        if (!config.trackingEnabled) {
            // N10 / F8 M1: switched off by the manager. Close an open visit now with the normal
            // status rule (its data up to the last fix is complete), then stop.
            closeOpenVisitForTrackingOff()
            stopTrackingAndService(null)
            return
        }
        val status = eng.currentStatus()
        val vid = status.visitId
        val ext = extensionVisitId
        val sameVisit = vid != null && (ext == null || ext == vid)
        val zone = ZoneId.systemDefault()
        val inWindow = config.window.isInWindow(wallNow, zone)
        val engNow = engineNow()
        // F8 (H3): the extension starts at the end of the window that just closed.
        if (inWindow || vid == null) {
            extensionStartEngineMs = null
        } else if (extensionStartEngineMs == null) {
            extensionStartEngineMs = TrackingPolicy.extensionStartMs(engNow, wallNow, config.window.previousEndMs(wallNow, zone))
        }
        // N4: after the window end, only a visit that still looks real keeps tracking alive
        // (inside now, or evidence within 30 minutes of max(last evidence, extension start)).
        val visitKeepsTracking = TrackingPolicy.visitKeepsTracking(
            visitOpen = sameVisit,
            insideOpen = status.insideSinceMs != null,
            lastInsideEvidenceMs = status.lastInsideEvidenceMs,
            engineNowMs = engNow,
            extensionStartMs = extensionStartEngineMs,
        )
        val decision = TrackingPolicy.decide(config.window, wallNow, zone, visitKeepsTracking, config.trackingEnabled)
        when (decision) {
            TrackDecision.TRACK -> {
                extensionVisitId = null
                startSensors()
                applyMode()
            }
            TrackDecision.EXTEND -> {
                if (extensionVisitId == null) extensionVisitId = vid
                startSensors()
                applyMode()
            }
            TrackDecision.STOP -> {
                // Window over: close with the normal status rule (F8 M1).
                stopTrackingAndService(null)
                return
            }
        }
        updateStatusAndNotification()
        updateWakeLock()
    }

    /**
     * Closes the open visit now and queues its events. [closeStatus] null = the engine's normal
     * status rule; TRACKING_GAP only where data really was lost. No-op without an open visit.
     */
    private fun closeOpenVisitNow(closeStatus: VisitStatus?) {
        val eng = engine ?: return
        if (eng.currentStatus().visitId == null) return
        val events = EngineCompat.closeOpenVisitNow(eng, engineNow(), closeStatus)
        extensionVisitId = null
        extensionStartEngineMs = null
        record(eng, events)
    }

    private fun closeOpenVisitForTrackingOff() {
        closeOpenVisitNow(null)
        store.clearOpenAtStop()
    }

    private fun stopTrackingAndService(closeStatus: VisitStatus?) {
        if (stopping) return
        stopping = true
        worker?.removeCallbacks(tick)
        // F7/F8: a deliberate stop closes an open visit now: normal status rule at the window end or
        // when switched off, TRACKING_GAP when permission is gone. Sensors are still on here so the
        // closing events are recorded normally.
        closeOpenVisitNow(closeStatus)
        stopSensors()
        val wallNow = System.currentTimeMillis()
        persist(wallNow)
        val openVisit = engine?.currentStatus()
        val openId = openVisit?.visitId
        if (openId != null) {
            // Only if the close could not be applied: record it, never invent an end here.
            val name = openVisit?.siteId?.let { siteName(it) } ?: "an account"
            store.setOpenAtStop(openId, name, wallNow)
            L.w("tracking stopped with a visit still open")
        }
        extensionVisitId = null
        store.serviceRunning = false
        TrackingStatus.current = TrackingStatus.Snap()
        if (config.trackingEnabled) {
            Alarms.scheduleNextWindowStart(this, config)
        } else {
            // Switched off by the manager: no tracking alarms; the outbox keeps uploading until empty.
            Alarms.cancelTrackingAlarms(this)
        }
        Heartbeat.ensureScheduled(this)
        SyncManager.requestSync(false)
        val id = lastStartId
        mainHandler.post {
            if (id == lastStartId) {
                try {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                } catch (e: RuntimeException) {
                    L.w("stopForeground failed", e)
                }
                foreground = false
                stopSelf(id)
            }
            // else: a newer start request arrived; its startOnWorker re-evaluates.
        }
    }

    // ------------------------------------------------------------------ sensors

    private fun startSensors() {
        if (sensorsOn) return
        sensorsOn = true
        locationMode = null
        registerWifiReceiver()
        startActivityRecognition()
        registerScreenReceiver()
        sendDeviceUse(deviceUse.onStart(isInteractive(), isKeyguardLocked()))
    }

    private fun stopSensors() {
        if (sensorsOn) {
            val change = deviceUse.onStop()
            if (change != null) sendDeviceUse(change)
        } else {
            deviceUse.onStop()
        }
        unregisterScreenReceiver()
        sensorsOn = false
        try {
            fused?.removeLocationUpdates(locationCallback)
        } catch (e: RuntimeException) {
            L.w("removeLocationUpdates failed", e)
        }
        locationMode = null
        unregisterGnss()
        unregisterSteps()
        unregisterWifiReceiver()
        stopActivityRecognition()
        releaseWakeLock()
    }

    // ---- Tablet in use (screen on AND unlocked). Only the on/off/lock state is read: never screen
    // content, app names or touches.

    private val deviceUse = DeviceUseTracker()
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                val change = when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> deviceUse.onScreenOn(isKeyguardLocked())
                    Intent.ACTION_USER_PRESENT -> deviceUse.onUserPresent()
                    Intent.ACTION_SCREEN_OFF -> deviceUse.onScreenOff()
                    else -> null
                }
                if (change != null) sendDeviceUse(change)
            } catch (e: RuntimeException) {
                L.w("device-use update failed", e)
            }
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val h = worker ?: return
        val filter = IntentFilter()
        filter.addAction(Intent.ACTION_SCREEN_ON)
        filter.addAction(Intent.ACTION_SCREEN_OFF)
        filter.addAction(Intent.ACTION_USER_PRESENT)
        try {
            ContextCompat.registerReceiver(this, screenReceiver, filter, null, h, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        } catch (e: RuntimeException) {
            L.w("screen receiver not registered", e)
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenReceiver)
        } catch (e: RuntimeException) {
            L.w("screen receiver unregister failed", e)
        }
        screenReceiverRegistered = false
    }

    private fun isInteractive(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isInteractive
    }

    private fun isKeyguardLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked
    }

    /** Only while tracking is active; stamped on the single tracking timebase. */
    private fun sendDeviceUse(inUse: Boolean) {
        val eng = engine ?: return
        if (!sensorsOn) return
        record(eng, EngineCompat.deviceUse(eng, engineNow(), inUse))
    }

    /** Re-requests location only when the engine's sampling mode changes. GNSS only in NEAR / INSIDE. */
    private fun applyMode() {
        val eng = engine ?: return
        if (!sensorsOn) return
        val mode = eng.samplingMode()
        if (mode != locationMode) requestLocation(mode)
        if (mode == SamplingMode.FAR) {
            unregisterGnss()
            unregisterSteps()
        } else {
            registerGnss()
            registerSteps()
        }
    }

    private fun requestLocation(mode: SamplingMode) {
        val client = fused ?: return
        val looper = workerThread?.looper ?: return
        if (!SystemProbe.hasFine(this)) {
            HealthMonitor.check(this)
            return
        }
        val req = when (mode) {
            SamplingMode.FAR -> LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 60_000L)
                .setMinUpdateIntervalMillis(30_000L)
                .build()
            SamplingMode.NEAR -> LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L)
                .setMinUpdateIntervalMillis(2_000L)
                .build()
            SamplingMode.INSIDE -> LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 10_000L)
                .setMinUpdateIntervalMillis(5_000L)
                .build()
        }
        try {
            // Re-requesting with the same callback replaces the previous request.
            client.requestLocationUpdates(req, locationCallback, looper)
                .addOnFailureListener { e ->
                    L.w("location request failed", e)
                    onWorker {
                        if (locationMode == mode) locationMode = null
                        updateStatusAndNotification()
                    }
                }
            locationMode = mode
            L.d("location mode $mode")
        } catch (e: SecurityException) {
            locationMode = null
            HealthMonitor.check(this)
        }
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (loc in result.locations) onFix(loc)
        }
    }

    private fun onFix(loc: Location) {
        val eng = engine ?: return
        if (!sensorsOn) return
        val tb = timebase()
        val elapsedNs = loc.elapsedRealtimeNanos
        val tMs = if (elapsedNs > 0L) tb.fromElapsedNanos(elapsedNs) else engineNow()
        val fix = LocationFix(
            tMs = tMs,
            lat = loc.latitude,
            lon = loc.longitude,
            accuracyM = if (loc.hasAccuracy()) loc.accuracy else NO_ACCURACY_M,
            speedMps = if (loc.hasSpeed()) loc.speed else null,
            isMock = isMock(loc),
        )
        lastFixMs = System.currentTimeMillis()
        if (elapsedNs > 0L && loc.time > 0L) recordSkew(tb.skewMs(loc.time, elapsedNs))
        record(eng, eng.onLocation(fix))
        applyMode()
        maybeScanWifi()
        updateStatusAndNotification()
        updateWakeLock()
    }

    /** Diagnostics only (prefs + status screen), never in the HEARTBEAT payload. */
    private fun recordSkew(skewMs: Long) {
        val wallNow = System.currentTimeMillis()
        if (wallNow - lastSkewSavedMs < SKEW_SAVE_INTERVAL_MS) return
        lastSkewSavedMs = wallNow
        store.clockSkewMs = skewMs
        store.clockSkewAtMs = wallNow
    }

    @Suppress("DEPRECATION")
    private fun isMock(loc: Location): Boolean =
        if (Build.VERSION.SDK_INT >= 31) loc.isMock else loc.isFromMockProvider

    // ---- GNSS

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            onGnssStatus(status)
        }
    }

    private fun registerGnss() {
        if (gnssRegistered) return
        val lm = locationManager ?: return
        val h = worker ?: return
        if (!SystemProbe.hasFine(this)) return
        gnssRegistered = try {
            lm.registerGnssStatusCallback(gnssCallback, h)
        } catch (e: SecurityException) {
            false
        } catch (e: RuntimeException) {
            false
        }
        if (gnssRegistered) gnssRegisteredAtElapsedMs = SystemClock.elapsedRealtime()
    }

    private fun unregisterGnss() {
        if (!gnssRegistered) return
        try {
            locationManager?.unregisterGnssStatusCallback(gnssCallback)
        } catch (e: RuntimeException) {
            L.w("GNSS unregister failed", e)
        }
        gnssRegistered = false
    }

    private fun onGnssStatus(status: GnssStatus) {
        val eng = engine ?: return
        if (!sensorsOn || !gnssRegistered) return
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed - lastGnssElapsedMs < GNSS_MIN_INTERVAL_MS) return
        val n = status.satelliteCount
        val used = BooleanArray(n) { status.usedInFix(it) }
        val cn0 = FloatArray(n) { status.getCn0DbHz(it) }
        // Zero satellites with signal (deep indoors) becomes used = 0, cn0 = 0: indoor evidence,
        // but only after 30 s registered in NEAR/INSIDE with location on.
        val s = GnssMath.snapshotFor(
            used, cn0,
            registeredForMs = elapsed - gnssRegisteredAtElapsedMs,
            nearOrInside = eng.samplingMode() != SamplingMode.FAR,
            locationEnabled = SystemProbe.locationEnabled(this),
        ) ?: return
        lastGnssElapsedMs = elapsed
        record(eng, eng.onGnss(GnssSnapshot(timebase().fromElapsedMs(elapsed), s.usedSatellites, s.avgCn0DbHzTop4)))
    }

    // ---- Wi-Fi (scan results only; the app never connects)

    private val wifiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val updated = intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)
            try {
                onWifiResults(updated)
            } catch (e: RuntimeException) {
                L.w("wifi results failed", e)
            }
        }
    }

    private fun registerWifiReceiver() {
        if (wifiReceiverRegistered) return
        val h = worker ?: return
        try {
            ContextCompat.registerReceiver(
                this, wifiReceiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                null, h, ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            wifiReceiverRegistered = true
        } catch (e: RuntimeException) {
            L.w("wifi receiver not registered", e)
        }
    }

    private fun unregisterWifiReceiver() {
        if (!wifiReceiverRegistered) return
        try {
            unregisterReceiver(wifiReceiver)
        } catch (e: RuntimeException) {
            L.w("wifi receiver unregister failed", e)
        }
        wifiReceiverRegistered = false
    }

    /** startScan is deprecated and throttled (4 per 2 min in foreground): a false return is normal. */
    @Suppress("DEPRECATION")
    private fun maybeScanWifi() {
        val eng = engine ?: return
        if (!sensorsOn || eng.samplingMode() == SamplingMode.FAR) return
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed - lastScanRequestElapsedMs < WIFI_SCAN_MIN_INTERVAL_MS) return
        lastScanRequestElapsedMs = elapsed
        val wm = wifiManager ?: return
        try {
            wm.startScan()
        } catch (e: RuntimeException) {
            L.d("wifi scan request failed")
        }
    }

    private fun onWifiResults(updated: Boolean) {
        val eng = engine ?: return
        if (!sensorsOn || !updated) return
        if (eng.samplingMode() == SamplingMode.FAR) return
        val wm = wifiManager ?: return
        if (!SystemProbe.hasFine(this)) return
        val results: List<ScanResult> = try {
            wm.scanResults ?: emptyList()
        } catch (e: SecurityException) {
            return
        }
        val nowUs = SystemClock.elapsedRealtime() * 1000L
        val aps = ArrayList<WifiObservation>()
        var newestUs = 0L
        for (r in results) {
            val bssid: String = r.BSSID ?: continue
            if (nowUs - r.timestamp > WIFI_RESULT_MAX_AGE_US) continue
            if (r.timestamp > newestUs) newestUs = r.timestamp
            aps.add(WifiObservation(bssid.lowercase(Locale.ROOT), r.level))
        }
        val tb = timebase()
        val scanMs = if (newestUs > 0L && newestUs <= nowUs) tb.fromElapsedMicros(newestUs) else tb.fromElapsedMicros(nowUs)
        // F7/F8: the rep's own hotspot / tether never reaches the engine.
        val filtered = HotspotFilter.filter(aps, connectedWifiToDrop(wm), store.hotspotBssids)
        record(eng, eng.onWifi(WifiScan(scanMs, filtered)))
    }

    /** F8: the current Wi-Fi connection and whether it showed a hotspot signal at any point. */
    private var hotspotSessionBssid: String? = null
    private var hotspotSessionStrong = false
    private var hotspotDroppingNow = false

    /** Wi-Fi network as seen by ConnectivityManager: metered flag and IPv4 default gateway. */
    private class WifiLink(val metered: Boolean, val gatewayIpv4: String?)

    /**
     * F8 (M2): the BSSID to drop from scans because of the current connection, or null.
     * The connected network is identified by Wi-Fi transport + BSSID (not networkId, which recent
     * Android versions may withhold). HOTSPOT (locally administered BSSID, phone-tether gateway, or
     * metered after such a signal this session) is dropped and remembered; merely metered is
     * dropped while connected but never remembered. BSSIDs only; never SSIDs.
     */
    @Suppress("DEPRECATION")
    private fun connectedWifiToDrop(wm: WifiManager): String? {
        hotspotDroppingNow = false
        val link = connectedWifiLink()
        if (link == null) {
            hotspotSessionBssid = null
            hotspotSessionStrong = false
            return null
        }
        val maybeInfo: WifiInfo? = try {
            wm.connectionInfo
        } catch (e: RuntimeException) {
            null
        }
        val bssid = HotspotFilter.normalize(maybeInfo?.bssid) ?: return null
        if (bssid != hotspotSessionBssid) {
            hotspotSessionBssid = bssid
            hotspotSessionStrong = false
        }
        return when (HotspotFilter.classify(bssid, link.metered, link.gatewayIpv4, hotspotSessionStrong)) {
            HotspotFilter.Kind.HOTSPOT -> {
                hotspotSessionStrong = true
                val known = store.hotspotBssids
                if (known.firstOrNull() != bssid) store.hotspotBssids = HotspotFilter.remember(known, bssid)
                hotspotDroppingNow = true
                bssid
            }
            HotspotFilter.Kind.DROP_ONLY -> {
                hotspotDroppingNow = true
                bssid
            }
            HotspotFilter.Kind.NONE -> null
        }
    }

    /** The connected Wi-Fi network (metered flag, IPv4 default gateway), or null when none. */
    @Suppress("DEPRECATION")
    private fun connectedWifiLink(): WifiLink? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        return try {
            val candidates = ArrayList<Network>()
            cm.activeNetwork?.let { candidates.add(it) }
            for (n in cm.allNetworks) if (!candidates.contains(n)) candidates.add(n)
            for (n in candidates) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                var gateway: String? = null
                val lp = cm.getLinkProperties(n)
                if (lp != null) {
                    for (route in lp.routes) {
                        val gw = route.gateway
                        if (route.isDefaultRoute && gw is Inet4Address) {
                            gateway = gw.hostAddress
                            break
                        }
                    }
                }
                return WifiLink(metered, gateway)
            }
            null
        } catch (e: RuntimeException) {
            null
        }
    }

    // ---- Step detector (counts steps only; tells walking from sitting in a vehicle)

    private val stepBatcher = StepBatcher()
    private var stepRegistered = false

    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            try {
                // TYPE_STEP_DETECTOR reports one event per step (value 1.0).
                stepBatcher.add(event.timestamp, 1)
                flushSteps()
            } catch (e: RuntimeException) {
                L.w("step update failed", e)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private val stepFlush = Runnable {
        try {
            flushSteps()
        } catch (e: RuntimeException) {
            L.w("step flush failed", e)
        }
    }

    /** Sends the pending steps as one StepUpdate when due (at most every 2 s), else schedules it. */
    private fun flushSteps() {
        val eng = engine ?: return
        if (!sensorsOn) {
            stepBatcher.reset()
            return
        }
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val batch = stepBatcher.flushIfDue(nowNs)
        if (batch != null) {
            record(eng, EngineCompat.steps(eng, timebase().fromElapsedNanos(batch.stampNanos), batch.steps))
            return
        }
        val wait = stepBatcher.delayUntilDueNanos(nowNs) ?: return
        val h = worker ?: return
        h.removeCallbacks(stepFlush)
        h.postDelayed(stepFlush, wait / 1_000_000L + 1L)
    }

    /** NEAR / INSIDE only; needs the activity permission on Android 10+. No sensor: nothing happens. */
    private fun registerSteps() {
        if (stepRegistered) return
        if (!SystemProbe.hasActivityRecognition(this)) return
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) ?: return
        val h = worker ?: return
        stepRegistered = try {
            sm.registerListener(stepListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, STEP_MAX_REPORT_LATENCY_US, h)
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun unregisterSteps() {
        if (stepRegistered) {
            try {
                (getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.unregisterListener(stepListener)
            } catch (e: RuntimeException) {
                L.w("step sensor unregister failed", e)
            }
            stepRegistered = false
        }
        worker?.removeCallbacks(stepFlush)
        stepBatcher.reset()
    }

    // ---- Activity Recognition transitions

    private fun arPendingIntent(): PendingIntent {
        val i = Intent(this, ActivityTransitionReceiver::class.java).setAction(ActivityTransitionReceiver.ACTION)
        val mutability = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(this, AR_REQUEST_CODE, i, PendingIntent.FLAG_UPDATE_CURRENT or mutability)
    }

    private fun startActivityRecognition() {
        if (arRequested) return
        if (!SystemProbe.hasActivityRecognition(this)) {
            arActive = false
            return
        }
        // The Transition API supports IN_VEHICLE, ON_BICYCLE, RUNNING, STILL and WALKING (not ON_FOOT).
        val types = intArrayOf(
            DetectedActivity.IN_VEHICLE, DetectedActivity.WALKING,
            DetectedActivity.RUNNING, DetectedActivity.STILL,
        )
        val transitions = ArrayList<ActivityTransition>()
        for (t in types) {
            transitions.add(
                ActivityTransition.Builder()
                    .setActivityType(t)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                    .build(),
            )
        }
        try {
            ActivityRecognition.getClient(this)
                .requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), arPendingIntent())
                .addOnSuccessListener { onWorker { arActive = true } }
                .addOnFailureListener { e ->
                    L.w("activity transitions unavailable", e)
                    onWorker {
                        arActive = false
                        arRequested = false
                    }
                }
            arRequested = true
        } catch (e: SecurityException) {
            arActive = false
            arRequested = false
        }
    }

    private fun stopActivityRecognition() {
        if (!arRequested) return
        try {
            ActivityRecognition.getClient(this).removeActivityTransitionUpdates(arPendingIntent())
        } catch (e: RuntimeException) {
            L.w("activity transitions removal failed", e)
        }
        arRequested = false
        arActive = false
    }

    private fun onActivityTransitions(raw: List<RawActivity>) {
        val eng = engine ?: return
        if (!sensorsOn) return
        val tb = timebase()
        val nowNs = SystemClock.elapsedRealtimeNanos()
        // Late deliveries are stamped no older than now - 4 s so the engine's 5 s staleness rule
        // does not drop them; order by event time is preserved.
        // F8: the transition's own (unclamped) time goes along as eventTMs.
        val stamped = ActivityStamping.stampAllWithEventTime(raw.map { Pair(it.elapsedNanos, it.activity) }, nowNs)
        for (s in stamped) {
            val e = engine ?: return
            record(e, EngineCompat.activity(e, tb.fromElapsedNanos(s.stampNanos), s.value, tb.fromElapsedNanos(s.eventNanos)))
        }
        applyMode()
    }

    // ------------------------------------------------------------------ events, persistence, status

    private fun siteName(id: String): String = siteNames[id] ?: id

    /**
     * Inserts engine events into the outbox together with the engine snapshot taken right after
     * them, in one SQLite transaction (same worker step that produced them).
     */
    private fun record(eng: VisitEngine, events: List<EngineEvent>) {
        if (events.isEmpty() && pendingWrite.isEmpty()) return
        // Events from an earlier failed write go first, in order, in the same transaction.
        val toWrite: List<EngineEvent> = if (pendingWrite.isEmpty()) events else ArrayList(pendingWrite).also { it.addAll(events) }
        val snapshotJson = EngineStateStore.encode(eng.snapshot())
        try {
            outbox.recordEngineEvents(toWrite, { id -> siteName(id) }, snapshotJson)
            lastPersistMs = System.currentTimeMillis()
            pendingWrite.clear()
            if (outboxWriteFailing) {
                outboxWriteFailing = false
                updateStatusAndNotification()
            }
        } catch (e: RuntimeException) {
            // Keep them in memory and retry before the next engine output is written (and on every tick).
            L.w("outbox write failed; ${toWrite.size} event(s) kept in memory", e)
            pendingWrite.clear()
            pendingWrite.addAll(toWrite)
            trimPendingWrite()
            if (!outboxWriteFailing) {
                outboxWriteFailing = true
                updateStatusAndNotification()
            }
        }
        val openAtStop = store.openAtStopVisitId
        for (e in events) {
            if (e is EngineEvent.VisitClosed) {
                if (openAtStop != null && e.summary.visitId == openAtStop) store.clearOpenAtStop()
                if (e.summary.ambiguous && e.summary.candidates.size >= 2) {
                    Notifications.showAmbiguous(this, e.summary.visitId, e.summary.candidates.map { siteName(it.siteId) })
                }
            }
        }
        updateVisitOpenHint(eng)
        SyncManager.notifyEnqueued()
    }

    /** Bounded memory while storage is failing: drop track samples first, never visit events. */
    private fun trimPendingWrite() {
        val max = 5_000
        if (pendingWrite.size <= max) return
        val it = pendingWrite.iterator()
        var excess = pendingWrite.size - max
        while (it.hasNext() && excess > 0) {
            if (it.next() is EngineEvent.TrackSample) {
                it.remove()
                excess--
            }
        }
    }

    /** Snapshot without events (periodic and at shutdown). */
    private fun persist(wallNow: Long) {
        val eng = engine ?: return
        if (pendingWrite.isNotEmpty()) {
            // The snapshot must not get ahead of events that are not yet stored.
            record(eng, emptyList())
            return
        }
        EngineStateStore.save(this, eng.snapshot())
        lastPersistMs = wallNow
        updateVisitOpenHint(eng)
    }

    private fun updateVisitOpenHint(eng: VisitEngine) {
        val open = eng.currentStatus().visitId != null
        if (store.visitOpenHint != open) store.visitOpenHint = open
    }

    private fun updateStatusAndNotification() {
        val eng = engine ?: return
        val st = eng.currentStatus()
        val active = sensorsOn && locationMode != null
        val snap = TrackingStatus.Snap(
            trackingActive = active,
            extension = extensionVisitId != null,
            mode = if (sensorsOn) eng.samplingMode() else null,
            state = st.state,
            siteId = st.siteId,
            siteName = st.siteId?.let { siteName(it) },
            insideSinceMs = st.insideSinceMs,
            visitId = st.visitId,
            lastFixMs = lastFixMs,
            activityRecognition = arActive,
            gnss = gnssRegistered,
            outboxWriteFailing = outboxWriteFailing,
            hotspotDropping = hotspotDroppingNow,
        )
        TrackingStatus.current = snap
        val key = "${snap.trackingActive}|${snap.extension}|${snap.state}|${snap.siteId}|${snap.insideSinceMs}"
        if (foreground && key != lastNotifKey) {
            lastNotifKey = key
            Notifications.notify(this, Notifications.ID_TRACKING, Notifications.tracking(this, snap))
        }
    }

    /** Partial wake lock only while a visit is open; always with a timeout; released otherwise. */
    private fun updateWakeLock() {
        val eng = engine
        val wl = wakeLock ?: return
        val need = sensorsOn && eng != null && eng.currentStatus().visitId != null
        try {
            if (need) {
                val now = SystemClock.elapsedRealtime()
                if (!wl.isHeld || now - lastWakeAcquireMs >= WAKE_LOCK_REFRESH_MS) {
                    wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                    lastWakeAcquireMs = now
                }
            } else if (wl.isHeld) {
                wl.release()
            }
        } catch (e: RuntimeException) {
            L.w("wake lock update failed", e)
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        try {
            if (wl.isHeld) wl.release()
        } catch (e: RuntimeException) {
            L.w("wake lock release failed", e)
        }
    }

    // ------------------------------------------------------------------ sync callbacks

    private val syncListener = object : SyncManager.Listener {
        override fun onSitesUpdated(sites: List<Site>) {
            onWorker { applySites(sites) }
        }

        override fun onConfigUpdated(config: AppConfig) {
            onWorker { applyConfig(config) }
        }
    }

    private fun applySites(newSites: List<Site>) {
        sites = newSites
        siteNames = namesOf(newSites)
        engine?.updateSites(newSites)
        if (!stopping) {
            applyMode()
            updateStatusAndNotification()
        }
    }

    /** Engine config is a constructor argument: rebuild the engine and carry its state over. */
    private fun applyConfig(cfg: AppConfig) {
        val old = engine
        if (old != null && cfg.engine != config.engine) {
            val snap = old.snapshot()
            val eng = VisitEngine(cfg.engine, sites)
            try {
                eng.restore(snap)
            } catch (e: RuntimeException) {
                L.w("engine state not carried over", e)
            }
            engine = eng
        }
        config = cfg
        if (!stopping) evaluate(System.currentTimeMillis())
    }
}
