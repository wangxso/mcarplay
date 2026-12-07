package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BleCarPlayProtocolTest {
    @Test
    fun parsesValidLittleEndianL2capPsm() {
        assertEquals(0x0080, BleCarPlayProtocol.parseL2capPsm(byteArrayOf(0x80.toByte(), 0x00)))
        assertEquals(0x0085, BleCarPlayProtocol.parseL2capPsm(byteArrayOf(0x85.toByte(), 0x00)))
        assertEquals(0x1001, BleCarPlayProtocol.parseL2capPsm(byteArrayOf(0x01, 0x10)))
        assertEquals(0xFFFF, BleCarPlayProtocol.parseL2capPsm(byteArrayOf(0xFF.toByte(), 0xFF.toByte())))
    }

    @Test
    fun rejectsNullShortOrZeroPsm() {
        assertNull(BleCarPlayProtocol.parseL2capPsm(null))
        assertNull(BleCarPlayProtocol.parseL2capPsm(byteArrayOf()))
        assertNull(BleCarPlayProtocol.parseL2capPsm(byteArrayOf(0x80.toByte())))
        assertNull(BleCarPlayProtocol.parseL2capPsm(byteArrayOf(0x00, 0x00)))
    }
}
