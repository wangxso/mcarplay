package com.mcarplay.app.bridge

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory

/**
 * 最小 RFC6455 WebSocket 客户端（只为配对的调试桥服务，不追求通用）：
 * 文本帧收发、掩码、ping/pong、close、服务端分片合并。
 *
 * 不引 okhttp/ws 依赖的原因：调试桥代码只进 remote 变体，但依赖仍会拖进构建；
 * 自家的服务端（ws 库）与已知的消息形态让 ~200 行的手写实现足够可靠。
 * wss:// 走系统默认 SSLSocketFactory（内网穿透服务如 Cloudflare Tunnel 提供有效
 * 证书）；自签/裸 IP 场景用 ws://（局域网或 http 隧道）。
 *
 * 线程模型：每个连接一根读线程（内部），发送在任意线程串行化；连接生命周期由
 * [BridgeClient] 管理（重连退避在那里）。
 */
class WsClient(
    private val url: String,
    private val listener: Listener,
    /** 显式联网通道（蜂窝）。车机会话期间进程默认路由被绑到无互联网的车机热点，
     *  必须从该网络建 socket + 解析 DNS 才能保持调试桥在线（见 [com.mcarplay.app.net.InternetRouteMonitor]）。 */
    private val network: android.net.Network? = null,
    /** 读超时：死连接检测（见 [connect] 内心跳说明）。 */
    private val readTimeoutMs: Int = 75_000,
    /**
     * 单帧写入期限：超时即关闭 socket。静默断链时发送缓冲写满，write 会无限期阻塞
     * 并占住 writeLock——心跳、读线程回 pong、上层的发送锁都会跟着卡住，读超时
     * 也就无从生效（PR #30 评审）。期限按蜂窝慢链路上 ~256KB 一批留足余量。
     */
    private val writeTimeoutMs: Long = 60_000,
) {
    interface Listener {
        fun onOpen()

        fun onText(text: String)

        fun onClosed(reason: String)
    }

    private val writeLock = Any()

    @Volatile
    private var socket: Socket? = null

    /** 最底层的 TCP socket（wss 叠在其上时与 [socket] 不同）；看门狗关它最可靠。 */
    @Volatile
    private var transport: Socket? = null

    @Volatile
    private var output: BufferedOutputStream? = null

    @Volatile
    private var closedByUs = false

    @Volatile
    private var alive = false
    val isConnected: Boolean get() = alive

    private val random = SecureRandom()

    /** 阻塞式连接（在调用线程完成握手；失败抛 IOException）。 */
    fun connect() {
        val secure = url.startsWith("wss://", ignoreCase = true)
        val rest = url.substring(if (secure) 6 else 5)
        val hostPortPath =
            if (rest.contains('/')) {
                val i = rest.indexOf('/')
                rest.substring(0, i) to rest.substring(i)
            } else {
                rest to "/"
            }
        val host = hostPortPath.first.substringBefore(':')
        val port =
            hostPortPath.first.substringAfter(':', if (secure) "443" else "80").toIntOrNull()
                ?: throw IOException("端口解析失败：$url")
        val path = hostPortPath.second.ifBlank { "/" }

        // 指定了网络时，DNS 也必须走该网络——系统默认 DNS 会落在车机热点上，解析公网域名失败
        val address =
            network?.let { n -> runCatching { n.getAllByName(host).firstOrNull() }.getOrNull() }
                ?: InetAddress.getByName(host)
        val plain =
            network?.socketFactory?.createSocket()?.also { s ->
                s.connect(InetSocketAddress(address, port), 8_000)
            }
                ?: run {
                    val s =
                        if (secure) {
                            (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket()
                        } else {
                            Socket()
                        }
                    s.connect(InetSocketAddress(address, port), 8_000)
                    s
                }
        val raw =
            if (secure && network != null) {
                // 已连接的明文 socket 上叠 TLS（host 用于 SNI；autoClose 关明文层）
                (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(plain, host, port, true)
            } else {
                plain
            }
        transport = plain
        raw.tcpNoDelay = true
        val input = BufferedInputStream(raw.getInputStream())
        val out = BufferedOutputStream(raw.getOutputStream())
        socket = raw
        output = out

        val key = ByteArray(16).also { random.nextBytes(it) }
        val keyB64 = android.util.Base64.encodeToString(key, android.util.Base64.NO_WRAP)
        val handshake =
            "GET $path HTTP/1.1\r\n" +
                "Host: $host:$port\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $keyB64\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n"
        out.write(handshake.toByteArray(Charsets.US_ASCII))
        out.flush()

        val head = readUntilHeaderEnd(input) ?: throw IOException("握手应答不完整")
        if (!head.startsWith("HTTP/1.1 101") && !head.startsWith("HTTP/1.0 101")) {
            throw IOException("握手被拒：${head.lineSequence().first()}")
        }
        alive = true
        listener.onOpen()
        // 死连接检测：25s 心跳 + 75s 读超时。蜂窝/NAT 静默断链（无 FIN）时 read
        // 永远阻塞、重连循环跟着卡死——2026-10-21 实测断后 4 分钟不重连，桥侧
        // 设备长期「离线」。心跳周期远小于读超时，健康连接不会误杀。
        socket?.soTimeout = readTimeoutMs
        val heartbeat =
            HEARTBEAT.scheduleAtFixedRate(
                {
                    if (!alive) return@scheduleAtFixedRate
                    runCatching { sendFrame(OPCODE_PING, ByteArray(0), mask = true) }
                        .onFailure { runCatching { socket?.close() } }
                },
                25,
                25,
                TimeUnit.SECONDS,
            )
        try {
            readLoop(input)
        } finally {
            heartbeat.cancel(false)
        }
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        val terminator = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            val bytes = buf.toByteArray()
            if (bytes.size >= 4 && bytes.copyOfRange(bytes.size - 4, bytes.size).contentEquals(terminator)) {
                return String(bytes, Charsets.ISO_8859_1)
            }
            if (bytes.size > 16_384) return null
        }
    }

    private fun readLoop(input: BufferedInputStream) {
        try {
            var fragmentOpcode = -1
            var fragmentBuffer: ByteArrayOutputStream? = null
            while (alive) {
                val frame = readFrame(input) ?: break
                when (frame.opcode) {
                    OPCODE_TEXT, OPCODE_BINARY -> {
                        if (fragmentBuffer != null) {
                            // 收到新数据帧却挂着未完成分片：丢弃旧分片重新开始
                            fragmentBuffer = null
                            fragmentOpcode = -1
                        }
                        if (frame.isFin) {
                            listener.onText(String(frame.payload, Charsets.UTF_8))
                        } else {
                            fragmentOpcode = frame.opcode
                            fragmentBuffer = ByteArrayOutputStream().also { it.write(frame.payload) }
                        }
                    }

                    OPCODE_CONTINUATION -> {
                        fragmentBuffer?.let { frag ->
                            frag.write(frame.payload)
                            if (frame.isFin) {
                                listener.onText(String(frag.toByteArray(), Charsets.UTF_8))
                                fragmentBuffer = null
                                fragmentOpcode = -1
                            }
                        }
                    }

                    OPCODE_PING -> runCatching { sendFrame(OPCODE_PONG, frame.payload, mask = true) }

                    OPCODE_PONG -> Unit

                    OPCODE_CLOSE -> {
                        val reason =
                            frame.payload
                                .drop(2)
                                .toByteArray()
                                .toString(Charsets.UTF_8)
                        listener.onClosed("对端关闭：$reason")
                        return
                    }
                }
            }
            listener.onClosed("读循环结束")
        } catch (error: IOException) {
            listener.onClosed("IO：${error.message}")
        } finally {
            alive = false
            runCatching { socket?.close() }
        }
    }

    private class Frame(
        val opcode: Int,
        val isFin: Boolean,
        val payload: ByteArray,
    )

    private fun readFrame(input: BufferedInputStream): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = ((input.read() and 0xFF).toLong() shl 8) or (input.read() and 0xFF).toLong()
        } else if (len == 127L) {
            len = 0
            repeat(8) { len = (len shl 8) or (input.read() and 0xFF).toLong() }
        }
        if (len < 0 || len > 8_000_000) return null
        val maskKey = if (masked) ByteArray(4).also { readFully(input, it) } else null
        val payload = ByteArray(len.toInt())
        readFully(input, payload)
        if (maskKey != null) {
            payload.forEachIndexed { index, _ -> payload[index] = (payload[index].toInt() xor maskKey[index % 4].toInt()).toByte() }
        }
        return Frame(opcode, fin, payload)
    }

    private fun readFully(
        input: BufferedInputStream,
        target: ByteArray,
    ) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw IOException("连接中断（读载荷）")
            offset += count
        }
    }

    /** 发送文本帧（连接断开时返回 false，由上层走重连）。 */
    fun sendText(text: String): Boolean = sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8), mask = true)

    private fun sendFrame(
        opcode: Int,
        payload: ByteArray,
        mask: Boolean,
    ): Boolean {
        val out = output ?: return false
        return try {
            synchronized(writeLock) {
                val deadline = WATCHDOG.schedule({ abort() }, writeTimeoutMs, TimeUnit.MILLISECONDS)
                try {
                    writeFrameLocked(out, opcode, payload, mask)
                } finally {
                    deadline.cancel(false)
                }
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    /** 写入超时：关闭 socket 解除阻塞的 write（读循环随之以 IO 异常收尾）。 */
    private fun abort() {
        alive = false
        runCatching { transport?.close() }
        runCatching { socket?.close() }
    }

    private fun writeFrameLocked(
        out: BufferedOutputStream,
        opcode: Int,
        payload: ByteArray,
        mask: Boolean,
    ) {
        val header = ByteArrayOutputStream()
        header.write(0x80 or opcode)
        val maskBit = if (mask) 0x80 else 0
        when {
            payload.size < 126 -> header.write(maskBit or payload.size)
            payload.size < 65536 -> {
                header.write(maskBit or 126)
                header.write((payload.size shr 8) and 0xFF)
                header.write(payload.size and 0xFF)
            }

            else -> {
                header.write(maskBit or 127)
                var v = payload.size.toLong()
                val shiftOrder = (7 downTo 0).map { it * 8 }
                shiftOrder.forEach { shift -> header.write(((v shr shift) and 0xFF).toInt()) }
                @Suppress("UNUSED_EXPRESSION")
                v = 0
            }
        }
        if (mask) {
            val key = ByteArray(4).also { random.nextBytes(it) }
            header.write(key)
            val masked = ByteArray(payload.size)
            payload.forEachIndexed { i, b -> masked[i] = (b.toInt() xor key[i % 4].toInt()).toByte() }
            out.write(header.toByteArray())
            out.write(masked)
        } else {
            out.write(header.toByteArray())
            out.write(payload)
        }
        out.flush()
    }

    fun close(
        code: Int = 1000,
        reason: String = "",
    ) {
        closedByUs = true
        alive = false
        val body = ByteArray(2 + reason.toByteArray(Charsets.UTF_8).size)
        body[0] = (code shr 8).toByte()
        body[1] = code.toByte()
        reason.toByteArray(Charsets.UTF_8).copyInto(body, 2)
        runCatching { sendFrame(OPCODE_CLOSE, body, mask = true) }
        runCatching { socket?.close() }
    }

    private companion object {
        const val OPCODE_CONTINUATION = 0x0
        const val OPCODE_TEXT = 0x1
        const val OPCODE_BINARY = 0x2
        const val OPCODE_CLOSE = 0x8
        const val OPCODE_PING = 0x9
        const val OPCODE_PONG = 0xA

        /** 心跳调度器（单线程守护：连接数量级=1，不值得按连接建线程）。 */
        val HEARTBEAT =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "ws-heartbeat").apply { isDaemon = true }
            }

        /** 写入期限看门狗：必须独立于 [HEARTBEAT]——心跳任务自己可能卡在 writeLock 上。 */
        val WATCHDOG =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "ws-write-watchdog").apply { isDaemon = true }
            }
    }
}
