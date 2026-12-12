package com.mcarplay.app.update

import android.content.SharedPreferences

enum class UpdateChannel(
    val preferenceValue: String,
) {
    AUTOMATIC("auto"),
    GITHUB("github"),
    GITEE("gitee"),
    ;

    companion object {
        fun fromPreference(value: String?): UpdateChannel = entries.firstOrNull { it.preferenceValue == value } ?: AUTOMATIC
    }
}

/** Update preferences share one file so channel changes preserve the update-prompt setting. */
object UpdatePreferences {
    const val PREFERENCES_NAME = "updates"
    const val KEY_CHANNEL = "releaseChannel"
    const val KEY_INCLUDE_PREVIEWS = "includePreviews"
    const val KEY_UPDATE_PROMPT_ENABLED = "updatePromptEnabled"

    fun channel(preferences: SharedPreferences): UpdateChannel = UpdateChannel.fromPreference(preferences.getString(KEY_CHANNEL, null))

    fun setChannel(
        preferences: SharedPreferences,
        channel: UpdateChannel,
    ) {
        preferences.edit().putString(KEY_CHANNEL, channel.preferenceValue).apply()
    }

    fun promptEnabled(preferences: SharedPreferences): Boolean = preferences.getBoolean(KEY_UPDATE_PROMPT_ENABLED, true)

    fun setPromptEnabled(
        preferences: SharedPreferences,
        enabled: Boolean,
    ) {
        preferences.edit().putBoolean(KEY_UPDATE_PROMPT_ENABLED, enabled).apply()
    }

    fun includePreviews(preferences: SharedPreferences): Boolean = preferences.getBoolean(KEY_INCLUDE_PREVIEWS, true)

    fun setIncludePreviews(
        preferences: SharedPreferences,
        includePreviews: Boolean,
    ) {
        preferences.edit().putBoolean(KEY_INCLUDE_PREVIEWS, includePreviews).apply()
    }

    fun fetchConfigured(
        preferences: SharedPreferences,
        includePreviews: Boolean,
        job: UpdateJob,
        selector: ReleaseSourceSelector = DefaultUpdateSources.selector,
    ): UpdateRelease? = selector.fetch(channel(preferences), includePreviews, job)

    fun fetchForPrompt(
        preferences: SharedPreferences,
        job: UpdateJob,
        selector: ReleaseSourceSelector = DefaultUpdateSources.selector,
    ): UpdateRelease? {
        if (!promptEnabled(preferences)) return null
        return fetchConfigured(preferences, includePreviews(preferences), job, selector)
    }
}

object DefaultUpdateSources {
    val selector = ReleaseSourceSelector()
}
