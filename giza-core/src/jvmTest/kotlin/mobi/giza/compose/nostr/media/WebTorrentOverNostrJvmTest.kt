package mobi.giza.compose.nostr.media

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * docs/p2p-media-webtorrent.md, D4 end to end, short of real relays: a file crosses between two
 * devices whose loopback trackers signal through [NostrPeerSignalRelay], every offer and answer
 * sealed by its sender, wrapped, carried, and opened by its recipient. The in-memory "relays"
 * refuse every other ephemeral wrap, so the stored fallback carries part of the conversation.
 */
class WebTorrentOverNostrJvmTest {

    private val directory: File = Files.createTempDirectory("giza-webtorrent-nostr").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    @Test
    fun `a file crosses between two devices signalled by gift-wrapped offers and answers`(): Unit = runBlocking {
        val alice = NostrSignerInternal(KeyPair())
        val bob = NostrSignerInternal(KeyPair())
        val now = { System.currentTimeMillis() / 1000 }
        val carried = ConcurrentLinkedQueue<Event>()
        var refuseEphemeral = false

        lateinit var aliceRelay: NostrPeerSignalRelay
        lateinit var bobRelay: NostrPeerSignalRelay
        val relays = WrapPublisher { wrap, recipient ->
            if (wrap.kind == PeerSignals.WRAP_KIND) {
                refuseEphemeral = !refuseEphemeral
                if (refuseEphemeral) return@WrapPublisher false
            }
            carried += wrap
            val to = if (recipient == alice.pubKey) aliceRelay else bobRelay
            scope.launch { to.receive(wrap) }
            true
        }

        val aliceRouter = PeerSignalRouter()
        val bobRouter = PeerSignalRouter()
        aliceRelay = NostrPeerSignalRelay(alice, aliceRouter, relays, now)
        bobRelay = NostrPeerSignalRelay(bob, bobRouter, relays, now)
        val aliceTracker = LoopbackTracker(aliceRelay, announceIntervalSeconds = 5).also { aliceRelay.tracker = it }
        val bobTracker = LoopbackTracker(bobRelay, announceIntervalSeconds = 5).also { bobRelay.tracker = it }

        val ciphertext = Random(11).nextBytes(500_000)
        val torrent = Torrents.build(ciphertext, sha256(ciphertext))
        val aliceDir = File(directory, "alice").apply { mkdirs() }
        val bobDir = File(directory, "bob").apply { mkdirs() }
        File(aliceDir, torrent.name).writeBytes(ciphertext)

        // What each device knows from the chat: Alice sent the file in a chat with Bob.
        val members = listOf(alice.pubKey, bob.pubKey)
        aliceRouter.register(torrent.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = now())
        bobRouter.register(torrent.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = now())

        val aliceTorrents = LibtorrentTransport(aliceTracker.start(), scope = scope, listenInterfaces = "127.0.0.1:0")
        val bobTorrents = LibtorrentTransport(bobTracker.start(), scope = scope, listenInterfaces = "127.0.0.1:0")
        try {
            aliceTorrents.seed(torrent.bytes, aliceDir.absolutePath)
            try {
                withTimeout(90_000) { bobTorrents.fetch(torrent.infoHashHex, bobDir.absolutePath) }
            } catch (_: TimeoutCancellationException) {
                fail("no transfer in 90 s; ${carried.size} wraps carried; bob ${bobTorrents.status()}")
            }
            assertContentEquals(ciphertext, File(bobDir, torrent.name).readBytes())
            assertTrue(carried.any { it.kind == PeerSignals.WRAP_KIND }, "ephemeral wraps carried signals")
            assertTrue(carried.any { it.kind == GiftWrapEvent.KIND }, "the stored fallback carried signals")
        } finally {
            aliceTorrents.close()
            bobTorrents.close()
            aliceTracker.stop()
            bobTracker.stop()
        }
    }

