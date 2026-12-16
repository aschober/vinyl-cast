package tech.schober.vinylcast.sendspin.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPublicKeySpec
import javax.crypto.KeyAgreement

class CryptoTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun x25519Rfc7748Vectors() {
        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePub = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPriv = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPub = hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val shared = hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")
        assertArrayEquals(alicePub, X25519.publicKey(alicePriv))
        assertArrayEquals(bobPub, X25519.publicKey(bobPriv))
        assertArrayEquals(shared, X25519.sharedSecret(alicePriv, bobPub))
        assertArrayEquals(shared, X25519.sharedSecret(bobPriv, alicePub))
    }

    @Test fun x25519MatchesJdk() {
        val kpg = KeyPairGenerator.getInstance("X25519")
        repeat(5) {
            val jdkPair = kpg.generateKeyPair()
            val ourPriv = X25519.generatePrivateKey()
            val ourPub = X25519.publicKey(ourPriv)
            // JDK side computes DH with our public key
            val ka = KeyAgreement.getInstance("X25519")
            ka.init(jdkPair.private)
            val u = BigInteger(1, ourPub.reversedArray())
            val pubSpec = XECPublicKeySpec(NamedParameterSpec.X25519, u)
            ka.doPhase(KeyFactory.getInstance("X25519").generatePublic(pubSpec), true)
            val jdkShared = ka.generateSecret()
            // our side computes DH with JDK's public key (raw = last 32 bytes of X.509 encoding)
            val enc = jdkPair.public.encoded
            val jdkPubRaw = enc.copyOfRange(enc.size - 32, enc.size)
            assertArrayEquals(jdkShared, X25519.sharedSecret(ourPriv, jdkPubRaw))
        }
    }

    @Test fun sentinelPskIdMatchesSpec() {
        assertEquals("GFsV9tLaSQm9HcFWpKsgYQOr7wFTvNUtkmFwuVz3zoo", SendspinKeys.pskId(SendspinKeys.SENTINEL_PSK))
        assertArrayEquals(hex("1b5e24dbc1aed95fc2a5a338a90c05df44bd10f5ec1f4cd66cbf86272767b9d3"), SendspinKeys.SENTINEL_PSK)
    }

    @Test fun pairingTokenRoundTrip() {
        val key = ByteArray(32) { it.toByte() }
        val psk = ByteArray(32) { (200 - it).toByte() }
        val token = SendspinKeys.encodePairingToken(key, psk)
        assertEquals("SP:0", token.take(4))
        val d = SendspinKeys.decodePairingToken(" ${token.lowercase()} ")
        assertNotNull(d)
        assertEquals(SendspinKeys.b64url(key), d!!.clientId)
        assertArrayEquals(psk, d.pairingPsk)
        assertNull(SendspinKeys.decodePairingToken("SP:1ABC"))
    }

    @Test fun secureChannelRoundTripWithFragmentation() {
        for (suite in NoiseSuite.entries) {
            val k1 = ByteArray(32) { 1 }; val k2 = ByteArray(32) { 2 }
            val a = SecureChannel(TransportKeys(CipherState(suite, k1), CipherState(suite, k2), ByteArray(32)))
            val b = SecureChannel(TransportKeys(CipherState(suite, k2), CipherState(suite, k1), ByteArray(32)))
            val small = byteArrayOf(4) + ByteArray(100) { it.toByte() }
            assertArrayEquals(small, b.open(a.seal(small).single()))
            val big = byteArrayOf(0) + ByteArray(200_000) { (it * 7).toByte() }
            val frames = a.seal(big)
            assertEquals(4, frames.size)
            var out: ByteArray? = null
            for (f in frames) out = b.open(f)
            assertArrayEquals(big, out)
        }
    }
}
