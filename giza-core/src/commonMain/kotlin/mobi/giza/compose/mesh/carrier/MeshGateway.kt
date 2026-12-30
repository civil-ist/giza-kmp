package mobi.giza.compose.mesh.carrier

import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.nostr.RelayUrlSecurity

/**
 * A nearby contact's internet (docs/bluetooth-mesh.md, D10), the gateway's half: publish what a bound
 * peer with no internet hands over, to the relays it names. Upstream bitchat's gateway, applied to
 * encrypted events and limited to bound peers, with its loop rules:
 *
 * - an event is published at most once, however often it is handed over;
 * - only an uplink starts a publish: an event that arrived to be stored here never does;
 * - the sender's own relay queue still runs, and the relay later answers it `duplicate:`.
 *
 * The gateway learns the addressee's pubkey, which relays see anyway, and that the sender is nearby,
 * which is why only bound peers may ask.
 */
class MeshGateway(
    private val enabled: () -> Boolean,
    private val publish: suspend (NostrEvent, Set<RelayDTO>) -> Boolean,
    private val nowSeconds: () -> Long,
) {
    private val published = LinkedHashSet<String>()

    sealed interface Outcome {
        data object Published : Outcome

        data class Refused(val reason: String) : Outcome
    }

    suspend fun onUplink(fromBoundPeer: Boolean, json: String, relays: List<String>): Outcome {
        if (!enabled()) return Outcome.Refused("gateway off")
        if (!fromBoundPeer) return Outcome.Refused("not a bound peer")
        if (json.encodeToByteArray().size > GizaPayload.MAX_EVENT_JSON_BYTES) return Outcome.Refused("oversized")
        val event = runCatching { Event.fromJson(json) }.getOrNull() ?: return Outcome.Refused("not an event")
        if (event.kind != GiftWrapEvent.KIND && event.kind != GroupEvent.KIND) return Outcome.Refused("kind not carried")
        val expiration = event.tags.firstOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull()
        if (expiration != null && expiration <= nowSeconds()) return Outcome.Refused("expired")
        val verified = NostrEvent.fromEvent(event) ?: return Outcome.Refused("does not verify")
        val targets = relays.take(GizaPayload.MAX_UPLINK_RELAYS)
            .mapNotNull { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it, allowLoopbackCleartext = false)?.url }
            .distinct()
        if (targets.isEmpty()) return Outcome.Refused("no allowed relay")
        if (verified.id in published) return Outcome.Refused("already published")
        published += verified.id
        if (published.size > CAPACITY) published.remove(published.first())
        return if (publish(verified, targets.map { RelayDTO(url = it, read = false, write = true) }.toSet())) {
            Outcome.Published
        } else {
            published.remove(verified.id) // a failed publish may be handed over again
            Outcome.Refused("publish failed")
        }
    }

    private companion object {
        const val CAPACITY = 4_096
    }
}
