package tech.schober.vinylcast.sendspin.server

import tech.schober.vinylcast.sendspin.crypto.SendspinKeys
import tech.schober.vinylcast.sendspin.crypto.X25519

/** The server's long-term X25519 identity. `serverId` is the base64url public key. */
class ServerIdentity(val privateKey: ByteArray) {
    val publicKey: ByteArray = X25519.publicKey(privateKey)
    val serverId: String = SendspinKeys.b64url(publicKey)

    companion object {
        fun generate() = ServerIdentity(X25519.generatePrivateKey())
    }
}

/** Persistent pairing records (client_id -> long-term PSK) and staged pairing PSKs from pairing tokens. */
interface PairingStore {
    fun longTermPsk(clientId: String): ByteArray?
    fun storeLongTermPsk(clientId: String, psk: ByteArray)
    fun pairingPsk(clientId: String): ByteArray?
    fun stagePairingPsk(clientId: String, psk: ByteArray)
    fun clearPairingPsk(clientId: String)
    fun forget(clientId: String)
}

class InMemoryPairingStore : PairingStore {
    private val lt = HashMap<String, ByteArray>()
    private val pr = HashMap<String, ByteArray>()
    @Synchronized override fun longTermPsk(clientId: String) = lt[clientId]
    @Synchronized override fun storeLongTermPsk(clientId: String, psk: ByteArray) { lt[clientId] = psk }
    @Synchronized override fun pairingPsk(clientId: String) = pr[clientId]
    @Synchronized override fun stagePairingPsk(clientId: String, psk: ByteArray) { pr[clientId] = psk }
    @Synchronized override fun clearPairingPsk(clientId: String) { pr.remove(clientId) }
    @Synchronized override fun forget(clientId: String) { lt.remove(clientId); pr.remove(clientId) }
}
