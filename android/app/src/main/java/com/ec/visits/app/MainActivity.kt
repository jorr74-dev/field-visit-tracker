package com.ec.visits.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.content.pm.PackageManager
import com.ec.visits.app.core.EnrolMessages
import com.ec.visits.app.core.EnrolRules
import com.ec.visits.app.core.EnrollResponse
import com.ec.visits.app.core.PermissionFlow
import com.ec.visits.app.core.StatusText
import com.ec.visits.app.core.TimeUtil
import com.ec.visits.app.core.TrackingPolicy
import com.ec.visits.app.core.UrlRules
import com.ec.visits.engine.Json
import com.ec.visits.engine.TrackerState
import java.time.ZoneId
import java.util.Date

/** Single activity: enrolment, permission walk-through, status, "what this app records". */
class MainActivity : Activity() {

    private enum class Screen { ENROL, PERMISSIONS, STATUS, ABOUT }

    private class Step(
        val key: String,
        val title: String,
        val reason: String,
        val required: Boolean,
        val granted: Boolean,
        val available: Boolean,
    )

    private class StatusData(
        val visits: List<VisitLog.Entry>,
        val pending: Int,
        val warnings: List<String>,
        val latestRejection: Diagnostics.Rejection?,
    )

    companion object {
        private const val REQ_PERMS = 7
        private const val BG = 0xFF101418.toInt()
        private const val CARD = 0xFF1C252D.toInt()
        private const val FG = 0xFFEDEDED.toInt()
        private const val MUTED = 0xFFB0B8C0.toInt()
        private const val WARN = 0xFFFFC857.toInt()
        private const val FULL_REFRESH_MS = 10_000L
        private const val SWITCHED_OFF_NOTE = StatusText.SWITCHED_OFF_TEXT + ", so nothing is recorded at the moment."
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var store: SecureStore
    private var screen: Screen? = null
    private var forceEnrol = false
    private var showAbout = false
    private var lastRequestedStep: String? = null

    /** F8: the rep confirmed that unsent data from the previous enrolment may be discarded. */
    private var discardConfirmed = false

    private var headlineView: TextView? = null
    private var timerView: TextView? = null
    private var dynamicBox: LinearLayout? = null
    private var lastFullRefreshMs = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (screen == Screen.STATUS) {
                updateHeadline()
                if (System.currentTimeMillis() - lastFullRefreshMs >= FULL_REFRESH_MS) refreshDynamic()
            }
            ui.postDelayed(this, 1_000L)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(BG)
        store = SecureStore.get(this)
        Notifications.ensureChannels(this)
        SyncManager.init(this)
        route()
    }

