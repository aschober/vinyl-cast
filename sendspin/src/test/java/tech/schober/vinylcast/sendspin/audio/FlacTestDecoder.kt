package tech.schober.vinylcast.sendspin.audio

/**
 * Minimal FLAC frame decoder used only by tests to verify [FlacEncoder] round-trips bit-exactly.
 * Supports what the encoder emits: CONSTANT, VERBATIM, FIXED subframes, Rice method 0, all stereo modes.
 */
class FlacTestDecoder(private val bitsPerSample: Int, private val channels: Int) {
    private class Reader(val b: ByteArray, var pos: Long = 0) {
        fun read(n: Int): Long {
            var v = 0L
            repeat(n) {
                val byte = b[(pos ushr 3).toInt()].toInt() and 0xFF
                val bit = (byte ushr (7 - (pos and 7).toInt())) and 1
                v = (v shl 1) or bit.toLong(); pos++
            }
            return v
        }
        fun signed(n: Int): Long { val v = read(n); return if (v and (1L shl (n - 1)) != 0L) v - (1L shl n) else v }
        fun unary(): Long { var z = 0L; while (read(1) == 0L) z++; return z }
        fun align() { pos = (pos + 7) and 7L.inv() }
    }

    data class Frame(val samples: Array<IntArray>, val frameNumber: Long, val length: Int)

    fun decode(frame: ByteArray): Frame {
        val r = Reader(frame)
        check(r.read(14) == 0x3FFEL) { "bad sync" }
        r.read(2)
        val bsCode = r.read(4).toInt()
        r.read(4) // sample rate code
        val assign = r.read(4).toInt()
        r.read(3); r.read(1)
        // utf-8 number
        val first = r.read(8).toInt()
        var num: Long; var extra: Int
        when {
            first and 0x80 == 0 -> { num = first.toLong(); extra = 0 }
            first and 0xE0 == 0xC0 -> { num = (first and 0x1F).toLong(); extra = 1 }
            first and 0xF0 == 0xE0 -> { num = (first and 0x0F).toLong(); extra = 2 }
            first and 0xF8 == 0xF0 -> { num = (first and 0x07).toLong(); extra = 3 }
            first and 0xFC == 0xF8 -> { num = (first and 0x03).toLong(); extra = 4 }
            else -> { num = (first and 0x01).toLong(); extra = 5 }
        }
        repeat(extra) { num = (num shl 6) or (r.read(8) and 0x3F) }
        val n = when (bsCode) {
            1 -> 192
            in 2..5 -> 576 shl (bsCode - 2)
            6 -> r.read(8).toInt() + 1
            7 -> r.read(16).toInt() + 1
            else -> 256 shl (bsCode - 8)
        }
        val headerLen = (r.pos / 8).toInt()
        val crc8 = r.read(8).toInt()
        check(crc8 == Crc.crc8(frame, 0, headerLen)) { "crc8 mismatch" }

        val bpsFor = IntArray(channels) { bitsPerSample }
        when (assign) { 8 -> bpsFor[1]++; 9 -> bpsFor[0]++; 10 -> bpsFor[1]++ }
        val ch = Array(channels) { c -> subframe(r, n, bpsFor[c]) }
        r.align()
        val bodyLen = (r.pos / 8).toInt()
        val crc16 = r.read(16).toInt()
        check(crc16 == Crc.crc16(frame, 0, bodyLen)) { "crc16 mismatch" }
        check(bodyLen + 2 == frame.size) { "trailing bytes" }

        val out = when (assign) {
            8 -> arrayOf(ch[0], IntArray(n) { ch[0][it] - ch[1][it] })
            9 -> arrayOf(IntArray(n) { ch[0][it] + ch[1][it] }, ch[1])
            10 -> {
                val l = IntArray(n); val rr = IntArray(n)
                for (i in 0 until n) {
                    var mid = ch[0][i] shl 1; val side = ch[1][i]
                    mid = mid or (side and 1)
                    l[i] = (mid + side) shr 1; rr[i] = (mid - side) shr 1
                }
                arrayOf(l, rr)
            }
            else -> ch
        }
        return Frame(out, num, frame.size)
    }

    private fun subframe(r: Reader, n: Int, bps: Int): IntArray {
        r.read(1)
        val type = r.read(6).toInt()
        check(r.read(1) == 0L) { "wasted bits unsupported" }
        return when {
            type == 0 -> { val v = r.signed(bps).toInt(); IntArray(n) { v } }
            type == 1 -> IntArray(n) { r.signed(bps).toInt() }
            type in 8..12 -> {
                val order = type - 8
                val x = IntArray(n)
                for (i in 0 until order) x[i] = r.signed(bps).toInt()
                check(r.read(2) == 0L)
                val po = r.read(4).toInt()
                val parts = 1 shl po
                var i = order
                for (p in 0 until parts) {
                    val k = r.read(4).toInt()
                    check(k != 15) { "escape unsupported" }
                    val cnt = (n shr po) - if (p == 0) order else 0
                    repeat(cnt) {
                        val u = (r.unary() shl k) or r.read(k)
                        val res = (u ushr 1) xor -(u and 1)
                        val pred: Long = when (order) {
                            0 -> 0
                            1 -> x[i - 1].toLong()
                            2 -> 2L * x[i - 1] - x[i - 2]
                            3 -> 3L * x[i - 1] - 3L * x[i - 2] + x[i - 3]
                            else -> 4L * x[i - 1] - 6L * x[i - 2] + 4L * x[i - 3] - x[i - 4]
                        }
                        x[i] = (pred + res).toInt(); i++
                    }
                }
                x
            }
            else -> error("unsupported subframe type $type")
        }
    }
}
