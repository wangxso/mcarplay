package com.mcarplay.app.session

import com.mcarplay.app.diagnostics.DiagnosticRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveSessionMarkerTest {
    private class InMemoryBacking : MarkerBacking {
        var value: String? = null

        override fun read(): String? = value

        override fun writeSync(value: String?) {
            this.value = value
        }
    }

    @Test
    fun markActivePersistsAllFieldsAndClearMarksInactive() {
        var now = 1_000_000L
        val backing = InMemoryBacking()
        val store = ActiveSessionMarkerStore(backing, nowMs = { now })

        store.markActive(
            peerBtAddress = "AA:BB:CC:DD:EE:FF",
            receiverHost = "172.16.2.1",
            receiverPort = 7000,
            pairingId = "receiver-pairing-uuid",
            receiverPairingId = "receiver-pairing-uuid",
            receiverPublicKeyBase64 = "cHVibGljLWtleQ==",
            controlEncrypted = true,
            hkpHeader = "0",
            sessionUri = "rtsp://172.16.2.1/12345",
        )

        val persisted = store.peek()
        assertNotNull(persisted)
        assertTrue(persisted!!.active)
        assertEquals("AA:BB:CC:DD:EE:FF", persisted.peerBtAddress)
        assertEquals("172.16.2.1", persisted.receiverHost)
        assertEquals(7000, persisted.receiverPort)
        assertEquals("receiver-pairing-uuid", persisted.pairingId)
        assertEquals("receiver-pairing-uuid", persisted.receiverPairingId)
        assertEquals("cHVibGljLWtleQ==", persisted.receiverPublicKeyBase64)
        assertTrue(persisted.controlEncrypted)
        assertEquals("0", persisted.hkpHeader)
        assertEquals("rtsp://172.16.2.1/12345", persisted.sessionUri)
        assertEquals(1_000_000L, persisted.timestampMs)

        now = 1_005_000L
        store.clear()

        val cleared = store.peek()
        assertNotNull(cleared)
        assertFalse(cleared!!.active)
        assertNull(store.consumeIfDirty())
    }

    @Test
    fun consumeIfDirtyIsStrictlyOneShot() {
        var now = 2_000_000L
        val backing = InMemoryBacking()
        val store1 = ActiveSessionMarkerStore(backing, nowMs = { now })
        store1.markActive(
            peerBtAddress = "11:22:33:44:55:66",
            receiverHost = "10.174.189.1",
            receiverPort = 7000,
            pairingId = "controller-uuid-123",
        )

        // Simulate new process reading the same persisted backing.
        now = 2_002_000L
        val store2 = ActiveSessionMarkerStore(backing, nowMs = { now })
        val firstConsume = store2.consumeIfDirty()
        assertNotNull(firstConsume)
        assertEquals("10.174.189.1", firstConsume!!.receiverHost)
        assertTrue(firstConsume.active)

        assertNull(store2.consumeIfDirty())
        val store3 = ActiveSessionMarkerStore(backing, nowMs = { now + 1_000L })
        assertNull(store3.consumeIfDirty())
    }

    @Test
    fun redactedDiagnosticLineNeverContainsRawMacIpOrPairingId() {
        val record =
            ActiveSessionRecord(
                active = true,
                peerBtAddress = "AA:BB:CC:DD:EE:FF",
                receiverHost = "172.16.2.1",
                receiverPort = 7000,
                pairingId = "secret-pairing-id-123456",
                timestampMs = 5_000L,
            )

        val line = ActiveSessionMarkerStore.formatRedactedDirtyExitLog(record, nowMs = 8_500L)
        assertTrue(line.startsWith("SESSION: 检测到上次会话异常退出（未完成 TEARDOWN）"))
        assertFalse(line.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(line.contains("172.16.2.1"))
        assertFalse(line.contains("secret-pairing-id-123456"))
        assertTrue(line.contains("ageMs=3500"))
        assertEquals(line, DiagnosticRedactor().redact(line))
    }
}
