package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 空端点 5 分钟超时：原三条件与 CAS 成功后只发一次具名请求，不新增 scope 门槛。 */
class PendingEndpointTimeoutTest {
    private val controllerRaw: String by lazy {
        SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()
    }

    private val controller: String by lazy { KotlinSource.scan(controllerRaw).code }

    private val requests: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/BluetoothDetachRequests.kt").readText()).code
    }

    @Test
    fun timeoutRequestRunsOnlyAfterTheOriginalCasCondition() {
        val watcher = functionBody(controller, "private fun watchForPendingStartSession(")
        assertTrue(
            Regex(
                """if \(!connectCancelled\s*&&\s*!sessionStarting\.get\(\)\s*&&\s*""" +
                    """pendingStartSessionEndpoint\.compareAndSet\(pending, null\)\s*\)""",
            ).containsMatchIn(watcher),
        )
        requireOrder(
            watcher,
            "PENDING_START_SESSION_WAIT_MS",
            "fun stillPending(): Boolean = pendingStartSessionEndpoint.get() === pending",
            "if (!connectCancelled &&",
            "!sessionStarting.get() &&",
            "pendingStartSessionEndpoint.compareAndSet(pending, null)",
            "connectionSession.dropBluetoothAfterEndpointTimeout()",
        )
        assertFalse("空端点超时不应要求活跃 Attempt scope", watcher.contains("scope.isActive"))
        assertEquals(
            "控制器不得绕过 ConnectionSession 直接调用适配器实例",
            0,
            Regex("""bluetoothDetachRequests\.dropBluetoothAfterEndpointTimeout\(\)""").findAll(controller).count(),
        )
        assertEquals(
            "超时具名请求只能有一个生产调用点",
            1,
            Regex("""connectionSession\.dropBluetoothAfterEndpointTimeout\(\)""").findAll(controller).count(),
        )
        assertFalse("超时路径不得绕过具名请求", watcher.contains("detachActiveBtSessions(eaStopReason ="))
        assertTrue(
            "生产适配器必须固定非 null 超时原因",
            normalize(controllerRaw).contains(
                normalize(
                    "override fun dropBluetoothAfterEndpointTimeout() = " +
                        "this@SessionController.detachActiveBtSessions(eaStopReason = \"空端点等待超时\")",
                ),
            ),
        )
    }

    @Test
    fun narrowRequestDoesNotOwnTerminalDisconnectAndHelperKeepsServerBeforeClient() {
        assertTrue(requests.contains("fun dropBluetoothAfterEndpointTimeout()"))
        assertFalse("非终态接口不处理 DisconnectLive", requests.contains("DisconnectLive"))
        assertFalse("非终态接口不直接操作 Bluetooth server/client", requests.contains("detachCurrentSession"))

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
}
