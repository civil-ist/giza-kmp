package mobi.giza.compose.managers

import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.features.accountSync.HistoryEvent
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.foundation.appEvents.MarmotMessageEdit
import com.vitorpamplona.marmot.groups.MarmotMessageStore
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent
import com.vitorpamplona.quartz.nip25Reactions.ReactionEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.extensions.parseEventQuietlyOrNull
import mobi.giza.compose.nostr.AgentApprovals
import mobi.giza.compose.nostr.AgentNotices
import mobi.giza.compose.nostr.ChatReactions
import mobi.giza.compose.nostr.ChatReplies
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.media.AttachmentRecords
import mobi.giza.compose.security.DatabaseStateRollbackException

/**
 * Thrown from `beforeHistoryImport` when a room cannot safely accept history yet,
 * instructing `MarmotDeviceGroupManager` to keep the delivery for a later pass.
 */
class HistoryImportDeferredException(message: String) : IllegalStateException(message)

/**
 * Strict allowlist governing which canonical chat events may cross device-group
 * history export and import boundaries.
 *
 * Everything outside this allowlist — including ChillDKG recovery transcripts,
 * FROST signing/refresh/repair traffic, Stored Secrets, NIP-46 bunker, Group DM
 * threshold ECDH, admin governance envelopes, confederation rituals/statements,
 * in-group direct messages, `kind:1210` system rows, MLS state, and secrets —
 * is structurally excluded on both export and import.
 */
object DeviceGroupHistoryPolicy {
    val ALLOWLISTED_KINDS: List<Int> = listOf(
        ChatEvent.KIND,
        ReactionEvent.KIND,
        DeletionRequestEvent.KIND,
        MarmotAppEvent.KIND_EDIT,
    )

    /** Reject imported history timestamps further in the future than 15 minutes so `since` cursors cannot be poisoned. */
    const val MAX_FUTURE_CLOCK_SKEW_SECONDS: Long = 15 * 60L

    private val ALLOWLISTED_KIND_SET: Set<Int> = ALLOWLISTED_KINDS.toSet()

    fun isAllowlistedKind(kind: Int): Boolean = kind in ALLOWLISTED_KIND_SET

    fun isHex64(value: String): Boolean =
        value.length == 64 && value.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' }

    fun toUnsignedEvent(row: MarmotInnerEvent): Event = Event(
        id = row.id.lowercase(),
        pubKey = row.publicKey.lowercase(),
        createdAt = row.createdAt.epochSeconds,
        kind = row.kind,
        tags = row.tags,
        content = row.content,
        sig = "",
    )

    fun isExportableEventContent(kind: Int, tags: Array<Array<String>>, content: String): Boolean {
        if (!isAllowlistedKind(kind)) return false
        return when (kind) {
            ChatEvent.KIND -> {
                val hasAgentControlTag = tags.any { tag ->
                    val name = tag.firstOrNull()
                    name == "giza-approval" || name == "giza-approval-reply" || name == "giza-notice"
                }
                !hasAgentControlTag &&
                    AgentApprovals.extractApprovalRequest(tags, content) == null &&
                    AgentApprovals.extractApprovalReply(tags, content) == null &&
                    AgentNotices.extractNoticeMessageType(tags) == null
            }
            MarmotAppEvent.KIND_EDIT -> {
                val probe = MarmotAppEvent.build(
                    pubKey = "0".repeat(64),
                    kind = kind,
                    content = content,
                    createdAt = 0L,
                    tags = tags,
                )
                val parsed = MarmotMessageEdit.fromAppEvent(probe) ?: return false
                isHex64(parsed.targetId)
            }
            ReactionEvent.KIND -> {
                ChatReactions.extractTargetEventId(tags) != null &&
                    ChatReactions.normalizeContentOrNull(content) != null
            }
            DeletionRequestEvent.KIND -> ChatReactions.extractDeletedEventIds(tags).isNotEmpty()
            else -> false
        }
    }

    fun effectiveExpirySeconds(
        tags: Array<Array<String>>,
        createdAtSeconds: Long,
        chatMessageExpiresAtSeconds: Long? = null,
        recordedExpirySeconds: Long? = null,
    ): Long? {
        val tagExpiry = DisappearingMessages.expirationOf(tags, createdAtSeconds)
        return listOfNotNull(tagExpiry, chatMessageExpiresAtSeconds, recordedExpirySeconds).minOrNull()
    }

