package com.mcarplay.app.iap2

import com.mcarplay.app.compat.CompatibilityPrefs
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** iAP2/CarPlay 可表达的 Wi-Fi 信道上限（含 6 GHz 的 197..233）。 */
internal const val WIFI_CHANNEL_MAX = 233

/** 同名热点身份变化的已知字段；只用于固定的诊断/测试结论，不携带字段值。 */
internal enum class WifiIdentityChange {
    BINDING,
    SSID,
    SECURITY,
    CHANNEL,
    CREDENTIAL,
    ENDPOINT,
}

/**
 * 轻量车机热点网络身份（C2-3 实验）。
 *
 * 组合稳定车机绑定、SSID、安全类型、频道、凭据不可逆摘要与端点指纹。缺少的字段视为
 * “未知”并兼容任意已知值；只有双方都已知且不同才算变化，避免把仅 SSID 的旧路径误判为轮换。
 * [toString] 不包含 SSID、摘要或指纹原文。
 */
internal data class WifiNetworkIdentity(
    val targetBinding: String?,
    val ssid: String,
    val securityType: Int?,
    val channel: Int?,
    private val credentialDigest: String?,
    private val endpointFingerprint: String?,
) {
    /** 双方已知字段是否全部一致；未知字段不构成差异。 */
    fun sameNetworkAs(other: WifiNetworkIdentity): Boolean = changesFrom(other).isEmpty()

    /** 已知字段差异集合；顺序固定，便于固定日志与测试断言。 */
    fun changesFrom(other: WifiNetworkIdentity): Set<WifiIdentityChange> {
        val changes = linkedSetOf<WifiIdentityChange>()
        if (targetBinding != null && other.targetBinding != null && targetBinding != other.targetBinding) {
            changes += WifiIdentityChange.BINDING
        }
        if (ssid != other.ssid) changes += WifiIdentityChange.SSID
        if (securityType != null && other.securityType != null && securityType != other.securityType) {
            changes += WifiIdentityChange.SECURITY
        }
        if (channel != null && other.channel != null && channel != other.channel) {
            changes += WifiIdentityChange.CHANNEL
        }
        if (credentialDigest != null && other.credentialDigest != null && !digestEquals(credentialDigest, other.credentialDigest)) {
            changes += WifiIdentityChange.CREDENTIAL
        }
        if (endpointFingerprint != null &&
            other.endpointFingerprint != null &&
            !digestEquals(endpointFingerprint, other.endpointFingerprint)
        ) {
            changes += WifiIdentityChange.ENDPOINT
        }
        return changes
    }

    /**
     * 合并同一网络的两份观察：保留双方已知字段，已知值以 [other]（较新）为准。
     * 必须只在 [sameNetworkAs] 为 true 时使用。
     */
    fun mergedWith(other: WifiNetworkIdentity): WifiNetworkIdentity =
        WifiNetworkIdentity(
            targetBinding = other.targetBinding ?: targetBinding,
            ssid = other.ssid,
            securityType = other.securityType ?: securityType,
            channel = other.channel ?: channel,
            credentialDigest = other.credentialDigest ?: credentialDigest,
            endpointFingerprint = other.endpointFingerprint ?: endpointFingerprint,
        )

    override fun toString(): String =
        "WifiNetworkIdentity(binding=${targetBinding != null}, ssidLength=${ssid.length}, " +
            "security=${securityType != null}, channel=${channel != null}, " +
            "credentials=${credentialDigest != null}, endpoint=${endpointFingerprint != null})"

    private fun digestEquals(
        left: String,
        right: String,
    ): Boolean = MessageDigest.isEqual(left.toByteArray(Charsets.US_ASCII), right.toByteArray(Charsets.US_ASCII))
}

/**
 * 凭据/端点指纹：HMAC-SHA256 + 每进程随机盐 + 固定域分隔。
 *
 * 盐只存在于内存，不写日志、不落盘；相同口令在同一进程内可比较，跨进程不可关联。
 * 低熵口令无法仅凭摘要离线枚举（还需要进程内盐）。比较摘要使用常量时间。
 */