    @Test
    fun `receive-only fetch creates a missing save directory and the seeder emits zero outbound offers`(): Unit = runBlocking {
        val alice = NostrSignerInternal(KeyPair())
        val bob = NostrSignerInternal(KeyPair())
        val now = { System.currentTimeMillis() / 1000 }
        val sentBy = ConcurrentLinkedQueue<String>()

        lateinit var aliceRelay: NostrPeerSignalRelay
        lateinit var bobRelay: NostrPeerSignalRelay
        fun publisher(fromPubKey: String) = WrapPublisher { wrap, recipient ->
            sentBy += fromPubKey
            val to = if (recipient.equals(alice.pubKey, ignoreCase = true)) aliceRelay else bobRelay
            scope.launch { to.receive(wrap) }
            true
        }

        val aliceRouter = PeerSignalRouter()
        val bobRouter = PeerSignalRouter()
        aliceRelay = NostrPeerSignalRelay(alice, aliceRouter, publisher(alice.pubKey), now)
        bobRelay = NostrPeerSignalRelay(bob, bobRouter, publisher(bob.pubKey), now)
        val aliceTracker = LoopbackTracker(aliceRelay).also { aliceRelay.tracker = it }
        val bobTracker = LoopbackTracker(bobRelay).also { bobRelay.tracker = it }

        val ciphertext = Random(12).nextBytes(250_000)
        val torrent = Torrents.build(ciphertext, sha256(ciphertext))
        val aliceDir = File(directory, "alice-seeder").apply { mkdirs() }
        val bobMissingDir = File(directory, "bob-missing/nested")
        assertTrue(!bobMissingDir.exists(), "expected save directory to not exist before fetch")
        File(aliceDir, torrent.name).writeBytes(ciphertext)

        // Alice (the seeder) registers herself as sender, as AttachmentSender/MediaRuntime do.
        val members = listOf(alice.pubKey, bob.pubKey)
        aliceRouter.register(torrent.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = now())
        bobRouter.register(torrent.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = now())

        val aliceTorrents = LibtorrentTransport(aliceTracker.start(), scope = scope, listenInterfaces = "127.0.0.1:0")
        val bobTorrents = LibtorrentTransport(bobTracker.start(), scope = scope, listenInterfaces = "127.0.0.1:0")
        try {
            aliceTorrents.seed(torrent.bytes, aliceDir.absolutePath)
            withTimeout(90_000) { bobTorrents.fetch(torrent.infoHashHex, bobMissingDir.absolutePath) }

            assertTrue(bobMissingDir.exists(), "fetch should create missing save directory")
            assertContentEquals(ciphertext, File(bobMissingDir, torrent.name).readBytes())
            assertTrue(alice.pubKey in sentBy, "seeder should still send the WebRTC answer")
            assertTrue(bob.pubKey in sentBy, "fetcher should send WebRTC offer(s)")
            // Echoed offers from alice back to alice should not occur because seeder skips offers (left == 0).
            assertEquals(1, sentBy.count { it == alice.pubKey }, "seeder should only publish the answer, zero offers")
        } finally {
            aliceTorrents.close()
            bobTorrents.close()
            aliceTracker.stop()
            bobTracker.stop()
        }
    }

    @Test
    fun `a second device under the same account fetches from the first device when the original sender is offline`(): Unit = runBlocking {
        val alice = NostrSignerInternal(KeyPair())
        val bob = NostrSignerInternal(KeyPair())
        val now = { System.currentTimeMillis() / 1000 }
        val bobDev1Outbound = ConcurrentLinkedQueue<Event>()

        lateinit var bobDev1Relay: NostrPeerSignalRelay
        lateinit var bobDev2Relay: NostrPeerSignalRelay
        fun publisher(recordOutbound: Boolean) = WrapPublisher { wrap, recipient ->
            if (recordOutbound) bobDev1Outbound += wrap
            // Alice is offline: wraps addressed to Alice are ignored; wraps to Bob reach both Bob devices.
            if (recipient.equals(bob.pubKey, ignoreCase = true)) {
                scope.launch { bobDev1Relay.receive(wrap) }
                scope.launch { bobDev2Relay.receive(wrap) }
            }
            true
        }

        val bobDev1Router = PeerSignalRouter()
        val bobDev2Router = PeerSignalRouter(askOthersAfterSeconds = 0, othersPerRound = 2)
        bobDev1Relay = NostrPeerSignalRelay(bob, bobDev1Router, publisher(recordOutbound = true), now)
        bobDev2Relay = NostrPeerSignalRelay(bob, bobDev2Router, publisher(recordOutbound = false), now)
        val bobDev1Tracker = LoopbackTracker(bobDev1Relay, announceIntervalSeconds = 5).also { bobDev1Relay.tracker = it }
        val bobDev2Tracker = LoopbackTracker(bobDev2Relay, announceIntervalSeconds = 5).also { bobDev2Relay.tracker = it }

        val ciphertext = Random(13).nextBytes(250_000)
        val torrent = Torrents.build(ciphertext, sha256(ciphertext))
        val dev1Dir = File(directory, "bob-dev1").apply { mkdirs() }
        val dev2Dir = File(directory, "bob-dev2").apply { mkdirs() }
        File(dev1Dir, torrent.name).writeBytes(ciphertext)

        // Alice originally sent the file in a chat with Bob; Alice is now offline while Bob's two devices sync.
        val members = listOf(alice.pubKey, bob.pubKey)
        bobDev1Router.register(torrent.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = now())
        bobDev2Router.register(torrent.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = now())

        val dev1Torrents = LibtorrentTransport(bobDev1Tracker.start(), scope = scope, listenInterfaces = "127.0.0.1:0")
        val dev2Torrents = LibtorrentTransport(bobDev2Tracker.start(), scope = scope, listenInterfaces = "127.0.0.1:0")
        try {
            dev1Torrents.seed(torrent.bytes, dev1Dir.absolutePath)
            withTimeout(90_000) { dev2Torrents.fetch(torrent.infoHashHex, dev2Dir.absolutePath) }

            assertContentEquals(ciphertext, File(dev2Dir, torrent.name).readBytes())
            // Bob Device 1 (seeder) emitted zero outbound offers; it only published WebRTC answer(s).
            assertTrue(bobDev1Outbound.isNotEmpty(), "same-account seeder should publish an answer")
            assertTrue(
                bobDev1Outbound.all { PeerSignalWraps.open(it, bob)?.signal?.type == PeerSignal.Type.ANSWER },
                "same-account seeder must emit answers only, zero offers",
            )
        } finally {
            dev1Torrents.close()
            dev2Torrents.close()
            bobDev1Tracker.stop()
            bobDev2Tracker.stop()
        }
    }
}
