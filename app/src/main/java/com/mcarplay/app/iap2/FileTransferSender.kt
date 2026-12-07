package com.mcarplay.app.iap2

/**
 * Pure state machine for sending album artwork over the iAP2 File Transfer Session (`sessionType=1`).
 *
 * Wire format:
 * - SETUP (v2): `[transferId:u8][0x04][fileSize:u64 BE][fileType:u16 BE = 0x0002 JPEG]` (v1 omits `fileType`)
 * - DATA: `[transferId:u8][flags:u8][payload]` where flags = `0x80` FIRST, `0x00` MIDDLE, `0x40` LAST, `0xC0` FIRST_AND_LAST
 * - Status: `[transferId:u8][cmd:u8]` where cmd = `0x01` START, `0x02` CANCEL, `0x05` SUCCESS, `0x06` FAILURE
 */
class FileTransferSender(
    private val unassociatedTimeoutMs: Long = DEFAULT_UNASSOCIATED_TIMEOUT_MS,
    private val transferTimeoutMs: Long = DEFAULT_TRANSFER_TIMEOUT_MS,
) {
    enum class State {
        IDLE,
        AWAITING_START,
        SENDING,
        AWAITING_COMPLETE,
    }

    data class CommittedArtwork(
        val transferId: UByte,
        val key: String?,
        val sizeBytes: Int,
    )

    var state: State = State.IDLE
        private set

    var activeTransferId: UByte? = null
        private set

    var lastCommitted: CommittedArtwork? = null
        private set

    private var activeBytes: ByteArray? = null
    private var activeKey: String? = null
    private var metadataAssociated: Boolean = false
    private var deadlineMs: Long = Long.MAX_VALUE

    fun isCompleteJpeg(bytes: ByteArray): Boolean =
        bytes.size in 4..MAX_FILE_BYTES &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[bytes.size - 2] == 0xFF.toByte() &&
            bytes[bytes.size - 1] == 0xD9.toByte()

    fun isActiveOrCommitted(
        transferId: UByte,
        key: String?,
    ): Boolean {
        if (state != State.IDLE && activeTransferId == transferId && activeKey == key) return true
        val committed = lastCommitted ?: return false
        return committed.transferId == transferId && committed.key == key
    }

    /**
     * Begins a new JPEG artwork transfer. Cancels any currently active transfer first.
     * Invalid, incomplete, or oversized JPEGs are rejected without modifying [lastCommitted].
     */
    fun startTransfer(
        transferId: UByte,
        jpegBytes: ByteArray,
        key: String?,
        nowMs: Long,
        metadataAssociated: Boolean = true,
        fileTransferVersion: Int = 2,
    ): List<ByteArray> {
        if (!isCompleteJpeg(jpegBytes)) return emptyList()
        val outbound = ArrayList<ByteArray>(2)
        activeTransferId?.let { oldId ->
            if (state != State.IDLE) {
                outbound += cancelDatagram(oldId)
            }
        }
        activeTransferId = transferId
        activeBytes = jpegBytes.copyOf()
        activeKey = key
        this.metadataAssociated = metadataAssociated
        state = State.AWAITING_START
        deadlineMs = nowMs + if (metadataAssociated) transferTimeoutMs else unassociatedTimeoutMs
        outbound += setupDatagram(transferId, jpegBytes.size.toLong(), fileTransferVersion)
        return outbound
    }

    /** Extends an unassociated SETUP's short deadline once `0x5001` links the transfer ID. */
    fun onMetadataAssociated(
        transferId: UByte,
        nowMs: Long,
    ) {
        if (state == State.IDLE || activeTransferId != transferId || metadataAssociated) return
        metadataAssociated = true
        deadlineMs = nowMs + transferTimeoutMs
    }

    /**
     * Processes an inbound File Transfer datagram from the head unit and returns outbound
     * datagrams (e.g. DATA chunks in response to START).
     */
    fun onCarDatagram(
        datagram: ByteArray,
        nowMs: Long,
        maxDatagramBytes: Int,
    ): List<ByteArray> {
        if (datagram.size < 2 || state == State.IDLE) return emptyList()
        val tid = datagram[0].toUByte()
        if (tid != activeTransferId) return emptyList()
        return when (datagram[1].toInt() and 0xFF) {
            CMD_START -> {
                if (state != State.AWAITING_START) return emptyList()
                val data = activeBytes ?: return emptyList()
                state = State.SENDING
                val chunks = buildDataDatagrams(tid, data, maxDatagramBytes)
                state = State.AWAITING_COMPLETE
                deadlineMs = nowMs + transferTimeoutMs
                chunks
            }

            CMD_SUCCESS -> {
                if (state == State.AWAITING_COMPLETE) {
                    val data = activeBytes
                    if (data != null && isCompleteJpeg(data)) {
                        lastCommitted = CommittedArtwork(tid, activeKey, data.size)
                    }
                    resetActive()
                }
                emptyList()
            }

            CMD_FAILURE, CMD_CANCEL -> {
                // Failed/cancelled transfer must NOT overwrite lastCommitted.
                resetActive()
                emptyList()
            }

            else -> emptyList()
        }
    }

    fun cancelActive(): List<ByteArray> {
        val tid = activeTransferId ?: return emptyList()
        if (state == State.IDLE) return emptyList()
        resetActive()
        return listOf(cancelDatagram(tid))
    }

    fun pollTimeout(nowMs: Long): List<ByteArray> {
        if (state == State.IDLE || nowMs < deadlineMs) return emptyList()
        val tid = activeTransferId
        resetActive()
        return if (tid != null) listOf(cancelDatagram(tid)) else emptyList()
    }

    private fun resetActive() {
        state = State.IDLE
        activeTransferId = null
        activeBytes = null
        activeKey = null
        metadataAssociated = false
        deadlineMs = Long.MAX_VALUE
    }

    companion object {
        const val CMD_START = 0x01
        const val CMD_CANCEL = 0x02
        const val CMD_SETUP = 0x04
        const val CMD_SUCCESS = 0x05
        const val CMD_FAILURE = 0x06

        const val FLAG_FIRST = 0x80
        const val FLAG_MIDDLE = 0x00
        const val FLAG_LAST = 0x40
        const val FLAG_FIRST_AND_LAST = 0xC0

        const val FILE_TYPE_JPEG = 0x0002
        const val MAX_FILE_BYTES = 4 * 1024 * 1024

        const val DEFAULT_UNASSOCIATED_TIMEOUT_MS = 5_000L
        const val DEFAULT_TRANSFER_TIMEOUT_MS = 15_000L

        fun setupDatagram(
            transferId: UByte,
            fileSize: Long,
            fileTransferVersion: Int = 2,
        ): ByteArray {
            val includeFileType = fileTransferVersion >= 2
            val out = ByteArray(if (includeFileType) 12 else 10)
            out[0] = transferId.toByte()
            out[1] = CMD_SETUP.toByte()
            for (index in 0 until 8) {
                out[2 + index] = (fileSize ushr ((7 - index) * 8)).toByte()
            }
            if (includeFileType) {
                out[10] = (FILE_TYPE_JPEG ushr 8).toByte()
                out[11] = FILE_TYPE_JPEG.toByte()
            }
            return out
        }

        fun cancelDatagram(transferId: UByte): ByteArray = byteArrayOf(transferId.toByte(), CMD_CANCEL.toByte())

        fun buildDataDatagrams(
            transferId: UByte,
            payload: ByteArray,
            maxDatagramBytes: Int,
        ): List<ByteArray> {
            val maxChunkPayload = (maxDatagramBytes - 2).coerceAtLeast(1)
            val totalChunks = ((payload.size + maxChunkPayload - 1) / maxChunkPayload).coerceAtLeast(1)
            val out = ArrayList<ByteArray>(totalChunks)
            var offset = 0
            for (index in 0 until totalChunks) {
                val end = minOf(offset + maxChunkPayload, payload.size)
                val flags =
                    when {
                        totalChunks == 1 -> FLAG_FIRST_AND_LAST
                        index == 0 -> FLAG_FIRST
                        index == totalChunks - 1 -> FLAG_LAST
                        else -> FLAG_MIDDLE
                    }
                val datagram = ByteArray(2 + (end - offset))
                datagram[0] = transferId.toByte()
                datagram[1] = flags.toByte()
                payload.copyInto(datagram, 2, offset, end)
                out += datagram
                offset = end
            }
            return out
        }
    }
}
