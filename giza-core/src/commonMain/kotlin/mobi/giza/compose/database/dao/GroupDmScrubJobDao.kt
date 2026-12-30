package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.GroupDmMessage
import mobi.giza.compose.database.model.GroupDmScrubJob
import mobi.giza.compose.database.model.GroupDmScrubJob.Companion.ADMIN_REMOVAL_ROOM
import mobi.giza.compose.database.model.GroupDmScrubJob.Companion.adminRemovalSession
import mobi.giza.compose.database.model.GroupDmScrubReason
import mobi.giza.compose.database.model.GroupDmWrap
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.managers.GroupDmRefusal
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.groupdm.GroupDmManifest

@Dao
abstract class GroupDmScrubJobDao {
    @Query("SELECT * FROM GroupDmMessage WHERE expiresAt IS NOT NULL AND expiresAt <= :now")
    protected abstract suspend fun dueMessages(now: Instant): List<GroupDmMessage>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insert(job: GroupDmScrubJob): Long

    @Query(
        "UPDATE GroupDmScrubJob SET wrapId = :wrapId, signingSessionId = :signingSessionId, " +
            "expiresAt = :expiresAt, generation = generation + 1, artifactsDeletedAt = NULL, " +
            "storageScrubbedAt = NULL WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId AND artifactsDeletedAt IS NOT NULL"
    )
    protected abstract suspend fun reactivate(
        chatRoomId: HexKey,
        rumorId: HexKey,
        wrapId: HexKey?,
        signingSessionId: String?,
        expiresAt: Instant?,
    ): Int

    @Transaction
    open suspend fun enqueueDue(now: Instant) {
        dueMessages(now).forEach { message ->
            val job = GroupDmScrubJob(
                rumorId = message.rumorId,
                chatRoomId = message.chatRoomId,
                wrapId = message.wrapId,
                signingSessionId = message.signingSessionId,
                expiresAt = requireNotNull(message.expiresAt),
            )
            if (insert(job) == -1L) {
                reactivate(job.chatRoomId, job.rumorId, job.wrapId, job.signingSessionId, job.expiresAt)
            }
        }
    }

    @Query("SELECT * FROM GroupDmMessage WHERE chatRoomId = :chatRoomId")
    protected abstract suspend fun messagesForRoom(chatRoomId: HexKey): List<GroupDmMessage>

    @Query("SELECT DISTINCT signingSessionId FROM GroupDmOutbound WHERE chatRoomId = :chatRoomId")
    protected abstract suspend fun outboundSessionIds(chatRoomId: HexKey): List<String>

    @Query("SELECT * FROM GroupDmScrubJob WHERE chatRoomId = :chatRoomId AND signingSessionId IS NOT NULL")
    protected abstract suspend fun sessionJobsForRoom(chatRoomId: HexKey): List<GroupDmScrubJob>

    @Query(
        "SELECT * FROM MarmotInnerEvent WHERE chatRoomId = :chatRoomId AND kind = :proposalKind " +
            "AND tags LIKE '%' || :manifestTag || '%'"
    )
    protected abstract suspend fun groupDmProposals(
        chatRoomId: HexKey,
        proposalKind: Int,
        manifestTag: String,
    ): List<MarmotInnerEvent>

    @Query("SELECT * FROM MarmotInnerEvent WHERE chatRoomId = :chatRoomId AND kind = :proposalKind")
    protected abstract suspend fun signingProposals(chatRoomId: HexKey, proposalKind: Int): List<MarmotInnerEvent>

    @Query(
        "SELECT i.* FROM FrostSigningItem i " +
            "INNER JOIN FrostSigningSession s ON s.id = i.sessionId AND s.userPublicKey = i.userPublicKey " +
            "WHERE s.chatRoomId = :chatRoomId"
    )
    protected abstract suspend fun signingItemsForRoom(chatRoomId: HexKey): List<FrostSigningItem>

