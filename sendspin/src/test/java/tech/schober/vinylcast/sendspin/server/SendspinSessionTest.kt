package tech.schober.vinylcast.sendspin.server

import tech.schober.vinylcast.sendspin.protocol.BinaryFrames
import tech.schober.vinylcast.sendspin.protocol.Messages
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendspinSessionTest {
    private class FakeTransport : Transport {
        val texts = mutableListOf<String>()
        val binaries = mutableListOf<ByteArray>()
        var closed = false
        override val description = "fake"
        override fun sendText(text: String) { texts += text }
        override fun sendBinary(bytes: ByteArray) { binaries += bytes }
        override fun close(code: Int, reason: String) { closed = true }
        override val isOpen get() = !closed
        fun types() = texts.map { Messages.parse(it)!!.type }
    }

    private var now = 1_000_000L
    private val server = SendspinServer(ServerIdentity.generate(), "Vinyl Cast", InMemoryPairingStore(), clock = { now })

    private fun hello(formats: String, capacity: Int = 1_000_000) = """{"type":"client/hello","payload":{
        "client_id":"c1","name":"Den","version":1,"supported_roles":["player@v1","metadata@v1"],
        "player@v1_support":{"supported_formats":[$formats],"buffer_capacity":$capacity,
        "supported_commands":["volume","mute"]}}}"""

    private val pcm48 = """{"codec":"pcm","channels":2,"sample_rate":48000,"bit_depth":16}"""
    private val flac48 = """{"codec":"flac","channels":2,"sample_rate":48000,"bit_depth":16}"""

    @Test fun fullHandshakeAndStreaming() {
        val t = FakeTransport()
        val s = server.createSession("out:den", true, t)
        s.onText(hello(flac48))
        assertEquals(listOf("server/hello", "group/update", "server/state"), t.types())

        // clock sync
        s.onText("""{"type":"client/time","payload":{"client_transmitted":123}}""")
        val time = Messages.parse(t.texts.last())!!
        assertEquals("server/time", time.type)
        assertEquals(123L, time.payload["client_transmitted"]!!.jsonPrimitive.long)
        assertEquals(now, time.payload["server_received"]!!.jsonPrimitive.long)

        // start stream
        server.startStream(StreamParams(48000, 2, 960))
        val start = t.texts.map { Messages.parse(it)!! }.first { it.type == "stream/start" }
        val player = start.payload["player"]!!.jsonObject
        assertEquals("flac", player["codec"]!!.jsonPrimitive.content)
        assertNotNull(player["codec_header"])
        assertEquals(SessionPhase.STREAMING, s.phase)

        server.onAudioChunk(ShortArray(960 * 2) { (it % 100).toShort() }, now + 300_000)
        assertEquals(1, t.binaries.size)
        assertEquals(4, t.binaries[0][0].toInt())
        assertEquals(SessionSecurity.LEGACY, s.security)
        assertEquals(now + 300_000, BinaryFrames.readTimestamp(t.binaries[0]))

        // volume
        server.setVolume("out:den", 40)
        assertEquals("server/command", Messages.parse(t.texts.last())!!.type)

        server.stopStream()
        assertTrue(t.types().contains("stream/end"))
        assertEquals(SessionPhase.READY, s.phase)
    }

    @Test fun lateJoinerGetsStreamStartImmediately() {
        server.startStream(StreamParams(48000, 2, 960))
        val t = FakeTransport()
        val s = server.createSession("in:x", false, t)
        s.onText(hello(pcm48))
        assertTrue(t.types().contains("stream/start"))
        server.onAudioChunk(ShortArray(1920), now + 300_000)
        assertEquals(9 + 3840, t.binaries.single().size)
    }

    @Test fun respectsBufferCapacity() {
        server.startStream(StreamParams(48000, 2, 960))
        val t = FakeTransport()
        val s = server.createSession("in:x", false, t)
        s.onText(hello(pcm48, capacity = 3849 * 3))
        repeat(5) { i -> server.onAudioChunk(ShortArray(1920), now + 300_000 + i * 20_000L) }
        assertEquals(3, t.binaries.size)
        assertEquals(2, s.droppedChunks)
        now += 400_000 // player has played them out
        server.onAudioChunk(ShortArray(1920), now + 300_000)
        assertEquals(4, t.binaries.size)
    }

    @Test fun incompatiblePlayerIsReported() {
        server.startStream(StreamParams(48000, 2, 960))
        val t = FakeTransport()
        val s = server.createSession("in:x", false, t)
        s.onText(hello("""{"codec":"opus","channels":2,"sample_rate":48000,"bit_depth":16}"""))
        assertTrue(s.error!!.contains("No compatible format"))
        assertTrue("stream/start" !in t.types())
    }

    @Test fun goodbyeAndEncryptedClients() {
        val t = FakeTransport()
        val s = server.createSession("out:a", true, t)
        s.onText(hello(pcm48))
        s.onText("""{"type":"client/goodbye","payload":{"reason":"another_server"}}""")
        assertEquals("another_server", s.goodbyeReason)

        val t2 = FakeTransport()
        val s2 = server.createSession("out:b", true, t2)
        s2.onText("""{"type":"client/init","payload":{"client_id":"x","version":1,"suite":"25519_ChaChaPoly_SHA256"}}""")
        assertTrue(t2.closed)
        assertEquals(listOf("server/error"), t2.types())
    }

    @Test fun encryptedClientInitStartsNoiseHandshake() {
        val clientKey = tech.schober.vinylcast.sendspin.crypto.X25519.publicKey(tech.schober.vinylcast.sendspin.crypto.X25519.generatePrivateKey())
        val id = tech.schober.vinylcast.sendspin.crypto.SendspinKeys.b64url(clientKey)
        val t = FakeTransport()
        val s = server.createSession("out:c", true, t)
        s.onText("""{"type":"client/init","payload":{"client_id":"$id","version":1,"suite":"25519_ChaChaPoly_SHA256"}}""")
        assertEquals(listOf("server/init", "noise/handshake"), t.types())
        assertEquals(id, s.clientId)
        assertEquals(SessionPhase.HANDSHAKE, s.phase)
    }
}
