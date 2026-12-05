package com.mcarplay.app.ui.car

import com.mcarplay.app.media.PlayerResumeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardPlayerResumeTest {
    @Test
    fun anExistingSessionGetsPlayWithoutOpeningTheApp() {
        val fixture = Fixture(PlayerResumeStatus.PLAY_SENT)
        fixture.resume.play(PLAYER)

        assertEquals(listOf(PLAYER), fixture.probes)
        assertTrue(fixture.launched.isEmpty())
        assertEquals(listOf(DashboardPlayerResume.Result.PLAY_SENT), fixture.results)
    }

    @Test
    fun coldStartLaunchesOnceAndRetriesOnlyTheSelectedPackage() {
        val fixture =
            Fixture(
                PlayerResumeStatus.NO_SESSION,
                PlayerResumeStatus.NO_SESSION,
                PlayerResumeStatus.NOT_READY,
                PlayerResumeStatus.PLAY_SENT,
            )
        fixture.resume.play(PLAYER)
        fixture.resume.play(PLAYER)
        fixture.runRetries()

        assertEquals(listOf(PLAYER), fixture.launched)
        assertEquals(List(4) { PLAYER }, fixture.probes)
        assertEquals(listOf(DashboardPlayerResume.Result.PLAY_SENT), fixture.results)
    }

    @Test
    fun aMissingSessionTimesOutInsteadOfRepeatedlyOpeningThePlayer() {
        val fixture = Fixture()
        fixture.resume.play(PLAYER)
        fixture.runRetries()

        assertEquals(listOf(PLAYER), fixture.launched)
        assertEquals(13, fixture.probes.size)
        assertEquals(listOf(DashboardPlayerResume.Result.TIMED_OUT), fixture.results)
    }

    @Test
    fun permissionDeniedDoesNotLookLikeAMissingSession() {
        val fixture = Fixture(PlayerResumeStatus.NO_ACCESS)
        fixture.resume.play(PLAYER)

        assertTrue(fixture.launched.isEmpty())
        assertTrue(fixture.queued.isEmpty())
        assertEquals(listOf(DashboardPlayerResume.Result.NO_ACCESS), fixture.results)
    }

    @Test
    fun aFailedLaunchDoesNotPoll() {
        val fixture = Fixture().apply { launchOk = false }
        fixture.resume.play(PLAYER)

        assertEquals(listOf(PLAYER), fixture.launched)
        assertTrue(fixture.queued.isEmpty())
        assertEquals(listOf(DashboardPlayerResume.Result.LAUNCH_FAILED), fixture.results)
    }

    @Test
    fun cancelledWorkCannotLaunchOrPlayAfterTheDashboardCloses() {
        var completeProbe: ((PlayerResumeStatus) -> Unit)? = null
        var requestActive: (() -> Boolean)? = null
        val resume =
            DashboardPlayerResume(
                tryPlay = { _, active, complete ->
                    requestActive = active
                    completeProbe = complete
                },
                launch = { _, _, _ -> error("A cancelled request must not open an app") },
                schedule = { _, _ -> error("A cancelled request must not retry") },
                onFinished = { error("A cancelled request must not notify") },
            )
        resume.play(PLAYER)
        assertTrue(checkNotNull(requestActive).invoke())
        resume.cancel()

        assertFalse(checkNotNull(requestActive).invoke())
        checkNotNull(completeProbe).invoke(PlayerResumeStatus.NO_SESSION)
    }

    @Test
    fun closingTheDashboardCancelsAQueuedRetry() {
        val fixture = Fixture(PlayerResumeStatus.NO_SESSION, PlayerResumeStatus.PLAY_SENT)
        fixture.resume.play(PLAYER)
        fixture.resume.cancel()
        fixture.runRetries()

        assertEquals(listOf(PLAYER), fixture.launched)
        assertEquals(listOf(PLAYER), fixture.probes)
        assertTrue(fixture.results.isEmpty())
    }

    private class Fixture(
        vararg statuses: PlayerResumeStatus,
    ) {
        val probes = mutableListOf<String>()
        val launched = mutableListOf<String>()
        val results = mutableListOf<DashboardPlayerResume.Result>()
        val queued = ArrayDeque<() -> Unit>()
        var launchOk = true
        private val responses = ArrayDeque(statuses.toList())
        val resume =
            DashboardPlayerResume(
                tryPlay = { name, active, result ->
                    assertTrue(active())
                    probes.add(name)
                    result(responses.removeFirstOrNull() ?: PlayerResumeStatus.NO_SESSION)
                },
                launch = { name, active, result ->
                    assertTrue(active())
                    launched.add(name)
                    result(launchOk)
                },
                schedule = { delay, task ->
                    assertEquals(500L, delay)
                    queued.addLast(task)
                },
                onFinished = { results.add(it) },
            )

        fun runRetries() {
            while (queued.isNotEmpty()) queued.removeFirst().invoke()
        }
    }

    private companion object {
        const val PLAYER = "com.example.player"
    }
}
