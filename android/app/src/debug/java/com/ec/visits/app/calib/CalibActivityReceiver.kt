package com.ec.visits.app.calib

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ec.visits.engine.Activity
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

/** DEBUG BUILDS ONLY: activity transitions for the calibration recorder (own PendingIntent; not exported). */
class CalibActivityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!ActivityTransitionResult.hasResult(intent)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        val list = ArrayList<CalibrationService.RawTransition>()
        for (ev in result.transitionEvents) {
            val transition = if (ev.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER) "ENTER" else "EXIT"
            list.add(CalibrationService.RawTransition(ev.elapsedRealTimeNanos, map(ev.activityType), name(ev.activityType), transition))
        }
        if (list.isNotEmpty()) CalibrationService.deliverTransitions(list)
    }

    private fun map(type: Int): Activity = when (type) {
        DetectedActivity.IN_VEHICLE -> Activity.IN_VEHICLE
        DetectedActivity.ON_FOOT, DetectedActivity.WALKING, DetectedActivity.RUNNING -> Activity.ON_FOOT
        DetectedActivity.STILL -> Activity.STILL
        else -> Activity.UNKNOWN
    }

    private fun name(type: Int): String = when (type) {
        DetectedActivity.IN_VEHICLE -> "IN_VEHICLE"
        DetectedActivity.ON_BICYCLE -> "ON_BICYCLE"
        DetectedActivity.ON_FOOT -> "ON_FOOT"
        DetectedActivity.WALKING -> "WALKING"
        DetectedActivity.RUNNING -> "RUNNING"
        DetectedActivity.STILL -> "STILL"
        else -> "UNKNOWN"
    }
}
