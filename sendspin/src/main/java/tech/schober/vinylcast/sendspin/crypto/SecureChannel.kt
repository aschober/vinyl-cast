package tech.schober.vinylcast.sendspin.crypto

import java.io.ByteArrayOutputStream

/**
 * Sendspin's encrypted transport: every WebSocket binary message is one Noise transport message.
 * The decrypted plaintext's first byte is the message type (0 = JSON body, 1 = fragment, 4 = audio...).
 */
class SecureChannel(@Volatile var keys: TransportKeys) {
    private var reassembly: ByteArrayOutputStream? = null
    private var reassemblyType = 0

    /** Returns the WebSocket binary messages carrying [plaintext] (already type-prefixed). */
    fun seal(plaintext: ByteArray): List<ByteArray> {
        require(plaintext.isNotEmpty())
        val k = keys.send
        if (plaintext.size <= MAX_PLAINTEXT) return listOf(k.encrypt(EMPTY, plaintext))
        val out = mutableListOf<ByteArray>()
        val origType = plaintext[0]
        var pos = 1
        var first = true
        while (pos < plaintext.size) {
            val headerLen = if (first) 3 else 2
            val take = minOf(MAX_PLAINTEXT - headerLen, plaintext.size - pos)
            val last = pos + take >= plaintext.size
            val flags = (if (first) FLAG_FIRST else 0) or (if (last) FLAG_LAST else 0)
            val frame = ByteArray(headerLen + take)
            frame[0] = TYPE_FRAGMENT.toByte(); frame[1] = flags.toByte()
            if (first) frame[2] = origType
            System.arraycopy(plaintext, pos, frame, headerLen, take)
            out += k.encrypt(EMPTY, frame)
            pos += take; first = false
        }
        return out
    }

    fun sealJson(json: String): List<ByteArray> = seal(byteArrayOf(TYPE_JSON.toByte()) + json.toByteArray(Charsets.UTF_8))

    /** Decrypts one WebSocket message; returns a complete type-prefixed plaintext, or null if more fragments follow. */
    fun open(ciphertext: ByteArray): ByteArray? {
        val pt = keys.receive.decrypt(EMPTY, ciphertext)
        if (pt.isEmpty()) throw NoiseException("empty plaintext")
        val type = pt[0].toInt() and 0xFF
        if (type != TYPE_FRAGMENT) {
            if (reassembly != null) throw NoiseException("unexpected frame during fragmented message")
            return pt
        }
        if (pt.size < 2) throw NoiseException("fragment missing flags")
        val flags = pt[1].toInt() and 0xFF
        var dataStart = 2
        if (flags and FLAG_FIRST != 0) {
            if (reassembly != null || pt.size < 3) throw NoiseException("bad first fragment")
            reassembly = ByteArrayOutputStream(); reassemblyType = pt[2].toInt() and 0xFF; dataStart = 3
        }
        val buf = reassembly ?: throw NoiseException("continuation without first fragment")
        buf.write(pt, dataStart, pt.size - dataStart)
        if (buf.size() > MAX_REASSEMBLED) throw NoiseException("fragmented message too large")
        if (flags and FLAG_LAST == 0) return null
        reassembly = null
        return byteArrayOf(reassemblyType.toByte()) + buf.toByteArray()
    }

    companion object {
        const val TYPE_JSON = 0
        const val TYPE_FRAGMENT = 1
        const val FLAG_LAST = 0x01
        const val FLAG_FIRST = 0x02
        const val MAX_PLAINTEXT = 65535 - 16
        const val MAX_REASSEMBLED = 8 * 1024 * 1024
        private val EMPTY = ByteArray(0)
    }
}
