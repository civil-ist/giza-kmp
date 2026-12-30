package mobi.giza.compose.managers

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.appComponents.DeviceEntryV1
import com.vitorpamplona.marmot.appComponents.DeviceRosterV1
import com.vitorpamplona.marmot.appComponents.DeviceStatusV1
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.types.DkgRitualStage

/**
 * D1-A Remote FROST Signing Approval over the encrypted Device Group (`frost-remote-sign-v1`).
 *
 * Security model:
 * - Secret shares and signing nonces NEVER leave the Custody Anchor.
 * - A linked thin device sends an authenticated `frost-remote-sign-v1` intent over the MLS
 *   Device Group, bound to exact `(sessionId, chatRoomId, dkgSessionId, orderedItemEventIds)`
 *   via a domain-separated SHA-256 digest (`itemEventIdsDigest`), a random `requestId`, and an
 *   explicit `expiresAt` timestamp.
 * - The Custody Anchor verifies:
 *   1. Sender is a currently `ACTIVE`, made, non-removing sibling slot in the committed `DeviceRosterV1`
 *      with a live tagged MLS leaf.
 *   2. Exact match against the local `FrostSigningSession` (`sessionId`, `chatRoomId`, `dkgSessionId`,
 *      `userPublicKey`) and ordered `FrostSigningItem` event-ID digest (never blind-signs).
 *   3. Never overrides a prior approve/decline decision (`FrostSigningManager.isAwaitingApproval`).
 *   4. Strict expiry bounds and durable replay deduplication (`processedRequestIds`).
 *   5. Explicit local policy gating:
 *      - **Default (fail-closed):** Sibling slots are NOT auto-approved. Validated intents are
 *        queued for explicit local confirmation on the Anchor (`AWAITING_ANCHOR_CONFIRMATION`) so
 *        a stolen thin laptop cannot silently drain approvals.
 *      - **Opt-in per-device toggle:** Only if the Anchor owner explicitly enables
 *        `allowRemoteApproval` locally for that sibling slot (stored strictly locally on the Anchor,
 *        never writable remotely) will authenticated intents from that slot execute immediately.
 * - Every decision/refusal broadcasts a `frost-remote-sign-v1` outcome back to the Device Group so
 *   the thin device transitions cleanly out of `SENT_AWAITING_ANCHOR` / `ANCHOR_OFFLINE`.
 */
object DeviceGroupRemoteSigning {
    /** Custom Device Group inner event kind (inside `KindRegistry` library band `30370..30439`). */
    const val FROST_REMOTE_SIGN_KIND: Kind = 30432

    /** Wire protocol version for remote signing intents and status outcomes. */
    const val PAYLOAD_VERSION: String = "frost-remote-sign-v1"

    /** Default intent validity window (10 minutes). */
    const val DEFAULT_TTL_SECONDS: Long = 10L * 60L

    /** Maximum permitted intent lifetime accepted by an anchor (15 minutes). */
    const val MAX_TTL_SECONDS: Long = 15L * 60L

    /** Maximum tolerated forward clock skew on inbound intents (2 minutes). */
    const val MAX_CLOCK_SKEW_SECONDS: Long = 2L * 60L

    /** Recency window within which an ACTIVE anchor's heartbeat counts as online (5 minutes). */
    const val ANCHOR_ONLINE_RECENCY_SECONDS: Long = 5L * 60L

    /** How long processed request IDs are kept beyond expiry for replay defense (24 hours). */
    private const val REPLAY_RETENTION_GRACE_SECONDS: Long = 24L * 60L * 60L

    private const val STORE_BLOB_VERSION: Int = 1
    private const val MAX_ALLOWED_SLOTS: Int = 128
    private const val MAX_TRACKED_INTENTS: Int = 128
    private const val MAX_PENDING_ANCHOR_CONFIRMATIONS: Int = 128
    private const val MAX_PROCESSED_REQUEST_IDS: Int = 1024
    private const val MAX_DETAIL_BYTES: Int = 256
    private const val MAX_LABEL_BYTES: Int = 128

    private const val TYPE_INTENT: String = "intent"
    private const val TYPE_OUTCOME: String = "outcome"

    private val wireJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Computes the canonical SHA-256 digest binding a remote signing intent to the exact session,
     * ceremony key, room, and ordered list of unsigned event IDs.
     */
    fun computeItemEventIdsDigest(
        sessionId: String,
        dkgSessionId: String,
        chatRoomId: String,
        orderedItemEventIds: List<HexKey>,
    ): HexKey {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(dkgSessionId.isNotBlank()) { "dkgSessionId must not be blank" }
        require(chatRoomId.isNotBlank()) { "chatRoomId must not be blank" }
        require(orderedItemEventIds.isNotEmpty()) { "orderedItemEventIds must not be empty" }
        val normalizedIds = orderedItemEventIds.map { id ->
            val lower = id.lowercase()
            require(DeviceGroupHistoryPolicy.isHex64(lower)) { "Invalid item event ID: $id" }
            lower
        }
        val payload = buildString {
            append(PAYLOAD_VERSION)
            append('\u0000')
            append(sessionId)
            append('\u0000')
            append(dkgSessionId)
            append('\u0000')
            append(chatRoomId)
            append('\u0000')
            append(normalizedIds.joinToString(","))
        }
        return sha256(payload.encodeToByteArray()).toHexKey()
    }

    /** Whether [entry] is considered currently online based on roster status and heartbeat recency. */
    fun isAnchorOnline(
        entry: DeviceEntryV1?,
        lastActivityAt: Long?,
        now: Long,
    ): Boolean {
        if (entry == null || entry.status != DeviceStatusV1.ACTIVE) return false
        val last = lastActivityAt ?: return false
        val age = now - last
        return age in -MAX_CLOCK_SKEW_SECONDS..ANCHOR_ONLINE_RECENCY_SECONDS
    }

