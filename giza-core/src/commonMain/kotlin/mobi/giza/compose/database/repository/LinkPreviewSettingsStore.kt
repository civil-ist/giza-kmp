package mobi.giza.compose.database.repository

import androidx.room3.withWriteTransaction
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import kotlin.time.Instant
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatPreferences
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.nostr.LinkPreviews

/**
 * An identity's link preview setting and its one-time notice. docs/link-previews.md, D7.
 *
 * No row means the defaults: previews on, notice not yet answered. So an identity that upgrades
 * generates previews from the first link it types, the same as a new one.
 */
class LinkPreviewSettingsStore(private val database: GizaDatabase) {

    fun observe(userPublicKey: HexKey): Flow<ChatPreferences> =
        database.chatPreferencesDao().observe(userPublicKey).map { it ?: ChatPreferences(userPublicKey) }

    suspend fun get(userPublicKey: HexKey): ChatPreferences =
        database.chatPreferencesDao().get(userPublicKey) ?: ChatPreferences(userPublicKey)

    suspend fun setGenerate(userPublicKey: HexKey, on: Boolean) {
        withContext(NonCancellable) {
            database.linkPreviewDispatchRegistry.withSettingsTransition {
                if (!on) {
                    database.linkPreviewDispatchRegistry.runOptOut(userPublicKey) {
                        database.withWriteTransaction {
                            database.chatPreferencesDao().setGenerate(userPublicKey, false)
                            stripAllQueuedLinkPreviewsInTx(userPublicKey)
                            revokeUnfinishedPreviewBroadcastsInTx(userPublicKey)
                        }
                    }
                } else {
                    database.withWriteTransaction {
                        database.chatPreferencesDao().setGenerate(userPublicKey, true)
                    }
                }
            }
        }
    }

    /** The notice was answered: with *Turn off* ([turnOff]) or with *OK*. Either way it is not shown again. */
    suspend fun answerNotice(userPublicKey: HexKey, turnOff: Boolean) {
        withContext(NonCancellable) {
            database.linkPreviewDispatchRegistry.withSettingsTransition {
                if (turnOff) {
                    database.linkPreviewDispatchRegistry.runOptOut(userPublicKey) {
                        database.withWriteTransaction {
                            database.chatPreferencesDao().answerNotice(userPublicKey, true)
                            stripAllQueuedLinkPreviewsInTx(userPublicKey)
                            revokeUnfinishedPreviewBroadcastsInTx(userPublicKey)
                        }
                    }
                } else {
                    database.withWriteTransaction {
                        database.chatPreferencesDao().answerNotice(userPublicKey, false)
                    }
                }
            }
        }
    }

    internal suspend fun stripAllQueuedLinkPreviewsInTx(userPublicKey: HexKey) {
        val attemptedGiftWrapIds = mutableSetOf<HexKey>()
        while (true) {
            val next = database.giftWrapPayloadDao().getUnsealedByPublicKey(userPublicKey)
                .firstOrNull { hasPreviewTag(it.tags) && it.id !in attemptedGiftWrapIds }
                ?: break
            attemptedGiftWrapIds += next.id
            stripQueuedGiftWrapPayloadInTx(next)
        }
        val attemptedMarmotIds = mutableSetOf<HexKey>()
        while (true) {
            val next = database.marmotInnerEventDao().getUnprocessedByPublicKey(userPublicKey)
                .firstOrNull { hasPreviewTag(it.tags) && it.id !in attemptedMarmotIds }
                ?: break
            attemptedMarmotIds += next.id
            stripQueuedMarmotInnerEventInTx(next)
        }
    }

