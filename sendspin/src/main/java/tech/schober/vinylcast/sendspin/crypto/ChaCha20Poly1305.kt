package tech.schober.vinylcast.sendspin.crypto

/**
 * Pure-Kotlin ChaCha20-Poly1305 AEAD (RFC 8439). Used only when the platform has no ChaCha20 cipher
 * (Android 8.1 and older); newer devices use Conscrypt's implementation.
 */
object ChaCha20Poly1305 {
    private const val TAG_SIZE = 16

    /** Returns ciphertext || 16-byte tag. */
    fun seal(key: ByteArray, nonce: ByteArray, ad: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 12)
        val out = ByteArray(plaintext.size + TAG_SIZE)
        chacha20(key, nonce, 1, plaintext, 0, plaintext.size, out, 0)
        val tag = tag(key, nonce, ad, out, plaintext.size)
        System.arraycopy(tag, 0, out, plaintext.size, TAG_SIZE)
        return out
    }

    /** Returns the plaintext, or null if the tag does not verify. */
    fun open(key: ByteArray, nonce: ByteArray, ad: ByteArray, sealed: ByteArray): ByteArray? {
        require(key.size == 32 && nonce.size == 12)
        if (sealed.size < TAG_SIZE) return null
        val ctLen = sealed.size - TAG_SIZE
        val expected = tag(key, nonce, ad, sealed, ctLen)
        var diff = 0
        for (i in 0 until TAG_SIZE) diff = diff or (expected[i].toInt() xor sealed[ctLen + i].toInt())
        if (diff != 0) return null
        val out = ByteArray(ctLen)
        chacha20(key, nonce, 1, sealed, 0, ctLen, out, 0)
        return out
    }

    private fun tag(key: ByteArray, nonce: ByteArray, ad: ByteArray, ct: ByteArray, ctLen: Int): ByteArray {
        val block0 = ByteArray(64)
        chacha20Block(key, nonce, 0, block0)
        val padAd = (16 - ad.size % 16) % 16
        val padCt = (16 - ctLen % 16) % 16
        val mac = ByteArray(ad.size + padAd + ctLen + padCt + 16)
        System.arraycopy(ad, 0, mac, 0, ad.size)
        System.arraycopy(ct, 0, mac, ad.size + padAd, ctLen)
        val lens = ad.size + padAd + ctLen + padCt
        putLe64(mac, lens, ad.size.toLong())
        putLe64(mac, lens + 8, ctLen.toLong())
        return poly1305(block0.copyOf(32), mac)
    }

    // ------------------------------------------------------------------ ChaCha20

    internal fun chacha20(
        key: ByteArray, nonce: ByteArray, counter: Int,
        input: ByteArray, inOff: Int, len: Int, output: ByteArray, outOff: Int,
    ) {
        val block = ByteArray(64)
        var ctr = counter
        var done = 0
        while (done < len) {
            chacha20Block(key, nonce, ctr++, block)
            val n = minOf(64, len - done)
            for (i in 0 until n) output[outOff + done + i] = (input[inOff + done + i].toInt() xor block[i].toInt()).toByte()
            done += n
        }
    }

    internal fun chacha20Block(key: ByteArray, nonce: ByteArray, counter: Int, out: ByteArray) {
        val s = IntArray(16)
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574
        for (i in 0 until 8) s[4 + i] = le32(key, i * 4)
        s[12] = counter
        for (i in 0 until 3) s[13 + i] = le32(nonce, i * 4)
        val x = s.copyOf()
        repeat(10) {
            qr(x, 0, 4, 8, 12); qr(x, 1, 5, 9, 13); qr(x, 2, 6, 10, 14); qr(x, 3, 7, 11, 15)
            qr(x, 0, 5, 10, 15); qr(x, 1, 6, 11, 12); qr(x, 2, 7, 8, 13); qr(x, 3, 4, 9, 14)
        }
        for (i in 0 until 16) {
            val v = x[i] + s[i]
            out[i * 4] = v.toByte(); out[i * 4 + 1] = (v ushr 8).toByte()
            out[i * 4 + 2] = (v ushr 16).toByte(); out[i * 4 + 3] = (v ushr 24).toByte()
        }
    }

    private fun qr(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
    }

    // ------------------------------------------------------------------ Poly1305 (26-bit limbs)

    internal fun poly1305(key: ByteArray, msg: ByteArray): ByteArray {
        val m26 = 0x3ffffffL
        val r0 = u32(key, 0) and 0x3ffffff
        val r1 = (u32(key, 3) ushr 2) and 0x3ffff03
        val r2 = (u32(key, 6) ushr 4) and 0x3ffc0ff
        val r3 = (u32(key, 9) ushr 6) and 0x3f03fff
        val r4 = (u32(key, 12) ushr 8) and 0x00fffff
        val s1 = r1 * 5; val s2 = r2 * 5; val s3 = r3 * 5; val s4 = r4 * 5
        var h0 = 0L; var h1 = 0L; var h2 = 0L; var h3 = 0L; var h4 = 0L

        val buf = ByteArray(16)
        var off = 0
        while (off < msg.size) {
            val n = minOf(16, msg.size - off)
            val hibit: Long
            val b: ByteArray
            val bo: Int
            if (n == 16) { b = msg; bo = off; hibit = 1L shl 24 } else {
                java.util.Arrays.fill(buf, 0); System.arraycopy(msg, off, buf, 0, n); buf[n] = 1
                b = buf; bo = 0; hibit = 0
            }
            h0 += u32(b, bo) and m26
            h1 += (u32(b, bo + 3) ushr 2) and m26
            h2 += (u32(b, bo + 6) ushr 4) and m26
            h3 += (u32(b, bo + 9) ushr 6) and m26
            h4 += (u32(b, bo + 12) ushr 8) or hibit

            val d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1
            var d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2
            var d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3
            var d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4
            var d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0
            var c = d0 ushr 26; h0 = d0 and m26
            d1 += c; c = d1 ushr 26; h1 = d1 and m26
            d2 += c; c = d2 ushr 26; h2 = d2 and m26
            d3 += c; c = d3 ushr 26; h3 = d3 and m26
            d4 += c; c = d4 ushr 26; h4 = d4 and m26
            h0 += c * 5; c = h0 ushr 26; h0 = h0 and m26
            h1 += c
            off += n
        }

        var c = h1 ushr 26; h1 = h1 and m26
        h2 += c; c = h2 ushr 26; h2 = h2 and m26
        h3 += c; c = h3 ushr 26; h3 = h3 and m26
        h4 += c; c = h4 ushr 26; h4 = h4 and m26
        h0 += c * 5; c = h0 ushr 26; h0 = h0 and m26
        h1 += c

        // h - p >= 0 ? h - p : h
        var g0 = h0 + 5; c = g0 ushr 26; g0 = g0 and m26
        var g1 = h1 + c; c = g1 ushr 26; g1 = g1 and m26
        var g2 = h2 + c; c = g2 ushr 26; g2 = g2 and m26
        var g3 = h3 + c; c = g3 ushr 26; g3 = g3 and m26
        val g4 = h4 + c - (1L shl 26)
        if (g4 >= 0) { h0 = g0; h1 = g1; h2 = g2; h3 = g3; h4 = g4 }

        val w0 = (h0 or (h1 shl 26)) and 0xffffffffL
        val w1 = ((h1 ushr 6) or (h2 shl 20)) and 0xffffffffL
        val w2 = ((h2 ushr 12) or (h3 shl 14)) and 0xffffffffL
        val w3 = ((h3 ushr 18) or (h4 shl 8)) and 0xffffffffL

        val out = ByteArray(16)
        var f = w0 + u32(key, 16); putLe32(out, 0, f)
        f = w1 + u32(key, 20) + (f ushr 32); putLe32(out, 4, f)
        f = w2 + u32(key, 24) + (f ushr 32); putLe32(out, 8, f)
        f = w3 + u32(key, 28) + (f ushr 32); putLe32(out, 12, f)
        return out
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun u32(b: ByteArray, o: Int): Long = le32(b, o).toLong() and 0xffffffffL

    private fun putLe32(b: ByteArray, o: Int, v: Long) {
        for (i in 0 until 4) b[o + i] = (v ushr (8 * i)).toByte()
    }

    private fun putLe64(b: ByteArray, o: Int, v: Long) {
        for (i in 0 until 8) b[o + i] = (v ushr (8 * i)).toByte()
    }
}