    /** Computes the truthful display status of a thin device's tracked remote signing request. */
    fun resolveThinDeviceStatus(
        record: RemoteSigningRequestItem,
        anchorEntry: DeviceEntryV1?,
        anchorLastActivityAt: Long?,
        now: Long,
    ): RemoteFrostSigningStatus = when (record.status) {
        RemoteFrostSigningStatus.EXECUTED_APPROVED,
        RemoteFrostSigningStatus.EXECUTED_DECLINED,
        RemoteFrostSigningStatus.REJECTED_POLICY,
        RemoteFrostSigningStatus.REJECTED_DIGEST_MISMATCH,
        RemoteFrostSigningStatus.REJECTED_UNKNOWN_SESSION,
        RemoteFrostSigningStatus.REJECTED_ALREADY_DECIDED,
        RemoteFrostSigningStatus.REJECTED_EXPIRED,
        RemoteFrostSigningStatus.REJECTED_REPLAY,
        RemoteFrostSigningStatus.REJECTED_NOT_CUSTODIAN,
        RemoteFrostSigningStatus.REJECTED_UNTRUSTED_SENDER,
        RemoteFrostSigningStatus.REJECTED_BY_ANCHOR_USER,
        RemoteFrostSigningStatus.EXPIRED -> record.status

        RemoteFrostSigningStatus.AWAITING_ANCHOR_CONFIRMATION ->
            if (now > record.expiresAt) RemoteFrostSigningStatus.EXPIRED else record.status

        RemoteFrostSigningStatus.SENT_AWAITING_ANCHOR,
        RemoteFrostSigningStatus.ANCHOR_OFFLINE -> when {
            now > record.expiresAt -> RemoteFrostSigningStatus.EXPIRED
            !isAnchorOnline(anchorEntry, anchorLastActivityAt, now) -> RemoteFrostSigningStatus.ANCHOR_OFFLINE
            else -> RemoteFrostSigningStatus.SENT_AWAITING_ANCHOR
        }
    }

    @Serializable
    internal data class WireMessage(
        val version: String = PAYLOAD_VERSION,
        val type: String,
        val requestId: String,
        val senderSlot: String,
        val targetCustodianSlot: String? = null,
        val requesterSlot: String? = null,
        val sessionId: String,
        val chatRoomId: String,
        val dkgSessionId: String,
        val decision: String,
        val itemEventIdsDigest: String? = null,
        val itemCount: Int = 0,
        val createdAt: Long = 0L,
        val expiresAt: Long = 0L,
        val status: String? = null,
        val detail: String? = null,
        val updatedAt: Long = 0L,
    )

    internal sealed interface ParsedWirePayload {
        data class Intent(
            val requestId: HexKey,
            val senderSlot: HexKey,
            val targetCustodianSlot: HexKey,
            val sessionId: String,
            val chatRoomId: String,
            val dkgSessionId: String,
            val decision: RemoteFrostSigningDecision,
            val itemEventIdsDigest: HexKey,
            val itemCount: Int,
            val createdAt: Long,
            val expiresAt: Long,
        ) : ParsedWirePayload

        data class Outcome(
            val requestId: HexKey,
            val senderSlot: HexKey,
            val requesterSlot: HexKey,
            val sessionId: String,
            val chatRoomId: String,
            val dkgSessionId: String,
            val decision: RemoteFrostSigningDecision,
            val status: RemoteFrostSigningStatus,
            val detail: String?,
            val updatedAt: Long,
        ) : ParsedWirePayload
    }

    internal fun encodeIntent(intent: ParsedWirePayload.Intent): String = wireJson.encodeToString(
        WireMessage(
            version = PAYLOAD_VERSION,
            type = TYPE_INTENT,
            requestId = intent.requestId.lowercase(),
            senderSlot = intent.senderSlot.lowercase(),
            targetCustodianSlot = intent.targetCustodianSlot.lowercase(),
            sessionId = intent.sessionId,
            chatRoomId = intent.chatRoomId,
            dkgSessionId = intent.dkgSessionId,
            decision = intent.decision.name,
            itemEventIdsDigest = intent.itemEventIdsDigest.lowercase(),
            itemCount = intent.itemCount,
            createdAt = intent.createdAt,
            expiresAt = intent.expiresAt,
        ),
    )

    internal fun encodeOutcome(outcome: ParsedWirePayload.Outcome): String = wireJson.encodeToString(
        WireMessage(
            version = PAYLOAD_VERSION,
            type = TYPE_OUTCOME,
            requestId = outcome.requestId.lowercase(),
            senderSlot = outcome.senderSlot.lowercase(),
            requesterSlot = outcome.requesterSlot.lowercase(),
            sessionId = outcome.sessionId,
            chatRoomId = outcome.chatRoomId,
            dkgSessionId = outcome.dkgSessionId,
            decision = outcome.decision.name,
            status = outcome.status.name,
            detail = outcome.detail?.let { boundedUtf8(it, MAX_DETAIL_BYTES) },
            updatedAt = outcome.updatedAt,
        ),
    )

    internal fun parseWirePayload(content: String): ParsedWirePayload? {
        val raw = runCatching { wireJson.decodeFromString<WireMessage>(content) }.getOrNull() ?: return null
        if (raw.version != PAYLOAD_VERSION) return null
        if (!DeviceGroupHistoryPolicy.isHex64(raw.requestId)) return null
        if (!DeviceGroupHistoryPolicy.isHex64(raw.senderSlot)) return null
        if (raw.sessionId.isBlank() || raw.chatRoomId.isBlank() || raw.dkgSessionId.isBlank()) return null
        val decision = runCatching { RemoteFrostSigningDecision.valueOf(raw.decision) }.getOrNull() ?: return null
        return when (raw.type) {
            TYPE_INTENT -> {
                val target = raw.targetCustodianSlot ?: return null
                val digest = raw.itemEventIdsDigest ?: return null
                if (!DeviceGroupHistoryPolicy.isHex64(target) || !DeviceGroupHistoryPolicy.isHex64(digest)) return null
                if (raw.itemCount <= 0 || raw.itemCount > FrostSigningManager.MAX_BATCH_SIZE) return null
                if (raw.createdAt <= 0L || raw.expiresAt <= 0L) return null
                ParsedWirePayload.Intent(
                    requestId = raw.requestId.lowercase(),
                    senderSlot = raw.senderSlot.lowercase(),
                    targetCustodianSlot = target.lowercase(),
                    sessionId = raw.sessionId,
                    chatRoomId = raw.chatRoomId,
                    dkgSessionId = raw.dkgSessionId,
                    decision = decision,
                    itemEventIdsDigest = digest.lowercase(),
                    itemCount = raw.itemCount,
                    createdAt = raw.createdAt,
                    expiresAt = raw.expiresAt,
                )
            }

            TYPE_OUTCOME -> {
                val requester = raw.requesterSlot ?: return null
                val statusName = raw.status ?: return null
                if (!DeviceGroupHistoryPolicy.isHex64(requester)) return null
                val status = runCatching { RemoteFrostSigningStatus.valueOf(statusName) }.getOrNull() ?: return null
                if (raw.updatedAt <= 0L) return null
                ParsedWirePayload.Outcome(
                    requestId = raw.requestId.lowercase(),
                    senderSlot = raw.senderSlot.lowercase(),
                    requesterSlot = requester.lowercase(),
                    sessionId = raw.sessionId,
                    chatRoomId = raw.chatRoomId,
                    dkgSessionId = raw.dkgSessionId,
                    decision = decision,
                    status = status,
                    detail = raw.detail?.let { boundedUtf8(it, MAX_DETAIL_BYTES) },
                    updatedAt = raw.updatedAt,
                )
            }

            else -> null
        }
    }

