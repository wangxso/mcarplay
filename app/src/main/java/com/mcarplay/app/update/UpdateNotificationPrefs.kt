package com.mcarplay.app.update

import android.content.Context

/** User preference for startup and idle release checks. */
object UpdateNotificationPrefs {
    const val DEFAULT_ENABLED = true

    private const val PREFS_NAME = "settings"
    private const val KEY_ENABLED = "update_notifications"

    fun enabled(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}
