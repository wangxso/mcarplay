package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4a-2a-2：join 分派与网络回调由 runner 编排，控制器保留请求装配与媒体续体。 */
class Phase4a2a2SourceContractTest {
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }

    private val runner: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptRunner.kt").readText()).code
    }

    private val endpointBody: String by lazy { functionBody(controller, "private fun onCarPlayEndpoint(") }

    @Test
    fun controllerOnlyDispatchesThroughTheRunnerAndKeepsTheMediaContinuation() {
        val eventWiring =
            KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptEventWiring.kt").readText()).code
        requireOrder(
            endpointBody,
            "fun startPreparedAttempt(facts: AttemptRunFacts) {",
            "Bg.run(",
            "attemptEventWiring.wire(",
            "return attemptRunner.joinWifi(attempt, ::startPreparedAttempt)",
        )
        assertTrue("EventCommandRouter 构造必须留在 AttemptEventWiring", eventWiring.contains("EventCommandRouter("))
        assertEquals(
            "onCarPlayEndpoint 只能调用一次 runner join",
            1,
            Regex("""attemptRunner\.joinWifi\(""").findAll(endpointBody).count(),
        )
        listOf(
            "carWifiJoiner.dispatchHandoff(",
            "ConnectionMilestone.WIFI_JOINED",
            "DiagnosticCode.WIFI_JOIN_FAILED",
            "completePendingOrRelease(",
            "wifiHandoffGuard.runIfActive(",
            "continueWithNetwork",
        ).forEach { moved ->
            assertFalse("join 回调不得回流到 onCarPlayEndpoint：$moved", endpointBody.contains(moved))
        }
        assertFalse(
            "handoffCancelled 已由 runner/port 直接调用，不得恢复局部 helper",
            endpointBody.contains("fun handoffCancelled()"),
        )
        assertFalse("4a-2b 前不得把媒体启动迁入 runner", runner.contains("Bg.run("))
    }

    @Test
    fun joinPortKeepsTheExactRequestWiringAndCallbackOwnership() {
        val dispatch = functionBody(controller, "private fun dispatchJoinHandoff(")
        requireOrder(
            dispatch,
            "endpoint.hasCompleteWifiCredentials -> WifiCredentialSource.ACCESSORY",
            "endpoint.wifiCredentialSource == WifiCredentialSource.KNOWN_SSID -> WifiCredentialSource.KNOWN_SSID",
            "wifiCredentialCache.lookup(targetBinding, endpoint.ssid)",
            "endpoint.accessoryWifiOrNull()",
            "return carWifiJoiner.dispatchHandoff(",
            "WifiCredentialSource.ACCESSORY -> CarWifiHandoffSource.ACCESSORY",
            "WifiCredentialSource.KNOWN_SSID -> CarWifiHandoffSource.KNOWN_SSID",
        )
        listOf(
            "targetCurrent = { scope.isCurrent }",
            "scopeActive = { scope.isActive }",
            "retryCancelled = { !scope.isActive || appContext?.let(AutoConnectPrefs::enabled) != true }",
            "handoffCancelled = { connectionSession.handoffCancelled(attempt) }",
            "sleep = { millis -> scope.sleep(millis) }",
            "awaitLatch = { latch, millis -> scope.await(latch, millis) }",
            "continueWithNetwork = onResult",
            "releaseHandoff = { releaseHandoffOwnership(endpoint.observation) }",
            "val cachedWifiConfig = cachedLookup.configuration?.copy(observation = endpoint.observation)",
            "val joinWifi = accessoryWifiConfig ?: cachedWifiConfig?.takeUnless { cachedLookup.stale || endpointChanged }",
            "cachedWifi = cachedWifiConfig",
            "earlyJoin = joinWifi?.let { activeReceiverObservations.wifiJoin(it) }",
            "manualConnection = { manualWifiRound == connectionSession.roundToken() }",
            "activeReceiverObservations.startWifiJoin(joinWifi, proposed, retryOf, retryBroadcast = false)",
        ).forEach { line ->
            assertTrue("join 请求缺少原接线：$line", dispatch.contains(line))
        }

        val finish = functionBody(controller, "private fun finishFailedJoinHandoff(")
        requireOrder(
            finish,
            "completePendingOrRelease(endpoint)",
            "appendLog(",
            "onCarPlayEndpoint(",
            "claimLease = late.claimLease,",
            "} else {",
            "cancelJoinClaim(attempt)",
        )
        val prepare = functionBody(controller, "private fun prepareAttemptDiscovery(")
        requireOrder(
            prepare,
            "wifiHandoffGuard.runIfActive({ connectionSession.handoffCancelled(attempt) })",
            "ctrlAdvertiser?.ensureForNetwork(",
            "endpointBrowser?.restart()",
        )
    }

    @Test
    fun callbackAndProactiveWifiLossClearInviteEvidenceBeforeWakingTheAttempt() {
        requireOrder(
            functionBody(controller, "private fun ensureSessionObjects("),
            "connector.onNetworkLost",
            "it.id == attemptId",
            "stopOnWifiLoss(affected, ssid)",
        )
        requireOrder(
            functionBody(controller, "private fun prepareAttemptDiscovery("),
            "claimNetwork(attempt.diagnosticAttempt)",
            "if (network == null)",
            "stopOnWifiLoss(attempt.scope, attempt.input.endpoint.ssid)",
        )
        requireOrder(
            functionBody(controller, "private fun networkForPairing("),
            "networkFor(attempt.diagnosticAttempt)",
            "if (network == null) stopOnWifiLoss(attempt.scope, attempt.input.endpoint.ssid)",
        )
        requireOrder(
            functionBody(controller, "private fun stopOnWifiLoss("),
            "attemptRegistry.activeScope() !== affected",
            "affected.claimWifiLoss()",
            "ui.phase(t(R.string.sc_hotspot_lost, ssid))",
            "ui.hint { t(R.string.sc_hotspot_lost_hint, ssid) }",
            "ctrlAdvertiser?.resetInviteCount()",
            "ctrlInviteEvidence = null",
            "endpointBrowser?.resetCache()",
            "affected.stopDiscoveryOnWifiLoss(",
        )
    }

    @Test
    fun credentialJoinDefersWhileCurrentAttemptHoldsUsableWifiClaim() {
        val join = functionBody(controller, "private fun startWifiCredentialJoin(")
        requireOrder(
            join,
            "val streaming = videoSender?.isRunning == true",
            "val activeClaimed =",
            "attemptRegistry",
            ".activeScope()",
            "wifiConnector?.networkFor(it.id)",
            "if (streaming || activeClaimed) {",
            "return",
            "activeReceiverObservations.startCredentialJoin(",
            "automaticRetry = appContext?.let(AutoConnectPrefs::enabled) == true",
            "manualConnection = manualWifiRound == sessionRound",
            "isCancelled = ::cancelled",
            "hasLiveBinding = { carWifiJoiner.hasLiveBinding(wifi, wifiCacheBinding(observation)) }",
            "if (shared !== join)",
            "return@synchronized pendingStartSessionEndpoint.get()",
            "autoJoinCarWifi(",
            "earlyJoin = join",
        )
    }

    @Test
    fun runnerOwnsProtocolJoinCallbacksAndSynchronousReturn() {
        val join = functionBody(runner, "fun joinWifi(")
        requireOrder(
            join,
            "join.dispatch(attempt) { bound ->",
            "onJoinResult(attempt, bound, onNetworkReady)",
            "if (!dispatched) join.cancelClaim(attempt)",
            "return dispatched",
        )

        val callback = functionBody(runner, "private fun onJoinResult(")
        requireOrder(
            callback,
            "if (!bound || session.handoffCancelled(attempt))",
            "output.abandon(attempt.diagnosticAttempt, !scope.isActive, DiagnosticCode.WIFI_JOIN_FAILED)",
            "val joinCode = output.currentCode(attempt.diagnosticAttempt)",
            "join.reportJoinFailure(attempt)",
            "join.recoverHandoff(attempt, joinCode)",
            "lifecycle.releaseHandoff(attempt)",
            "join.finishFailedJoin(attempt)",
            "ConnectionMilestone.WIFI_JOINED",
            "ConnectionStage.DISCOVERY",
            "join.prepareDiscovery(attempt)",
            "join.cancelClaim(attempt)",
            "onNetworkReady(AttemptRunFacts())",
        )
    }

    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "找不到函数：$signature" }
        val paramsOpen = source.indexOf('(', start)
        check(paramsOpen >= 0) { "$signature 缺少参数列表" }
        var depth = 0
        var i = paramsOpen
        while (i < source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) break
                }
            }
            i++
        }
        check(depth == 0) { "$signature 参数列表未闭合" }
        val open = source.indexOf('{', i)
        val equals = source.indexOf('=', i)
        if (equals >= 0 && (open < 0 || equals < open)) {
            val blockEnd = source.indexOf("\n\n", equals).let { if (it < 0) source.length else it }
            return source.substring(equals, blockEnd).trim()
        }
        check(open > i) { "$signature 缺少函数体" }
        var braces = 0
        var cursor = open
        while (cursor < source.length) {
            when (source[cursor]) {
                '{' -> braces++
                '}' -> {
                    braces--
                    if (braces == 0) return source.substring(open, cursor + 1)
                }
            }
            cursor++
        }
        error("$signature 函数体未闭合")
    }

    private fun requireOrder(
        source: String,
        vararg fragments: String,
    ) {
        val normalized = source.replace(Regex("\\s+"), " ")
        var cursor = -1
        fragments.forEach { fragment ->
            val at = normalized.indexOf(fragment.replace(Regex("\\s+"), " "), cursor + 1)
            assertTrue("找不到或顺序错误：$fragment", at > cursor)
            cursor = at
        }
    }
}
