package com.ec.visits.app.core

/** Permission walk-through rules (no Android imports; permission names as plain strings). */
object PermissionFlow {

    /** The runtime permission whose result decides a step, or null for non-dialog steps (battery). */
    fun permissionFor(stepKey: String): String? = when (stepKey) {
        "notifications" -> "android.permission.POST_NOTIFICATIONS"
        "fine" -> "android.permission.ACCESS_FINE_LOCATION"
        "activity" -> "android.permission.ACTIVITY_RECOGNITION"
        "background" -> "android.permission.ACCESS_BACKGROUND_LOCATION"
        else -> null
    }

    /**
     * After a denied result with no rationale available, Android 11+ will not show its dialog
     * again: the step must send the rep to app settings instead of offering "Allow".
     */
    fun isBlocked(granted: Boolean, rationaleAvailable: Boolean): Boolean = !granted && !rationaleAvailable

    /** Where to go in app settings for each step. */
    fun settingsPath(stepKey: String): String = when (stepKey) {
        "fine", "background" ->
            "Permissions > Location > Allow all the time, and turn on Use precise location."
        "activity" -> "Permissions > Physical activity > Allow."
        "notifications" -> "Notifications > Allow notifications."
        else -> "Battery > Unrestricted."
    }
}