    fun isExportableInnerEvent(
        row: MarmotInnerEvent,
        linkedChatMessage: ChatMessage?,
        recordedEpoch: Long?,
        nowSeconds: Long,
        recordedExpirySeconds: Long?,
    ): Boolean {
        if (row.deletedAt != null) return false
        if (row.directMessageRecipientPublicKey != null) return false
        if (!isHex64(row.id) || !isHex64(row.publicKey)) return false
        // Exclude unsent local drafts and partially-imported rows whose epoch commit has not finished.
        if (row.marmotGroupEventId == null && recordedEpoch == null) return false
        if (!isExportableEventContent(row.kind, row.tags, row.content)) return false
        if (row.kind == ChatEvent.KIND && linkedChatMessage != null) {
            if (linkedChatMessage.deletedAt != null || linkedChatMessage.messageType != ChatMessage.TYPE_MESSAGE) {
                return false
            }
        }
        val effectiveExpiry = effectiveExpirySeconds(
            tags = row.tags,
            createdAtSeconds = row.createdAt.epochSeconds,
            chatMessageExpiresAtSeconds = linkedChatMessage?.expiresAt?.epochSeconds,
            recordedExpirySeconds = recordedExpirySeconds,
        )
        if (effectiveExpiry != null && effectiveExpiry <= nowSeconds) return false
        return true
    }

    data class ValidatedImportEvent(
        val eventId: HexKey,
        val pubKey: HexKey,
        val event: Event,
        val expiresAt: Instant?,
    )

    fun validateForImport(event: Event, nowSeconds: Long): ValidatedImportEvent? {
        if (!isAllowlistedKind(event.kind)) return null
        if (!isHex64(event.id) || !isHex64(event.pubKey)) return null
        if (event.createdAt > nowSeconds + MAX_FUTURE_CLOCK_SKEW_SECONDS) return null
        val normalizedId = event.id.lowercase()
        val normalizedPubKey = event.pubKey.lowercase()
        val computedId = EventHasher.hashId(
            pubKey = normalizedPubKey,
            createdAt = event.createdAt,
            kind = event.kind,
            tags = event.tags,
            content = event.content,
        )
        if (!computedId.equals(normalizedId, ignoreCase = true)) return null
        if (!isExportableEventContent(event.kind, event.tags, event.content)) return null
        val expirySecs = DisappearingMessages.expirationOf(event.tags, event.createdAt)
        if (expirySecs != null && expirySecs <= nowSeconds) return null
        return ValidatedImportEvent(
            eventId = normalizedId,
            pubKey = normalizedPubKey,
            event = Event(
                id = normalizedId,
                pubKey = normalizedPubKey,
                createdAt = event.createdAt,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                sig = "",
            ),
            expiresAt = expirySecs?.let { Instant.fromEpochSeconds(it) },
        )
    }
}

/**
 * Owner-scoped [MarmotMessageStore] bridging Giza's canonical Room chat tables and
 * encrypted `DeviceGroupStores` history metadata into `MarmotDeviceGroupManager`.
 */
