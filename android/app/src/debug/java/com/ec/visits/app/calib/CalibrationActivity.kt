package com.ec.visits.app.calib

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import java.io.File
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.ec.visits.app.L
import com.ec.visits.app.SystemProbe

/**
 * DEBUG BUILDS ONLY: "Calibration" screen. Start / Stop recording, one big button per ground-truth
 * label, the current label in words, the file path and size, and "Share file".
 */
class CalibrationActivity : Activity() {

    companion object {
        private const val BG = 0xFF101418.toInt()
        private const val FG = 0xFFEDEDED.toInt()
        private const val MUTED = 0xFFB0B8C0.toInt()
        private const val WARN = 0xFFFFC857.toInt()
        private const val REQ = 9
    }

    private val ui = Handler(Looper.getMainLooper())
    private var statusView: TextView? = null
    private var labelView: TextView? = null
    private var fileView: TextView? = null
    private var errorView: TextView? = null
    private var countsView: TextView? = null

    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        render()
    }

    override fun onResume() {
        super.onResume()
        ui.removeCallbacks(refresher)
        ui.post(refresher)
    }

    override fun onPause() {
        ui.removeCallbacks(refresher)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun text(parent: LinearLayout, s: String, size: Float, bold: Boolean = false, color: Int = FG): TextView {
        val tv = TextView(this)
        tv.text = s
        tv.textSize = size
        tv.setTextColor(color)
        if (bold) tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        tv.setPadding(0, dp(6), 0, dp(6))
        parent.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return tv
    }

    private fun button(parent: LinearLayout, label: String, height: Int = 64, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 22f
        b.isAllCaps = false
        b.minHeight = dp(height)
        b.minimumHeight = dp(height)
        b.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(10)
        parent.addView(b, lp)
        return b
    }

    private fun render() {
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(BG)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(24), dp(24), dp(24), dp(40))
        scroll.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)

        text(col, "Calibration (debug build only)", 28f, true)
        text(
            col,
            "Records raw location, satellite, Wi-Fi (no network names), step, activity and screen data plus your labels " +
                "to a file on this tablet. Nothing is uploaded. Stops by itself after 3 hours.",
            17f, false, MUTED,
        )
        if (!SystemProbe.hasFine(this)) {
            text(col, "Precise location is needed before recording can start.", 18f, false, WARN)
            button(col, "Allow location") {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ)
            }
        }
        if (Build.VERSION.SDK_INT >= 29 && !SystemProbe.hasActivityRecognition(this)) {
            text(col, "Physical activity is not allowed: steps and activity changes will not be recorded.", 17f, false, WARN)
            button(col, "Allow physical activity") {
                requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), REQ)
            }
        }
        statusView = text(col, "", 24f, true)
        errorView = text(col, "", 18f, false, WARN)
        labelView = text(col, "", 22f)
        countsView = text(col, "", 18f)
        fileView = text(col, "", 16f, false, MUTED)
        // F11: plain-words notice before Start.
        text(col, CalibLines.PRIVACY_NOTICE, 18f, false, WARN)
        button(col, "Start recording") {
            if (SystemProbe.hasFine(this) && CalibrationService.recordingFile == null) CalibrationService.start(this)
        }
        button(col, "Stop recording") { CalibrationService.stop() }
        text(col, "Tap what you are doing now:", 18f, false, MUTED)
        for (l in CalibLabel.values()) {
            button(col, l.text, height = 80) {
                if (CalibrationService.recordingFile != null) CalibrationService.mark(l)
            }
        }
        button(col, "Share file") { share() }
        button(col, "Delete recordings") { confirmDelete() }
        button(col, "Back") { finish() }
        refresh()
    }

    private fun recordingDirs(): List<File> {
        val out = ArrayList<File>()
        getExternalFilesDir("calibration")?.let { out.add(it) }
        out.add(File(filesDir, "calibration"))
        return out
    }

    private fun recordingFiles(): List<File> =
        recordingDirs().flatMap { d -> d.listFiles()?.filter { CalibLines.isRecordingFile(it.name) } ?: emptyList() }

    /** F11: removes every calib-*.jsonl after a confirm step (not while recording). */
    private fun confirmDelete() {
        if (CalibrationService.recordingFile != null) {
            AlertDialog.Builder(this)
                .setMessage("Stop recording first.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val files = recordingFiles()
        if (files.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage("There are no recordings on this tablet.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Delete recordings")
            .setMessage("Delete ${files.size} recording file(s) from this tablet? This cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                var failed = 0
                for (f in files) if (!f.delete()) failed++
                if (failed > 0) L.w("calibration: $failed file(s) not deleted")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refresh() {
        val rec = CalibrationService.recordingFile
        statusView?.text = if (rec != null) "RECORDING" else "NOT RECORDING"
        errorView?.text = CalibrationService.lastError ?: ""
        val label = CalibrationService.currentLabel
        labelView?.text = if (rec == null) "" else "Current label: " + (label?.text ?: "none yet")
        // F11: lines per kind, so every sensor can be seen producing data before driving off.
        countsView?.text = CalibrationService.counts.summary(hasStepSensor).joinToString("\n")
        val f = rec ?: CalibrationService.lastFile
        fileView?.text = if (f == null || !f.exists()) {
            "No file yet."
        } else {
            val kb = (f.length() + 1023L) / 1024L
            "File: ${f.absolutePath}\nSize: $kb KB"
        }
    }

    private val hasStepSensor: Boolean by lazy { SystemProbe.hasStepSensor(this) }

    private fun share() {
        val f = CalibrationService.lastFile ?: return
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.calibfiles", f)
            val send = Intent(Intent.ACTION_SEND)
                .setType("application/json")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Share calibration file"))
        } catch (e: IllegalArgumentException) {
            L.w("calibration file not shareable", e)
        } catch (e: ActivityNotFoundException) {
            L.w("no app to share with", e)
        }
    }
}