    private suspend fun groupDmSigningSessions(chatRoomId: HexKey): Set<String> {
        val nonGroupDmProposals = signingProposals(chatRoomId, FrostSigningEvents.PROPOSAL)
            .filterNot { GroupDmManifest.isCarriedBy(it.tags) }
            .mapNotNull { FrostSigningEvents.parseSessionId(it.tags) }
            .toSet()
        return signingItemsForRoom(chatRoomId)
            .groupBy { it.sessionId }
            .filter { (sessionId, items) ->
                sessionId !in nonGroupDmProposals && GroupDmRefusal.involvesItems(items)
            }
            .keys
    }

    open suspend fun hasUnscrubbedGroupDmSigningSession(chatRoomId: HexKey): Boolean =
        groupDmSigningSessions(chatRoomId).any { !hasSigningSession(it) }

    @Query(
        "UPDATE GroupDmScrubJob SET wrapId = :wrapId, signingSessionId = :signingSessionId, " +
            "expiresAt = NULL, reason = 'ADMIN_REMOVAL', generation = generation + 1, " +
            "artifactsDeletedAt = NULL, storageScrubbedAt = NULL " +
            "WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId"
    )
    protected abstract suspend fun resetForAdminRemoval(
        chatRoomId: HexKey,
        rumorId: HexKey,
        wrapId: HexKey?,
        signingSessionId: String?,
    ): Int

    @Transaction
    open suspend fun enqueueAdminRemoval(chatRoomId: HexKey) {
        val messages = messagesForRoom(chatRoomId)
        val existing = sessionJobsForRoom(chatRoomId)
        val proposalSessions = groupDmProposals(chatRoomId, FrostSigningEvents.PROPOSAL, GroupDmManifest.MANIFEST_TAG)
            .filter { GroupDmManifest.isCarriedBy(it.tags) }
            .mapNotNull { FrostSigningEvents.parseSessionId(it.tags) }
        val signingSessions = groupDmSigningSessions(chatRoomId)
        val sessionIds = (messages.mapNotNull { it.signingSessionId } + outboundSessionIds(chatRoomId) +
            existing.mapNotNull { it.signingSessionId } + proposalSessions + signingSessions).distinct()
        val jobs = sessionIds.map { sessionId ->
            val message = messages.firstOrNull { it.signingSessionId == sessionId }
            val previous = existing.firstOrNull { it.signingSessionId == sessionId }
            GroupDmScrubJob(
                chatRoomId = chatRoomId,
                rumorId = message?.rumorId ?: previous?.rumorId ?: adminRemovalSession(sessionId),
                wrapId = message?.wrapId ?: previous?.wrapId,
                signingSessionId = sessionId,
                expiresAt = null,
                reason = GroupDmScrubReason.ADMIN_REMOVAL,
            )
        } + GroupDmScrubJob(
            chatRoomId = chatRoomId,
            rumorId = ADMIN_REMOVAL_ROOM,
            wrapId = null,
            signingSessionId = null,
            expiresAt = null,
            reason = GroupDmScrubReason.ADMIN_REMOVAL,
        )
        jobs.forEach { job ->
            if (insert(job) == -1L) {
                resetForAdminRemoval(job.chatRoomId, job.rumorId, job.wrapId, job.signingSessionId)
            }
        }
    }

    @Query("SELECT EXISTS(SELECT 1 FROM GroupDmScrubJob WHERE chatRoomId = :chatRoomId AND reason = 'ADMIN_REMOVAL' AND storageScrubbedAt IS NULL)")
    abstract suspend fun hasPendingAdminRemoval(chatRoomId: HexKey): Boolean

    @Query(
        "SELECT * FROM GroupDmScrubJob WHERE chatRoomId = :chatRoomId AND reason = 'ADMIN_REMOVAL' " +
            "AND storageScrubbedAt IS NULL ORDER BY CASE WHEN signingSessionId IS NULL THEN 1 ELSE 0 END, rumorId ASC"
    )
    abstract suspend fun pendingAdminRemoval(chatRoomId: HexKey): List<GroupDmScrubJob>

