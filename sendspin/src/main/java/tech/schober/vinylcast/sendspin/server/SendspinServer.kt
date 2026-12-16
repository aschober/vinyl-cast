package tech.schober.vinylcast.sendspin.server

import tech.schober.vinylcast.sendspin.audio.FlacEncoder
import tech.schober.vinylcast.sendspin.crypto.SendspinKeys
import tech.schober.vinylcast.sendspin.audio.PcmConvert
import tech.schober.vinylcast.sendspin.protocol.AudioFormat
import tech.schober.vinylcast.sendspin.protocol.CodecPreference
import tech.schober.vinylcast.sendspin.protocol.FormatNegotiator
import tech.schober.vinylcast.sendspin.protocol.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import tech.schober.vinylcast.sendspin.crypto.Base64Codec
import java.util.concurrent.ConcurrentHashMap

/** Parameters of the live capture stream that feeds every player. */
data class StreamParams(
    val sampleRate: Int,
    val captureChannels: Int,
    val chunkFrames: Int,
) {
    val chunkDurationMicros: Long get() = chunkFrames * 1_000_000L / sampleRate
}

data class Metadata(val title: String?, val artist: String?, val album: String?)

/** UI-facing snapshot of a connected player. */
data class SessionSnapshot(
    val connectionId: String,
    val clientId: String?,
    val name: String,
    val address: String,
    val outbound: Boolean,
    val phase: SessionPhase,
    val format: AudioFormat?,
    val volume: Int?,
    val muted: Boolean?,
    val supportsVolume: Boolean,
    val supportsMute: Boolean,
    val error: String?,
    val goodbyeReason: String?,
    val droppedChunks: Long,
    val security: SessionSecurity,
    val pairingRequired: Boolean,
    val available: Boolean,
)

/**
 * The Sendspin server: owns all sessions, negotiates formats, encodes each captured chunk once per
 * distinct output format, and fans it out to every streaming player as one synchronized group.
 */
