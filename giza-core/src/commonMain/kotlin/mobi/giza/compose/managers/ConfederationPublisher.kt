package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.RelayPool
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.ConfederationRepository

/**
 * Sends the charters this device's confederation signing proposed to relays, and keeps trying
 * until one takes each (docs/confederation.md, Phase 15). A group's statements about a
 * confederation are not sent here: they go to the other groups' inboxes, owed by the inbox's
 * publisher (docs/confederation-without-coordinator.md, D12).
 *
 * Not through the `BroadcastNostrEventRequest` queue: that hangs off a `NostrEvent` row, and a
 * row for a group's event would put it in the home feed and make the group a `Profile`
 * (docs/group-nostr-profile-and-posts.md, D7). The owed events live on their own rows instead,
 * marked published once a relay accepts them, so a restart picks up where it left off.
 */
class ConfederationPublisher(
    private val repository: ConfederationRepository,
    private val transport: EventPublishTransport,
    private val firstRetry: Duration = 1.minutes,
    private val lastRetry: Duration = 30.minutes,
) {
    private val logger = Logger.withTag("ConfederationPublisher")

    /** Runs until cancelled. */
    suspend fun run() {
        repository.observeUnpublished().collectLatest { owed ->
            var wait = firstRetry
            var remaining = owed
            while (remaining.isNotEmpty()) {
                remaining = remaining.filterNot { publish(it) }
                if (remaining.isEmpty()) break
                logger.w("${remaining.size} confederation event(s) not yet taken by any relay; trying again in $wait")
                delay(wait)
                wait = minOf(wait * 2, lastRetry)
            }
        }
    }

    /** Sends [event] to every relay it should reach. Whether any accepted it. */
    suspend fun publish(event: ConfederationEvent): Boolean {
        val targets = (Relays.eventPublishRelaySet.map { it.url } + repository.extraRelaysFor(event))
            .mapNotNull { mobi.giza.compose.nostr.RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it)?.url }
            .distinct()
        if (targets.isEmpty()) {
            logger.w("Refusing to send confederation event ${event.id.take(8)}: no allowed relay URLs")
            return false
        }
        val wire = wireEventOf(event)
        var accepted = false
        try {
            withTimeout((RelayPool.PUBLISH_TIMEOUT * 2).milliseconds) {
                transport.publishEvent(
                    nostrEvent = wire,
                    relays = targets.map { RelayDTO(url = it, read = false, write = true) }.toSet(),
                ).take(targets.size).collect { result ->
                    val ok = result.result as? NostrIncomingMessage.OkMessage
                    if (result.error == null && ok?.success == true) accepted = true
                }
            }
        } catch (e: TimeoutCancellationException) {
            // Ordinary: a relay that never answers. Whatever answered in time counts.
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.e("Could not send confederation event ${event.id.take(8)}", e)
        }
        if (accepted) {
            repository.markPublished(event.id, Clock.System.now())
            logger.i("Confederation event ${event.id.take(8)} of kind ${event.kind} is on a relay")
        }
        return accepted
    }

    private companion object {
        /** The event as the pool wants it. Never written to the `NostrEvent` table. */
        fun wireEventOf(row: ConfederationEvent): NostrEvent = row.toEvent().let {
            NostrEvent(
                id = it.id,
                pubKey = it.pubKey,
                kind = it.kind,
                tags = it.tags,
                content = it.content,
                sig = it.sig,
                createdAt = kotlin.time.Instant.fromEpochSeconds(it.createdAt),
            )
        }
    }
}