internal class WifiNetworkIdentityDigest private constructor(
    private val salt: ByteArray,
) {
    constructor() : this(randomSalt())

    fun credentialDigest(
        ssid: String,
        securityType: Int,
        passphrase: String,
    ): String =
        hmac(
            "credential-v1",
            field(ssid),
            field(securityType.toString()),
            field(passphrase),
        )

    fun endpointFingerprint(
        deviceIdentifier: String?,
        publicKey: String?,
    ): String? {
        if (deviceIdentifier.isNullOrBlank() && publicKey.isNullOrBlank()) return null
        return hmac(
            "endpoint-v1",
            field(deviceIdentifier.orEmpty()),
            field(publicKey.orEmpty()),
        )
    }

    private fun hmac(
        domain: String,
        vararg parts: ByteArray,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        mac.update(field(domain))
        parts.forEach { part -> mac.update(part) }
        return mac.doFinal().toHex()
    }

    private fun field(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val length =
            byteArrayOf(
                (bytes.size ushr 24).toByte(),
                (bytes.size ushr 16).toByte(),
                (bytes.size ushr 8).toByte(),
                bytes.size.toByte(),
            )
        return length + bytes
    }

    private fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        return buildString(size * 2) {
            this@toHex.forEach { byte ->
                val value = byte.toInt() and 0xFF
                append(digits[value ushr 4])
                append(digits[value and 0x0F])
            }
        }
    }

    companion object {
        /** 进程内共享盐：cache 与 joiner 使用同一随机盐，但不跨进程持久化。 */
        internal val shared: WifiNetworkIdentityDigest by lazy { WifiNetworkIdentityDigest() }

        /** 仅测试用：固定盐以验证域分隔与比较语义；生产永远使用随机盐。 */
        internal fun forTest(salt: ByteArray): WifiNetworkIdentityDigest = WifiNetworkIdentityDigest(salt.copyOf())

        private fun randomSalt(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    }
}

/** 端点查询结果：`stale=true` 表示同一 binding+SSID 的已知身份字段与本轮端点冲突。 */
internal data class WifiCredentialLookup(
    val configuration: Iap2SenderSession.WifiConfiguration?,
    val stale: Boolean,
) {
    override fun toString(): String = "WifiCredentialLookup(hit=${configuration != null}, stale=$stale)"
}

/** 一次缓存条目替换中观察到的字段变化；只保留枚举，不含任何原始值。 */
internal data class WifiIdentityRotation(
    val changes: Set<WifiIdentityChange>,
)

/**
 * 供入网编排复用的身份构造：绑定可缺失（0x5703 不带端点观察），SSID 原值保留，
 * 频道 0 表示未知。安全网络空密码返回 null，绝不合成开放网络。
 */
internal fun wifiNetworkIdentity(
    targetBinding: String?,
    configuration: Iap2SenderSession.WifiConfiguration,
    digest: WifiNetworkIdentityDigest,
    endpointFingerprint: String? = null,
): WifiNetworkIdentity? {
    if (configuration.ssid.isBlank() || configuration.securityType !in 0..4) return null
    if (configuration.securityType != 0 && configuration.passphrase.isEmpty()) return null
    return WifiNetworkIdentity(
        targetBinding = targetBinding?.trim()?.takeIf { it.isNotEmpty() },
        ssid = configuration.ssid,
        securityType = configuration.securityType,
        channel = configuration.channel.takeIf { it in 1..WIFI_CHANNEL_MAX },
        credentialDigest =
            digest.credentialDigest(
                configuration.ssid,
                configuration.securityType,
                configuration.passphrase,
            ),
        endpointFingerprint = endpointFingerprint,
    )
}

/**
 * 进程内车机热点凭据缓存。
 *
 * 键必须同时包含目标实例与 SSID：同名 SSID 可能属于另一台车机，不能仅按名称复用密码。
 * 密码只留在内存，不写日志、不落盘。
 *
 * C2-3 实验开关关闭时保持原「目标 + SSID」单条缓存；开启后额外保存网络身份，完整凭据或
 * 端点指纹变化会替换旧条目并记录固定字段变化。仅 SSID 的查询仍按原目标 + SSID 命中，
 * 不会合成密码或开放网络。
 */
