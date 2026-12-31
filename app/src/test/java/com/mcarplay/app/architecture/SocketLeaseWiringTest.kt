package com.mcarplay.app.architecture

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SocketLease Stage B 的源码接线护栏：缺失接线时行为测试无法替代整条 controller 链路。
 * 具体降级/回退与 teardown 语义由 net/audio/airplay 的行为测试覆盖。
 */
class SocketLeaseWiringTest {
    private val controller by lazy { SourceTree.scan("SessionController.kt").code }
    private val attempt by lazy { SourceTree.scan("session/Attempt.kt").code }
    private val audioStarter by lazy { SourceTree.scan("audio/AudioChannelStarter.kt").code }
    private val audioSender by lazy { SourceTree.scan("audio/AudioSender.kt").code }
    private val airPlayClient by lazy { SourceTree.scan("airplay/AirPlayClient.kt").code }
    private val timingServer by lazy { SourceTree.scan("airplay/TimingServer.kt").code }
    private val socketLease by lazy { SourceTree.scan("net/SocketLease.kt").code }

    private fun normalized(source: String): String = source.replace(Regex("\\s+"), " ")

    private fun requireOrder(
        source: String,
        vararg fragments: String,
    ) {
        val text = normalized(source)
        var cursor = -1
        fragments.forEach { fragment ->
            val at = text.indexOf(normalized(fragment), cursor + 1)
            assertTrue("找不到或顺序错误：$fragment", at > cursor)
            cursor = at
        }
    }

    @Test
    fun controllerGatesExperimentsBeforeLeaseAllocationsAndSharesOneLeasePerAttempt() {
        requireOrder(
            controller,
            "if (!CompatibilityPrefs.socketLeaseExperiment(context) || usb != null || endpoint.ssid.isEmpty())",
            "SocketLeaseFactory.create(",
            "SocketLeaseFactory.createResolving(",
            "socketLease = socketLease,",
            "val scope: AttemptScope = realScope",
            "socketLease?.let { lease -> attempt.scope.own(lease) }",
        )
        val gateAt = controller.indexOf("CompatibilityPrefs.socketLeaseExperiment(context)")
        val logLambdaAt = controller.indexOf("val log: (String) -> Unit = { line -> appendLog(line) }")
        val vpnProbeAt = controller.indexOf("val vpnActive = SocketLeaseFactory.vpnProbe(context)")
        assertTrue("开关判断必须先于 lambda/vpnProbe 分配", gateAt in 0 until logLambdaAt)
        assertTrue("开关判断必须先于 lambda/vpnProbe 分配", gateAt in 0 until vpnProbeAt)
        assertTrue("client 重建读取 attempt.input.socketLease", controller.contains("socketLease = attempt.input.socketLease"))
        assertTrue("AudioSender 使用 spec 中的同一租约", controller.contains("socketLease = spec.socketLease"))
        assertTrue(
            "AudioClientPort 暴露当前 client 的租约",
            normalized(controller).contains("override fun socketLease(client: AirPlayClient): SocketLease? = client.socketLease"),
        )
        assertTrue("AttemptInput 保存本轮共享租约", attempt.contains("val socketLease: SocketLease? = null"))
    }

    @Test
    fun leaseUsesTheClaimedNetworkAndPreservesEstablishedChannelsBeforeCancellation() {
        assertTrue(controller.contains("networkResolver = { wifiConnector?.networkFor(diagnosticAttempt) }"))
        requireOrder(
            controller,
            "currentClient?.preserveChannelsForTeardown()",
            "attemptRegistry.cancelActive(reason)",
            "disconnectTail.enqueue(",
        )
        assertTrue(airPlayClient.contains("lease.preserveForTeardown(socket, eventCommandSocket)"))
        assertTrue(!airPlayClient.contains("socketLease?.close()"))
        assertTrue(!airPlayClient.contains("socketLease.close()"))
    }