    internal suspend fun recordRevokedBroadcastEventInTx(nostrEventId: HexKey) {
        database.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = REVOKED_BROADCAST_OWNER,
                name = revokedBroadcastBlobName(nostrEventId),
                bytes = byteArrayOf(1),
            ),
        )
    }

    /**
     * Whether [nostrEventId]'s broadcast was revoked: a tombstone under the library's owner, or
     * under one an earlier release of the host wrote it with
     * ([mobi.giza.compose.HostLegacyNames.revokedLinkPreviewOwners]). Those are read where they
     * lie, never moved, so the old fence stands for as long as the database does.
     */
    internal suspend fun isBroadcastEventRevoked(nostrEventId: HexKey): Boolean {
        val dao = database.marmotDeviceGroupBlobDao()
        val name = revokedBroadcastBlobName(nostrEventId)
        if (dao.get(REVOKED_BROADCAST_OWNER, name) != null) return true
        return database.hostLegacyNames.revokedLinkPreviewOwners.any { owner -> dao.get(owner, name) != null }
    }

    internal suspend fun revokeUnfinishedPreviewBroadcastsInTx(userPublicKey: HexKey) {
        val marmotEventIds = database.marmotInnerEventDao()
            .getPublishedWithUnfinishedBroadcasts(userPublicKey)
            .filter { hasPreviewTag(it.tags) }
            .mapNotNull { it.marmotGroupEventId }
        val sealedPayloadIds = database.giftWrapPayloadDao()
            .getSealedWithUnfinishedBroadcasts(userPublicKey)
            .filter { hasPreviewTag(it.tags) }
            .map { it.id }
        val nip17EventIds = if (sealedPayloadIds.isEmpty()) {
            emptyList()
        } else {
            sealedPayloadIds.chunked(500).flatMap { chunk ->
                database.giftWrapPayloadDao().getWrapNostrEventIdsByPayloadIds(chunk)
            }
        }
        val revokedEventIds = (marmotEventIds + nip17EventIds).distinct()
        revokedEventIds.forEach { recordRevokedBroadcastEventInTx(it) }
        revokedEventIds
            .chunked(500)
            .forEach { chunk ->
                database.broadcastNostrEventRequestDao().deleteUnfinishedByNostrEventIds(chunk)
            }
    }

    internal suspend fun lookupStrippedReplacementIdInTx(
        scope: String,
        userPublicKey: HexKey,
        oldId: HexKey,
    ): HexKey? {
        val visited = mutableSetOf(oldId.lowercase())
        var current: HexKey? = null
        var cursor = oldId
        repeat(32) {
            val next = database.marmotDeviceGroupBlobDao()
                .get(userPublicKey.lowercase(), rekeyBlobName(scope, cursor))
                ?.bytes
                ?.decodeToString()
                ?: return current
            if (!visited.add(next.lowercase())) return current
            current = next
            cursor = next
        }
        return current
    }

    private suspend fun recordStrippedReplacementIdInTx(
        scope: String,
        userPublicKey: HexKey,
        oldId: HexKey,
        newId: HexKey,
    ) {
        database.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = userPublicKey.lowercase(),
                name = rekeyBlobName(scope, oldId),
                bytes = newId.encodeToByteArray(),
            ),
        )
    }

    internal suspend fun stripQueuedGiftWrapPayloadInTx(payload: GiftWrapPayload): GiftWrapPayload? {
        val current = database.giftWrapPayloadDao().getById(payload.id) ?: return null
        if (current.giftWrapSealId != null || !hasPreviewTag(current.tags)) return current
        val strippedTags = stripPreviewTags(current.tags)
        // Always step strictly off the original second before probing so a later identical plain
        // send at `current.createdAt` never computes the same natural rumor id and merges/overwrites.
        var candidateCreatedAt = current.createdAt.epochSeconds - 1L
        var candidateId = strippedRumorId(current.publicKey, candidateCreatedAt, current.kind, strippedTags, current.content)
        while (candidateId == current.id ||
            database.giftWrapPayloadDao().getById(candidateId) != null ||
            database.chatReactionDao().existsByEventId(candidateId.lowercase()) ||
            database.chatAttachmentDao().existsByMessageEventId(candidateId)
        ) {
            candidateCreatedAt -= 1L
            candidateId = strippedRumorId(current.publicKey, candidateCreatedAt, current.kind, strippedTags, current.content)
        }
        val stripped = current.copy(
            id = candidateId,
            createdAt = Instant.fromEpochSeconds(candidateCreatedAt),
            tags = strippedTags,
        )
        database.giftWrapPayloadDao().insert(stripped)
        recordStrippedReplacementIdInTx(SCOPE_NIP17, current.publicKey, current.id, stripped.id)
        database.chatMessageDao().rekeyGiftWrapPayloadId(oldId = current.id, newId = stripped.id)
        database.chatRoomDao().rekeyInitialGiftWrapPayloadId(oldId = current.id, newId = stripped.id)
        database.chatAttachmentDao().rekeyMessageEventId(oldId = current.id, newId = stripped.id.lowercase())
        database.giftWrapPayloadDao().deleteUnsealedById(current.id)
        database.chatMessageDao().deleteLinkPreviewByGiftWrapPayloadId(stripped.id)
        cascadeRekeyGiftWrapDependentsInTx(current.publicKey, current.id, stripped.id)
        return stripped
    }

    internal suspend fun stripQueuedMarmotInnerEventInTx(inner: MarmotInnerEvent): MarmotInnerEvent? {
        val current = database.marmotInnerEventDao().getById(inner.id) ?: return null
        if (current.marmotGroupEventId != null || current.deletedAt != null || current.viewedAt != null || !hasPreviewTag(current.tags)) {
            return current
        }
        val strippedTags = stripPreviewTags(current.tags)
        var candidateCreatedAt = current.createdAt.epochSeconds - 1L
        var candidateId = strippedRumorId(current.publicKey, candidateCreatedAt, current.kind, strippedTags, current.content)
        while (candidateId == current.id ||
            database.marmotInnerEventDao().getById(candidateId) != null ||
            database.chatReactionDao().existsByEventId(candidateId.lowercase()) ||
            database.chatAttachmentDao().existsByMessageEventId(candidateId)
        ) {
            candidateCreatedAt -= 1L
            candidateId = strippedRumorId(current.publicKey, candidateCreatedAt, current.kind, strippedTags, current.content)
        }
        val stripped = current.copy(
            id = candidateId,
            createdAt = Instant.fromEpochSeconds(candidateCreatedAt),
            tags = strippedTags,
        )
        database.marmotInnerEventDao().upsert(stripped)
        recordStrippedReplacementIdInTx(SCOPE_MARMOT, current.publicKey, current.id, stripped.id)
        database.chatMessageDao().rekeyMarmotInnerEventId(oldId = current.id, newId = stripped.id)
        database.chatAttachmentDao().rekeyMessageEventId(oldId = current.id, newId = stripped.id.lowercase())
        database.marmotInnerEventDao().deleteUnpublishedById(current.id)
        database.chatMessageDao().deleteLinkPreviewByMarmotInnerEventId(stripped.id)
        cascadeRekeyMarmotDependentsInTx(current.publicKey, current.id, stripped.id)
        return stripped
    }

    private suspend fun cascadeRekeyGiftWrapDependentsInTx(
        userPublicKey: HexKey,
        initialOldId: HexKey,
        initialNewId: HexKey,
    ) {
        val queue = ArrayDeque<Pair<HexKey, HexKey>>()
        val visited = mutableSetOf<HexKey>()
        queue.addLast(initialOldId to initialNewId)
        while (queue.isNotEmpty()) {
            val (oldId, newId) = queue.removeFirst()
            if (!visited.add(oldId.lowercase())) continue
            val normalizedNewId = newId.lowercase()
            database.chatMessageDao().rekeyReplyToEventId(oldId, normalizedNewId)
            database.chatMessageDao().rekeyThreadRootEventId(oldId, normalizedNewId)
            database.chatReactionDao().rekeyTargetEventId(oldId, normalizedNewId)

            val unsealed = database.giftWrapPayloadDao().getUnsealedByPublicKey(userPublicKey)
            for (dep in unsealed) {
                val (rewrittenTags, changed) = rewriteEventReferenceTags(dep.tags, oldId, normalizedNewId)
                if (!changed) continue
                var candidateCreatedAt = dep.createdAt.epochSeconds
                var candidateId = strippedRumorId(dep.publicKey, candidateCreatedAt, dep.kind, rewrittenTags, dep.content)
                while (candidateId == dep.id ||
                    database.giftWrapPayloadDao().getById(candidateId) != null ||
                    database.chatReactionDao().existsByEventId(candidateId.lowercase()) ||
                    database.chatAttachmentDao().existsByMessageEventId(candidateId)
                ) {
                    candidateCreatedAt -= 1L
                    candidateId = strippedRumorId(dep.publicKey, candidateCreatedAt, dep.kind, rewrittenTags, dep.content)
                }
                val rewritten = dep.copy(
                    id = candidateId,
                    createdAt = Instant.fromEpochSeconds(candidateCreatedAt),
                    tags = rewrittenTags,
                )
                database.giftWrapPayloadDao().insert(rewritten)
                recordStrippedReplacementIdInTx(SCOPE_NIP17, dep.publicKey, dep.id, rewritten.id)
                database.chatMessageDao().rekeyGiftWrapPayloadId(oldId = dep.id, newId = rewritten.id)
                database.chatRoomDao().rekeyInitialGiftWrapPayloadId(oldId = dep.id, newId = rewritten.id)
                database.chatMessageDao().rekeyLinkPreviewGiftWrapPayloadId(oldId = dep.id, newId = rewritten.id)
                database.chatReactionDao().rekeyEventId(oldId = dep.id, newId = rewritten.id.lowercase())
                database.chatAttachmentDao().rekeyMessageEventId(oldId = dep.id, newId = rewritten.id.lowercase())
                database.giftWrapPayloadDao().deleteUnsealedById(dep.id)
                queue.addLast(dep.id to rewritten.id)
            }
        }
    }

    private suspend fun cascadeRekeyMarmotDependentsInTx(
        userPublicKey: HexKey,
        initialOldId: HexKey,
        initialNewId: HexKey,
    ) {
        val queue = ArrayDeque<Pair<HexKey, HexKey>>()
        val visited = mutableSetOf<HexKey>()
        queue.addLast(initialOldId to initialNewId)
        while (queue.isNotEmpty()) {
            val (oldId, newId) = queue.removeFirst()
            if (!visited.add(oldId.lowercase())) continue
            val normalizedNewId = newId.lowercase()
            database.chatMessageDao().rekeyReplyToEventId(oldId, normalizedNewId)
            database.chatMessageDao().rekeyThreadRootEventId(oldId, normalizedNewId)
            database.chatReactionDao().rekeyTargetEventId(oldId, normalizedNewId)

            val unprocessed = database.marmotInnerEventDao().getUnprocessedByPublicKey(userPublicKey)
            for (dep in unprocessed) {
                val (rewrittenTags, changed) = rewriteEventReferenceTags(dep.tags, oldId, normalizedNewId)
                if (!changed) continue
                var candidateCreatedAt = dep.createdAt.epochSeconds
                var candidateId = strippedRumorId(dep.publicKey, candidateCreatedAt, dep.kind, rewrittenTags, dep.content)
                while (candidateId == dep.id ||
                    database.marmotInnerEventDao().getById(candidateId) != null ||
                    database.chatReactionDao().existsByEventId(candidateId.lowercase()) ||
                    database.chatAttachmentDao().existsByMessageEventId(candidateId)
                ) {
                    candidateCreatedAt -= 1L
                    candidateId = strippedRumorId(dep.publicKey, candidateCreatedAt, dep.kind, rewrittenTags, dep.content)
                }
                val rewritten = dep.copy(
                    id = candidateId,
                    createdAt = Instant.fromEpochSeconds(candidateCreatedAt),
                    tags = rewrittenTags,
                )
                database.marmotInnerEventDao().upsert(rewritten)
                recordStrippedReplacementIdInTx(SCOPE_MARMOT, dep.publicKey, dep.id, rewritten.id)
                database.chatMessageDao().rekeyMarmotInnerEventId(oldId = dep.id, newId = rewritten.id)
                database.chatMessageDao().rekeyLinkPreviewMarmotInnerEventId(oldId = dep.id, newId = rewritten.id)
                database.chatReactionDao().rekeyEventId(oldId = dep.id, newId = rewritten.id.lowercase())
                database.chatAttachmentDao().rekeyMessageEventId(oldId = dep.id, newId = rewritten.id.lowercase())
                database.marmotInnerEventDao().deleteUnpublishedById(dep.id)
                queue.addLast(dep.id to rewritten.id)
            }
        }
    }

    companion object {
        internal const val SCOPE_NIP17 = "nip17"
        internal const val SCOPE_MARMOT = "marmot"
        internal const val REVOKED_BROADCAST_OWNER = "__giza_revoked_link_preview__"

        private fun rekeyBlobName(scope: String, oldId: HexKey): String =
            "link_preview_rekey:$scope:${oldId.lowercase()}"

        internal fun revokedBroadcastBlobName(nostrEventId: HexKey): String =
            "link_preview_revoked:${nostrEventId.lowercase()}"

        internal fun rewriteEventReferenceTags(
            tags: Array<Array<String>>,
            oldId: HexKey,
            newId: HexKey,
        ): Pair<Array<Array<String>>, Boolean> {
            var changed = false
            val rewritten = Array(tags.size) { index ->
                val tag = tags[index]
                if (tag.size >= 2 && (tag[0] == "e" || tag[0] == "q") && tag[1].equals(oldId, ignoreCase = true)) {
                    changed = true
                    tag.copyOf().apply { this[1] = newId }
                } else {
                    tag
                }
            }
            return rewritten to changed
        }

        internal fun hasPreviewTag(tags: Array<Array<String>>): Boolean =
            tags.any { it.firstOrNull() == LinkPreviews.TAG }

        internal fun stripPreviewTags(tags: Array<Array<String>>): Array<Array<String>> =
            tags.filterNot { it.firstOrNull() == LinkPreviews.TAG }.toTypedArray()

        internal fun strippedRumorId(
            pubKey: HexKey,
            createdAt: Long,
            kind: Kind,
            tags: Array<Array<String>>,
            content: String,
        ): HexKey = EventHasher.hashId(
            pubKey = pubKey,
            createdAt = createdAt,
            kind = kind,
            tags = tags,
            content = content,
        )
    }
}
