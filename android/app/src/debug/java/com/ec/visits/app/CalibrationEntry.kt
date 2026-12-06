package com.ec.visits.app

import android.app.Activity
import android.content.Intent
import com.ec.visits.app.calib.CalibrationActivity

/** Debug build: the Calibration screen exists. (The release source set has a no-op stub.) */
object CalibrationEntry {
    val available: Boolean = true

    fun open(activity: Activity) {
        activity.startActivity(Intent(activity, CalibrationActivity::class.java))
    }
}
