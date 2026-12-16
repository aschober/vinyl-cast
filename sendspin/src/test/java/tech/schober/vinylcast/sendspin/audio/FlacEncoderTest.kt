package tech.schober.vinylcast.sendspin.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class FlacEncoderTest {

    private fun signal(n: Int, bits: Int, seed: Int, kind: Int): Array<IntArray> {
        val rnd = Random(seed)
        val amp = (1 shl (bits - 1)) - 1
        return Array(2) { c ->
            IntArray(n) { i ->
                when (kind) {
                    0 -> (sin(2 * PI * 440 * i / 48000 + c) * amp * 0.8).toInt() + rnd.nextInt(-50, 50)
                    1 -> rnd.nextInt(-amp - 1, amp + 1) // white noise, full scale -> verbatim
                    2 -> 1234 // constant
                    3 -> if (c == 0) (sin(i * 0.01) * amp * 0.5).toInt() else (sin(i * 0.01) * amp * 0.5).toInt() + 3 // highly correlated
                    else -> if (i % 2 == 0) amp else -amp - 1 // extremes
                }
            }
        }
    }

    @Test
    fun roundTripsAllSignalKindsAndBlockSizes() {
        for (bits in intArrayOf(16, 24)) for (n in intArrayOf(960, 882, 441, 192, 4096, 17)) for (kind in 0..4) {
            val enc = FlacEncoder(48000, 2, bits, n)
            val dec = FlacTestDecoder(bits, 2)
            repeat(3) { f ->
                val input = signal(n, bits, f * 7 + kind, kind)
                val frame = enc.encodeFrame(input)
                val out = dec.decode(frame)
                assertEquals(f.toLong(), out.frameNumber)
                for (c in 0..1) assertArrayEquals("bits=$bits n=$n kind=$kind ch=$c", input[c], out.samples[c])
            }
        }
    }

    @Test
    fun monoRoundTrip() {
        val enc = FlacEncoder(44100, 1, 16, 882)
        val dec = FlacTestDecoder(16, 1)
        val input = arrayOf(IntArray(882) { (sin(it * 0.05) * 20000).toInt() })
        assertArrayEquals(input[0], dec.decode(enc.encodeFrame(input)).samples[0])
    }

    @Test
    fun compressesMusicLikeSignal() {
        val enc = FlacEncoder(48000, 2, 16, 960)
        val input = signal(960, 16, 1, 0)
        val frame = enc.encodeFrame(input)
        assertTrue("frame ${frame.size} bytes should be well under PCM 3840", frame.size < 2600)
    }

    @Test
    fun streamHeaderIsFlacMarkerPlusStreamInfo() {
        val h = FlacEncoder(48000, 2, 16, 960).streamHeader()
        assertEquals(42, h.size)
        assertEquals("fLaC", String(h, 0, 4))
        assertEquals(0x80, h[4].toInt() and 0xFF) // last block, STREAMINFO
        assertEquals(34, h[7].toInt())
        assertEquals(960, ((h[8].toInt() and 0xFF) shl 8) or (h[9].toInt() and 0xFF))
        // sample rate (20 bits) starts at byte 18
        val sr = ((h[18].toInt() and 0xFF) shl 12) or ((h[19].toInt() and 0xFF) shl 4) or ((h[20].toInt() and 0xF0) shr 4)
        assertEquals(48000, sr)
        val channels = ((h[20].toInt() shr 1) and 0x7) + 1
        assertEquals(2, channels)
        val bps = (((h[20].toInt() and 1) shl 4) or ((h[21].toInt() and 0xF0) shr 4)) + 1
        assertEquals(16, bps)
    }

    @Test
    fun renumberRewritesHeaderAndCrcs() {
        val enc = FlacEncoder(48000, 2, 16, 960)
        val dec = FlacTestDecoder(16, 2)
        val input = signal(960, 16, 5, 0)
        repeat(130) { enc.encodeFrame(input) } // frame number now needs 2 UTF-8 bytes
        val original = enc.encodeFrame(input)
        assertEquals(130L, dec.decode(original).frameNumber)
        for (n in longArrayOf(0, 5, 127, 128, 70_000, 3_000_000)) {
            val f = dec.decode(FlacEncoder.renumber(original, n))
            assertEquals(n, f.frameNumber)
            for (c in 0..1) assertArrayEquals(input[c], f.samples[c])
        }
    }

    @Test
    fun largeFrameNumbersUseMultiByteUtf8() {
        val enc = FlacEncoder(48000, 2, 16, 192)
        val dec = FlacTestDecoder(16, 2)
        val input = signal(192, 16, 3, 0)
        var last = 0L
        repeat(70_000) { last = dec.decode(enc.encodeFrame(input)).frameNumber }
        assertEquals(69_999L, last)
    }
}
