package tech.schober.vinylcast.sendspin.server

import tech.schober.vinylcast.sendspin.audio.FlacEncoder
import tech.schober.vinylcast.sendspin.crypto.KKpsk2Initiator
import tech.schober.vinylcast.sendspin.crypto.NoiseException
import tech.schober.vinylcast.sendspin.crypto.NoiseSuite
import tech.schober.vinylcast.sendspin.crypto.SecureChannel
import tech.schober.vinylcast.sendspin.crypto.SendspinKeys
import tech.schober.vinylcast.sendspin.crypto.TransportKeys
import tech.schober.vinylcast.sendspin.protocol.AudioFormat
import tech.schober.vinylcast.sendspin.protocol.BinaryFrames
import tech.schober.vinylcast.sendspin.protocol.ClientHello
import tech.schober.vinylcast.sendspin.protocol.Messages
import tech.schober.vinylcast.sendspin.protocol.Messages.int
import tech.schober.vinylcast.sendspin.protocol.Messages.long
import tech.schober.vinylcast.sendspin.protocol.Messages.str
import tech.schober.vinylcast.sendspin.protocol.Protocol
import kotlinx.serialization.json.JsonObject
import java.util.ArrayDeque

enum class SessionPhase { HANDSHAKE, PAIRING, READY, STREAMING, CLOSED }

/** How the connection is secured. */
enum class SessionSecurity {
    UNKNOWN,
    /** Original plain-JSON protocol (no encryption). */
    LEGACY,
    /** Noise, unpaired (Sentinel PSK) – only allowed when the player enables unpaired access. */
    UNPAIRED,
    /** Noise, paired (long-term PSK). */
    PAIRED,
}

/** Things a session needs from the server that owns it. */
interface SessionHost {
    val identity: ServerIdentity
    val serverName: String
    val clock: ServerClock
    val pairingStore: PairingStore
    fun onActivated(session: SendspinSession)
    fun onStateChanged(session: SendspinSession)
    fun onClosed(session: SendspinSession)
}

/**
 * Protocol state machine for one connection to a Sendspin client, independent of the transport and of
 * which side opened the WebSocket.
 *
 * Encrypted bring-up (current spec):
 * ```
 * client/init -> server/init + noise/handshake(msg1) -> noise/handshake(msg2)
 *   => [encrypted] server/hello -> client/hello -> server/activate -> group/update ...
 * ```
 * Pairing with a pairing token adds: `server/activate{pairing}` -> client/pair-init -> client/pair-finalize
 * -> server/pair-finalize -> in-band re-handshake on the new long-term PSK -> `server/activate{playback}`.
 *
 * Legacy bring-up: `client/hello` -> `server/hello` (plain JSON).
 */
