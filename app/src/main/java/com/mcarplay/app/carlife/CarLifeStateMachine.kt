package com.mcarplay.app.carlife

/**
 * Deterministic CarLife handshake state machine.
 *
 * Socket I/O and timers live in [CarLifeSession]. This class owns protocol
 * order, one-shot guards and transitions that duplicated or late messages
 * must not bypass.
 */
class CarLifeStateMachine(
    private val authVerifier: CarLifeAuthVerifier?,
    private val seedExchange: CarLifeSeedExchange? = null,
    private val challengeFactory: () -> String = CarLifeAuthentication::newChallenge,
    /** 在 0x18052 功能清单里请求 CarWith 采用车机显示尺寸。 */
    private val preferVehicleResolution: Boolean = false,
    private val preferPhoneMic: Boolean = false,
) : AutoCloseable {
    enum class State {
        CONNECTED,
        VERSION_SENT,
        PROTOCOL_MATCHED,
        AUTH_REQUESTED,
        AUTH_VERIFIED,
        FEATURES_READY,
        RSA_PUBLISHED,
        ENCRYPTED,
        VIDEO_REQUESTED,
        VIDEO_RUNNING,
        FAILED,
    }

    data class Action(
        val kind: Int,
        val payload: ByteArray = ByteArray(0),
    )

    data class HandshakeResult(
        val actions: List<Action> = emptyList(),
        val changed: Boolean = false,
    )

    @Volatile
    var state: State = State.CONNECTED
        private set

    /** Non-sensitive MD_INFO fields used by the CarLife challenge binding. */
    var deviceInfo: CarLifeProtocol.DeviceInfo? = null
        private set

    var foregroundAcknowledged = false
        private set

    /** Installed after a valid seed; command frames use it only once ENCRYPT_READY is accepted. */
    var payloadCipher: CarLifePayloadCipher? = null
        private set

    /** CarLife 8.6.8 may send plaintext commands (e.g. MODULE_STATUS) between seed and READY. */
    val commandDecryptionActive: Boolean
        get() = encryptReadyReceived && state != State.FAILED

    var videoFormat: CarLifeProtocol.VideoFormat? = null
        private set

    val canInitializeVideo: Boolean get() = state == State.ENCRYPTED && peerAuthAccepted

    private var versionSent = false
    private var authRequested = false
    private var authResponseAccepted = false
    private var authChallenge: String? = null
    private var peerAuthAccepted = false
    private var featureRequested = false
    private var featureResponseSent = false
    private var rsaPublished = false
    private var seedAccepted = false
    private var encryptReadyReceived = false
    private var videoInitSent = false
    private var videoStartSent = false

    fun onConnected(): List<Action> {
        if (state != State.CONNECTED || versionSent) return fail()
        versionSent = true
        state = State.VERSION_SENT
        return listOf(
            Action(CarLifeProtocol.HU_PROTOCOL_VERSION, CarLifeProtocol.protocolVersionPayload()),
        )
    }

    /**
     * CarWith 冷启动时服务可能先接受七口再 reset 旧连接，此时只发过版本探测、尚未收到
     * 任何协议响应。只允许在这个早期阶段重置状态机以进行有界重连；一旦收到对端命令或
     * 进入认证/加密/视频阶段，返回 false，由会话按真正失败结束。
     */
    fun resetForEarlyRetry(): Boolean {
        if (state != State.CONNECTED && state != State.VERSION_SENT) return false
        if (
            authRequested ||
            authResponseAccepted ||
            peerAuthAccepted ||
            featureRequested ||
            featureResponseSent ||
            rsaPublished ||
            seedAccepted ||
            encryptReadyReceived ||
            videoInitSent ||
            videoStartSent ||
            payloadCipher != null
        ) {
            return false
        }
        versionSent = false
        authChallenge = null
        state = State.CONNECTED
        return true
    }

    fun onProtocolMatched(): List<Action> {
        if (state != State.VERSION_SENT) return fail()
        state = State.PROTOCOL_MATCHED
        return listOf(Action(CarLifeProtocol.HU_STATISTICS, CarLifeProtocol.statisticsPayload()))
    }

    /** Foreground requests can recur after video starts; they never advance authentication. */
    fun onForeground(): HandshakeResult {
        if (state == State.CONNECTED || state == State.VERSION_SENT || state == State.FAILED) {
            fail()
            return HandshakeResult()
        }
        foregroundAcknowledged = true
        return HandshakeResult(
            actions = listOf(Action(CarLifeProtocol.HU_GO_TO_FOREGROUND)),
            changed = true,
        )
    }

    /**
     * MD_INFO must arrive after protocol match and before the challenge is
     * sent. It is intentionally the only transition into AUTH_REQUESTED.
     */
    fun onInfo(payload: ByteArray): List<Action> {
        if (state != State.PROTOCOL_MATCHED || authRequested) return fail()
        val info = CarLifeProtocol.parseDeviceInfo(payload) ?: return fail()
        deviceInfo = info
        val challenge = challengeFactory()
        authChallenge = challenge
        authRequested = true
        state = State.AUTH_REQUESTED
        return listOf(
            Action(CarLifeProtocol.HU_INFO, CarLifeProtocol.huInfoPayload()),
            Action(CarLifeProtocol.HU_AUTH_REQUEST, CarLifeProtocol.authRequestPayload(challenge)),
        )
    }

    fun onAuthResponse(payload: ByteArray): List<Action> {
        if (state != State.AUTH_REQUESTED || authResponseAccepted) return fail()
        val challenge = authChallenge ?: return fail()
        if (authVerifier?.verify(challenge, payload, deviceInfo) != true) {
            return fail()
        }
        authResponseAccepted = true
        state = State.AUTH_VERIFIED
        return listOf(
            Action(CarLifeProtocol.HU_AUTH_RESULT, CarLifeProtocol.authResultPayload(true)),
        ) + sendFeaturesIfAuthenticated()
    }

    /**
     * Channel admission may arrive before the phone's challenge response. Once RSA is
     * published it must wait for ENCRYPT_READY; otherwise a late plaintext admission
     * would be accepted in the seed-to-READY window.
     */
    fun onPeerAuthResult(payload: ByteArray): List<Action> {
        val admissionPending = awaitingAuthentication() || state == State.FEATURES_READY || state == State.ENCRYPTED
        if (!admissionPending || peerAuthAccepted || CarLifeProtocol.firstIntField(payload, 1) != 1) return fail()
        peerAuthAccepted = true
        return listOf(Action(CarLifeProtocol.HU_MD_AUTH_RESULT_ACK)) + sendFeaturesIfAuthenticated()
    }

    fun onFeatureRequest(): List<Action> {
        if (!awaitingAuthentication() || featureRequested) return fail()
        featureRequested = true
        return sendFeaturesIfAuthenticated()
    }

    private fun awaitingAuthentication(): Boolean =
        state == State.PROTOCOL_MATCHED || state == State.AUTH_REQUESTED || state == State.AUTH_VERIFIED

    private fun sendFeaturesIfAuthenticated(): List<Action> {
        if (!authResponseAccepted || !featureRequested || featureResponseSent) return emptyList()
        featureResponseSent = true
        state = State.FEATURES_READY
        return listOf(
            Action(
                CarLifeProtocol.HU_FEATURE_RESPONSE,
                CarLifeProtocol.featureResponsePayload(
                    preferVehicleResolution = preferVehicleResolution,
                    preferPhoneMic = preferPhoneMic,
                ),
            ),
        )
    }

    fun onRsaKeyRequest(): List<Action> {
        if (state != State.FEATURES_READY || rsaPublished || seedExchange == null) {
            return fail()
        }
        rsaPublished = true
        state = State.RSA_PUBLISHED
        return listOf(
            Action(
                CarLifeProtocol.HU_RSA_PUBLIC_KEY,
                CarLifeProtocol.pbString(1, seedExchange.createPublicKey()),
            ),
        )
    }

    /**
     * Accepts exactly one encrypted AES seed with a valid 16/24/32-byte size.
     * No ACK or video START is emitted before peer ENCRYPT_READY.
     */
    fun onEncryptedSeed(payload: ByteArray): List<Action> {
        if (state != State.RSA_PUBLISHED || seedAccepted) return fail()
        val seed =
            CarLifeProtocol
                .firstStringField(payload, 1)
                ?.let { seedExchange?.decryptSeed(it) }
                ?: return fail()
        seedAccepted = true
        payloadCipher = CarLifePayloadCipher(seed)
        seed.fill(0)
        return listOf(Action(CarLifeProtocol.HU_AES_ACK))
    }

    /** The peer's READY permits video INIT/START; it is not a media frame. */
    fun onEncryptReady(payload: ByteArray): List<Action> {
        if (state != State.RSA_PUBLISHED ||
            !seedAccepted ||
            encryptReadyReceived ||
            payloadCipher == null ||
            payload.isNotEmpty()
        ) {
            return fail()
        }
        encryptReadyReceived = true
        state = State.ENCRYPTED
        return emptyList()
    }

    fun requestVideoInit(
        width: Int = CarLifeProtocol.DEFAULT_WIDTH,
        height: Int = CarLifeProtocol.DEFAULT_HEIGHT,
    ): List<Action> {
        if (state != State.ENCRYPTED || videoInitSent) return fail()
        if (!peerAuthAccepted) return emptyList()
        videoInitSent = true
        state = State.VIDEO_REQUESTED
        return listOf(
            Action(CarLifeProtocol.VIDEO_ENCODER_INIT, CarLifeProtocol.videoInitPayload(width, height)),
        )
    }

    fun onVideoInitDone(payload: ByteArray): List<Action> {
        if (state != State.VIDEO_REQUESTED || videoStartSent) return fail()
        val format = CarLifeProtocol.parseVideoFormat(payload) ?: return fail()
        videoFormat = format
        videoStartSent = true
        state = State.VIDEO_RUNNING
        return listOf(Action(CarLifeProtocol.VIDEO_ENCODER_START))
    }

    fun fail(): List<Action> {
        state = State.FAILED
        authChallenge = null
        payloadCipher = null
        seedExchange?.clear()
        return emptyList()
    }

    override fun close() {
        authChallenge = null
        seedExchange?.clear()
        payloadCipher = null
    }
}
