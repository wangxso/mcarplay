package com.mcarplay.app.net

import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Issue #287 回归：缓存凭据恢复与 0x5703 并发入网时，旧实现把 12s 持久 MAC 建议等待
 * 放在 `wifiBindLock` 内，导致第二轮排队再等一次 12s，用户确认强制切换也被锁阻塞。
 *
 * 这里用真实线程与可控阻塞 sleep 固定竞态顺序：
 * - 新入网轮次必须能抢占旧轮次等待，且不必等旧轮次结束；
 * - 用户确认强制切换必须立即取消在途建议等待并执行 connect-network；
 * - 被抢占的旧轮次不得调用 release、记录超时失败或触发二次弹窗。
 *
 * 按 G2 行为规则构造，不依赖接收端品牌/型号/固件；这些 JVM 用例不是实车验收证据。
 */
class CarWifiJoinerJoinRoundTest {
    @After
    fun resetCredentialIdentityExperiment() {
        CompatibilityPrefs.credentialIdentityRuntime = false
    }

    private data class WifiId(
        val id: String,
    ) {
        override fun toString(): String = id
    }

    private class ControllableSleep(
        private val clock: AtomicLong,
    ) {
        data class Entry(
            val thread: Thread,
            val millis: Long,
            val gate: CountDownLatch = CountDownLatch(1),
        )

        private val monitor = ReentrantLock()
        private val changed = monitor.newCondition()
        private val entries = ArrayList<Entry>()
        private val blocking = AtomicBoolean(true)

        @Volatile var lockWatch: Any? = null
        val heldLockObserved = AtomicBoolean(false)

        fun sleep(millis: Long) {
            val watch = lockWatch
            if (watch != null && Thread.holdsLock(watch)) heldLockObserved.set(true)
            val entry = Entry(Thread.currentThread(), millis)
            monitor.withLock {
                entries += entry
                changed.signalAll()
            }
            if (blocking.get()) {
                entry.gate.await(5, TimeUnit.SECONDS)
            }
            clock.addAndGet(millis)
        }

        fun awaitEntryCount(
            count: Int,
            timeoutMs: Long,
        ): Boolean {
            var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            return monitor.withLock {
                while (entries.size < count) {
                    if (remainingNanos <= 0L) return@withLock false
                    remainingNanos = changed.awaitNanos(remainingNanos)
                }
                true
            }
        }

        fun entryCount(): Int = monitor.withLock { entries.size }

        fun release(index: Int) {
            monitor.withLock { entries.getOrNull(index)?.gate?.countDown() }
        }

        fun releaseAllAndStopBlocking() {
            blocking.set(false)
            monitor.withLock {
                entries.forEach { it.gate.countDown() }
                changed.signalAll()
            }
        }
    }

    private class Rig {
        val clock = AtomicLong(100_000L)
        val lock = Any()
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val phases = java.util.Collections.synchronizedList(ArrayList<String?>())
        val state = CarWifiState()
        val link = FakeLink()
        val shell = FakeShell()
        val sleeper = ControllableSleep(clock)
        val dialogAnswers = java.util.concurrent.ConcurrentLinkedQueue<Boolean?>()
        var onAskChoice: ((CarWifiDialogPrompt, () -> Boolean) -> Boolean?)? = null
        val asks = AtomicInteger(0)
        val reannounceCount = AtomicInteger(0)
        val preferenceReads = AtomicInteger(0)
        val pendingBackgrounds = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, () -> Unit>>()

        @Volatile var deferBackground = false
        var shellReady = true
        var preference = CarWifiInternetPreference.PHONE
        var temporaryExperimentEnabled = false
        var temporaryJoinHandler: ((String, String, Int, Int) -> CarWifiTemporaryJoinResult)? = null
        val temporaryJoinCalls = AtomicInteger(0)
        val temporaryForgetCalls = AtomicInteger(0)

        @Volatile var temporaryForgetOutcome: CarWifiTemporaryForgetResult = CarWifiTemporaryForgetResult.FORGOTTEN
        val bindKeepAliveCount = AtomicInteger(0)
        val temporaryHeldLockFlags = java.util.concurrent.CopyOnWriteArrayList<String>()

        val joiner =
            CarWifiJoiner<WifiId, Any>(
                link = { link },
                state = state,
                bindingLock = lock,
                globalCancelled = { false },
                ui =
                    object : CarWifiUiPort {
                        override fun phase(hint: String?) {
                            phases += hint
                        }

                        override fun hint(message: () -> String) = Unit
                    },
                text = { id, args -> if (args.isEmpty()) id.toString() else "$id:${args.joinToString(",")}" },
                askChoice = { prompt, _, isCancelled, _ ->
                    asks.incrementAndGet()
                    WifiPromptAnswer.fromButton(onAskChoice?.invoke(prompt, isCancelled) ?: dialogAnswers.poll())
                },
                captureToken = { null },
                matchesToken = { _, _, _ -> false },
                shellReady = { shellReady },
                shell = shell,
                readPreference = {
                    preferenceReads.incrementAndGet()
                    preference
                },
                bindVerifiedAndRegister = { ssid, verifiedNetwork, isCancelled, _ ->
                    if (!isCancelled() && verifiedNetwork != null) {
                        link.currentNetwork = verifiedNetwork
                        state.boundCarSsid = ssid
                        true
                    } else {
                        false
                    }
                },
                useTemporarySilentWifi = { preference, liveShellReady ->
                    temporaryExperimentEnabled &&
                        liveShellReady &&
                        preference == CarWifiInternetPreference.PHONE
                },
                temporaryWifiJoin = { ssid, _, _, _ ->
                    temporaryJoinCalls.incrementAndGet()
                    if (Thread.holdsLock(lock)) temporaryHeldLockFlags += "join"
                    temporaryJoinHandler?.invoke(ssid, wifi(ssid).passphrase, wifi(ssid).securityType, wifi(ssid).channel)
                        ?: CarWifiTemporaryJoinResult.Unavailable("not_configured")
                },
                temporaryWifiForget = { _ ->
                    temporaryForgetCalls.incrementAndGet()
                    if (Thread.holdsLock(lock)) temporaryHeldLockFlags += "forget"
                    temporaryForgetOutcome
                },
                bindVerifiedWithKeepAlive = { ssid, verifiedNetwork, isCancelled, _ ->
                    bindKeepAliveCount.incrementAndGet()
                    if (!isCancelled() && verifiedNetwork != null) {
                        link.currentNetwork = verifiedNetwork
                        state.boundCarSsid = ssid
                        true
                    } else {
                        false
                    }
                },
                verifiedNetworkFor = { ssid -> link.verified[ssid] },
                reannounce = { _, _, _ -> reannounceCount.incrementAndGet() },
                background = { name, block ->
                    if (deferBackground) {
                        pendingBackgrounds.add(name to block)
                    } else {
                        block()
                    }
                },
                uptimeMillis = { clock.get() },
                sleep = { millis -> sleeper.sleep(millis) },
                openWlanSettings = {},
                copyHotspotPsk = {},
                log = { line -> logs += line },
                invitedWifiLabel = "(车机所在 WLAN)",
            )

