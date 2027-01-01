package com.mcarplay.app.architecture

import org.junit.Assert.assertFalse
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
    private val videoSenderScan by lazy { SourceTree.scan("video/VideoSender.kt") }
    private val videoSender by lazy { videoSenderScan.code }
    private val streamPipeline by lazy { SourceTree.scan("session/StreamPipeline.kt").code }
    private val screenPlanFactory by lazy { SourceTree.scan("session/AttemptScreenPlanFactory.kt").code }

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
    fun settingsKeepTheSwitchAndExplainBothRoutesInEachLanguage() {
        val resources = SourceTree.repoRoot.resolve("app/src/main/res")
        val layout = resources.resolve("layout/fragment_panel_display.xml").readText()
        assertTrue(layout.contains("""android:id="@+id/switchSocketLease""""))
        assertTrue(layout.contains("""android:text="@string/lay_socket_lease_desc""""))
        requireOrder(
            SourceTree.scan("settings/DisplayPanelFragment.kt").code,
            "R.id.switchSocketLease",
            "CompatibilityPrefs.socketLeaseExperiment(ctx)",
            "CompatibilityPrefs.setSocketLeaseExperiment(ctx, enabled)",
            "R.string.sf_socket_lease_on else R.string.sf_socket_lease_off",
        )

        fun checkCopy(
            directory: String,
            nextConnection: String,
            terms: List<String>,
        ) {
            fun text(
                file: String,
                key: String,
            ): String =
                Regex("""<string name="$key">([^<]+)</string>""")
                    .find(resources.resolve("$directory/$file.xml").readText())
                    ?.groupValues
                    ?.get(1)
                    ?: error("$directory/$file.xml missing $key")

            val description = text("strings_lay", "lay_socket_lease_desc")
            for (term in terms + listOf("TCP", "UDP", nextConnection)) {
                assertTrue("$directory description missing $term", description.contains(term, ignoreCase = true))
            }
            for (key in listOf("sf_socket_lease_on", "sf_socket_lease_off")) {
                assertTrue("$directory/$key", text("strings_car", key).contains(nextConnection, ignoreCase = true))
            }
        }

        checkCopy("values", "下次连接", listOf("默认关闭", "控制", "事件", "屏幕", "恢复", "音频", "时序", "回退", "尚未经过台架或实车验证"))
        checkCopy(
            "values-en",
            "next connection",
            listOf("off by default", "control", "events", "screen", "resumed", "audio", "timing", "original route", "no bench", "vehicle"),
        )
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

    @Test
    fun stageDWiresAttemptLeaseIntoInitialAndRecoveryVideoSendersByDefaultNull() {
        assertTrue(
            "VideoSender 必须暴露可选 SocketLease（默认 null）",
            normalized(videoSender).contains("private val socketLease: SocketLease? = null"),
        )
        assertTrue(
            "VideoSender 在租约非空时必须经 lease.tcp() 取得连接候选",
            normalized(videoSender).contains("if (lease == null) { Socket() } else { lease.tcp() }"),
        )
        assertFalse(
            "VideoSender 不得在租约非空或已关闭时绕过租约",
            normalized(videoSender).contains("socketLease?.tcp() ?: Socket()"),
        )
        assertTrue(
            "视频口必须在租约锁内原子提交，避免关闭后发布过期 Socket",
            normalized(videoSender).contains("if (lease == null) publish() else lease.ifOpen { publish() }"),
        )
        listOf(
            "client.connect(InetSocketAddress(host, dataPort), 5_000)",
            "client.sendBufferSize = 96 * 1024",
            "client.tcpNoDelay = true",
            "TcpLiveness.configure(",
        ).forEach { fragment ->
            assertTrue("VideoSender 数据口语义不得静默移除：$fragment", normalized(videoSender).contains(fragment))
        }
        listOf(
            "VIDEO: 数据端口已连通",
            "VIDEO: 数据端口连接失败 - ",
        ).forEach { fragment ->
            assertTrue("VideoSender 数据口日志不得静默改写：$fragment", videoSenderScan.strings.any { fragment in it })
        }
        assertFalse("VideoSender 不得关闭共享租约", videoSender.contains("socketLease?.close()"))
        assertFalse("VideoSender 不得关闭共享租约", videoSender.contains("socketLease.close()"))
        assertFalse("VideoSender 不得关闭共享租约", normalized(videoSender).contains("lease.close()"))
        assertFalse("VideoSender 不得关闭共享租约", normalized(videoSender).contains("lease?.close()"))

        assertTrue(
            "ScreenSenderPlan 必须带默认 null 的 socketLease",
            normalized(streamPipeline).contains("val socketLease: SocketLease? = null"),
        )
        assertTrue(
            "StreamPipeline 创建 VideoSender 时必须透传计划租约",
            normalized(streamPipeline).contains("socketLease = plan.socketLease"),
        )
        assertTrue(
            "AttemptScreenPlanFactory 必须从本轮 attempt.input 传入共享租约",
            normalized(screenPlanFactory).contains("socketLease = attempt.input.socketLease"),
        )
        assertTrue(
            "恢复 replacement 必须沿用同一 ScreenSenderPlan",
            normalized(streamPipeline).contains("val replacement = newScreenSender(plan, resumed)"),
        )
    }

    @Test
    fun stageDSuppressesCancelledDrainFailureLogsAndEndedNotification() {
        val source = normalized(SourceTree.mainKotlinFiles.getValue("video/VideoSender.kt").readText())
        val guardedDrainEnd =
            normalized(
                "endNotification.afterDrain(stop = { stop() }, " +
                    "notify = { if (socketLease?.isClosed() != true) onEnded?.invoke() })",
            )
        assertTrue(
            "外部透传与编码两条 drain 路径都必须先 stop，并在租约关闭时抑制 onEnded",
            source.split(guardedDrainEnd).size - 1 == 2,
        )
        listOf(
            "if (socketLease?.isClosed() != true) { log(\"VIDEO: 外部视频推流中止 - \${error.message}\") }",
            "if (socketLease?.isClosed() != true) { log(\"VIDEO: 推流中止 - \${error.message}（等待接收端恢复后重连）\") }",
        ).forEach { guardedLog ->
            assertTrue(
                "租约关闭导致的 drain 退出不得输出推流失败伪日志：$guardedLog",
                source.contains(normalized(guardedLog)),
            )
        }
    }
}
