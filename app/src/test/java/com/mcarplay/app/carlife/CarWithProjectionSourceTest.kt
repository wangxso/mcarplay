package com.mcarplay.app.carlife

import com.mcarplay.app.media.SourceAudioChannel
import com.mcarplay.app.media.SourceAudioEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** S1（Issue #205）：CarWith 音频事件到统一投影契约的映射保持字段与通道语义。 */
class CarWithProjectionSourceTest {
    @Test
    fun initMapsToTypedFormatEvent() {
        val mapped = CarLifeAudioEvent.Init(48_000, 2, 16).toSourceAudioEvent(CarLifeChannel.MEDIA)

        assertEquals(SourceAudioChannel.MEDIA, mapped.channel)
        assertTrue(mapped is SourceAudioEvent.Format)
        mapped as SourceAudioEvent.Format
        assertEquals(48_000, mapped.sampleRate)
        assertEquals(2, mapped.channels)
        assertEquals(16, mapped.bitsPerSample)
    }

    @Test
    fun pcmRoundTripsWithoutCopyingPayload() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val mapped = CarLifeAudioEvent.Pcm(pcm, 44_100, 1).toSourceAudioEvent(CarLifeChannel.TTS)

        mapped as SourceAudioEvent.Pcm
        assertArrayEquals(pcm, mapped.littleEndian)
        assertEquals(SourceAudioChannel.TTS, mapped.channel)
        assertEquals(CarLifeChannel.TTS, mapped.channel.toCarLifeChannel())

        val back = mapped.toCarLifeAudioEvent() as CarLifeAudioEvent.Pcm
        assertArrayEquals(pcm, back.littleEndian)
        assertEquals(44_100, back.sampleRate)
        assertEquals(1, back.channels)
    }

    @Test
    fun stopMapsToEndedAndVoiceChannel() {
        val mapped = CarLifeAudioEvent.Stop(0x1234).toSourceAudioEvent(CarLifeChannel.VOICE)

        mapped as SourceAudioEvent.Ended
        assertEquals(SourceAudioChannel.VOICE, mapped.channel)
        assertEquals(0x1234, mapped.kind)
        assertEquals(CarLifeChannel.VOICE, mapped.channel.toCarLifeChannel())
    }
}
