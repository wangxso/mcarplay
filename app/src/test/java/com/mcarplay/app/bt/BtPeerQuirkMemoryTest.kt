package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtPeerQuirkMemoryTest {
    @Test
    fun jsonRoundTripPreservesAllFieldsAndNormalizesAddresses() {
        val input =
            mapOf(
                "00:0a:08:11:22:33" to
                    BtPeerQuirkMemory.PeerQuirk(
                        inboundOnly = true,
                        sensitiveToProfileDisconnect = false,
                        lastSdpHasAccessoryIap2 = false,
                        updatedAtMs = 123_456L,
                    ),
                "00:14:9A:AA:BB:CC" to
                    BtPeerQuirkMemory.PeerQuirk(
                        inboundOnly = false,
                        sensitiveToProfileDisconnect = true,
                        lastSdpHasAccessoryIap2 = null,
                        updatedAtMs = 789_000L,
                    ),
            )
        val parsed = BtPeerQuirkMemory.fromJson(BtPeerQuirkMemory.toJson(input))
        assertEquals(2, parsed.size)
        val peer1 = parsed["00:0a:08:11:22:33"] ?: parsed["00:0A:08:11:22:33"]
        assertTrue(peer1!!.inboundOnly)
        assertFalse(peer1.sensitiveToProfileDisconnect)
        assertEquals(false, peer1.lastSdpHasAccessoryIap2)
        assertEquals(123_456L, peer1.updatedAtMs)

        val peer2 = parsed["00:14:9A:AA:BB:CC"]!!
        assertFalse(peer2.inboundOnly)
        assertTrue(peer2.sensitiveToProfileDisconnect)
        assertNull(peer2.lastSdpHasAccessoryIap2)
    }

    @Test
    fun trimToCapEvictsOldestEntries() {
        val entries =
            (1..20).associate { i ->
                String.format(java.util.Locale.ROOT, "AA:BB:CC:DD:EE:%02X", i) to
                    BtPeerQuirkMemory.PeerQuirk(inboundOnly = true, updatedAtMs = i.toLong())
            }
        val parsed = BtPeerQuirkMemory.fromJson(BtPeerQuirkMemory.toJson(entries))
        assertEquals(BtPeerQuirkMemory.MAX_PEERS, parsed.size)
        assertFalse(parsed.containsKey("AA:BB:CC:DD:EE:01"))
        assertTrue(parsed.containsKey("AA:BB:CC:DD:EE:14"))
    }

    @Test
    fun corruptJsonReturnsEmptyMapSafely() {
        assertTrue(BtPeerQuirkMemory.fromJson(null).isEmpty())
        assertTrue(BtPeerQuirkMemory.fromJson("").isEmpty())
        assertTrue(BtPeerQuirkMemory.fromJson("{not-valid-json").isEmpty())
    }
}
