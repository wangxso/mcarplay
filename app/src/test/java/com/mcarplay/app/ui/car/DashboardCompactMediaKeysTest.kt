package com.mcarplay.app.ui.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardCompactMediaKeysTest {
    @Test
    fun activeCompactDashboardPostsPlayForTheSavedPlayer() {
        val fixture = Fixture()
        fixture.keys.attach(fixture.target)

        assertTrue(fixture.keys.resumeAfterUnhandledPlay())
        assertTrue(fixture.events.isEmpty())
        fixture.runPosted()
        assertEquals(listOf("play:com.example.player"), fixture.events)
    }

    @Test
    fun noCompactDashboardOrNoSelectedPlayerLeavesSystemFallbackAvailable() {
        val fixture = Fixture(selectedPlayer = null)
        assertFalse(fixture.keys.resumeAfterUnhandledPlay())
        fixture.keys.attach(fixture.target)
        assertFalse(fixture.keys.resumeAfterUnhandledPlay())
        assertTrue(fixture.posted.isEmpty())
    }

    @Test
    fun pauseOrStopCanCancelThePendingResumeOnTheSameQueue() {
        val fixture = Fixture()
        fixture.keys.attach(fixture.target)
        assertTrue(fixture.keys.resumeAfterUnhandledPlay())
        fixture.keys.cancelPendingResume()
        fixture.runPosted()
        assertEquals(listOf("play:com.example.player", "cancel"), fixture.events)
    }

    @Test
    fun replacingTheActivityInvalidatesQueuedCommandsAndIgnoresAnOldDetach() {
        val fixture = Fixture()
        fixture.keys.attach(fixture.target)
        assertTrue(fixture.keys.resumeAfterUnhandledPlay())
        fixture.keys.cancelPendingResume()
        val replacement = fixture.target("com.example.new")
        fixture.keys.attach(replacement)
        fixture.keys.detach(fixture.target)

        assertTrue(fixture.keys.resumeAfterUnhandledPlay())
        fixture.runPosted()
        assertEquals(listOf("play:com.example.new"), fixture.events)
    }

    @Test
    fun closedProjectionDoesNotActOnAnAlreadyPostedPlay() {
        val fixture = Fixture()
        fixture.keys.attach(fixture.target)
        assertTrue(fixture.keys.resumeAfterUnhandledPlay())
        fixture.keys.clear()
        fixture.runPosted()

        assertTrue(fixture.events.isEmpty())
        assertFalse(fixture.keys.resumeAfterUnhandledPlay())
    }

    private class Fixture(
        selectedPlayer: String? = "com.example.player",
    ) {
        val keys = DashboardCompactMediaKeys()
        val events = mutableListOf<String>()
        val posted = ArrayDeque<() -> Unit>()
        val target = target(selectedPlayer)

        fun target(selectedPlayer: String?) =
            DashboardCompactMediaKeys.Target(
                selectedPlayer = { selectedPlayer },
                post = {
                    posted.addLast(it)
                    true
                },
                play = { events.add("play:$it") },
                cancel = { events.add("cancel") },
            )

        fun runPosted() {
            while (posted.isNotEmpty()) posted.removeFirst().invoke()
        }
    }
}
