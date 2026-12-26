package mobi.giza.compose.nostr.media

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.nostr.DmRelayRouting
import mobi.giza.compose.nostr.RelayUrlSecurity

/**
 * [WrapPublisher] over a recipient's DM relays. docs/p2p-media-webtorrent.md, D4.
 *
 * Straight to the relays through [EventPublishTransport], never through the
 * `BroadcastNostrEventRequest` queue: that queue hangs off a `NostrEvent` row and retries for as
 * long as it takes, and an offer is a five-minute message nobody should keep. The relays are the
 * ones every NIP-17 wrap to [recipient] goes to: Giza's defaults with the recipient's verified
 * kind-10050 list. A wrap counts as delivered once one relay answers OK, which is all an offer
 * needs; a relay that refuses an ephemeral kind answers `false`, and the caller falls back to a
 * stored wrap.
 */
class DmRelayWrapPublisher(
    private val transport: EventPublishTransport,
    private val relaysFor: suspend (HexKey) -> List<String>,
    private val timeout: Duration = PUBLISH_TIMEOUT,
) : WrapPublisher {

    private val logger = Logger.withTag("DmRelayWrapPublisher")

    override suspend fun publish(wrap: Event, recipient: HexKey): Boolean {
        val targets = relaysFor(recipient)
            .mapNotNull { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it)?.url }
            .distinct()
        if (targets.isEmpty()) {
            logger.w { "publish kind=${wrap.kind} id=${wrap.id.take(8)} to=${recipient.take(8)} skipped: no relays" }
            return false
        }

        return try {
            val ok = withTimeoutOrNull(timeout) {
                transport.publishEvent(
                    nostrEvent = wireEventOf(wrap),
                    relays = targets.map { RelayDTO(url = it, read = false, write = true) }.toSet(),
                ).take(targets.size).firstOrNull { result ->
                    val okMsg = result.result as? NostrIncomingMessage.OkMessage
                    val accepted = result.error == null && okMsg?.success == true
                    if (!accepted) {
                        logger.w {
                            "publish kind=${wrap.kind} id=${wrap.id.take(8)} relay=${result.relayUrl} " +
                                "ok=${okMsg?.success} msg=${okMsg?.message} err=${result.error}"
                        }
                    }
                    accepted
                } != null
            } ?: false
            if (!ok) {
                logger.w { "publish kind=${wrap.kind} id=${wrap.id.take(8)} to=${recipient.take(8)} failed/timed out targets=$targets" }
            }
            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "Could not send a kind-${wrap.kind} peer signal wrap" }
            false
        }
    }

    companion object {
        /** An offer is useful for seconds; a relay that has not answered by now is not going to help. */
        val PUBLISH_TIMEOUT: Duration = 10.seconds

        /** The event as the relay pool wants it. Never written to the `NostrEvent` table. */
        internal fun wireEventOf(event: Event) = NostrEvent(
            id = event.id,
            pubKey = event.pubKey,
            kind = event.kind,
            tags = event.tags,
            content = event.content,
            sig = event.sig,
            createdAt = Instant.fromEpochSeconds(event.createdAt),
        )

        /** Giza's default DM relays with [publicKey]'s verified kind-10050 list, as every NIP-17 wrap uses. */
        suspend fun dmRelaysOf(database: GizaDatabase, publicKey: HexKey): List<String> {
            val candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
                publicKey = publicKey.lowercase(),
                kind = DmRelayListEvent.KIND,
            )
            return DmRelayRouting.unionWithDefaults(
                DmRelayRouting.extractVerifiedAnnouncedRelays(candidates, publicKey),
            ).map { it.url }
        }
    }
}
