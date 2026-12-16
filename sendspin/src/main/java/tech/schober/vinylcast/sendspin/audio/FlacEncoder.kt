package tech.schober.vinylcast.sendspin.audio

import java.io.ByteArrayOutputStream

/**
 * A small, dependency-free FLAC encoder.
 *
 * Every call to [encodeFrame] produces exactly one complete FLAC frame for one block of audio, which is
 * what Sendspin wants: one codec unit per audio chunk, so each chunk carries an exact timestamp.
 * Uses FIXED predictors (orders 0..4), stereo decorrelation (independent / left-side / side-right /
 * mid-side) and partitioned Rice coding, falling back to VERBATIM subframes when that is smaller.
 * Compression is typically within a few percent of `flac -2`.
 */
class FlacEncoder(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    /** Nominal samples per block (frame). All blocks must have this size except possibly the last. */
    val blockSize: Int,
) {
    init {
        require(channels in 1..8)
        require(bitsPerSample == 16 || bitsPerSample == 24) { "only 16/24-bit supported" }
        require(blockSize in 16..65535)
    }

    private var frameNumber = 0L

    /** `fLaC` marker followed by the STREAMINFO metadata block (marked as the last metadata block). */
    fun streamHeader(): ByteArray {
        val w = BitWriter(42)
        w.writeBytes(byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte()))
        w.write(1, 1)          // last-metadata-block flag
        w.write(0, 7)          // block type 0 = STREAMINFO
        w.write(34, 24)        // length
        w.write(blockSize.toLong(), 16) // min block size
        w.write(blockSize.toLong(), 16) // max block size
        w.write(0, 24)         // min frame size (unknown)
        w.write(0, 24)         // max frame size (unknown)
        w.write(sampleRate.toLong(), 20)
        w.write((channels - 1).toLong(), 3)
        w.write((bitsPerSample - 1).toLong(), 5)
        w.write(0, 36)         // total samples (unknown: live stream)
        repeat(16) { w.write(0, 8) } // MD5 (unknown)
        return w.toByteArray()
    }

    /** Encodes one frame. [planar] holds one IntArray per channel, all of the same length. */
    fun encodeFrame(planar: Array<IntArray>): ByteArray {
        require(planar.size == channels)
        val n = planar[0].size
        require(n in 1..65535)

        // Choose channel assignment.
        var assignment = channels - 1 // independent
        val subframes: List<Pair<IntArray, Int>> // (samples, bps)
        if (channels == 2) {
            val l = planar[0]; val r = planar[1]
            val side = IntArray(n) { l[it] - r[it] }
            val mid = IntArray(n) { (l[it] + r[it]) shr 1 }
            val bL = estimateBits(l); val bR = estimateBits(r)
            val bS = estimateBits(side); val bM = estimateBits(mid)
            val options = listOf(
                0b0001 to (bL + bR),
                0b1000 to (bL + bS),
                0b1001 to (bS + bR),
                0b1010 to (bM + bS),
            )
            assignment = options.minBy { it.second }.first
            subframes = when (assignment) {
                0b1000 -> listOf(l to bitsPerSample, side to bitsPerSample + 1)
                0b1001 -> listOf(side to bitsPerSample + 1, r to bitsPerSample)
                0b1010 -> listOf(mid to bitsPerSample, side to bitsPerSample + 1)
                else -> listOf(l to bitsPerSample, r to bitsPerSample)
            }
        } else {
            subframes = planar.map { it to bitsPerSample }
        }

        val w = BitWriter(n * channels * bitsPerSample / 8 + 64)
        // ---- frame header
        w.write(0x3FFE, 14) // sync
        w.write(0, 1)       // reserved
        w.write(0, 1)       // fixed-blocksize stream
        val bsCode: Int
        val bsExtraBits: Int
        when {
            n == 192 -> { bsCode = 1; bsExtraBits = 0 }
            n in listOf(576, 1152, 2304, 4608) -> { bsCode = 2 + Integer.numberOfTrailingZeros(n / 576); bsExtraBits = 0 }
            n in listOf(256, 512, 1024, 2048, 4096, 8192, 16384, 32768) -> { bsCode = 8 + Integer.numberOfTrailingZeros(n / 256); bsExtraBits = 0 }
            n <= 256 -> { bsCode = 6; bsExtraBits = 8 }
            else -> { bsCode = 7; bsExtraBits = 16 }
        }
        w.write(bsCode.toLong(), 4)
        val srCode = when (sampleRate) {
            88200 -> 1; 176400 -> 2; 192000 -> 3; 8000 -> 4; 16000 -> 5; 22050 -> 6
            24000 -> 7; 32000 -> 8; 44100 -> 9; 48000 -> 10; 96000 -> 11; else -> 0
        }
        w.write(srCode.toLong(), 4)
        w.write(assignment.toLong(), 4)
        w.write(if (bitsPerSample == 16) 4 else 6, 3)
        w.write(0, 1)
        writeUtf8Number(w, frameNumber)
        if (bsExtraBits > 0) w.write((n - 1).toLong(), bsExtraBits)
        val headerBytes = w.byteCount()
        w.write(Crc.crc8(w.buffer(), 0, headerBytes).toLong(), 8)

        // ---- subframes
        for ((samples, bps) in subframes) writeSubframe(w, samples, bps)

        // ---- footer
        w.alignToByte()
        val len = w.byteCount()
        w.write(Crc.crc16(w.buffer(), 0, len).toLong(), 16)
        frameNumber++
        return w.toByteArray()
    }

    // ------------------------------------------------------------------ subframes

    private fun estimateBits(x: IntArray): Long {
        // cheap estimate: best fixed order with a single Rice partition
        var best = Long.MAX_VALUE
        for (order in 0..minOf(4, x.size - 1)) {
            val res = residual(x, order)
            best = minOf(best, riceBitsSinglePartition(res))
        }
        return best
    }

    private fun residual(x: IntArray, order: Int): LongArray {
        val n = x.size
        val r = LongArray(n - order)
        for (i in order until n) {
            val v: Long = when (order) {
                0 -> x[i].toLong()
                1 -> x[i].toLong() - x[i - 1]
                2 -> x[i].toLong() - 2L * x[i - 1] + x[i - 2]
                3 -> x[i].toLong() - 3L * x[i - 1] + 3L * x[i - 2] - x[i - 3]
                else -> x[i].toLong() - 4L * x[i - 1] + 6L * x[i - 2] - 4L * x[i - 3] + x[i - 4]
            }
            r[i - order] = v
        }
        return r
    }

    private fun zigzag(v: Long): Long = (v shl 1) xor (v shr 63)

    private fun bestRiceParam(res: LongArray, from: Int, to: Int): Pair<Int, Long> {
        var sum = 0L
        for (i in from until to) sum += zigzag(res[i])
        val count = (to - from).coerceAtLeast(1)
        val mean = sum / count
        val k0 = (if (mean > 0) 63 - java.lang.Long.numberOfLeadingZeros(mean) else 0).coerceAtMost(MAX_RICE)
        var bestK = 0; var bestBits = Long.MAX_VALUE
        for (k in maxOf(0, k0 - 1)..minOf(MAX_RICE, k0 + 1)) {
            var bits = 0L
            for (i in from until to) bits += (zigzag(res[i]) ushr k) + 1 + k
            if (bits < bestBits) { bestBits = bits; bestK = k }
        }
        return bestK to bestBits
    }

    private fun riceBitsSinglePartition(res: LongArray): Long = bestRiceParam(res, 0, res.size).second

    private fun writeSubframe(w: BitWriter, x: IntArray, bps: Int) {
        val n = x.size
        // CONSTANT
        if (x.all { it == x[0] }) {
            w.write(0, 1); w.write(0b000000, 6); w.write(0, 1)
            w.writeSigned(x[0].toLong(), bps)
            return
        }
        val verbatimBits = n.toLong() * bps
        var bestOrder = -1
        var bestBits = verbatimBits
        var bestPartition: RicePlan? = null
        for (order in 0..minOf(4, n - 1)) {
            val res = residual(x, order)
            val plan = planRice(res, n, order)
            val bits = order.toLong() * bps + plan.bits
            if (bits < bestBits) { bestBits = bits; bestOrder = order; bestPartition = plan }
        }
        if (bestOrder < 0 || bestPartition == null) {
            w.write(0, 1); w.write(0b000001, 6); w.write(0, 1)
            for (s in x) w.writeSigned(s.toLong(), bps)
            return
        }
        w.write(0, 1); w.write((0b001000 or bestOrder).toLong(), 6); w.write(0, 1)
        for (i in 0 until bestOrder) w.writeSigned(x[i].toLong(), bps)
        val res = residual(x, bestOrder)
        val plan = bestPartition
        w.write(0, 2) // residual coding method 0: 4-bit Rice parameters
        w.write(plan.order.toLong(), 4)
        val partitions = 1 shl plan.order
        val perPartition = n shr plan.order
        var idx = 0
        for (p in 0 until partitions) {
            val count = if (p == 0) perPartition - bestOrder else perPartition
            val k = plan.params[p]
            w.write(k.toLong(), 4)
            for (i in 0 until count) {
                val u = zigzag(res[idx++])
                w.writeUnary(u ushr k)
                if (k > 0) w.write(u and ((1L shl k) - 1), k)
            }
        }
    }

    private class RicePlan(val order: Int, val params: IntArray, val bits: Long)

    private fun planRice(res: LongArray, n: Int, predictorOrder: Int): RicePlan {
        var best: RicePlan? = null
        var maxOrder = 0
        while (maxOrder < 8 && (n % (1 shl (maxOrder + 1)) == 0) && (n shr (maxOrder + 1)) > predictorOrder) {
            maxOrder++
        }
        for (po in 0..maxOrder) {
            val partitions = 1 shl po
            val per = n shr po
            val params = IntArray(partitions)
            var bits = 6L // method + partition order
            var start = 0
            for (p in 0 until partitions) {
                val count = if (p == 0) per - predictorOrder else per
                val (k, b) = bestRiceParam(res, start, start + count)
                params[p] = k
                bits += 4 + b
                start += count
            }
            if (best == null || bits < best.bits) best = RicePlan(po, params, bits)
        }
        return best!!
    }

    private fun BitWriter.write(value: Int, bits: Int) = write(value.toLong(), bits)

    companion object {
        private const val MAX_RICE = 14

        /**
         * Returns a copy of a fixed-blocksize [frame] carrying [frameNumber] instead of its own, with both
         * CRCs recomputed. Lets one encoded frame be sent to several players that each count from 0.
         */
        fun renumber(frame: ByteArray, frameNumber: Long): ByteArray {
            val lead = frame[4].toInt() and 0xFF
            val numLen = when {
                lead and 0x80 == 0 -> 1
                lead and 0xE0 == 0xC0 -> 2
                lead and 0xF0 == 0xE0 -> 3
                lead and 0xF8 == 0xF0 -> 4
                lead and 0xFC == 0xF8 -> 5
                else -> 6
            }
            val bsCode = (frame[2].toInt() and 0xF0) shr 4
            val extra = when (bsCode) { 6 -> 1; 7 -> 2; else -> 0 }
            val headerEnd = 4 + numLen + extra // exclusive, crc8 follows
            val body = frame.copyOfRange(headerEnd + 1, frame.size - 2)

            val w = BitWriter(frame.size + 8)
            w.writeBytes(frame.copyOfRange(0, 4))
            writeUtf8Number(w, frameNumber)
            w.writeBytes(frame.copyOfRange(4 + numLen, headerEnd))
            val hLen = w.byteCount()
            w.write(Crc.crc8(w.buffer(), 0, hLen).toLong(), 8)
            w.writeBytes(body)
            val len = w.byteCount()
            w.write(Crc.crc16(w.buffer(), 0, len).toLong(), 16)
            return w.toByteArray()
        }

        /** FLAC's UTF-8-style coded frame number. */
        internal fun writeUtf8Number(w: BitWriter, value: Long) {
            val v = value and 0x7FFFFFFFL // fixed-blocksize frame numbers are 31-bit; wrap
            when {
                v < 0x80 -> w.write(v, 8)
                v < 0x800 -> { w.write(0xC0L or (v shr 6), 8); w.write(0x80L or (v and 0x3F), 8) }
                v < 0x10000 -> {
                    w.write(0xE0L or (v shr 12), 8)
                    w.write(0x80L or ((v shr 6) and 0x3F), 8); w.write(0x80L or (v and 0x3F), 8)
                }
                v < 0x200000 -> {
                    w.write(0xF0L or (v shr 18), 8)
                    for (sh in intArrayOf(12, 6, 0)) w.write(0x80L or ((v shr sh) and 0x3F), 8)
                }
                v < 0x4000000 -> {
                    w.write(0xF8L or (v shr 24), 8)
                    for (sh in intArrayOf(18, 12, 6, 0)) w.write(0x80L or ((v shr sh) and 0x3F), 8)
                }
                else -> {
                    w.write(0xFCL or (v shr 30), 8)
                    for (sh in intArrayOf(24, 18, 12, 6, 0)) w.write(0x80L or ((v shr sh) and 0x3F), 8)
                }
            }
        }
    }
}