    internal data class OutboundIntentCreation(
        val nextState: FrostRemoteSigningStoreState,
        val record: RemoteSigningRequestItem,
        val wireIntent: ParsedWirePayload.Intent,
    )

    internal fun createOutboundIntent(
        state: FrostRemoteSigningStoreState,
        ownSlot: HexKey,
        targetCustodianSlot: HexKey,
        targetDeviceLabel: String,
        targetEntry: DeviceEntryV1?,
        targetLastActivityAt: Long?,
        sessionId: String,
        chatRoomId: String,
        dkgSessionId: String,
        orderedItemEventIds: List<HexKey>,
        decision: RemoteFrostSigningDecision,
        now: Long,
        ttlSeconds: Long = DEFAULT_TTL_SECONDS,
        requestId: HexKey = RandomInstance.bytes(32).toHexKey(),
    ): OutboundIntentCreation {
        val clampedTtl = ttlSeconds.coerceIn(30L, MAX_TTL_SECONDS)
        val normalizedOwn = ownSlot.lowercase()
        val normalizedTarget = targetCustodianSlot.lowercase()
        require(DeviceGroupHistoryPolicy.isHex64(normalizedOwn)) { "Invalid own slot" }
        require(DeviceGroupHistoryPolicy.isHex64(normalizedTarget)) { "Invalid target custodian slot" }
        require(normalizedOwn != normalizedTarget) { "Cannot send remote signing intent to own slot" }
        val normalizedReqId = requestId.lowercase()
        require(DeviceGroupHistoryPolicy.isHex64(normalizedReqId)) { "Invalid requestId" }

        val digest = computeItemEventIdsDigest(sessionId, dkgSessionId, chatRoomId, orderedItemEventIds)
        val expiresAt = now + clampedTtl
        val initialStatus = if (isAnchorOnline(targetEntry, targetLastActivityAt, now)) {
            RemoteFrostSigningStatus.SENT_AWAITING_ANCHOR
        } else {
            RemoteFrostSigningStatus.ANCHOR_OFFLINE
        }
        val label = boundedUtf8(targetDeviceLabel.ifBlank { normalizedTarget.take(8) }, MAX_LABEL_BYTES)
        val record = RemoteSigningRequestItem(
            requestId = normalizedReqId,
            sessionId = sessionId,
            chatRoomId = chatRoomId,
            dkgSessionId = dkgSessionId,
            targetCustodianSlot = normalizedTarget,
            targetDeviceLabel = label,
            decision = decision,
            itemEventIdsDigest = digest,
            itemCount = orderedItemEventIds.size,
            createdAt = now,
            expiresAt = expiresAt,
            status = initialStatus,
            statusDetail = if (initialStatus == RemoteFrostSigningStatus.ANCHOR_OFFLINE) {
                "Anchor offline — waiting for $label"
            } else {
                null
            },
            updatedAt = now,
        )
        val nextOutbound = (state.outboundIntents.filterNot { it.requestId == normalizedReqId } + record)
            .sortedByDescending { it.updatedAt }
            .take(MAX_TRACKED_INTENTS)
        val wireIntent = ParsedWirePayload.Intent(
            requestId = normalizedReqId,
            senderSlot = normalizedOwn,
            targetCustodianSlot = normalizedTarget,
            sessionId = sessionId,
            chatRoomId = chatRoomId,
            dkgSessionId = dkgSessionId,
            decision = decision,
            itemEventIdsDigest = digest,
            itemCount = orderedItemEventIds.size,
            createdAt = now,
            expiresAt = expiresAt,
        )
        return OutboundIntentCreation(
            nextState = state.copy(outboundIntents = nextOutbound),
            record = record,
            wireIntent = wireIntent,
        )
    }

    internal data class InboundIntentResult(
        val nextState: FrostRemoteSigningStoreState,
        val outcome: ParsedWirePayload.Outcome?,
    )

    /**
     * Validates and handles an inbound `frost-remote-sign-v1` intent on the Custody Anchor.
     *
     * Returns `outcome = null` only when the intent is addressed to a different custodian slot
     * (so multi-custodian rooms can safely ignore sibling-targeted messages). Every addressed
     * intent produces an explicit, authenticated [ParsedWirePayload.Outcome].
     */
    internal suspend fun handleInboundIntent(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
        state: FrostRemoteSigningStoreState,
        intent: ParsedWirePayload.Intent,
        authenticatedSenderSlot: HexKey,
        senderHasLiveLeaf: Boolean,
        roster: DeviceRosterV1,
        removalDecisionSlots: Set<HexKey>,
        pendingRemovalSlots: Set<HexKey>,
        ownSlot: HexKey,
        now: Long,
        persistBeforeExecution: suspend (FrostRemoteSigningStoreState) -> Unit,
    ): InboundIntentResult {
        val own = ownSlot.lowercase()
        val sender = authenticatedSenderSlot.lowercase()
        // Not addressed to this custodian slot -> ignore quietly.
        if (!intent.targetCustodianSlot.equals(own, ignoreCase = true)) {
            return InboundIntentResult(state, outcome = null)
        }

        val prunedState = pruneExpiredRecords(state, now)

        fun outcome(status: RemoteFrostSigningStatus, detail: String? = null) = ParsedWirePayload.Outcome(
            requestId = intent.requestId,
            senderSlot = own,
            requesterSlot = sender,
            sessionId = intent.sessionId,
            chatRoomId = intent.chatRoomId,
            dkgSessionId = intent.dkgSessionId,
            decision = intent.decision,
            status = status,
            detail = detail,
            updatedAt = now,
        )

        // 1. Sender authenticity & ACTIVE committed roster membership.
        val rosterEntry = roster.device(sender)
        val senderRemoved = removalDecisionSlots.any { it.equals(sender, ignoreCase = true) } ||
            pendingRemovalSlots.any { it.equals(sender, ignoreCase = true) }
        val senderTrusted = intent.senderSlot.equals(sender, ignoreCase = true) &&
            sender != own &&
            senderHasLiveLeaf &&
            rosterEntry != null &&
            rosterEntry.status == DeviceStatusV1.ACTIVE &&
            rosterEntry.tagSignatureKey != null &&
            !senderRemoved
        if (!senderTrusted) {
            return InboundIntentResult(
                nextState = prunedState,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_UNTRUSTED_SENDER,
                    "Sender slot is not an active linked sibling device",
                ),
            )
        }

