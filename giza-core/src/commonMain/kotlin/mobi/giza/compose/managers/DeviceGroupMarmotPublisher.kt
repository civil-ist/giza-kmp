package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.RelayPool
import mobi.giza.compose.network.sockets.NostrIncomingMessage

/** Publishes through Giza's existing relay pool without creating ordinary event or broadcast rows. */
class DeviceGroupMarmotPublisher(
    private val transport: EventPublishTransport,
) : MarmotPublisher {
    private val logger = Logger.withTag("DeviceGroupMarmotPublisher")

    override suspend fun publish(event: Event, relays: Set<NormalizedRelayUrl>): Boolean {
        if (relays.isEmpty()) return false
        val wire = NostrEvent(
            id = event.id,
            pubKey = event.pubKey,
            kind = event.kind,
            tags = event.tags,
            content = event.content,
            sig = event.sig,
            createdAt = kotlin.time.Instant.fromEpochSeconds(event.createdAt),
        )
        val targets = relays.map { RelayDTO(url = it.url, read = false, write = true) }.toSet()
        var accepted = false
        try {
            withTimeout((RelayPool.PUBLISH_TIMEOUT * 2).milliseconds) {
                val firstAccepted = transport.publishEvent(wire, targets)
                    .take(targets.size)
                    .firstOrNull { result ->
                        val ok = result.result as? NostrIncomingMessage.OkMessage
                        result.error == null && ok?.success == true
                    }
                accepted = firstAccepted != null
            }
        } catch (_: TimeoutCancellationException) {
            // An accept that arrived before the timeout still counts.
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w("Device-group publish ${event.id.take(8)} ended before every relay answered: ${e.message}")
        }
        return accepted
    }
}