        fun wifi(ssid: String = "DIRECT-BMW") =
            Iap2SenderSession.WifiConfiguration(
                ssid = ssid,
                passphrase = syntheticWifiFixture("issue-287"),
                channel = 36,
                securityType = 2,
            )
    }

    private class FakeLink : CarWifiLink<WifiId> {
        @Volatile
        override var currentNetwork: WifiId? = null

        @Volatile
        var suggestEnabled: Boolean = true

        @Volatile
        var existingWifi: Boolean = false

        val suggestCount = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)
        val bindVerifiedCount = AtomicInteger(0)
        val verified = ConcurrentHashMap<String, WifiId>()

        @Volatile
        var onCurrentWifiSsid: (() -> String?)? = null

        @Volatile
        var joinHandler:
            (
                (
                    ssid: String,
                    isCancelled: () -> Boolean,
                    quickFallback: (() -> WifiId?)?,
                    deepFallback: (() -> WifiId?)?,
                ) -> CarWifiLink.JoinResult<WifiId>
            )? = null

        override fun matchesReceiverBand(
            network: WifiId,
            channel: Int,
            receiverIdentity: WifiJoinTarget?,
        ): Boolean = true

        override fun currentWifiNetwork(): WifiId? = currentNetwork

        override fun currentWifiSsid(): String? = onCurrentWifiSsid?.invoke()

        override fun hasExistingWifi(): Boolean = existingWifi

        override fun singleWifiNetwork(): WifiId? = null

        override fun systemActiveWifiState(ssid: String): CarWifiLink.SystemWifiState = CarWifiLink.SystemWifiState.NONE

        override fun verifiedWifiNetwork(ssid: String): WifiId? = verified[ssid]

        override fun suggestCarPlayNetwork(
            ssid: String,
            passphrase: String,
            securityType: Int,
            channel: Int,
            localOnly: Boolean,
            owner: CarWifiLink.SuggestionOwner?,
        ): Boolean {
            suggestCount.incrementAndGet()
            return suggestEnabled
        }

        override fun triggerWifiScan(): Boolean = true

        override fun joinCarPlayNetwork(
            ssid: String,
            passphrase: String,
            securityType: Int,
            channel: Int,
            receiverIdentity: WifiJoinTarget?,
            timeoutMillis: Long,
            requireReceiverBand: Boolean,
            localOnly: Boolean,
            isCancelled: () -> Boolean,
            quickFallback: (() -> WifiId?)?,
            deepFallback: (() -> WifiId?)?,
            userChoicePending: ((Long) -> Boolean)?,
            awaitLatch: (CountDownLatch, Long) -> Boolean,
        ): CarWifiLink.JoinResult<WifiId> =
            joinHandler?.invoke(ssid, isCancelled, quickFallback, deepFallback)
                ?: CarWifiLink.JoinResult.Unavailable

        override fun bindCurrentWifi(
            ssidHint: String?,
            expectedSsid: String?,
            isCancelled: () -> Boolean,
            onResult: (WifiId?) -> Unit,
        ): AutoCloseable {
            onResult(null)
            return AutoCloseable {}
        }

        override fun bindVerifiedNetwork(
            network: WifiId,
            ssidHint: String?,
        ): Boolean {
            bindVerifiedCount.incrementAndGet()
            currentNetwork = network
            return true
        }

