package com.mcarplay.app.carlife

import android.app.Application
import com.mcarplay.app.media.ProjectionOutput
import com.mcarplay.app.media.ProjectionSource
import com.mcarplay.app.media.SourceAudioChannel
import com.mcarplay.app.media.SourceAudioEvent
import java.util.concurrent.atomic.AtomicReference

/**
 * CarWith 的 [ProjectionSource] 适配器（S1，Issue #205）。
 *
 * 真实 CarWith 仍由 [CarLifeSession] 负责七口连接、握手、解析与反控；本类只把会话回调翻译成
 * 统一媒体源契约，并把接收端反向操作转回会话。会话结束仍由 [ProjectionOutput.onEnded] 上报，
 * 由编排层按源租约判断是当前轮还是旧轮迟到回调。
 */
internal class CarWithProjectionSource(
    application: Application,
    requestedVideoSize: Pair<Int, Int>?,
    preferVehicleResolution: Boolean,
    log: (String) -> Unit,
    enableCarLifeHud: Boolean = false,
    onHudGuidance: (CarLifeSession, CarLifeHudCue?) -> Unit = { _, _ -> },
    preferPhoneMic: Boolean = false,
) : ProjectionSource {
    private val output = AtomicReference<ProjectionOutput?>()

    lateinit var session: CarLifeSession
        private set

    init {
        session =
            CarLifeSession(
                application = application,
                onAccessUnit = { unit -> output.get()?.onVideoFrame(unit.toExternalVideoFrame()) },
                onEnded = { reason -> output.get()?.onEnded(reason) },
                onAudioEvent = { channel, event -> output.get()?.onAudioEvent(event.toSourceAudioEvent(channel)) },
                log = log,
                requestedVideoSize = requestedVideoSize,
                preferVehicleResolution = preferVehicleResolution,
                launchStrategy = CarLifeLaunchStrategy.COMPATIBLE,
                onReturnToCar = { output.get()?.onReturnToCar() },
                enableCarLifeHud = enableCarLifeHud,
                onHudGuidance = { cue -> onHudGuidance(session, cue) },
                preferPhoneMic = preferPhoneMic,
            )
    }

    override val displayWidth: Int get() = session.videoWidth

    override val displayHeight: Int get() = session.videoHeight

    override val isVideoRunning: Boolean get() = session.isVideoRunning()

    override fun attach(output: ProjectionOutput): Boolean = this.output.compareAndSet(null, output) || this.output.get() === output

    override fun detach() {
        output.set(null)
    }

    override fun requestKeyFrame(): Boolean = session.requestKeyFrame()

    override fun sendTouch(
        x: Int,
        y: Int,
        down: Boolean,
    ): Boolean = session.sendTouch(x, y, down)

    override fun sendHardKey(keyCode: Int): Boolean = session.sendHardKey(keyCode)

    override fun setNightMode(night: Boolean): Boolean = session.setNightMode(night)

    override fun stop() {
        detach()
        session.stop()
    }
}

internal fun CarLifeAudioEvent.toSourceAudioEvent(channel: CarLifeChannel): SourceAudioEvent =
    when (this) {
        is CarLifeAudioEvent.Init ->
            SourceAudioEvent.Format(
                channel = channel.toSourceAudioChannel(),
                sampleRate = sampleRate,
                channels = channels,
                bitsPerSample = bitsPerSample,
            )

        is CarLifeAudioEvent.Pcm ->
            SourceAudioEvent.Pcm(
                channel = channel.toSourceAudioChannel(),
                littleEndian = littleEndian,
                sampleRate = sampleRate,
                channels = channels,
            )

        is CarLifeAudioEvent.Stop ->
            SourceAudioEvent.Ended(
                channel = channel.toSourceAudioChannel(),
                kind = kind,
            )
    }

internal fun SourceAudioEvent.toCarLifeAudioEvent(): CarLifeAudioEvent =
    when (this) {
        is SourceAudioEvent.Format -> CarLifeAudioEvent.Init(sampleRate, channels, bitsPerSample)
        is SourceAudioEvent.Pcm -> CarLifeAudioEvent.Pcm(littleEndian, sampleRate, channels)
        is SourceAudioEvent.Ended -> CarLifeAudioEvent.Stop(kind)
    }

internal fun SourceAudioChannel.toCarLifeChannel(): CarLifeChannel =
    when (this) {
        SourceAudioChannel.MEDIA -> CarLifeChannel.MEDIA
        SourceAudioChannel.TTS -> CarLifeChannel.TTS
        SourceAudioChannel.VOICE -> CarLifeChannel.VOICE
    }

internal fun CarLifeChannel.toSourceAudioChannel(): SourceAudioChannel =
    when (this) {
        CarLifeChannel.MEDIA -> SourceAudioChannel.MEDIA
        CarLifeChannel.TTS -> SourceAudioChannel.TTS
        CarLifeChannel.VOICE -> SourceAudioChannel.VOICE
        else -> throw IllegalArgumentException("CarLife channel $this is not an audio channel")
    }
