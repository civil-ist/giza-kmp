package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.dao.GroupInboxWrapLimits
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GroupDmScrubJob
import mobi.giza.compose.database.model.GroupDmScrubReason
import mobi.giza.compose.database.model.GroupDmWrap
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.groupdm.GroupDmSeal
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents

/**
 * Whether an expired payload may be deleted yet. What a person wrote may go the moment it expires;
 * a ceremony's round has to wait until its session has finished with it, because the session is
 * rebuilt from those rows. docs/disappearing-messages.md, D6 and Phase 5.
 */
fun interface PayloadRetention {
    suspend fun isReleased(database: GizaDatabase, payload: GiftWrapPayload): Boolean
}

internal object GroupDmScrubStorage {
    internal var verifyScrub: suspend (GizaDatabase) -> Boolean = { it.scrubFreedPagesAndVacuumVerified() }
}

/**
 * Deletes, from this device, what has disappeared: expired NIP-17 payloads with their wraps, seals
 * and chat lines; wraps addressed to somebody else once the relay would have dropped them; and
 * tombstones that have outlived their wraps. docs/disappearing-messages.md, D6 and Phase 4.
 */
object DisappearingMessageSweeper {
    private val logger = Logger.withTag("DisappearingMessageSweeper")

    /** How often the sweeper looks again when nothing is due sooner: a released ceremony, an unopened wrap. */
    val PERIOD: Duration = 1.hours

    data class Swept(
        val payloads: Int = 0,
        val wraps: Int = 0,
        val tombstones: Int = 0,
        /** The chat lines that went, so a notification showing one can be withdrawn. */
        val messageIds: Set<Long> = emptySet(),
        /** Messages this device wrote that expired before they could be sent. */
        val unsent: Int = 0,
    ) {
        val isEmpty: Boolean get() = payloads == 0 && wraps == 0 && tombstones == 0
    }

    suspend fun sweep(
        database: GizaDatabase,
        retention: PayloadRetention,
        now: Instant = Clock.System.now(),
    ): Swept {
        val dao = database.disappearingDao()
        var payloads = 0
        var unsent = 0
        val messageIds = mutableSetOf<Long>()
        dao.duePayloads(now).forEach { payload ->
            if (!retention.isReleased(database, payload)) return@forEach
            messageIds += dao.sweepPayload(payload)
            payloads += 1
            // Never sealed, so never sent: sealGiftWrapPayload refused it as too late.
            if (payload.giftWrapSealId == null && DisappearingMessages.classOf(payload.kind) == DisappearingMessages.ExpiryClass.Written) unsent += 1
        }
        val groupMessages = sweepGroupDmJobs(database, now) + dao.sweepGroupInboxMessages(now)
        val expiredInboxWraps = database.groupInboxDao().deleteExpiredWraps(now - GroupInboxWrapLimits().recoveryWindow)
        if (expiredInboxWraps > 0) database.scrubFreedPages()
        val expiredReactions = dao.deleteExpiredChatReactions(now)
        // A call's line, which no wrap carries (docs/p2p-voice-calls.md, D7).
        val callLines = dao.dueCallLines(now)
        if (callLines.isNotEmpty()) {
            // In chunks, under SQLite's bound-parameter limit.
            callLines.chunked(500).forEach { dao.deleteLines(it) }
            messageIds += callLines
        }
        // A confederation's signing rounds, kept while their attempt runs and for the signing floor
        // when this device holds none for them (docs/confederation-room-removal.md, Phase 1).
        val heard = database.confederationCeremonyDao().sweepHeard(now - DisappearingMessages.SIGNING_FLOOR.seconds)
        if (heard > 0) logger.i { "Forgot $heard confederation signing message(s)" }
        database.confederationCeremonyDao().sweepCarries(
            now - DisappearingMessages.SIGNING_FLOOR.seconds,
            now - DisappearingMessages.CEREMONY_FLOOR.seconds,
        )
        // A confederation's key ceremony rounds, kept while their ceremony runs and for the ceremony
        // floor when this device holds none for them (docs/confederation-dkg-inboxes.md, Phase 2).
        val ceremonyHeard = database.confederationCeremonyDao().sweepCeremonyHeard(now - DisappearingMessages.CEREMONY_FLOOR.seconds)
        val pruned = database.confederationCeremonyDao().pruneCeremonyHeard() + database.confederationCeremonyDao().pruneCarries()
        if (ceremonyHeard > 0) logger.i { "Forgot $ceremonyHeard confederation key ceremony message(s)" }
        if (pruned > 0) logger.i { "Evicted $pruned confederation key ceremony row(s) over the storage budget" }
        val swept = Swept(
            payloads = payloads + groupMessages + expiredReactions + callLines.size,
            wraps = dao.deleteDueUnlinkedWraps(now),
            tombstones = dao.pruneTombstones(now),
            messageIds = messageIds,
            unsent = unsent,
        )
        if (!swept.isEmpty) logger.i { "Swept ${swept.payloads} payload(s), ${swept.wraps} wrap(s), ${swept.tombstones} tombstone(s)" }
        return swept
    }

