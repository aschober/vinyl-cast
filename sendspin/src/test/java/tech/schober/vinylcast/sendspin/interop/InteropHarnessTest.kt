package tech.schober.vinylcast.sendspin.interop

import tech.schober.vinylcast.sendspin.crypto.SendspinKeys
import tech.schober.vinylcast.sendspin.net.InboundServer
import tech.schober.vinylcast.sendspin.server.InMemoryPairingStore
import tech.schober.vinylcast.sendspin.server.SendspinServer
import tech.schober.vinylcast.sendspin.server.ServerIdentity
import tech.schober.vinylcast.sendspin.server.SessionPhase
import tech.schober.vinylcast.sendspin.server.SessionSecurity
import tech.schober.vinylcast.sendspin.server.StreamParams
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * End-to-end interop: Vinyl Cast's real server classes (session, Noise, pairing, encoders, WebSocket
 * server) streaming to the reference Sendspin player implementation (aiosendspin), which connects over
 * a real WebSocket. Skipped unless `-PinteropPython=<python with aiosendspin, soundfile, numpy>` is given.
 */
class InteropHarnessTest {
    private val python = System.getProperty("interop.python").orEmpty()
    private val script = System.getProperty("interop.script").orEmpty()

    companion object {
        /** Deterministic integer test signal; mirrored in interop_player.py. */
        fun sample(i: Long, ch: Int): Int {
            val tri = ((i * 37) % 20000 - 10000).toInt()
            val noise = ((((i * 1103515245L + 12345L) and 0x7FFFFFFFL) shr 16) % 201 - 100).toInt()
            return if (ch == 0) tri + noise else -tri + 2 * noise
        }
        private var nextPort = 18927
    }

    private class Run(
        val report: JsonObject,
        val store: InMemoryPairingStore,
        val closed: List<tech.schober.vinylcast.sendspin.server.SendspinSession>,
    )

    private fun run(mode: String, codec: String, serverDialsOut: Boolean = false): Run {
        val store = InMemoryPairingStore()
        val server = SendspinServer(ServerIdentity.generate(), "Vinyl Cast Interop", store)
        val closed = java.util.Collections.synchronizedList(mutableListOf<tech.schober.vinylcast.sendspin.server.SendspinSession>())
        server.onSessionClosed = { closed += it }
        val port = nextPort++
        val inbound = InboundServer(port, server)
        inbound.start()
        Thread.sleep(300)
        val params = StreamParams(48000, 2, 960)
        server.startStream(params)

        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val volumeSent = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        val pump = Thread {
            val t0 = System.nanoTime() / 1000
            var k = 0L
            while (running.get()) {
                val captureAt = t0 + k * 20_000
                val now = System.nanoTime() / 1000
                if (captureAt + 20_000 > now) { Thread.sleep(((captureAt + 20_000 - now) / 1000).coerceAtLeast(1)); continue }
                val pcm = ShortArray(960 * 2) { idx -> sample(k * 960 + idx / 2, idx % 2).toShort() }
                server.onAudioChunk(pcm, captureAt + 300_000)
                for (s in server.allSessions()) {
                    if (s.phase == SessionPhase.STREAMING && volumeSent.add(s)) server.setVolume(s.connectionId, 42)
                }
                k++
            }
        }.apply { start() }

        val out = File.createTempFile("interop", ".json")
        val playerPort = port + 1000
        val target = if (serverDialsOut) listOf("--listen-port", "$playerPort") else listOf("--url", "ws://127.0.0.1:$port/sendspin")
        val proc = ProcessBuilder(listOf(python, "-I", script) + target +
            listOf("--mode", mode, "--codec", codec, "--seconds", "3", "--out", out.absolutePath))
            .redirectErrorStream(true).start()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val outbound = if (serverDialsOut) tech.schober.vinylcast.sendspin.net.OutboundConnections(server, scope) else null
        val log = StringBuilder()
        proc.inputStream.bufferedReader().forEachLine { line ->
            log.appendLine(line)
            if (line == "LISTENING") {
                outbound!!.sync(listOf(tech.schober.vinylcast.sendspin.net.DiscoveredPlayer("p", "Interop", "127.0.0.1", playerPort, "/sendspin")))
            }
            if (line.startsWith("TOKEN ")) {
                val t = SendspinKeys.decodePairingToken(line.removePrefix("TOKEN "))!!
                store.stagePairingPsk(t.clientId, t.pairingPsk)
            }
        }
        assertTrue("player timed out", proc.waitFor(90, TimeUnit.SECONDS))
        running.set(false)
        pump.join()
        outbound?.disconnectAll()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        server.stopStream()
        inbound.stop(500)
        val text = out.readText()
        println("=== $mode/$codec ===\n$log$text")
        return Run(Json.parseToJsonElement(text).jsonObject, store, closed.toList())
    }

