package com.ec.visits.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.ec.visits.engine.TrackerState

object Notifications {
    const val CH_TRACKING = "tracking"
    const val CH_QUESTIONS = "visit_questions"
    const val CH_ALERTS = "tracking_problems"

    const val ID_TRACKING = 1001
    const val ID_START_BLOCKED = 1002
    private const val ID_AMBIGUOUS_BASE = 20_000

    const val EXTRA_VISIT_ID = "visit_id"

    private fun manager(ctx: Context): NotificationManager? =
        ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    fun ensureChannels(ctx: Context) {
        val nm = manager(ctx) ?: return
        val tracking = NotificationChannel(CH_TRACKING, "Visit tracking", NotificationManager.IMPORTANCE_LOW)
        tracking.description = "Shown while visit tracking is on during work hours."
        tracking.setShowBadge(false)
        val questions = NotificationChannel(CH_QUESTIONS, "Visit questions", NotificationManager.IMPORTANCE_DEFAULT)
        questions.description = "Asks which store you were in when two accounts share a building."
        val alerts = NotificationChannel(CH_ALERTS, "Tracking problems", NotificationManager.IMPORTANCE_DEFAULT)
        alerts.description = "Tells you when tracking could not start."
        nm.createNotificationChannels(listOf(tracking, questions, alerts))
    }

    private fun openApp(ctx: Context, visitId: String?, requestCode: Int): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (visitId != null) i.putExtra(EXTRA_VISIT_ID, visitId)
        return PendingIntent.getActivity(
            ctx, requestCode, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun tracking(ctx: Context, s: TrackingStatus.Snap): Notification {
        val title = if (s.extension) {
            "Visit tracking is on (finishing a visit after work hours)"
        } else {
            "Visit tracking is on (work hours)"
        }
        val name = s.siteName ?: "account"
        val text = when (s.state ?: TrackerState.IDLE) {
            TrackerState.INSIDE -> "Inside $name"
            TrackerState.ON_LOT -> "On the lot at $name"
            TrackerState.NEAR -> "Near $name"
            TrackerState.IDLE -> if (s.trackingActive) "No account nearby" else "Starting"
        }
        val b = Notification.Builder(ctx, CH_TRACKING)
            .setSmallIcon(R.drawable.ic_stat_tracking)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp(ctx, null, 1))
        val since = s.insideSinceMs
        if (s.state == TrackerState.INSIDE && since != null) {
            b.setWhen(since).setShowWhen(true).setUsesChronometer(true)
        } else {
            b.setShowWhen(false).setUsesChronometer(false)
        }
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    /** Used only for the instant the service must be foreground before stopping (no tracking happens). */
    fun minimal(ctx: Context): Notification =
        Notification.Builder(ctx, CH_TRACKING)
            .setSmallIcon(R.drawable.ic_stat_tracking)
            .setContentTitle("Visit tracking is off")
            .setContentText("Location permission is missing. Open the app to fix it.")
            .setShowWhen(false)
            .setContentIntent(openApp(ctx, null, 3))
            .build()

    fun ambiguousId(visitId: String): Int = ID_AMBIGUOUS_BASE + (visitId.hashCode() and 0xFFFF)

    fun showAmbiguous(ctx: Context, visitId: String, candidateNames: List<String>) {
        val n = Notification.Builder(ctx, CH_QUESTIONS)
            .setSmallIcon(R.drawable.ic_stat_tracking)
            .setContentTitle("Which store were you in?")
            .setContentText(candidateNames.joinToString(" or "))
            .setStyle(Notification.BigTextStyle().bigText("Tap to choose: " + candidateNames.joinToString(", ")))
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx, visitId, ambiguousId(visitId)))
            .build()
        notify(ctx, ambiguousId(visitId), n)
    }

    fun cancelAmbiguous(ctx: Context, visitId: String) {
        manager(ctx)?.cancel(ambiguousId(visitId))
    }

    fun showStartBlocked(ctx: Context) {
        val n = Notification.Builder(ctx, CH_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_tracking)
            .setContentTitle("Visit tracking did not start")
            .setContentText("Open the app to start tracking for work hours.")
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx, null, 2))
            .build()
        notify(ctx, ID_START_BLOCKED, n)
    }

    fun cancelStartBlocked(ctx: Context) {
        manager(ctx)?.cancel(ID_START_BLOCKED)
    }

    /** Without POST_NOTIFICATIONS (Android 13+) the system drops the post; never crash on it. */
    fun notify(ctx: Context, id: Int, n: Notification) {
        try {
            manager(ctx)?.notify(id, n)
        } catch (e: RuntimeException) {
            L.w("notification post failed", e)
        }
    }
}
