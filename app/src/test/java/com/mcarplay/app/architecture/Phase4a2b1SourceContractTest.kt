package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4a-2b Slice 1：事件通道装配与屏幕发送计划工厂已从 SessionController 抽入 session/。 */
class Phase4a2b1SourceContractTest {
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }

    private val eventWiring: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptEventWiring.kt").readText()).code
    }

    private val screenPlanFactory: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptScreenPlanFactory.kt").readText()).code
    }

    private val preparedBody: String by lazy { functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts) {") }

    @Test
    fun controllerDelegatesEventWiringAndScreenPlanCreationToSessionComponents() {
        requireOrder(
            preparedBody,
            "attemptEventWiring.wire(",
            "attemptScreenPlanFactory.build(",
            "streamPipeline.newScreenSender(",
        )
        assertEquals(1, Regex("""attemptEventWiring\.wire\(""").findAll(preparedBody).count())
        assertEquals(1, Regex("""attemptScreenPlanFactory\.build\(""").findAll(preparedBody).count())
        assertFalse("SessionController.startPreparedAttempt 不得直接构造 EventCommandRouter", preparedBody.contains("EventCommandRouter("))
        assertFalse("SessionController.startPreparedAttempt 不得直接构造 ScreenSenderPlan", preparedBody.contains("ScreenSenderPlan("))
    }

    @Test
    fun extractedComponentsHaveNoSessionControllerDependencyAndPreserveInvariants() {
        assertFalse("AttemptEventWiring 不得引用 SessionController", eventWiring.contains("SessionController"))
        assertFalse("AttemptScreenPlanFactory 不得引用 SessionController", screenPlanFactory.contains("SessionController"))

        assertEquals(1, Regex("""EventCommandRouter\(""").findAll(eventWiring).count())
        assertEquals(1, Regex("""connectEventChannel\(client,""").findAll(eventWiring).count())
        assertEquals(1, Regex("""client\.connectEventChannel\(""").findAll(eventWiring).count())

        assertTrue(screenPlanFactory.contains("DisplaySurfaceReport.fitWithinCanvasLimits("))
        assertEquals(2, Regex("""port\.isCurrentClient\(\)""").findAll(screenPlanFactory).count())
    }

    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "找不到函数 $signature" }
        val open = source.indexOf('{', start)
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
        }
        error("$signature 的函数体没有闭合")
    }

    private fun requireOrder(
        source: String,
        vararg fragments: String,
    ) {
        val normalized = source.replace(Regex("\\s+"), " ")
        var cursor = -1
        fragments.forEach { fragment ->
            val at = normalized.indexOf(fragment.replace(Regex("\\s+"), " "), cursor + 1)
            assertTrue("源码顺序缺失：$fragment", at > cursor)
            cursor = at
        }
    }
}
