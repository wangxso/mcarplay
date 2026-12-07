package com.mcarplay.app.airplay

import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Base64

/**
 * 进程异常退出后的一次性后台恢复客户端：在短超时内尝试 `/pair-verify`（复用本地保存密钥）
 * 并发送会话级 `TEARDOWN`，协助车机释放上一个未正常关闭的 AirPlay 会话。
 */
internal object AirPlayRecoveryTeardown {
    internal const val IDENTITY_PREFS = "airplay_identity"
    private const val SOURCE_VERSION = "566.25.21"
    private const val DEFAULT_CONNECT_TIMEOUT_MS = 600
    private const val DEFAULT_IO_TIMEOUT_MS = 1_000

    internal data class Target(
        val host: String,
        val port: Int,
        val controlEncrypted: Boolean,
        val receiverPairingId: String? = null,
        val receiverPublicKey: ByteArray? = null,
        val hkpHeader: String = "2",
        val sessionUri: String? = null,
    )

    internal fun loadSavedIdentity(context: Context?): ControllerIdentity? {
        val preferences = context?.getSharedPreferences(IDENTITY_PREFS, Context.MODE_PRIVATE) ?: return null
        val storedId = preferences.getString("pairingId", null)?.takeIf { it.isNotBlank() } ?: return null
        val storedPrivate = preferences.getString("privateKey", null)?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val privateKey = Base64.getDecoder().decode(storedPrivate)
            val publicKey = AirPlayCrypto.ed25519PublicKey(privateKey)
            ControllerIdentity(storedId, privateKey, publicKey)
        }.getOrNull()
    }

    internal fun run(
        target: Target,
        identity: ControllerIdentity?,
        socketFactory: () -> Socket = { Socket() },
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        ioTimeoutMs: Int = DEFAULT_IO_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false },
        onSocketOpen: (Socket) -> Unit = {},
        onSocketClose: (Socket) -> Unit = {},
        log: (String) -> Unit = {},
    ): Boolean {
        if (target.host.isBlank() || target.port <= 0 || isCancelled()) return false
        if (target.controlEncrypted && identity == null) {
            log("AIRPLAY: 恢复 TEARDOWN 跳过——缺少本地控制器身份密钥")
            return false
        }
        val socket = socketFactory()
        onSocketOpen(socket)
        try {
            if (isCancelled()) return false
            val address = resolveAddress(target.host)
            socket.soTimeout = ioTimeoutMs
            socket.connect(InetSocketAddress(address, target.port), connectTimeoutMs)
            if (isCancelled()) return false

            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val framer = RtspFramer()
            var nextCSeq = 1
            var cipher: ControlCipher? = null

            if (target.controlEncrypted) {
                val controller = requireNotNull(identity)
                val transport =
                    TlvTransport { path, body ->
                        if (isCancelled()) throw IOException("恢复已取消")
                        val cseq = nextCSeq++
                        val extraHeaders =
                            buildList {
                                add("X-Apple-HKP" to target.hkpHeader)
                                if (path.endsWith("pair-verify")) add("X-Apple-PD" to "1")
                            }
                        val (statusLine, responseBody) =
                            exchangeRtsp(
                                input = input,
                                output = output,
                                framer = framer,
                                cipher = null,
                                cseq = cseq,
                                method = "POST",
                                path = path,
                                body = body,
                                contentType = "application/pairing+tlv8",
                                extraHeaders = extraHeaders,
                                isCancelled = isCancelled,
                            )
                        if (!statusLine.contains("200")) {
                            throw IOException("POST $path 应答 [$statusLine]")
                        }
                        responseBody
                    }
                val keys =
                    PairVerifyClient(controller, transport, log).run(
                        receiverStaticPublicKey = target.receiverPublicKey,
                        expectedReceiverId = target.receiverPairingId,
                    )
                cipher = ControlCipher(keys.phoneReadKey, keys.phoneWriteKey)
                framer.reset()
            }

            if (isCancelled()) return false
            val teardownPath = AirPlaySessionUri.resolve(target.sessionUri, "TEARDOWN", "/")
            val (statusLine, _) =
                exchangeRtsp(
                    input = input,
                    output = output,
                    framer = framer,
                    cipher = cipher,
                    cseq = nextCSeq++,
                    method = "TEARDOWN",
                    path = teardownPath,
                    body = BinaryPlist.encode(emptyMap<String, Any?>()),
                    contentType = "application/x-apple-binary-plist",
                    extraHeaders = emptyList(),
                    isCancelled = isCancelled,
                )
            return statusLine.contains("200")
        } finally {
            onSocketClose(socket)
            runCatching { socket.close() }
        }
    }

    private fun exchangeRtsp(
        input: InputStream,
        output: java.io.OutputStream,
        framer: RtspFramer,
        cipher: ControlCipher?,
        cseq: Int,
        method: String,
        path: String,
        body: ByteArray,
        contentType: String,
        extraHeaders: List<Pair<String, String>>,
        isCancelled: () -> Boolean,
    ): Pair<String, ByteArray> {
        val head =
            "$method $path RTSP/1.0\r\n" +
                "CSeq: $cseq\r\n" +
                "User-Agent: AirPlay/$SOURCE_VERSION\r\n" +
                "Content-Type: $contentType\r\n" +
                extraHeaders.joinToString("") { "${it.first}: ${it.second}\r\n" } +
                "Content-Length: ${body.size}\r\n" +
                "\r\n"
        val plaintext = head.toByteArray(Charsets.US_ASCII) + body
        val wire = cipher?.encrypt(plaintext) ?: plaintext
        output.write(wire)
        output.flush()

        var cipherPending = ByteArray(0)
        val buffer = ByteArray(4096)
        while (!isCancelled()) {
            val count = input.read(buffer)
            if (count < 0) throw IOException("恢复通道 EOF（$method $path）")
            val chunk = buffer.copyOf(count)
            val data =
                if (cipher == null) {
                    chunk
                } else {
                    cipherPending += chunk
                    val decrypted = cipher.decrypt(cipherPending)
                    cipherPending = decrypted.rest
                    decrypted.data
                }
            if (data.isEmpty()) continue
            val messages = framer.offer(data)
            val matched =
                messages.firstOrNull { msg ->
                    val parsedCSeq =
                        CSEQ_REGEX
                            .find(msg.head)
                            ?.groupValues
                            ?.get(1)
                            ?.toIntOrNull()
                    parsedCSeq == null || parsedCSeq == cseq
                }
            if (matched != null) return matched.firstLine to matched.body
        }
        throw IOException("恢复已取消（$method $path）")
    }

    private fun resolveAddress(host: String): InetAddress {
        val address = InetAddress.getByName(host)
        if (address is Inet6Address && address.isLinkLocalAddress && address.scopeId == 0) {
            val zone = host.substringAfter('%', "").takeIf { it.isNotEmpty() }
            val iface = zone?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() } ?: wifiInterface()
            if (iface != null) {
                return Inet6Address.getByAddress(null, address.address, iface)
            }
        }
        return address
    }

    private fun wifiInterface(): NetworkInterface? {
        val candidates =
            runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            }.getOrDefault(emptyList())
        return candidates.firstOrNull { nic ->
            nic.isUp &&
                !nic.isLoopback &&
                (nic.name.startsWith("wlan") || nic.name.startsWith("ap") || nic.name.startsWith("eth"))
        } ?: candidates.firstOrNull { nic -> nic.isUp && !nic.isLoopback }
    }

    private val CSEQ_REGEX = Regex("CSeq:\\s*(\\d+)", RegexOption.IGNORE_CASE)
}
