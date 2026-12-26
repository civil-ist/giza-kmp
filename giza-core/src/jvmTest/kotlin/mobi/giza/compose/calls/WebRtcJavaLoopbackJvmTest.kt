package mobi.giza.compose.calls

import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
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
}