    private suspend fun sweepGroupDmJobs(database: GizaDatabase, now: Instant): Int {
        val standaloneLegacy = reconcileGlobalLegacyWraps(database, now)
        val deleted = scrubJobs(database, now, adminRemovalRoom = null, standaloneScrubbed = standaloneLegacy > 0)
        return deleted
    }

    internal suspend fun scrubAdminRemoval(database: GizaDatabase, chatRoomId: String, now: Instant = Clock.System.now()) {
        scrubJobs(database, now, adminRemovalRoom = chatRoomId, standaloneScrubbed = false)
    }

    private suspend fun reconcileGlobalLegacyWraps(database: GizaDatabase, now: Instant): Int {
        val jobs = database.groupDmScrubJobDao()
        var scrubbed = 0
        reconcileLegacyWraps(database, now, jobs.allLegacyUnattributedWraps(), targetRumorId = null) {
            scrubbed += 1
        }
        return scrubbed
    }

    private suspend fun reconcileLegacyWraps(
        database: GizaDatabase,
        now: Instant,
        wraps: List<GroupDmWrap>,
        targetRumorId: HexKey?,
        excludeWrapId: HexKey? = null,
        onScrubbed: () -> Unit = {},
    ): Boolean {
        if (wraps.isEmpty()) return true
        val jobs = database.groupDmScrubJobDao()
        val dmDao = database.groupDmDao()
        var allResolved = true
        wraps.forEach { wrap ->
            if (wrap.id == excludeWrapId) return@forEach
            val seal = wrap.sealJson?.let { runCatching { Event.fromJson(it) }.getOrNull() }
            val kept = seal?.let { dmDao.getConversationKey(wrap.chatRoomId, it.pubKey.lowercase()) }
            val rumor = if (seal != null && kept != null) {
                GroupDmSeal.open(seal, kept.conversationKey.hexToByteArray())
            } else {
                null
            }
            if (rumor == null) {
                allResolved = false
                return@forEach
            }
            val alreadyDeleted = jobs.get(wrap.chatRoomId, rumor.id)?.artifactsDeletedAt != null
            val expired = DisappearingMessages.expirationOf(rumor.tags, rumor.createdAt)
                ?.let { DisappearingMessages.isExpired(it, now.epochSeconds) } == true
            if (rumor.id == targetRumorId || alreadyDeleted || expired) {
                jobs.blankLegacyWrapAndRounds(wrap.chatRoomId, wrap.id, rumor.id)
                onScrubbed()
            } else {
                jobs.attributeLegacyWrap(wrap.id, rumor.id)
            }
        }
        return allResolved
    }

    private suspend fun scrubJobs(
        database: GizaDatabase,
        now: Instant,
        adminRemovalRoom: String?,
        standaloneScrubbed: Boolean,
    ): Int {
        val jobs = database.groupDmScrubJobDao()
        if (adminRemovalRoom == null) jobs.enqueueDue(now)
        val pending = adminRemovalRoom?.let { jobs.pendingAdminRemoval(it) } ?: jobs.pending()
        val readyForStorage = mutableListOf<GroupDmScrubJob>()
        var deleted = 0

        pending.forEach { job ->
            if (jobs.claim(job.chatRoomId, job.rumorId, job.generation) != 1) return@forEach
            val claimed = job.copy(generation = job.generation + 1)
            try {
                if (claimed.reason == GroupDmScrubReason.ADMIN_REMOVAL && claimed.signingSessionId == null) {
                    if (claimed.artifactsDeletedAt == null) {
                        database.marmotInnerEventDao().sanitizeTransport(
                            chatRoomId = claimed.chatRoomId,
                            kinds = listOf(GroupEcdhEvents.PARTIALS, GroupEcdhEvents.FAILURE),
                            at = now,
                        )
                        if (!jobs.purgeRoom(claimed, now)) return@forEach
                    }
                    readyForStorage += claimed
                    return@forEach
                }
                if (claimed.artifactsDeletedAt == null) {
                    val failureReason = if (claimed.reason == GroupDmScrubReason.ADMIN_REMOVAL) {
                        "Removed from group admins"
                    } else {
                        "Expired before signing finished"
                    }
                    val contentClean = claimed.signingSessionId?.let { sessionId ->
                        val terminal = redactTerminalSeals(database, sessionId, failureReason)
                        if (terminal) {
                            database.marmotInnerEventDao().sanitizeGroupDmProposals(
                                sessionId = sessionId,
                                proposalKind = FrostSigningEvents.PROPOSAL,
                                at = now,
                            )
                            database.groupSignedEventDao().deleteGroupDmSeals(sessionId, SealEvent.KIND)
                        }
                        terminal
                    } ?: true
                    val legacyClean = if (claimed.reason == GroupDmScrubReason.ADMIN_REMOVAL) {
                        true
                    } else {
                        reconcileLegacyWraps(
                            database = database,
                            now = now,
                            wraps = jobs.legacyUnattributedWraps(claimed.chatRoomId),
                            targetRumorId = claimed.rumorId,
                            excludeWrapId = claimed.wrapId,
                        )
                    }
                    val allClean = contentClean && legacyClean
                    if (!jobs.deleteVisibleArtifacts(claimed, now, allClean)) return@forEach
                    if (!allClean) return@forEach
                    deleted += 1
                }
                readyForStorage += claimed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Group DM scrub ${claimed.chatRoomId}/${claimed.rumorId} remains pending", e)
            }
        }

        if ((readyForStorage.isNotEmpty() || standaloneScrubbed) && GroupDmScrubStorage.verifyScrub(database)) {
            readyForStorage.forEach { job ->
                jobs.markStorageScrubbed(job.chatRoomId, job.rumorId, job.generation, now)
            }
        }
        return deleted
    }

