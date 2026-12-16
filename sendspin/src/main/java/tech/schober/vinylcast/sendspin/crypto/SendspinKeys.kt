package tech.schober.vinylcast.sendspin.crypto


/** Sendspin identifiers, PSK ids and pairing tokens. */
object SendspinKeys {
    val SENTINEL_PSK: ByteArray = NoiseHash.sha256("sendspin-sentinel-psk-v1".toByteArray())
    private val PSK_ID_LABEL = "sendspin-psk-id-v1".toByteArray()

    fun b64url(data: ByteArray): String = Base64Codec.encode(data, urlSafe = true, padding = false)
    fun b64urlDecode(s: String): ByteArray = Base64Codec.decode(s)

    fun pskId(psk: ByteArray): String = b64url(NoiseHash.sha256(PSK_ID_LABEL, psk))

    /** Decodes a 43-char base64url X25519 public key id, or null if malformed. */
    fun decodePeerId(id: String): ByteArray? {
        if (id.length != 43) return null
        return try { b64urlDecode(id).takeIf { it.size == 32 } } catch (_: Exception) { null }
    }

    data class PairingToken(val clientId: String, val pairingPsk: ByteArray)

    /**
     * Decodes a version-0 pairing token: `SP:0` + base32(client_key[32] || pairing_psk[32]) with padding
     * removed and the digit `2` written as `9`.
     */
    fun decodePairingToken(value: String): PairingToken? {
        val text = value.trim().filterNot { it.isWhitespace() }.uppercase().removePrefix("SP:")
        if (text.length < 2 || text[0] != '0') return null
        val bytes = base32Decode(text.substring(1).replace('9', '2')) ?: return null
        if (bytes.size < 64) return null
        return PairingToken(b64url(bytes.copyOfRange(0, 32)), bytes.copyOfRange(32, 64))
    }

    fun encodePairingToken(clientKey: ByteArray, psk: ByteArray): String =
        "SP:0" + base32Encode(clientKey + psk).replace('2', '9')

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    private fun base32Decode(s: String): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0L; var bits = 0
        for (c in s) {
            if (c == '=') break
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 5) or v.toLong(); bits += 5
            if (bits >= 8) { bits -= 8; out.write(((buffer shr bits) and 0xFF).toInt()) }
        }
        return out.toByteArray()
    }

    private fun base32Encode(data: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0L; var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toLong() and 0xFF); bits += 8
            while (bits >= 5) { bits -= 5; sb.append(ALPHABET[((buffer shr bits) and 31).toInt()]) }
        }
        if (bits > 0) sb.append(ALPHABET[((buffer shl (5 - bits)) and 31).toInt()])
        return sb.toString()
    }
}
