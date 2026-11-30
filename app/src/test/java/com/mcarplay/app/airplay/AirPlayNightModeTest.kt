package com.mcarplay.app.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AirPlayNightModeTest {
    @Test
    fun parsesBooleanNumericAndStringEncodings() {
        assertEquals(false, AirPlayNightMode.parse(false))
        assertEquals(true, AirPlayNightMode.parse(true))
        assertEquals(false, AirPlayNightMode.parse(0))
        assertEquals(true, AirPlayNightMode.parse(1L))
        assertEquals(false, AirPlayNightMode.parse(" false "))
        assertEquals(true, AirPlayNightMode.parse("TRUE"))
    }

    @Test
    fun rejectsUnknownAndMalformedValues() {
        assertNull(AirPlayNightMode.parse(null))
        assertNull(AirPlayNightMode.parse(2))
        assertNull(AirPlayNightMode.parse("night"))
        assertNull(AirPlayNightMode.parse(emptyMap<String, Any>()))
    }
}
