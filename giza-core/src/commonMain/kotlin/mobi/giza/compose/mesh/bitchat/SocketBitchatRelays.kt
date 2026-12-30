package mobi.giza.compose.mesh.bitchat

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.ReqCmd
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.mesh.BitchatRelays
import mobi.giza.compose.network.dto.toRelayDTO
import mobi.giza.compose.network.relays.RelayPool
import mobi.giza.compose.network.relays.RelaysSocketManager
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.endsLiveSubscription
import mobi.giza.compose.nostr.RelayUrlSecurity

/**
 * [BitchatRelays] over the app's relay sockets (docs/bluetooth-mesh.md, D14). Its own subscription per
 * relay, so the nearby key's inbox never mixes with a profile's, and nothing it reads goes through
 * the profile's ingest: [mobi.giza.compose.mesh.MeshRuntime] opens it with the nearby key.
 */
class SocketBitchatRelays(private val sockets: RelaysSocketManager) : BitchatRelays {
    private val logger = Logger.withTag("SocketBitchatRelays")

    override suspend fun publish(event: Event, relays: List<String>): Boolean {
        val nostrEvent = NostrEvent.fromEvent(event) ?: return false
        val targets = allowed(relays).map { it.toRelayDTO() }.toSet()
        if (targets.isEmpty()) return false
        return withTimeoutOrNull(RelayPool.PUBLISH_TIMEOUT.toLong()) {
            sockets.publishEvent(nostrEvent, targets)
                .take(targets.size)
                .firstOrNull { it.error == null && (it.result as? NostrIncomingMessage.OkMessage)?.success == true }
        } != null
    }

    override fun inbox(recipient: HexKey, relays: List<String>, sinceSeconds: Long): Flow<Event> =
        allowed(relays).map { url -> live(url, recipient, sinceSeconds) }.merge()

    private fun live(url: String, recipient: HexKey, sinceSeconds: Long): Flow<Event> = flow {
        val subId = "nearby-" + recipient.take(8) + "-" + url.hashCode().toUInt().toString(16)
        val filter = Filter(kinds = listOf(GiftWrapEvent.KIND), tags = mapOf("p" to listOf(recipient)), since = sinceSeconds)
        while (true) {
            try {
                sockets.openLiveSubscription(ReqCmd(subId = subId, filters = listOf(filter)), url)
                    .transformWhile { message ->
                        emit(message)
                        !message.endsLiveSubscription()
                    }
                    .collect { message ->
                        when (message) {
                            is NostrIncomingMessage.EventMessage -> message.nostrEvent?.let { emit(it.toEvent()) }
                            is NostrIncomingMessage.EventsMessage -> message.nostrEvents.forEach { emit(it.toEvent()) }
                            else -> Unit
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.d { "nearby inbox on $url: ${e.message}" }
            } finally {
                withContext(NonCancellable) { runCatching { sockets.closeLiveSubscription(subId, url) } }
            }
            delay(RETRY_MS)
        }
    }

    private fun allowed(relays: List<String>): List<String> =
        relays.mapNotNull { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it, allowLoopbackCleartext = false)?.url }.distinct()

    private companion object {
        const val RETRY_MS = 30_000L
    }
}