        override fun release() {
            releaseCount.incrementAndGet()
            currentNetwork = null
        }
    }

    private class FakeShell : CarWifiShellPort {
        @Volatile
        var enabled: Boolean = true

        @Volatile
        var statusSsid: String? = "Home-WiFi"

        @Volatile
        var connectTargetSsid: String? = null

        @Volatile
        var listNetworksOutput: String = "Network Id      SSID      Security type\n"

        @Volatile
        var onConnectNetwork: (() -> Unit)? = null

        @Volatile
        var onStatus: (() -> Unit)? = null

        @Volatile
        var onListNetworks: (() -> Unit)? = null

        val connectCount = AtomicInteger(0)
        val setWifiEnabledCount = AtomicInteger(0)
        val forgetTargets = java.util.concurrent.ConcurrentLinkedQueue<String>()

        override fun exec(
            command: String,
            timeoutMs: Long,
        ): CarWifiShellResult =
            when {
                command == "cmd wifi status" -> {
                    onStatus?.invoke()
                    CarWifiShellResult(
                        0,
                        if (!enabled) {
                            "Wifi is disabled"
                        } else if (statusSsid != null) {
                            "Wifi is enabled\nWifi is connected to \"$statusSsid\""
                        } else {
                            "Wifi is enabled\nWifi is not connected"
                        },
                    )
                }

                command == "cmd wifi list-networks" -> {
                    onListNetworks?.invoke()
                    CarWifiShellResult(0, listNetworksOutput)
                }
                command == "cmd wifi start-scan" -> CarWifiShellResult(0, "")
                command == "cmd wifi set-wifi-enabled enabled" -> {
                    setWifiEnabledCount.incrementAndGet()
                    enabled = true
                    CarWifiShellResult(0, "")
                }

                command.startsWith("cmd wifi connect-network ") -> {
                    connectCount.incrementAndGet()
                    connectTargetSsid?.let { statusSsid = it }
                    onConnectNetwork?.invoke()
                    CarWifiShellResult(0, "")
                }

                else -> {
                    if (command.startsWith("cmd wifi forget-network ")) {
                        forgetTargets += command.removePrefix("cmd wifi forget-network ").trim()
                    }
                    CarWifiShellResult(0, "")
                }
            }
    }

    @Test
    fun cachedRoundAndAccessoryRoundDoNotBlockEachOtherAndNewRoundPreemptsOldWait() {
        val rig = Rig()
        val wifi = rig.wifi()
        val firstResult = CountDownLatch(1)
        val secondResult = CountDownLatch(1)
        val firstJoined = AtomicReference<Boolean?>()
        val secondJoined = AtomicReference<Boolean?>()

        val first =
            Thread {
                rig.joiner.autoJoinCarWifi(wifi, onResult = {
                    firstJoined.set(it)
                    firstResult.countDown()
                })
            }
        first.start()

        assertTrue("第一轮未进入建议等待", rig.sleeper.awaitEntryCount(1, 2_000))
        assertEquals(1, rig.link.suggestCount.get())

        // 持久 MAC 建议等待期间不得持有 wifiBindLock（旧实现会在此处持有 12s）。
        val lockAvailable = CountDownLatch(1)
        val lockProbe =
            Thread {
                synchronized(rig.lock) { lockAvailable.countDown() }
            }.apply {
                isDaemon = true
                start()
            }
        assertTrue("建议等待期间仍持有 wifiBindLock", lockAvailable.await(500, TimeUnit.MILLISECONDS))
        lockProbe.join(500)

        // 模拟 0x5703 到达：新轮次必须立即开始自己的建议等待，旧实现会卡在 wifiBindLock。
        val second =
            Thread {
                rig.joiner.autoJoinCarWifi(wifi, onResult = {
                    secondJoined.set(it)
                    secondResult.countDown()
                })
            }
        second.start()

        assertTrue(
            "新轮次被旧建议等待持锁阻塞（旧实现会连续等待两次 12s）",
            rig.sleeper.awaitEntryCount(2, 1_500),
        )
        assertEquals("两个并发轮次都应提交建议，而不是排队后才开始", 2, rig.link.suggestCount.get())

        // 释放第一轮的唯一一次 sleep：已被新轮次抢占，应立即退出且不 release/不记录失败日志。
        rig.sleeper.release(0)
        assertTrue("被抢占的旧轮次未及时退出", firstResult.await(1, TimeUnit.SECONDS))
        assertEquals(false, firstJoined.get())
        assertEquals("被抢占的旧轮次不得释放新轮次的建议/绑定", 0, rig.link.releaseCount.get())
        assertFalse(
            "被抢占的旧轮次不得把一次等待记成 12s 入网失败",
            rig.logs.any { it.contains("本轮入网失败") },
        )
        assertEquals("被抢占的旧轮次不得再触发失败确认", 0, rig.asks.get())

        // 让第二轮完成关联并绑定成功。
        rig.link.verified[wifi.ssid] = WifiId("car-net")
        rig.sleeper.releaseAllAndStopBlocking()
        assertTrue("第二轮未完成入网", secondResult.await(2, TimeUnit.SECONDS))
        assertEquals(true, secondJoined.get())
        assertTrue(rig.logs.any { it.contains("已通过持久 MAC 网络建议加入") })
        first.join(1_000)
        second.join(1_000)
    }

    @Test
    fun userConfirmationPreemptsInFlightSuggestionWaitAndRunsConnectNetworkImmediately() {
        val rig = Rig()
        val wifi = rig.wifi()
        rig.shell.connectTargetSsid = wifi.ssid
        rig.dialogAnswers.add(true)
        val suggestionResult = CountDownLatch(1)
        val suggestionJoined = AtomicReference<Boolean?>()

        val suggestionRound =
            Thread {
                rig.joiner.autoJoinCarWifi(wifi, onResult = {
                    suggestionJoined.set(it)
                    suggestionResult.countDown()
                })
            }
        suggestionRound.start()
        assertTrue("未进入建议等待", rig.sleeper.awaitEntryCount(1, 2_000))
        assertEquals(1, rig.link.suggestCount.get())
        // 旧轮次已停在建议等待中；用户确认后的静默加入使用同一热点。
        rig.link.verified[wifi.ssid] = WifiId("car-net")

        // 用户在失败提示中确认「切换并继续」：不释放旧 sleep 也必须立即执行 connect-network。
        val confirm =
            Thread {
                rig.joiner.promptSpecifierFailed(wifi, shellReady = true)
            }
        confirm.start()
        confirm.join(1_500)
        assertFalse(
            "用户确认被旧持久 MAC 建议等待/wifiBindLock 阻塞（旧实现会多等约 10s）",
            confirm.isAlive,
        )
        assertEquals("确认后应立即执行一次 connect-network", 1, rig.shell.connectCount.get())
        assertTrue(rig.logs.any { it.contains("用户确认临时切换系统 Wi-Fi 到车机热点（强制 connect-network）") })
        assertEquals(wifi.ssid, rig.state.boundCarSsid)

        // 旧等待被用户确认抢占后退出：不释放刚绑定的网络、不记录超时失败、不再弹失败框。
        rig.sleeper.release(0)
        assertTrue("旧建议等待未退出", suggestionResult.await(1, TimeUnit.SECONDS))
        assertEquals(false, suggestionJoined.get())
        assertEquals("旧等待不得 release 新绑定网络", 0, rig.link.releaseCount.get())
        assertFalse(rig.logs.any { it.contains("本轮入网失败") })
        assertEquals(1, rig.asks.get())
        suggestionRound.join(1_000)
    }

    @Test
    fun staleDialogAfterRoundPreemptionIsRejectedWithoutSideEffects() {
        val rig = Rig()
        rig.sleeper.releaseAllAndStopBlocking()
        val wifi = rig.wifi()
        val promptShown = CountDownLatch(1)
        val releasePrompt = CountDownLatch(1)
        val firstCancelled = AtomicReference<(() -> Boolean)?>()
        val promptCalls = AtomicInteger(0)
        rig.onAskChoice = { _, isCancelled ->
            if (promptCalls.incrementAndGet() == 1) {
                firstCancelled.set(isCancelled)
                promptShown.countDown()
                releasePrompt.await(2, TimeUnit.SECONDS)
                true
            } else {
                null
            }
        }
        val firstJoined = AtomicReference<Boolean?>()
        val firstDone = CountDownLatch(1)
        Thread {
            rig.joiner.autoJoinCarWifi(wifi, onResult = {
                firstJoined.set(it)
                firstDone.countDown()
            })
        }.start()
        assertTrue("旧轮次未进入失败弹窗", promptShown.await(2, TimeUnit.SECONDS))

        val secondDone = CountDownLatch(1)
        val second =
            Thread {
                rig.joiner.autoJoinCarWifi(wifi, onResult = { secondDone.countDown() })
            }
        second.start()
        val deadline = System.currentTimeMillis() + 2_000
        while (firstCancelled.get()?.invoke() != true && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("新轮次开始时旧弹窗的取消判据必须立刻生效", firstCancelled.get()?.invoke() == true)
        releasePrompt.countDown()

        assertTrue("旧轮次在迟到的弹窗回答后未退出", firstDone.await(2, TimeUnit.SECONDS))
        assertTrue(secondDone.await(2, TimeUnit.SECONDS))
        assertEquals(false, firstJoined.get())
        assertEquals("旧弹窗的迟到确认不得执行 connect-network", 0, rig.shell.connectCount.get())
        assertFalse(rig.logs.any { it.contains("用户确认临时切换系统 Wi-Fi 到车机热点") })
        assertNull(rig.state.boundCarSsid)
        second.join(1_000)
    }

    @Test
    fun preemptedJoinCarWifiSilentWaitDoesNotStartNewGenerationOrCancelNewerRound() {
        val rig = Rig()
        val wifi = rig.wifi()
        rig.preference = CarWifiInternetPreference.CAR
        rig.shellReady = true
        rig.shell.statusSsid = "Home-WiFi"
        val oldResult = AtomicReference<CarWifiLink.JoinResult<WifiId>?>()
        val oldDone = CountDownLatch(1)
        Thread {
            oldResult.set(rig.joiner.joinCarWifi(wifi, shellReady = true, isCancelled = { false }))
            oldDone.countDown()
        }.start()
        assertTrue("旧静默入网未进入等待", rig.sleeper.awaitEntryCount(1, 2_000))

        rig.preference = CarWifiInternetPreference.PHONE
        val newerJoined = AtomicReference<Boolean?>()
        val newerDone = CountDownLatch(1)
        Thread {
            rig.joiner.autoJoinCarWifi(wifi, onResult = {
                newerJoined.set(it)
                newerDone.countDown()
            })
        }.start()
        val startedAt = System.currentTimeMillis() + 2_000
        while (!rig.logs.any { it.contains("互联网优先=手机流量") } && System.currentTimeMillis() < startedAt) {
            Thread.sleep(10)
        }
        assertTrue("新轮次未开始", rig.logs.any { it.contains("互联网优先=手机流量") })

        // 旧静默入网仍持锁等待；释放一次 sleep 后应因轮次已被抢占而退出并释放锁，
        // 新轮次随后进入建议等待；旧线程不得再开启新 generation 取消新轮次。
        rig.sleeper.release(0)
        assertTrue("被抢占的 joinCarWifi 未及时退出", oldDone.await(1, TimeUnit.SECONDS))
        assertEquals(CarWifiLink.JoinResult.Unavailable, oldResult.get())
        assertTrue("新轮次未进入建议等待", rig.sleeper.awaitEntryCount(2, 1_500))
        assertFalse("取消的旧线程不得开启新 generation 取消活跃新轮次", newerDone.await(150, TimeUnit.MILLISECONDS))

        rig.link.verified[wifi.ssid] = WifiId("car-net")
        rig.sleeper.releaseAllAndStopBlocking()
        assertTrue("新轮次应继续完成入网", newerDone.await(2, TimeUnit.SECONDS))
        assertEquals(true, newerJoined.get())
    }

    @Test
    fun preemptedDeepFallbackDoesNotRunConnectNetwork() {
        val rig = Rig()
        val wifi = rig.wifi()
        rig.preference = CarWifiInternetPreference.PHONE
        rig.link.suggestEnabled = false
        val inJoin = CountDownLatch(1)
        val releaseJoin = CountDownLatch(1)
        val oldCancelled = AtomicReference<(() -> Boolean)?>()
        rig.link.joinHandler = { _, isCancelled, _, deep ->
            oldCancelled.set(isCancelled)
            inJoin.countDown()
            releaseJoin.await(2, TimeUnit.SECONDS)
            deep?.invoke()
            CarWifiLink.JoinResult.Unavailable
        }
        val oldResult = AtomicReference<CarWifiLink.JoinResult<WifiId>?>()
        val oldDone = CountDownLatch(1)
        Thread {
            oldResult.set(
                rig.joiner.joinCarWifiSpecifier(
                    wifi,
                    allowExistingSystemWifi = false,
                    allowSystemFallback = true,
                    isCancelled = { false },
                ),
            )
            oldDone.countDown()
        }.start()
        assertTrue("旧 specifier 未进入 joinCarPlayNetwork", inJoin.await(2, TimeUnit.SECONDS))

        val newer = Thread { rig.joiner.autoJoinCarWifi(wifi, allowSpecifier = false) }
        newer.start()
        val deadline = System.currentTimeMillis() + 2_000
        while (oldCancelled.get()?.invoke() != true && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("新轮次必须取消旧 specifier 轮次", oldCancelled.get()?.invoke() == true)
        releaseJoin.countDown()

        assertTrue(oldDone.await(2, TimeUnit.SECONDS))
        newer.join(2_000)
        assertEquals(CarWifiLink.JoinResult.Unavailable, oldResult.get())
        assertEquals("被抢占的 deep fallback 不得执行 cmd wifi connect-network", 0, rig.shell.connectCount.get())
        assertFalse(rig.logs.any { it.contains("深度兜底 connect-network 直连") })
        assertFalse(rig.logs.any { it.contains("connect-network 已执行") })
        assertNull(rig.state.shellFallbackCleanupSsid)
    }

    @Test
    fun preemptedImmediateBindPathDoesNotBindReannounceOrReportJoined() {
        val rig = Rig()
        val wifi = rig.wifi()
        rig.link.verified[wifi.ssid] = WifiId("car-net")
        rig.preference = CarWifiInternetPreference.PHONE
        rig.link.suggestEnabled = false
        val liveEntered = CountDownLatch(1)
        val releaseLive = CountDownLatch(1)
        rig.link.onCurrentWifiSsid = {
            liveEntered.countDown()
            releaseLive.await(2, TimeUnit.SECONDS)
            wifi.ssid
        }
        val oldResult = AtomicReference<CarWifiLink.JoinResult<WifiId>?>()
        val oldDone = CountDownLatch(1)
        Thread {
            oldResult.set(
                rig.joiner.joinCarWifiSpecifier(
                    wifi,
                    allowExistingSystemWifi = true,
                    forceRejoin = false,
                    isCancelled = { false },
                ),
            )
            oldDone.countDown()
        }.start()
        assertTrue("旧 specifier 未进入现有 Wi-Fi 复核", liveEntered.await(2, TimeUnit.SECONDS))

        val newer = Thread { rig.joiner.autoJoinCarWifi(wifi, allowSpecifier = false) }
        newer.start()
        newer.join(1_000)
        releaseLive.countDown()

        assertTrue(oldDone.await(2, TimeUnit.SECONDS))
        assertEquals(CarWifiLink.JoinResult.Unavailable, oldResult.get())
        assertEquals("被抢占的立即绑定路径不得 bindVerifiedNetwork", 0, rig.link.bindVerifiedCount.get())
        assertEquals("被抢占的立即绑定路径不得 reannounce", 0, rig.reannounceCount.get())
        assertNull(rig.state.boundCarSsid)
        assertFalse(rig.phases.contains("sc_bound_existing"))
        assertFalse(rig.logs.any { it.contains("系统已连接同一局域网") })
    }

    private fun handoffRequest(
        rig: Rig,
        source: CarWifiHandoffSource,
        ssid: String,
        results: MutableList<Boolean>,
        handoffCancelled: () -> Boolean = { false },
        freshInvite: () -> Boolean = { false },
    ): CarWifiHandoffRequest<WifiId> =
        CarWifiHandoffRequest(
            sourceLabel = "endpoint",
            source = source,
            ssid = ssid,
            accessoryWifi = null,
            cachedWifi = null,
            verifiedCurrentNetwork = null,
            requireCurrentBinding = false,
            pendingEndpoint = null,
            targetCurrent = { true },
            scopeActive = { true },
            retryCancelled = { false },
            handoffCancelled = handoffCancelled,
            freshInvite = freshInvite,
            continueWithNetwork = { results += it },
            releaseHandoff = {},
            clearCachedCredentials = {},
            sleep = { ms -> rig.sleeper.sleep(ms) },
        )

    @Test
    fun deepFallbackCanceledDuringSuccessfulConnectStillRegistersCleanup() {
        val rig = Rig()
        val wifi = rig.wifi()
        rig.preference = CarWifiInternetPreference.PHONE
        rig.link.suggestEnabled = false
        val connectStarted = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        rig.shell.onConnectNetwork = {
            connectStarted.countDown()
            releaseConnect.await(2, TimeUnit.SECONDS)
            // 模拟 connect-network 的真实副作用：命令返回时系统列表已有新建配置。
            rig.shell.listNetworksOutput =
                "Network Id      SSID      Security type\n9  ${wifi.ssid}  wpa2-psk\n"
        }
        val result = AtomicReference<WifiId?>()
        val oldDone = CountDownLatch(1)
        Thread {
            result.set(rig.joiner.specifierDeepFallback(wifi, isCancelled = { false }))
            oldDone.countDown()
        }.start()
        assertTrue("deep fallback 未执行 connect-network", connectStarted.await(2, TimeUnit.SECONDS))

        val newerDone = CountDownLatch(1)
        Thread {
            rig.joiner.autoJoinCarWifi(wifi, allowSpecifier = false, onResult = { newerDone.countDown() })
        }.start()
        assertTrue(newerDone.await(2, TimeUnit.SECONDS))
        releaseConnect.countDown()

        assertTrue(oldDone.await(2, TimeUnit.SECONDS))
        assertNull(result.get())
        assertEquals(
            "connect-network 已成功后即使被抢占也必须登记会话末 netId 清理，且不再写 SSID 级清理（issue #312）",
            null,
            rig.state.shellFallbackCleanupSsid,
        )
        assertTrue("登记证据：日志须说明已按 netId 登记会话末清除", rig.logs.any { it.contains("会话末按 netId 清除") })
        assertTrue(rig.joiner.usesOwnedNetworkCleanup())
        assertTrue(rig.logs.any { it.contains("connect-network 已执行（新增系统网络已登记会话末按 netId 清除）") })
        assertEquals("被抢占后不应继续轮询成功", 0, rig.sleeper.entryCount())
    }

    @Test
    fun silentJoinCanceledDuringSuccessfulConnectStillRegistersIdentityOwnership() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val rig = Rig()
        val wifi = rig.wifi().copy(observation = ReceiverObservation("car-a", 1, 1))
        val connectStarted = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        rig.shell.onConnectNetwork = {
            connectStarted.countDown()
            releaseConnect.await(2, TimeUnit.SECONDS)
            rig.shell.listNetworksOutput =
                "Network Id      SSID      Security type\n" +
                "7               ${wifi.ssid}   wpa2-psk\n"
        }
        val oldResult = AtomicReference<CarWifiLink.JoinResult<WifiId>?>()
        val oldDone = CountDownLatch(1)
        Thread {
            oldResult.set(rig.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a", isCancelled = { false }))
            oldDone.countDown()
        }.start()
        assertTrue("静默入网未执行 connect-network", connectStarted.await(2, TimeUnit.SECONDS))

        val promptDone = CountDownLatch(1)
        Thread {
            rig.joiner.promptSpecifierFailed(wifi, shellReady = true, isCancelled = { false })
            promptDone.countDown()
        }.start()
        assertTrue(promptDone.await(2, TimeUnit.SECONDS))
        rig.shell.listNetworksOutput =
            "Network Id      SSID      Security type\n" +
            "7               ${wifi.ssid}   wpa2-psk\n"
        releaseConnect.countDown()

        assertTrue(oldDone.await(2, TimeUnit.SECONDS))
        assertEquals(CarWifiLink.JoinResult.Unavailable, oldResult.get())
        assertTrue(
            "connect-network 成功后的身份所有权登记不得因抢占丢失",
            rig.logs.any { it.contains("WIFI: [身份] 已登记 1 个 App 自建 Wi-Fi 配置") },
        )
    }

    @Test
    fun deferredAskHandoffBackgroundReusesDispatchRoundAndDoesNotCancelNewerJoin() {
        fun runCase(
            expectedBackground: String,
            configure: (Rig) -> Unit,
        ) {
            val rig = Rig()
            val wifi = rig.wifi()
            configure(rig)
            val results = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
            rig.deferBackground = true
            assertTrue(
                rig.joiner.dispatchHandoff(
                    handoffRequest(rig, CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, results),
                ),
            )
            val queued = rig.pendingBackgrounds.poll()
            assertNotNull("ASK 动作未提交后台任务", queued)
            assertEquals(expectedBackground, queued!!.first)
            rig.deferBackground = false

            rig.preference = CarWifiInternetPreference.PHONE
            rig.link.suggestEnabled = true
            val newerJoined = AtomicReference<Boolean?>()
            val newerDone = CountDownLatch(1)
            Thread {
                rig.joiner.autoJoinCarWifi(wifi, onResult = {
                    newerJoined.set(it)
                    newerDone.countDown()
                })
            }.start()
            assertTrue("新轮次未进入建议等待", rig.sleeper.awaitEntryCount(1, 2_000))

            val bgDone = CountDownLatch(1)
            Thread {
                try {
                    queued.second()
                } finally {
                    bgDone.countDown()
                }
            }.start()
            assertTrue(bgDone.await(2, TimeUnit.SECONDS))
            assertEquals("旧 ASK 后台任务不得弹窗", 0, rig.asks.get())
            assertTrue("旧 ASK 后台任务应以失败结束", results.contains(false))
            assertFalse(
                "旧 ASK 后台任务不得用新建 generation 取消新轮次",
                newerDone.await(150, TimeUnit.MILLISECONDS),
            )

            rig.link.verified[wifi.ssid] = WifiId("car-net")
            rig.sleeper.releaseAllAndStopBlocking()
            assertTrue("新轮次应继续完成入网", newerDone.await(2, TimeUnit.SECONDS))
            assertEquals(true, newerJoined.get())
        }

        runCase("wifi-confirm-current") { rig ->
            rig.shell.statusSsid = null
            rig.link.existingWifi = true
        }
        runCase("wifi-manual-known") { rig ->
            rig.link.onCurrentWifiSsid = { "Office-WiFi" }
        }
    }

    @Test
    fun ensureWifiEnabledSilentlyDoesNotMutateAfterCancelDuringStatusQuery() {
        val rig = Rig()
        rig.shell.enabled = false
        var cancelled = false
        rig.shell.onStatus = { cancelled = true }
        assertFalse(rig.joiner.ensureWifiEnabledSilently(isCancelled = { cancelled }))
        assertEquals("取消后不得执行 set-wifi-enabled", 0, rig.shell.setWifiEnabledCount.get())
    }

    @Test
    fun discoveryRecoveryCannotPreemptANewerOrCancelledJoin() {
        val gate = WifiJoinRoundGate()
        val first = gate.begin()
        val newer = gate.begin()
        assertTrue(gate.beginHandoff(null, first.generation).first.isCancelled)
        assertEquals(newer, gate.current())
        assertFalse(newer.isCancelled)
        gate.cancel()
        assertTrue(gate.beginHandoff(null, newer.generation).first.isCancelled)
        assertEquals(newer, gate.current())
        val live = gate.begin()
        val replacement = gate.beginHandoff(null, live.generation).first
        assertFalse(replacement.isCancelled)
        assertEquals(replacement, gate.current())
    }

    @Test
    fun gatePreemptsGenerationAndKeepsLatestTokenActive() {
        val gate = WifiJoinRoundGate()
        val first = gate.begin()
        assertFalse(first.isCancelled)
        val second = gate.begin()
        assertTrue("新 generation 必须取消旧令牌", first.isCancelled)
        assertFalse(second.isCancelled)
        assertTrue(second.generation > first.generation)
        gate.cancel()
        assertTrue(second.isCancelled)
    }

    @Test
    fun temporaryPathNeverHoldsBindLockAcrossServiceWaitOrForget() {
        val rig = Rig()
        rig.preference = CarWifiInternetPreference.PHONE
        rig.temporaryExperimentEnabled = true
        rig.link.suggestEnabled = false
        rig.shell.statusSsid = "Office-WiFi"
        val header = "Network Id      SSID      Security type\n"
        rig.shell.listNetworksOutput = header + "77  DIRECT-BMW  wpa2-psk\n"
        rig.sleeper.lockWatch = rig.lock
        rig.temporaryJoinHandler = { _, _, _, _ ->
            CarWifiTemporaryJoinResult.Created(77)
        }
        var statusUnderLock = false
        rig.shell.onStatus = { if (Thread.holdsLock(rig.lock)) statusUnderLock = true }
        val wifi = rig.wifi()
        val done = CountDownLatch(1)
        val joined = AtomicReference<Boolean?>()
        Thread {
            rig.joiner.autoJoinCarWifi(wifi, onResult = {
                joined.set(it)
                done.countDown()
            })
        }.start()
        assertTrue("临时路径未进入 waitForCarSsid 睡眠", rig.sleeper.awaitEntryCount(1, 2_000))

        val lockAcquired = CountDownLatch(1)
        Thread {
            synchronized(rig.lock) { lockAcquired.countDown() }
        }.apply {
            isDaemon = true
            start()
        }
        assertTrue("临时等待期间持有 wifiBindLock", lockAcquired.await(500, TimeUnit.MILLISECONDS))

        rig.link.verified[wifi.ssid] = WifiId("car-temp")
        rig.shell.statusSsid = wifi.ssid
        rig.sleeper.releaseAllAndStopBlocking()
        assertTrue("临时入网未完成", done.await(2, TimeUnit.SECONDS))
        assertEquals(true, joined.get())
        assertFalse("睡眠/轮询期间不得持有 wifiBindLock", rig.sleeper.heldLockObserved.get())
        assertFalse("status 查询不得在 wifiBindLock 内执行", statusUnderLock)
        assertFalse("UserService 调用不得在 wifiBindLock 内执行", rig.temporaryHeldLockFlags.contains("join"))
        assertEquals("成功临时绑定必须带保活", 1, rig.bindKeepAliveCount.get())

        var listUnderLock = false
        rig.shell.onListNetworks = { if (Thread.holdsLock(rig.lock)) listUnderLock = true }
        rig.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertFalse("会话末 list-networks 不得在 wifiBindLock 内执行", listUnderLock)
        assertFalse("会话末 forget 不得在 wifiBindLock 内执行", rig.temporaryHeldLockFlags.contains("forget"))
        assertEquals(1, rig.temporaryForgetCalls.get())
    }

    @Test
    fun newRoundPreemptsBlockedTemporaryWaitWithoutStaleBindAndKeepsCleanup() {
        val rig = Rig()
        rig.preference = CarWifiInternetPreference.PHONE
        rig.temporaryExperimentEnabled = true
        rig.shell.statusSsid = "Office-WiFi"
        val header = "Network Id      SSID      Security type\n"
        rig.shell.listNetworksOutput = header + "100  DIRECT-BMW  wpa2-psk\n"
        rig.temporaryJoinHandler = { _, _, _, _ -> CarWifiTemporaryJoinResult.Created(100) }
        val wifi = rig.wifi()
        val oldJoined = AtomicReference<Boolean?>()
        val oldDone = CountDownLatch(1)
        Thread {
            rig.joiner.autoJoinCarWifi(wifi, onResult = {
                oldJoined.set(it)
                oldDone.countDown()
            })
        }.start()
        assertTrue("旧临时轮次未进入等待", rig.sleeper.awaitEntryCount(1, 2_000))

        // 非阻塞新轮次：关闭实验走普通 PHONE 建议并立即绑定成功；旧轮次不得占锁阻塞它。
        rig.temporaryExperimentEnabled = false
        rig.link.verified[wifi.ssid] = WifiId("new-net")
        val newJoined = AtomicReference<Boolean?>()
        val newDone = CountDownLatch(1)
        Thread {
            rig.joiner.autoJoinCarWifi(wifi, onResult = {
                newJoined.set(it)
                newDone.countDown()
            })
        }.start()
        assertTrue("旧临时轮次阻塞了新轮次", newDone.await(2, TimeUnit.SECONDS))
        assertEquals(true, newJoined.get())

        rig.sleeper.releaseAllAndStopBlocking()
        assertTrue("被抢占的旧临时轮次未退出", oldDone.await(2, TimeUnit.SECONDS))
        assertEquals("被抢占的旧轮次不得报告成功/覆盖新绑定", false, oldJoined.get())
        assertEquals(WifiId("new-net"), rig.link.currentNetwork)
        assertEquals(wifi.ssid, rig.state.boundCarSsid)
        assertTrue(
            "服务创建 netId 的副作用即使随后被抢占也必须登记所有权",
            rig.logs.any { it.contains("已登记本应用创建的临时 Wi-Fi（netId=100") },
        )
        assertEquals("被抢占后仍应清理本次创建的临时 netId", 1, rig.temporaryForgetCalls.get())
        assertFalse(rig.temporaryHeldLockFlags.contains("join"))
        assertFalse(rig.temporaryHeldLockFlags.contains("forget"))
    }

    @Test
    fun temporaryCmdFallbackCanceledAfterSuccessfulConnectStillRegistersAndCleansOwnedNetId() {
        val rig = Rig()
        rig.preference = CarWifiInternetPreference.PHONE
        rig.temporaryExperimentEnabled = true
        rig.shell.statusSsid = "Office-WiFi"
        val header = "Network Id      SSID      Security type\n"
        rig.shell.listNetworksOutput = header
        rig.temporaryJoinHandler = { _, _, _, _ ->
            CarWifiTemporaryJoinResult.Unavailable("configured_networks_unavailable")
        }
        val connectStarted = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        var connectHeldLock = false
        rig.shell.onConnectNetwork = {
            if (Thread.holdsLock(rig.lock)) connectHeldLock = true
            connectStarted.countDown()
            releaseConnect.await(2, TimeUnit.SECONDS)
            rig.shell.listNetworksOutput = header + "55  DIRECT-BMW  wpa2-psk\n"
            rig.shell.statusSsid = "DIRECT-BMW"
        }
        val wifi = rig.wifi()
        val oldJoined = AtomicReference<Boolean?>()
        val oldDone = CountDownLatch(1)
        Thread {
            rig.joiner.autoJoinCarWifi(wifi, onResult = {
                oldJoined.set(it)
                oldDone.countDown()
            })
        }.start()
        assertTrue("cmd 兜底未执行 connect-network", connectStarted.await(2, TimeUnit.SECONDS))

        rig.temporaryExperimentEnabled = false
        rig.link.verified[wifi.ssid] = WifiId("new-net")
        val newDone = CountDownLatch(1)
        Thread {
            rig.joiner.autoJoinCarWifi(wifi, onResult = { newDone.countDown() })
        }.start()
        assertTrue("新轮次被旧 cmd 兜底阻塞", newDone.await(2, TimeUnit.SECONDS))
        releaseConnect.countDown()
        assertTrue(oldDone.await(2, TimeUnit.SECONDS))
        assertEquals(false, oldJoined.get())
        assertFalse("cmd connect-network 不得在 wifiBindLock 内执行", connectHeldLock)
        assertTrue(
            "connect-network 成功后即使被抢占也必须登记清理",
            rig.logs.any { it.contains("已登记本应用创建的临时 Wi-Fi（netId=55") },
        )
        assertTrue(
            "cmd 来源不先询问 UserService，直接执行 cmd forget 清理",
            rig.temporaryForgetCalls.get() == 0,
        )
        assertEquals("成功副作用必须继续登记并尝试 cmd 清理", listOf("55"), rig.shell.forgetTargets.toList())
        assertEquals("被抢占的旧轮次不得覆盖新绑定", WifiId("new-net"), rig.link.currentNetwork)
    }

    @Test
    fun cleanupResetsGuardAfterSuccessAndRemovesStaleRecheckEntries() {
        val rig = Rig()
        rig.preference = CarWifiInternetPreference.PHONE
        rig.temporaryExperimentEnabled = true
        rig.link.suggestEnabled = false
        val wifi = rig.wifi()
        val header = "Network Id      SSID      Security type\n"

        fun joinTemporary(netId: Int): WifiId {
            rig.link.currentNetwork = null
            rig.state.boundCarSsid = null
            rig.shell.statusSsid = "Office-WiFi"
            val net = WifiId("net-$netId")
            rig.link.verified[wifi.ssid] = net
            rig.temporaryJoinHandler = { _, _, _, _ ->
                rig.shell.statusSsid = wifi.ssid
                CarWifiTemporaryJoinResult.Created(netId)
            }
            val joined = AtomicReference<Boolean?>()
            rig.joiner.autoJoinCarWifi(wifi, onResult = { joined.set(it) })
            assertEquals(true, joined.get())
            rig.shell.listNetworksOutput = header + "$netId  ${wifi.ssid}  wpa2-psk\n"
            return net
        }

        joinTemporary(100)
        var listUnderLock = false
        rig.shell.onListNetworks = { if (Thread.holdsLock(rig.lock)) listUnderLock = true }
        rig.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(1, rig.temporaryForgetCalls.get())
        assertFalse(listUnderLock)

        // 成功清理后 guard 必须复位：新登记的临时 netId 仍能被下一次会话末清理。
        joinTemporary(101)
        rig.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(2, rig.temporaryForgetCalls.get())

        // 首次列表通过、forget 前复核列表发现 netId 被用户复用：必须移除登记，不得卡住后续清理。
        joinTemporary(102)
        val forgetsBefore = rig.temporaryForgetCalls.get()
        var listCall = 0
        rig.shell.onListNetworks = {
            listCall++
            when (listCall) {
                1 -> rig.shell.listNetworksOutput = header + "102  ${wifi.ssid}  wpa2-psk\n"
                else -> rig.shell.listNetworksOutput = header + "102  UserHome  wpa2-psk\n"
            }
        }
        rig.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals("复核发现复用后不得 forget", forgetsBefore, rig.temporaryForgetCalls.get())
        assertTrue(rig.logs.any { it.contains("移除登记并跳过") })

        // 登记已被移除：恢复同名同安全行后再次清理也不得删除该 netId。
        rig.shell.onListNetworks = null
        rig.shell.listNetworksOutput = header + "102  ${wifi.ssid}  wpa2-psk\n"
        rig.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals("复核失败的 entry 必须移除而非保留", forgetsBefore, rig.temporaryForgetCalls.get())
    }
}
