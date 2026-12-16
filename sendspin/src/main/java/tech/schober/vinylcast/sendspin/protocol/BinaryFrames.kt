package tech.schober.vinylcast.sendspin.protocol

/** Builds Sendspin binary messages. */
object BinaryFrames {
    /** Header size of the original plain-JSON protocol: type + timestamp. */
    const val LEGACY_AUDIO_HEADER_SIZE = 9

    /** Header size of the current protocol: type + timestamp + send_ahead. */
    const val AUDIO_HEADER_SIZE = 13

    /**
     * Player audio chunk: `[type:uint8 = 4][timestamp:int64 BE, server clock µs][send_ahead:uint32 BE µs][audio]`.
     * The timestamp is when the first sample of the chunk should be played. `send_ahead` is informational:
     * the lead from transmit time to `timestamp`, saturating at 0 and 2^32-1.
     * With [sendAheadMicros] null the legacy 9-byte header (no send_ahead) is produced.
     */
    fun audioChunk(timestampMicros: Long, payload: ByteArray, sendAheadMicros: Long? = null): ByteArray {
        val header = if (sendAheadMicros == null) LEGACY_AUDIO_HEADER_SIZE else AUDIO_HEADER_SIZE
        val out = ByteArray(header + payload.size)
        out[0] = Protocol.BINARY_PLAYER_AUDIO.toByte()
        for (i in 0 until 8) {
            out[1 + i] = (timestampMicros ushr (56 - 8 * i)).toByte()
        }
        if (sendAheadMicros != null) {
            val v = sendAheadMicros.coerceIn(0L, 0xFFFFFFFFL)
            for (i in 0 until 4) out[9 + i] = (v ushr (24 - 8 * i)).toByte()
        }
        System.arraycopy(payload, 0, out, header, payload.size)
        return out
    }

    fun readSendAhead(frame: ByteArray): Long {
        var v = 0L
        for (i in 0 until 4) v = (v shl 8) or (frame[9 + i].toLong() and 0xFF)
        return v
    }

    fun readTimestamp(frame: ByteArray): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (frame[1 + i].toLong() and 0xFF)
        return v
    }
}
