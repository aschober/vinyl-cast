package tech.schober.vinylcast.sendspin.net

import tech.schober.vinylcast.sendspin.server.Transport
import org.java_websocket.WebSocket

/** [Transport] over an org.java_websocket connection (server- or client-side). */
class WebSocketTransport(
    private val socket: WebSocket,
    override val description: String,
) : Transport {
    override fun sendText(text: String) {
        if (socket.isOpen) try { socket.send(text) } catch (_: Exception) {}
    }

    override fun sendBinary(bytes: ByteArray) {
        if (socket.isOpen) try { socket.send(bytes) } catch (_: Exception) {}
    }

    override fun close(code: Int, reason: String) = socket.close(code, reason)

    override val isOpen: Boolean get() = socket.isOpen
}
