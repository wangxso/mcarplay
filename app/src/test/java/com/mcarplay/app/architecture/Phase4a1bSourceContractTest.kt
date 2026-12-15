package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4a-1b：生命周期载体只能代理既有槽，不能成为新的归属或资源真相源。 */
class Phase4a1bSourceContractTest {
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }

    private val attempt: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/Attempt.kt").readText()).code
    }

    private val connectionSession: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/ConnectionSession.kt").readText()).code
    }

    private val runner: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptRunner.kt").readText()).code
    }

    private val endpointBody: String by lazy { functionBody(controller, "private fun onCarPlayEndpoint(") }

    @Test
    fun controllerActivatesOnceThroughSessionAndKeepsScopeAsTheAuthority() {
        requireOrder(
            endpointBody,
            "val diagnosticAttempt = ConnectionDiagnostics.receiverAttempt()",
            "ReceiverDetectionRuntime.attach(endpoint.observation, diagnosticAttempt)",
            "val realScope = RealAttemptScope(",
            "val attempt = connectionSession.activateAttempt(",
            "AttemptInput(",
            "realScope,",
            "genericReceiverIdentityWarningPeer = null",
            "ConnectionDiagnostics.timeline.note(",
        )
        assertEquals(
            "控制器只能构造一次 ConnectionSession",
            1,
            Regex("""ConnectionSession\(""").findAll(controller).count(),
        )
        assertEquals(
            "控制器只能激活一次 Attempt",
            1,
            Regex("""connectionSession\.activateAttempt\(""").findAll(controller).count(),
        )
        val pair = functionBody(runner, "private fun pair(")
        assertEquals("Attempt 由激活方法返回后才发布", 2, Regex("""session\.publishClient\(""").findAll(pair).count())
        assertEquals(1, Regex("""connectionSession\.detachEmptyEndpointAttempt\(""").findAll(endpointBody).count())
        assertFalse("入口不得绕过 carrier 直接操作 registry", endpointBody.contains("attemptRegistry.activate("))
        assertFalse(endpointBody.contains("attemptRegistry.detachIfActive("))
        assertFalse(endpointBody.contains("attemptRegistry.bindClient("))
    }

    @Test
    fun attemptCarriesOnlyImmutableInputAndExistingScope() {
        assertTrue(attempt.contains("internal data class AttemptInput("))
        assertTrue(attempt.contains("internal class Attempt("))
        assertTrue(attempt.contains("val input: AttemptInput"))
        assertTrue(attempt.contains("val realScope: RealAttemptScope"))
        assertTrue(attempt.contains("get() = realScope"))
        assertTrue(attempt.contains("get() = realScope.id"))
        listOf("activeAttempt", "AutoCloseable", "fun close(", "var isActive", "var isCurrent", "currentClient").forEach {
            assertFalse("Attempt 不得复制生命周期状态：$it", attempt.contains(it))
        }
    }

    @Test
    fun connectionSessionDelegatesWithoutGuardsOrSecondState() {
        requireOrder(
            functionBody(connectionSession, "fun activateAttempt("),
            "registry.activate(scope)",
            "return Attempt(input, scope)",
        )
        requireOrder(
            functionBody(connectionSession, "fun detachEmptyEndpointAttempt("),
            "registry.detachIfActive(attempt.realScope)",
        )
        requireOrder(
            functionBody(connectionSession, "fun handoffCancelled("),
            "attemptHandoffCancelled(attempt.scope)",
            "handoff.owns(attempt.input.endpoint.observation)",
        )
        requireOrder(
            functionBody(connectionSession, "fun publishClient("),
            "clientSlot.current = client",
            "registry.bindClient(client, attempt.realScope)",
        )
        requireOrder(
            functionBody(connectionSession, "fun isCurrentClient("),
            "clientSlot.current === client",
        )

        listOf("activeAttempt", "closed", "CountDownLatch", "AutoCloseable", "cancel(", "supersede(").forEach {
            assertFalse("ConnectionSession 不得拥有第二份生命周期状态：$it", connectionSession.contains(it))
        }
        assertEquals(
            "身份查询只能由 client 槽回答",
            1,
            Regex("""clientSlot\.current === client""").findAll(connectionSession).count(),
        )
        assertFalse(connectionSession.contains("scope.isActive"))
        assertFalse(connectionSession.contains("connectionGeneration"))
    }

    @Test
    fun currentClientRemainsTheSingleLiveSlot() {
        requireOrder(
            controller,
            "@Volatile private var currentClient: AirPlayClient? = null",
            "override var current: AirPlayClient?",
            "get() = currentClient",
            "currentClient = value",
        )
        assertTrue(controller.contains("get() = currentClient"))
        assertTrue(controller.contains("currentClient = value"))
        assertTrue(controller.contains("override var current: AirPlayClient?"))
    }

    @Test
    fun twoNamedBluetoothRequestsAreReachedOnlyThroughSession() {
        assertEquals(
            "配对退役只有一个调用点",
            1,
            Regex("""session\.retireBluetoothForPairingRetry\(\)""").findAll(runner).count(),
        )
        assertEquals(
            "空端点超时只有一个调用点",
            1,
            Regex("""connectionSession\.dropBluetoothAfterEndpointTimeout\(\)""").findAll(controller).count(),
        )
        requireOrder(
            connectionSession,
            "fun retireBluetoothForPairingRetry() = bluetooth.retireBluetoothForPairingRetry()",
            "fun dropBluetoothAfterEndpointTimeout() = bluetooth.dropBluetoothAfterEndpointTimeout()",
        )
        requireOrder(
            runner,
            "session.retireBluetoothForPairingRetry()",
            "client = clients.create(",
        )
    }

    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "找不到函数：$signature" }
        val paramsOpen = source.indexOf('(', start)
        check(paramsOpen >= 0) { "$signature 缺少参数列表" }
        var depth = 0
        var i = paramsOpen
        while (i < source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) break
                }
            }
            i++
        }
        check(depth == 0) { "$signature 参数列表未闭合" }
        val open = source.indexOf('{', i)
        val equals = source.indexOf('=', i)
        if (equals >= 0 && (open < 0 || equals < open)) {
            val blockEnd = source.indexOf("\n\n", equals).let { if (it < 0) source.length else it }
            return source.substring(equals, blockEnd).trim()
        }
        check(open > i) { "$signature 缺少函数体" }
        var braces = 0
        var cursor = open
        while (cursor < source.length) {
            when (source[cursor]) {
                '{' -> braces++
                '}' -> {
                    braces--
                    if (braces == 0) return source.substring(open, cursor + 1)
                }
            }
            cursor++
        }
        error("$signature 函数体未闭合")
    }

    private fun requireOrder(
        source: String,
        vararg fragments: String,
    ) {
        val normalized = source.replace(Regex("\\s+"), " ")
        var cursor = -1
        fragments.forEach { fragment ->
            val at = normalized.indexOf(fragment.replace(Regex("\\s+"), " "), cursor + 1)
            assertTrue("找不到或顺序错误：$fragment", at > cursor)
            cursor = at
        }
    }
}
