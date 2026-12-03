package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B-12：只有配对兜底条件可触发配对专用 BT 请求，且仍经原 helper 的 server→client 顺序。 */
class BluetoothDetachRequestTest {
    private val controllerRaw: String by lazy {
        SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()
    }

    private val controller: String by lazy { KotlinSource.scan(controllerRaw).code }

    private val runner: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptRunner.kt").readText()).code
    }

    private val requests: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/BluetoothDetachRequests.kt").readText()).code
    }

    @Test
    fun pairingFallbackUsesOnlyTheNamedRequestBeforeRebuild() {
        val fallback = functionBody(runner, "private fun pair(")
        requireOrder(
            fallback,
            "if (fallbackAfterFirstRound.useBtRetireHack) {",
            "session.retireBluetoothForPairingRetry()",
            "client = clients.create(attempt, discovered.endpoint, onMilestone)",
            "!scope.isActive",
            "clients.close(client)",
            "session.publishClient(attempt, client)",
            "network.drainPending(client)",
            "keys = clients.runPairing(client)",
        )
        assertFalse("配对线程不得绕过具名请求直接拆 BT", fallback.contains("detachActiveBtSessions(eaStopReason = null)"))
        assertFalse("配对退役不得发 EA", fallback.contains("eaStopReason = \""))
        assertFalse("配对退役不得停 server", fallback.contains("bluetoothServer?.stop()"))
        assertFalse("配对退役不得停 client", fallback.contains("bluetoothClient?.stop()"))
    }

    @Test
    fun productionAdapterAndNarrowRequestKeepReasonsAndOrderPinned() {
        assertTrue(
            containsNormalized(
                controllerRaw,
                "override fun retireBluetoothForPairingRetry() = " +
                    "this@SessionController.detachActiveBtSessions(eaStopReason = null)",
            ),
        )
        assertTrue(
            containsNormalized(
                controllerRaw,
                "override fun dropBluetoothAfterEndpointTimeout() = " +
                    "this@SessionController.detachActiveBtSessions(eaStopReason = \"空端点等待超时\")",
            ),
        )
        assertEquals(
            "控制器不得绕过 ConnectionSession 直接调用适配器实例",
            0,
            Regex("""bluetoothDetachRequests\.retireBluetoothForPairingRetry\(\)""").findAll(controller).count(),
        )
        assertEquals(
            "配对专用请求只能有一个 AttemptRunner 调用点",
            1,
            Regex("""session\.retireBluetoothForPairingRetry\(\)""").findAll(runner).count(),
        )
        assertTrue(requests.contains("internal interface BluetoothDetachRequests"))
        assertTrue(requests.contains("fun retireBluetoothForPairingRetry()"))
        assertTrue(requests.contains("fun dropBluetoothAfterEndpointTimeout()"))
        assertEquals("窄接口只登记两个请求", 2, Regex("""\bfun \w+\(""").findAll(requests).count())
        listOf("DisconnectLive", "detachCurrentSession", "eaStopReason", "stop(").forEach { forbidden ->
            assertFalse("非终态请求接口不得包含 $forbidden", requests.contains(forbidden))
        }

        val helper = functionBody(controller, "private fun detachActiveBtSessions(")
        requireOrder(
            helper,
            "bluetoothServer?.detachCurrentSession(eaStopReason)",
            "bluetoothClient?.detachCurrentSession(eaStopReason)",
        )
        assertFalse("helper 不得停止 BT 循环", helper.contains(".stop()"))
    }

    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "找不到函数 $signature" }
        val open = source.indexOf('{', start)
        check(open >= 0) { "$signature 没有函数体" }
        return normalize(balancedFrom(source, open))
    }

    private fun lambdaAfter(
        source: String,
        marker: String,
    ): String {
        val markerAt = source.indexOf(marker)
        check(markerAt >= 0) { "找不到 $marker" }
        val open = source.indexOf('{', markerAt + marker.length)
        check(open >= 0) { "$marker 后没有 lambda" }
        return normalize(balancedFrom(source, open))
    }

    private fun balancedFrom(
        source: String,
        open: Int,
    ): String {
        var depth = 0
        var index = open
        while (index < source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, index + 1)
                }
            }
            index++
        }
        error("花括号没有闭合")
    }

    private fun requireOrder(
        source: String,
        vararg fragments: String,
    ) {
        val normalized = normalize(source)
        var cursor = -1
        fragments.forEach { fragment ->
            val at = normalized.indexOf(normalize(fragment), cursor + 1)
            assertTrue("找不到或顺序错误：$fragment", at > cursor)
            cursor = at
        }
    }

    private fun normalize(source: String): String = source.replace(Regex("\\s+"), " ").trim()

    private fun containsNormalized(
        source: String,
        fragment: String,
    ): Boolean = normalize(source).contains(normalize(fragment))
}
