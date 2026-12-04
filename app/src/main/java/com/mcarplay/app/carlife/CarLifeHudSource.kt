package com.mcarplay.app.carlife

/** One complete instruction from the current CarLife session. No route text or coordinates. */
internal data class CarLifeHudCue(
    val turn: Int,
    val meters: Long,
) {
    // CarLife TurnKind is not the iAP2 maneuver number. No guessed U-turn side or roundabout.
    fun carPlayManeuver(): Int? =
        when (turn) {
            1 -> 3
            2 -> 50
            3 -> 2
            4 -> 48
            6 -> 47
            7 -> 1
            8 -> 49
            11 -> 13
            12 -> 14
            else -> null
        }
}

/** Optional CarLife module 0: ask after video readiness and subscribe only on explicit support. */
internal class CarLifeHudSource {
    private enum class Phase { IDLE, QUERIED, ENABLED, UNSUPPORTED, CLOSED }

    private var phase = Phase.IDLE

    @Volatile
    var cue: CarLifeHudCue? = null
        private set

    @Synchronized
    fun beginQuery(): Boolean {
        if (phase != Phase.IDLE) return false
        phase = Phase.QUERIED
        return true
    }

    @Synchronized
    fun acceptCapabilities(body: ByteArray?): Boolean? {
        if (phase != Phase.QUERIED) return null
        val enabled = body != null && supportsNavigation(body)
        phase = if (enabled) Phase.ENABLED else Phase.UNSUPPORTED
        return enabled
    }

    @Synchronized
    fun receiveTurn(body: ByteArray?) {
        if (phase != Phase.ENABLED) return
        cue = body?.let(::decodeTurn)
    }

    @Synchronized
    fun clear() {
        cue = null
    }

    @Synchronized
    fun close() {
        phase = Phase.CLOSED
        cue = null
    }

    companion object {
        const val QUERY = 0x18043
        const val CAPABILITIES = 0x10044
        const val SUBSCRIBE = 0x18045
        const val NEXT_TURN = 0x10030

        // 1 module, nested module identifier 0.
        fun moduleRequest(): ByteArray = CarLifeProtocol.pbInt(1, 1) + CarLifeProtocol.pbBytes(2, CarLifeProtocol.pbInt(1, 0))

        private fun supportsNavigation(body: ByteArray): Boolean {
            val outer = protoFields(body) ?: return false
            if (outer.int(1) != 1L) return false
            val module = outer.singleOrNull { it.id == 2 }?.bytes?.let(::protoFields) ?: return false
            return module.int(1) == 0L && module.int(2) == 1L
        }

        private fun decodeTurn(body: ByteArray): CarLifeHudCue? {
            val fields = protoFields(body) ?: return null
            // action=3 is cancel/hide. Do not reuse a previous turn or pair it with trip distance.
            if (fields.int(1) !in listOf(1L, 2L)) return null
            val turn = fields.int(2)?.takeIf { it in 1L..255L } ?: return null
            val meters = fields.int(5)?.takeIf { it in 0L..250_000L } ?: return null
            return CarLifeHudCue(turn.toInt(), meters)
        }

        private data class Field(
            val id: Int,
            val number: Long? = null,
            val bytes: ByteArray? = null,
        )

        private fun List<Field>.int(id: Int): Long? = singleOrNull { it.id == id }?.number

        private fun protoFields(body: ByteArray): List<Field>? {
            if (body.size > 65_535) return null
            val fields = mutableListOf<Field>()
            var offset = 0

            fun number(): Long {
                val (value, size) = CarLifeProtocol.readVarint(body, offset)
                require(size < 10 || body[offset + 9].toInt() in 0..1)
                offset += size
                return value
            }

            return runCatching {
                while (offset < body.size) {
                    require(fields.size < 64)
                    val tag = number()
                    val field = tag ushr 3
                    require(field in 1L..0x1FFFFFFFL)
                    val id = field.toInt()
                    when ((tag and 7).toInt()) {
                        0 -> fields += Field(id, number())
                        2 -> {
                            val length = number()
                            require(length in 0L..(body.size - offset).toLong())
                            val end = offset + length.toInt()
                            // Only capabilities need a nested value. Ignore road names and icons.
                            fields += Field(id, bytes = if (id == 2 && length <= 64) body.copyOfRange(offset, end) else null)
                            offset = end
                        }
                        1, 5 -> {
                            val bytes = if ((tag and 7).toInt() == 1) 8 else 4
                            require(bytes <= body.size - offset)
                            offset += bytes
                            fields += Field(id)
                        }
                        else -> error("Unsupported wire type")
                    }
                }
                fields
            }.getOrNull()
        }
    }
}
