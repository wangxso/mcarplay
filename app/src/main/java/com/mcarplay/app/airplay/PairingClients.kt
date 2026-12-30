package com.mcarplay.app.airplay

import java.io.IOException

/** TLV8 请求/应答传输抽象：真实实现走 RTSP POST，测试用 mock 接收端直连。 */
fun interface TlvTransport {
    /** 发送一个 TLV8 请求体，返回接收端的 TLV8 应答体。 */
    fun exchange(
        path: String,
        body: ByteArray,
    ): ByteArray
}

/** 手机（控制器）长期身份：ed25519 密钥对 + 配对 ID，首次使用时生成。 */
class ControllerIdentity(
    val pairingId: String,
    val privateKey: ByteArray,
    val publicKey: ByteArray,
)

/**
 * AirPlay /pair-setup 客户端（M1/M3/M5）。
 * 参考接收端：固定码 SRP-6a（"Pair-Setup"/"3939"），之后在加密信封里交换长期 ed25519 公钥。
 */
class PairSetupClient(
    private val identity: ControllerIdentity,
    private val transport: TlvTransport,
    private val log: (String) -> Unit,
) {
    /** 完成后接收端已保存我们的长期公钥；返回接收端静态身份（来自 M6，可选用）。 */
    fun run(): ReceiverIdentity? {
        // M1: 请求 SRP 参数（Method=None + State=1，对照 catplay PairSetup::start）。
        // B 首字节为 0 时补零/去零两种编码不同，接收端用哪种无从得知（见 Srp6aClient）：
        // 尚未提交证明，重发 M1 换一个 B 不消耗接收端的失败计数。
        var salt: ByteArray
        var serverPublic: ByteArray
        var round = 0
        while (true) {
            round++
            val m2 =
                decodePairingResponse(
                    "/pair-setup",
                    2,
                    transport.exchange(
                        "/pair-setup",
                        Tlv8.encode(
                            listOf(
                                Tlv8.Item(Tlv8.TYPE_METHOD, byteArrayOf(0)),
                                Tlv8.Item(Tlv8.TYPE_STATE, byteArrayOf(1)),
                            ),
                        ),
                    ),
                )
            salt = m2[Tlv8.TYPE_SALT] ?: throw IOException("pair-setup M2 缺少 salt")
            serverPublic = m2[Tlv8.TYPE_PUBLIC_KEY] ?: throw IOException("pair-setup M2 缺少 publicKey")
            log("pair-setup: M2 收到 SRP 参数 salt=${salt.size}B B=${serverPublic.size}B")
            if (Srp6aClient.isFullLength(serverPublic) || round >= MAX_M1_ROUNDS) break
            log("pair-setup: B 首字节为 0（填充约定可能与接收端不一致）→ 重发 M1 换 B（第 $round 次）")
        }

        // M3: 客户端公钥 A + 证明 M1
        val srp = Srp6aClient.start(salt, serverPublic)
        val clientProof = srp.clientProof() ?: throw IOException("pair-setup: SRP B 非法")
        val m4 =
            decodePairingResponse(
                "/pair-setup",
                4,
                transport.exchange(
                    "/pair-setup",
                    Tlv8.encode(
                        listOf(
                            Tlv8.Item(Tlv8.TYPE_STATE, byteArrayOf(3)),
                            Tlv8.Item(Tlv8.TYPE_PUBLIC_KEY, srp.publicKeyA),
                            Tlv8.Item(Tlv8.TYPE_PROOF, clientProof),
                        ),
                    ),
                ),
            )
        val serverProof = m4[Tlv8.TYPE_PROOF] ?: throw IOException("pair-setup M4 缺少 proof")
        if (!srp.serverProofValid(serverProof)) throw IOException("pair-setup: 服务器证明校验失败")
        val sessionKey = srp.sessionKey ?: throw IOException("pair-setup: 会话密钥缺失")
        log("pair-setup: M4 SRP 互验通过")

        // M5: 加密信封提交长期公钥
        val encryptionKey =
            AirPlayCrypto.hkdfSha512(
                sessionKey,
                "Pair-Setup-Encrypt-Salt".toByteArray(),
                "Pair-Setup-Encrypt-Info".toByteArray(),
            )
        val controllerSignKey =
            AirPlayCrypto.hkdfSha512(
                sessionKey,
                "Pair-Setup-Controller-Sign-Salt".toByteArray(),
                "Pair-Setup-Controller-Sign-Info".toByteArray(),
            )
        val identifierBytes = identity.pairingId.toByteArray(Charsets.UTF_8)
        val signature =
            AirPlayCrypto.ed25519Sign(
                identity.privateKey,
                controllerSignKey + identifierBytes + identity.publicKey,
            )
        val sub =
            Tlv8.encode(
                listOf(
                    Tlv8.Item(Tlv8.TYPE_IDENTIFIER, identifierBytes),
                    Tlv8.Item(Tlv8.TYPE_PUBLIC_KEY, identity.publicKey),
                    Tlv8.Item(Tlv8.TYPE_SIGNATURE, signature),
                ),
            )
        val m6 =
            decodePairingResponse(
                "/pair-setup",
                6,
                transport.exchange(
                    "/pair-setup",
                    Tlv8.encode(
                        listOf(
                            Tlv8.Item(Tlv8.TYPE_STATE, byteArrayOf(5)),
                            Tlv8.Item(
                                Tlv8.TYPE_ENCRYPTED_DATA,
                                AirPlayCrypto.chachaSeal(encryptionKey, AirPlayCrypto.nonceLabel("PS-Msg05"), sub),
                            ),
                        ),
                    ),
                ),
            )
        log("pair-setup: ✓ M6 完成，接收端已保存我们的长期公钥")

        // 解析 M6 加密信封里的接收端身份（完整性校验）
        val encrypted = m6[Tlv8.TYPE_ENCRYPTED_DATA] ?: return null
        val inner =
            Tlv8.decode(
                AirPlayCrypto.chachaOpen(encryptionKey, AirPlayCrypto.nonceLabel("PS-Msg06"), encrypted),
            )
        val receiverId = inner[Tlv8.TYPE_IDENTIFIER] ?: return null
        val receiverKey = inner[Tlv8.TYPE_PUBLIC_KEY] ?: return null
        val receiverSignature = inner[Tlv8.TYPE_SIGNATURE] ?: return null
        val accessorySignKey =
            AirPlayCrypto.hkdfSha512(
                sessionKey,
                "Pair-Setup-Accessory-Sign-Salt".toByteArray(),
                "Pair-Setup-Accessory-Sign-Info".toByteArray(),
            )
        val valid =
            AirPlayCrypto.ed25519Verify(
                receiverKey,
                accessorySignKey + receiverId + receiverKey,
                receiverSignature,
            )
        if (!valid) throw IOException("pair-setup: 接收端签名校验失败")
        log(
            "pair-setup: 接收端身份 id=${receiverId.toString(Charsets.UTF_8)} " +
                "pub=${receiverKey.toHexString().take(16)}… 签名校验=$valid",
        )
        return ReceiverIdentity(receiverId.toString(Charsets.UTF_8), receiverKey)
    }

    data class ReceiverIdentity(
        val pairingId: String,
        val publicKey: ByteArray,
    )

    private companion object {
        /** M1 最多发几轮：每轮 B 不满长概率 1/256，3 轮后仍不满长时照常提交。 */
        const val MAX_M1_ROUNDS = 3
    }
}