    @Query("SELECT * FROM GroupDmScrubJob WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId")
    abstract suspend fun get(chatRoomId: HexKey, rumorId: HexKey): GroupDmScrubJob?

    @Query("SELECT EXISTS(SELECT 1 FROM GroupDmScrubJob WHERE signingSessionId = :signingSessionId)")
    abstract suspend fun hasSigningSession(signingSessionId: String): Boolean

    @Query(
        "SELECT * FROM GroupDmScrubJob WHERE storageScrubbedAt IS NULL " +
            "ORDER BY CASE WHEN reason = 'ADMIN_REMOVAL' AND signingSessionId IS NULL THEN 1 ELSE 0 END, expiresAt ASC, rumorId ASC"
    )
    abstract suspend fun pending(): List<GroupDmScrubJob>

    @Query(
        "UPDATE GroupDmScrubJob SET generation = generation + 1 " +
            "WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId AND generation = :expectedGeneration AND storageScrubbedAt IS NULL"
    )
    abstract suspend fun claim(chatRoomId: HexKey, rumorId: HexKey, expectedGeneration: Long): Int

    @Query(
        "UPDATE GroupDmScrubJob SET artifactsDeletedAt = :at " +
            "WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId AND generation = :generation AND artifactsDeletedAt IS NULL"
    )
    protected abstract suspend fun markArtifactsDeleted(
        chatRoomId: HexKey,
        rumorId: HexKey,
        generation: Long,
        at: Instant,
    ): Int

    @Query("UPDATE GroupDmWrap SET wrapJson = '', sealJson = NULL WHERE id = :wrapId")
    protected abstract suspend fun blankWrap(wrapId: HexKey): Int

    @Query(
        "UPDATE GroupDmWrap SET wrapJson = '', sealJson = NULL " +
            "WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId"
    )
    protected abstract suspend fun blankDuplicateWraps(chatRoomId: HexKey, rumorId: HexKey): Int

    @Query("DELETE FROM GroupDmOutbound WHERE signingSessionId = :signingSessionId")
    protected abstract suspend fun deleteOutbound(signingSessionId: String): Int

    @Query("DELETE FROM GroupDmMessage WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId")
    protected abstract suspend fun deleteMessage(chatRoomId: HexKey, rumorId: HexKey): Int

    @Query(
        "DELETE FROM GroupEcdhPartial WHERE roundId IN (" +
            "SELECT id FROM GroupEcdhRound WHERE chatRoomId = :chatRoomId AND purpose = 'WRAP' AND ref IN (" +
            "SELECT id FROM GroupDmWrap WHERE chatRoomId = :chatRoomId AND (rumorId = :rumorId OR id = :wrapId)))"
    )
    protected abstract suspend fun deleteWrapPartials(chatRoomId: HexKey, rumorId: HexKey, wrapId: HexKey?): Int

    @Query(
        "DELETE FROM GroupEcdhRound WHERE chatRoomId = :chatRoomId AND purpose = 'WRAP' AND ref IN (" +
            "SELECT id FROM GroupDmWrap WHERE chatRoomId = :chatRoomId AND (rumorId = :rumorId OR id = :wrapId))"
    )
    protected abstract suspend fun deleteWrapRounds(chatRoomId: HexKey, rumorId: HexKey, wrapId: HexKey?): Int

    @Query(
        "SELECT * FROM GroupDmWrap WHERE chatRoomId = :chatRoomId " +
            "AND state = 'OPENED' AND rumorId IS NULL AND (wrapJson != '' OR sealJson IS NOT NULL)"
    )
    abstract suspend fun legacyUnattributedWraps(chatRoomId: HexKey): List<GroupDmWrap>

    @Query(
        "SELECT * FROM GroupDmWrap WHERE state = 'OPENED' AND rumorId IS NULL AND (wrapJson != '' OR sealJson IS NOT NULL)"
    )
    abstract suspend fun allLegacyUnattributedWraps(): List<GroupDmWrap>

    @Query("UPDATE GroupDmWrap SET rumorId = :rumorId WHERE id = :wrapId AND rumorId IS NULL")
    abstract suspend fun attributeLegacyWrap(wrapId: HexKey, rumorId: HexKey): Int

