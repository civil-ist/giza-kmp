package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import kotlin.time.Clock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeStatus
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxSeal

/**
 * A formed confederation's profile, decided by its groups (docs/confederation-profile.md): filing
 * what the groups say about a change, and reading back where each change stands.
 *
 * A change, an endorsement and an objection are rumors one group seals to every other through their
 * inboxes, as the formation's statements are; a voucher is the one thing a group signs that can be
 * shown to anyone, and it is what the confederation's role holders act on (D5). All of them are
 * filed in `ConfederationEvent` under the confederation they are about, the change's id standing as
 * their `proposalId`.
 */
object ConfederationProfileManager {
    private val logger = Logger.withTag("ConfederationProfileManager")

    // ---- filing ----------------------------------------------------------------------------------

    /**
     * Files [rumor], a change or an answer one of this device's groups' inboxes ([inboxRoomId])
     * opened from [seal], or its own group signed (no seal). Returns whether it was new.
     *
     * A seal, when there is one, must verify and be its rumor's author's: that is what makes a rumor
     * the group's word. Callers have opened it already; this checks again.
     */
    suspend fun recordStatement(database: GizaDatabase, rumor: Event, seal: Event?, inboxRoomId: String?): Boolean {
        if (rumor.kind !in ConfederationKinds.PROFILE_CHANGE_KINDS) return false
        if (seal != null && (!seal.verify() || !seal.pubKey.equals(rumor.pubKey, ignoreCase = true))) {
            logger.w("Profile statement ${rumor.id.take(8)} came in a seal that is not its author's; dropping")
            return false
        }
        val (changeId, confederation) = when (rumor.kind) {
            ConfederationKinds.PROFILE_CHANGE -> ConfederationProfileStatements.parseChange(rumor)?.let { it.id to it.confederation }
            else -> ConfederationProfileStatements.parseAnswer(rumor)?.let { it.changeId to it.confederation }
        } ?: run {
            logger.w("Profile statement ${rumor.id.take(8)} of kind ${rumor.kind} is not well formed; dropping")
            return false
        }
        return database.confederationDao().record(
            ConfederationEvent(
                id = rumor.id,
                kind = rumor.kind,
                pubKey = rumor.pubKey,
                proposalId = changeId,
                eventCreatedAt = rumor.createdAt,
                eventJson = InboxSeal.rumorJson(rumor),
                sealJson = seal?.toJson(),
                inboxRoomId = inboxRoomId,
                confederationId = confederation,
            )
        )
    }

    /**
     * Files [voucher] if it is well formed and its group's key signed it. Returns whether it was new.
     * Anyone can check one: it needs nothing but the group's npub (Phase 0, check 5).
     */
    suspend fun recordVoucher(database: GizaDatabase, voucher: Event): Boolean {
        val parsed = ConfederationProfileStatements.parseVoucher(voucher) ?: run {
            logger.w("Voucher ${voucher.id.take(8)} is not well formed; dropping")
            return false
        }
        if (!GroupKeyStateEvent.isSignedByRoom(voucher, voucher.pubKey)) {
            logger.w("Voucher ${voucher.id.take(8)} does not verify as ${voucher.pubKey.take(8)}'s; dropping")
            return false
        }
        return database.confederationDao().record(
            ConfederationEvent(
                id = voucher.id,
                kind = voucher.kind,
                pubKey = voucher.pubKey,
                proposalId = parsed.changeId,
                eventCreatedAt = voucher.createdAt,
                eventJson = voucher.toJson(),
                confederationId = parsed.confederation,
            )
        )
    }

    /**
     * Files [signed], a kind:0 its confederation's key signed, under that confederation: from its own
     * signing, or off a relay. [changeId] is the change it came from, where this device knows it.
     * Returns whether it was new.
     *
     * Not a `GroupSignedEvent`: that table hangs off a room, and a member of a member group who is
     * no admin holds no room for the confederation, only its charter and this.
     */
    suspend fun recordProfile(database: GizaDatabase, signed: Event, changeId: HexKey? = null): Boolean {
        if (signed.kind != MetadataEvent.KIND || !GroupKeyStateEvent.isSignedByRoom(signed, signed.pubKey)) {
            logger.w("Profile ${signed.id.take(8)} is not a kind:0 its author signed; dropping")
            return false
        }
        return database.confederationDao().record(
            ConfederationEvent(
                id = signed.id,
                kind = signed.kind,
                pubKey = signed.pubKey,
                proposalId = changeId ?: signed.id,
                eventCreatedAt = signed.createdAt,
                eventJson = signed.toJson(),
                confederationId = signed.pubKey,
            )
        )
    }

