package tech.schober.vinylcast.sendspin.net

import android.util.Log
import tech.schober.vinylcast.sendspin.server.SendspinServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Server-initiated connections: Vinyl Cast connects out to players it discovered over mDNS
 * (`_sendspin._tcp`) and that the user selected. Reconnects with exponential backoff unless the player
 * said goodbye for a reason that forbids it.
 */
class OutboundConnections(
    private val server: SendspinServer,
    private val scope: CoroutineScope,
) {
    private class Target(val player: DiscoveredPlayer) {
        var client: WebSocketClient? = null
        var attempts = 0
        var retryJob: Job? = null
        var blocked: String? = null
    }

    private val targets = ConcurrentHashMap<String, Target>()

    /** Why a selected player is not being (re)connected, by player key. Shown in the UI. */
    private val _blocked = MutableStateFlow<Map<String, String>>(emptyMap())
    val blocked: StateFlow<Map<String, String>> = _blocked

    private fun publishBlocked() {
        _blocked.value = targets.filterValues { it.blocked != null }.mapValues { it.value.blocked!! }
    }

    init {
        server.onSessionClosed = { session ->
            val key = session.connectionId.removePrefix("out:")
            targets[key]?.let { t ->
                val reason = session.goodbyeReason
                when {
                    session.pairingRequired -> t.blocked = "Pairing required: enter the player's pairing token"
                    reason in NO_RECONNECT -> {
                        t.blocked = when (reason) {
                            "another_server" -> "Taken over by another server"
                            "user_request" -> "Disconnected on the player"
                            else -> "Player refused the connection ($reason)"
                        }
                        Log.i(TAG, "${t.player.name} said goodbye ($reason); not reconnecting")
                    }
                    session.error?.startsWith("Handshake failed") == true && t.attempts >= 2 ->
                        t.blocked = session.error
                    else -> scheduleRetry(key, t)
                }
                publishBlocked()
            }
        }
    }

    /** Retries every blocked player (e.g. after the user entered a pairing token). */
    fun retryBlocked() {
        for ((key, t) in targets) if (t.blocked != null) { t.blocked = null; t.attempts = 0; connect(key, t) }
        publishBlocked()
    }

    /**
     * Connects to the players in [wanted] and drops targets the user no longer selects. A selected player
     * that briefly vanishes from mDNS (common on Wi-Fi) keeps its connection: pass its key in [selectedKeys].
     */
    @Synchronized
    fun sync(wanted: Collection<DiscoveredPlayer>, selectedKeys: Set<String> = wanted.map { it.key }.toSet()) {
        val wantedKeys = wanted.associateBy { it.key }
        for ((key, t) in targets) {
            if (key !in selectedKeys) disconnect(key, t)
        }
        for ((key, p) in wantedKeys) {
            val existing = targets[key]
            if (existing == null) {
                val t = Target(p)
                targets[key] = t
                connect(key, t)
            } else if (existing.player.url != p.url && existing.client?.isOpen != true) {
                // address changed: reconnect to the new one
                disconnect(key, existing)
                val t = Target(p); targets[key] = t; connect(key, t)
            }
        }
    }

    @Synchronized
    fun disconnectAll() {
        for ((key, t) in targets) disconnect(key, t)
    }

    private fun disconnect(key: String, t: Target) {
        targets.remove(key)
        publishBlocked()
        t.retryJob?.cancel()
        server.closeSession("out:$key")
        try { t.client?.close() } catch (_: Exception) {}
    }

    private fun connect(key: String, t: Target) {
        if (targets[key] !== t || t.blocked != null) return
        val connId = "out:$key"
        val client = object : WebSocketClient(URI(t.player.url)) {
            override fun onOpen(handshakedata: ServerHandshake?) {
                t.attempts = 0
                server.createSession(connId, outbound = true, transport = WebSocketTransport(this, t.player.host))
            }
            override fun onMessage(message: String) { server.session(connId)?.onText(message) }
            override fun onMessage(bytes: ByteBuffer) {
                val b = ByteArray(bytes.remaining()); bytes.get(b)
                server.session(connId)?.onBinary(b)
            }
            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                if (t.client !== this) return // superseded connection
                val s = server.session(connId)
                if (s != null) {
                    // session close callback decides whether to reconnect
                    s.onTransportClosed(if (remote) reason else null)
                } else {
                    // never got a session (connection refused etc.)
                    scheduleRetry(key, t)
                }
            }
            override fun onError(ex: Exception?) { Log.d(TAG, "${t.player.name}: ${ex?.message}") }
        }
        client.connectionLostTimeout = 20
        client.setTcpNoDelay(true)
        t.client = client
        try { client.connect() } catch (e: Exception) { scheduleRetry(key, t) }
    }

    private fun scheduleRetry(key: String, t: Target) {
        if (targets[key] !== t || t.blocked != null) return
        t.retryJob?.cancel()
        val delayMs = minOf(500L shl minOf(t.attempts, 5), 16_000L)
        t.attempts++
        t.retryJob = scope.launch {
            delay(delayMs)
            connect(key, t)
        }
    }

    companion object {
        private const val TAG = "Outbound"
        /** Goodbye reasons after which a server must not auto-reconnect. */
        val NO_RECONNECT = setOf("another_server", "user_request", "unpaired", "pairing_required", "unauthorized")
    }
}
