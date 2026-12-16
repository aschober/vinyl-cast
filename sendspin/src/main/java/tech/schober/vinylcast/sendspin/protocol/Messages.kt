package tech.schober.vinylcast.sendspin.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A parsed Sendspin JSON message: `{"type": "...", "payload": {...}}`. */
data class Envelope(val type: String, val payload: JsonObject)

/** What the server learns from `client/hello`. */
data class ClientHello(
    val clientId: String,
    val name: String,
    val supportedRoles: List<String>,
    val supportedFormats: List<AudioFormat>,
    val bufferCapacity: Int?,
    val supportedCommands: Set<String>,
    val productName: String?,
    val manufacturer: String?,
    /** Current spec: whether the player admits playback from servers it has not paired with. */
    val unpairedAccess: Boolean = false,
    /** Current spec: pairing methods the player offers (keys of `supported_pair_methods`). */
    val pairMethods: Set<String> = emptySet(),
)

/** Player-related fields of `client/state`. All optional: state updates may be partial. */
data class PlayerState(
    val volume: Int? = null,
    val muted: Boolean? = null,
    val state: String? = null,
    val supportedCommands: Set<String>? = null,
    val preferredFormat: AudioFormat? = null,
    val outputDelayMs: Int? = null,
    val minBufferMs: Int? = null,
    val available: Boolean? = null,
)

object Messages {
    val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(text: String): Envelope? = try {
        val root = json.parseToJsonElement(text).jsonObject
        val type = root["type"]?.jsonPrimitive?.contentOrNull ?: return null
        val payload = (root["payload"] as? JsonObject) ?: JsonObject(emptyMap())
        Envelope(type, payload)
    } catch (e: Exception) {
        null
    }

    fun encode(type: String, payload: JsonObject): String =
        buildJsonObject {
            put("type", type)
            put("payload", payload)
        }.toString()

    // ---------------------------------------------------------------- parsing

    fun parseClientHello(p: JsonObject): ClientHello {
        val roles = p.strList("supported_roles")
        // Current spec: "player@v1_support"; earlier drafts: "player_support".
        val support = p.obj("player@v1_support") ?: p.obj("player_support")
        val formats = mutableListOf<AudioFormat>()
        support?.arr("supported_formats")?.forEach { el ->
            (el as? JsonObject)?.let { parseFormat(it) }?.let(formats::add)
        }
        if (formats.isEmpty() && support != null) {
            // Very early drafts: parallel arrays support_codecs / support_sample_rates / ...
            val codecs = support.strList("support_codecs")
            val rates = support.intList("support_sample_rates")
            val chans = support.intList("support_channels")
            val depths = support.intList("support_bit_depth")
            for (c in codecs) for (r in rates) for (ch in chans) for (d in depths) {
                formats += AudioFormat(c, r, ch, d)
            }
        }
        val device = p.obj("device_info")
        return ClientHello(
            clientId = p.str("client_id") ?: "",
            name = p.str("name") ?: "Sendspin player",
            supportedRoles = roles,
            supportedFormats = formats,
            bufferCapacity = support?.int("buffer_capacity"),
            supportedCommands = support?.strList("supported_commands")?.toSet() ?: emptySet(),
            productName = device?.str("product_name"),
            manufacturer = device?.str("manufacturer"),
            unpairedAccess = p.obj("unpaired_access")?.bool("enabled") ?: false,
            pairMethods = p.obj("supported_pair_methods")?.keys ?: emptySet(),
        )
    }

    fun parseFormat(o: JsonObject): AudioFormat? {
        val codec = o.str("codec") ?: return null
        val rate = o.int("sample_rate") ?: return null
        val channels = o.int("channels") ?: return null
        val depth = o.int("bit_depth") ?: 16
        return AudioFormat(codec, rate, channels, depth)
    }

    fun parsePlayerState(p: JsonObject): PlayerState? {
        val player = p.obj("player") ?: return if (p.containsKey("available")) {
            PlayerState(available = p.bool("available"))
        } else null
        return PlayerState(
            volume = player.int("volume"),
            muted = player.bool("muted"),
            state = player.str("state"),
            supportedCommands = player.arr("supported_commands")?.let { _ -> player.strList("supported_commands").toSet() },
            preferredFormat = player.obj("format")?.let(::parseFormat),
            outputDelayMs = player.int("output_delay_ms"),
            minBufferMs = player.int("min_buffer_ms"),
            available = p.bool("available"),
        )
    }

    // ---------------------------------------------------------------- building

    fun serverHello(serverId: String, name: String, activeRoles: List<String>, reason: String): String =
        encode("server/hello", buildJsonObject {
            put("server_id", serverId)
            put("name", name)
            put("version", Protocol.VERSION)
            putJsonArray("active_roles") { activeRoles.forEach { add(JsonPrimitive(it)) } }
            put("connection_reason", reason)
        })