class SendspinServer(
    override val identity: ServerIdentity,
    override val serverName: String,
    override val pairingStore: PairingStore = InMemoryPairingStore(),
    override val clock: ServerClock = ServerClock.SYSTEM,
) : SessionHost {

    /** 43-char base64url group id, as the current spec requires. */
    val groupId: String = SendspinKeys.b64url(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) })
    var groupName: String = "Vinyl Cast"

    private val sessions = ConcurrentHashMap<String, SendspinSession>()
    private val _snapshots = MutableStateFlow<List<SessionSnapshot>>(emptyList())
    val snapshots: StateFlow<List<SessionSnapshot>> = _snapshots

    /** Optional hook: called when a session closes (used to drive reconnects). */
    var onSessionClosed: ((SendspinSession) -> Unit)? = null

    @Volatile var codecPreference = CodecPreference.FOLLOW_PLAYER
    @Volatile private var params: StreamParams? = null
    @Volatile private var metadata = Metadata("Vinyl", null, null)

    private val flacEncoders = ConcurrentHashMap<String, FlacEncoder>()

    val isStreaming: Boolean get() = params != null

    fun createSession(connectionId: String, outbound: Boolean, transport: Transport): SendspinSession {
        val s = SendspinSession(connectionId, outbound, transport, this)
        sessions.put(connectionId, s)?.close()
        publish()
        return s
    }

    fun session(connectionId: String): SendspinSession? = sessions[connectionId]
    fun allSessions(): Collection<SendspinSession> = sessions.values

    // ------------------------------------------------------------------ stream control

    @Synchronized
    fun startStream(p: StreamParams) {
        params = p
        flacEncoders.clear()
        for (s in sessions.values) beginForSession(s, p)
        publish()
    }

    @Synchronized
    fun stopStream() {
        params = null
        for (s in sessions.values) {
            s.endStream()
            s.sendGroupUpdate(false, groupId, groupName)
        }
        flacEncoders.clear()
        publish()
    }

    /** Re-negotiates every player's format (e.g. after the user changes codec preference). */
    @Synchronized
    fun renegotiate() {
        val p = params ?: return
        for (s in sessions.values) if (s.isPlayer) beginForSession(s, p, force = false)
    }

    private fun beginForSession(s: SendspinSession, p: StreamParams, force: Boolean = true) {
        if (!s.canStream) return
        val hello = s.hello ?: return
        val format = FormatNegotiator.choose(hello.supportedFormats, p.sampleRate, codecPreference, s.preferredFormat)
        if (format == null) {
            s.markUnsupported("No compatible format (player needs ${hello.supportedFormats.joinToString()})")
            return
        }
        if (!force && s.phase == SessionPhase.STREAMING && s.format == format) return
        s.sendGroupUpdate(true, groupId, groupName)
        s.startStream(format, codecHeaderFor(format, p))
        s.sendMetadata(metadata.title, metadata.artist, metadata.album)
    }

    private fun flacEncoder(format: AudioFormat, p: StreamParams): FlacEncoder =
        flacEncoders.getOrPut(format.key) {
            FlacEncoder(format.sampleRate, format.channels, format.bitDepth, p.chunkFrames)
        }

    private fun codecHeaderFor(format: AudioFormat, p: StreamParams): String? = when (format.codec) {
        Protocol.Codec.FLAC -> Base64Codec.encode(flacEncoder(format, p).streamHeader())
        else -> null
    }

    /**
     * Feeds one captured chunk (16-bit interleaved PCM, exactly [StreamParams.chunkFrames] frames) to all
     * players. [playAtMicros] is the server-clock time the first sample should be heard.
     * Called on the capture thread.
     */
    fun onAudioChunk(pcm: ShortArray, playAtMicros: Long) {
        val p = params ?: return
        val encoded = HashMap<String, ByteArray>(4)
        val duration = (pcm.size / p.captureChannels) * 1_000_000L / p.sampleRate
        for (s in sessions.values) {
            if (s.phase != SessionPhase.STREAMING) continue
            val f = s.format ?: continue
            val payload = encoded.getOrPut(f.key) { encode(pcm, p, f) }
            s.sendAudio(playAtMicros, duration, payload)
        }
    }

    private fun encode(pcm: ShortArray, p: StreamParams, f: AudioFormat): ByteArray = when (f.codec) {
        Protocol.Codec.FLAC -> flacEncoder(f, p).encodeFrame(
            PcmConvert.toPlanar(pcm, p.captureChannels, f.channels, if (f.bitDepth == 24) 8 else 0)
        )
        else -> PcmConvert.toPcmBytes(pcm, p.captureChannels, f.channels, f.bitDepth)
    }

    fun setMetadata(m: Metadata) {
        metadata = m
        for (s in sessions.values) s.sendMetadata(m.title, m.artist, m.album)
    }

    fun setVolume(connectionId: String, v: Int) { sessions[connectionId]?.setVolume(v) }
    fun setMuted(connectionId: String, m: Boolean) { sessions[connectionId]?.setMuted(m) }

    fun closeSession(connectionId: String) {
        sessions[connectionId]?.let { s ->
            s.endStream()
            s.close(1000, "removed")
        }
    }

    fun closeAll() {
        for (s in sessions.values) { s.endStream(); s.close(1001, "server stopping") }
    }

    // ------------------------------------------------------------------ SessionHost

    override fun onActivated(session: SendspinSession) {
        if (!session.isPlayer) session.markUnsupported("Client has no player role")
        synchronized(this) {
            val p = params
            if (p != null && session.canStream) {
                beginForSession(session, p)
            } else {
                session.sendGroupUpdate(false, groupId, groupName)
                session.sendMetadata(metadata.title, metadata.artist, metadata.album)
            }
        }
        publish()
    }

    override fun onStateChanged(session: SendspinSession) {
        // A player can announce a preferred format later via client/state.
        val p = params
        if (p != null && session.phase == SessionPhase.STREAMING && codecPreference == CodecPreference.FOLLOW_PLAYER) {
            val pref = session.preferredFormat
            if (pref != null && pref != session.format && FormatNegotiator.canProduce(pref, p.sampleRate)) {
                synchronized(this) { beginForSession(session, p) }
            }
        }
        publish()
    }

    override fun onClosed(session: SendspinSession) {
        sessions.remove(session.connectionId, session)
        publish()
        onSessionClosed?.invoke(session)
    }

    private fun publish() {
        _snapshots.value = sessions.values.map {
            SessionSnapshot(
                connectionId = it.connectionId,
                clientId = it.clientId,
                name = it.name,
                address = it.description,
                outbound = it.outbound,
                phase = it.phase,
                format = it.format,
                volume = it.volume,
                muted = it.muted,
                supportsVolume = it.supportsVolume,
                supportsMute = it.supportsMute,
                error = it.error,
                goodbyeReason = it.goodbyeReason,
                droppedChunks = it.droppedChunks,
                security = it.security,
                pairingRequired = it.pairingRequired,
                available = it.available,
            )
        }.sortedBy { it.name.lowercase() }
    }
}