    @Test
    fun explicitAndDeferredLeasesCheckOwnershipBeforeDiscoveryAndEachPairing() {
        requireOrder(
            controller,
            "private fun networkForPairing(",
            "wifiConnector?.networkFor(attempt.diagnosticAttempt)",
            "attempt.input.socketLease?.observeClaimedNetwork(network)",
            "return network",
            "val network = networkForPairing(attempt) ?: return null",
            "if (networkForPairing(attempt) == null) return null",
            "return createAttemptClient(",
            "private fun prepareAttemptDiscovery(",
            "wifiConnector?.claimNetwork(attempt.diagnosticAttempt)",
            "attempt.input.socketLease?.observeClaimedNetwork(network)",
            "ctrlAdvertiser?.ensureForNetwork(",
        )
    }

    @Test
    fun failedMediaRetiresWithOneOwnerBeforeDroppingClientAndCancellingScope() {
        requireOrder(
            controller,
            "override fun beginClient(client: AirPlayClient)",
            "client.beginOrderlyStop()",
            "fun failMediaStartup(",
            "if (currentClient !== client) return",
            "retireSession(closeClient = false, preserveScreenSocket = true)",
            "if (client.teardownOwnsChannels) mediaFailureTeardown = pendingTeardown",
            "client.teardownSession(epoch)",
            "client.closeIfCurrent(epoch)",
            "it.completed.countDown()",
        )
        requireOrder(airPlayClient, "fun beginOrderlyStop()", "sessionStopping = true", "preserveChannelsForTeardown()")
        assertTrue(controller.contains("it.scope === identityBeforeDisconnect.scope"))
        requireOrder(SourceTree.scan("RoundRetirement.kt").code, "slots.client?.let(actions::beginClient)", "slots.client = null")
        requireOrder(
            SourceTree.scan("session/AttemptRunner.kt").code,
            "var setup = runInitialSetup(",
            "if (!scope.isActive)",
            "if (!client.teardownOwnsChannels) clients.close(client)",
        )
    }

    @Test
    fun controllerProtectsRetryAndRejectionAndPassesOnlyTheRetiredRoundsAbortHandle() {
        requireOrder(
            controller,
            "val pending = PendingTeardown(completed, client)",
            "it.scope === identityBeforeDisconnect.scope",
            "pendingTeardown = pendingTeardown?.pending",
            "override fun close(client: AirPlayClient)",
            "client.closeUnlessTeardown()",
            "override fun setupRejected(",
            "if (!attempt.scope.isActive || client.teardownOwnsChannels) return",
            "client.closeUnlessTeardown()",
            "fun failMediaStartup(",
            "retireSession(closeClient = false, preserveScreenSocket = true)",
            "MediaFailureTeardown(scope, client)",
            "if (client.teardownOwnsChannels) mediaFailureTeardown = pendingTeardown",
        )
    }

    @Test
    fun audioStarterAndAllStageBTargetsUseLeaseOrLegacyFallback() {
        assertTrue(audioStarter.contains("socketLease = clients.socketLease(client)"))
        assertTrue(audioStarter.contains("fun socketLease(client: C): SocketLease? = null"))
        assertTrue(audioStarter.contains("val socketLease: SocketLease? = null"))

        assertTrue(airPlayClient.contains("internal val socketLease: SocketLease? = null"))
        assertTrue(airPlayClient.contains("TimingServer(log, socketLease)"))
        assertTrue(airPlayClient.contains("socketLease?.udp() ?: java.net.DatagramSocket()"))
        assertTrue(airPlayClient.contains("socketLease != null && udp?.isClosed == true"))

        assertTrue(timingServer.contains("socketLease?.udp() ?: DatagramSocket()"))

        assertTrue(
            "AudioSender 写数据与同步包三处均走租约回退",
            audioSender.split("socketLease?.udp() ?: DatagramSocket()").size - 1 >= 2 &&
                audioSender.contains("(socketLease?.udp() ?: DatagramSocket()).apply"),
        )
        assertTrue("AudioSender 在租约 teardown 关闭本地 Socket 时忽略伪错误", audioSender.contains("socketLease != null && client.isClosed"))

        assertTrue("SocketLease 支持延迟解析 provider 缓存", socketLease.contains("resolvedProvider"))
        assertTrue("VPN 活跃且解析不到网络时输出稳定 bind_failed", socketLease.contains("if (vpnSnapshot()) reportReason("))
    }
}