    @Query(
        "DELETE FROM GroupEcdhPartial WHERE roundId IN (" +
            "SELECT id FROM GroupEcdhRound WHERE chatRoomId = :chatRoomId AND ref = :wrapId AND purpose = 'WRAP')"
    )
    protected abstract suspend fun deleteLegacyWrapPartials(chatRoomId: HexKey, wrapId: HexKey): Int

    @Query("DELETE FROM GroupEcdhRound WHERE chatRoomId = :chatRoomId AND ref = :wrapId AND purpose = 'WRAP'")
    protected abstract suspend fun deleteLegacyWrapRounds(chatRoomId: HexKey, wrapId: HexKey): Int

    @Transaction
    open suspend fun blankLegacyWrapAndRounds(chatRoomId: HexKey, wrapId: HexKey, rumorId: HexKey) {
        attributeLegacyWrap(wrapId, rumorId)
        deleteLegacyWrapPartials(chatRoomId, wrapId)
        deleteLegacyWrapRounds(chatRoomId, wrapId)
        blankWrap(wrapId)
    }

    @Transaction
    open suspend fun deleteVisibleArtifacts(job: GroupDmScrubJob, at: Instant, artifactsClean: Boolean): Boolean {
        if (artifactsClean && markArtifactsDeleted(job.chatRoomId, job.rumorId, job.generation, at) != 1) return false
        deleteWrapPartials(job.chatRoomId, job.rumorId, job.wrapId)
        deleteWrapRounds(job.chatRoomId, job.rumorId, job.wrapId)
        job.wrapId?.let { blankWrap(it) }
        blankDuplicateWraps(job.chatRoomId, job.rumorId)
        job.signingSessionId?.let { deleteOutbound(it) }
        deleteMessage(job.chatRoomId, job.rumorId)
        return true
    }

    @Query("DELETE FROM GroupEcdhPartial WHERE roundId IN (SELECT id FROM GroupEcdhRound WHERE chatRoomId = :chatRoomId)")
    protected abstract suspend fun deletePartials(chatRoomId: HexKey): Int

    @Query("DELETE FROM GroupEcdhRound WHERE chatRoomId = :chatRoomId")
    protected abstract suspend fun deleteRounds(chatRoomId: HexKey): Int

    @Query("DELETE FROM GroupConversationKey WHERE chatRoomId = :chatRoomId")
    protected abstract suspend fun deleteConversationKeys(chatRoomId: HexKey): Int

    @Query("DELETE FROM GroupDmWrap WHERE chatRoomId = :chatRoomId")
    protected abstract suspend fun deleteWraps(chatRoomId: HexKey): Int

    @Query("DELETE FROM GroupDmOutbound WHERE chatRoomId = :chatRoomId")
    protected abstract suspend fun deleteOutboundForRoom(chatRoomId: HexKey): Int

    @Query("DELETE FROM GroupDmMessage WHERE chatRoomId = :chatRoomId")
    protected abstract suspend fun deleteMessages(chatRoomId: HexKey): Int

    @Transaction
    open suspend fun purgeRoom(job: GroupDmScrubJob, at: Instant): Boolean {
        if (markArtifactsDeleted(job.chatRoomId, job.rumorId, job.generation, at) != 1) return false
        deletePartials(job.chatRoomId)
        deleteRounds(job.chatRoomId)
        deleteConversationKeys(job.chatRoomId)
        deleteWraps(job.chatRoomId)
        deleteOutboundForRoom(job.chatRoomId)
        deleteMessages(job.chatRoomId)
        return true
    }

    @Query(
        "UPDATE GroupDmScrubJob SET storageScrubbedAt = :at " +
            "WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId AND generation = :generation AND artifactsDeletedAt IS NOT NULL"
    )
    abstract suspend fun markStorageScrubbed(
        chatRoomId: HexKey,
        rumorId: HexKey,
        generation: Long,
        at: Instant,
    ): Int
}
