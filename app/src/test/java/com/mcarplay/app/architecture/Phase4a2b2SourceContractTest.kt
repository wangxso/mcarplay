package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4a-2b Slice 2：媒体启动编排已从 SessionController 抽入 session/AttemptMediaStartup。 */
class Phase4a2b2SourceContractTest {
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }

    private val mediaStartup: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptMediaStartup.kt").readText()).code
    }

    private val preparedBody: String by lazy { functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts) {") }

    @Test
    fun controllerDelegatesMediaStartupThroughPortAndDropsDirectProtocolCalls() {
        assertEquals(1, Regex("""attemptMediaStartup\.start\(""").findAll(preparedBody).count())
        listOf(
            "if (!client.record())",
            "val screen = client.runScreenStream(",
            "sessionVideoSender.openDataPort()",
            "client.runIapTunnel(",
            "CarWithVideoNegotiation.decide(",
        ).forEach { moved ->
            assertFalse("SessionController.startPreparedAttempt 不得直接调用 $moved", preparedBody.contains(moved))
        }
    }

    @Test
    fun attemptMediaStartupHasNoReverseDependencyOnControllerOrUi() {
        listOf(
            "SessionController",
            "MainActivity",
            "SessionUiPort",
            "com.mcarplay.app.ui",
        ).forEach { forbidden ->
            assertFalse("AttemptMediaStartup 不得引用 $forbidden", mediaStartup.contains(forbidden))
        }
        assertTrue(mediaStartup.contains("internal class AttemptMediaStartup"))
        assertTrue(mediaStartup.contains("internal interface AttemptMediaStartupPort"))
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
}
