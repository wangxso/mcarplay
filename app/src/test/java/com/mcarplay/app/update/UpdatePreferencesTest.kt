package com.mcarplay.app.update

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class UpdatePreferencesTest {
    private val preferences =
        RuntimeEnvironment
            .getApplication()
            .getSharedPreferences(UpdatePreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    @Test
    fun automaticChannelAndPromptAreDefaultOn() {
        assertEquals(UpdateChannel.AUTOMATIC, UpdatePreferences.channel(preferences))
        assertTrue(UpdatePreferences.promptEnabled(preferences))
        assertTrue(UpdatePreferences.includePreviews(preferences))
    }

    @Test
    fun channelPromptAndPreviewSettingsPersistIndependently() {
        UpdatePreferences.setChannel(preferences, UpdateChannel.GITEE)
        UpdatePreferences.setPromptEnabled(preferences, false)
        UpdatePreferences.setIncludePreviews(preferences, false)

        assertEquals(UpdateChannel.GITEE, UpdatePreferences.channel(preferences))
        assertFalse(UpdatePreferences.promptEnabled(preferences))
        assertFalse(UpdatePreferences.includePreviews(preferences))

        UpdatePreferences.setChannel(preferences, UpdateChannel.GITHUB)
        assertEquals(UpdateChannel.GITHUB, UpdatePreferences.channel(preferences))
        assertFalse(UpdatePreferences.promptEnabled(preferences))
        assertFalse(UpdatePreferences.includePreviews(preferences))

        UpdatePreferences.setPromptEnabled(preferences, true)
        assertTrue(UpdatePreferences.promptEnabled(preferences))
        assertEquals(UpdateChannel.GITHUB, UpdatePreferences.channel(preferences))
    }

    @Test
    fun configuredLookupReadsPersistedChannelForSharedManualAndPromptChecks() {
        UpdatePreferences.setChannel(preferences, UpdateChannel.GITEE)
        val github = StubSource(ReleaseProvider.GITHUB)
        val gitee = StubSource(ReleaseProvider.GITEE)
        ReleaseSourceSelector(github = github, gitee = gitee).use { selector ->
            UpdatePreferences.fetchConfigured(preferences, true, UpdateJob(), selector)
        }
        assertEquals(0, github.calls)
        assertEquals(1, gitee.calls)
    }

    @Test
    fun defaultOnPromptCheckUsesSavedChannelAndDisabledPromptSkipsNetwork() {
        UpdatePreferences.setChannel(preferences, UpdateChannel.GITEE)
        val github = StubSource(ReleaseProvider.GITHUB)
        val gitee = StubSource(ReleaseProvider.GITEE, testGiteeRelease())
        ReleaseSourceSelector(github = github, gitee = gitee).use { selector ->
            assertTrue(UpdatePreferences.promptEnabled(preferences))
            assertEquals(testGiteeRelease(), UpdatePreferences.fetchForPrompt(preferences, UpdateJob(), selector))
            assertEquals(1, gitee.calls)
            assertEquals(0, github.calls)

            UpdatePreferences.setPromptEnabled(preferences, false)
            assertEquals(null, UpdatePreferences.fetchForPrompt(preferences, UpdateJob(), selector))
            assertEquals(1, gitee.calls)
        }
    }

    @Test
    fun unknownStoredChannelFallsBackToAutomaticWithoutClearingOtherSettings() {
        UpdatePreferences.setPromptEnabled(preferences, false)
        preferences.edit().putString(UpdatePreferences.KEY_CHANNEL, "invalid").commit()

        assertEquals(UpdateChannel.AUTOMATIC, UpdatePreferences.channel(preferences))
        assertFalse(UpdatePreferences.promptEnabled(preferences))
    }

    private class StubSource(
        override val provider: ReleaseProvider,
        private val result: UpdateRelease? = null,
    ) : ReleaseSource {
        var calls = 0

        override fun fetch(
            includePreviews: Boolean,
            job: UpdateJob,
        ): UpdateRelease? {
            calls++
            return result
        }

        override fun requireDownloadUrl(
            url: String,
            tag: String,
            name: String,
        ) = Unit

        override fun requireTransportUrl(url: String) = Unit
    }

    private fun testGiteeRelease(): UpdateRelease =
        requireNotNull(
            GiteeReleaseSource(
                giteeDiscoveryTransport(giteeReleaseJson()),
            ).fetch(true, UpdateJob()),
        )
}