class GizaHistoryMessageStore(
    private val database: GizaDatabase,
    ownerPublicKey: HexKey,
    private val stores: DeviceGroupStores,
    private val clock: () -> Long = { Clock.System.now().epochSeconds },
) : MarmotMessageStore {
    private val owner = ownerPublicKey.lowercase()

    private suspend fun ownedRoomId(nostrGroupId: String): String? {
        val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(nostrGroupId)
        val room = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom ?: return null
        if (!room.userPublicKey.equals(owner, ignoreCase = true) || room.deletedAt != null) return null
        return chatRoomId
    }

    private suspend fun loadLinkedChatMessages(
        chatRoomId: String,
        innerEvents: List<MarmotInnerEvent>,
    ): Map<String, ChatMessage> {
        val chatEventIds = innerEvents
            .asSequence()
            .filter { it.kind == ChatEvent.KIND }
            .map { it.id }
            .distinct()
            .toList()
        if (chatEventIds.isEmpty()) return emptyMap()
        val result = HashMap<String, ChatMessage>(chatEventIds.size)
        for (chunk in chatEventIds.chunked(SQLITE_BIND_CHUNK)) {
            database.chatMessageDao().getByRoomAndMarmotInnerEventIds(chatRoomId, chunk).forEach { msg ->
                msg.marmotInnerEventId?.lowercase()?.let { id -> result[id] = msg }
            }
        }
        return result
    }

    override suspend fun appendMessage(nostrGroupId: String, innerEventJson: String) {
        // Canonical Room persistence happens atomically inside `beforeHistoryImport` so
        // DB write failures keep deliveries for retry and imported lines are always read on disk.
        val parsed = parseEventQuietlyOrNull(innerEventJson) ?: return
        if (!DeviceGroupHistoryPolicy.isAllowlistedKind(parsed.kind)) return
    }

    override suspend fun loadMessages(nostrGroupId: String): List<String> {
        val chatRoomId = ownedRoomId(nostrGroupId) ?: return emptyList()
        val nowSeconds = clock()
        val meta = stores.loadHistoryGroupMeta(nostrGroupId)
        val rows = database.marmotInnerEventDao()
            .getExportableByChatRoomAndKinds(chatRoomId, DeviceGroupHistoryPolicy.ALLOWLISTED_KINDS)
        if (rows.isEmpty()) return emptyList()
        val linkedMessages = loadLinkedChatMessages(chatRoomId, rows)
        val tombstonedTargets = HashMap<String, Boolean>()
        return rows.mapNotNull { row ->
            val id = row.id.lowercase()
            val linked = linkedMessages[id]
            val ok = DeviceGroupHistoryPolicy.isExportableInnerEvent(
                row = row,
                linkedChatMessage = linked,
                recordedEpoch = meta.epochs[id],
                nowSeconds = nowSeconds,
                recordedExpirySeconds = meta.expiries[id],
            )
            if (!ok) return@mapNotNull null
            if (row.kind == MarmotAppEvent.KIND_EDIT || row.kind == ReactionEvent.KIND) {
                val depTargetId = when (row.kind) {
                    MarmotAppEvent.KIND_EDIT -> MarmotMessageEdit.fromAppEvent(
                        MarmotAppEvent.fromEvent(DeviceGroupHistoryPolicy.toUnsignedEvent(row)),
                    )?.targetId?.lowercase()
                    ReactionEvent.KIND -> ChatReactions.extractTargetEventId(row.tags)?.lowercase()
                    else -> null
                }
                if (depTargetId != null) {
                    val targetTombstoned = tombstonedTargets.getOrPut(depTargetId) {
                        linkedMessages[depTargetId]?.deletedAt != null ||
                            database.marmotInnerEventDao().getById(depTargetId)
                                ?.let { it.chatRoomId == chatRoomId && it.deletedAt != null } == true
                    }
                    if (targetTombstoned) return@mapNotNull null
                }
            }
            MarmotAppEvent.fromEvent(DeviceGroupHistoryPolicy.toUnsignedEvent(row)).toJson()
        }
    }

    override suspend fun newestMessageCreatedAt(nostrGroupId: String): Long? {
        val chatRoomId = ownedRoomId(nostrGroupId) ?: return null
        return database.marmotInnerEventDao()
            .newestCreatedAtByChatRoomAndKinds(chatRoomId, DeviceGroupHistoryPolicy.ALLOWLISTED_KINDS)
            ?.epochSeconds
    }

    override suspend fun delete(nostrGroupId: String) {
        // Only clear device-group history metadata; never wipe Giza's ChatRoom/ChatMessage tables.
        runCatching { stores.deleteHistoryGroupMeta(nostrGroupId) }
            .onFailure { err ->
                if (err is CancellationException ||
                    err is mobi.giza.compose.security.DatabaseStateRollbackException
                ) {
                    throw err
                }
                logger.w("Failed to clear history metadata for ${nostrGroupId.take(8)}…: ${err.message}")
            }
    }

    override suspend fun recordEpoch(nostrGroupId: String, innerEventId: String, epoch: Long) {
        val chatRoomId = ownedRoomId(nostrGroupId) ?: return
        val normalizedId = innerEventId.lowercase()
        val row = database.marmotInnerEventDao().getById(normalizedId) ?: return
        if (row.chatRoomId != chatRoomId || !DeviceGroupHistoryPolicy.isAllowlistedKind(row.kind)) return
        stores.recordHistoryEventMeta(nostrGroupId = nostrGroupId, eventId = normalizedId, epoch = epoch)
    }

    override suspend fun loadEpochs(nostrGroupId: String): Map<String, Long> {
        val chatRoomId = ownedRoomId(nostrGroupId) ?: return emptyMap()
        val meta = stores.loadHistoryGroupMeta(nostrGroupId)
        val result = LinkedHashMap<String, Long>(meta.epochs)
        val nowSeconds = clock()
        val rows = database.marmotInnerEventDao()
            .getExportableByChatRoomAndKinds(chatRoomId, DeviceGroupHistoryPolicy.ALLOWLISTED_KINDS)
        if (rows.isNotEmpty()) {
            val linkedMessages = loadLinkedChatMessages(chatRoomId, rows)
            for (row in rows) {
                val id = row.id.lowercase()
                if (id in result) continue
                // Only live pre-upgrade rows (`marmotGroupEventId != null`) fall back to epoch 0L.
                // Partially-imported rows (`marmotGroupEventId == null`) remain absent until `recordEpoch`
                // finishes so a restart retries `importKeptHistory` cleanly.
                if (row.marmotGroupEventId == null) continue
                if (
                    DeviceGroupHistoryPolicy.isExportableInnerEvent(
                        row = row,
                        linkedChatMessage = linkedMessages[id],
                        recordedEpoch = 0L,
                        nowSeconds = nowSeconds,
                        recordedExpirySeconds = meta.expiries[id],
                    )
                ) {
                    result[id] = 0L
                }
            }
        }
        return result
    }

    override suspend fun recordExpiry(nostrGroupId: String, innerEventId: String, expiresAt: Long) {
        val chatRoomId = ownedRoomId(nostrGroupId) ?: return
        val normalizedId = innerEventId.lowercase()
        val row = database.marmotInnerEventDao().getById(normalizedId) ?: return
        if (row.chatRoomId != chatRoomId || !DeviceGroupHistoryPolicy.isAllowlistedKind(row.kind)) return
        val expiryInstant = Instant.fromEpochSeconds(expiresAt)
        database.withWriteTransaction {
            val existingMsg = database.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatRoomId, normalizedId)
            if (existingMsg != null && (existingMsg.expiresAt == null || existingMsg.expiresAt > expiryInstant)) {
                database.chatMessageDao().upsert(existingMsg.copy(expiresAt = expiryInstant))
            }
            database.chatAttachmentDao().getByMessage(normalizedId)
                .filter { it.chatRoomId == chatRoomId }
                .forEach { attachment ->
                    val currentMsgExp = attachment.messageExpiresAt
                    if (currentMsgExp == null || currentMsgExp > expiryInstant) {
                        val nextSeedingEnds = attachment.seedingEndsAt?.let { minOf(it, expiryInstant) }
                        database.chatAttachmentDao().setMessageExpiry(
                            messageEventId = attachment.messageEventId,
                            position = attachment.position,
                            messageExpiresAt = expiryInstant,
                            seedingEndsAt = nextSeedingEnds,
                        )
                    }
                }
            stores.recordHistoryEventMetaInTx(
                nostrGroupId = nostrGroupId,
                eventId = normalizedId,
                expiresAt = expiresAt,
            )
        }
    }

    override suspend fun loadExpiries(nostrGroupId: String): Map<String, Long> {
        val chatRoomId = ownedRoomId(nostrGroupId) ?: return emptyMap()
        val meta = stores.loadHistoryGroupMeta(nostrGroupId)
        val result = LinkedHashMap<String, Long>(meta.expiries)
        val rows = database.marmotInnerEventDao()
            .getExportableByChatRoomAndKinds(chatRoomId, DeviceGroupHistoryPolicy.ALLOWLISTED_KINDS)
        if (rows.isNotEmpty()) {
            val linkedMessages = loadLinkedChatMessages(chatRoomId, rows)
            for (row in rows) {
                val id = row.id.lowercase()
                val expiry = DeviceGroupHistoryPolicy.effectiveExpirySeconds(
                    tags = row.tags,
                    createdAtSeconds = row.createdAt.epochSeconds,
                    chatMessageExpiresAtSeconds = linkedMessages[id]?.expiresAt?.epochSeconds,
                    recordedExpirySeconds = result[id],
                )
                if (expiry != null) {
                    result[id] = expiry
                }
            }
        }
        return result
    }

    override suspend fun removeMessages(nostrGroupId: String, eventIds: Set<String>) {
        if (eventIds.isEmpty()) return
        val normalizedIds = eventIds.mapTo(HashSet()) { it.lowercase() }
        val chatRoomId = ownedRoomId(nostrGroupId)
        if (chatRoomId == null) {
            stores.removeHistoryEventMeta(nostrGroupId, normalizedIds)
            return
        }
        val now = Instant.fromEpochSeconds(clock())
        database.withMonotonicStateAdvance(
            requireVerifiedScrubBeforeFinalize = true,
            allowDeferredScrubInOuterTx = true,
        ) {
            val editTargetsToReconcile = linkedSetOf<String>()
            val tombstonedMessageTargets = hashSetOf<String>()
            val metaIdsToRemove = LinkedHashSet<String>(normalizedIds)
            val tombstonedIds = HashSet<String>(normalizedIds)

            suspend fun tombstoneInnerRow(inner: MarmotInnerEvent) {
                val id = inner.id.lowercase()
                inner.marmotGroupEventId?.let { groupEventId ->
                    database.marmotInnerEventDao().blankGroupEventPayload(groupEventId)
                    database.marmotInnerEventDao().blankNostrEventPayload(groupEventId)
                }
                database.marmotInnerEventDao().upsert(
                    inner.copy(
                        tags = emptyArray(),
                        content = "",
                        updatedAt = now,
                        deletedAt = now,
                        viewedAt = inner.viewedAt ?: now,
                    ),
                )
                database.disappearingDao().deleteChatReactionByEventId(id)
                database.disappearingDao().deleteChatReactionsForTarget(id)
                database.chatAttachmentDao().getByMessage(id)
                    .filter { it.chatRoomId == chatRoomId }
                    .forEach { attachment ->
                        database.chatAttachmentDao().setMessageExpiry(
                            messageEventId = attachment.messageEventId,
                            position = attachment.position,
                            messageExpiresAt = now,
                            seedingEndsAt = now,
                        )
                    }
                metaIdsToRemove += id
                tombstonedIds += id
            }

            for (id in normalizedIds) {
                val inner = database.marmotInnerEventDao().getById(id)
                if (inner != null && inner.chatRoomId == chatRoomId) {
                    if (inner.kind == MarmotAppEvent.KIND_EDIT && inner.deletedAt == null) {
                        val parsedEdit = MarmotMessageEdit.fromAppEvent(
                            MarmotAppEvent.fromEvent(DeviceGroupHistoryPolicy.toUnsignedEvent(inner)),
                        )
                        if (parsedEdit != null) {
                            editTargetsToReconcile += parsedEdit.targetId.lowercase()
                        }
                    } else if (inner.kind == DeletionRequestEvent.KIND) {
                        val deletedIds = ChatReactions.extractDeletedEventIds(inner.tags)
                        val delAuthor = inner.publicKey.lowercase()
                        for (targetId in deletedIds) {
                            stores.recordHistoryRetractionInTx(nostrGroupId, targetId, delAuthor)
                            val targetInner = database.marmotInnerEventDao().getById(targetId)
                            if (
                                targetInner != null &&
                                targetInner.chatRoomId == chatRoomId &&
                                targetInner.publicKey.equals(delAuthor, ignoreCase = true) &&
                                (targetInner.kind == ReactionEvent.KIND || targetInner.kind == MarmotAppEvent.KIND_EDIT)
                            ) {
                                if (targetInner.kind == MarmotAppEvent.KIND_EDIT && targetInner.deletedAt == null) {
                                    val parsedTargetEdit = MarmotMessageEdit.fromAppEvent(
                                        MarmotAppEvent.fromEvent(DeviceGroupHistoryPolicy.toUnsignedEvent(targetInner)),
                                    )
                                    if (parsedTargetEdit != null) {
                                        editTargetsToReconcile += parsedTargetEdit.targetId.lowercase()
                                    }
                                }
                                if (targetInner.deletedAt == null) {
                                    tombstoneInnerRow(targetInner)
                                }
                            }
                        }
                    }
                    tombstoneInnerRow(inner)
                } else {
                    database.disappearingDao().deleteChatReactionByEventId(id)
                    database.disappearingDao().deleteChatReactionsForTarget(id)
                    database.chatAttachmentDao().getByMessage(id)
                        .filter { it.chatRoomId == chatRoomId }
                        .forEach { attachment ->
                            database.chatAttachmentDao().setMessageExpiry(
                                messageEventId = attachment.messageEventId,
                                position = attachment.position,
                                messageExpiresAt = now,
                                seedingEndsAt = now,
                            )
                        }
                }
                val msg = database.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatRoomId, id)
                if ((inner != null && inner.chatRoomId == chatRoomId && inner.kind == ChatEvent.KIND) || msg != null) {
                    tombstonedMessageTargets += id
                }
                if (msg != null) {
                    database.chatMessageDao().deleteLinkPreviewByMarmotInnerEventId(id)
                    database.chatMessageDao().upsert(
                        msg.copy(
                            content = "",
                            updatedAt = now,
                            deletedAt = now,
                            expiresAt = msg.expiresAt ?: now,
                        ),
                    )
                }
            }
            if (tombstonedMessageTargets.isNotEmpty()) {
                val dependentCandidates = database.marmotInnerEventDao().getByChatRoomAndKinds(
                    chatRoomId,
                    listOf(MarmotAppEvent.KIND_EDIT, ReactionEvent.KIND),
                )
                for (dep in dependentCandidates) {
                    if (dep.deletedAt != null) continue
                    val depTargetId = when (dep.kind) {
                        MarmotAppEvent.KIND_EDIT -> MarmotMessageEdit.fromAppEvent(
                            MarmotAppEvent.fromEvent(DeviceGroupHistoryPolicy.toUnsignedEvent(dep)),
                        )?.targetId?.lowercase()
                        ReactionEvent.KIND -> ChatReactions.extractTargetEventId(dep.tags)?.lowercase()
                        else -> null
                    }
                    if (depTargetId != null && depTargetId in tombstonedMessageTargets) {
                        tombstoneInnerRow(dep)
                    }
                }
            }
            stores.removeHistoryEventMetaInTx(nostrGroupId, metaIdsToRemove)
            for (targetId in editTargetsToReconcile) {
                if (targetId !in tombstonedIds) {
                    MarmotHistoryImporter.reconcileEditsForTarget(
                        database = database,
                        chatRoomId = chatRoomId,
                        targetEventId = targetId,
                        nostrGroupId = nostrGroupId,
                        stores = stores,
                    )
                }
            }
        }
    }

    companion object {
        private val logger = Logger.withTag("GizaHistoryMessageStore")
        private const val SQLITE_BIND_CHUNK = 500
    }
}

