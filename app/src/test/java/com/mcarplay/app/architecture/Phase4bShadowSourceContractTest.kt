package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4b shadow stays behind the existing synchronous facade and cannot execute action plans. */
class Phase4bShadowSourceContractTest {
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }

    private val connectionSession: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/ConnectionSession.kt").readText()).code
    }

    private val shadow: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/SessionShadow.kt").readText()).code
    }

    @Test
    fun controllerObservesTheRequiredDecisionSitesWithoutCreatingAnotherStateOwner() {
        val start = functionBody(controller, "fun startConnection(")
        val disconnect = functionBody(controller, "fun disconnect(")
        val linkClosed = functionBody(controller, "fun onSenderLinkClosed(")
        val lateEndpoint = functionBody(controller, "private fun onLateEndpoint(")
        val ctrlInvite = functionBody(controller, "private fun onCtrlInvite(")
        val firstFrame = functionBody(controller, "override fun onFirstVideoFrame()")
        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")

        listOf(start, disconnect, linkClosed, lateEndpoint, ctrlInvite, firstFrame, attemptEnd)
            .forEach { body -> assertTrue(body.contains("observeSessionShadow") || body.contains("observeEndpointShadow")) }
        assertTrue(attemptEnd.contains("SessionEvent.AttemptEnded"))
        assertTrue(controller.contains("val mediaConnectionGeneration = client.connectionGeneration"))
        assertTrue(controller.contains("generation = mediaConnectionGeneration"))
        assertTrue(controller.contains("sessionShadowPhase()"))
        assertTrue(controller.contains("@Synchronized\n    fun startConnection("))
        assertTrue(controller.contains("@Synchronized\n    fun disconnect("))
        assertFalse(controller.contains("SessionStateHolder"))
        assertFalse(controller.contains("var sessionPhase"))
    }

    @Test
    fun shadowReturnsPredictionsButContainsNoProductionActionDispatch() {
        assertTrue(shadow.contains("transition(input)"))
        assertTrue(shadow.contains("SessionShadowObservation("))
        listOf("Bg.run(", "disconnect(", "startConnection(", "client.stop(", "sender.stop(", "Socket(", "connect(")
            .forEach { forbidden -> assertFalse("shadow must not execute $forbidden", shadow.contains(forbidden)) }
        assertTrue(connectionSession.contains("fun observeShadow("))
        assertTrue(connectionSession.contains("shadow.observe(input, observedPhase, observedActions)"))
    }

    @Test
    fun sharedDisconnectStillUsesTheOriginalRemoteUsbCleanupTail() {
        val disconnect = functionBody(controller, "fun disconnect(")
        assertTrue(disconnect.contains("usbMediaEndpoint = null"))
        assertTrue(disconnect.contains("cleanupUsbMedia = usbCleanup"))
        assertTrue(disconnect.contains("disconnectTail.enqueue("))
        assertEquals(1, Regex("disconnectTail\\.enqueue\\(").findAll(disconnect).count())
        assertTrue(disconnect.contains("retireSession(closeClient = false, preserveScreenSocket = true)"))
    }

    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "找不到函数 $signature" }
        val open = source.indexOf('{', start)
        check(open > start) { "$signature 没有函数体" }
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, index + 1)
                }
            }
        }
        error("$signature 的函数体没有闭合")
    }
}