    override fun onResume() {
        super.onResume()
        val app = applicationContext
        Background.run {
            HealthMonitor.check(app)
            // Start (or re-arm) tracking whenever the rep opens the app inside work hours. The app is
            // in the foreground here, so the background-start restriction does not apply.
            val st = SecureStore.get(app)
            val cfg = ConfigStore.load(app)
            if (st.isEnrolled) {
                SyncManager.init(app)
                // Switched off by the manager: re-check config when the app is opened (throttled to
                // once a minute); otherwise the usual 6-hour refresh applies.
                SyncManager.requestRefreshIfOlderThan(if (cfg.trackingEnabled) 6L * 3_600_000L else 60_000L)
            }
            val inWindow = cfg.window.isInWindow(System.currentTimeMillis(), ZoneId.systemDefault())
            if (st.isEnrolled && cfg.trackingEnabled && inWindow &&
                SystemProbe.hasFine(app) && SystemProbe.hasBackground(app)
            ) {
                ServiceStarter.startIfAppropriate(app, "app_resumed")
            }
        }
        route()
        ui.removeCallbacks(ticker)
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showAbout = false
        route()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Keep typed text on the enrolment screen; everything else re-renders for the new width.
        if (screen != Screen.ENROL) render(true)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (showAbout) {
            showAbout = false
            route()
            return
        }
        if (forceEnrol && store.isEnrolled) {
            forceEnrol = false
            route()
            return
        }
        super.onBackPressed()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            val key = lastRequestedStep
            val relevant = key?.let { PermissionFlow.permissionFor(it) }
            if (key != null && relevant != null) {
                for (i in permissions.indices) {
                    if (permissions[i] != relevant || i >= grantResults.size) continue
                    val granted = grantResults[i] == PackageManager.PERMISSION_GRANTED
                    // Denied with no rationale available: Android will not show its dialog again.
                    val blocked = PermissionFlow.isBlocked(granted, shouldShowRequestPermissionRationale(relevant))
                    store.setStepBlocked(key, blocked)
                }
            }
            val app = applicationContext
            Background.run { HealthMonitor.check(app) }
            route()
        }
    }

    // ------------------------------------------------------------------ routing

    private fun decideScreen(): Screen = when {
        showAbout -> Screen.ABOUT
        forceEnrol || !store.isEnrolled -> Screen.ENROL
        // Tracking switched off for this account: no permission walk-through needed.
        !ConfigStore.load(this).trackingEnabled -> Screen.STATUS
        nextPermissionStep() != null -> Screen.PERMISSIONS
        else -> Screen.STATUS
    }

    private fun route() {
        render(false)
    }

    private fun render(force: Boolean) {
        val next = decideScreen()
        if (!force && next == Screen.ENROL && screen == Screen.ENROL) return // do not wipe typed text
        val previous = screen
        screen = next
        headlineView = null
        timerView = null
        dynamicBox = null
        when (next) {
            Screen.ENROL -> renderEnrol()
            Screen.PERMISSIONS -> renderPermissions()
            Screen.STATUS -> {
                renderStatus()
                if (previous != Screen.STATUS) startTrackingInBackground()
            }
            Screen.ABOUT -> renderAbout()
        }
    }

    private fun startTrackingInBackground() {
        val app = applicationContext
        Background.run { ServiceStarter.startIfAppropriate(app, "app_opened") }
    }

    // ------------------------------------------------------------------ view helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun newPage(): LinearLayout {
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(BG)
        scroll.isFillViewport = true
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val widthDp = resources.configuration.screenWidthDp
        val side = if (widthDp > 900) dp((widthDp - 840) / 2) else dp(24)
        col.setPadding(side, dp(24), side, dp(40))
        scroll.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
        return col
    }

    private fun text(parent: LinearLayout, s: String, sizeSp: Float = 18f, bold: Boolean = false, color: Int = FG): TextView {
        val tv = TextView(this)
        tv.text = s
        tv.textSize = sizeSp
        tv.setTextColor(color)
        if (bold) tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        tv.setPadding(0, dp(6), 0, dp(6))
        parent.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return tv
    }

    private fun button(parent: LinearLayout, label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 20f
        b.isAllCaps = false
        b.minHeight = dp(64)
        b.minimumHeight = dp(64)
        b.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(10)
        parent.addView(b, lp)
        return b
    }

    private fun input(parent: LinearLayout, hint: String, value: String, type: Int): EditText {
        val e = EditText(this)
        e.hint = hint
        e.setText(value)
        e.textSize = 20f
        e.setTextColor(FG)
        e.setHintTextColor(MUTED)
        e.setSingleLine(true)
        e.inputType = type
        e.minHeight = dp(60)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(8)
        parent.addView(e, lp)
        return e
    }

    private fun card(parent: LinearLayout): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.setColor(CARD)
        bg.cornerRadius = dp(12).toFloat()
        c.background = bg
        c.setPadding(dp(20), dp(16), dp(20), dp(20))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(16)
        parent.addView(c, lp)
        return c
    }

    private fun timeText(ms: Long): String = android.text.format.DateFormat.getTimeFormat(this).format(Date(ms))

    // ------------------------------------------------------------------ 1. enrolment

    private fun renderEnrol() {
        val col = newPage()
        val again = store.needsReenrol || forceEnrol
        text(col, if (again) "Enrol this tablet again" else "Set up this tablet", 30f, true)
        if (store.needsReenrol) {
            text(
                col,
                store.reenrolReason
                    ?: (
                        "The server no longer accepts this tablet. Ask your manager for a new one-time code. " +
                            "Visits recorded in the meantime stay on the tablet and are sent after enrolment."
                        ),
                18f, false, WARN,
            )
        } else {
            text(col, "Enter the server address and the one-time code your manager gave you.")
        }
        val url = input(
            col, "Server address (https://...)", store.serverUrl ?: "https://",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        val code = input(
            col, "One-time code", "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        )
        val label = input(
            col, "Tablet name, for example: Galaxy Tab - North route", store.deviceLabel ?: (Build.MODEL ?: ""),
            InputType.TYPE_CLASS_TEXT,
        )
        val msg = text(col, "", 18f, false, WARN)
        val enrolButton = button(col, "Enrol") {}
        enrolButton.setOnClickListener {
            doEnrol(url.text.toString(), code.text.toString(), label.text.toString(), msg, enrolButton)
        }
        if (forceEnrol && store.isEnrolled && !store.needsReenrol) {
            button(col, "Cancel") {
                forceEnrol = false
                route()
            }
        }
        button(col, "What this app records") {
            showAbout = true
            route()
        }
        // Debug builds only: calibration needs no enrolment.
        if (CalibrationEntry.available) button(col, "Calibration") { CalibrationEntry.open(this) }
    }

    private fun doEnrol(urlIn: String, codeIn: String, labelIn: String, msg: TextView, btn: Button) {
        val base = when (val check = UrlRules.normalize(urlIn, BuildConfig.ALLOW_CLEARTEXT)) {
            is UrlRules.Result.Ok -> check.baseUrl
            is UrlRules.Result.Bad -> {
                msg.text = check.reason
                return
            }
        }
        val code = codeIn.trim()
        if (code.isEmpty()) {
            msg.text = "Enter the one-time code."
            return
        }
        val label = labelIn.trim().ifEmpty { "Tablet" }.take(100)
        btn.isEnabled = false
        // F8: re-enrolment with unsent data from the previous enrolment: confirm first.
        if (store.deviceId != null && !discardConfirmed) {
            msg.text = "Checking this tablet..."
            val ctx = applicationContext
            Background.run {
                val pending = try {
                    Outbox.get(ctx).pendingCount()
                } catch (e: RuntimeException) {
                    0
                }
                val openVisit = EngineStateStore.load(ctx)?.visit != null
                ui.post {
                    if (isDestroyed) return@post
                    if (pending <= 0 && !openVisit) {
                        discardConfirmed = true
                        doEnrol(urlIn, codeIn, labelIn, msg, btn)
                        return@post
                    }
                    msg.text = ""
                    btn.isEnabled = true
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Unsent data on this tablet")
                        .setMessage(EnrolRules.discardWarning(pending, openVisit, store.repName))
                        .setPositiveButton("Continue") { _, _ ->
                            discardConfirmed = true
                            doEnrol(urlIn, codeIn, labelIn, msg, btn)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            return
        }
        msg.text = "Contacting the server..."
        val body = Json.write(
            linkedMapOf<String, Any?>(
                "enroll_code" to code,
                "device_label" to label,
                "app_version" to BuildConfig.VERSION_NAME,
            ),
        )
        val app = applicationContext
        Thread {
            val r = Http.request("POST", "$base/api/v1/device/enroll", null, body)
            val parsed = if (r.ok) EnrollResponse.parse(r.body) else null
            val error: String? = when {
                parsed != null -> {
                    val oldDeviceId = store.deviceId
                    val oldRepId = store.repId
                    // F8: a different rep (or one that cannot be proven the same) never inherits the
                    // previous enrolment's rows: discard them BEFORE the new token exists.
                    val discardOk = if (EnrolRules.isDifferentRep(oldDeviceId, oldRepId, parsed.repId)) {
                        TrackingService.discardPreviousEnrolment(app)
                    } else {
                        true
                    }
                    if (!discardOk) {
                        "The previous rep's data could not be cleared, so this enrolment was not saved. " +
                            "Restart the tablet and enrol with a new code."
                    } else if (store.saveToken(parsed.token)) {
                        // New device id or a different rep: the first sites fetch must be a full one.
                        if (EnrolRules.needsFullSiteFetch(oldDeviceId, oldRepId, parsed.deviceId, parsed.repId)) {
                            store.sitesVersion = -1L
                        }
                        store.serverUrl = base
                        store.deviceId = parsed.deviceId
                        store.repId = parsed.repId
                        store.repName = parsed.repName
                        store.deviceLabel = label
                        store.needsReenrol = false
                        store.reenrolReason = null
                        store.lastSyncError = null
                        store.lastRefreshMs = 0L
                        null
                    } else {
                        "This tablet could not store its key securely. Try again or restart the tablet."
                    }
                }
                else -> EnrolMessages.forFailure(r.code, r.error, r.body)
            }
            if (error == null) {
                SyncManager.init(app)
                SyncManager.requestRefresh(true)
                SyncManager.requestSync(true)
                Heartbeat.ensureScheduled(app)
                HealthMonitor.check(app)
            }
            ui.post {
                discardConfirmed = false
                if (!isDestroyed) {
                    btn.isEnabled = true
                    if (error != null) {
                        msg.text = error
                    } else {
                        forceEnrol = false
                        render(true)
                    }
                }
            }
        }.start()
    }

    // ------------------------------------------------------------------ 2. permissions

    private fun steps(): List<Step> {
        val list = ArrayList<Step>()
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(
                Step(
                    "notifications", "Notifications",
                    "Android needs to show a \"Visit tracking is on\" notice while tracking runs. " +
                        "The app also uses a notification to ask which store you were in when two accounts share a building.",
                    false, SystemProbe.hasNotificationPermission(this), true,
                ),
            )
        }
        list.add(
            Step(
                "fine", "Precise location",
                "Used to tell when you arrive at an account's property and when you go inside. " +
                    "Choose \"Precise\" and \"While using the app\". Location is only used during work hours.",
                true, SystemProbe.hasFine(this), true,
            ),
        )
        if (Build.VERSION.SDK_INT >= 29) {
            list.add(
                Step(
                    "activity", "Physical activity",
                    "Lets the app tell driving from walking, so driving past an account is not counted as a visit.",
                    false, SystemProbe.hasActivityRecognition(this), true,
                ),
            )
            list.add(
                Step(
                    "background", "Location all the time",
                    "On the next screen choose \"Allow all the time\". Android needs this so visits are recorded " +
                        "when the screen is off or you are using another app. Tracking still stops outside work hours.",
                    true, SystemProbe.hasBackground(this), SystemProbe.hasFine(this),
                ),
            )
        }
        list.add(
            Step(
                "battery", "Battery: no restrictions",
                "Lets tracking start by itself when work hours begin each morning (Android blocks that for " +
                    "apps with battery optimisation on), and stops Android from pausing tracking during the day. " +
                    "Without it visits can be missed.",
                true, SystemProbe.batteryOptExempt(this), true,
            ),
        )
        return list
    }

    private fun nextPermissionStep(): Step? {
        val skipped = store.skippedSteps
        return steps().firstOrNull { !it.granted && !skipped.contains(it.key) }
    }

    private fun renderPermissions() {
        val all = steps()
        val step = nextPermissionStep()
        if (step == null) {
            render(true)
            return
        }
        val skipped = store.skippedSteps
        val col = newPage()
        text(col, "Permissions", 30f, true)
        text(col, "Step ${all.indexOfFirst { it.key == step.key } + 1} of ${all.size}. Tracking starts only when precise location and \"Allow all the time\" are both allowed.", 18f, false, MUTED)
        for (s in all) {
            val state = when {
                s.granted -> "Allowed"
                skipped.contains(s.key) -> "Skipped"
                else -> "Missing"
            }
            val need = when {
                s.key == "battery" -> " (needed so tracking starts by itself)"
                s.required -> " (needed for tracking)"
                else -> " (recommended)"
            }
            text(col, "$state: ${s.title}$need", 18f)
        }
        val blockedSteps = store.blockedSteps
        for (s in all) if (s.granted && blockedSteps.contains(s.key)) store.setStepBlocked(s.key, false)
        val blocked = blockedSteps.contains(step.key) && !step.granted
        val c = card(col)
        text(c, step.title, 26f, true)
        text(c, step.reason, 19f)
        if (!step.available) {
            text(c, "Allow precise location first.", 18f, false, WARN)
        } else if (blocked) {
            text(c, "Android will not show this question again. Change it in the app settings instead:", 18f, false, WARN)
            text(c, PermissionFlow.settingsPath(step.key), 19f, true)
            button(c, "Open app settings") { openAppSettings() }
        } else {
            button(c, "Allow") { requestStep(step) }
        }
        button(c, "Not now") {
            store.skipStep(step.key)
            route()
        }
        if (!blocked) button(c, "Open app settings") { openAppSettings() }
    }

    private fun requestStep(step: Step) {
        lastRequestedStep = step.key
        when (step.key) {
            "notifications" -> if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_PERMS)
            }
            "fine" -> requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_PERMS,
            )
            "activity" -> if (Build.VERSION.SDK_INT >= 29) {
                requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), REQ_PERMS)
            }
            "background" -> if (Build.VERSION.SDK_INT >= 29) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_PERMS)
            }
            "battery" -> requestBatteryExemption()
            else -> Unit
        }
    }

    private fun requestBatteryExemption() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: ActivityNotFoundException) {
                openAppSettings()
            }
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (e: ActivityNotFoundException) {
            L.w("app settings screen not available", e)
        }
    }

    // ------------------------------------------------------------------ 3. status

    private fun renderStatus() {
        val col = newPage()
        val name = store.repName
        text(col, if (name.isNullOrBlank()) "Field visit tracker" else "Field visit tracker - $name", 18f, false, MUTED)
        headlineView = text(col, "", 36f, true)
        timerView = text(col, "", 28f)
        val cfg = ConfigStore.load(this)
        if (cfg.trackingEnabled) {
            text(col, "Work hours: ${cfg.window.describe()} (this tablet's time)", 18f, false, MUTED)
        } else {
            text(col, StatusText.SWITCHED_OFF_TEXT, 22f, false, WARN)
            text(
                col,
                "Nothing is being recorded. Anything recorded earlier is still being sent; the app checks with the server " +
                    "every few hours and each time you open it.",
                18f, false, MUTED,
            )
        }
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        col.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dynamicBox = box
        button(col, "Send now") {
            val app = applicationContext
            Background.run {
                SyncManager.init(app)
                SyncManager.requestSync(true)
            }
            lastFullRefreshMs = 0L
        }
        button(col, "Check permissions") {
            store.clearSkippedSteps()
            route()
        }
        button(col, "What this app records") {
            showAbout = true
            route()
        }
        updateHeadline()
        refreshDynamic()
    }

    private fun updateHeadline() {
        val h = headlineView ?: return
        val s = TrackingStatus.current
        val now = System.currentTimeMillis()
        val cfg = ConfigStore.load(this)
        val inWindow = cfg.window.isInWindow(now, ZoneId.systemDefault())
        h.text = StatusText.headline(s.trackingActive, inWindow, s.state, s.siteName, cfg.trackingEnabled)
        val t = timerView ?: return
        val since = s.insideSinceMs
        if (s.trackingActive && s.state == TrackerState.INSIDE && since != null) {
            t.text = "Inside for ${StatusText.clock(now - since)}"
            t.visibility = View.VISIBLE
        } else {
            t.text = ""
            t.visibility = View.GONE
        }
    }

    private fun refreshDynamic() {
        lastFullRefreshMs = System.currentTimeMillis()
        val app = applicationContext
        Background.run {
            val start = TimeUtil.startOfDayMs(System.currentTimeMillis(), ZoneId.systemDefault())
            val visits = try {
                VisitLog.get(app).since(start)
            } catch (e: RuntimeException) {
                emptyList()
            }
            val pending = try {
                Outbox.get(app).pendingCount()
            } catch (e: RuntimeException) {
                -1
            }
            val latest = try {
                Diagnostics.get(app).latestRejection()
            } catch (e: RuntimeException) {
                null
            }
            val data = StatusData(visits, pending, HealthWarnings.collect(app), latest)
            ui.post {
                if (!isDestroyed && screen == Screen.STATUS) fillDynamic(data)
            }
        }
    }

    private fun fillDynamic(d: StatusData) {
        val box = dynamicBox ?: return
        box.removeAllViews()
        val s = TrackingStatus.current
        val now = System.currentTimeMillis()
        val cfg = ConfigStore.load(this)
        // When switched off, "not running during work hours" is expected, not a problem.
        val inWindow = cfg.trackingEnabled && cfg.window.isInWindow(now, ZoneId.systemDefault())

        if (d.warnings.isNotEmpty() || (!s.trackingActive && inWindow)) {
            val c = card(box)
            text(c, "Needs attention", 22f, true, WARN)
            if (!s.trackingActive && inWindow) text(c, "- Tracking is not running during work hours.", 18f)
            for (w in d.warnings) text(c, "- $w", 18f)
            if (store.needsReenrol) {
                button(c, "Enrol again") {
                    forceEnrol = true
                    render(true)
                }
            }
            val permsOk = SystemProbe.hasFine(this) && SystemProbe.hasBackground(this)
            if (!s.trackingActive && inWindow && permsOk) {
                button(c, "Start tracking") { startTrackingInBackground() }
            }
        }

        for (v in d.visits) {
            if (!v.ambiguous || v.confirmedSiteId != null || v.status == VisitLog.STATUS_OPEN || v.candidates.size < 2) continue
            val c = card(box)
            text(c, "Which store were you in?", 24f, true)
            text(c, "Stop that started at ${timeText(v.lotArriveMs)}. Tap the store:", 18f, false, MUTED)
            for (choice in v.candidates) {
                button(c, choice.name) { confirmVisit(v.visitId, choice.siteId, choice.name) }
            }
        }

        text(box, "Today's visits", 24f, true)
        if (d.visits.isEmpty()) {
            text(box, "No visits recorded today.", 18f, false, MUTED)
        } else {
            for (v in d.visits) {
                val inside = if (v.status == VisitLog.STATUS_OPEN) {
                    val since = s.insideSinceMs
                    when {
                        s.visitId != v.visitId -> "left open when tracking stopped (not closed by the app)"
                        since != null -> "inside now"
                        else -> "on the lot"
                    }
                } else {
                    "inside " + StatusText.minutes(v.insideSeconds)
                }
                val label = StatusText.visitStatus(v.status, v.ambiguous, v.confirmedSiteId != null)
                text(box, "${timeText(v.lotArriveMs)}  ${v.siteName}\n    $inside  -  $label", 19f)
            }
        }

        text(box, "Sending", 24f, true)
        text(box, if (d.pending >= 0) "Waiting to send: ${d.pending} events" else "Waiting to send: unknown", 18f)
        val last = store.lastSyncMs
        text(box, "Last sent: " + (if (last > 0L) timeText(last) else "not yet"), 18f)
        val err = store.lastSyncError
        if (err != null) text(box, "Last problem: $err", 18f, false, WARN)

        text(box, "Diagnostics", 24f, true)
        val openId = store.openAtStopVisitId
        if (openId != null && now - store.openAtStopMs < 3L * 86_400_000L) {
            val site = store.openAtStopSiteName ?: "an account"
            text(
                box,
                "A visit at $site was still open when tracking stopped at ${timeText(store.openAtStopMs)}. " +
                    "The app did not close it; it is finished only when tracking resumes and sees you leave or a gap.",
                18f, false, WARN,
            )
        }
        val rejected = store.rejectedTotal
        text(box, "Events refused by the server so far: $rejected", 18f, false, MUTED)
        val latest = d.latestRejection
        if (latest != null) {
            text(
                box,
                "Latest refusal (${timeText(latest.tMs)}, ${latest.eventType}): ${latest.reason}",
                18f, false, MUTED,
            )
        }
        val skew = store.clockSkewMs
        if (skew != Long.MIN_VALUE) {
            val secs = String.format(java.util.Locale.US, "%+.1f", skew / 1000.0)
            text(
                box,
                "Tablet clock vs location time: $secs s (measured ${timeText(store.clockSkewAtMs)})",
                18f, false, if (Math.abs(skew) > 60_000L) WARN else MUTED,
            )
        }
        val recaptured = store.timebaseRecapturedAtMs
        if (recaptured > 0L && now - recaptured < 86_400_000L) {
            text(box, "The tablet clock changed; tracking time was re-synchronised at ${timeText(recaptured)}.", 18f, false, MUTED)
        }
        text(
            box,
            if (store.exactAlarmsDenied) {
                "Work-hours start alarm: inexact (exact alarms not allowed), so tracking may start late."
            } else {
                "Work-hours start alarm: exact."
            },
            18f, false, if (store.exactAlarmsDenied) WARN else MUTED,
        )
        val sm = getSystemService(Context.SENSOR_SERVICE) as? android.hardware.SensorManager
        val hasStepSensor = sm?.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_DETECTOR) != null
        text(box, if (hasStepSensor) "Step sensor: available" else "Step sensor: not available", 18f, false, MUTED)
        // Debug builds only (the release stub reports unavailable): field-calibration recorder.
        if (CalibrationEntry.available) button(box, "Calibration") { CalibrationEntry.open(this) }
    }

    private fun confirmVisit(visitId: String, siteId: String, siteName: String) {
        val app = applicationContext
        Background.run {
            AppEvents.repConfirm(app, visitId, siteId)
            VisitLog.get(app).confirm(visitId, siteId, siteName)
            Notifications.cancelAmbiguous(app, visitId)
            SyncManager.init(app)
            SyncManager.requestSync(false)
            ui.post { if (!isDestroyed && screen == Screen.STATUS) refreshDynamic() }
        }
    }

    // ------------------------------------------------------------------ 5. what this app records

    private fun renderAbout() {
        val col = newPage()
        val cfg = ConfigStore.load(this)
        val hbMin = (cfg.heartbeatIntervalS + 59) / 60
        text(col, "What this app records", 30f, true)
        if (!cfg.trackingEnabled) text(col, "$SWITCHED_OFF_NOTE", 19f, false, WARN)
        val points = listOf(
            "Work hours only: ${cfg.window.describe()}, by this tablet's clock. Outside work hours tracking is off. " +
                "If you are still at an account when work hours end, it keeps going until you leave that account " +
                "(however long the visit lasts), then stops within a few minutes.",
            "Tablet in use: while tracking is on, it notes only whether the screen is on and unlocked. It never " +
                "reads what is on the screen, which apps you use, or what you touch or type.",
            "Steps: near accounts it counts your steps, only to tell walking from sitting in a vehicle. " +
                "Nothing else from the step sensor is kept.",
            "Your own hotspot: if the tablet is connected to a phone hotspot or tether, that network is ignored and " +
                "never used to recognise a store. Only its network ID is remembered, on this tablet, never its name.",
            "Location near accounts only: location points are sent only while you are on an account's property. " +
                "No trail of where you drive between accounts is sent.",
            "Per visit: when you arrived on the property, when you went inside and came out, and when you left. " +
                "From that it records inside time and lot time.",
            "Every $hbMin minutes during work hours it sends a status check with no location: battery level, " +
                "whether location and permissions are on, and how many events are waiting to be sent.",
            "To tell inside from the parking lot it looks at satellite signal strength and the IDs of nearby Wi-Fi " +
                "networks. It never connects to any network.",
            "When two accounts share a building it may ask you which store you were in.",
            "There is no sales data in this app.",
            "While tracking is on, Android shows a \"Visit tracking is on\" notification.",
        )
        for (p in points) text(col, "- $p", 19f)
        button(col, "Back") {
            showAbout = false
            route()
        }
    }
}