/**
 * Atomic, idempotent Room importer for canonical history bundles delivered via
 * `MarmotDeviceGroupManager.beforeHistoryImport`.
 *
 * Guarantees:
 * - Marks every imported `MarmotInnerEvent` and `ChatMessage` with non-null `viewedAt`
 *   in the same SQLite write transaction so process death cannot resurrect unread badges,
 *   post notifications, or re-broadcast own messages through `NotaryViewModel`.
 * - Preserves original order, timestamps, thread/reply/quote/mention tags, reactions,
 *   author-matched retractions, and newer author-matched `kind:1009` edits.
 * - Never fabricates membership, admin authority, system rows, deleted content, or FROST state.
 */
object MarmotHistoryImporter {
    private val logger = Logger.withTag("MarmotHistoryImporter")

    data class BatchOutcome(
        val importedMessages: Int = 0,
        val appliedEdits: Int = 0,
        val importedReactions: Int = 0,
        val appliedDeletions: Int = 0,
        val skippedDisallowedOrInvalid: Int = 0,
    )

    suspend fun importBatch(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
        nostrGroupId: HexKey,
        events: List<Event>,
        importedAt: Instant = Clock.System.now(),
        retentionSeconds: Long? = null,
    ): BatchOutcome = importHistoryEventsBatch(
        database = database,
        ownerPublicKey = ownerPublicKey,
        nostrGroupId = nostrGroupId,
        historyEvents = events.map { HistoryEvent(event = it, epoch = 0L, retention = null) },
        importedAt = importedAt,
        retentionSeconds = retentionSeconds,
    )