    private suspend fun redactTerminalSeals(database: GizaDatabase, sessionId: String, failureReason: String): Boolean {
        val dao = database.frostSigningSessionDao()
        // Every profile's row in the session carried the expired message (docs/two-profiles-in-one-group.md, D3).
        val owners = dao.getOwnersOfSession(sessionId)
        if (owners.isEmpty()) return true
        if (!FrostSigningManager.failForGroupDmScrub(database, sessionId, failureReason)) return false
        return owners.all { owner -> redactTerminalSeals(dao, sessionId, owner) }
    }

    private suspend fun redactTerminalSeals(dao: mobi.giza.compose.database.dao.FrostSigningSessionDao, sessionId: String, userPublicKey: String): Boolean {
        val session = dao.getSessionById(sessionId, userPublicKey) ?: return true
        if (session.stage != FrostSigningStage.COMPLETE && session.stage != FrostSigningStage.FAILED) return false
        val items = dao.getItems(sessionId, userPublicKey)
        val redacted = items.map { item ->
            val root = Json.parseToJsonElement(item.unsignedEventJson) as? JsonObject
                ?: throw IllegalStateException("A signing item is not an event")
            val kind = root["kind"]?.jsonPrimitive?.intOrNull
            if (kind != SealEvent.KIND) return@map item
            val content = root["content"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalStateException("A seal has no ciphertext field")
            if (content.isEmpty()) return@map item
            item.copy(
                unsignedEventJson = Json.encodeToString(
                    JsonObject.serializer(),
                    JsonObject(root.toMutableMap().apply { put("content", JsonPrimitive("")) }),
                )
            )
        }
        if (redacted != items) dao.upsertItems(redacted)
        return true
    }

    /**
     * Sweeps whenever something falls due, and every [PERIOD] besides, until cancelled. The soonest
     * expiry is observed, so a message stamped to go in five minutes is not left for an hour; a
     * sweep that deletes something changes that table and starts the wait again.
     */
    suspend fun run(
        database: GizaDatabase,
        retention: PayloadRetention,
        onSwept: suspend (Swept) -> Unit,
        /** Runs after every sweep, on the same clock: what files in chat leave behind (docs/p2p-media-webtorrent.md, Phase 7). */
        alongside: suspend (Instant) -> Unit = {},
    ) {
        database.disappearingDao().observeNextPayloadExpiry().collectLatest { next ->
            next?.let { due ->
                val wait = due - Clock.System.now()
                if (wait > Duration.ZERO) delay(wait)
            }
            while (true) {
                runCatching { sweep(database, retention) }
                    .onSuccess { if (!it.isEmpty) onSwept(it) }
                    .onFailure { logger.e("Sweep failed", it) }
                runCatching { alongside(Clock.System.now()) }
                    .onFailure { logger.e("Attachment sweep failed", it) }
                delay(PERIOD)
            }
        }
    }

    /**
     * A wrap that arrived carrying a message already past its expiry: never filed, and remembered so
     * a re-sync does not open it again before the relay drops it (D6). The wrap's own expiry is
     * when that happens; without one, two days past the message's, which is the most the wrap can
     * outlive it by (D5).
     */
    suspend fun dropOnArrival(database: GizaDatabase, wrapId: String, wrapTags: Array<Array<String>>, wrapCreatedAt: Long, rumorExpiry: Instant) {
        val dropAfter = DisappearingMessages.expirationOf(wrapTags, wrapCreatedAt)?.let { Instant.fromEpochSeconds(it) }
            ?: (rumorExpiry + DisappearingMessages.WRAP_SLACK.seconds)
        database.disappearingDao().dropOnArrival(wrapId, dropAfter, tombstoneUntil = dropAfter + DisappearingMessages.WRAP_SLACK.seconds)
        logger.i { "Wrap $wrapId carried a message that expired at $rumorExpiry; not filed" }
    }
}

/**
 * What a person wrote goes the moment it expires; nothing else goes yet. The retention Phase 4
 * ships with, so that the sweeper deletes nothing a ceremony still reads before Phase 5 says when
 * each protocol is done with its rounds (docs/disappearing-messages.md, Phase 4).
 */
object WrittenOnlyRetention : PayloadRetention {
    override suspend fun isReleased(database: GizaDatabase, payload: GiftWrapPayload): Boolean =
        DisappearingMessages.classOf(payload.kind) == DisappearingMessages.ExpiryClass.Written
}
