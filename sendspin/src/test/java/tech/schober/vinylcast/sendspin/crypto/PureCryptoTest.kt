package tech.schober.vinylcast.sendspin.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class PureCryptoTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun chacha20BlockMatchesRfc8439() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = hex("000000090000004a00000000")
        val out = ByteArray(64)
        ChaCha20Poly1305.chacha20Block(key, nonce, 1, out)
        assertArrayEquals(hex("10f1e7e4d13b5915500fdd1fa32071c4"), out.copyOf(16))
    }

    @Test
    fun poly1305MatchesRfc8439() {
        val key = hex("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b")
        val tag = ChaCha20Poly1305.poly1305(key, "Cryptographic Forum Research Group".toByteArray())
        assertArrayEquals(hex("a8061dc1305136c6c22b8baf0c0127a9"), tag)
    }

    @Test
    fun aeadMatchesJdkAcrossSizes() {
        val rnd = Random(7)
        for (len in listOf(0, 1, 15, 16, 17, 63, 64, 65, 1000, 65535)) {
            val key = ByteArray(32).also(rnd::nextBytes)
            val nonce = ByteArray(12).also(rnd::nextBytes)
            val ad = ByteArray(len % 40).also(rnd::nextBytes)
            val pt = ByteArray(len).also(rnd::nextBytes)
            val jdk = Cipher.getInstance("ChaCha20-Poly1305").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
                updateAAD(ad); doFinal(pt)
            }
            val ours = ChaCha20Poly1305.seal(key, nonce, ad, pt)
            assertArrayEquals("len=$len", jdk, ours)
            assertArrayEquals(pt, ChaCha20Poly1305.open(key, nonce, ad, ours))
            ours[ours.size - 1] = (ours[ours.size - 1].toInt() xor 1).toByte()
            assertNull(ChaCha20Poly1305.open(key, nonce, ad, ours))
        }
    }

    @Test
    fun pureCipherStateInteroperatesWithPlatform() {
        val key = ByteArray(32) { (it * 3).toByte() }
        val pure = CipherState(NoiseSuite.CHACHAPOLY, key, forcePureKotlin = true)
        val platform = CipherState(NoiseSuite.CHACHAPOLY, key)
        repeat(3) { i ->
            val msg = "message $i".toByteArray()
            assertArrayEquals(msg, platform.decrypt(ByteArray(0), pure.encrypt(ByteArray(0), msg)))
        }
    }

    @Test
    fun base64MatchesJdk() {
        val rnd = Random(3)
        for (len in 0..70) {
            val data = ByteArray(len).also(rnd::nextBytes)
            assertEquals(Base64.getEncoder().encodeToString(data), Base64Codec.encode(data))
            val url = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
            assertEquals(url, Base64Codec.encode(data, urlSafe = true, padding = false))
            assertArrayEquals(data, Base64Codec.decode(url))
            assertArrayEquals(data, Base64Codec.decode(Base64.getEncoder().encodeToString(data)))
        }
    }
}