    suspend fun importHistoryEventsBatch(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
        nostrGroupId: HexKey,
        historyEvents: List<HistoryEvent>,
        importedAt: Instant = Clock.System.now(),
        retentionSeconds: Long? = null,
        deviceStores: DeviceGroupStores? = null,
    ): BatchOutcome {
        if (historyEvents.isEmpty()) return BatchOutcome()
        val ownerLower = ownerPublicKey.lowercase()
        val nowSeconds = importedAt.epochSeconds
        val resolvedStores = (deviceStores ?: database.marmotEngine.deviceStores)?.takeIf {
            it.ownerPublicKey.equals(ownerLower, ignoreCase = true)
        }
        val groupRetentionSecs = (
            retentionSeconds ?: database.marmotEngine.groupManager.getGroup(nostrGroupId)?.retentionSeconds()
            )?.takeIf { it > 0L }
        return database.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(nostrGroupId)
                val room = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom
                if (room == null || !room.userPublicKey.equals(ownerLower, ignoreCase = true) || room.deletedAt != null) {
                    throw HistoryImportDeferredException(
                        "Cannot import history for ${nostrGroupId.take(8)}… before owned ChatRoom exists",
                    )
                }

                var importedMessages = 0
                var appliedEdits = 0
                var importedReactions = 0
                var appliedDeletions = 0
                var skipped = 0
                val editTargetsToReconcile = linkedSetOf<String>()

                for (historyEvent in historyEvents) {
                    val rawEvent = historyEvent.event
                    val validated = DeviceGroupHistoryPolicy.validateForImport(rawEvent, nowSeconds)
                    if (validated == null) {
                        skipped++
                        continue
                    }
                    val retentionExpirySecs = when (val wireRetention = historyEvent.retention) {
                        // Explicit 0L on wire marks a confirmed non-expiring item: do not inherit
                        // destination room disappearing retention.
                        0L -> null
                        null -> groupRetentionSecs?.let { secs ->
                            val sum = validated.event.createdAt + secs
                            if (sum > validated.event.createdAt) sum else Long.MAX_VALUE
                        }
                        else -> if (wireRetention > 0L) {
                            val sum = validated.event.createdAt + wireRetention
                            if (sum > validated.event.createdAt) sum else Long.MAX_VALUE
                        } else {
                            null
                        }
                    }
                    val effectiveExpirySecs = listOfNotNull(
                        validated.expiresAt?.epochSeconds,
                        retentionExpirySecs,
                    ).minOrNull()
                    if (effectiveExpirySecs != null && effectiveExpirySecs <= nowSeconds) {
                        skipped++
                        continue
                    }
                    val effectiveExpiresAt = effectiveExpirySecs?.let { Instant.fromEpochSeconds(it) }
                    val existingInner = database.marmotInnerEventDao().getById(validated.eventId)
                    if (existingInner != null && existingInner.chatRoomId != chatRoomId) {
                        logger.w("Skipping cross-room history event ${validated.eventId.take(8)}… for ${chatRoomId.take(8)}…")
                        skipped++
                        continue
                    }
                    if (existingInner != null && existingInner.deletedAt != null) {
                        skipped++
                        continue
                    }

                    val event = validated.event
                    val createdAt = Instant.fromEpochSeconds(event.createdAt)
                    if (
                        (event.kind == ReactionEvent.KIND || event.kind == MarmotAppEvent.KIND_EDIT) &&
                        resolvedStores?.isHistoryRetracted(nostrGroupId, validated.eventId, validated.pubKey) == true
                    ) {
                        skipped++
                        continue
                    }
                    val dependentTargetId = when (event.kind) {
                        MarmotAppEvent.KIND_EDIT -> MarmotMessageEdit.fromAppEvent(MarmotAppEvent.fromEvent(event))?.targetId?.lowercase()
                        ReactionEvent.KIND -> ChatReactions.extractTargetEventId(event.tags)?.lowercase()
                        else -> null
                    }
                    if (dependentTargetId != null) {
                        val targetInner = database.marmotInnerEventDao().getById(dependentTargetId)
                        val targetMsg = database.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatRoomId, dependentTargetId)
                        if (
                            (targetInner != null && targetInner.chatRoomId == chatRoomId && targetInner.deletedAt != null) ||
                            (targetMsg != null && targetMsg.deletedAt != null)
                        ) {
                            skipped++
                            continue
                        }
                    }
                    if (existingInner == null) {
                        database.marmotInnerEventDao().upsert(
                            MarmotInnerEvent(
                                id = validated.eventId,
                                publicKey = validated.pubKey,
                                chatRoomId = chatRoomId,
                                kind = event.kind,
                                tags = event.tags,
                                content = event.content,
                                marmotGroupEventId = null,
                                directMessageRecipientPublicKey = null,
                                createdAt = createdAt,
                                updatedAt = createdAt,
                                savedAt = importedAt,
                                viewedAt = importedAt,
                            ),
                        )
                    }

                    when (event.kind) {
                        ChatEvent.KIND -> {
                            val existingMessage = database.chatMessageDao()
                                .getChatMessageByRoomAndMarmotInnerEventId(chatRoomId, validated.eventId)
                            if (existingMessage == null) {
                                val threadRoot = ChatThreads.extractThreadRootEventId(event.tags)
                                    ?.takeUnless { it.equals(validated.eventId, ignoreCase = true) }
                                val replyTo = ChatReplies.extractReplyTargetEventId(event.tags, allowUnmarked = false)
                                    ?.takeUnless { it.equals(validated.eventId, ignoreCase = true) }
                                database.chatMessageDao().upsert(
                                    ChatMessage(
                                        senderPublicKey = validated.pubKey,
                                        isUserMessage = validated.pubKey.equals(ownerLower, ignoreCase = true),
                                        giftWrapPayloadId = null,
                                        marmotGroupEventId = null,
                                        marmotInnerEventId = validated.eventId,
                                        chatRoomId = chatRoomId,
                                        replyToEventId = replyTo,
                                        threadRootEventId = threadRoot,
                                        content = event.content,
                                        messageType = ChatMessage.TYPE_MESSAGE,
                                        expiresAt = effectiveExpiresAt,
                                        createdAt = createdAt,
                                        updatedAt = createdAt,
                                        savedAt = importedAt,
                                        viewedAt = importedAt,
                                    ),
                                )
                                runCatching {
                                    AttachmentRecords.fromGroupMessage(
                                        messageEventId = validated.eventId,
                                        chatRoomId = chatRoomId,
                                        tags = event.tags,
                                        epoch = null,
                                        sentAt = createdAt,
                                        messageExpiresAt = effectiveExpiresAt,
                                    )
                                }.onSuccess { attachments ->
                                    attachments.forEach { database.chatAttachmentDao().insertIfAbsent(it) }
                                }.onFailure { err ->
                                    if (err is CancellationException || err is DatabaseStateRollbackException) throw err
                                    logger.w("Skipping invalid historical attachment on ${validated.eventId.take(8)}…: ${err.message}", err)
                                }
                                importedMessages++
                            }
                            editTargetsToReconcile += validated.eventId
                        }

                        MarmotAppEvent.KIND_EDIT -> {
                            val parsedEdit = MarmotMessageEdit.fromAppEvent(MarmotAppEvent.fromEvent(event))
                            if (parsedEdit != null) {
                                editTargetsToReconcile += parsedEdit.targetId.lowercase()
                            }
                        }

                        ReactionEvent.KIND -> {
                            val added = ChatReactionManager.recordInboundReaction(
                                database = database,
                                chatRoomId = chatRoomId,
                                eventId = validated.eventId,
                                reactorPublicKey = validated.pubKey,
                                tags = event.tags,
                                content = event.content,
                                createdAt = createdAt,
                                expiresAt = effectiveExpiresAt,
                            )
                            if (added) importedReactions++
                        }

                        DeletionRequestEvent.KIND -> {
                            val deletedReactions = ChatReactionManager.applyInboundDeletion(
                                database = database,
                                chatRoomId = chatRoomId,
                                senderPublicKey = validated.pubKey,
                                tags = event.tags,
                            )
                            if (deletedReactions > 0) appliedDeletions += deletedReactions
                            val deletedIds = ChatReactions.extractDeletedEventIds(event.tags)
                            if (deletedIds.isNotEmpty()) {
                                val storedEdits = database.marmotInnerEventDao()
                                    .getByChatRoomAndKinds(chatRoomId, listOf(MarmotAppEvent.KIND_EDIT))
                                for (editRow in storedEdits) {
                                    if (editRow.id.lowercase() !in deletedIds) continue
                                    if (!editRow.publicKey.equals(validated.pubKey, ignoreCase = true)) continue
                                    val parsedEdit = MarmotMessageEdit.fromAppEvent(
                                        MarmotAppEvent.fromEvent(DeviceGroupHistoryPolicy.toUnsignedEvent(editRow)),
                                    ) ?: continue
                                    editTargetsToReconcile += parsedEdit.targetId.lowercase()
                                }
                            }
                        }
                    }
                }