    private fun JsonObject.o(k: String) = this[k]!!.jsonObject

    private fun assertStreamedOk(session: JsonObject, codec: String, bits: Int) {
        assertTrue("error: ${session["error"]}", session["error"] is kotlinx.serialization.json.JsonNull || session["error"] == null)
        val ss = session.o("stream_start")
        assertEquals(codec, ss["codec"]!!.jsonPrimitive.content)
        assertEquals(bits, ss["bit_depth"]!!.jsonPrimitive.int)
        assertTrue("chunks=${session["chunk_count"]}", session["chunk_count"]!!.jsonPrimitive.int > 60)
        assertTrue("audio must decode bit-exactly", session["bit_exact"]!!.jsonPrimitive.boolean)
        assertTrue(session["timestamps_monotonic"]!!.jsonPrimitive.boolean)
        assertEquals(listOf(20000), session["timestamp_steps_us"]!!.jsonArray.map { it.jsonPrimitive.int })
        val ahead = session["send_ahead_ms_median"]!!.jsonPrimitive.double
        assertTrue("send_ahead $ahead ms", ahead in 200.0..310.0)
        assertTrue("volume command delivered: ${session["commands"]}",
            session["commands"]!!.jsonArray.any { it.toString().contains("\"volume\":42") })
        assertTrue("group/update playing", session["group"]!!.jsonArray.any { it.toString().contains("playing") })
        assertTrue("metadata title delivered: ${session["metadata_titles"]}",
            session["metadata_titles"]!!.jsonArray.any { it.toString().contains("Vinyl") })
    }

    @Test fun referencePlayerInterop() {
        assumeTrue("set -PinteropPython to run", python.isNotEmpty())

        // 1. Unpaired access (Sentinel PSK) in each codec.
        val unpaired = run("unpaired", "flac")
        assertStreamedOk(unpaired.report.o("first"), "flac", 16)
        assertEquals(listOf(SessionSecurity.UNPAIRED), unpaired.closed.map { it.security })
        assertStreamedOk(run("unpaired", "pcm").report.o("first"), "pcm", 16)
        assertStreamedOk(run("unpaired", "pcm24").report.o("first"), "pcm", 24)

        // 2. Pairing with a pairing token, then reconnect on the long-term PSK.
        val paired = run("pair", "flac")
        assertEquals(1, paired.report["records_after_pairing"]!!.jsonPrimitive.int)
        val clientId = paired.report["client_id"]!!.jsonPrimitive.content
        assertNotNull("server stored long-term PSK", paired.store.longTermPsk(clientId))
        assertEquals(null, paired.store.pairingPsk(clientId))
        assertStreamedOk(paired.report.o("first"), "flac", 16)
        assertStreamedOk(paired.report.o("second"), "flac", 16)
        // first connection paired in-band (ending PAIRED after the re-handshake); second used the long-term PSK
        assertEquals(listOf(SessionSecurity.PAIRED, SessionSecurity.PAIRED), paired.closed.map { it.security })

        // 3. Server-initiated: Vinyl Cast dials out to a listening player (the mDNS-discovered path),
        //    including pairing and reconnecting with the long-term PSK.
        val dialed = run("pair", "pcm", serverDialsOut = true)
        assertStreamedOk(dialed.report.o("first"), "pcm", 16)
        assertStreamedOk(dialed.report.o("second"), "pcm", 16)
        assertTrue(dialed.closed.take(2).all { it.security == SessionSecurity.PAIRED && it.outbound })

        // 4. A player that requires pairing, without a token: refused cleanly, no audio.
        val denied = run("denied", "flac")
        assertEquals(0, denied.report.o("first")["chunk_count"]!!.jsonPrimitive.int)
        assertTrue("server flagged pairing required", denied.closed.single().pairingRequired)
    }
}
