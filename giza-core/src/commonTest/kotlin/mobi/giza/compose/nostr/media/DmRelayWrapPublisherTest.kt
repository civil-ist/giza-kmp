package mobi.giza.compose.nostr.media

import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.sockets.NostrIncomingMessage

/** docs/p2p-media-webtorrent.md, D4: a peer signal goes straight to the recipient's DM relays. */
class DmRelayWrapPublisherTest {

    private val recipient = "b".repeat(64)
    private val relays = listOf("wss://one.example.com", "wss://two.example.com")
    private val wrap = Event(
        id = "e".repeat(64), pubKey = "a".repeat(64), createdAt = 1_800_000_000, kind = PeerSignals.WRAP_KIND,
        tags = arrayOf(arrayOf("p", recipient)), content = "sealed", sig = "s".repeat(128),
    )

    private class Relays(val answers: Map<String, Boolean?>) : EventPublishTransport {
        val asked = mutableListOf<Set<String>>()

        override suspend fun publishEvent(nostrEvent: NostrEvent, relays: Set<RelayDTO>): Flow<NostrPublishResult> {
            asked += relays.map { it.url }.toSet()
            return flow {
                relays.forEach { relay ->
                    when (val ok = answers[relay.url.trimEnd('/')]) {
                        null -> awaitCancellation()
                        else -> emit(NostrPublishResult(NostrIncomingMessage.OkMessage(nostrEvent.id, ok, ""), relayUrl = relay.url))
                    }
                }
            }
        }
    }

    @Test
    fun `one relay's OK delivers it - and it goes to the recipient's relays`() = runTest {
        val transport = Relays(mapOf(relays[0] to false, relays[1] to true))
        val publisher = DmRelayWrapPublisher(transport, relaysFor = { relays })
        assertTrue(publisher.publish(wrap, recipient))
        assertEquals(relays.toSet(), transport.asked.single().map { it.trimEnd('/') }.toSet())
    }

    @Test
    fun `every relay refusing it is not delivered - so the caller falls back`() = runTest {
        val publisher = DmRelayWrapPublisher(Relays(relays.associateWith { false }), relaysFor = { relays })
        assertFalse(publisher.publish(wrap, recipient))
    }

    @Test
    fun `a relay that never answers gives up at the timeout`() = runTest {
        val publisher = DmRelayWrapPublisher(Relays(emptyMap()), relaysFor = { relays }, timeout = 50.milliseconds)
        assertFalse(publisher.publish(wrap, recipient))
    }

    @Test
    fun `no allowed relay is not delivered`() = runTest {
        val transport = Relays(emptyMap())
        val publisher = DmRelayWrapPublisher(transport, relaysFor = { listOf("http://cleartext.example.com", "not a url") })
        assertFalse(publisher.publish(wrap, recipient))
        assertTrue(transport.asked.isEmpty())
    }
}