/** Plain-language health warnings for the status screen, read from the system. */
object HealthWarnings {
    fun collect(ctx: Context): List<String> {
        val out = ArrayList<String>()
        val store = SecureStore.get(ctx)
        if (store.needsReenrol) {
            out.add(store.reenrolReason ?: "This tablet must be enrolled again. Visits are kept and will be sent afterwards.")
        }
        if (store.exactAlarmsDenied || !Alarms.canUseExact(ctx)) {
            out.add("Exact alarms are not allowed for this app, so tracking may start late each morning.")
        }
        if (store.tokenTemporarilyUnavailable) {
            out.add("The tablet's secure key is not available right now. Sending is paused and retried; nothing is lost.")
        }
        if (TrackingStatus.current.outboxWriteFailing) {
            out.add("Visit events could not be saved on the tablet (storage problem). They are kept in memory and saving is retried.")
        }
        // Switched off by the manager: permissions, battery and location settings do not matter now.
        if (!ConfigStore.load(ctx).trackingEnabled) return out
        if (!SystemProbe.hasFine(ctx)) out.add("Precise location is not allowed. Tracking is off.")
        if (!SystemProbe.hasBackground(ctx)) out.add("Location is not set to \"Allow all the time\". Tracking is off.")
        if (!SystemProbe.locationEnabled(ctx)) out.add("Location is turned off in Android settings.")
        if (!SystemProbe.hasActivityRecognition(ctx)) out.add("Physical activity is not allowed. Drive-bys are harder to tell apart.")
        if (!SystemProbe.batteryOptExempt(ctx)) {
            out.add(
                "Tracking may not start by itself each morning: battery optimisation is still on for this app " +
                    "(use \"Check permissions\"). Android may also pause tracking.",
            )
        }
        val skew = store.clockSkewMs
        if (skew != Long.MIN_VALUE && Math.abs(skew) > 60_000L) {
            out.add("The tablet clock differs from GPS time by ${Math.abs(skew) / 1000L} s. Visit times may be off by that much.")
        }
        if (!SystemProbe.notificationsEnabled(ctx)) out.add("Notifications are off. You will not see visit questions.")
        val s = TrackingStatus.current
        val lastFix = s.lastFixMs
        if (s.trackingActive && lastFix != null) {
            val ageMin = (System.currentTimeMillis() - lastFix) / 60_000L
            if (ageMin >= 10L) out.add("No location fix for $ageMin minutes.")
        }
        return out
    }
}
