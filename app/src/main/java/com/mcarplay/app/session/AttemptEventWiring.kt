package com.mcarplay.app.session

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.input.HidCalibrationResult
import com.mcarplay.app.input.RawHidFrame
import com.mcarplay.app.video.VideoSender

internal interface AttemptEventDashboard : EventCommandRouter.TouchTarget {
    fun key(keyCode: Int)
}

internal interface AttemptEventCarLife : EventCommandRouter.TouchTarget {
    fun sendHardKey(keyCode: Int): Boolean
}

/**
 * AirPlay 事件通道与 [EventCommandRouter] 的单轮装配器。
 *
 * 将控制器原有的 `EventCommandRouter` 适配器装配与事件通道注册收口到 `session/`，
 * 每次连接只构造一个实例并通过窄端口活读动态资源，不缓存跨轮状态。
 */
internal class AttemptEventWiring(
    private val connectEventChannel: (
        AirPlayClient,
        ByteArray?,
        AirPlayClient.SetupInfo,
        (Map<*, *>) -> AirPlayClient.EventReply?,
    ) -> Unit = {
            client,
            sessionKey,
            setup,
            onCommand,
        ->
        client.connectEventChannel(sessionKey, setup, onCommand)
    },
) {
    fun wire(
        scope: AttemptScope,
        setup: AirPlayClient.SetupInfo,
        client: AirPlayClient,
        sessionKey: ByteArray?,
        isStaleClient: () -> Boolean,
        counters: EventCommandRouter.EventCounters,
        nowUptimeMillis: () -> Long,
        useDashboard: Boolean,
        currentDashboard: () -> AttemptEventDashboard?,
        currentCarLife: () -> AttemptEventCarLife?,
        currentVideoSender: () -> VideoSender?,
        audioEnabled: () -> Boolean,
        audioStreamRunning: () -> Boolean,
        resolveScreenReturnRebuild: (Boolean) -> Boolean,
        appendLog: (String) -> Unit,
        routeCarMediaKey: (Int, String) -> Unit,
        routeCarNavigationKey: (Int) -> Unit,
        onModesReplied: (String) -> Unit = {},
        enqueueModesAssert: (String, Boolean, Boolean, Boolean) -> Unit,
        runBackground: (String, () -> Unit) -> Unit,
        retryAudioAfterClaimReturned: () -> Unit,
        rebuildAudioAfterBorrowReturned: () -> Unit = {},
        onTouchSent: () -> Unit,
        onNightModeChanged: (Boolean) -> Unit,
        hidCalibration: ((RawHidFrame) -> HidCalibrationResult)? = null,
        lastMediaPcmAtMs: () -> Long = { 0L },
    ): EventCommandRouter {
        // 每通道一个 router；媒体键边沿与旧轮隔离。
        val eventCommandRouter =
            EventCommandRouter(
                scope = scope,
                setup = setup,
                isStaleClient = isStaleClient,
                client =
                    object : EventCommandRouter.EventClient {
                        override val modes = client.modes

                        override fun onIapEventBytes(data: ByteArray) = client.onIapEventBytes(data)
                    },
                counters = counters,
                nowUptimeMillis = nowUptimeMillis,
                output =
                    object : EventCommandRouter.EventOutput {
                        override fun appendLog(line: String) = appendLog(line)

                        override fun routeCarMediaKey(
                            keyCode: Int,
                            label: String,
                        ) = routeCarMediaKey(keyCode, label)

                        override fun injectNavigationKey(keyCode: Int) {
                            if (useDashboard) {
                                currentDashboard()?.key(keyCode)
                            } else {
                                routeCarNavigationKey(keyCode)
                            }
                        }

                        override fun onSiriButtonPressed() {
                            val sent =
                                currentCarLife()?.sendHardKey(CarLifeProtocol.HARD_KEY_VR_START) == true
                            appendLog(
                                "EVENT: 方向盘语音键 → CarLife VR_START " +
                                    if (sent) "已发送" else "未发送",
                            )
                        }

                        override fun onModesReplied(reason: String) = onModesReplied(reason)

                        override fun enqueueModesAssert(
                            reason: String,
                            requestKeyFrame: Boolean,
                            retakeScreen: Boolean,
                            rebuildStream: Boolean,
                        ) = enqueueModesAssert(reason, requestKeyFrame, retakeScreen, rebuildStream)

                        override fun runBackground(
                            name: String,
                            task: () -> Unit,
                        ) = runBackground(name, task)

                        override fun retryAudioAfterClaimReturned() = retryAudioAfterClaimReturned()

                        override fun rebuildAudioAfterBorrowReturned() = rebuildAudioAfterBorrowReturned()

                        override fun onTouchSent() = onTouchSent()

                        override fun onNightModeChanged(nightMode: Boolean) = onNightModeChanged(nightMode)
                    },
                currentVideoSender = {
                    currentVideoSender()?.let { sender ->
                        object : EventCommandRouter.KeyFrameSender {
                            override fun requestKeyFrame(): Boolean = sender.requestKeyFrame()

                            override val lastReceiverRequestIdrGapMs: Long?
                                get() = sender.lastReceiverRequestIdrGapMs

                            override val isExternalPassthrough: Boolean
                                get() = sender.isExternalPassthrough

                            override val isTranscoding: Boolean
                                get() = sender.isTranscoding
                        }
                    }
                },
                currentTouchTarget = {
                    if (useDashboard) {
                        currentDashboard()
                    } else {
                        currentCarLife()
                    }
                },
                audioEnabled = audioEnabled,
                audioStreamRunning = audioStreamRunning,
                mediaRockerUuid = if (useDashboard) null else client.receiverCompatibility().mediaRockerUuid,
                lastMediaPcmAtMs = lastMediaPcmAtMs,
                resolveScreenReturnRebuild = resolveScreenReturnRebuild,
                hidCalibration = hidCalibration,
            )
        connectEventChannel(client, sessionKey, setup) { command ->
            eventCommandRouter.onCommand(command)
        }
        return eventCommandRouter
    }
}
