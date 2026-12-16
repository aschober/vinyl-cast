package tech.schober.vinylcast.sendspin.protocol

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolTest {
    private val hello = """
        {"type":"client/hello","payload":{
          "client_id":"abc","name":"Kitchen","version":1,
          "device_info":{"product_name":"ESP32 Speaker","manufacturer":"Acme"},
          "supported_roles":["player@v1","metadata@v1","controller@v1"],
          "player@v1_support":{
            "supported_formats":[
              {"codec":"opus","channels":2,"sample_rate":48000,"bit_depth":16},
              {"codec":"flac","channels":2,"sample_rate":48000,"bit_depth":24},
              {"codec":"pcm","channels":2,"sample_rate":48000,"bit_depth":16},
              {"codec":"pcm","channels":2,"sample_rate":44100,"bit_depth":16}
            ],
            "buffer_capacity":1048576,
            "supported_commands":["volume","mute"]}}}
    """.trimIndent()

    @Test fun parsesClientHello() {
        val env = Messages.parse(hello)!!
        assertEquals("client/hello", env.type)
        val h = Messages.parseClientHello(env.payload)
        assertEquals("abc", h.clientId)
        assertEquals("Kitchen", h.name)
        assertEquals(4, h.supportedFormats.size)
        assertEquals(1048576, h.bufferCapacity)
        assertEquals(setOf("volume", "mute"), h.supportedCommands)
        assertEquals("ESP32 Speaker", h.productName)
    }

    @Test fun negotiationFollowsPlayerPriority() {
        val h = Messages.parseClientHello(Messages.parse(hello)!!.payload)
        // opus first but not producible -> flac 24
        assertEquals(AudioFormat("flac", 48000, 2, 24),
            FormatNegotiator.choose(h.supportedFormats, 48000, CodecPreference.FOLLOW_PLAYER))
        assertEquals(AudioFormat("pcm", 48000, 2, 16),
            FormatNegotiator.choose(h.supportedFormats, 48000, CodecPreference.PREFER_PCM))
        assertEquals(AudioFormat("pcm", 44100, 2, 16),
            FormatNegotiator.choose(h.supportedFormats, 44100, CodecPreference.PREFER_FLAC))
        assertNull(FormatNegotiator.choose(h.supportedFormats, 96000, CodecPreference.FOLLOW_PLAYER))
        val pref = AudioFormat("pcm", 48000, 2, 16)
        assertEquals(pref, FormatNegotiator.choose(h.supportedFormats, 48000, CodecPreference.FOLLOW_PLAYER, pref))
    }

    @Test fun parsesLegacyParallelArrays() {
        val p = Messages.parse("""{"type":"client/hello","payload":{"client_id":"x","name":"n","supported_roles":["player"],
            "player_support":{"support_codecs":["pcm"],"support_sample_rates":[48000],"support_channels":[2],
            "support_bit_depth":[16],"buffer_capacity":100}}}""")!!
        val h = Messages.parseClientHello(p.payload)
        assertEquals(listOf(AudioFormat("pcm", 48000, 2, 16)), h.supportedFormats)
    }

    @Test fun buildsServerMessages() {
        val sh = Messages.parse(Messages.serverHello("sid", "Vinyl Cast", listOf("player@v1"), "playback"))!!
        assertEquals("server/hello", sh.type)
        assertEquals("sid", sh.payload["server_id"]!!.jsonPrimitive.content)
        assertEquals(1, sh.payload["version"]!!.jsonPrimitive.int)

        val st = Messages.parse(Messages.streamStart(AudioFormat("flac", 48000, 2, 16), "ZkxhQw==", 42))!!
        val player = st.payload["player"]!!.jsonObject
        assertEquals("flac", player["codec"]!!.jsonPrimitive.content)
        assertEquals("ZkxhQw==", player["codec_header"]!!.jsonPrimitive.content)
        assertEquals(42L, st.payload["server_transmitted"]!!.jsonPrimitive.long)
    }

    @Test fun binaryAudioHeader() {
        val ts = 0x0102030405060708L
        val f = BinaryFrames.audioChunk(ts, byteArrayOf(9, 9))
        assertEquals(11, f.size)
        assertEquals(4, f[0].toInt())
        assertEquals(1, f[1].toInt()); assertEquals(8, f[8].toInt())
        assertEquals(ts, BinaryFrames.readTimestamp(f))
    }
}
