package com.mcarplay.app.update

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class UpdateNotificationTest {
    private lateinit var context: Context

    @Before
    fun clearSettings() {
        context = RuntimeEnvironment.getApplication()
        clearUpdatePreferences()
        UpdateNotificationProcessState.resetForTests()
    }

    @After
    fun cleanSettings() {
        clearUpdatePreferences()
        UpdateNotificationProcessState.resetForTests()
    }

    @Test
    fun updateNotificationsDefaultOnAndPersistAcrossPreferenceReads() {
        assertTrue(UpdateNotificationPrefs.DEFAULT_ENABLED)
        assertTrue(UpdateNotificationPrefs.enabled(context))

        UpdateNotificationPrefs.setEnabled(context, false)
        assertFalse(UpdateNotificationPrefs.enabled(context))
        assertFalse(updatePreferences().getBoolean(UpdatePreferences.KEY_UPDATE_PROMPT_ENABLED, true))

        UpdateNotificationPrefs.setEnabled(context, true)
        assertTrue(UpdateNotificationPrefs.enabled(context))
    }

    @Test
    fun migratesExistingNotificationSettingIntoSharedUpdatePreferences() {
        context
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("update_notifications", false)
            .commit()

        assertFalse(UpdateNotificationPrefs.enabled(context))
        assertFalse(UpdatePreferences.promptEnabled(updatePreferences()))
        assertFalse(context.getSharedPreferences("settings", Context.MODE_PRIVATE).contains("update_notifications"))
    }

    @Test
    fun automaticCheckRequiresEnabledForegroundIdleAndInterval() {
        assertTrue(
            UpdateNotificationPolicy.shouldCheck(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                checkInProgress = false,
                lastAttemptAtMillis = 0,
                lastSuccessAtMillis = 0,
                nowMillis = 1,
            ),
        )
        assertFalse(shouldCheck(enabled = false))
        assertFalse(shouldCheck(connectionBusy = true))
        assertFalse(shouldCheck(foreground = false))
        assertFalse(shouldCheck(checkInProgress = true))
        assertFalse(
            shouldCheck(
                lastAttemptAtMillis = 100,
                lastSuccessAtMillis = 100,
                nowMillis = 100 + UpdateNotificationPolicy.CHECK_INTERVAL_MILLIS - 1,
            ),
        )
        assertTrue(
            shouldCheck(
                lastAttemptAtMillis = 100,
                lastSuccessAtMillis = 100,
                nowMillis = 100 + UpdateNotificationPolicy.CHECK_INTERVAL_MILLIS,
            ),
        )
        assertFalse(
            shouldCheck(
                lastAttemptAtMillis = 100,
                lastSuccessAtMillis = 0,
                nowMillis = 100 + UpdateNotificationPolicy.FAILURE_RETRY_INTERVAL_MILLIS - 1,
            ),
        )
        assertTrue(
            shouldCheck(
                lastAttemptAtMillis = 100,
                lastSuccessAtMillis = 0,
                nowMillis = 100 + UpdateNotificationPolicy.FAILURE_RETRY_INTERVAL_MILLIS,
            ),
        )
    }

    @Test
    fun releaseComparisonUsesExistingChannelAndVersionOrdering() {
        val installedEarlier = requireNotNull(ReleaseVersion.parse("0.1.1"))
        val installedStable = requireNotNull(ReleaseVersion.parse("0.1.2"))
        val preview = testRelease()
        assertTrue(UpdateNotificationPolicy.isNewer(preview, installedEarlier, "v0.1.1"))
        assertFalse(UpdateNotificationPolicy.isNewer(preview, installedStable, "v0.1.2"))

        val sameBasePreview = preview.copy(version = requireNotNull(ReleaseVersion.parse("v0.1.2-test.3")))
        assertTrue(UpdateNotificationPolicy.isNewer(sameBasePreview, installedStable, "v0.1.2-test.2"))
        assertFalse(UpdateNotificationPolicy.isNewer(sameBasePreview, installedStable, ""))
    }

    @Test
    fun popupWaitsForIdleAndDismissesTheSameVersionForThisSession() {
        val session = UpdateNotificationSession()
        val release = testRelease()
        session.setCandidate(release)

        assertNull(
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = true,
                anotherDialogShowing = false,
            ),
        )
        assertSame(
            release,
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )
        assertNull(
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )

        session.dismissActive()
        session.setCandidate(release)
        assertNull(
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )

        val nextRelease = release.copy(version = requireNotNull(ReleaseVersion.parse("v0.1.3")))
        session.setCandidate(nextRelease)
        assertSame(
            nextRelease,
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )
    }

    @Test
    fun visiblePopupDefersWithoutSnoozingWhenConnectionStarts() {
        val session = UpdateNotificationSession()
        val release = testRelease()
        session.setCandidate(release)
        assertSame(
            release,
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )

        session.deferActive()
        session.dismissActive() // The dialog's dismiss callback runs after the prompt has been deferred.
        assertNull(
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = true,
                anotherDialogShowing = false,
            ),
        )
        assertNull(
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = true,
            ),
        )
        assertSame(
            release,
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )
    }

    @Test
    fun processStatePreservesSnoozeAndThrottleAcrossActivityRecreation() {
        val session = UpdateNotificationProcessState.session
        val release = testRelease()
        session.setCandidate(release)
        assertSame(
            release,
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )
        session.dismissActive()
        UpdateNotificationProcessState.recordAttempt(100)
        UpdateNotificationProcessState.recordSuccess(200)

        assertSame(session, UpdateNotificationProcessState.session)
        assertEquals(200L, UpdateNotificationProcessState.lastAttemptAtMillis)
        assertEquals(200L, UpdateNotificationProcessState.lastSuccessAtMillis)
        UpdateNotificationProcessState.session.setCandidate(release)
        assertNull(
            UpdateNotificationProcessState.session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )
    }

    @Test
    fun disabledSettingClearsCandidateAndActivePopup() {
        val session = UpdateNotificationSession()
        val release = testRelease()
        session.setCandidate(release)
        assertSame(
            release,
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )
        assertNull(
            session.takeForDisplay(
                enabled = false,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )
        assertNull(
            session.takeForDisplay(
                enabled = true,
                foreground = true,
                connectionBusy = false,
                anotherDialogShowing = false,
            ),
        )
    }

    @Test
    fun releaseQueryRunsOnBackgroundExecutorAndReturnsToCallbackExecutor() {
        val caller = Thread.currentThread()
        val networkThread = AtomicReference<Thread>()
        val callbackThread = AtomicReference<Thread>()
        val completed = CountDownLatch(1)
        val source =
            StubSource(ReleaseProvider.GITHUB, testRelease()) {
                networkThread.set(Thread.currentThread())
            }
        val background = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "update-check-test") }
        val callback = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "update-callback-test") }
        val checker = checker(source, background, callback)

        try {
            checker.check(
                job = UpdateJob(),
                installedBase = requireNotNull(ReleaseVersion.parse("0.1.1")),
                installedTag = "v0.1.1",
            ) { result ->
                callbackThread.set(Thread.currentThread())
                assertTrue(result.isSuccess)
                assertEquals("v0.1.2-test.1", result.getOrNull()?.version?.tag)
                completed.countDown()
            }

            assertTrue(completed.await(5, TimeUnit.SECONDS))
            assertNotSame(caller, networkThread.get())
            assertEquals("update-check-test", networkThread.get().name)
            assertNotSame(networkThread.get(), callbackThread.get())
            assertEquals("update-callback-test", callbackThread.get().name)
            assertEquals(1, source.calls)
        } finally {
            background.shutdownNow()
            callback.shutdownNow()
        }
    }

    @Test
    fun cancelledChecksReportCancellationBeforeAndDuringOpen() {
        val base = requireNotNull(ReleaseVersion.parse("0.1.1"))
        val cancelledBeforeOpen = UpdateJob().apply { cancel() }
        val unopened = StubSource(ReleaseProvider.GITHUB, testRelease())
        assertEquals("CANCELLED", checkImmediately(unopened, cancelledBeforeOpen, base, "v0.1.1").exceptionCode())

        val cancelledDuringOpen = UpdateJob()
        val cancellingSource =
            StubSource(ReleaseProvider.GITHUB, testRelease()) { job ->
                job.cancel()
            }
        assertEquals("CANCELLED", checkImmediately(cancellingSource, cancelledDuringOpen, base, "v0.1.1").exceptionCode())
    }

    @Test
    fun checkerReturnsNullForAReleaseThatIsNotNewer() {
        val source = StubSource(ReleaseProvider.GITHUB, testRelease())
        val result =
            checkImmediately(
                source,
                UpdateJob(),
                requireNotNull(ReleaseVersion.parse("0.1.2")),
                "v0.1.2",
            )
        assertTrue(result.isSuccess)
        assertNull(result.getOrNull())
    }

    private fun shouldCheck(
        enabled: Boolean = true,
        foreground: Boolean = true,
        connectionBusy: Boolean = false,
        checkInProgress: Boolean = false,
        lastAttemptAtMillis: Long = 0,
        lastSuccessAtMillis: Long = 0,
        nowMillis: Long = 1,
    ): Boolean =
        UpdateNotificationPolicy.shouldCheck(
            enabled = enabled,
            foreground = foreground,
            connectionBusy = connectionBusy,
            checkInProgress = checkInProgress,
            lastAttemptAtMillis = lastAttemptAtMillis,
            lastSuccessAtMillis = lastSuccessAtMillis,
            nowMillis = nowMillis,
        )

    private fun clearUpdatePreferences() {
        context
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        updatePreferences().edit().clear().commit()
    }

    private fun updatePreferences() = context.getSharedPreferences(UpdatePreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun checker(
        source: ReleaseSource,
        background: java.util.concurrent.Executor,
        callback: java.util.concurrent.Executor,
    ): UpdateNotificationChecker {
        UpdatePreferences.setChannel(updatePreferences(), UpdateChannel.GITHUB)
        val unusedGitee = StubSource(ReleaseProvider.GITEE)
        val selector = ReleaseSourceSelector(github = source, gitee = unusedGitee)
        return UpdateNotificationChecker(updatePreferences(), selector, background, callback)
    }

    private fun checkImmediately(
        source: ReleaseSource,
        job: UpdateJob,
        installedBase: ReleaseVersion,
        installedTag: String,
    ): Result<UpdateRelease?> {
        var result: Result<UpdateRelease?>? = null
        val directExecutor = java.util.concurrent.Executor { task -> task.run() }
        checker(source, directExecutor, directExecutor).check(
            job = job,
            installedBase = installedBase,
            installedTag = installedTag,
        ) { result = it }
        return requireNotNull(result)
    }

    private fun Result<UpdateRelease?>.exceptionCode(): String? = (exceptionOrNull() as? UpdateException)?.code

    private class StubSource(
        override val provider: ReleaseProvider,
        private val result: UpdateRelease? = null,
        private val onFetch: (UpdateJob) -> Unit = {},
    ) : ReleaseSource {
        var calls = 0

        override fun fetch(
            includePreviews: Boolean,
            job: UpdateJob,
        ): UpdateRelease? {
            calls++
            job.check()
            onFetch(job)
            job.check()
            return result
        }

        override fun requireDownloadUrl(
            url: String,
            tag: String,
            name: String,
        ) = Unit

        override fun requireTransportUrl(url: String) = Unit
    }
}
