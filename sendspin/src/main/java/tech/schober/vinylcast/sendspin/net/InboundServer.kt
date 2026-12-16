package tech.schober.vinylcast.sendspin.net

import android.util.Log
import tech.schober.vinylcast.sendspin.protocol.Protocol
import tech.schober.vinylcast.sendspin.server.SendspinServer
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/**
 * Accepts Sendspin clients that connect to us (client-initiated mode, found via `_sendspin-server._tcp`).
 */
class InboundServer(
    port: Int,
    private val server: SendspinServer,
) : WebSocketServer(InetSocketAddress(port)) {

    init {
        isReuseAddr = true
        connectionLostTimeout = 20
        isTcpNoDelay = true
    }

    private fun id(conn: WebSocket) = "in:" + conn.remoteSocketAddress.toString()

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val path = handshake.resourceDescriptor.substringBefore('?')
        if (path != Protocol.DEFAULT_PATH) {
            conn.close(1008, "unknown path")
            return
        }
        val addr = conn.remoteSocketAddress?.address?.hostAddress ?: "?"
        server.createSession(id(conn), outbound = false, transport = WebSocketTransport(conn, addr))
    }

    override fun onMessage(conn: WebSocket, message: String) {
        server.session(id(conn))?.onText(message)
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        val b = ByteArray(message.remaining()); message.get(b)
        server.session(id(conn))?.onBinary(b)
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        server.session(id(conn))?.onTransportClosed(null)
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        Log.w(TAG, "inbound error", ex)
    }

    override fun onStart() {
        Log.i(TAG, "listening on ${address.port}")
    }

    companion object { private const val TAG = "InboundServer" }
}
