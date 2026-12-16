package tech.schober.vinylcast.sendspin.audio

/**
 * Conversions from captured 16-bit interleaved PCM to the sample layouts Sendspin players request.
 * Captured audio is always 16-bit signed, interleaved, [captureChannels] channels.
 */
object PcmConvert {
    /** Returns samples as per-channel int arrays (planar), downmixing/upmixing to [channels]. */
    fun toPlanar(pcm: ShortArray, captureChannels: Int, channels: Int, shift: Int = 0): Array<IntArray> {
        val frames = pcm.size / captureChannels
        val out = Array(channels) { IntArray(frames) }
        for (f in 0 until frames) {
            val base = f * captureChannels
            if (channels == captureChannels) {
                for (c in 0 until channels) out[c][f] = pcm[base + c].toInt() shl shift
            } else if (channels == 1) {
                var sum = 0
                for (c in 0 until captureChannels) sum += pcm[base + c].toInt()
                out[0][f] = (sum / captureChannels) shl shift
            } else {
                // mono capture -> duplicate into each output channel
                for (c in 0 until channels) out[c][f] = pcm[base + (c % captureChannels)].toInt() shl shift
            }
        }
        return out
    }

    /** Little-endian signed interleaved PCM at [bitDepth] (16 or 24) bits, as Sendspin `pcm` requires. */
    fun toPcmBytes(pcm: ShortArray, captureChannels: Int, channels: Int, bitDepth: Int): ByteArray {
        if (channels == captureChannels && bitDepth == 16) {
            val out = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val v = pcm[i].toInt()
                out[2 * i] = v.toByte()
                out[2 * i + 1] = (v shr 8).toByte()
            }
            return out
        }
        val planar = toPlanar(pcm, captureChannels, channels, if (bitDepth == 24) 8 else 0)
        val frames = planar[0].size
        val bytesPerSample = bitDepth / 8
        val out = ByteArray(frames * channels * bytesPerSample)
        var o = 0
        for (f in 0 until frames) for (c in 0 until channels) {
            val v = planar[c][f]
            out[o++] = v.toByte()
            out[o++] = (v shr 8).toByte()
            if (bytesPerSample == 3) out[o++] = (v shr 16).toByte()
        }
        return out
    }
}
