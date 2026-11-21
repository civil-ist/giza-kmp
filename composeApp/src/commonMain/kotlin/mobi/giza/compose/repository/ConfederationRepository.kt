package mobi.giza.compose.repository

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant
import mobi.giza.compose.database.model.ConfederationEvent

/**
 * The confederation's events on this device, for the relay layer and the screens
 * (docs/confederation.md).
 */
interface ConfederationRepository {
    /** Files [event] if it is a confederation event its author signed. Whether it was new. */
    suspend fun record(event: Event): Boolean

    /** Events this device signed for and still owes to relays (D9). */
    fun observeUnpublished(): Flow<List<ConfederationEvent>>

    suspend fun markPublished(eventId: HexKey, at: Instant)

    /** The proposals not yet past their expiry, by id: what the relay filter asks for answers to. */
    fun observeOpenProposalIds(): Flow<List<HexKey>>

    /** Where to send an event about [proposalId]: the relays the proposal hints at for its groups. */
    suspend fun relayHintsFor(proposalId: HexKey): List<String>
}
