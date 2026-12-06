package com.ec.visits.app.calib

import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.net.wifi.ScanResult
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
import com.ec.visits.app.BuildConfig
import com.ec.visits.app.ConfigStore
import com.ec.visits.app.EngineCompat
import com.ec.visits.app.L
import com.ec.visits.app.Notifications
import com.ec.visits.app.R
import com.ec.visits.app.SecureStore
import com.ec.visits.app.SiteStore
import com.ec.visits.app.SystemProbe
import com.ec.visits.app.core.ActivityStamping
import com.ec.visits.app.core.DeviceUseTracker
import com.ec.visits.app.core.EngineEvents
import com.ec.visits.app.core.GnssMath
import com.ec.visits.app.core.HotspotFilter
import com.ec.visits.app.core.SavedTimebase
import com.ec.visits.app.core.StepBatcher
import com.ec.visits.app.core.Timebase
import com.ec.visits.app.core.TimebasePolicy
import com.ec.visits.app.currentBootCount
import com.ec.visits.engine.Activity
import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.GnssSnapshot
import com.ec.visits.engine.LocationFix
import com.ec.visits.engine.VisitEngine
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
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.time.ZoneId
import java.util.Locale

/**
 * DEBUG BUILDS ONLY: field-calibration recorder. Records raw sensor inputs, the engine's
 * reaction and the tester's labels to a JSON Lines file in the app's external files directory.
 * Uses the same sensor registrations as normal tracking in NEAR mode, regardless of site distance,
 * work window or enrolment. Has its own private engine; writes nothing to the outbox and uploads
 * nothing. Stops by itself after 3 hours.
 */
class CalibrationService : Service() {

    /** One raw activity transition as delivered: boot-relative event time, activity, transition. */
    class RawTransition(val elapsedNanos: Long, val activity: Activity, val detected: String, val transition: String)