internal class WifiCredentialCache(
    private val digest: WifiNetworkIdentityDigest = WifiNetworkIdentityDigest.shared,
) {
    private data class Entry(
        val targetBinding: String,
        val configuration: Iap2SenderSession.WifiConfiguration,
    ) {
        override fun toString(): String = "Entry(targetBinding=$targetBinding, ssidLength=${configuration.ssid.length})"
    }

    private data class IdentifiedEntry(
        val identity: WifiNetworkIdentity,
        val configuration: Iap2SenderSession.WifiConfiguration,
    ) {
        override fun toString(): String =
            "IdentifiedEntry(identity=$identity, ssidLength=${configuration.ssid.length}, security=${configuration.securityType})"
    }

    private data class BoundEndpoint(
        val binding: String,
        val ssid: String,
        val fingerprint: String,
    )

    private var entry: Entry? = null
    private var identifiedEntry: IdentifiedEntry? = null
    private var rotation: WifiIdentityRotation? = null

    @Volatile
    private var identityMode: Boolean = CompatibilityPrefs.credentialIdentityRuntime

    @Volatile
    private var identityRevision: Long = CompatibilityPrefs.credentialIdentityRevision
    private var lastBoundEndpoint: BoundEndpoint? = null

    @Synchronized
    fun remember(
        targetBinding: String?,
        configuration: Iap2SenderSession.WifiConfiguration,
    ): Boolean {
        syncIdentityMode()
        val target = targetBinding?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        // 首尾空格可以属于真实 SSID；只检查“全空白”，不得 trim 后写回配置。
        if (!configuration.isCompleteForCache()) return false
        if (!CompatibilityPrefs.credentialIdentityRuntime) {
            entry = Entry(target, configuration)
            return true
        }
        val identity = identityOf(target, configuration, endpointFingerprint = null) ?: return false
        storeIdentified(identity, configuration)
        return true
    }

    /** 0x4301 的完整配置额外记录端点指纹（UUID + 公钥摘要），用于同名换 UUID 检测。 */
    @Synchronized
    internal fun rememberEndpointIdentity(
        targetBinding: String?,
        configuration: Iap2SenderSession.WifiConfiguration,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
    ): Boolean {
        syncIdentityMode()
        val target = targetBinding?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (!configuration.isCompleteForCache()) return false
        if (!CompatibilityPrefs.credentialIdentityRuntime) {
            entry = Entry(target, configuration)
            return true
        }
        val fingerprint = digest.endpointFingerprint(endpoint.deviceIdentifier, endpoint.publicKey)
        val identity = identityOf(target, configuration, fingerprint) ?: return false
        storeIdentified(identity, configuration)
        return true
    }

    @Synchronized
    fun lookup(
        targetBinding: String?,
        ssid: String,
    ): Iap2SenderSession.WifiConfiguration? {
        syncIdentityMode()
        val target = targetBinding?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (ssid.isBlank()) return null
        if (CompatibilityPrefs.credentialIdentityRuntime) {
            val cached = identifiedEntry ?: return null
            return cached.configuration.takeIf {
                cached.identity.targetBinding == target && it.ssid == ssid
            }
        }
        val cached = entry ?: return null
        return cached.configuration.takeIf {
            cached.targetBinding == target && it.ssid == ssid
        }
    }

    /**
     * 端点专用的严格查询：当前端点身份与缓存身份已知字段冲突时不返回旧密码。
     *
     * 返回值显式区分 miss 与 stale，调用层可把 stale 传给 [WifiHandoffPolicy]，
     * 避免“cache 返回 null 但决策仍按旧缓存进入 JOIN_CACHED”。
     */
    @Synchronized
    fun lookupEndpointState(
        targetBinding: String?,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
    ): WifiCredentialLookup {
        syncIdentityMode()
        val target = targetBinding?.trim()?.takeIf { it.isNotEmpty() } ?: return WifiCredentialLookup(null, stale = false)
        if (endpoint.ssid.isBlank()) return WifiCredentialLookup(null, stale = false)
        if (!CompatibilityPrefs.credentialIdentityRuntime) {
            return WifiCredentialLookup(lookup(target, endpoint.ssid), stale = false)
        }
        val cached = identifiedEntry ?: return WifiCredentialLookup(null, stale = false)
        if (cached.identity.targetBinding != target || cached.configuration.ssid != endpoint.ssid) {
            return WifiCredentialLookup(null, stale = false)
        }
        val hint = identityOfEndpoint(target, endpoint) ?: return WifiCredentialLookup(null, stale = false)
        return if (cached.identity.sameNetworkAs(hint)) {
            WifiCredentialLookup(cached.configuration, stale = false)
        } else {
            WifiCredentialLookup(null, stale = true)
        }
    }

    /** 兼容旧调用：只返回值；需要 stale 语义时用 [lookupEndpointState]。 */
    @Synchronized
    fun lookupEndpoint(
        targetBinding: String?,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
    ): Iap2SenderSession.WifiConfiguration? = lookupEndpointState(targetBinding, endpoint).configuration

    /** 端点 deviceIdentifier/publicKey 的加盐指纹；无端点字段返回 null。 */
    @Synchronized
    fun endpointFingerprint(endpoint: Iap2SenderSession.CarPlayEndpoint): String? {
        syncIdentityMode()
        if (!CompatibilityPrefs.credentialIdentityRuntime) return null
        return digest.endpointFingerprint(endpoint.deviceIdentifier, endpoint.publicKey)
    }

    /** 记录最近一次成功交接的端点指纹；用于同一 binding/SSID 的接收端身份变化检测。 */
    @Synchronized
    fun rememberBoundEndpoint(
        targetBinding: String?,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
    ) {
        syncIdentityMode()
        if (!CompatibilityPrefs.credentialIdentityRuntime) return
        val binding = targetBinding?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (endpoint.ssid.isBlank()) return
        val fingerprint = endpointFingerprint(endpoint) ?: return
        lastBoundEndpoint = BoundEndpoint(binding, endpoint.ssid, fingerprint)
    }

    /** 同 binding+SSID 但端点指纹变化；任一侧未知时返回 false（无历史不猜）。 */
    @Synchronized
    fun endpointChangedSinceBound(
        targetBinding: String?,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
    ): Boolean {
        syncIdentityMode()
        if (!CompatibilityPrefs.credentialIdentityRuntime) return false
        val binding = targetBinding?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (endpoint.ssid.isBlank()) return false
        val fingerprint = endpointFingerprint(endpoint) ?: return false
        val last = lastBoundEndpoint ?: return false
        if (last.binding != binding || last.ssid != endpoint.ssid) return false
        return !MessageDigest.isEqual(last.fingerprint.toByteArray(Charsets.US_ASCII), fingerprint.toByteArray(Charsets.US_ASCII))
    }

    /** 当前缓存身份；仅测试/诊断读取，不含凭据原文。 */
    @Synchronized
    internal fun identity(
        targetBinding: String?,
        ssid: String,
    ): WifiNetworkIdentity? {
        syncIdentityMode()
        val target = targetBinding?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cached = identifiedEntry ?: return null
        return cached.identity.takeIf { it.targetBinding == target && it.ssid == ssid }
    }

    /** 最近一次身份替换的固定字段变化；没有替换返回 null。 */
    @Synchronized
    internal fun lastRotation(): WifiIdentityRotation? = rotation

    @Synchronized
    fun clear() {
        entry = null
        identifiedEntry = null
        rotation = null
        lastBoundEndpoint = null
        identityMode = CompatibilityPrefs.credentialIdentityRuntime
        identityRevision = CompatibilityPrefs.credentialIdentityRevision
    }

    /** 实验开关运行时切换时清空两种表示，避免旧模式缓存不可见或 identifiedEntry 残留。 */
    private fun syncIdentityMode() {
        val current = CompatibilityPrefs.credentialIdentityRuntime
        val revision = CompatibilityPrefs.credentialIdentityRevision
        if (current == identityMode && revision == identityRevision) return
        identityMode = current
        identityRevision = revision
        entry = null
        identifiedEntry = null
        rotation = null
        lastBoundEndpoint = null
    }

    private fun storeIdentified(
        identity: WifiNetworkIdentity,
        configuration: Iap2SenderSession.WifiConfiguration,
    ) {
        val previous = identifiedEntry
        if (previous != null && previous.identity.targetBinding == identity.targetBinding && previous.identity.ssid == identity.ssid) {
            val changes = identity.changesFrom(previous.identity)
            if (changes.isNotEmpty()) {
                rotation = WifiIdentityRotation(changes)
                identifiedEntry = IdentifiedEntry(identity, configuration)
            } else {
                identifiedEntry = IdentifiedEntry(previous.identity.mergedWith(identity), configuration)
            }
            return
        }
        identifiedEntry = IdentifiedEntry(identity, configuration)
        rotation = null
    }

    private fun identityOfEndpoint(
        target: String,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
    ): WifiNetworkIdentity? {
        val complete = endpoint.accessoryWifiOrNull()
        val fingerprint = digest.endpointFingerprint(endpoint.deviceIdentifier, endpoint.publicKey)
        if (complete != null) return identityOf(target, complete, fingerprint)
        return WifiNetworkIdentity(
            targetBinding = target,
            ssid = endpoint.ssid,
            securityType = null,
            channel = null,
            credentialDigest = null,
            endpointFingerprint = fingerprint,
        )
    }

    private fun identityOf(
        target: String,
        configuration: Iap2SenderSession.WifiConfiguration,
        endpointFingerprint: String?,
    ): WifiNetworkIdentity? {
        if (!configuration.isCompleteForCache()) return null
        return WifiNetworkIdentity(
            targetBinding = target,
            ssid = configuration.ssid,
            securityType = configuration.securityType,
            channel = configuration.channel.takeIf { it in 1..WIFI_CHANNEL_MAX },
            credentialDigest = digest.credentialDigest(configuration.ssid, configuration.securityType, configuration.passphrase),
            endpointFingerprint = endpointFingerprint,
        )
    }

    private fun Iap2SenderSession.WifiConfiguration.isCompleteForCache(): Boolean {
        if (ssid.isBlank() || securityType !in 0..4) return false
        return securityType == 0 || passphrase.isNotEmpty()
    }
}

/** 0x4301 的完整端点与 0x5703 走同一缓存键规则；仅 SSID 端点返回 false。 */
internal fun WifiCredentialCache.rememberEndpoint(
    targetBinding: String?,
    endpoint: Iap2SenderSession.CarPlayEndpoint,
): Boolean {
    val wifi = endpoint.accessoryWifiOrNull() ?: return false
    return rememberEndpointIdentity(targetBinding, wifi, endpoint)
}
