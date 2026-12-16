package tech.schober.vinylcast.sendspin.server

/** A bidirectional message pipe to one Sendspin client (a WebSocket in production, a fake in tests). */
interface Transport {
    val description: String
    fun sendText(text: String)
    fun sendBinary(bytes: ByteArray)
    fun close(code: Int = 1000, reason: String = "")
    val isOpen: Boolean
}

/** Monotonic server clock, microseconds. Sendspin timestamps are on this clock. */
fun interface ServerClock {
    fun nowMicros(): Long

    companion object {
        val SYSTEM = ServerClock { System.nanoTime() / 1000L }
    }
}
