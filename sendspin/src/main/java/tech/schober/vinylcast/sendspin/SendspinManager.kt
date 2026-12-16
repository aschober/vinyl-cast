package tech.schober.vinylcast.sendspin

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import tech.schober.vinylcast.sendspin.audio.PcmRechunker
import tech.schober.vinylcast.sendspin.crypto.SendspinKeys
import tech.schober.vinylcast.sendspin.net.DiscoveredPlayer
import tech.schober.vinylcast.sendspin.net.Discovery
import tech.schober.vinylcast.sendspin.net.InboundServer
import tech.schober.vinylcast.sendspin.net.OutboundConnections
import tech.schober.vinylcast.sendspin.protocol.CodecPreference
import tech.schober.vinylcast.sendspin.protocol.Protocol
import tech.schober.vinylcast.sendspin.server.Metadata
import tech.schober.vinylcast.sendspin.server.PairingStore
import tech.schober.vinylcast.sendspin.server.SendspinServer
import tech.schober.vinylcast.sendspin.server.ServerIdentity
import tech.schober.vinylcast.sendspin.server.SessionPhase
import tech.schober.vinylcast.sendspin.server.SessionSecurity
import tech.schober.vinylcast.sendspin.server.SessionSnapshot
import tech.schober.vinylcast.sendspin.server.StreamParams
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** One row in the Sendspin speaker list: an mDNS-discovered player and/or a live session. */
data class SendspinPlayer(
    val key: String,
    val name: String,
    val discovered: DiscoveredPlayer?,
    val session: SessionSnapshot?,
    val selected: Boolean,
    /** Why we are not connecting to this selected player, if we aren't. */
    val blockedReason: String?,
) {
    /** A connection id usable with [SendspinManager.setVolume] and friends, or null if not connected. */
    val connectionId: String? get() = session?.connectionId
    val isStreaming: Boolean get() = session?.phase == SessionPhase.STREAMING
    val isPaired: Boolean get() = session?.security == SessionSecurity.PAIRED
    val needsPairing: Boolean get() = session?.pairingRequired == true || blockedReason?.startsWith("Pairing") == true
    val hasError: Boolean get() = session?.error != null || blockedReason != null
    /** A player that connected to us (rather than one we found and dialled). */
    val isInbound: Boolean get() = session != null && !session.outbound
    val canSelect: Boolean get() = discovered != null
    val supportsVolume: Boolean get() = session?.supportsVolume == true
    val supportsMute: Boolean get() = session?.supportsMute == true
    val volume: Int get() = session?.volume ?: 50
    val muted: Boolean get() = session?.muted == true

    val statusText: String
        get() {
            val s = session
            return when {
                s?.error != null -> s.error
                blockedReason != null -> blockedReason
                s == null && selected -> "Selected · connects when casting"
                s == null -> discovered?.let { "${it.host}:${it.port}" } ?: ""
                s.goodbyeReason == "another_server" -> "Taken over by another server"
                s.phase == SessionPhase.STREAMING -> "Streaming · ${s.format}" +
                    (if (s.droppedChunks > 0) " · ${s.droppedChunks} dropped" else "") +
                    (if (!s.outbound) " · connected to us" else "")
                s.phase == SessionPhase.READY && !s.available -> "Connected · player busy or syncing clock"
                s.phase == SessionPhase.READY -> "Connected · idle"
                s.phase == SessionPhase.PAIRING -> "Pairing…"
                else -> "Connecting…"
            }
        }
}

/**
 * Vinyl Cast's Sendspin output: discovers players, keeps the selected ones connected, and streams the
 * captured PCM to them as one synchronized group. One instance per process ([get]).
 *
 * Feed audio with [writePcm16] from the capture callback: it only copies and queues, so it is safe on
 * the real-time audio thread. A worker thread re-chunks to 20 ms, timestamps and sends.
 */
class SendspinManager private constructor(context: Context) {