    // ---- encrypted-transport bring-up (cleartext) and activation

    fun serverInit(serverId: String): String =
        encode("server/init", buildJsonObject {
            put("server_id", serverId)
            put("version", Protocol.VERSION)
        })

    fun serverError(reason: String): String =
        encode("server/error", buildJsonObject { put("reason", reason) })

    fun noiseHandshake(dataB64Url: String): String =
        encode("noise/handshake", buildJsonObject { put("data", dataB64Url) })

    /** Plaintext payload of Noise message 1. */
    fun noiseMsg1Payload(pskId: String, category: String): String =
        buildJsonObject {
            put("psk_id", pskId)
            put("psk_category", category)
        }.toString()

    /** Current-spec `server/hello` (sent first, encrypted, right after the handshake). */
    fun serverHello(name: String): String =
        encode("server/hello", buildJsonObject { put("name", name) })

    fun serverActivate(activities: List<String>, activeRoles: List<String>, pairingMethod: String? = null): String =
        encode("server/activate", buildJsonObject {
            putJsonArray("activities") { activities.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("active_roles") { activeRoles.forEach { add(JsonPrimitive(it)) } }
            if (pairingMethod != null) putJsonObject("pairing") { put("method", pairingMethod) }
        })

    fun serverPairFinalize(): String = encode("server/pair-finalize", JsonObject(emptyMap()))

    fun pairAbort(reason: String): String = encode("pair/abort", buildJsonObject { put("reason", reason) })

    fun serverTime(clientTransmitted: Long, serverReceived: Long, serverTransmitted: Long): String =
        encode("server/time", buildJsonObject {
            put("client_transmitted", clientTransmitted)
            put("server_received", serverReceived)
            put("server_transmitted", serverTransmitted)
        })

    fun groupUpdate(playing: Boolean, groupId: String, groupName: String): String =
        encode("group/update", buildJsonObject {
            put("playback_state", if (playing) "playing" else "stopped")
            put("group_id", groupId)
            put("group_name", groupName)
        })

    fun streamStart(format: AudioFormat, codecHeaderBase64: String?, serverTransmitted: Long): String =
        encode("stream/start", buildJsonObject {
            put("server_transmitted", serverTransmitted)
            putJsonObject("player") {
                put("codec", format.codec)
                put("sample_rate", format.sampleRate)
                put("channels", format.channels)
                put("bit_depth", format.bitDepth)
                if (codecHeaderBase64 != null) put("codec_header", codecHeaderBase64)
            }
        })

    fun streamEnd(roles: List<String>? = null): String =
        encode("stream/end", buildJsonObject {
            if (roles != null) putJsonArray("roles") { roles.forEach { add(JsonPrimitive(it)) } }
        })

    fun streamClear(serverTransmitted: Long): String =
        encode("stream/clear", buildJsonObject {
            put("server_transmitted", serverTransmitted)
            putJsonArray("roles") { add(JsonPrimitive("player")) }
        })

    fun playerVolume(volume: Int): String =
        encode("server/command", buildJsonObject {
            putJsonObject("player") {
                put("command", "volume")
                put("volume", volume.coerceIn(0, 100))
            }
        })

    fun playerMute(mute: Boolean): String =
        encode("server/command", buildJsonObject {
            putJsonObject("player") {
                put("command", "mute")
                put("mute", mute)
            }
        })

    fun metadata(
        timestampMicros: Long,
        title: String?,
        artist: String?,
        album: String?,
        progressMs: Long?,
    ): String = encode("server/state", buildJsonObject {
        putJsonObject("metadata") {
            put("timestamp", timestampMicros)
            put("title", title.orNullJson())
            put("artist", artist.orNullJson())
            put("album", album.orNullJson())
            put("album_artist", JsonNull)
            put("artwork_url", JsonNull)
            put("year", JsonNull)
            put("track", JsonNull)
            if (progressMs != null) {
                putJsonObject("progress") {
                    put("track_progress", progressMs)
                    put("track_duration", 0)
                    put("playback_speed", 1000)
                }
            }
        }
    })

    // ---------------------------------------------------------------- helpers

    private fun String?.orNullJson(): JsonElement =
        if (this.isNullOrBlank()) JsonNull else JsonPrimitive(this)

    internal fun JsonObject.obj(k: String) = this[k] as? JsonObject
    internal fun JsonObject.arr(k: String) = this[k] as? JsonArray
    internal fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    internal fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
    internal fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.longOrNull
    internal fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
    internal fun JsonObject.strList(k: String): List<String> =
        arr(k)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
    internal fun JsonObject.intList(k: String): List<Int> =
        arr(k)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull } ?: emptyList()
}
