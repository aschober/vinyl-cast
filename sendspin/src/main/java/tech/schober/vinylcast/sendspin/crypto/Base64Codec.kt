package tech.schober.vinylcast.sendspin.crypto

/**
 * Minimal base64 (RFC 4648), standard and URL-safe alphabets. `java.util.Base64` needs Android 8 and
 * `android.util.Base64` is not available in JVM unit tests, so Sendspin carries its own.
 */
object Base64Codec {
    private const val STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val DECODE = IntArray(128) { -1 }.also { t ->
        for (i in STD.indices) t[STD[i].code] = i
        t['-'.code] = 62; t['_'.code] = 63
    }

    fun encode(data: ByteArray, urlSafe: Boolean = false, padding: Boolean = true): String {
        val alphabet = if (urlSafe) URL else STD
        val sb = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i + 2 < data.size) {
            val n = (data[i].toInt() and 0xFF shl 16) or (data[i + 1].toInt() and 0xFF shl 8) or (data[i + 2].toInt() and 0xFF)
            sb.append(alphabet[n ushr 18 and 63]).append(alphabet[n ushr 12 and 63])
                .append(alphabet[n ushr 6 and 63]).append(alphabet[n and 63])
            i += 3
        }
        val rest = data.size - i
        if (rest > 0) {
            val n = (data[i].toInt() and 0xFF shl 16) or (if (rest == 2) data[i + 1].toInt() and 0xFF shl 8 else 0)
            sb.append(alphabet[n ushr 18 and 63]).append(alphabet[n ushr 12 and 63])
            if (rest == 2) sb.append(alphabet[n ushr 6 and 63])
            if (padding) repeat(3 - rest) { sb.append('=') }
        }
        return sb.toString()
    }

    /** Decodes either alphabet, with or without padding. Throws [IllegalArgumentException] if malformed. */
    fun decode(s: String): ByteArray {
        val text = s.trimEnd('=')
        require(text.length % 4 != 1) { "bad base64 length" }
        val out = ByteArray(text.length * 3 / 4)
        var buffer = 0; var bits = 0; var o = 0
        for (c in text) {
            val v = if (c.code < 128) DECODE[c.code] else -1
            require(v >= 0) { "bad base64 character" }
            buffer = (buffer shl 6) or v; bits += 6
            if (bits >= 8) { bits -= 8; out[o++] = (buffer ushr bits).toByte() }
        }
        return out
    }
}