                for (targetId in editTargetsToReconcile) {
                    if (reconcileEditsForTarget(database, chatRoomId, targetId, nostrGroupId, resolvedStores)) {
                        appliedEdits++
                    }
                }

                BatchOutcome(
                    importedMessages = importedMessages,
                    appliedEdits = appliedEdits,
                    importedReactions = importedReactions,
                    appliedDeletions = appliedDeletions,
                    skippedDisallowedOrInvalid = skipped,
                )
            }
        }
    }

    internal suspend fun reconcileEditsForTarget(
        database: GizaDatabase,
        chatRoomId: String,
        targetEventId: HexKey,
        nostrGroupId: String? = null,
        stores: DeviceGroupStores? = null,
    ): Boolean {
        val targetMessage = database.chatMessageDao()
            .getChatMessageByRoomAndMarmotInnerEventId(chatRoomId, targetEventId)
            ?: return false
        if (targetMessage.deletedAt != null || targetMessage.messageType != ChatMessage.TYPE_MESSAGE) return false
        val originalInner = database.marmotInnerEventDao().getById(targetEventId) ?: return false
        if (originalInner.chatRoomId != chatRoomId || originalInner.kind != ChatEvent.KIND) return false

        val storedEdits = database.marmotInnerEventDao()
            .getByChatRoomAndKinds(chatRoomId, listOf(MarmotAppEvent.KIND_EDIT))
            .filter { editRow ->
                editRow.deletedAt == null &&
                    editRow.publicKey.equals(targetMessage.senderPublicKey, ignoreCase = true)
            }

        val retractedByAuthor = database.marmotInnerEventDao()
            .getByChatRoomAndKinds(chatRoomId, listOf(DeletionRequestEvent.KIND))
            .filter { del ->
                del.deletedAt == null &&
                    del.publicKey.equals(targetMessage.senderPublicKey, ignoreCase = true)
            }
            .flatMapTo(HashSet()) { del -> ChatReactions.extractDeletedEventIds(del.tags) }
        if (nostrGroupId != null && stores != null) {
            retractedByAuthor += stores.loadHistoryRetractedTargetsForAuthor(
                nostrGroupId = nostrGroupId,
                authorPubKey = targetMessage.senderPublicKey,
            )
        }

        val activeEdits = storedEdits.mapNotNull { row ->
            if (row.id.lowercase() in retractedByAuthor) return@mapNotNull null
            val parsed = MarmotMessageEdit.fromAppEvent(
                MarmotAppEvent.fromEvent(DeviceGroupHistoryPolicy.toUnsignedEvent(row)),
            ) ?: return@mapNotNull null
            if (!parsed.targetId.equals(targetEventId, ignoreCase = true)) return@mapNotNull null
            row to parsed
        }

        val winning = activeEdits.maxWithOrNull(
            compareBy<Pair<MarmotInnerEvent, MarmotMessageEdit>>(
                { it.first.createdAt.epochSeconds },
                { it.first.id.lowercase() },
            ),
        )
        val desiredContent = winning?.second?.replacement ?: originalInner.content
        val desiredUpdatedAt = winning?.first?.createdAt ?: targetMessage.createdAt
        if (targetMessage.content == desiredContent && targetMessage.updatedAt == desiredUpdatedAt) {
            return false
        }
        database.chatMessageDao().upsert(
            targetMessage.copy(
                content = desiredContent,
                updatedAt = desiredUpdatedAt,
            ),
        )
        return true
    }
}