/** MSB-first bit writer. */
class BitWriter(initialCapacity: Int) {
    private var buf = ByteArray(maxOf(16, initialCapacity))
    private var bytePos = 0
    private var acc = 0L
    private var accBits = 0

    fun write(value: Long, bits: Int) {
        if (bits == 0) return
        var remaining = bits
        while (remaining > 0) {
            val take = minOf(remaining, 32)
            val part = (value ushr (remaining - take)) and ((1L shl take) - 1)
            acc = (acc shl take) or part
            accBits += take
            remaining -= take
            flushWhole()
        }
    }

    fun writeSigned(value: Long, bits: Int) = write(value and ((1L shl bits) - 1), bits)

    fun writeUnary(zeros: Long) {
        var z = zeros
        while (z >= 32) { write(0, 32); z -= 32 }
        write(1, (z + 1).toInt())
    }

    fun writeBytes(bytes: ByteArray) { for (b in bytes) write((b.toLong() and 0xFF), 8) }

    fun alignToByte() { if (accBits % 8 != 0) write(0, 8 - accBits % 8) }

    /** Bytes completely written so far (requires byte alignment for exact values). */
    fun byteCount(): Int { flushWhole(); return bytePos }

    fun buffer(): ByteArray = buf

    fun toByteArray(): ByteArray { alignToByte(); flushWhole(); return buf.copyOf(bytePos) }

    private fun flushWhole() {
        while (accBits >= 8) {
            if (bytePos == buf.size) buf = buf.copyOf(buf.size * 2)
            buf[bytePos++] = (acc ushr (accBits - 8)).toByte()
            accBits -= 8
        }
        acc = acc and ((1L shl accBits) - 1)
    }
}

object Crc {
    private val crc8Table = IntArray(256) { i ->
        var c = i
        repeat(8) { c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF }
        c
    }
    private val crc16Table = IntArray(256) { i ->
        var c = i shl 8
        repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x8005) and 0xFFFF else (c shl 1) and 0xFFFF }
        c
    }

    fun crc8(data: ByteArray, off: Int, len: Int): Int {
        var c = 0
        for (i in off until off + len) c = crc8Table[(c xor (data[i].toInt() and 0xFF)) and 0xFF]
        return c
    }

    fun crc16(data: ByteArray, off: Int, len: Int): Int {
        var c = 0
        for (i in off until off + len) c = ((c shl 8) xor crc16Table[((c shr 8) xor (data[i].toInt() and 0xFF)) and 0xFF]) and 0xFFFF
        return c
    }
}
