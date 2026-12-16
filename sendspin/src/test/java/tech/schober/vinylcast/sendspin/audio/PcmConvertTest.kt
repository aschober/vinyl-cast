package tech.schober.vinylcast.sendspin.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PcmConvertTest {
    private val pcm = shortArrayOf(1, -2, 0x1234, -32768)

    @Test fun stereo16IsLittleEndian() {
        assertArrayEquals(byteArrayOf(1, 0, -2, -1, 0x34, 0x12, 0, -128), PcmConvert.toPcmBytes(pcm, 2, 2, 16))
    }

    @Test fun stereo24IsPacked3BytesShifted() {
        val out = PcmConvert.toPcmBytes(pcm, 2, 2, 24)
        assertArrayEquals(byteArrayOf(0, 1, 0, 0, -2, -1, 0, 0x34, 0x12, 0, 0, -128), out)
    }

    @Test fun downmixToMono() {
        assertArrayEquals(byteArrayOf(0, 0, 0x1A, 0xC9.toByte()) /* (0x1234 + -32768) / 2 = -14054 */, PcmConvert.toPcmBytes(pcm, 2, 1, 16))
    }
}
