package com.mcarplay.app.audio

import com.mcarplay.app.airplay.AirPlayCrypto
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.SocketProvider
import com.mcarplay.app.session.RealAttemptScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 音频 RTP 封包回环测试：加密后的线格式必须能被「接收端解密路径」逐字节还原
 * （对照 DiPlay `AudioStream.kt`：AAD=头 4..12、密文=12..n-8、nonce=尾 8B 小端）。
 */
class AudioSenderTest {
    private val key = ByteArray(32) { (it * 7 + 1).toByte() }

    private fun sender() =
        AudioSender(
            host = "127.0.0.1",
            dataPort = 5000,
            streamKey = key,
            log = {},
        )

    @Test
    fun telemetryObserverCannotInterruptAudioTransport() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 2000
            val observed = java.util.concurrent.CountDownLatch(2)
            val sender =
                AudioSender(
                    "127.0.0.1",
                    receiver.localPort,
                    key,
                    {},
                    onPacketSent = {
                        observed.countDown()
                        throw IllegalStateException("telemetry failure")
                    },
                )
            try {
                org.junit.Assert.assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES * 2))
                repeat(2) { receiver.receive(DatagramPacket(ByteArray(4096), 4096)) }
                org.junit.Assert.assertTrue(observed.await(2, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                sender.stopExternalSource()
            }
        }
    }

    @Test
    fun externalStallIsFilledWithSilenceOnContinuousTimeline() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 2000
            val sender = AudioSender("127.0.0.1", receiver.localPort, key, {})
            val pcm = ByteArray(AudioSender.PACKET_BYTES) { (it * 31 + 5).toByte() }
            try {
                org.junit.Assert.assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(pcm)
                // 之后上游断流：发送端应自己补静音包，seq/ts 逐包连续
                repeat(4) { index ->
                    val packet = DatagramPacket(ByteArray(4096), 4096)
                    receiver.receive(packet)
                    val wire = packet.data.copyOf(packet.length)
                    val sequence = ((wire[2].toInt() and 0xFF) shl 8) or (wire[3].toInt() and 0xFF)
                    val timestamp =
                        java.nio.ByteBuffer
                            .wrap(wire, 4, 4)
                            .int
                    assertEquals(index, sequence)
                    assertEquals(index * AudioSender.SAMPLES_PER_PACKET, timestamp)
                    val nonce = ByteArray(12).also { wire.copyOfRange(wire.size - 8, wire.size).copyInto(it, 4) }
                    val plain = AirPlayCrypto.chachaOpen(key, nonce, wire.copyOfRange(12, wire.size - 8), wire.copyOfRange(4, 12))
                    if (index == 0) {
                        assertArrayEquals(pcm, AudioSender.bigEndianS16(plain))
                    } else if (index == 1) {
                        // 第一帧补静音从最后真实样本淡出到 0（避免硬切爆音），其余保持全零。
                        val restored = AudioSender.bigEndianS16(plain)
                        val lastLeft = (pcm[pcm.size - 4].toInt() and 0xFF) or ((pcm[pcm.size - 3].toInt() and 0xFF) shl 8)
                        val lastRight = (pcm[pcm.size - 2].toInt() and 0xFF) or ((pcm[pcm.size - 1].toInt() and 0xFF) shl 8)
                        val firstLeft = (restored[0].toInt() and 0xFF) or ((restored[1].toInt() and 0xFF) shl 8)
                        val firstRight = (restored[2].toInt() and 0xFF) or ((restored[3].toInt() and 0xFF) shl 8)
                        assertEquals(lastLeft.toShort().toInt(), firstLeft.toShort().toInt())
                        assertEquals(lastRight.toShort().toInt(), firstRight.toShort().toInt())
                        val fadeBytes = 240 * AudioSender.CHANNELS * 2
                        assertArrayEquals(ByteArray(AudioSender.PACKET_BYTES - fadeBytes), restored.copyOfRange(fadeBytes, restored.size))
                    } else {
                        assertArrayEquals(ByteArray(AudioSender.PACKET_BYTES), plain)
                    }
                }
            } finally {
                sender.stopExternalSource()
            }
        }
    }

    @Test
    fun gapDiagnosticsIncludeClippingCountsAndFadeTransitionStats() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 2000
            val logLine = java.util.concurrent.CountDownLatch(1)
            val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
            val sender =
                AudioSender("127.0.0.1", receiver.localPort, key, { line ->
                    logs += line
                    if (line.startsWith("AUDIO: 外部 PCM 断流约")) logLine.countDown()
                })
            val pcm = ByteArray(AudioSender.PACKET_BYTES)
            // 第一个样本达到 +32767（削波诊断），最后一个样本非零（验证淡出边界）。
            pcm[0] = 0xFF.toByte()
            pcm[1] = 0x7F
            pcm[pcm.size - 4] = 0x20
            pcm[pcm.size - 3] = 0x4E
            // 恢复帧也带一个 +32767 削波样本，验证日志计入恢复帧处理后的统计。
            val resumed = ByteArray(AudioSender.PACKET_BYTES)
            resumed[0] = 0xFF.toByte()
            resumed[1] = 0x7F
            try {
                org.junit.Assert.assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(pcm)
                receiver.receive(DatagramPacket(ByteArray(4096), 4096))
                Thread.sleep(220L)
                sender.submitExternalPcm(resumed)
                org.junit.Assert.assertTrue("等待断流日志", logLine.await(2, java.util.concurrent.TimeUnit.SECONDS))
                val gapLog = logs.first { it.startsWith("AUDIO: 外部 PCM 断流约") }
                org.junit.Assert.assertTrue(gapLog, gapLog.contains("削波样本=2"))
                org.junit.Assert.assertTrue(gapLog, gapLog.contains("补静音段数=1"))
                org.junit.Assert.assertTrue(gapLog, gapLog.contains("淡入=1 淡出=1"))
                org.junit.Assert.assertTrue(gapLog, gapLog.contains("静音边界最大跳变=0"))
            } finally {
                sender.stopExternalSource()
            }
        }
    }

    @Test
    fun gapDiagnosticsIncludeResumedFrameBoundaryJumpWhenFadeDisabled() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 2000
            val logLine = java.util.concurrent.CountDownLatch(1)
            val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
            val sender =
                AudioSender("127.0.0.1", receiver.localPort, key, { line ->
                    logs += line
                    if (line.startsWith("AUDIO: 外部 PCM 断流约")) logLine.countDown()
                }, silenceFadeMs = 0)
            val pcm = ByteArray(AudioSender.PACKET_BYTES)
            // 最后真实样本 20000 → 硬切到静音的边界跳变 20000。
            pcm[pcm.size - 4] = 0x20
            pcm[pcm.size - 3] = 0x4E
            val resumed = ByteArray(AudioSender.PACKET_BYTES)
            // 恢复帧首样本 30000 → 静音到恢复帧的边界跳变 30000，日志必须计入恢复帧。
            resumed[0] = 0x30
            resumed[1] = 0x75
            try {
                org.junit.Assert.assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(pcm)
                receiver.receive(DatagramPacket(ByteArray(4096), 4096))
                Thread.sleep(220L)
                sender.submitExternalPcm(resumed)
                org.junit.Assert.assertTrue("等待断流日志", logLine.await(2, java.util.concurrent.TimeUnit.SECONDS))
                val gapLog = logs.first { it.startsWith("AUDIO: 外部 PCM 断流约") }
                org.junit.Assert.assertTrue(gapLog, gapLog.contains("淡入=0 淡出=0"))
                org.junit.Assert.assertTrue(gapLog, gapLog.contains("补静音段数=1"))
                org.junit.Assert.assertTrue(gapLog, gapLog.contains("静音边界最大跳变=30000"))
            } finally {
                sender.stopExternalSource()
            }
        }
    }

    @Test
    fun externalPcmIsReassembledAndEncryptedAcrossProducerChunks() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 2000
            val sender = AudioSender("127.0.0.1", receiver.localPort, key, {})
            val pcm = ByteArray(AudioSender.PACKET_BYTES * 2) { (it * 17).toByte() }
            try {
                org.junit.Assert.assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(pcm.copyOfRange(0, 4))
                sender.submitExternalPcm(pcm.copyOfRange(4, 2000))
                sender.submitExternalPcm(pcm.copyOfRange(2000, pcm.size))
                val restored = java.io.ByteArrayOutputStream()
                repeat(2) { index ->
                    val packet = DatagramPacket(ByteArray(4096), 4096)
                    receiver.receive(packet)
                    val wire = packet.data.copyOf(packet.length)
                    assertEquals(index, wire[3].toInt() and 0xFF)
                    val nonce = ByteArray(12).also { wire.copyOfRange(wire.size - 8, wire.size).copyInto(it, 4) }
                    val plain = AirPlayCrypto.chachaOpen(key, nonce, wire.copyOfRange(12, wire.size - 8), wire.copyOfRange(4, 12))
                    restored.write(AudioSender.bigEndianS16(plain))
                }
                assertArrayEquals(pcm, restored.toByteArray())
            } finally {
                sender.stopExternalSource()
                org.junit.Assert.assertFalse(sender.isRunning)
            }
        }
    }

    @Test
    fun gapDropsPartialPreGapPcmBeforeResuming() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 2_000
            val sender = AudioSender("127.0.0.1", receiver.localPort, key, {}, silenceFadeMs = 0)
            val old = ByteArray(AudioSender.PACKET_BYTES + 400) { 0x11 }
            val resumed = ByteArray(AudioSender.PACKET_BYTES * 2) { 0x22 }
            try {
                assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(old)
                assertArrayEquals(ByteArray(AudioSender.PACKET_BYTES) { 0x11 }, receivePcm(receiver))
                // 收到第一个补静音帧，确认已进入断流补静音；恢复前的半帧不得带入恢复帧。
                assertArrayEquals(ByteArray(AudioSender.PACKET_BYTES), receivePcm(receiver))
                sender.submitExternalPcm(resumed)
                var resumedFrame: ByteArray
                do {
                    resumedFrame = receivePcm(receiver)
                } while (resumedFrame.all { it == 0.toByte() })
                assertArrayEquals(ByteArray(AudioSender.PACKET_BYTES) { 0x22 }, resumedFrame)
            } finally {
                sender.stopExternalSource()
            }
        }
    }

    @Test
    fun partialResumedPcmIsRetainedAcrossContinuingSilenceFill() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 2_000
            val sender = AudioSender("127.0.0.1", receiver.localPort, key, {}, silenceFadeMs = 0)
            val old = ByteArray(AudioSender.PACKET_BYTES + 400) { 0x11 }
            val resumedHead = ByteArray(400) { 0x33 }
            val resumedTail = ByteArray(AudioSender.PACKET_BYTES - 400) { 0x44 }
            try {
                assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(old)
                assertArrayEquals(ByteArray(AudioSender.PACKET_BYTES) { 0x11 }, receivePcm(receiver))
                assertArrayEquals(ByteArray(AudioSender.PACKET_BYTES), receivePcm(receiver))
                // 断流恢复后的半帧会被后续补静音帧跨过，不能再次清掉。
                sender.submitExternalPcm(resumedHead)
                Thread.sleep(30L)
                sender.submitExternalPcm(resumedTail)
                var resumedFrame: ByteArray
                do {
                    resumedFrame = receivePcm(receiver)
                } while (resumedFrame.all { it == 0.toByte() })
                assertArrayEquals(resumedHead + resumedTail, resumedFrame)
            } finally {
                sender.stopExternalSource()
            }
        }
    }

    private fun receivePcm(receiver: DatagramSocket): ByteArray {
        val packet = DatagramPacket(ByteArray(4096), 4096)
        receiver.receive(packet)
        val wire = packet.data.copyOf(packet.length)
        val nonce = ByteArray(12).also { wire.copyOfRange(wire.size - 8, wire.size).copyInto(it, 4) }
        val plain = AirPlayCrypto.chachaOpen(key, nonce, wire.copyOfRange(12, wire.size - 8), wire.copyOfRange(4, 12))
        return AudioSender.bigEndianS16(plain)
    }

    @Test
    fun headerFieldsMatchCarPlayRtpConvention() {
        val pcm = ByteArray(AudioSender.PACKET_BYTES) { it.toByte() }
        val wire = sender().sealPacket(pcm, sequence = 0x1234, timestamp = 512, nonceCounter = 0)

        // version=2；PT=100（catplay 直接以 stream type 作 PT）
        assertEquals(0x80, wire[0].toInt() and 0xFF)
        assertEquals(100, wire[1].toInt() and 0x7F)
        // sequence BE
        assertEquals(0x12, wire[2].toInt() and 0xFF)
        assertEquals(0x34, wire[3].toInt() and 0xFF)
        // timestamp BE = 512
        assertEquals(0, wire[4].toInt() and 0xFF)
        assertEquals(0, wire[5].toInt() and 0xFF)
        assertEquals(2, wire[6].toInt() and 0xFF)
        assertEquals(0, wire[7].toInt() and 0xFF)
        // 总长 = 12 头 + 明文 + 16 tag + 8 nonce
        assertEquals(12 + pcm.size + 16 + 8, wire.size)
    }

    @Test
    fun receiverDecryptPathRestoresPcm() {
        val pcm = ByteArray(AudioSender.PACKET_BYTES) { ((it * 13) and 0xFF).toByte() }
        val wire = sender().sealPacket(pcm, sequence = 7, timestamp = 1024, nonceCounter = 42)

        // —— 复刻接收端解密（DiPlay AudioStream.runData + AndroidMediaSink LPCM 路径）——
        val aad = wire.copyOfRange(4, 12)
        val sealedEnd = wire.size - 8
        val sealed = wire.copyOfRange(12, sealedEnd)
        val shortNonce = wire.copyOfRange(sealedEnd, wire.size)
        val nonce = ByteArray(12).also { shortNonce.copyInto(it, 4) }

        val decrypted = AirPlayCrypto.chachaOpen(key, nonce, sealed, aad)
        // 线格式为**大端 s16**（接收端会 byteSwapS16 转回小端喂 AudioTrack）：
        // 解密结果应等于原 PCM 换序，换回后与原 PCM 一致。
        val receiverPcm = AudioSender.bigEndianS16(decrypted) // 接收端 byteSwapS16（换序是对合运算）
        assertArrayEquals(pcm, receiverPcm)
    }

    @Test
    fun wirePayloadIsByteSwappedRelativeToCapture() {
        val pcm = byteArrayOf(0x34, 0x12, 0x78, 0x56) // 小端样本 0x1234, 0x5678
        val wire = sender().sealPacket(pcm, sequence = 0, timestamp = 0, nonceCounter = 0)
        val decrypted =
            AirPlayCrypto.chachaOpen(
                key,
                ByteArray(12).also { wire.copyOfRange(wire.size - 8, wire.size).copyInto(it, 4) },
                wire.copyOfRange(12, wire.size - 8),
                wire.copyOfRange(4, 12),
            )
        // 线上应为大端：0x12 0x34 0x56 0x78
        assertArrayEquals(byteArrayOf(0x12, 0x34, 0x56, 0x78), decrypted)
    }

    @Test
    fun distinctNoncesProduceDistinctCiphertext() {
        val pcm = ByteArray(AudioSender.PACKET_BYTES)
        val first = sender().sealPacket(pcm, 0, 0, nonceCounter = 0)
        val second = sender().sealPacket(pcm, 0, 0, nonceCounter = 1)
        val cipherA = first.copyOfRange(12, first.size - 8)
        val cipherB = second.copyOfRange(12, second.size - 8)
        // 明文相同但 nonce 递增：密文必须不同（防 nonce 复用）
        org.junit.Assert.assertFalse(cipherA.contentEquals(cipherB))
    }

    @Test
    fun legacySenderWithoutLeaseEmitsNoSocketLeaseDiagnostics() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { receiver ->
            receiver.soTimeout = 2_000
            val logs = CopyOnWriteArrayList<String>()
            val sender = AudioSender("127.0.0.1", receiver.localPort, key, logs::add)
            try {
                assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES))
                receiver.receive(DatagramPacket(ByteArray(4096), 4096))
            } finally {
                sender.stopExternalSource()
            }
            assertTrue(logs.none { it.contains("socket lease") })
        }
    }

    @Test
    fun leaseSocketBackedSenderUsesDataAndSyncSockets() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { dataReceiver ->
            DatagramSocket(0, loopback).use { syncReceiver ->
                dataReceiver.soTimeout = 2_000
                syncReceiver.soTimeout = 2_000
                val provider = RecordingProvider()
                val logs = CopyOnWriteArrayList<String>()
                val lease = SocketLease(provider, logs::add)
                val sender =
                    AudioSender(
                        host = "127.0.0.1",
                        dataPort = dataReceiver.localPort,
                        streamKey = key,
                        log = logs::add,
                        controlPort = syncReceiver.localPort,
                        socketLease = lease,
                    )
                try {
                    assertTrue(sender.startExternalSource())
                    assertEquals("主音频与同步包各创建一个租约 Socket", 2, provider.udpCalls.get())
                    sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES))
                    dataReceiver.receive(DatagramPacket(ByteArray(4096), 4096))
                    syncReceiver.receive(DatagramPacket(ByteArray(4096), 4096))
                } finally {
                    sender.stopExternalSource()
                    lease.close()
                }
                assertEquals(1, logs.count { it == "NETWORK: socket lease active vpn=false" })
                assertTrue("租约关闭后数据与同步 Socket 必须全部关闭", provider.sockets.all { it.isClosed })
            }
        }
    }

    @Test
    fun leaseBindFailureFallsBackForDataAndSyncWithSingleDiagnostic() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { dataReceiver ->
            DatagramSocket(0, loopback).use { syncReceiver ->
                dataReceiver.soTimeout = 2_000
                syncReceiver.soTimeout = 2_000
                val provider = RecordingProvider(failure = SocketException("Network is unreachable"))
                val logs = CopyOnWriteArrayList<String>()
                val lease = SocketLease(provider, logs::add, vpnActive = { true })
                val sender =
                    AudioSender(
                        host = "127.0.0.1",
                        dataPort = dataReceiver.localPort,
                        streamKey = key,
                        log = logs::add,
                        controlPort = syncReceiver.localPort,
                        socketLease = lease,
                    )
                try {
                    assertTrue("绑定失败回退未绑定 Socket 后音频仍应启动", sender.startExternalSource())
                    assertEquals(2, provider.udpCalls.get())
                    sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES))
                    dataReceiver.receive(DatagramPacket(ByteArray(4096), 4096))
                    syncReceiver.receive(DatagramPacket(ByteArray(4096), 4096))
                } finally {
                    sender.stopExternalSource()
                    lease.close()
                }
                assertEquals(1, logs.count { it.contains("NETWORK: socket lease bind_failed") })
                assertTrue(logs.any { it.contains("kind=udp reason=network_unreachable vpn=true") })
                assertTrue(logs.none { it.contains("socket lease active") })
            }
        }
    }

    @Test(timeout = 10_000L)
    fun closingLeaseClosesSenderSocketsAndRepeatedStopIsSafe() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { dataReceiver ->
            DatagramSocket(0, loopback).use { syncReceiver ->
                val provider = RecordingProvider()
                val logs = CopyOnWriteArrayList<String>()
                val lease = SocketLease(provider, logs::add)
                val sender =
                    AudioSender(
                        host = "127.0.0.1",
                        dataPort = dataReceiver.localPort,
                        streamKey = key,
                        log = logs::add,
                        controlPort = syncReceiver.localPort,
                        socketLease = lease,
                    )
                try {
                    assertTrue(sender.startExternalSource())
                    assertEquals(2, provider.udpCalls.get())
                    assertTrue(provider.sockets.none { it.isClosed })
                    lease.close()
                    lease.close()
                    assertTrue("取消/teardown 关闭租约后 Socket 必须关闭且重复关闭安全", provider.sockets.all { it.isClosed })
                } finally {
                    sender.stopExternalSource()
                    sender.stopExternalSource()
                    lease.close()
                }
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseTeardownWhileExternalAudioRunsStopsWithoutSocketClosedErrorLogs() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { dataReceiver ->
            DatagramSocket(0, loopback).use { syncReceiver ->
                dataReceiver.soTimeout = 2_000
                val provider = RecordingProvider()
                val logs = CopyOnWriteArrayList<String>()
                val lease = SocketLease(provider, logs::add)
                val scope = RealAttemptScope("audio-lease-teardown", null)
                scope.own(lease)
                val sender =
                    AudioSender(
                        host = "127.0.0.1",
                        dataPort = dataReceiver.localPort,
                        streamKey = key,
                        log = logs::add,
                        controlPort = syncReceiver.localPort,
                        socketLease = lease,
                    )
                try {
                    assertTrue(sender.startExternalSource())
                    assertEquals(2, provider.udpCalls.get())
                    sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES))
                    dataReceiver.receive(DatagramPacket(ByteArray(4096), 4096))
                    // 模拟 disconnect：cancelActive 先关闭 scope-owned 租约，早于 retireSession 的 stopAudio。
                    scope.cancel(DiagnosticCode.USER_STOP)
                    Thread.sleep(250L)
                    assertTrue(
                        "teardown 后不得产生伪 UDP 发送错误日志",
                        logs.none { it.contains("AUDIO: UDP 发送失败") || it.contains("AUDIO: UDP 持续发送失败") },
                    )
                    assertTrue("teardown 后不得产生伪同步包错误日志", logs.none { it.contains("AUDIO: 同步包发送失败") })
                } finally {
                    scope.cancel(DiagnosticCode.USER_STOP)
                    sender.stopExternalSource()
                    sender.stopExternalSource()
                    lease.close()
                }
                assertTrue(provider.sockets.all { it.isClosed })
            }
        }
    }

    @Test(timeout = 10_000L)
    fun closedSyncSocketErrorIsIgnoredWhileLeaseIsActive() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { dataReceiver ->
            dataReceiver.soTimeout = 2_000
            val logs = CopyOnWriteArrayList<String>()
            val closeOnSend = CloseOnSendDatagramSocket()
            var calls = 0
            val provider =
                object : SocketProvider {
                    override fun tcp(): Socket = Socket()

                    override fun udp(): DatagramSocket {
                        calls++
                        return if (calls == 1) DatagramSocket(0, loopback) else closeOnSend
                    }

                    override fun bind(socket: Socket) = Unit

                    override fun bind(socket: DatagramSocket) = Unit
                }
            val lease = SocketLease(provider, logs::add)
            val sender =
                AudioSender(
                    host = "127.0.0.1",
                    dataPort = dataReceiver.localPort,
                    streamKey = key,
                    log = logs::add,
                    controlPort = 40_001,
                    socketLease = lease,
                )
            try {
                assertTrue(sender.startExternalSource())
                sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES))
                dataReceiver.receive(DatagramPacket(ByteArray(4096), 4096))
                Thread.sleep(150L)
                assertTrue("同步 Socket 被本地关闭后不得记录伪发送失败", logs.none { it.contains("AUDIO: 同步包发送失败") })
            } finally {
                sender.stopExternalSource()
                lease.close()
            }
            assertTrue(closeOnSend.isClosed)
        }
    }

    private class CloseOnSendDatagramSocket : DatagramSocket(null as SocketAddress?) {
        @Volatile
        private var closedOnSend = false

        override fun send(p: DatagramPacket) {
            closedOnSend = true
            throw SocketException("Socket closed")
        }

        override fun isClosed(): Boolean = closedOnSend || super.isClosed()

        override fun close() {
            closedOnSend = true
            super.close()
        }
    }

    private class RecordingProvider(
        private val failure: Exception? = null,
    ) : SocketProvider {
        val sockets = CopyOnWriteArrayList<DatagramSocket>()
        val udpCalls = AtomicInteger()

        override fun tcp(): Socket = Socket()

        override fun udp(): DatagramSocket {
            udpCalls.incrementAndGet()
            failure?.let { throw it }
            return DatagramSocket(0, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        }

        override fun bind(socket: Socket) = Unit

        override fun bind(socket: DatagramSocket) = Unit
    }
}