    // ---- reading ---------------------------------------------------------------------------------

    /** The change [changeId], if this device holds it. */
    suspend fun change(database: GizaDatabase, changeId: HexKey): ConfederationProfileStatements.Change? =
        database.confederationDao().getEvent(changeId)
            ?.takeIf { it.kind == ConfederationKinds.PROFILE_CHANGE }
            ?.let { ConfederationProfileStatements.parseChange(it.toEvent()) }

    /** Where [changeId] stands on this device, or null if it does not hold the change. */
    suspend fun status(database: GizaDatabase, changeId: HexKey, now: Long = Clock.System.now().epochSeconds): ConfederationProfileChangeStatus? {
        val change = change(database, changeId) ?: return null
        val rows = database.confederationDao().getEventsForProposal(changeId)
        return statusOf(change, rows, profiles(database, change.confederation), now)
    }

    /** Every change to [confederationId]'s profile this device holds, newest first, with where each stands. */
    suspend fun statusesOf(database: GizaDatabase, confederationId: HexKey, now: Long = Clock.System.now().epochSeconds): List<ConfederationProfileChangeStatus> =
        statusesFrom(database.confederationDao().getEventsForConfederation(confederationId), profiles(database, confederationId), now)

    /** [statusesOf], from rows and signed kind:0s already read: what a flow's emission is handed. */
    fun statusesFrom(rows: List<ConfederationEvent>, profiles: Profiles, now: Long): List<ConfederationProfileChangeStatus> {
        val byChange = rows.groupBy { it.proposalId }
        return rows.filter { it.kind == ConfederationKinds.PROFILE_CHANGE }
            .mapNotNull { row ->
                val change = ConfederationProfileStatements.parseChange(row.toEvent()) ?: return@mapNotNull null
                statusOf(change, byChange[change.id].orEmpty(), profiles, now)
            }
            .sortedWith(compareByDescending<ConfederationProfileChangeStatus> { it.change.createdAt }.thenByDescending { it.change.id })
    }

    private fun statusOf(
        change: ConfederationProfileStatements.Change,
        rows: List<ConfederationEvent>,
        profiles: Profiles,
        now: Long,
    ): ConfederationProfileChangeStatus {
        val events = rows.map { it.toEvent() }
        return ConfederationProfileChangeStatus.of(
            change = change,
            answers = events.mapNotNull { if (it.kind == ConfederationKinds.PROFILE_CHANGE) null else ConfederationProfileStatements.parseAnswer(it) },
            vouchers = events.filter { it.kind == ConfederationKinds.VOUCHER }.mapNotNull(ConfederationProfileStatements::parseVoucher),
            newestProfile = profiles.newest,
            published = change.profileId in profiles.signedIds,
            now = now,
        )
    }

    /** The kind:0s a confederation has signed that this device holds: their ids, and the newest. */
    class Profiles(val signedIds: Set<HexKey>, val newest: Pair<Long, HexKey>?, val newestProfile: GroupNostrProfile?) {
        companion object {
            val NONE = Profiles(emptySet(), null, null)
        }
    }

    /**
     * The kind:0s [confederationId] has signed that this device holds: those filed under it by
     * [recordProfile], and those its room holds where this device is in it.
     */
    suspend fun profiles(database: GizaDatabase, confederationId: HexKey): Profiles {
        val filed = database.confederationDao().getEventsForConfederation(confederationId)
            .filter { it.kind == MetadataEvent.KIND }
            .map { GroupSignedEvent.fromEvent(it.toEvent(), chatRoomId = confederationId) }
        val rows = (filed + database.groupSignedEventDao().getByChatRoomIdAndKind(confederationId, MetadataEvent.KIND))
            .distinctBy { it.id }
            .filter { it.publicKey == confederationId && it.verifies() }
        val newest = GroupNostrProfile.newestAmong(rows, confederationId)
        return Profiles(
            signedIds = rows.map { it.id }.toSet(),
            newest = newest?.let { it.signedAt.epochSeconds to it.signedEvent.id },
            newestProfile = newest,
        )
    }
}
