package com.mcarplay.app.iap2

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTransferSenderTest {
    private fun fakeJpeg(payloadSize: Int): ByteArray =
        ByteArray(payloadSize + 4).also { bytes ->
            bytes[0] = 0xFF.toByte()
            bytes[1] = 0xD8.toByte()
            for (i in 2 until bytes.size - 2) {
                bytes[i] = ((i * 31) and 0xFF).toByte()
            }
            bytes[bytes.size - 2] = 0xFF.toByte()
            bytes[bytes.size - 1] = 0xD9.toByte()
        }

    @Test
    fun unassociatedSetupWaitsBrieflyThenCancelsOnTimeoutOrExtendsWhenAssociated() {
        val sender = FileTransferSender(unassociatedTimeoutMs = 1_000L, transferTimeoutMs = 10_000L)
        val jpeg = fakeJpeg(16)

        val setup = sender.startTransfer(0x80u, jpeg, "art-1", nowMs = 100L, metadataAssociated = false)
        assertEquals(1, setup.size)
        assertEquals(FileTransferSender.State.AWAITING_START, sender.state)

        // Before unassociated deadline: stays active
        assertTrue(sender.pollTimeout(900L).isEmpty())
        assertEquals(FileTransferSender.State.AWAITING_START, sender.state)

        // Associating via 0x5001 extends deadline to transferTimeoutMs
        sender.onMetadataAssociated(0x80u, nowMs = 950L)
        assertTrue(sender.pollTimeout(1_500L).isEmpty())
        assertEquals(FileTransferSender.State.AWAITING_START, sender.state)

        // After extended deadline: cancels and resets
        val canceled = sender.pollTimeout(10_950L)
        assertEquals(1, canceled.size)
        assertArrayEquals(byteArrayOf(0x80.toByte(), FileTransferSender.CMD_CANCEL.toByte()), canceled.single())
        assertEquals(FileTransferSender.State.IDLE, sender.state)
    }

    @Test
    fun multiChunkJpegUsesFirstMiddleLastAndReassemblesExactBytes() {
        val sender = FileTransferSender()
        val jpeg = fakeJpeg(25) // 29 bytes total
        val setup = sender.startTransfer(0x81u, jpeg, "art-multi", nowMs = 0L, fileTransferVersion = 2)
        assertEquals(1, setup.size)
        assertEquals(12, setup.single().size)
        assertEquals(0x81, setup.single()[0].toInt() and 0xFF)
        assertEquals(FileTransferSender.CMD_SETUP, setup.single()[1].toInt() and 0xFF)

        val startDatagram = byteArrayOf(0x81.toByte(), FileTransferSender.CMD_START.toByte())
        // maxDatagramBytes = 12 => 10 bytes payload per chunk => 3 chunks (10 + 10 + 9)
        val chunks = sender.onCarDatagram(startDatagram, nowMs = 100L, maxDatagramBytes = 12)
        assertEquals(3, chunks.size)
        assertEquals(FileTransferSender.FLAG_FIRST, chunks[0][1].toInt() and 0xFF)
        assertEquals(FileTransferSender.FLAG_MIDDLE, chunks[1][1].toInt() and 0xFF)
        assertEquals(FileTransferSender.FLAG_LAST, chunks[2][1].toInt() and 0xFF)

        val reassembled =
            chunks.fold(ByteArray(0)) { acc, datagram ->
                assertEquals(0x81, datagram[0].toInt() and 0xFF)
                acc + datagram.copyOfRange(2, datagram.size)
            }
        assertArrayEquals(jpeg, reassembled)

        // Single-chunk transfer uses FIRST_AND_LAST (0xC0)
        val singleSender = FileTransferSender()
        singleSender.startTransfer(0x82u, fakeJpeg(4), "small", nowMs = 0L)
        val single = singleSender.onCarDatagram(byteArrayOf(0x82.toByte(), FileTransferSender.CMD_START.toByte()), 50L, 64)
        assertEquals(1, single.size)
        assertEquals(FileTransferSender.FLAG_FIRST_AND_LAST, single.single()[1].toInt() and 0xFF)
    }

    @Test
    fun newTransferCancelsOldAndFailedTransferDoesNotOverwriteLastCommitted() {
        val sender = FileTransferSender()
        val goodJpeg = fakeJpeg(20)
        sender.startTransfer(0x80u, goodJpeg, "good", nowMs = 0L)
        sender.onCarDatagram(byteArrayOf(0x80.toByte(), FileTransferSender.CMD_START.toByte()), 10L, 64)
        sender.onCarDatagram(byteArrayOf(0x80.toByte(), FileTransferSender.CMD_SUCCESS.toByte()), 20L, 64)

        assertEquals(0x80.toUByte(), sender.lastCommitted?.transferId)
        assertEquals("good", sender.lastCommitted?.key)
        assertEquals(goodJpeg.size, sender.lastCommitted?.sizeBytes)

        // Start transfer 0x81, then preempt with 0x82 -> must emit CANCEL(0x81) before SETUP(0x82)
        sender.startTransfer(0x81u, fakeJpeg(10), "mid", nowMs = 30L)
        val preempt = sender.startTransfer(0x82u, fakeJpeg(12), "fail", nowMs = 40L)
        assertEquals(2, preempt.size)
        assertArrayEquals(byteArrayOf(0x81.toByte(), FileTransferSender.CMD_CANCEL.toByte()), preempt[0])
        assertEquals(0x82, preempt[1][0].toInt() and 0xFF)
        assertEquals(FileTransferSender.CMD_SETUP, preempt[1][1].toInt() and 0xFF)

        // Car sends START then FAILURE for 0x82 -> lastCommitted must remain "good"
        sender.onCarDatagram(byteArrayOf(0x82.toByte(), FileTransferSender.CMD_START.toByte()), 50L, 64)
        sender.onCarDatagram(byteArrayOf(0x82.toByte(), FileTransferSender.CMD_FAILURE.toByte()), 60L, 64)
        assertEquals(FileTransferSender.State.IDLE, sender.state)
        assertEquals(0x80.toUByte(), sender.lastCommitted?.transferId)
        assertEquals("good", sender.lastCommitted?.key)

        // Incomplete JPEG (missing EOI) and oversized JPEG are rejected
        assertTrue(sender.startTransfer(0x83u, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x00), "bad", 70L).isEmpty())
        val freshSender = FileTransferSender()
        assertNull(freshSender.lastCommitted)
    }
}
