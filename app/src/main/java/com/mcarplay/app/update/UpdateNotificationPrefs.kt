package com.mcarplay.app.update

import android.content.Context

/** User preference for startup and idle release checks. */
object UpdateNotificationPrefs {
    const val DEFAULT_ENABLED = true

    private const val LEGACY_PREFS_NAME = "settings"
    private const val LEGACY_KEY_ENABLED = "update_notifications"

    fun enabled(context: Context): Boolean {
        val preferences = context.getSharedPreferences(UpdatePreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
        if (preferences.contains(UpdatePreferences.KEY_UPDATE_PROMPT_ENABLED)) return UpdatePreferences.promptEnabled(preferences)
        val legacy = context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        if (!legacy.contains(LEGACY_KEY_ENABLED)) return DEFAULT_ENABLED
        val enabled = legacy.getBoolean(LEGACY_KEY_ENABLED, DEFAULT_ENABLED)
        UpdatePreferences.setPromptEnabled(preferences, enabled)
        legacy.edit().remove(LEGACY_KEY_ENABLED).apply()
        return enabled
    }

    fun setEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        val preferences = context.getSharedPreferences(UpdatePreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
        UpdatePreferences.setPromptEnabled(preferences, enabled)
    }
}
