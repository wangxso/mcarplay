package com.mcarplay.app.update

import android.content.Context
import org.json.JSONArray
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
        context
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        UpdateNotificationProcessState.resetForTests()
    }

    @After
    fun cleanSettings() {
        context
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        UpdateNotificationProcessState.resetForTests()
    }

    @Test
    fun updateNotificationsDefaultOnAndPersistAcrossPreferenceReads() {
        assertTrue(UpdateNotificationPrefs.DEFAULT_ENABLED)
        assertTrue(UpdateNotificationPrefs.enabled(context))

        UpdateNotificationPrefs.setEnabled(context, false)
        assertFalse(UpdateNotificationPrefs.enabled(context))
        assertFalse(context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("update_notifications", true))

        UpdateNotificationPrefs.setEnabled(context, true)
        assertTrue(UpdateNotificationPrefs.enabled(context))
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
        val baseTransport =
            MemoryTransport(
                mapOf(
                    UpdateSource.API_URL to JSONArray().put(releaseJson("v0.1.2-test.1")).toString().toByteArray(),
                ),
            )
        val transport =
            UpdateTransport { url, job ->
                networkThread.set(Thread.currentThread())
                baseTransport.open(url, job)
            }
        val background = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "update-check-test") }
        val callback = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "update-callback-test") }
        val checker = UpdateNotificationChecker(transport, background, callback)

        try {
            checker.check(
                includePreviews = true,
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
            assertEquals(listOf(UpdateSource.API_URL), baseTransport.opened)
        } finally {
            background.shutdownNow()
            callback.shutdownNow()
        }
    }

    @Test
    fun cancelledChecksReportCancellationBeforeAndDuringOpen() {
        val base = requireNotNull(ReleaseVersion.parse("0.1.1"))
        val cancelledBeforeOpen = UpdateJob().apply { cancel() }
        val unopened = UpdateTransport { _, _ -> error("Cancelled job must not open the transport") }
        assertEquals("CANCELLED", checkImmediately(unopened, cancelledBeforeOpen, base, "v0.1.1").exceptionCode())

        var closed = false
        val cancelledDuringOpen = UpdateJob()
        val cancellingTransport =
            UpdateTransport { _, job ->
                job.cancel()
                UpdateResponse(java.io.ByteArrayInputStream("ignored".toByteArray())) { closed = true }
            }
        assertEquals("CANCELLED", checkImmediately(cancellingTransport, cancelledDuringOpen, base, "v0.1.1").exceptionCode())
        assertTrue(closed)
    }

    @Test
    fun checkerReturnsNullForAReleaseThatIsNotNewer() {
        val transport =
            MemoryTransport(
                mapOf(
                    UpdateSource.API_URL to JSONArray().put(releaseJson("v0.1.2-test.1")).toString().toByteArray(),
                ),
            )
        val result =
            checkImmediately(
                transport,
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

    private fun checkImmediately(
        transport: UpdateTransport,
        job: UpdateJob,
        installedBase: ReleaseVersion,
        installedTag: String,
    ): Result<GitHubRelease?> {
        var result: Result<GitHubRelease?>? = null
        val directExecutor = java.util.concurrent.Executor { task -> task.run() }
        UpdateNotificationChecker(transport, directExecutor, directExecutor).check(
            includePreviews = true,
            job = job,
            installedBase = installedBase,
            installedTag = installedTag,
        ) { result = it }
        return requireNotNull(result)
    }

    private fun Result<GitHubRelease?>.exceptionCode(): String? = (exceptionOrNull() as? UpdateException)?.code
}