    interface Listener {
        /** Called on the main thread whenever the speaker list or a speaker's state changes. */
        fun onPlayersChanged(players: List<SendspinPlayer>)
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("sendspin", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = Handler(Looper.getMainLooper())

    private val identity: ServerIdentity = prefs.getString("identity_key", null)
        ?.let { ServerIdentity(SendspinKeys.b64urlDecode(it)) }
        ?: ServerIdentity.generate().also {
            prefs.edit().putString("identity_key", SendspinKeys.b64url(it.privateKey)).commit()
        }

    val serverName: String = "Vinyl Cast (${Build.MODEL})"
    private val pairingStore = PrefsPairingStore(app)
    private val server = SendspinServer(identity, serverName, pairingStore).also { it.groupName = "Vinyl Cast" }
    private val discovery = Discovery(app)
    private val outbound = OutboundConnections(server, scope)
    private var inbound: InboundServer? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val selected = MutableStateFlow(prefs.getStringSet("selected_players", emptySet())!!.toSet())
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile var players: List<SendspinPlayer> = emptyList(); private set
    @Volatile var isStreaming = false; private set

    // capture → worker
    private class Buffer(val pcm: ByteArray, val receivedMicros: Long)
    private val queue = ArrayBlockingQueue<Buffer>(256)
    private var worker: Thread? = null
    @Volatile private var latencyMs = DEFAULT_LATENCY_MS
    @Volatile var droppedBuffers = 0L; private set

    init {
        scope.launch {
            combine(discovery.players, server.snapshots, selected, outbound.blocked) { found, sessions, sel, blocked ->
                val rows = linkedMapOf<String, SendspinPlayer>()
                for (p in found.values) {
                    val sess = sessions.firstOrNull { it.connectionId == "out:${p.key}" }
                    rows[p.key] = SendspinPlayer(p.key, sess?.name ?: p.name, p, sess, p.key in sel, blocked[p.key])
                }
                for (sess in sessions) {
                    val key = sess.connectionId.removePrefix("out:")
                    if (key !in rows) rows[key] = SendspinPlayer(key, sess.name, null, sess, sess.outbound && key in sel, null)
                }
                rows.values.sortedWith(
                    compareByDescending<SendspinPlayer> { it.selected || it.session != null }.thenBy { it.name.lowercase() }
                )
            }.collect { list ->
                players = list
                main.post { for (l in listeners) l.onPlayersChanged(list) }
            }
        }
        // keep outbound connections in line with discovery + selection while streaming
        scope.launch {
            combine(discovery.players, selected) { found, sel -> found.values.filter { it.key in sel } to sel }
                .collect { (wanted, sel) -> if (isStreaming) outbound.sync(wanted, sel) }
        }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        val current = players
        main.post { listener.onPlayersChanged(current) }
    }

    fun removeListener(listener: Listener) { listeners.remove(listener) }

    /** Starts mDNS browsing so the user can pick speakers before casting. */
    fun startDiscovery() = discovery.startBrowsing()

    fun stopDiscoveryIfIdle() { if (!isStreaming) discovery.stopBrowsing() }

    /** Number of speakers currently receiving audio. */
    fun streamingPlayerCount(): Int = players.count { it.isStreaming }

    fun selectedPlayerCount(): Int = selected.value.size

    /**
     * Starts the Sendspin stream for a capture of [sampleRate] Hz, [channels] channels, 16-bit PCM.
     * @param codec "follow", "flac" or "pcm"
     */
    @Synchronized
    fun start(sampleRate: Int, channels: Int, latencyMs: Int, codec: String, acceptInbound: Boolean) {
        if (isStreaming) stop()
        this.latencyMs = latencyMs
        server.codecPreference = when (codec) {
            "flac" -> CodecPreference.PREFER_FLAC
            "pcm" -> CodecPreference.PREFER_PCM
            else -> CodecPreference.FOLLOW_PLAYER
        }
        val chunkFrames = sampleRate * CHUNK_MS / 1000
        queue.clear()
        droppedBuffers = 0
        server.startStream(StreamParams(sampleRate, channels, chunkFrames))
        isStreaming = true
        worker = Thread({ runWorker(sampleRate, channels, chunkFrames) }, "SendspinStream").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        acquireWifiLock()
        discovery.startBrowsing()
        if (acceptInbound) startInbound()
        outbound.sync(discovery.players.value.values.filter { it.key in selected.value }, selected.value)
    }

    @Synchronized
    fun stop() {
        if (!isStreaming) return
        isStreaming = false
        worker?.interrupt()
        worker = null
        queue.clear()
        server.stopStream()
        outbound.disconnectAll()
        inbound?.let { srv ->
            server.allSessions().filter { !it.outbound }.forEach { it.close(1001, "server stopping") }
            try { srv.stop(500) } catch (_: Exception) {}
        }
        inbound = null
        discovery.stopAdvertising()
        releaseWifiLock()
    }

    /**
     * Queues one buffer of interleaved little-endian 16-bit PCM from the capture callback. Cheap and
     * non-blocking: if the worker falls behind, the buffer is dropped.
     */
    fun writePcm16(pcm: ByteArray) {
        if (!isStreaming) return
        if (!queue.offer(Buffer(pcm, System.nanoTime() / 1000))) droppedBuffers++
    }

    fun setSelected(key: String, isSelected: Boolean) {
        val next = if (isSelected) selected.value + key else selected.value - key
        selected.value = next
        prefs.edit().putStringSet("selected_players", next).apply()
    }

    /**
     * Stages the PSK from a player's pairing token (`SP:0…`). The next connection to that player pairs
     * with it and stores a long-term key.
     * @return an error message, or null on success.
     */
    fun addPairingToken(token: String): String? {
        val decoded = SendspinKeys.decodePairingToken(token)
            ?: return "That doesn't look like a Sendspin pairing token (it starts with SP:0)"
        pairingStore.stagePairingPsk(decoded.clientId, decoded.pairingPsk)
        outbound.retryBlocked()
        return null
    }

    fun setVolume(connectionId: String, volume: Int) = server.setVolume(connectionId, volume)
    fun setMuted(connectionId: String, muted: Boolean) = server.setMuted(connectionId, muted)
    fun disconnect(connectionId: String) = server.closeSession(connectionId)

    /** "Now playing" text shown by players with a display. Blank values are omitted. */
    fun setMetadata(title: String?, artist: String?, album: String?) {
        server.setMetadata(Metadata(title?.ifBlank { null }, artist?.ifBlank { null }, album?.ifBlank { null }))
    }

    // ------------------------------------------------------------------ internals

    private fun runWorker(sampleRate: Int, channels: Int, chunkFrames: Int) {
        val rechunker = PcmRechunker(sampleRate, channels, chunkFrames) { pcm, captureMicros ->
            server.onAudioChunk(pcm, captureMicros + latencyMs * 1000L)
        }
        try {
            while (!Thread.currentThread().isInterrupted) {
                val buf = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                rechunker.push(buf.pcm, buf.receivedMicros)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.e(TAG, "stream worker failed", e)
        }
    }

    private fun startInbound() {
        try {
            val srv = InboundServer(Protocol.DEFAULT_SERVER_PORT, server)
            srv.start()
            inbound = srv
            discovery.advertise(serverName, Protocol.DEFAULT_SERVER_PORT)
        } catch (e: Exception) {
            Log.w(TAG, "inbound server failed", e)
        }
    }

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock != null) return
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wifi.createWifiLock(mode, "VinylCast:Sendspin").apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseWifiLock() {
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    companion object {
        private const val TAG = "Sendspin"
        const val CHUNK_MS = 20
        const val DEFAULT_LATENCY_MS = 300

        @Volatile private var instance: SendspinManager? = null

        @JvmStatic
        fun get(context: Context): SendspinManager =
            instance ?: synchronized(this) { instance ?: SendspinManager(context).also { instance = it } }
    }
}

/** Pairing records in private SharedPreferences: `lt:<client_id>` long-term PSKs, `pr:<client_id>` staged ones. */
internal class PrefsPairingStore(context: Context) : PairingStore {
    private val prefs = context.getSharedPreferences("sendspin_pairing", Context.MODE_PRIVATE)
    private fun get(k: String) = prefs.getString(k, null)?.let { SendspinKeys.b64urlDecode(it) }
    // commit(), not apply(): a credential must be on disk before the player is told pairing succeeded.
    private fun put(k: String, v: ByteArray) { prefs.edit().putString(k, SendspinKeys.b64url(v)).commit() }

    override fun longTermPsk(clientId: String) = get("lt:$clientId")
    override fun storeLongTermPsk(clientId: String, psk: ByteArray) = put("lt:$clientId", psk)
    override fun pairingPsk(clientId: String) = get("pr:$clientId")
    override fun stagePairingPsk(clientId: String, psk: ByteArray) = put("pr:$clientId", psk)
    override fun clearPairingPsk(clientId: String) { prefs.edit().remove("pr:$clientId").commit() }
    override fun forget(clientId: String) { prefs.edit().remove("lt:$clientId").remove("pr:$clientId").commit() }
}
