package com.mcarplay.app.carlife

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeHudSourceTest {
    @Test
    fun moduleQueryIsOneShotAndUnsolicitedOrUnsupportedResponsesDoNotEnableIt() {
        val source = CarLifeHudSource()
        assertArrayEquals(byteArrayOf(8, 1, 18, 2, 8, 0), CarLifeHudSource.moduleRequest())
        assertNull(source.acceptCapabilities(capability()))
        source.receiveTurn(turn())
        assertNull(source.cue)
        assertTrue(source.beginQuery())
        assertFalse(source.beginQuery())
        assertEquals(false, source.acceptCapabilities(capability(supported = false)))
        assertNull(source.acceptCapabilities(capability()))
        source.receiveTurn(turn())
        assertNull(source.cue)
    }

    @Test
    fun completeTurnUsesSegmentRemainingNotSegmentTotalAndClearsOnStop() {
        val source = CarLifeHudSource()
        assertTrue(source.beginQuery())
        assertEquals(true, source.acceptCapabilities(capability()))
        source.receiveTurn(turn())
        assertEquals(CarLifeHudCue(turn = 7, meters = 35), source.cue)
        assertEquals(1, source.cue?.carPlayManeuver())
        source.receiveTurn(CarLifeProtocol.pbInt(1, 3))
        assertNull(source.cue)
        source.receiveTurn(turn())
        source.clear()
        assertNull(source.cue)
        source.receiveTurn(turn())
        source.close()
        source.receiveTurn(turn())
        assertNull(source.cue)
        assertFalse(source.beginQuery())
    }

    @Test
    fun missingDistanceMalformedOrDuplicateDataClearsWithoutInventingAnArrow() {
        val source = CarLifeHudSource()
        source.beginQuery()
        assertEquals(true, source.acceptCapabilities(capability()))
        for (bad in listOf(null, byteArrayOf(8, 2, 40, 0x80.toByte()), turn(distance = null), turn() + byteArrayOf(40, 4))) {
            source.receiveTurn(turn())
            source.receiveTurn(bad)
            assertNull(source.cue)
        }
        source.receiveTurn(turn(turn = 5))
        assertNull(source.cue?.carPlayManeuver()) // U-turn without a known side.
    }

    @Test
    fun encryptedDataChannelAcceptsFragmentedCommandStyleFrame() {
        val source = CarLifeHudSource()
        source.beginQuery()
        source.acceptCapabilities(capability())
        val cipher = CarLifePayloadCipher(ByteArray(16))
        val frame = CarLifeProtocol.encodeCommand(CarLifeHudSource.NEXT_TURN, cipher.encrypt(turn()))
        val input =
            object : java.io.ByteArrayInputStream(frame) {
                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = super.read(buffer, offset, minOf(3, length))
            }
        val decoded = readCarLifeSocket(input, CarLifeProtocol.PORT_DATA)
        assertEquals(CarLifeHudSource.NEXT_TURN, decoded.kind)
        source.receiveTurn(cipher.decrypt(decoded.payload))
        assertEquals(35L, source.cue?.meters)
    }

    private fun capability(supported: Boolean = true) = byteArrayOf(8, 1, 18, 4, 8, 0, 16, if (supported) 1 else 0)

    private fun turn(
        turn: Int = 7,
        distance: Int? = 35,
    ) = CarLifeProtocol.pbInt(1, 2) + CarLifeProtocol.pbInt(2, turn) +
        CarLifeProtocol.pbString(3, "test") + CarLifeProtocol.pbInt(4, 300) +
        (distance?.let { CarLifeProtocol.pbInt(5, it) } ?: byteArrayOf()) +
        CarLifeProtocol.pbBytes(6, byteArrayOf(42))
}
