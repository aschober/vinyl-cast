package tech.schober.vinylcast.sendspin.protocol

/**
 * Constants for the Sendspin protocol (https://github.com/Sendspin/spec).
 *
 * Current players use the encrypted transport: cleartext `client/init` / `server/init`, a Noise KKpsk2
 * handshake, then encrypted JSON and binary messages. Players that predate it speak plain JSON
 * starting with `client/hello`; Vinyl Cast detects which one a player uses from its first message.
 */
object Protocol {
    const val VERSION = 1

    /** mDNS service type advertised by Sendspin clients (players). Servers connect to them. */
    const val CLIENT_SERVICE_TYPE = "_sendspin._tcp."

    /** mDNS service type advertised by Sendspin servers. Clients connect to them. */
    const val SERVER_SERVICE_TYPE = "_sendspin-server._tcp."

    const val DEFAULT_PATH = "/sendspin"
    const val DEFAULT_SERVER_PORT = 8927
    const val DEFAULT_CLIENT_PORT = 8928

    const val ROLE_PLAYER = "player@v1"
    const val ROLE_METADATA = "metadata@v1"

    const val ACTIVITY_PLAYBACK = "playback"
    const val ACTIVITY_PAIRING = "pairing"
    const val PAIR_METHOD_PSK = "pairing_psk"

    /** Binary message type for player audio chunks. */
    const val BINARY_PLAYER_AUDIO = 4

    object Codec {
        const val PCM = "pcm"
        const val FLAC = "flac"
        const val OPUS = "opus"
    }
}