        // 2. Replay deduplication (must run before expiry/execution so replays never re-execute).
        val alreadyProcessed = intent.requestId in prunedState.processedRequestIds ||
            prunedState.pendingAnchorConfirmations.any { it.requestId == intent.requestId }
        if (alreadyProcessed) {
            return InboundIntentResult(
                nextState = prunedState,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_REPLAY,
                    "Duplicate remote signing requestId rejected",
                ),
            )
        }

        // 3. Strict expiry and TTL bounds.
        val ttl = intent.expiresAt - intent.createdAt
        val expiredOrInvalidWindow = intent.expiresAt <= intent.createdAt ||
            ttl > MAX_TTL_SECONDS ||
            intent.createdAt > now + MAX_CLOCK_SKEW_SECONDS ||
            now > intent.expiresAt
        if (expiredOrInvalidWindow) {
            val recorded = recordProcessedRequestId(prunedState, intent.requestId, maxOf(intent.expiresAt, now))
            return InboundIntentResult(
                nextState = recorded,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_EXPIRED,
                    "Remote signing intent expired or had an invalid time window",
                ),
            )
        }

        // 4. Local FROST signing session & custodian share verification.
        val session = database.frostSigningSessionDao().getSessionById(intent.sessionId, ownerPublicKey)
        if (session == null ||
            session.chatRoomId != intent.chatRoomId ||
            session.dkgSessionId != intent.dkgSessionId ||
            !session.userPublicKey.equals(ownerPublicKey, ignoreCase = true)
        ) {
            val recorded = recordProcessedRequestId(prunedState, intent.requestId, intent.expiresAt)
            return InboundIntentResult(
                nextState = recorded,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_UNKNOWN_SESSION,
                    "Anchor has no matching local FROST signing session",
                ),
            )
        }

        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey)
        val genShares = key?.takeIf { it.stage == DkgRitualStage.COMPLETE && ShareGenerations.canSign(database, it) }
            ?.let { ShareGenerations.at(database, it, session.generation ?: 0) }
        val holdsShare = genShares?.secretShare != null && genShares.signerIds[session.userPublicKey] != null
        if (!holdsShare) {
            val recorded = recordProcessedRequestId(prunedState, intent.requestId, intent.expiresAt)
            return InboundIntentResult(
                nextState = recorded,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_NOT_CUSTODIAN,
                    "This device does not hold the active FROST signing share for this session",
                ),
            )
        }

        // 5. Exact ordered item event-ID digest match (never blind-sign).
        val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey).sortedBy { it.itemIndex }
        if (items.isEmpty() || items.size != intent.itemCount) {
            val recorded = recordProcessedRequestId(prunedState, intent.requestId, intent.expiresAt)
            return InboundIntentResult(
                nextState = recorded,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_DIGEST_MISMATCH,
                    "Signing item count mismatch",
                ),
            )
        }
        val expectedDigest = computeItemEventIdsDigest(
            sessionId = session.id,
            dkgSessionId = session.dkgSessionId,
            chatRoomId = session.chatRoomId,
            orderedItemEventIds = items.map { it.eventId },
        )
        if (!constantTimeEqualsAscii(expectedDigest, intent.itemEventIdsDigest)) {
            val recorded = recordProcessedRequestId(prunedState, intent.requestId, intent.expiresAt)
            return InboundIntentResult(
                nextState = recorded,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_DIGEST_MISMATCH,
                    "Ordered item event-ID digest does not match local signing session",
                ),
            )
        }

        // 6. Never override a prior approve/decline/terminal state.
        if (!FrostSigningManager.isAwaitingApproval(session, items)) {
            val recorded = recordProcessedRequestId(prunedState, intent.requestId, intent.expiresAt)
            return InboundIntentResult(
                nextState = recorded,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_ALREADY_DECIDED,
                    "Signing session is already decided or no longer awaiting approval",
                ),
            )
        }

        val localChatRoom = database.chatRoomDao().findChatRoomById(session.chatRoomId)
        if (localChatRoom == null) {
            val recorded = recordProcessedRequestId(prunedState, intent.requestId, intent.expiresAt)
            return InboundIntentResult(
                nextState = recorded,
                outcome = outcome(
                    RemoteFrostSigningStatus.REJECTED_UNKNOWN_SESSION,
                    "Chat room for signing session was not found on anchor",
                ),
            )
        }

        val stateWithReplayRecorded = recordProcessedRequestId(prunedState, intent.requestId, intent.expiresAt)

        // 7. Policy gating: default fail-closed (require local anchor confirmation) unless the
        // anchor owner explicitly enabled `allowRemoteApproval` locally for this sibling slot.
        val autoExecuteAllowed = sender in stateWithReplayRecorded.allowRemoteApprovalFromSlots
        if (!autoExecuteAllowed) {
            val pendingItem = PendingAnchorRemoteSigningItem(
                requestId = intent.requestId,
                senderSlot = sender,
                senderLabel = boundedUtf8(rosterEntry.label.ifBlank { sender.take(8) }, MAX_LABEL_BYTES),
                sessionId = session.id,
                chatRoomId = session.chatRoomId,
                dkgSessionId = session.dkgSessionId,
                roomName = boundedUtf8(
                    localChatRoom.chatRoom.subject?.takeIf { it.isNotBlank() } ?: session.chatRoomId.take(12),
                    MAX_LABEL_BYTES,
                ),
                decision = intent.decision,
                itemEventIdsDigest = expectedDigest,
                itemCount = items.size,
                receivedAt = now,
                expiresAt = intent.expiresAt,
            )
            val queuedState = stateWithReplayRecorded.copy(
                pendingAnchorConfirmations = (
                    stateWithReplayRecorded.pendingAnchorConfirmations.filterNot { it.requestId == intent.requestId } +
                        pendingItem
                    ).takeLast(MAX_PENDING_ANCHOR_CONFIRMATIONS),
            )
            persistBeforeExecution(queuedState)
            return InboundIntentResult(
                nextState = queuedState,
                outcome = outcome(
                    RemoteFrostSigningStatus.AWAITING_ANCHOR_CONFIRMATION,
                    "Waiting for local confirmation on anchor device",
                ),
            )
        }

        // Persist replay ledger BEFORE invoking FrostSigningManager so a crash mid-sign cannot replay.
        persistBeforeExecution(stateWithReplayRecorded)
        val executedStatus = executeDecisionOnAnchor(database, localChatRoom, session.id, session.userPublicKey, intent.decision)
        return InboundIntentResult(
            nextState = stateWithReplayRecorded,
            outcome = outcome(executedStatus),
        )
    }

    /**
     * Locally confirms a queued [PendingAnchorRemoteSigningItem] on the Anchor after the owner
     * explicitly authorizes it, re-checking every security invariant before signing.
     */
    internal suspend fun confirmPendingIntent(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
        state: FrostRemoteSigningStoreState,
        requestId: HexKey,
        roster: DeviceRosterV1,
        liveTaggedLeafSlots: Set<HexKey>,
        removalDecisionSlots: Set<HexKey>,
        pendingRemovalSlots: Set<HexKey>,
        ownSlot: HexKey,
        now: Long,
        persistUpdatedState: suspend (FrostRemoteSigningStoreState) -> Unit,
    ): InboundIntentResult {
        val normalizedId = requestId.lowercase()
        val pending = state.pendingAnchorConfirmations.firstOrNull { it.requestId == normalizedId }
            ?: return InboundIntentResult(state, outcome = null)
        val own = ownSlot.lowercase()
        val remainingState = pruneExpiredRecords(
            state.copy(
                pendingAnchorConfirmations = state.pendingAnchorConfirmations.filterNot { it.requestId == normalizedId },
            ),
            now,
        )

        fun outcome(status: RemoteFrostSigningStatus, detail: String? = null) = ParsedWirePayload.Outcome(
            requestId = pending.requestId,
            senderSlot = own,
            requesterSlot = pending.senderSlot,
            sessionId = pending.sessionId,
            chatRoomId = pending.chatRoomId,
            dkgSessionId = pending.dkgSessionId,
            decision = pending.decision,
            status = status,
            detail = detail,
            updatedAt = now,
        )

        if (now > pending.expiresAt) {
            persistUpdatedState(remainingState)
            return InboundIntentResult(
                remainingState,
                outcome(RemoteFrostSigningStatus.REJECTED_EXPIRED, "Remote signing request expired before confirmation"),
            )
        }
        val senderEntry = roster.device(pending.senderSlot)
        val senderHasLiveLeaf = liveTaggedLeafSlots.any { it.equals(pending.senderSlot, ignoreCase = true) }
        val senderRemoved = removalDecisionSlots.any { it.equals(pending.senderSlot, ignoreCase = true) } ||
            pendingRemovalSlots.any { it.equals(pending.senderSlot, ignoreCase = true) }
        if (senderEntry == null ||
            senderEntry.status != DeviceStatusV1.ACTIVE ||
            senderEntry.tagSignatureKey == null ||
            !senderHasLiveLeaf ||
            senderRemoved
        ) {
            persistUpdatedState(remainingState)
            return InboundIntentResult(
                remainingState,
                outcome(RemoteFrostSigningStatus.REJECTED_UNTRUSTED_SENDER, "Requester slot is no longer active"),
            )
        }
        val session = database.frostSigningSessionDao().getSessionById(pending.sessionId, ownerPublicKey)
        val localChatRoom = session?.let { database.chatRoomDao().findChatRoomById(it.chatRoomId) }
        if (session == null ||
            localChatRoom == null ||
            session.chatRoomId != pending.chatRoomId ||
            session.dkgSessionId != pending.dkgSessionId ||
            !session.userPublicKey.equals(ownerPublicKey, ignoreCase = true)
        ) {
            persistUpdatedState(remainingState)
            return InboundIntentResult(
                remainingState,
                outcome(RemoteFrostSigningStatus.REJECTED_UNKNOWN_SESSION, "Signing session no longer exists"),
            )
        }
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey)
        val genShares = key?.takeIf { it.stage == DkgRitualStage.COMPLETE && ShareGenerations.canSign(database, it) }
            ?.let { ShareGenerations.at(database, it, session.generation ?: 0) }
        val holdsShare = genShares?.secretShare != null && genShares.signerIds[session.userPublicKey] != null
        if (!holdsShare) {
            persistUpdatedState(remainingState)
            return InboundIntentResult(
                remainingState,
                outcome(
                    RemoteFrostSigningStatus.REJECTED_NOT_CUSTODIAN,
                    "This device no longer holds the active FROST signing share for this session",
                ),
            )
        }
        val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey).sortedBy { it.itemIndex }
        if (items.size != pending.itemCount ||
            items.isEmpty() ||
            !constantTimeEqualsAscii(
                computeItemEventIdsDigest(session.id, session.dkgSessionId, session.chatRoomId, items.map { it.eventId }),
                pending.itemEventIdsDigest,
            )
        ) {
            persistUpdatedState(remainingState)
            return InboundIntentResult(
                remainingState,
                outcome(RemoteFrostSigningStatus.REJECTED_DIGEST_MISMATCH, "Session items no longer match pending request"),
            )
        }
        if (!FrostSigningManager.isAwaitingApproval(session, items)) {
            persistUpdatedState(remainingState)
            return InboundIntentResult(
                remainingState,
                outcome(RemoteFrostSigningStatus.REJECTED_ALREADY_DECIDED, "Session was already decided"),
            )
        }

        persistUpdatedState(remainingState)
        val executedStatus = executeDecisionOnAnchor(database, localChatRoom, session.id, session.userPublicKey, pending.decision)
        return InboundIntentResult(remainingState, outcome(executedStatus))
    }

    internal fun rejectPendingIntent(
        state: FrostRemoteSigningStoreState,
        requestId: HexKey,
        ownSlot: HexKey,
        now: Long,
    ): InboundIntentResult {
        val normalizedId = requestId.lowercase()
        val pending = state.pendingAnchorConfirmations.firstOrNull { it.requestId == normalizedId }
            ?: return InboundIntentResult(state, outcome = null)
        val nextState = state.copy(
            pendingAnchorConfirmations = state.pendingAnchorConfirmations.filterNot { it.requestId == normalizedId },
        )
        return InboundIntentResult(
            nextState = nextState,
            outcome = ParsedWirePayload.Outcome(
                requestId = pending.requestId,
                senderSlot = ownSlot.lowercase(),
                requesterSlot = pending.senderSlot,
                sessionId = pending.sessionId,
                chatRoomId = pending.chatRoomId,
                dkgSessionId = pending.dkgSessionId,
                decision = pending.decision,
                status = RemoteFrostSigningStatus.REJECTED_BY_ANCHOR_USER,
                detail = "Rejected on anchor device",
                updatedAt = now,
            ),
        )
    }

    /** Applies an authenticated `frost-remote-sign-v1` outcome on the thin device that issued the intent. */
    internal fun applyInboundOutcome(
        state: FrostRemoteSigningStoreState,
        outcome: ParsedWirePayload.Outcome,
        authenticatedSenderSlot: HexKey,
        ownSlot: HexKey,
    ): FrostRemoteSigningStoreState? {
        val sender = authenticatedSenderSlot.lowercase()
        val own = ownSlot.lowercase()
        if (!outcome.senderSlot.equals(sender, ignoreCase = true)) return null
        if (!outcome.requesterSlot.equals(own, ignoreCase = true)) return null

        val idx = state.outboundIntents.indexOfFirst { it.requestId == outcome.requestId }
        if (idx < 0) return null
        val existing = state.outboundIntents[idx]
        if (!existing.targetCustodianSlot.equals(sender, ignoreCase = true) ||
            existing.sessionId != outcome.sessionId ||
            existing.chatRoomId != outcome.chatRoomId ||
            existing.dkgSessionId != outcome.dkgSessionId ||
            existing.decision != outcome.decision
        ) {
            return null
        }
        // Terminal outcomes are immutable so stale or replayed packets can never overwrite them.
        if (existing.status.isTerminal) {
            return null
        }
        val updatedRecord = existing.copy(
            status = outcome.status,
            statusDetail = outcome.detail,
            updatedAt = maxOf(existing.updatedAt, outcome.updatedAt),
        )
        val nextList = state.outboundIntents.toMutableList()
        nextList[idx] = updatedRecord
        return state.copy(outboundIntents = nextList)
    }

    internal fun setAllowRemoteApproval(
        state: FrostRemoteSigningStoreState,
        siblingSlot: HexKey,
        allowed: Boolean,
    ): FrostRemoteSigningStoreState {
        val slot = siblingSlot.lowercase()
        val nextSlots = if (allowed) {
            (state.allowRemoteApprovalFromSlots + slot).take(MAX_ALLOWED_SLOTS).toSet()
        } else {
            state.allowRemoteApprovalFromSlots - slot
        }
        return state.copy(allowRemoteApprovalFromSlots = nextSlots)
    }

    /** Revokes auto-approval permissions and drops pending confirmations for a removed/revoked slot. */
    internal fun revokeSlotPermissions(
        state: FrostRemoteSigningStoreState,
        slot: HexKey,
    ): FrostRemoteSigningStoreState {
        val target = slot.lowercase()
        return state.copy(
            allowRemoteApprovalFromSlots = state.allowRemoteApprovalFromSlots - target,
            pendingAnchorConfirmations = state.pendingAnchorConfirmations.filterNot {
                it.senderSlot.equals(target, ignoreCase = true)
            },
        )
    }

    internal fun pruneExpiredRecords(
        state: FrostRemoteSigningStoreState,
        now: Long,
    ): FrostRemoteSigningStoreState {
        val cutoff = now - REPLAY_RETENTION_GRACE_SECONDS
        val prunedProcessed = state.processedRequestIds.filterValues { expiresAt -> expiresAt >= cutoff }
        val prunedPending = state.pendingAnchorConfirmations.filter { it.expiresAt >= now }
        return if (
            prunedProcessed.size != state.processedRequestIds.size ||
            prunedPending.size != state.pendingAnchorConfirmations.size
        ) {
            state.copy(
                processedRequestIds = prunedProcessed,
                pendingAnchorConfirmations = prunedPending,
            )
        } else {
            state
        }
    }

    private fun recordProcessedRequestId(
        state: FrostRemoteSigningStoreState,
        requestId: HexKey,
        expiresAt: Long,
    ): FrostRemoteSigningStoreState {
        val next = LinkedHashMap(state.processedRequestIds)
        next[requestId.lowercase()] = expiresAt
        while (next.size > MAX_PROCESSED_REQUEST_IDS) {
            val oldestKey = next.entries.minByOrNull { it.value }?.key ?: break
            next.remove(oldestKey)
        }
        return state.copy(processedRequestIds = next)
    }

    private suspend fun executeDecisionOnAnchor(
        database: GizaDatabase,
        localChatRoom: mobi.giza.compose.database.model.intermdiate.LocalChatRoom,
        sessionId: String,
        userPublicKey: HexKey,
        decision: RemoteFrostSigningDecision,
    ): RemoteFrostSigningStatus {
        val outcome = when (decision) {
            RemoteFrostSigningDecision.APPROVE -> FrostSigningManager.approveWithOutcome(database, localChatRoom, sessionId, userPublicKey)
            RemoteFrostSigningDecision.DECLINE -> FrostSigningManager.declineWithOutcome(database, localChatRoom, sessionId, userPublicKey)
        }
        return when (outcome) {
            FrostSigningManager.DecisionAttemptResult.APPROVED ->
                RemoteFrostSigningStatus.EXECUTED_APPROVED
            FrostSigningManager.DecisionAttemptResult.DECLINED,
            FrostSigningManager.DecisionAttemptResult.DECLINED_BY_POLICY ->
                RemoteFrostSigningStatus.EXECUTED_DECLINED
            FrostSigningManager.DecisionAttemptResult.IGNORED_ALREADY_DECIDED ->
                RemoteFrostSigningStatus.REJECTED_ALREADY_DECIDED
        }
    }

    private fun constantTimeEqualsAscii(a: String, b: String): Boolean {
        val aBytes = a.lowercase().encodeToByteArray()
        val bBytes = b.lowercase().encodeToByteArray()
        if (aBytes.size != bBytes.size) return false
        var diff = 0
        for (i in aBytes.indices) {
            diff = diff or (aBytes[i].toInt() xor bBytes[i].toInt())
        }
        return diff == 0
    }

    private fun boundedUtf8(raw: String, maxBytes: Int): String {
        val trimmed = raw.trim()
        if (trimmed.encodeToByteArray().size <= maxBytes) return trimmed
        var end = trimmed.length
        while (end > 0) {
            var nextEnd = end - 1
            if (nextEnd > 0 && trimmed[nextEnd - 1].isHighSurrogate()) {
                nextEnd--
            }
            val candidate = trimmed.substring(0, nextEnd)
            if (candidate.encodeToByteArray().size <= maxBytes) {
                return candidate.trimEnd()
            }
            end = nextEnd
        }
        return ""
    }

    internal fun encodeStoreState(state: FrostRemoteSigningStoreState): ByteArray {
        val writer = TlsWriter()
        writer.putUint16(STORE_BLOB_VERSION)

        val sortedAllowed = state.allowRemoteApprovalFromSlots.map { it.lowercase() }.distinct().sorted()
        require(sortedAllowed.size <= MAX_ALLOWED_SLOTS) { "Too many allowed remote signing slots" }
        writer.putUint32(sortedAllowed.size.toLong())
        for (slot in sortedAllowed) {
            require(DeviceGroupHistoryPolicy.isHex64(slot)) { "Invalid allowed slot: $slot" }
            writer.putOpaque2(slot.encodeToByteArray())
        }

        val boundedOutbound = state.outboundIntents.take(MAX_TRACKED_INTENTS)
        writer.putUint32(boundedOutbound.size.toLong())
        for (item in boundedOutbound) {
            writer.putOpaque2(item.requestId.lowercase().encodeToByteArray())
            writer.putOpaque2(item.sessionId.encodeToByteArray())
            writer.putOpaque2(item.chatRoomId.encodeToByteArray())
            writer.putOpaque2(item.dkgSessionId.encodeToByteArray())
            writer.putOpaque2(item.targetCustodianSlot.lowercase().encodeToByteArray())
            writer.putOpaque2(boundedUtf8(item.targetDeviceLabel, MAX_LABEL_BYTES).encodeToByteArray())
            writer.putUint8(decisionToCode(item.decision))
            writer.putOpaque2(item.itemEventIdsDigest.lowercase().encodeToByteArray())
            writer.putUint16(item.itemCount)
            writer.putUint64(item.createdAt)
            writer.putUint64(item.expiresAt)
            writer.putUint8(statusToCode(item.status))
            writer.putOpaque2(boundedUtf8(item.statusDetail.orEmpty(), MAX_DETAIL_BYTES).encodeToByteArray())
            writer.putUint64(item.updatedAt)
        }

        val boundedPending = state.pendingAnchorConfirmations.take(MAX_PENDING_ANCHOR_CONFIRMATIONS)
        writer.putUint32(boundedPending.size.toLong())
        for (item in boundedPending) {
            writer.putOpaque2(item.requestId.lowercase().encodeToByteArray())
            writer.putOpaque2(item.senderSlot.lowercase().encodeToByteArray())
            writer.putOpaque2(boundedUtf8(item.senderLabel, MAX_LABEL_BYTES).encodeToByteArray())
            writer.putOpaque2(item.sessionId.encodeToByteArray())
            writer.putOpaque2(item.chatRoomId.encodeToByteArray())
            writer.putOpaque2(item.dkgSessionId.encodeToByteArray())
            writer.putOpaque2(boundedUtf8(item.roomName, MAX_LABEL_BYTES).encodeToByteArray())
            writer.putUint8(decisionToCode(item.decision))
            writer.putOpaque2(item.itemEventIdsDigest.lowercase().encodeToByteArray())
            writer.putUint16(item.itemCount)
            writer.putUint64(item.receivedAt)
            writer.putUint64(item.expiresAt)
        }

        val sortedProcessed = state.processedRequestIds.entries.sortedBy { it.key.lowercase() }.take(MAX_PROCESSED_REQUEST_IDS)
        writer.putUint32(sortedProcessed.size.toLong())
        for ((reqId, expiresAt) in sortedProcessed) {
            val normalized = reqId.lowercase()
            require(DeviceGroupHistoryPolicy.isHex64(normalized)) { "Invalid processed requestId: $reqId" }
            writer.putOpaque2(normalized.encodeToByteArray())
            writer.putUint64(expiresAt)
        }

        return writer.toByteArray().also {
            require(it.size <= DeviceGroupStores.MAX_SNAPSHOT_BYTES) {
                "FROST remote signing state exceeds maximum blob size: ${it.size}"
            }
        }
    }

    internal fun decodeStoreState(bytes: ByteArray): FrostRemoteSigningStoreState {
        require(bytes.size <= DeviceGroupStores.MAX_SNAPSHOT_BYTES) {
            "FROST remote signing state exceeds maximum blob size: ${bytes.size}"
        }
        val reader = TlsReader(bytes)
        val version = reader.readUint16()
        require(version == STORE_BLOB_VERSION) { "Unsupported FROST remote signing blob version: $version" }

        val allowedCount = reader.readUint32().toInt()
        require(allowedCount in 0..MAX_ALLOWED_SLOTS) { "Invalid allowed slot count: $allowedCount" }
        val allowed = LinkedHashSet<HexKey>(allowedCount)
        repeat(allowedCount) {
            val slot = reader.readOpaque2().decodeToString().lowercase()
            require(DeviceGroupHistoryPolicy.isHex64(slot)) { "Invalid allowed slot: $slot" }
            allowed += slot
        }

        val outboundCount = reader.readUint32().toInt()
        require(outboundCount in 0..MAX_TRACKED_INTENTS) { "Invalid outbound intent count: $outboundCount" }
        val outbound = List(outboundCount) {
            val requestId = reader.readOpaque2().decodeToString().lowercase()
            val sessionId = reader.readOpaque2().decodeToString()
            val chatRoomId = reader.readOpaque2().decodeToString()
            val dkgSessionId = reader.readOpaque2().decodeToString()
            val targetSlot = reader.readOpaque2().decodeToString().lowercase()
            val targetLabel = reader.readOpaque2().decodeToString()
            val decision = codeToDecision(reader.readUint8())
            val digest = reader.readOpaque2().decodeToString().lowercase()
            val itemCount = reader.readUint16()
            val createdAt = reader.readUint64()
            val expiresAt = reader.readUint64()
            val status = codeToStatus(reader.readUint8())
            val detail = reader.readOpaque2().decodeToString().ifBlank { null }
            val updatedAt = reader.readUint64()
            require(DeviceGroupHistoryPolicy.isHex64(requestId) && DeviceGroupHistoryPolicy.isHex64(targetSlot) && DeviceGroupHistoryPolicy.isHex64(digest)) {
                "Invalid hex fields in outbound remote signing record"
            }
            RemoteSigningRequestItem(
                requestId = requestId,
                sessionId = sessionId,
                chatRoomId = chatRoomId,
                dkgSessionId = dkgSessionId,
                targetCustodianSlot = targetSlot,
                targetDeviceLabel = targetLabel,
                decision = decision,
                itemEventIdsDigest = digest,
                itemCount = itemCount,
                createdAt = createdAt,
                expiresAt = expiresAt,
                status = status,
                statusDetail = detail,
                updatedAt = updatedAt,
            )
        }

        val pendingCount = reader.readUint32().toInt()
        require(pendingCount in 0..MAX_PENDING_ANCHOR_CONFIRMATIONS) { "Invalid pending confirmation count: $pendingCount" }
        val pending = List(pendingCount) {
            val requestId = reader.readOpaque2().decodeToString().lowercase()
            val senderSlot = reader.readOpaque2().decodeToString().lowercase()
            val senderLabel = reader.readOpaque2().decodeToString()
            val sessionId = reader.readOpaque2().decodeToString()
            val chatRoomId = reader.readOpaque2().decodeToString()
            val dkgSessionId = reader.readOpaque2().decodeToString()
            val roomName = reader.readOpaque2().decodeToString()
            val decision = codeToDecision(reader.readUint8())
            val digest = reader.readOpaque2().decodeToString().lowercase()
            val itemCount = reader.readUint16()
            val receivedAt = reader.readUint64()
            val expiresAt = reader.readUint64()
            require(DeviceGroupHistoryPolicy.isHex64(requestId) && DeviceGroupHistoryPolicy.isHex64(senderSlot) && DeviceGroupHistoryPolicy.isHex64(digest)) {
                "Invalid hex fields in pending anchor confirmation"
            }
            PendingAnchorRemoteSigningItem(
                requestId = requestId,
                senderSlot = senderSlot,
                senderLabel = senderLabel,
                sessionId = sessionId,
                chatRoomId = chatRoomId,
                dkgSessionId = dkgSessionId,
                roomName = roomName,
                decision = decision,
                itemEventIdsDigest = digest,
                itemCount = itemCount,
                receivedAt = receivedAt,
                expiresAt = expiresAt,
            )
        }

        val processedCount = reader.readUint32().toInt()
        require(processedCount in 0..MAX_PROCESSED_REQUEST_IDS) { "Invalid processed request count: $processedCount" }
        val processed = LinkedHashMap<HexKey, Long>(processedCount)
        repeat(processedCount) {
            val reqId = reader.readOpaque2().decodeToString().lowercase()
            val expiresAt = reader.readUint64()
            require(DeviceGroupHistoryPolicy.isHex64(reqId)) { "Invalid processed requestId: $reqId" }
            processed[reqId] = expiresAt
        }

        require(!reader.hasRemaining) { "Trailing data in FROST remote signing store blob" }
        return FrostRemoteSigningStoreState(
            allowRemoteApprovalFromSlots = allowed,
            outboundIntents = outbound,
            pendingAnchorConfirmations = pending,
            processedRequestIds = processed,
        )
    }

    private fun decisionToCode(decision: RemoteFrostSigningDecision): Int = when (decision) {
        RemoteFrostSigningDecision.APPROVE -> 1
        RemoteFrostSigningDecision.DECLINE -> 2
    }

    private fun codeToDecision(code: Int): RemoteFrostSigningDecision = when (code) {
        1 -> RemoteFrostSigningDecision.APPROVE
        2 -> RemoteFrostSigningDecision.DECLINE
        else -> throw IllegalArgumentException("Unsupported remote signing decision code: $code")
    }

    private fun statusToCode(status: RemoteFrostSigningStatus): Int = when (status) {
        RemoteFrostSigningStatus.SENT_AWAITING_ANCHOR -> 1
        RemoteFrostSigningStatus.ANCHOR_OFFLINE -> 2
        RemoteFrostSigningStatus.AWAITING_ANCHOR_CONFIRMATION -> 3
        RemoteFrostSigningStatus.EXECUTED_APPROVED -> 4
        RemoteFrostSigningStatus.EXECUTED_DECLINED -> 5
        RemoteFrostSigningStatus.REJECTED_POLICY -> 6
        RemoteFrostSigningStatus.REJECTED_DIGEST_MISMATCH -> 7
        RemoteFrostSigningStatus.REJECTED_UNKNOWN_SESSION -> 8
        RemoteFrostSigningStatus.REJECTED_ALREADY_DECIDED -> 9
        RemoteFrostSigningStatus.REJECTED_EXPIRED -> 10
        RemoteFrostSigningStatus.REJECTED_REPLAY -> 11
        RemoteFrostSigningStatus.REJECTED_NOT_CUSTODIAN -> 12
        RemoteFrostSigningStatus.REJECTED_UNTRUSTED_SENDER -> 13
        RemoteFrostSigningStatus.REJECTED_BY_ANCHOR_USER -> 14
        RemoteFrostSigningStatus.EXPIRED -> 15
    }

    private fun codeToStatus(code: Int): RemoteFrostSigningStatus = when (code) {
        1 -> RemoteFrostSigningStatus.SENT_AWAITING_ANCHOR
        2 -> RemoteFrostSigningStatus.ANCHOR_OFFLINE
        3 -> RemoteFrostSigningStatus.AWAITING_ANCHOR_CONFIRMATION
        4 -> RemoteFrostSigningStatus.EXECUTED_APPROVED
        5 -> RemoteFrostSigningStatus.EXECUTED_DECLINED
        6 -> RemoteFrostSigningStatus.REJECTED_POLICY
        7 -> RemoteFrostSigningStatus.REJECTED_DIGEST_MISMATCH
        8 -> RemoteFrostSigningStatus.REJECTED_UNKNOWN_SESSION
        9 -> RemoteFrostSigningStatus.REJECTED_ALREADY_DECIDED
        10 -> RemoteFrostSigningStatus.REJECTED_EXPIRED
        11 -> RemoteFrostSigningStatus.REJECTED_REPLAY
        12 -> RemoteFrostSigningStatus.REJECTED_NOT_CUSTODIAN
        13 -> RemoteFrostSigningStatus.REJECTED_UNTRUSTED_SENDER
        14 -> RemoteFrostSigningStatus.REJECTED_BY_ANCHOR_USER
        15 -> RemoteFrostSigningStatus.EXPIRED
        else -> throw IllegalArgumentException("Unsupported remote signing status code: $code")
    }
}

/** Durable store state persisted inside `DeviceGroupStores` (`frost_remote_signing` blob). */
internal data class FrostRemoteSigningStoreState(
    val allowRemoteApprovalFromSlots: Set<HexKey> = emptySet(),
    val outboundIntents: List<RemoteSigningRequestItem> = emptyList(),
    val pendingAnchorConfirmations: List<PendingAnchorRemoteSigningItem> = emptyList(),
    val processedRequestIds: Map<HexKey, Long> = emptyMap(),
)
