package com.mcarplay.app.iap2

import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.net.syntheticWifiFixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiCredentialCacheTest {
    private val wifi = Iap2SenderSession.WifiConfiguration("Car_AP", syntheticWifiFixture("default"), 36, 2)

    @After
    fun resetCredentialIdentityExperiment() {
        CompatibilityPrefs.credentialIdentityRuntime = false
    }

    @Test
    fun lookupRequiresBothTargetAndSsidToMatch() {
        val cache = WifiCredentialCache()
        assertTrue(cache.remember("target-a", wifi))

        assertEquals(wifi, cache.lookup("target-a", "Car_AP"))
        assertNull("同名 SSID 不能跨目标复用密码", cache.lookup("target-b", "Car_AP"))
        assertNull(cache.lookup("target-a", "Other_AP"))
    }

    @Test
    fun incompleteOrAnonymousEntriesAreRejected() {
        val cache = WifiCredentialCache()

        assertFalse(cache.remember(null, wifi))
        assertFalse(cache.remember("target-a", wifi.copy(ssid = " ", securityType = 2)))
        assertFalse(cache.remember("target-a", wifi.copy(passphrase = "", securityType = 2)))
        assertFalse(cache.remember("target-a", wifi.copy(securityType = 5)))
        assertNull(cache.lookup("target-a", "Car_AP"))
    }

    @Test
    fun explicitOpenCredentialsCanBeCached() {
        val cache = WifiCredentialCache()
        val open = Iap2SenderSession.WifiConfiguration("Open_AP", "", 6, 0)

        assertTrue(cache.remember("target-a", open))
        assertEquals(open, cache.lookup("target-a", "Open_AP"))
    }

    @Test
    fun ssidWhitespaceIsPreservedAndCannotMergeDifferentNetworks() {
        val cache = WifiCredentialCache()
        val spaced = wifi.copy(ssid = " Car_AP ")

        assertTrue(cache.remember("target-a", spaced))
        assertEquals(spaced, cache.lookup("target-a", " Car_AP "))
        assertNull("不能把去掉空格后的同名网络当成同一热点", cache.lookup("target-a", "Car_AP"))
        assertNull(cache.lookup("target-a", "   "))
    }

    @Test
    fun clearRemovesTheOnlyEntry() {
        val cache = WifiCredentialCache()
        cache.remember("target-a", wifi)

        cache.clear()

        assertNull(cache.lookup("target-a", "Car_AP"))
    }

    @Test
    fun complete4301EndpointIsCachedForTheNextSsidOnlyRound() {
        val cache = WifiCredentialCache()
        val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "Car_AP",
                passphrase = syntheticWifiFixture("default"),
                channel = 36,
                securityType = 2,
                airPlayPort = 7000,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = "320.17.7",
                ipAddresses = emptyList(),
                wifiCredentialSource = WifiCredentialSource.ACCESSORY,
            )

        assertTrue(cache.rememberEndpoint("target-a", endpoint))
        assertEquals(wifi, cache.lookup("target-a", "Car_AP"))
    }

    @Test
    fun ssidOnlyEndpointDoesNotBecomeACompleteCacheEntry() {
        val cache = WifiCredentialCache()
        val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "Car_AP",
                passphrase = "",
                channel = 0,
                securityType = 0,
                airPlayPort = 0,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = null,
                ipAddresses = emptyList(),
                wifiCredentialSource = WifiCredentialSource.KNOWN_SSID,
            )

        assertFalse(cache.rememberEndpoint("target-a", endpoint))
        assertNull(cache.lookup("target-a", "Car_AP"))
    }

    @Test
    fun identityRotationChangesCredentialSecurityAndChannelForSameBindingAndSsid() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        val first = wifi.copy(passphrase = syntheticWifiFixture("old"), channel = 36, securityType = 2)
        val second = wifi.copy(passphrase = syntheticWifiFixture("new"), channel = 149, securityType = 3)

        assertTrue(cache.remember("target-a", first))
        val before = requireNotNull(cache.identity("target-a", "Car_AP"))
        assertTrue(cache.remember("target-a", second))
        val after = requireNotNull(cache.identity("target-a", "Car_AP"))

        assertFalse("同名同绑定换凭据必须重新识别", before.sameNetworkAs(after))
        assertEquals(
            setOf(WifiIdentityChange.CREDENTIAL, WifiIdentityChange.CHANNEL, WifiIdentityChange.SECURITY),
            after.changesFrom(before),
        )
        assertEquals(
            setOf(WifiIdentityChange.CREDENTIAL, WifiIdentityChange.CHANNEL, WifiIdentityChange.SECURITY),
            cache.lastRotation()?.changes,
        )
        assertEquals(second, cache.lookup("target-a", "Car_AP"))
    }

    @Test
    fun bindingChangeNeverReturnsAnotherCarsCredentials() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        assertTrue(cache.remember("target-a", wifi))

        assertNull(cache.lookup("target-b", "Car_AP"))
        assertNull(cache.identity("target-b", "Car_AP"))
        assertEquals(
            setOf(WifiIdentityChange.BINDING),
            cache.identity("target-a", "Car_AP")!!.changesFrom(
                WifiNetworkIdentity(
                    targetBinding = "target-b",
                    ssid = "Car_AP",
                    securityType = 2,
                    channel = 36,
                    credentialDigest = null,
                    endpointFingerprint = null,
                ),
            ),
        )
    }

    @Test
    fun endpointFingerprintChangeInvalidatesStrictLookupWithoutRevealingPassword() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        val endpointA = endpoint(deviceIdentifier = "device-uuid-a")
        val endpointB = endpoint(deviceIdentifier = "device-uuid-b")

        assertTrue(cache.rememberEndpoint("target-a", endpointA))
        assertEquals(wifi, cache.lookupEndpoint("target-a", endpointA))
        assertNull("同名同凭据但端点 UUID 变化时不得复用旧密码", cache.lookupEndpoint("target-a", endpointB))

        assertTrue(cache.rememberEndpoint("target-a", endpointB))
        assertEquals(wifi, cache.lookupEndpoint("target-a", endpointB))
        assertEquals(setOf(WifiIdentityChange.ENDPOINT), cache.lastRotation()?.changes)
    }

    @Test
    fun digestIsDomainSeparatedSaltedAndNeverCarriesThePassphrase() {
        val digestFixture = syntheticWifiFixture("digest")
        val first = WifiNetworkIdentityDigest.forTest(ByteArray(32) { 1 })
        val second = WifiNetworkIdentityDigest.forTest(ByteArray(32) { 2 })
        val digest = first.credentialDigest("Car_AP", 2, digestFixture)

        assertEquals(digest, first.credentialDigest("Car_AP", 2, digestFixture))
        assertNotEquals(digest, second.credentialDigest("Car_AP", 2, digestFixture))
        assertNotEquals(
            "SSID、安全类型和密码都必须参与域分隔摘要",
            digest,
            first.credentialDigest("Car_AP", 3, digestFixture),
        )
        assertNotEquals(
            "凭据摘要与端点指纹必须使用不同域",
            digest,
            first.endpointFingerprint(digestFixture, null),
        )
        assertNull(first.endpointFingerprint(null, null))
        assertFalse(digest.contains(digestFixture))
        val identity =
            WifiNetworkIdentity(
                targetBinding = "target-a",
                ssid = "Car_AP",
                securityType = 2,
                channel = 36,
                credentialDigest = digest,
                endpointFingerprint = first.endpointFingerprint("device-uuid-a", null),
            )
        assertFalse(identity.toString().contains(digestFixture))
        assertFalse(identity.toString().contains(digest))
    }

    @Test
    fun wpa3TransitionAndSaeRemainCacheableWhileSecureEmptyPasswordsDoNot() {
        for (security in listOf(3, 4)) {
            val cache = WifiCredentialCache()
            val wpa3 = wifi.copy(passphrase = syntheticWifiFixture("wpa3"), securityType = security)
            assertTrue("安全类型 $security 必须保留", cache.remember("target-a", wpa3))
            assertEquals(wpa3, cache.lookup("target-a", "Car_AP"))
            assertFalse(cache.remember("target-a", wpa3.copy(passphrase = "")))
        }
    }

    @Test
    fun rapidToggleWithoutIntermediateCacheAccessStillClearsRevisionState() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        val endpoint = endpoint(deviceIdentifier = "device-uuid-a")
        assertTrue(cache.rememberEndpoint("target-a", endpoint))
        assertNotNull(cache.lookup("target-a", "Car_AP"))
        cache.rememberBoundEndpoint("target-a", endpoint)

        CompatibilityPrefs.credentialIdentityRuntime = false
        CompatibilityPrefs.credentialIdentityRuntime = true
        assertNull("off→on 中间无 API 访问也必须由 revision 清空身份缓存", cache.lookup("target-a", "Car_AP"))
        assertFalse(cache.endpointChangedSinceBound("target-a", endpoint))
    }

    @Test
    fun endpointHistoryIsGatedByExperimentAndClearedOnToggle() {
        val cache = WifiCredentialCache()
        val first = endpoint(deviceIdentifier = "device-uuid-a")
        val second = endpoint(deviceIdentifier = "device-uuid-b")

        CompatibilityPrefs.credentialIdentityRuntime = false
        cache.rememberBoundEndpoint("target-a", first)
        assertNull("关闭时不得计算端点指纹", cache.endpointFingerprint(first))
        assertFalse(cache.endpointChangedSinceBound("target-a", second))

        CompatibilityPrefs.credentialIdentityRuntime = true
        cache.rememberBoundEndpoint("target-a", first)
        assertTrue(cache.endpointChangedSinceBound("target-a", second))

        CompatibilityPrefs.credentialIdentityRuntime = false
        assertFalse("运行时关闭后不得比较旧历史", cache.endpointChangedSinceBound("target-a", second))
        CompatibilityPrefs.credentialIdentityRuntime = true
        assertFalse("重新开启必须已清除旧 lastBoundEndpoint", cache.endpointChangedSinceBound("target-a", second))
    }

    @Test
    fun boundEndpointFingerprintDetectsUuidChangesOnlyForSameBindingAndSsid() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        val first = endpoint(deviceIdentifier = "device-uuid-a")
        val second = endpoint(deviceIdentifier = "device-uuid-b")
        cache.rememberBoundEndpoint("target-a", first)
        assertFalse(cache.endpointChangedSinceBound("target-a", first))
        assertTrue("同 binding/SSID 换 UUID 必须视为端点身份变化", cache.endpointChangedSinceBound("target-a", second))
        assertFalse("另一 binding 不参与比较", cache.endpointChangedSinceBound("target-b", second))
        assertFalse(
            "不同 SSID 不参与比较",
            cache.endpointChangedSinceBound("target-a", second.copy(ssid = "Other_AP")),
        )
        assertFalse(
            "无端点指纹时不猜",
            cache.endpointChangedSinceBound("target-a", second.copy(deviceIdentifier = null, publicKey = null)),
        )
    }

    @Test
    fun lookupAndCacheToStringNeverExposePassphrase() {
        val lookup = WifiCredentialLookup(wifi, stale = false)
        assertFalse(lookup.toString().contains(wifi.passphrase))
        assertTrue(lookup.toString().contains("hit=true"))
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        assertTrue(cache.remember("target-a", wifi))
        val identity = requireNotNull(cache.identity("target-a", wifi.ssid))
        assertFalse(identity.toString().contains(wifi.passphrase))
    }

    @Test
    fun endpointLookupStateMarksStaleOnlyForSameBindingAndSsidConflict() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        val first = endpoint(deviceIdentifier = "device-uuid-a")
        assertTrue(cache.rememberEndpoint("target-a", first))
        assertEquals(first.accessoryWifiOrNull(), cache.lookupEndpointState("target-a", first).configuration)
        assertFalse(cache.lookupEndpointState("target-a", first).stale)

        val rotated = endpoint(deviceIdentifier = "device-uuid-b")
        val stale = cache.lookupEndpointState("target-a", rotated)
        assertNull("同 binding+SSID 但端点 UUID 变化不得返回旧密码", stale.configuration)
        assertTrue("必须显式标记 stale，供 policy 拒绝 JOIN_CACHED", stale.stale)

        val otherCar = cache.lookupEndpointState("target-b", rotated)
        assertNull(otherCar.configuration)
        assertFalse("另一台车机不是 stale，不能影响本车机决策", otherCar.stale)

        CompatibilityPrefs.credentialIdentityRuntime = false
        val off = cache.lookupEndpointState("target-a", rotated)
        assertNull("运行时切到关闭必须清空身份缓存，不能返回旧密码", off.configuration)
        assertFalse(off.stale)

        // 从关闭状态启动的旧路径仍逐行等价。
        val legacy = WifiCredentialCache()
        assertTrue(legacy.remember("target-a", wifi))
        assertEquals(wifi, legacy.lookupEndpointState("target-a", rotated).configuration)
        assertFalse(legacy.lookupEndpointState("target-a", rotated).stale)
    }

    @Test
    fun sixGhzChannelsAbove196RemainComparableIdentities() {
        val digest = WifiNetworkIdentityDigest.forTest(ByteArray(32) { 3 })
        val channel197 = wifiNetworkIdentity("car-a", wifi.copy(channel = 197), digest)!!
        val channel233 = wifiNetworkIdentity("car-a", wifi.copy(channel = 233), digest)!!
        val channel196 = wifiNetworkIdentity("car-a", wifi.copy(channel = 196), digest)!!
        assertFalse(channel197.sameNetworkAs(channel196))
        assertFalse(channel233.sameNetworkAs(channel197))
        assertEquals(233, channel233.channel)
        assertNull(wifiNetworkIdentity("car-a", wifi.copy(channel = 234), digest)?.channel)
    }

    @Test
    fun lookupEndpointRejectsSecurityAndChannelChanges() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        assertTrue(cache.rememberEndpoint("target-a", endpoint(chan = 36, security = 2)))

        assertNull(cache.lookupEndpoint("target-a", endpoint(chan = 149, security = 2)))
        assertNull(cache.lookupEndpoint("target-a", endpoint(chan = 36, security = 4)))
        assertEquals(wifi, cache.lookupEndpoint("target-a", endpoint(chan = 36, security = 2)))
    }

    private fun endpoint(
        deviceIdentifier: String? = "device-uuid-a",
        chan: Int = 36,
        security: Int = 2,
    ): Iap2SenderSession.CarPlayEndpoint =
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "Car_AP",
            passphrase = syntheticWifiFixture("default"),
            channel = chan,
            securityType = security,
            airPlayPort = 7000,
            deviceIdentifier = deviceIdentifier,
            publicKey = "public-key",
            sourceVersion = "320.17.7",
            ipAddresses = emptyList(),
            wifiCredentialSource = WifiCredentialSource.ACCESSORY,
        )
}