    companion object {
        const val ACTION_START = "com.ec.visits.calib.START"
        const val AR_ACTION = "com.ec.visits.calib.ACTIVITY_TRANSITION"
        private const val NOTIF_ID = 3001
        private const val TICK_MS = 30_000L
        private const val GNSS_ENGINE_MIN_MS = 5_000L
        private const val WIFI_SCAN_MIN_MS = 30_000L
        private const val WIFI_RESULT_MAX_AGE_US = 60_000_000L
        private const val AR_REQUEST_CODE = 77
        private const val STEP_LATENCY_US = 5_000_000

        @Volatile
        var recordingFile: File? = null
            private set

        @Volatile
        var lastFile: File? = null
            private set

        @Volatile
        var currentLabel: CalibLabel? = null
            private set

        @Volatile
        private var instance: CalibrationService? = null

        /** F11: lines written per kind in the current (or last) recording. */
        val counts = CalibCounts()

        /** F11: why recording stopped unexpectedly, shown on the screen; null = no error. */
        @Volatile
        var lastError: String? = null
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, CalibrationService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop() {
            val s = instance ?: return
            s.onWorker { s.finish("stopped by user") }
        }

        fun mark(label: CalibLabel) {
            val s = instance ?: return
            s.onWorker { s.writeLabel(label) }
        }

        fun deliverTransitions(list: List<RawTransition>) {
            val s = instance ?: return
            s.onWorker { s.onTransitions(list) }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null

    @Volatile
    private var worker: Handler? = null

    // worker-thread state
    private var writer: BufferedWriter? = null
    private var engine: VisitEngine? = null
    private var timebase: Timebase? = null
    private var startElapsedMs = 0L
    private var fused: FusedLocationProviderClient? = null
    private var gnssRegistered = false
    private var gnssRegisteredAt = 0L
    private var lastGnssEngineMs = 0L
    private var lastScanRequestMs = 0L
    private var wifiRegistered = false
    private var screenRegistered = false
    private var stepRegistered = false
    private var arRequested = false
    private val stepBatcher = StepBatcher()
    private val deviceUse = DeviceUseTracker()
    private var wakeLock: PowerManager.WakeLock? = null
    private var finished = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
        val t = HandlerThread("ec-calibration")
        t.start()
        workerThread = t
        worker = Handler(t.looper)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START || recordingFile != null) return START_NOT_STICKY
        if (!SystemProbe.hasFine(this)) {
            // Must still satisfy startForegroundService() before stopping.
            tryStartForeground()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!tryStartForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        onWorker { begin() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        val h = worker
        if (h != null) {
            h.post { if (writer != null) finishOnWorker("service destroyed") }
        }
        workerThread?.quitSafely()
        super.onDestroy()
    }

    private fun tryStartForeground(): Boolean = try {
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, n)
        }
        true
    } catch (e: RuntimeException) {
        L.w("calibration foreground refused", e)
        false
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 5, Intent(this, CalibrationActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, Notifications.CH_TRACKING)
            .setSmallIcon(R.drawable.ic_stat_tracking)
            .setContentTitle("Calibration recording")
            .setContentText(currentLabel?.text ?: "No label set")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    private fun onWorker(block: () -> Unit) {
        val h = worker ?: return
        h.post {
            try {
                block()
            } catch (e: RuntimeException) {
                L.w("calibration step failed", e)
            }
        }
    }

    // ------------------------------------------------------------------ start / stop

    private fun begin() {
        if (writer != null) return
        val wall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val dir = getExternalFilesDir("calibration") ?: File(filesDir, "calibration")
        dir.mkdirs()
        val file = File(dir, CalibLines.fileName(wall, ZoneId.systemDefault()))
        writer = try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
        } catch (e: IOException) {
            L.w("calibration file not opened", e)
            lastError = "The recording file could not be created (${e.javaClass.simpleName})."
            mainHandler.post { stopSelf() }
            return
        }
        val store = SecureStore.get(this)
        val saved = if (store.timebaseBootCount >= 0) SavedTimebase(store.timebaseOffsetMs, store.timebaseBootCount) else null
        val tb = TimebasePolicy.atServiceStart(saved, currentBootCount(this), wall, elapsed)
        timebase = tb
        startElapsedMs = elapsed
        engine = VisitEngine(ConfigStore.load(this).engine, SiteStore.load(this))
        recordingFile = file
        lastFile = file
        finished = false
        counts.reset()
        lastError = null
        writeLine(
            CalibLines.header(
                now(), wall, BuildConfig.VERSION_NAME, Build.MODEL ?: "", Build.VERSION.SDK_INT,
                tb.wallMinusElapsedMs, SystemProbe.hasStepSensor(this),
            ),
        )
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ECVisits:calibration")
        wl?.setReferenceCounted(false)
        try {
            wl?.acquire(CalibLines.MAX_DURATION_MS + 60_000L)
        } catch (e: RuntimeException) {
            L.w("calibration wake lock failed", e)
        }
        wakeLock = wl
        // F11: the 3-hour stop and the tick are scheduled before any sensor registration, so an
        // unexpected failure there can never leave recording on without its limit.
        worker?.postDelayed(tick, TICK_MS)
        worker?.postDelayed(autoStop, CalibLines.MAX_DURATION_MS)
        try {
            registerLocation()
            registerGnss()
            registerWifi()
            registerScreen()
            registerSteps()
            registerActivity()
        } catch (e: RuntimeException) {
            val msg = "Sensor setup failed (${e.javaClass.simpleName}); recording stopped."
            lastError = msg
            L.w("calibration sensor registration failed", e)
            finish("sensor registration failed: ${e.javaClass.simpleName}")
        }
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (writer == null) return
            try {
                if (CalibLines.shouldAutoStop(startElapsedMs, SystemClock.elapsedRealtime())) {
                    finish("3 hour limit")
                    return
                }
                val eng = engine
                if (eng != null) feedEngine("tick", eng.onTick(now()))
                maybeScanWifi()
                flushSteps()
                writer?.flush()
            } catch (e: IOException) {
                L.w("calibration flush failed", e)
            } catch (e: RuntimeException) {
                L.w("calibration tick failed", e)
            }
            if (writer != null) worker?.postDelayed(this, TICK_MS)
        }
    }

    private val autoStop = Runnable { finish("3 hour limit") }

    private fun finish(reason: String) {
        if (writer == null) return
        finishOnWorker(reason)
        mainHandler.post {
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (e: RuntimeException) {
                L.w("calibration stopForeground failed", e)
            }
            stopSelf()
        }
    }

    private fun finishOnWorker(reason: String) {
        if (finished) return
        finished = true
        worker?.removeCallbacks(tick)
        worker?.removeCallbacks(autoStop)
        worker?.removeCallbacks(stepFlush)
        try {
            fused?.removeLocationUpdates(locationCallback)
        } catch (e: RuntimeException) {
            L.w("calibration location removal failed", e)
        }
        if (gnssRegistered) {
            try {
                (getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.unregisterGnssStatusCallback(gnssCallback)
            } catch (e: RuntimeException) {
                L.w("calibration GNSS removal failed", e)
            }
            gnssRegistered = false
        }
        if (wifiRegistered) {
            safeUnregister(wifiReceiver)
            wifiRegistered = false
        }
        if (screenRegistered) {
            safeUnregister(screenReceiver)
            screenRegistered = false
        }
        if (stepRegistered) {
            try {
                (getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.unregisterListener(stepListener)
            } catch (e: RuntimeException) {
                L.w("calibration step removal failed", e)
            }
            stepRegistered = false
        }
        if (arRequested) {
            try {
                ActivityRecognition.getClient(this).removeActivityTransitionUpdates(arPendingIntent())
            } catch (e: RuntimeException) {
                L.w("calibration activity removal failed", e)
            }
            arRequested = false
        }
        writeLine(CalibLines.stop(now(), System.currentTimeMillis(), reason))
        try {
            writer?.flush()
            writer?.close()
        } catch (e: IOException) {
            L.w("calibration file close failed", e)
        }
        writer = null
        recordingFile = null
        currentLabel = null
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (e: RuntimeException) {
            L.w("calibration wake lock release failed", e)
        }
    }

    private fun safeUnregister(r: BroadcastReceiver) {
        try {
            unregisterReceiver(r)
        } catch (e: RuntimeException) {
            L.w("calibration receiver removal failed", e)
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun now(): Long = timebase?.fromElapsedMs(SystemClock.elapsedRealtime()) ?: System.currentTimeMillis()

    private fun writeLine(s: String) {
        val w = writer ?: return
        try {
            w.write(s)
            w.write("\n")
        } catch (e: IOException) {
            L.w("calibration write failed", e)
        }
    }

    private fun writeLabel(label: CalibLabel) {
        if (writer == null) return
        currentLabel = label
        writeLine(CalibLines.label(now(), System.currentTimeMillis(), label))
        counts.add(CalibCounts.Kind.LABEL)
        try {
            writer?.flush()
        } catch (e: IOException) {
            L.w("calibration flush failed", e)
        }
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            nm?.notify(NOTIF_ID, notification())
        } catch (e: RuntimeException) {
            L.w("calibration notification update failed", e)
        }
    }

    private fun eventName(e: EngineEvent): String = when (e) {
        is EngineEvent.Transition -> "TRANSITION:" + e.kind.name
        is EngineEvent.VisitClosed -> "VISIT_CLOSED:" + e.summary.status.name
        else -> EngineEvents.wireType(e)
    }

    /** Writes the engine state after one input. The events are only recorded, never queued for upload. */
    private fun feedEngine(input: String, events: List<EngineEvent>) {
        val eng = engine ?: return
        val st = eng.currentStatus()
        writeLine(
            CalibLines.engine(
                now(), System.currentTimeMillis(), input, st.state.name, st.siteId, st.visitId, st.score,
                eng.samplingMode().name, st.insideSinceMs, st.lastInsideEvidenceMs, events.map { eventName(it) },
                EngineDebug.snapshot(eng),
            ),
        )
    }

    // ------------------------------------------------------------------ location (NEAR mode request)

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (loc in result.locations) onFix(loc)
        }
    }

    private fun registerLocation() {
        val looper = workerThread?.looper ?: return
        val client = LocationServices.getFusedLocationProviderClient(this)
        fused = client
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L).setMinUpdateIntervalMillis(2_000L).build()
        try {
            client.requestLocationUpdates(req, locationCallback, looper)
        } catch (e: SecurityException) {
            L.w("calibration location refused", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun onFix(loc: Location) {
        val eng = engine ?: return
        val tb = timebase ?: return
        if (writer == null) return
        val ns = loc.elapsedRealtimeNanos
        val tFix = if (ns > 0L) tb.fromElapsedNanos(ns) else now()
        val mock = if (Build.VERSION.SDK_INT >= 31) loc.isMock else loc.isFromMockProvider
        val acc: Float? = if (loc.hasAccuracy()) loc.accuracy else null
        writeLine(
            CalibLines.fix(
                tFix, System.currentTimeMillis(), loc.time, loc.latitude, loc.longitude,
                acc, if (loc.hasSpeed()) loc.speed else null, loc.hasSpeed(), loc.provider, mock,
            ),
        )
        counts.add(CalibCounts.Kind.FIX)
        val fix = LocationFix(tFix, loc.latitude, loc.longitude, acc ?: 50f, if (loc.hasSpeed()) loc.speed else null, mock)
        feedEngine("fix", eng.onLocation(fix))
        maybeScanWifi()
    }

    // ------------------------------------------------------------------ GNSS

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            onGnss(status)
        }
    }

    private fun registerGnss() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val h = worker ?: return
        gnssRegistered = try {
            lm.registerGnssStatusCallback(gnssCallback, h)
        } catch (e: RuntimeException) {
            false
        }
        if (gnssRegistered) gnssRegisteredAt = SystemClock.elapsedRealtime()
    }

    private fun onGnss(status: GnssStatus) {
        val eng = engine ?: return
        if (writer == null) return
        val n = status.satelliteCount
        val used = BooleanArray(n) { status.usedInFix(it) }
        val cn0 = FloatArray(n) { status.getCn0DbHz(it) }
        writeLine(CalibLines.gnss(now(), System.currentTimeMillis(), cn0, used))
        counts.add(CalibCounts.Kind.GNSS)
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed - lastGnssEngineMs < GNSS_ENGINE_MIN_MS) return
        val s = GnssMath.snapshotFor(
            used, cn0, elapsed - gnssRegisteredAt, nearOrInside = true,
            locationEnabled = SystemProbe.locationEnabled(this),
        ) ?: return
        lastGnssEngineMs = elapsed
        val tb = timebase ?: return
        feedEngine("gnss", eng.onGnss(GnssSnapshot(tb.fromElapsedMs(elapsed), s.usedSatellites, s.avgCn0DbHzTop4)))
    }

    // ------------------------------------------------------------------ Wi-Fi (scan results only)

    private val wifiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                if (intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)) onWifiResults()
            } catch (e: RuntimeException) {
                L.w("calibration wifi failed", e)
            }
        }
    }

    private fun registerWifi() {
        val h = worker ?: return
        try {
            ContextCompat.registerReceiver(
                this, wifiReceiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                null, h, ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            wifiRegistered = true
        } catch (e: RuntimeException) {
            L.w("calibration wifi receiver failed", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun maybeScanWifi() {
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed - lastScanRequestMs < WIFI_SCAN_MIN_MS) return
        lastScanRequestMs = elapsed
        try {
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.startScan()
        } catch (e: RuntimeException) {
            L.d("calibration wifi scan request failed")
        }
    }

    private fun onWifiResults() {
        val eng = engine ?: return
        val tb = timebase ?: return
        if (writer == null) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val results: List<ScanResult> = try {
            wm.scanResults ?: emptyList()
        } catch (e: SecurityException) {
            return
        }
        val nowUs = SystemClock.elapsedRealtime() * 1000L
        val rows = ArrayList<WifiRow>()
        val aps = ArrayList<WifiObservation>()
        var newestUs = 0L
        for (r in results) {
            val bssid: String = r.BSSID ?: continue
            if (nowUs - r.timestamp > WIFI_RESULT_MAX_AGE_US) continue
            if (r.timestamp > newestUs) newestUs = r.timestamp
            val b = bssid.lowercase(Locale.ROOT)
            rows.add(WifiRow(b, r.level, r.frequency))
            aps.add(WifiObservation(b, r.level))
        }
        val scanMs = if (newestUs > 0L && newestUs <= nowUs) tb.fromElapsedMicros(newestUs) else tb.fromElapsedMicros(nowUs)
        writeLine(CalibLines.wifi(scanMs, System.currentTimeMillis(), rows))
        counts.add(CalibCounts.Kind.WIFI)
        // The engine gets the same view as in tracking: remembered hotspots removed.
        val filtered = HotspotFilter.filter(aps, null, SecureStore.get(this).hotspotBssids)
        feedEngine("wifi", eng.onWifi(WifiScan(scanMs, filtered)))
    }

    // ------------------------------------------------------------------ screen on / unlock

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                val action = intent.action ?: return
                val change = when (action) {
                    Intent.ACTION_SCREEN_ON -> deviceUse.onScreenOn(isKeyguardLocked())
                    Intent.ACTION_USER_PRESENT -> deviceUse.onUserPresent()
                    Intent.ACTION_SCREEN_OFF -> deviceUse.onScreenOff()
                    else -> null
                }
                val name = action.substringAfterLast('.')
                onScreen(name, change)
            } catch (e: RuntimeException) {
                L.w("calibration screen update failed", e)
            }
        }
    }

    private fun registerScreen() {
        val h = worker ?: return
        val filter = IntentFilter()
        filter.addAction(Intent.ACTION_SCREEN_ON)
        filter.addAction(Intent.ACTION_SCREEN_OFF)
        filter.addAction(Intent.ACTION_USER_PRESENT)
        try {
            ContextCompat.registerReceiver(this, screenReceiver, filter, null, h, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenRegistered = true
        } catch (e: RuntimeException) {
            L.w("calibration screen receiver failed", e)
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        onScreen("START", deviceUse.onStart(pm?.isInteractive ?: false, isKeyguardLocked()))
    }

    private fun isKeyguardLocked(): Boolean =
        (getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked ?: false

    private fun onScreen(event: String, change: Boolean?) {
        val eng = engine ?: return
        if (writer == null) return
        val t = now()
        writeLine(CalibLines.screen(t, System.currentTimeMillis(), event, change))
        if (change != null) feedEngine("device_use", EngineCompat.deviceUse(eng, t, change))
    }

    // ------------------------------------------------------------------ step detector

    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            try {
                val tb = timebase ?: return
                if (writer == null) return
                writeLine(CalibLines.step(now(), System.currentTimeMillis(), event.timestamp, tb.fromElapsedNanos(event.timestamp)))
                counts.add(CalibCounts.Kind.STEP)
                stepBatcher.add(event.timestamp, 1)
                flushSteps()
            } catch (e: RuntimeException) {
                L.w("calibration step failed", e)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private val stepFlush = Runnable {
        try {
            flushSteps()
        } catch (e: RuntimeException) {
            L.w("calibration step flush failed", e)
        }
    }

    private fun flushSteps() {
        val eng = engine ?: return
        val tb = timebase ?: return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val batch = stepBatcher.flushIfDue(nowNs)
        if (batch != null) {
            feedEngine("steps", EngineCompat.steps(eng, tb.fromElapsedNanos(batch.stampNanos), batch.steps))
            return
        }
        val wait = stepBatcher.delayUntilDueNanos(nowNs) ?: return
        val h = worker ?: return
        h.removeCallbacks(stepFlush)
        h.postDelayed(stepFlush, wait / 1_000_000L + 1L)
    }

    private fun registerSteps() {
        if (!SystemProbe.hasActivityRecognition(this)) return
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) ?: return
        val h = worker ?: return
        stepRegistered = try {
            sm.registerListener(stepListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, STEP_LATENCY_US, h)
        } catch (e: RuntimeException) {
            false
        }
    }

    // ------------------------------------------------------------------ activity transitions

    private fun arPendingIntent(): PendingIntent {
        val i = Intent(this, CalibActivityReceiver::class.java).setAction(AR_ACTION)
        val mutability = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(this, AR_REQUEST_CODE, i, PendingIntent.FLAG_UPDATE_CURRENT or mutability)
    }

    private fun registerActivity() {
        if (!SystemProbe.hasActivityRecognition(this)) return
        val transitions = ArrayList<ActivityTransition>()
        for (t in intArrayOf(DetectedActivity.IN_VEHICLE, DetectedActivity.WALKING, DetectedActivity.RUNNING, DetectedActivity.STILL)) {
            transitions.add(
                ActivityTransition.Builder()
                    .setActivityType(t)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                    .build(),
            )
        }
        try {
            ActivityRecognition.getClient(this).requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), arPendingIntent())
            arRequested = true
        } catch (e: SecurityException) {
            L.w("calibration activity transitions refused", e)
        }
    }

    private fun onTransitions(list: List<RawTransition>) {
        val tb = timebase ?: return
        if (writer == null) return
        val arrival = now()
        for (r in list) {
            writeLine(CalibLines.activity(arrival, System.currentTimeMillis(), r.detected, r.transition, tb.fromElapsedNanos(r.elapsedNanos)))
            counts.add(CalibCounts.Kind.ACTIVITY)
        }
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val enters = list.filter { it.transition == "ENTER" }.map { Pair(it.elapsedNanos, it.activity) }
        for (s in ActivityStamping.stampAllWithEventTime(enters, nowNs)) {
            val eng = engine ?: return
            feedEngine(
                "activity",
                EngineCompat.activity(eng, tb.fromElapsedNanos(s.stampNanos), s.value, tb.fromElapsedNanos(s.eventNanos)),
            )
        }
    }
}
