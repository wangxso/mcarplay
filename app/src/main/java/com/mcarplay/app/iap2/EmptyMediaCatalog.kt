package com.mcarplay.app.iap2

/** A stable, public identity for the empty CarWith catalogue, not a phone or account identifier. */
internal object EmptyMediaCatalog {
    private const val ID = "a6359526-2953-477f-a6e1-84586a1b4be8"

    fun description(): ByteArray = Iap2Csm.group(0, Iap2Csm.string(0, "CarWith"), Iap2Csm.string(1, ID), Iap2Csm.u8(2, 0))

    /** Answer only requested flags for this catalogue. No phone playlist, artwork or file session. */
    fun updates(request: ByteArray): List<ByteArray> {
        val params = Iap2Csm.parseParams(request)
        if (params.sumOf { 4 + it.value.size } != request.size) return emptyList()
        val id = params.singleOrNull { it.id == 0 } ?: return emptyList()
        if (!id.value.contentEquals((ID + '\u0000').encodeToByteArray())) return emptyList()
        val flags = params.filter { it.value.isEmpty() }.map { it.id }.toSet()
        val header = Iap2Csm.string(0, ID)
        val replies = mutableListOf<ByteArray>()
        for (flag in 5..6) {
            if (flag in flags) replies.add(header + Iap2Csm.u8(flag + 3, 0))
        }
        if (4 in flags) {
            val reset = Iap2Csm.param(6, ByteArray(0))
            val completed = Iap2Csm.string(1, "1") + Iap2Csm.u8(7, 100)
            replies.add(header + reset + completed)
        }
        return replies
    }
}