class SendspinSession(
    val connectionId: String,
    val outbound: Boolean,
    private val transport: Transport,
    private val host: SessionHost,
) {
    @Volatile var phase = SessionPhase.HANDSHAKE; private set
    @Volatile var security = SessionSecurity.UNKNOWN; private set
    @Volatile var hello: ClientHello? = null; private set
    @Volatile var activeRoles: List<String> = emptyList(); private set
    @Volatile var format: AudioFormat? = null; private set
    @Volatile var volume: Int? = null; private set
    @Volatile var muted: Boolean? = null; private set
    @Volatile var available: Boolean = false; private set
    @Volatile var preferredFormat: AudioFormat? = null; private set
    @Volatile var goodbyeReason: String? = null; private set
    @Volatile var error: String? = null; private set
    /** True when the player only accepts paired servers and we hold no credential for it. */
    @Volatile var pairingRequired = false; private set
    @Volatile var droppedChunks = 0L; private set
    @Volatile var sentChunks = 0L; private set
    /** Noise client_id (static public key), known as soon as client/init arrives. */
    @Volatile var noiseClientId: String? = null; private set
    private var stateCommands: Set<String>? = null

    val clientId: String? get() = noiseClientId ?: hello?.clientId
    val name: String get() = hello?.name ?: transport.description
    val isPlayer: Boolean get() = activeRoles.any { it.startsWith("player") }
    val hasMetadata: Boolean get() = activeRoles.any { it.startsWith("metadata") }
    val supportsVolume: Boolean get() = "volume" in commands()
    val supportsMute: Boolean get() = "mute" in commands()
    val description: String get() = transport.description
    val isEncrypted: Boolean get() = security == SessionSecurity.PAIRED || security == SessionSecurity.UNPAIRED

    private fun commands(): Set<String> = stateCommands ?: hello?.supportedCommands ?: emptySet()

    // ---- Noise state
    private var suite: NoiseSuite? = null
    private var clientStatic: ByteArray? = null
    private var handshake: KKpsk2Initiator? = null
    private var handshakePskCategory = "sn"
    private var fallbackHandshake: (() -> KKpsk2Initiator)? = null
    private var channel: SecureChannel? = null
    private var rehandshakePsk: ByteArray? = null
    private var pairingPsk: ByteArray? = null
    private val sendLock = Any()

    // Buffer accounting: (completion time µs, bytes) of chunks the client may still be holding.
    private val inFlight = ArrayDeque<LongArray>()
    private var flacFrameNumber = 0L
    private var inFlightBytes = 0L

    // ------------------------------------------------------------------ inbound

    fun onText(text: String) {
        try {
            if (security == SessionSecurity.UNKNOWN) return onFirstMessage(text)
            if (phase == SessionPhase.HANDSHAKE && handshake != null) return onHandshakeMessage2(text)
            if (security == SessionSecurity.LEGACY) return handleJson(text)
            // Encrypted sessions carry no cleartext after the handshake.
            fail("Unexpected cleartext message after handshake")
        } catch (e: Exception) {
            fail("Protocol error: ${e.message}")
        }
    }

    fun onBinary(bytes: ByteArray) {
        val ch = channel ?: return
        try {
            val pt = ch.open(bytes) ?: return
            if ((pt[0].toInt() and 0xFF) == SecureChannel.TYPE_JSON) {
                handleJson(String(pt, 1, pt.size - 1, Charsets.UTF_8))
            }
            // Players send no binary data we use (source/visualizer roles are not activated).
        } catch (e: NoiseException) {
            fail("Encrypted message failed: ${e.message}")
        } catch (e: Exception) {
            fail("Protocol error: ${e.message}")
        }
    }

    fun onTransportClosed(reason: String?) {
        if (phase == SessionPhase.CLOSED) return
        phase = SessionPhase.CLOSED
        if (error == null && reason != null && goodbyeReason == null && reason.isNotBlank()) error = reason
        host.onClosed(this)
    }

    private fun onFirstMessage(text: String) {
        val env = Messages.parse(text) ?: return fail("Malformed first message")
        when (env.type) {
            "client/init" -> startNoise(text, env.payload)
            "client/hello" -> {
                security = SessionSecurity.LEGACY
                handleJson(text)
            }
            else -> fail("Unexpected first message ${env.type}")
        }
    }

    // ------------------------------------------------------------------ Noise bring-up

    private fun startNoise(clientInitText: String, p: JsonObject) {
        val version = p["version"]
        if (version?.toString() != "1") return reject("unsupported_version")
        val suite = p.str("suite")?.let(NoiseSuite::fromWire) ?: return reject("unsupported_suite")
        val clientId = p.str("client_id") ?: return reject("malformed")
        val clientPub = SendspinKeys.decodePeerId(clientId) ?: return reject("malformed")
        this.suite = suite
        this.clientStatic = clientPub
        this.noiseClientId = clientId
        security = SessionSecurity.UNPAIRED // until proven otherwise

        val store = host.pairingStore
        val lt = store.longTermPsk(clientId)
        val pr = if (lt == null) store.pairingPsk(clientId) else null
        val (psk, category) = when {
            lt != null -> lt to "lt"
            pr != null -> pr to "pr"
            else -> SendspinKeys.SENTINEL_PSK to "sn"
        }
        pairingPsk = pr
        handshakePskCategory = category

        val serverInit = Messages.serverInit(host.identity.serverId)
        val prologue = (clientInitText + serverInit).toByteArray(Charsets.UTF_8)
        val hs = KKpsk2Initiator(suite, host.identity.privateKey, clientPub, prologue, psk)
        val msg1Payload = Messages.noiseMsg1Payload(SendspinKeys.pskId(psk), category).toByteArray()
        val msg1 = hs.writeMessage1(msg1Payload)
        handshake = hs
        if (category != "sn") {
            // If the player lost the credential it answers under the Sentinel PSK. Message 1 is
            // replayed on the same ephemeral so message 2 can be verified under it.
            fallbackHandshake = {
                KKpsk2Initiator(suite, host.identity.privateKey, clientPub, prologue, SendspinKeys.SENTINEL_PSK, hs.ephemeralPrivate)
                    .also { it.writeMessage1(msg1Payload) }
            }
        }
        transport.sendText(serverInit)
        transport.sendText(Messages.noiseHandshake(SendspinKeys.b64url(msg1)))
    }

    private fun reject(reason: String) {
        transport.sendText(Messages.serverError(reason))
        fail("Player rejected: $reason")
    }

    private fun onHandshakeMessage2(text: String) {
        val env = Messages.parse(text) ?: return fail("Malformed handshake")
        if (env.type != "noise/handshake") return fail("Expected noise/handshake, got ${env.type}")
        val data = env.payload.str("data") ?: return fail("Malformed handshake")
        val msg2 = SendspinKeys.b64urlDecode(data)
        val hs = handshake!!
        val keys: TransportKeys = try {
            hs.readMessage2(msg2).second
        } catch (e: NoiseException) {
            val fb = fallbackHandshake ?: return fail("Handshake failed: player didn't accept our key")
            try {
                handshakePskCategory = "sn"
                fb().readMessage2(msg2).second
            } catch (e2: NoiseException) {
                return fail("Handshake failed")
            }
        }
        handshake = null
        fallbackHandshake = null
        channel = SecureChannel(keys)
        security = if (handshakePskCategory == "lt") SessionSecurity.PAIRED else SessionSecurity.UNPAIRED
        phase = SessionPhase.PAIRING // until server/activate
        sendJson(Messages.serverHello(host.serverName))
    }

    // ------------------------------------------------------------------ messages

    private fun handleJson(text: String) {
        val env = Messages.parse(text) ?: return
        val p = env.payload
        when (env.type) {
            "client/hello" -> handleHello(p)
            "client/time" -> handleTime(p)
            "client/state", "player/update" -> handleState(p)
            "client/goodbye" -> {
                goodbyeReason = p.str("reason") ?: "unknown"
                if (goodbyeReason == "pairing_required" || goodbyeReason == "unauthorized") pairingRequired = true
                host.onStateChanged(this)
            }
            "client/pair-init" -> Unit // pairing_psk: the finalize follows directly
            "client/pair-finalize" -> handlePairFinalize(p)
            "pair/abort" -> fail("Pairing aborted by player (${p.str("reason")})")
            "noise/handshake" -> handleRehandshakeMessage2(p)
            else -> Unit // controller/source/etc. are not activated
        }
    }

    private fun handleHello(p: JsonObject) {
        val h = Messages.parseClientHello(p)
        hello = h
        val roles = mutableListOf<String>()
        h.supportedRoles.firstOrNull { it == Protocol.ROLE_PLAYER || it == "player" }?.let(roles::add)
        h.supportedRoles.firstOrNull { it == Protocol.ROLE_METADATA || it == "metadata" }?.let(roles::add)

        if (security == SessionSecurity.LEGACY) {
            activeRoles = roles
            available = true
            transport.sendText(Messages.serverHello(host.identity.serverId, host.serverName, roles, "playback"))
            phase = SessionPhase.READY
            host.onActivated(this)
            return
        }

        // Encrypted: decide what to activate from the credential the handshake used.
        when {
            handshakePskCategory == "lt" -> activatePlayback(roles)
            handshakePskCategory == "pr" && (h.pairMethods.isEmpty() || Protocol.PAIR_METHOD_PSK in h.pairMethods) -> {
                rolesAfterPairing = roles
                sendJson(Messages.serverActivate(listOf(Protocol.ACTIVITY_PAIRING), emptyList(), Protocol.PAIR_METHOD_PSK))
                host.onStateChanged(this)
            }
            h.unpairedAccess -> activatePlayback(roles)
            else -> {
                pairingRequired = true
                sendJson(Messages.serverActivate(emptyList(), emptyList()))
                fail("Player requires pairing: enter its pairing token")
            }
        }
    }

    private var rolesAfterPairing: List<String> = emptyList()

    private fun activatePlayback(roles: List<String>) {
        activeRoles = roles
        pairingRequired = false
        sendJson(Messages.serverActivate(if (roles.isEmpty()) emptyList() else listOf(Protocol.ACTIVITY_PLAYBACK), roles))
        phase = SessionPhase.READY
        host.onActivated(this)
    }

    private fun handlePairFinalize(p: JsonObject) {
        val clientId = noiseClientId ?: return
        val psk = p.str("long_term_psk")?.let { runCatching { SendspinKeys.b64urlDecode(it) }.getOrNull() }
        if (psk == null || psk.size != 32 || psk.contentEquals(SendspinKeys.SENTINEL_PSK) ||
            (pairingPsk?.contentEquals(psk) == true)
        ) {
            sendJson(Messages.pairAbort("user_cancelled"))
            return fail("Pairing failed: invalid credential from player")
        }
        host.pairingStore.storeLongTermPsk(clientId, psk) // persist before acking
        host.pairingStore.clearPairingPsk(clientId)
        sendJson(Messages.serverPairFinalize())

        // In-band re-handshake onto the new long-term PSK; prologue = previous handshake hash.
        val ch = channel ?: return
        val hs = KKpsk2Initiator(suite!!, host.identity.privateKey, clientStatic!!, ch.keys.handshakeHash, psk)
        val msg1 = hs.writeMessage1(Messages.noiseMsg1Payload(SendspinKeys.pskId(psk), "lt").toByteArray())
        handshake = hs
        rehandshakePsk = psk
        sendJson(Messages.noiseHandshake(SendspinKeys.b64url(msg1)))
    }

    private fun handleRehandshakeMessage2(p: JsonObject) {
        val hs = handshake ?: return
        val data = p.str("data") ?: return fail("Malformed re-handshake")
        val keys = try { hs.readMessage2(SendspinKeys.b64urlDecode(data)).second } catch (e: NoiseException) {
            return fail("Re-handshake after pairing failed")
        }
        handshake = null
        rehandshakePsk = null
        synchronized(sendLock) { channel!!.keys = keys }
        security = SessionSecurity.PAIRED
        handshakePskCategory = "lt"
        activatePlayback(rolesAfterPairing) // first message under the new keys
    }

    private fun handleTime(p: JsonObject) {
        if (handshake != null) return // mid re-handshake
        val received = host.clock.nowMicros()
        val clientTx = p.long("client_transmitted") ?: return
        sendJson(Messages.serverTime(clientTx, received, host.clock.nowMicros()))
    }

    private fun handleState(p: JsonObject) {
        val s = Messages.parsePlayerState(p) ?: return
        s.volume?.let { volume = it }
        s.muted?.let { muted = it }
        s.supportedCommands?.let { stateCommands = it }
        s.preferredFormat?.let { preferredFormat = it }
        p.int("volume")?.let { volume = it } // tolerate flat player/update payloads
        val wasAvailable = available
        s.available?.let { available = it }
        if (security == SessionSecurity.LEGACY && s.available == null) available = true
        if (!wasAvailable && available && phase == SessionPhase.READY) host.onActivated(this)
        if (wasAvailable && !available && phase == SessionPhase.STREAMING) endStream()
        host.onStateChanged(this)
    }

    // ------------------------------------------------------------------ outbound

    private fun sendJson(json: String) {
        val ch = channel
        if (ch == null) { transport.sendText(json); return }
        synchronized(sendLock) { for (frame in ch.sealJson(json)) transport.sendBinary(frame) }
    }

    private fun sendBinaryMessage(plaintext: ByteArray) {
        val ch = channel
        if (ch == null) { transport.sendBinary(plaintext); return }
        synchronized(sendLock) { for (frame in ch.seal(plaintext)) transport.sendBinary(frame) }
    }

    val canStream: Boolean get() = isPlayer && available && (phase == SessionPhase.READY || phase == SessionPhase.STREAMING)

    fun sendGroupUpdate(playing: Boolean, groupId: String, groupName: String) {
        if (phase != SessionPhase.READY && phase != SessionPhase.STREAMING) return
        sendJson(Messages.groupUpdate(playing, groupId, groupName))
    }

    @Synchronized
    fun startStream(format: AudioFormat, codecHeaderBase64: String?) {
        if (!canStream) return
        this.format = format
        flacFrameNumber = 0
        if (phase != SessionPhase.STREAMING) { inFlight.clear(); inFlightBytes = 0 }
        sendJson(Messages.streamStart(format, codecHeaderBase64, host.clock.nowMicros()))
        phase = SessionPhase.STREAMING
        host.onStateChanged(this)
    }

    @Synchronized
    fun endStream() {
        if (phase != SessionPhase.STREAMING) return
        sendJson(Messages.streamEnd(listOf("player")))
        inFlight.clear(); inFlightBytes = 0
        phase = SessionPhase.READY
        host.onStateChanged(this)
    }

    fun markUnsupported(message: String) {
        error = message
        host.onStateChanged(this)
    }

    /**
     * Sends one audio chunk. Respects the player's advertised `buffer_capacity`: when the player would
     * already be holding that many bytes, the chunk is dropped rather than overflowing the player.
     * @return true if sent.
     */
    @Synchronized
    fun sendAudio(timestampMicros: Long, durationMicros: Long, encoded: ByteArray): Boolean {
        if (phase != SessionPhase.STREAMING || !transport.isOpen) return false
        // FLAC frames are encoded once for all players; each player's stream numbers frames from 0.
        val payload = if (format?.codec == Protocol.Codec.FLAC) FlacEncoder.renumber(encoded, flacFrameNumber) else encoded
        val now = host.clock.nowMicros()
        val frame = BinaryFrames.audioChunk(
            timestampMicros, payload,
            sendAheadMicros = if (security == SessionSecurity.LEGACY) null else timestampMicros - now,
        )
        val capacity = hello?.bufferCapacity
        if (capacity != null && capacity > 0) {
            while (inFlight.isNotEmpty() && inFlight.peekFirst()!![0] <= now) {
                inFlightBytes -= inFlight.pollFirst()!![1]
            }
            if (inFlightBytes + frame.size > capacity) {
                droppedChunks++
                return false
            }
            inFlight.addLast(longArrayOf(timestampMicros + durationMicros, frame.size.toLong()))
            inFlightBytes += frame.size
        }
        sendBinaryMessage(frame)
        sentChunks++
        flacFrameNumber++
        return true
    }

    fun sendMetadata(title: String?, artist: String?, album: String?) {
        if (!hasMetadata || (phase != SessionPhase.READY && phase != SessionPhase.STREAMING)) return
        sendJson(Messages.metadata(host.clock.nowMicros(), title, artist, album, null))
    }

    fun setVolume(v: Int) {
        if (!supportsVolume || phase == SessionPhase.CLOSED) return
        volume = v.coerceIn(0, 100)
        sendJson(Messages.playerVolume(v))
        host.onStateChanged(this)
    }

    fun setMuted(m: Boolean) {
        if (!supportsMute || phase == SessionPhase.CLOSED) return
        muted = m
        sendJson(Messages.playerMute(m))
        host.onStateChanged(this)
    }

    private fun fail(message: String) {
        if (error == null) error = message
        host.onStateChanged(this)
        close(1000, "")
    }

    fun close(code: Int = 1000, reason: String = "") {
        try { transport.close(code, reason) } catch (_: Exception) {}
    }
}
