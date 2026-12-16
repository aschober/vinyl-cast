package tech.schober.vinylcast.sendspin.protocol

/** An audio format as described in Sendspin `supported_formats` / `stream/start`. */
data class AudioFormat(
    val codec: String,
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int,
) {
    val key: String get() = "$codec/$sampleRate/$channels/$bitDepth"
    override fun toString(): String =
        "${codec.uppercase()} ${sampleRate / 1000.0}kHz ${bitDepth}-bit ${if (channels == 1) "mono" else "stereo"}"
}

enum class CodecPreference { FOLLOW_PLAYER, PREFER_FLAC, PREFER_PCM }

object FormatNegotiator {
    private val producibleCodecs = setOf(Protocol.Codec.PCM, Protocol.Codec.FLAC)

    /** True if Vinyl Cast can produce [format] from a capture stream at [captureRate]. */
    fun canProduce(format: AudioFormat, captureRate: Int): Boolean =
        format.codec in producibleCodecs &&
            format.sampleRate == captureRate &&
            format.channels in 1..2 &&
            (format.bitDepth == 16 || format.bitDepth == 24)

    /**
     * Picks the stream format for a player. Player-preferred format first (client/state player.format),
     * then the player's priority-ordered supported formats, optionally re-ordered by the user's codec
     * preference. Returns null if nothing is producible.
     */
    fun choose(
        supported: List<AudioFormat>,
        captureRate: Int,
        preference: CodecPreference,
        playerPreferred: AudioFormat? = null,
    ): AudioFormat? {
        if (preference == CodecPreference.FOLLOW_PLAYER && playerPreferred != null &&
            canProduce(playerPreferred, captureRate)
        ) return playerPreferred
        val producible = supported.filter { canProduce(it, captureRate) }
        if (producible.isEmpty()) return null
        val preferredCodec = when (preference) {
            CodecPreference.PREFER_FLAC -> Protocol.Codec.FLAC
            CodecPreference.PREFER_PCM -> Protocol.Codec.PCM
            CodecPreference.FOLLOW_PLAYER -> null
        }
        // Prefer stereo at source rate: a turntable is a stereo source.
        val ordered = if (preferredCodec != null) {
            producible.sortedBy { if (it.codec == preferredCodec) 0 else 1 } // stable sort keeps priority
        } else producible
        return ordered.firstOrNull { it.channels == 2 } ?: ordered.first()
    }
}