/**
 * AirPlay /pair-verify 客户端（M1/M3）：每次会话的临时 X25519 + 长期 ed25519 签名，
 * 成功后得到控制通道的 ChaCha20 密钥。
 */
class PairVerifyClient(
    private val identity: ControllerIdentity,
    private val transport: TlvTransport,
    private val log: (String) -> Unit,
) {
    class ControlKeys(
        val phoneWriteKey: ByteArray,
        val phoneReadKey: ByteArray,
        val sharedSecret: ByteArray,
    ) {
        @Volatile
        internal var controlIdentity: Any? = null
    }

    fun run(
        receiverStaticPublicKey: ByteArray? = null,
        expectedReceiverId: String? = null,
    ): ControlKeys {
        // M1: 临时 X25519 公钥
        val ephemeral = AirPlayCrypto.x25519Generate()
        val m2 =
            decodePairingResponse(
                "/pair-verify",
                2,
                transport.exchange(
                    "/pair-verify",
                    Tlv8.encode(
                        listOf(
                            Tlv8.Item(Tlv8.TYPE_STATE, byteArrayOf(1)),
                            Tlv8.Item(Tlv8.TYPE_PUBLIC_KEY, ephemeral.publicKey),
                        ),
                    ),
                ),
            )
        val receiverEphemeral = m2[Tlv8.TYPE_PUBLIC_KEY] ?: throw IOException("pair-verify M2 缺少 publicKey")
        val encrypted = m2[Tlv8.TYPE_ENCRYPTED_DATA] ?: throw IOException("pair-verify M2 缺少 encryptedData")

        val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, receiverEphemeral)
        val encryptionKey =
            AirPlayCrypto.hkdfSha512(
                shared,
                "Pair-Verify-Encrypt-Salt".toByteArray(),
                "Pair-Verify-Encrypt-Info".toByteArray(),
            )
        val inner =
            Tlv8.decode(
                AirPlayCrypto.chachaOpen(encryptionKey, AirPlayCrypto.nonceLabel("PV-Msg02"), encrypted),
            )
        val receiverId = inner[Tlv8.TYPE_IDENTIFIER] ?: throw IOException("pair-verify M2 信封缺少 identifier")
        val receiverSignature = inner[Tlv8.TYPE_SIGNATURE] ?: throw IOException("pair-verify M2 信封缺少 signature")
        // M2 的信封只证明临时密钥一致。判断保存的 identifier 是否过期前，先验证长期签名。
        val signatureVerified =
            receiverStaticPublicKey?.let { publicKey ->
                AirPlayCrypto
                    .ed25519Verify(
                        publicKey,
                        receiverEphemeral + receiverId + ephemeral.publicKey,
                        receiverSignature,
                    ).also { log("pair-verify: 接收端签名校验（对照 pk）=$it") }
            }
        val identifierChanged = expectedReceiverId != null && !receiverId.contentEquals(expectedReceiverId.toByteArray(Charsets.UTF_8))
        if (identifierChanged || signatureVerified == false) {
            throw PairVerifyPeerMismatchException(identifierChanged, signatureVerified == true)
        }

        // M3: 我们的长期签名
        val identifierBytes = identity.pairingId.toByteArray(Charsets.UTF_8)
        val signature =
            AirPlayCrypto.ed25519Sign(
                identity.privateKey,
                ephemeral.publicKey + identifierBytes + receiverEphemeral,
            )
        val sub =
            Tlv8.encode(
                listOf(
                    Tlv8.Item(Tlv8.TYPE_IDENTIFIER, identifierBytes),
                    Tlv8.Item(Tlv8.TYPE_SIGNATURE, signature),
                ),
            )
        val m4 =
            decodePairingResponse(
                "/pair-verify",
                4,
                transport.exchange(
                    "/pair-verify",
                    Tlv8.encode(
                        listOf(
                            Tlv8.Item(Tlv8.TYPE_STATE, byteArrayOf(3)),
                            Tlv8.Item(
                                Tlv8.TYPE_ENCRYPTED_DATA,
                                AirPlayCrypto.chachaSeal(encryptionKey, AirPlayCrypto.nonceLabel("PV-Msg03"), sub),
                            ),
                        ),
                    ),
                ),
            )
        if (m4[Tlv8.TYPE_STATE]?.firstOrNull()?.toInt() != 4) {
            throw IOException("pair-verify M4 状态非 4：${m4[Tlv8.TYPE_ERROR]?.firstOrNull()}")
        }
        log("pair-verify: ✓ 完成，派生控制通道密钥")

        // 方向对照接收端实现：接收端 readKey="Control-Write-…"（即我们发出的方向）
        val phoneWriteKey =
            AirPlayCrypto.hkdfSha512(
                shared,
                "Control-Salt".toByteArray(),
                "Control-Write-Encryption-Key".toByteArray(),
            )
        val phoneReadKey =
            AirPlayCrypto.hkdfSha512(
                shared,
                "Control-Salt".toByteArray(),
                "Control-Read-Encryption-Key".toByteArray(),
            )
        return ControlKeys(phoneWriteKey, phoneReadKey, shared)
    }
}

private fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
