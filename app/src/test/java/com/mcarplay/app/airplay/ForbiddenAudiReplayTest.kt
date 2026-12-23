package com.mcarplay.app.airplay

import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * 「奥迪 MMI 3315_5GHz 首连必拒」回放测试（2026-10-21 真机 sysdiagnose，
 * docs/PROTOCOL-NOTES.md §13a）：车机在自身就绪窗口内对配对请求一律 403
 * （真 iPhone 的 pair-verify 通过后照样在认证段被 403，18~20s 后车机自动
 * 重邀、第二次即成）。
 *
 * 脚本化接收端 = 回环 ServerSocket，对所有 pair-setup / pair-verify 请求
 * 恒回 `HTTP/1.1 403 Forbidden`，驱动真实 [AirPlayClient] 配对循环，断言：
 *  1. `pairingForbidden` 被置位（verify/认证段的 403 也要标记——旧实现只认
 *     pair-setup 段，导致主控误走「断 BT 重试」与「明文降级」两条歧路）；
 *  2. 退避节奏：403 后 ≥4.5s 才进入下一轮尝试（5s 退避，见
 *     [pairingRetryBackoffMs]），不再以 500ms 猛攻可能重置车机就绪状态机；
 *  3. 12s 窗口内 2~4 轮尝试、不产出密钥（对 403 车机没有可成功的路径）。
 */
class ForbiddenAudiReplayTest {
    @Test
    fun manualPairingDoesNotRedialAClosedPort() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val attempts = mutableListOf<Int>()
        val client =
            AirPlayClient(
                endpoint(port),
                log = {},
                context = null,
                retryTick = { attempts += it },
            )

        assertNull(client.runPairing(windowMillis = 3_000, retry = false))
        assertEquals(listOf(1), attempts)
    }

    @Test
    fun `首连 403 窗口 - 标记 forbidden 并按 5s 退避重试`() {
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        var nowMillis = 0L
        val delays = mutableListOf<Long>()
        val acceptor =
            thread(isDaemon = true, name = "forbidden-audi") {
                while (!server.isClosed) {
                    val sock =
                        try {
                            server.accept()
                        } catch (_: Exception) {
                            return@thread
                        }
                    sock.use { s ->
                        s.tcpNoDelay = true
                        s.soTimeout = 4_000
                        val input = BufferedInputStream(s.getInputStream())
                        val out = s.getOutputStream()
                        try {
                            while (true) {
                                val head = readHead(input) ?: break // 连接关闭：回到 accept 等下一连接
                                val length =
                                    Regex("Content-Length: *(\\d+)", RegexOption.IGNORE_CASE)
                                        .find(head)
                                        ?.groupValues
                                        ?.get(1)
                                        ?.toIntOrNull() ?: 0
                                if (length > 0) skipFully(input, length)
                                // 必须回显 CSeq：客户端按 CSeq 派发应答，缺了会当 10s 超时
                                val cseq =
                                    Regex("CSeq: *(\\d+)", RegexOption.IGNORE_CASE)
                                        .find(head)
                                        ?.groupValues
                                        ?.get(1) ?: "1"
                                out.write(
                                    "HTTP/1.1 403 Forbidden\r\nCSeq: $cseq\r\nContent-Length: 0\r\n\r\n"
                                        .toByteArray(Charsets.ISO_8859_1),
                                )
                                out.flush()
                            }
                        } catch (_: Exception) {
                            // 客户端断开换新连接（403 快路径行为），继续服务
                        }
                    }
                }
            }

        val client = AirPlayClient(endpoint(server.localPort), log = {}, context = null)
        val keys =
            try {
                client.runPairing(
                    windowMillis = 12_000,
                    retry = true,
                    nowMillis = { nowMillis },
                    sleep = { delay ->
                        check(delay > 0)
                        delays += delay
                        nowMillis += delay
                    },
                )
            } finally {
                runCatching { server.close() }
                runCatching { acceptor.join(1_000) }
            }

        assertNull("403 窗口内不可能建立密钥", keys)
        assertTrue("verify/认证段的 403 也必须置位 pairingForbidden", client.pairingForbidden)
        assertTrue(client.attemptedPairing)

        assertEquals(listOf(5_000L, 5_000L, 5_000L), delays)
    }

    private fun endpoint(port: Int) =
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "Audi_MMI_3315_5GHz",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = null,
            ipAddresses = listOf("127.0.0.1"),
        )

    /** 读到 HTTP 头结束（\r\n\r\n）；连接关闭返回 null。 */
    private fun readHead(input: InputStream): String? {
        val buf = StringBuilder()
        val chunk = ByteArray(1)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) return if (buf.isEmpty()) null else buf.toString()
            buf.append(chunk[0].toInt().toChar())
            if (buf.length >= 4 && buf.endsWith("\r\n\r\n")) return buf.toString()
            if (buf.length > 16_384) return buf.toString()
        }
    }

    private fun skipFully(
        input: InputStream,
        count: Int,
    ) {
        var left = count
        val buf = ByteArray(4096)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, buf.size))
            if (n < 0) return
            left -= n
        }
    }
}
