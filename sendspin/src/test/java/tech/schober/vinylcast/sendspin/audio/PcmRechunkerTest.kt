package tech.schober.vinylcast.sendspin.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

class PcmRechunkerTest {
    @Test
    fun irregularBuffersBecomeContiguousTimedChunks() {
        val rate = 48_000; val channels = 2; val chunkFrames = 960
        val chunks = mutableListOf<Pair<ShortArray, Long>>()
        val r = PcmRechunker(rate, channels, chunkFrames) { pcm, t -> chunks += pcm to t }

        val rnd = Random(1)
        var sample = 0
        var frames = 0L
        val start = 5_000_000L
        while (frames < rate * 2) {
            val n = 96 + rnd.nextInt(400)           // callback sizes vary
            val bytes = ByteArray(n * channels * 2)
            for (i in 0 until n * channels) {
                val v = (sample++ % 30000).toShort()
                bytes[i * 2] = v.toByte(); bytes[i * 2 + 1] = (v.toInt() shr 8).toByte()
            }
            frames += n
            val jitter = rnd.nextInt(3000) - 1500       // ±1.5 ms callback jitter
            r.push(bytes, start + frames * 1_000_000L / rate + jitter)
        }

        assertEquals((frames / chunkFrames).toInt(), chunks.size)
        var expected = 0
        for ((pcm, _) in chunks) {
            assertEquals(chunkFrames * channels, pcm.size)
            for (v in pcm) assertEquals((expected++ % 30000).toShort(), v)   // no gaps, no reordering
        }
        for (i in 1 until chunks.size) {
            val step = chunks[i].second - chunks[i - 1].second
            assertTrue("step $step", abs(step - 20_000) <= 1_000)
        }
        // first chunk is stamped close to when its first frame arrived
        assertTrue(abs(chunks[0].second - start) <= 2_000)
    }
}
