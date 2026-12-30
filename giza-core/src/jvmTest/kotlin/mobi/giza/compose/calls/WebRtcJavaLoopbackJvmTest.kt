package mobi.giza.compose.calls

import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.nostr.call.CallSignals

/**
 * docs/p2p-voice-calls.md, Phase 3: two desktop engines -- real libwebrtc, through webrtc-java,
 * with no sound card -- call each other over loopback, as `WebTorrentLoopbackJvmTest` does for files.
 * Also Phase 0's check that libwebrtc loads beside libtorrent's natives in one JVM.
 *
 * No ICE servers: two engines on one machine reach each other by their host candidates. It waits
 * on libwebrtc's own threads with a latch and a ceiling, not on a fixed sleep.
 */
class WebRtcJavaLoopbackJvmTest {

    private class Side : RtcPeerListener {
        val candidates = mutableListOf<CallSignals.IceCandidate>()
        val connected = CountDownLatch(1)
        @Volatile var failed = false

        override fun onIceCandidate(candidate: CallSignals.IceCandidate) {
            synchronized(candidates) { candidates += candidate }
        }

        override fun onConnected() = connected.countDown()

        override fun onFailed() {
            failed = true
        }
    }

    @Test
    fun `two engines connect over loopback, beside libtorrent`() = runBlocking {
        // Load libtorrent's JNI library, OpenSSL and all, first, so libwebrtc's BoringSSL loads
        // beside it in one process (Phase 0, check 3).
        assertTrue(ac.cinema.libtorrent.Libtorrent.version.isNotEmpty(), "libtorrent's natives loaded")

        val callerEngine = WebRtcJavaCallMediaEngine(audioDeviceModule = { HeadlessAudioDeviceModule() })
        val calleeEngine = WebRtcJavaCallMediaEngine(audioDeviceModule = { HeadlessAudioDeviceModule() })
        val caller = Side()
        val callee = Side()
        try {
            val callerPeer = callerEngine.createPeer(emptyList(), caller)
            val calleePeer = calleeEngine.createPeer(emptyList(), callee)

            val offer = callerPeer.createOffer()
            assertTrue("m=audio" in offer, "the offer carries the microphone's track")
            val answer = calleePeer.createAnswer(offer)
            callerPeer.setRemoteAnswer(answer)

            // Trickle: hand each side's candidates to the other until both connect.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var sentToCallee = 0
            var sentToCaller = 0
            while ((caller.connected.count > 0 || callee.connected.count > 0) && System.nanoTime() < deadline) {
                val fromCaller = synchronized(caller.candidates) { caller.candidates.drop(sentToCallee) }
                fromCaller.forEach { calleePeer.addIceCandidate(it) }
                sentToCallee += fromCaller.size
                val fromCallee = synchronized(callee.candidates) { callee.candidates.drop(sentToCaller) }
                fromCallee.forEach { callerPeer.addIceCandidate(it) }
                sentToCaller += fromCallee.size
                caller.connected.await(100, TimeUnit.MILLISECONDS)
            }
            assertTrue(caller.connected.count == 0L && callee.connected.count == 0L, "both sides reach connected")
            assertTrue(!caller.failed && !callee.failed)

            callerEngine.setMuted(true)
            callerPeer.close()
            calleePeer.close()
        } finally {
            callerEngine.dispose()
            calleeEngine.dispose()
        }
    }

    /** Offers from [a] to [b], answers, and trickles candidates both ways until both connect. */
    private suspend fun connect(a: RtcPeer, aSide: Side, b: RtcPeer, bSide: Side) {
        val answer = b.createAnswer(a.createOffer())
        a.setRemoteAnswer(answer)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        var toB = 0
        var toA = 0
        while ((aSide.connected.count > 0 || bSide.connected.count > 0) && System.nanoTime() < deadline) {
            val fromA = synchronized(aSide.candidates) { aSide.candidates.drop(toB) }
            fromA.forEach { b.addIceCandidate(it) }
            toB += fromA.size
            val fromB = synchronized(bSide.candidates) { bSide.candidates.drop(toA) }
            fromB.forEach { a.addIceCandidate(it) }
            toA += fromB.size
            aSide.connected.await(100, TimeUnit.MILLISECONDS)
        }
        assertTrue(aSide.connected.count == 0L && bSide.connected.count == 0L, "both sides reach connected")
        assertTrue(!aSide.failed && !bSide.failed)
    }

    @Test
    fun `three engines form a mesh, each sharing one microphone across two connections (docs-p2p-group-calls Phase 2)`() = runBlocking {
        val engines = List(3) { WebRtcJavaCallMediaEngine(audioDeviceModule = { HeadlessAudioDeviceModule() }) }
        try {
            // A leg each way for every pair: a-b, a-c, b-c.
            val pairs = listOf(0 to 1, 0 to 2, 1 to 2).map { (x, y) ->
                val xSide = Side()
                val ySide = Side()
                val xPeer = engines[x].createPeer(emptyList(), xSide)
                val yPeer = engines[y].createPeer(emptyList(), ySide)
                connect(xPeer, xSide, yPeer, ySide)
                listOf(xPeer, yPeer)
            }
            val peers = pairs.flatten()
            assertEquals(6, peers.size)

            // G7 on real libwebrtc: a send cap applies, levels can be read, and ICE restarts.
            peers.forEach { it.setMaxBitrate(CallManager.MESH_BITRATE) }
            peers.forEach { it.audioLevel() }
            val (a, b) = pairs.first()
            val restart = a.createIceRestartOffer()
            assertTrue("a=ice-ufrag" in restart)
            a.setRemoteAnswer(b.createAnswer(restart))
            peers.forEach { it.close() }
        } finally {
            engines.forEach { it.dispose() }
        }
    }
}
