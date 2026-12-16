package tech.schober.vinylcast.sendspin.audio

/**
 * Turns capture buffers of any size (interleaved little-endian 16-bit PCM) into fixed chunks of
 * [chunkFrames] frames, each stamped with its capture time.
 *
 * The capture callback gives no hardware timestamps, so a buffer's arrival time stands in for the
 * capture time of its last frame; [TimestampTracker] smooths the callback jitter and follows drift
 * between the audio clock and the system clock. A constant input latency shifts every speaker equally,
 * so it does not affect sync between them.
 */
class PcmRechunker(
    private val sampleRate: Int,
    private val channels: Int,
    private val chunkFrames: Int,
    private val onChunk: (pcm: ShortArray, captureMicros: Long) -> Unit,
) {
    private val tracker = TimestampTracker(sampleRate)
    private val chunk = ShortArray(chunkFrames * channels)
    private var fill = 0
    private var framesIn = 0L
    private var chunkStartFrame = 0L

    fun push(pcm: ByteArray, receivedMicros: Long) {
        val samples = pcm.size / 2
        val frames = samples / channels
        tracker.captureTimeMicros(framesIn, receivedMicros - frames * 1_000_000L / sampleRate)
        var i = 0
        while (i < frames * channels) {
            val n = minOf(frames * channels - i, chunk.size - fill)
            for (k in 0 until n) {
                val o = (i + k) * 2
                chunk[fill + k] = ((pcm[o].toInt() and 0xFF) or (pcm[o + 1].toInt() shl 8)).toShort()
            }
            fill += n; i += n
            if (fill == chunk.size) {
                onChunk(chunk.copyOf(), tracker.captureTimeMicros(chunkStartFrame, null))
                chunkStartFrame += chunkFrames
                fill = 0
            }
        }
        framesIn += frames
    }
}
