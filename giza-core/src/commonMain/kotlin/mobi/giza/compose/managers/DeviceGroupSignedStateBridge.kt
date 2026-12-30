package mobi.giza.compose.managers

import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.signers.eventTemplate
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import kotlin.time.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.network.serialization.CommonJson
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.nostr.GroupRelaySet
import mobi.giza.compose.nostr.chronicle.ChronicleEvent
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent

/**
 * Versioned (`group-signed-state-v1`) read-only backfill of cryptographically verifiable
 * group-signed room metadata over the private Device Group.
 *
 * Strictly independent of FROST key shares (never transmits secret shares, `DkgSession` secrets,
 * or `KeyShareGeneration` secrets) and strictly separate from `DeviceGroupHistoryPolicy` chat
 * history. Every carried event is verified on both export and import against the room's own
 * derived BIP-340 public key (`GroupKeyStateEvent.isSignedByRoom`) or, for confederation
 * membership charters, against the confederation's own public key naming this room.
 */
internal object DeviceGroupSignedStateBridge {
    private val logger = Logger.withTag("DeviceGroupSignedStateBridge")

    const val SCHEMA_VERSION = "group-signed-state-v1"

    /** Device-group app event carrying a verified snapshot of one room's group-signed state. */
    const val SNAPSHOT_KIND: Kind = 30433

    /** Device-group app event asking a sibling for one room's group-signed state snapshot. */
    const val REQUEST_KIND: Kind = 30434

    val ALL_KINDS: Set<Kind> = setOf(SNAPSHOT_KIND, REQUEST_KIND)

    fun isSignedStateKind(kind: Kind): Boolean = kind == SNAPSHOT_KIND || kind == REQUEST_KIND

    /**
     * Strict byte cap on both raw UTF-8 snapshot JSON and its Marmot JSON-escaped content form,
     * staying well within `MarmotJson.MAX_INPUT_BYTES` (64 KiB) with room for envelope framing.
     */
    const val MAX_SNAPSHOT_BYTES = 48 * 1024

    /** Strict cap on total carried signed events (key state + room metadata events + charters). */
    const val MAX_SNAPSHOT_EVENTS = 64

    /** Strict cap on carried confederation charters per room snapshot. */
    const val MAX_SNAPSHOT_CHARTERS = 16

    /** Upper bound on room-event rows verified per section while assembling a snapshot. */
    private const val MAX_CANDIDATE_SCAN = MAX_SNAPSHOT_EVENTS * 2

    /** Upper bound on confederation charter rows verified while assembling a snapshot. */
    private const val MAX_CHARTER_SCAN = MAX_SNAPSHOT_CHARTERS * 4

    /** Strict cap on request payload size in UTF-8 bytes. */
    const val MAX_REQUEST_BYTES = 2048

    /** Minimum interval between outbound snapshot requests for the same (room, sibling) pair. */
    const val REQUEST_MIN_INTERVAL_SECS = 60L

    /** Maximum age to retain a deferred snapshot waiting for `SiblingWelcome` room materialization. */
    const val MAX_DEFERRED_SNAPSHOT_AGE_SECONDS = 7L * 24 * 60 * 60

    /**
     * Strict allowlist of room-signed event kinds carried in `events`.
     *
     * Excludes FROST secret shares, DKG/refresh/repair traffic, stored-key signatures,
     * group DM seals, governance statements, and chat history.
     */
    val ALLOWLISTED_ROOM_EVENT_KINDS: Set<Kind> = setOf(
        GroupKeyStateEvent.KIND,
        MetadataEvent.KIND,
        TextNoteEvent.KIND,
        SubgroupBirthCertificateEvent.KIND,
        InboxAnnouncement.KEY_KIND,
    ) + GroupRelaySet.KINDS

    private const val FIELD_VERSION = "version"
    private const val FIELD_FROM = "from"
    private const val FIELD_TO = "to"
    private const val FIELD_ROOM_ID = "room_id"
    private const val FIELD_KEY_STATE = "key_state"
    private const val FIELD_EVENTS = "events"
    private const val FIELD_CHARTERS = "charters"

    internal data class Snapshot(
        val version: String = SCHEMA_VERSION,
        val fromSlot: HexKey,
        val toSlot: HexKey,
        val roomId: HexKey,
        val keyState: Event? = null,
        val events: List<Event> = emptyList(),
        val charters: List<Event> = emptyList(),
    ) {
        val totalEventCount: Int
            get() = (if (keyState != null) 1 else 0) + events.size + charters.size

        fun encode(): String = encodeSnapshot(this)
    }

    internal data class Request(
        val version: String = SCHEMA_VERSION,
        val fromSlot: HexKey,
        val toSlot: HexKey,
        val roomId: HexKey,
    ) {
        fun encode(): String = encodeRequest(this)
    }

    internal sealed interface ApplyOutcome {
        data class Applied(
            val recordedRoomEvents: Int,
            val recordedCharters: Int,
            val adoptedKeyState: Boolean,
            val rejectedEvents: Int,
        ) : ApplyOutcome

        data object DeferRoomNotReady : ApplyOutcome

        data class Rejected(
            val reason: String,
            val rejectedEvents: Int = 0,
        ) : ApplyOutcome
    }

    fun isHex64(value: String?): Boolean =
        value != null &&
            value.length == 64 &&
            value.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' }

    fun snapshotLogicalKey(chatRoomId: HexKey, targetSlot: HexKey): String =
        "signed-state:${chatRoomId.lowercase()}:${targetSlot.lowercase()}"

    fun requestLogicalKey(chatRoomId: HexKey, targetSlot: HexKey): String =
        "signed-state-req:${chatRoomId.lowercase()}:${targetSlot.lowercase()}"

    suspend fun buildSnapshotRumorForRoom(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
        fromSlot: HexKey,
        toSlot: HexKey,
        chatRoomId: HexKey,
        nowSeconds: Long,
    ): Event? {
        val snapshot = buildSnapshot(
            database = database,
            ownerPublicKey = ownerPublicKey,
            fromSlot = fromSlot,
            toSlot = toSlot,
            chatRoomId = chatRoomId,
            nowSeconds = nowSeconds,
        ) ?: return null
        return RumorAssembler.assembleRumor(
            pubKey = ownerPublicKey,
            ev = eventTemplate<Event>(
                kind = SNAPSHOT_KIND,
                description = snapshot.encode(),
                createdAt = nowSeconds,
            ) {},
        )
    }

    suspend fun buildRequestRumorIfMissingKeyState(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
        fromSlot: HexKey,
        toSlot: HexKey,
        chatRoomId: HexKey,
        nowSeconds: Long,
    ): Event? {
        if (GroupKeyStateManager.keyStateFor(database, chatRoomId) != null) return null
        val room = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom ?: return null
        if (!room.userPublicKey.equals(ownerPublicKey, ignoreCase = true) ||
            room.mlsGroupState == null ||
            room.deletedAt != null ||
            room.leftGroupAt != null
        ) {
            return null
        }
        val request = Request(
            fromSlot = fromSlot,
            toSlot = toSlot,
            roomId = chatRoomId.lowercase(),
        )
        return RumorAssembler.assembleRumor(
            pubKey = ownerPublicKey,
            ev = eventTemplate<Event>(
                kind = REQUEST_KIND,
                description = request.encode(),
                createdAt = nowSeconds,
            ) {},
        )
    }

    fun encodeSnapshot(snapshot: Snapshot): String {
        require(snapshot.version == SCHEMA_VERSION) { "Unsupported snapshot version ${snapshot.version}" }
        require(isHex64(snapshot.fromSlot) && isHex64(snapshot.toSlot) && isHex64(snapshot.roomId)) {
            "Snapshot identifiers must be 64-character hex strings"
        }
        require(snapshot.charters.size <= MAX_SNAPSHOT_CHARTERS) {
            "Snapshot exceeds max charter count ($MAX_SNAPSHOT_CHARTERS)"
        }
        require(snapshot.totalEventCount in 1..MAX_SNAPSHOT_EVENTS) {
            "Snapshot must carry between 1 and $MAX_SNAPSHOT_EVENTS events"
        }
        val json = buildSnapshotJson(snapshot)
        require(fitsWithinSnapshotByteCap(json)) {
            "Snapshot exceeds max size ($MAX_SNAPSHOT_BYTES bytes)"
        }
        return json
    }

    fun decodeSnapshot(content: String): Snapshot? {
        if (!fitsWithinSnapshotByteCap(content)) return null
        val root = runCatching { CommonJson.parseToJsonElement(content) }.getOrNull() as? JsonObject ?: return null
        val version = (root[FIELD_VERSION] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        if (version != SCHEMA_VERSION) return null
        val fromSlot = (root[FIELD_FROM] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf(::isHex64)?.lowercase() ?: return null
        val toSlot = (root[FIELD_TO] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf(::isHex64)?.lowercase() ?: return null
        val roomId = (root[FIELD_ROOM_ID] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf(::isHex64)?.lowercase() ?: return null

        val keyStateElement = root[FIELD_KEY_STATE]
        val keyState = when (keyStateElement) {
            null, JsonNull -> null
            is JsonObject -> Event.fromJsonOrNull(keyStateElement.toString()) ?: return null
            else -> return null
        }

        val events = decodeEventArray(root[FIELD_EVENTS]) ?: return null
        val charters = decodeEventArray(root[FIELD_CHARTERS]) ?: return null

        if (charters.size > MAX_SNAPSHOT_CHARTERS) return null
        val total = (if (keyState != null) 1 else 0) + events.size + charters.size
        if (total == 0 || total > MAX_SNAPSHOT_EVENTS) return null

        return Snapshot(
            version = version,
            fromSlot = fromSlot,
            toSlot = toSlot,
            roomId = roomId,
            keyState = keyState,
            events = events,
            charters = charters,
        )
    }

    fun encodeRequest(request: Request): String {
        require(request.version == SCHEMA_VERSION) { "Unsupported request version ${request.version}" }
        require(isHex64(request.fromSlot) && isHex64(request.toSlot) && isHex64(request.roomId)) {
            "Request identifiers must be 64-character hex strings"
        }
        val json = buildJsonObject {
            put(FIELD_VERSION, request.version)
            put(FIELD_FROM, request.fromSlot.lowercase())
            put(FIELD_TO, request.toSlot.lowercase())
            put(FIELD_ROOM_ID, request.roomId.lowercase())
        }.toString()
        require(json.encodeToByteArray().size <= MAX_REQUEST_BYTES) {
            "Request exceeds max size ($MAX_REQUEST_BYTES bytes)"
        }
        return json
    }

    fun decodeRequest(content: String): Request? {
        if (content.encodeToByteArray().size > MAX_REQUEST_BYTES) return null
        val root = runCatching { CommonJson.parseToJsonElement(content) }.getOrNull() as? JsonObject ?: return null
        val version = (root[FIELD_VERSION] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        if (version != SCHEMA_VERSION) return null
        val fromSlot = (root[FIELD_FROM] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf(::isHex64)?.lowercase() ?: return null
        val toSlot = (root[FIELD_TO] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf(::isHex64)?.lowercase() ?: return null
        val roomId = (root[FIELD_ROOM_ID] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf(::isHex64)?.lowercase() ?: return null
        return Request(
            version = version,
            fromSlot = fromSlot,
            toSlot = toSlot,
            roomId = roomId,
        )
    }

    /**
     * Builds a bounded, cryptographically verified `group-signed-state-v1` snapshot for [chatRoomId]
     * from this device's stored `GroupSignedEvent` and `ConfederationEvent` rows, or returns `null`
     * if this device holds no verifiable group-signed records for the room.
     */
    suspend fun buildSnapshot(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
        fromSlot: HexKey,
        toSlot: HexKey,
        chatRoomId: HexKey,
        nowSeconds: Long = Clock.System.now().epochSeconds,
    ): Snapshot? {
        val normalizedRoomId = chatRoomId.lowercase()
        val normalizedFrom = fromSlot.lowercase()
        val normalizedTo = toSlot.lowercase()
        if (!isHex64(normalizedRoomId) || !isHex64(normalizedFrom) || !isHex64(normalizedTo)) return null

        val room = database.chatRoomDao().getChatRoomByIdIncludingDeleted(normalizedRoomId) ?: return null
        if (!room.userPublicKey.equals(ownerPublicKey, ignoreCase = true) ||
            room.deletedAt != null ||
            room.leftGroupAt != null
        ) {
            return null
        }

        // Priority 1: Latest verified GroupKeyStateEvent (lives under its ceremony room or this room).
        val keyStateEvent = GroupKeyStateManager.signedEventFor(database, normalizedRoomId)
            ?.takeIf { it.signerKeyId == null }
            ?.toEvent()
            ?.takeIf { verifyKeyStateEvent(it, normalizedRoomId) != null }

        val seenRoomEventIds = HashSet<String>()
        keyStateEvent?.id?.lowercase()?.let(seenRoomEventIds::add)

        val maxRoomMetadataAndPosts = (MAX_SNAPSHOT_EVENTS - (if (keyStateEvent != null) 1 else 0)).coerceAtLeast(0)

        // Priority 2: Verifiable room metadata (profile, relay lists, inbox key, subgroup certs).
        val priorityMetadata = ArrayList<Event>()
        fun addRoomEventCandidate(candidate: Event?) {
            if (candidate == null || priorityMetadata.size >= maxRoomMetadataAndPosts) return
            val id = candidate.id.lowercase()
            if (id in seenRoomEventIds) return
            if (!verifyRoomMetadataEvent(candidate, normalizedRoomId, nowSeconds)) return
            seenRoomEventIds += id
            priorityMetadata += candidate
        }

        val profileRows = database.groupSignedEventDao()
            .getByChatRoomIdAndKind(normalizedRoomId, MetadataEvent.KIND)
            .filter { it.signerKeyId == null }
        addRoomEventCandidate(
            newestVerifiedRoomEvent(profileRows, normalizedRoomId, nowSeconds) { row ->
                GroupNostrProfile.of(row, normalizedRoomId) != null
            },
        )

        for (relaySet in GroupRelaySet.entries) {
            val relayRows = database.groupSignedEventDao()
                .getByChatRoomIdAndKind(normalizedRoomId, relaySet.kind)
                .filter { it.signerKeyId == null }
            addRoomEventCandidate(
                newestVerifiedRoomEvent(relayRows, normalizedRoomId, nowSeconds) { row ->
                    GroupRelayList.of(row, normalizedRoomId, relaySet) != null
                },
            )
        }

        val inboxKeyRows = database.groupSignedEventDao()
            .getByChatRoomIdAndKind(normalizedRoomId, InboxAnnouncement.KEY_KIND)
            .filter { it.signerKeyId == null }
        addRoomEventCandidate(
            newestVerifiedInboxKey(inboxKeyRows, normalizedRoomId, nowSeconds),
        )

        val subgroupCertRows = database.groupSignedEventDao()
            .getByChatRoomIdAndKind(normalizedRoomId, SubgroupBirthCertificateEvent.KIND)
            .filter { it.signerKeyId == null }
        val seenSubgroups = HashSet<String>()
        var subgroupScanned = 0
        for (row in newestFirstRows(subgroupCertRows)) {
            if (priorityMetadata.size >= maxRoomMetadataAndPosts || subgroupScanned >= MAX_CANDIDATE_SCAN) break
            subgroupScanned++
            val event = row.toEvent()
            val subgroupId = SubgroupBirthCertificateEvent.parseSubgroupChatRoomId(event.tags)?.lowercase() ?: continue
            if (subgroupId in seenSubgroups) continue
            if (!SubgroupBirthCertificateEvent.certifies(event, subgroupId, normalizedRoomId)) continue
            seenSubgroups += subgroupId
            addRoomEventCandidate(event)
        }

        // Priority 2b: Verifiable confederation membership charters naming this room.
        val charterRows = database.confederationDao()
            .getChartersNaming(normalizedRoomId)
            .sortedWith(compareByDescending<ConfederationEvent> { it.eventCreatedAt }.thenBy { it.id })
        val charterCandidates = ArrayList<Event>()
        val seenConfederations = HashSet<String>()
        var charterScanned = 0
        for (row in charterRows) {
            if (charterCandidates.size >= MAX_SNAPSHOT_CHARTERS || charterScanned >= MAX_CHARTER_SCAN) break
            charterScanned++
            val event = row.toEvent()
            val charter = verifyCharterEvent(event, normalizedRoomId) ?: continue
            val confKey = charter.confederation.lowercase()
            if (seenConfederations.add(confKey)) {
                charterCandidates += event
            }
        }

        // Priority 3: Verifiable group posts, newest first, lazily verified and bounded by remaining budget.
        val postRows = database.groupSignedEventDao()
            .getByChatRoomIdAndKind(normalizedRoomId, TextNoteEvent.KIND)
            .filter { it.signerKeyId == null }
        val remainingPostSlots = (maxRoomMetadataAndPosts - priorityMetadata.size - charterCandidates.size).coerceAtLeast(0)
        val postCandidates = ArrayList<Event>()
        if (remainingPostSlots > 0) {
            var postScanned = 0
            for (row in newestFirstRows(postRows)) {
                if (postCandidates.size >= remainingPostSlots || postScanned >= MAX_CANDIDATE_SCAN) break
                postScanned++
                val event = row.toEvent()
                val id = event.id.lowercase()
                if (id in seenRoomEventIds) continue
                if (!verifyRoomMetadataEvent(event, normalizedRoomId, nowSeconds)) continue
                seenRoomEventIds += id
                postCandidates += event
            }
        }

        return packSnapshotWithinCaps(
            fromSlot = normalizedFrom,
            toSlot = normalizedTo,
            roomId = normalizedRoomId,
            keyState = keyStateEvent,
            priorityMetadata = priorityMetadata,
            charters = charterCandidates,
            posts = postCandidates,
        )
    }

    /**
     * Verifies and atomically imports [snapshot] into `GroupSignedEventDao`, `GroupKeyStateDao`
     * (via `GroupKeyStateManager.adopt`), and `ConfederationDao`.
     *
     * Fails closed on envelope mismatches, disallowed kinds, forged signatures, cross-room events,
     * and oversized payloads. Defers cleanly if the room has not been materialized yet.
     */
    suspend fun applySnapshot(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
        expectedFromSlot: HexKey,
        ownSlot: HexKey,
        snapshot: Snapshot,
        nowSeconds: Long = Clock.System.now().epochSeconds,
    ): ApplyOutcome {
        if (snapshot.version != SCHEMA_VERSION) {
            return ApplyOutcome.Rejected("Unsupported schema version ${snapshot.version}")
        }
        if (!snapshot.fromSlot.equals(expectedFromSlot, ignoreCase = true)) {
            return ApplyOutcome.Rejected("Snapshot sender slot mismatch")
        }
        if (!snapshot.toSlot.equals(ownSlot, ignoreCase = true)) {
            return ApplyOutcome.Rejected("Snapshot recipient slot mismatch")
        }
        val roomId = snapshot.roomId.lowercase()
        if (!isHex64(roomId)) {
            return ApplyOutcome.Rejected("Invalid snapshot room id")
        }
        if (snapshot.charters.size > MAX_SNAPSHOT_CHARTERS ||
            snapshot.totalEventCount == 0 ||
            snapshot.totalEventCount > MAX_SNAPSHOT_EVENTS
        ) {
            return ApplyOutcome.Rejected("Snapshot exceeds strict item caps")
        }

        val initialRoom = database.chatRoomDao().getChatRoomByIdIncludingDeleted(roomId)
            ?: return ApplyOutcome.DeferRoomNotReady
        if (!initialRoom.userPublicKey.equals(ownerPublicKey, ignoreCase = true) ||
            initialRoom.deletedAt != null ||
            initialRoom.leftGroupAt != null
        ) {
            return ApplyOutcome.Rejected("Room is not an active owned room")
        }

        var rejectedEvents = 0
        val seenIds = HashSet<String>()
        val verifiedRoomEvents = ArrayList<Event>()
        var verifiedKeyState: GroupKeyState? = null

        snapshot.keyState?.let { candidate ->
            val state = verifyKeyStateEvent(candidate, roomId)
            if (state != null) {
                verifiedKeyState = state
                seenIds += candidate.id.lowercase()
                verifiedRoomEvents += candidate
            } else {
                rejectedEvents++
                logger.w("Rejected forged or mismatched GroupKeyStateEvent ${candidate.id.take(8)}… for ${roomId.take(8)}…")
            }
        }

        for (candidate in snapshot.events) {
            val id = candidate.id.lowercase()
            if (id in seenIds) continue
            val valid = when (candidate.kind) {
                GroupKeyStateEvent.KIND -> {
                    val state = verifyKeyStateEvent(candidate, roomId)
                    if (state != null) {
                        if (verifiedKeyState == null || isNewerKeyState(state, verifiedKeyState)) {
                            verifiedKeyState = state
                        }
                        true
                    } else {
                        false
                    }
                }
                else -> verifyRoomMetadataEvent(candidate, roomId, nowSeconds)
            }
            if (valid) {
                seenIds += id
                verifiedRoomEvents += candidate
            } else {
                rejectedEvents++
                logger.w(
                    "Rejected unverifiable room event ${candidate.id.take(8)}… (kind=${candidate.kind}) " +
                        "for ${roomId.take(8)}…",
                )
            }
        }

        val verifiedCharters = ArrayList<Pair<Event, ConfederationCharterEvent.Charter>>()
        val seenCharterIds = HashSet<String>()
        for (candidate in snapshot.charters) {
            val id = candidate.id.lowercase()
            if (id in seenCharterIds) continue
            val parsed = verifyCharterEvent(candidate, roomId)
            if (parsed != null) {
                seenCharterIds += id
                verifiedCharters += candidate to parsed
            } else {
                rejectedEvents++
                logger.w("Rejected unverifiable confederation charter ${candidate.id.take(8)}… for ${roomId.take(8)}…")
            }
        }

        if (verifiedRoomEvents.isEmpty() && verifiedCharters.isEmpty()) {
            return ApplyOutcome.Rejected("No verifiable group-signed events in snapshot", rejectedEvents = rejectedEvents)
        }

        val effectiveDerivationPath = verifiedKeyState?.derivationPath
            ?: GroupKeyStateManager.keyStateFor(database, roomId)?.derivationPath

        return database.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                val liveRoom = database.chatRoomDao().getChatRoomByIdIncludingDeleted(roomId)
                    ?: return@immediateTransaction ApplyOutcome.DeferRoomNotReady
                if (!liveRoom.userPublicKey.equals(ownerPublicKey, ignoreCase = true) ||
                    liveRoom.deletedAt != null ||
                    liveRoom.leftGroupAt != null
                ) {
                    return@immediateTransaction ApplyOutcome.Rejected(
                        "Room is no longer an active owned room",
                        rejectedEvents = rejectedEvents,
                    )
                }

                if (verifiedRoomEvents.isNotEmpty()) {
                    database.groupSignedEventDao().recordAll(
                        verifiedRoomEvents.map { event ->
                            GroupSignedEvent.fromEvent(
                                event = event,
                                chatRoomId = roomId,
                                derivationPath = effectiveDerivationPath,
                                frostSigningSessionId = null,
                                signerKeyId = null,
                            )
                        },
                    )
                }

                val adopted = GroupKeyStateManager.adopt(database, roomId)

                var recordedCharters = 0
                for ((event, charter) in verifiedCharters) {
                    val inserted = database.confederationDao().record(
                        ConfederationEvent(
                            id = event.id,
                            kind = event.kind,
                            pubKey = event.pubKey,
                            proposalId = charter.id,
                            eventCreatedAt = event.createdAt,
                            eventJson = event.toJson(),
                        ),
                        invitees = charter.groups,
                    )
                    if (inserted) recordedCharters++
                }

                ApplyOutcome.Applied(
                    recordedRoomEvents = verifiedRoomEvents.size,
                    recordedCharters = recordedCharters,
                    adoptedKeyState = adopted != null,
                    rejectedEvents = rejectedEvents,
                )
            }
        }
    }

    internal fun fitsWithinSnapshotByteCap(json: String): Boolean =
        json.encodeToByteArray().size <= MAX_SNAPSHOT_BYTES &&
            ChronicleEvent.escapedByteSize(json) <= MAX_SNAPSHOT_BYTES

    private fun packSnapshotWithinCaps(
        fromSlot: HexKey,
        toSlot: HexKey,
        roomId: HexKey,
        keyState: Event?,
        priorityMetadata: List<Event>,
        charters: List<Event>,
        posts: List<Event>,
    ): Snapshot? {
        val baseJson = buildSnapshotJson(
            Snapshot(
                fromSlot = fromSlot,
                toSlot = toSlot,
                roomId = roomId,
            ),
        )
        var rawBytes = baseJson.encodeToByteArray().size
        var escapedBytes = ChronicleEvent.escapedByteSize(baseJson)
        var total = 0

        var chosenKeyState: Event? = null
        val chosenEvents = ArrayList<Event>()
        val chosenCharters = ArrayList<Event>()

        fun encodedEventSizes(event: Event): Pair<Int, Int> {
            val compact = CommonJson.parseToJsonElement(event.toJson()).toString()
            return compact.encodeToByteArray().size to ChronicleEvent.escapedByteSize(compact)
        }

        if (keyState != null && total < MAX_SNAPSHOT_EVENTS) {
            val keyPrefix = ",\"$FIELD_KEY_STATE\":"
            val (evRaw, evEsc) = encodedEventSizes(keyState)
            val addRaw = keyPrefix.encodeToByteArray().size + evRaw
            val addEsc = ChronicleEvent.escapedByteSize(keyPrefix) + evEsc
            if (rawBytes + addRaw <= MAX_SNAPSHOT_BYTES && escapedBytes + addEsc <= MAX_SNAPSHOT_BYTES) {
                chosenKeyState = keyState
                rawBytes += addRaw
                escapedBytes += addEsc
                total++
            }
        }

        fun tryAddTo(list: ArrayList<Event>, event: Event, maxListSize: Int = MAX_SNAPSHOT_EVENTS): Boolean {
            if (total >= MAX_SNAPSHOT_EVENTS || list.size >= maxListSize) return false
            val comma = if (list.isEmpty()) 0 else 1
            val (evRaw, evEsc) = encodedEventSizes(event)
            val addRaw = comma + evRaw
            val addEsc = comma + evEsc
            if (rawBytes + addRaw > MAX_SNAPSHOT_BYTES || escapedBytes + addEsc > MAX_SNAPSHOT_BYTES) {
                return false
            }
            list += event
            rawBytes += addRaw
            escapedBytes += addEsc
            total++
            return true
        }

        for (event in priorityMetadata) {
            tryAddTo(chosenEvents, event)
        }

        for (charter in charters) {
            tryAddTo(chosenCharters, charter, MAX_SNAPSHOT_CHARTERS)
        }

        for (post in posts) {
            tryAddTo(chosenEvents, post)
        }

        if (total == 0) return null

        val snapshot = Snapshot(
            fromSlot = fromSlot,
            toSlot = toSlot,
            roomId = roomId,
            keyState = chosenKeyState,
            events = chosenEvents,
            charters = chosenCharters,
        )
        return snapshot.takeIf { fitsWithinSnapshotByteCap(buildSnapshotJson(it)) }
    }

    private fun newestFirstRows(rows: List<GroupSignedEvent>): List<GroupSignedEvent> =
        rows.sortedWith(compareByDescending<GroupSignedEvent> { it.createdAt }.thenBy { it.id })

    private fun newestVerifiedRoomEvent(
        rows: List<GroupSignedEvent>,
        roomId: HexKey,
        nowSeconds: Long,
        predicate: (GroupSignedEvent) -> Boolean,
    ): Event? {
        var scanned = 0
        for (row in newestFirstRows(rows)) {
            if (scanned >= MAX_CANDIDATE_SCAN) break
            scanned++
            val event = row.toEvent()
            if (verifyRoomMetadataEvent(event, roomId, nowSeconds) && predicate(row)) {
                return event
            }
        }
        return null
    }

    private fun newestVerifiedInboxKey(
        rows: List<GroupSignedEvent>,
        roomId: HexKey,
        nowSeconds: Long,
    ): Event? {
        var scanned = 0
        for (row in newestFirstRows(rows)) {
            if (scanned >= MAX_CANDIDATE_SCAN) break
            scanned++
            val event = row.toEvent()
            if (InboxAnnouncement.overFutureSkew(event.createdAt, nowSeconds)) continue
            if (GroupKeyStateEvent.isSignedByRoom(event, roomId) && InboxAnnouncement.groupKeyOf(event) != null) {
                return event
            }
        }
        return null
    }

    private fun buildSnapshotJson(snapshot: Snapshot): String = buildJsonObject {
        put(FIELD_VERSION, snapshot.version)
        put(FIELD_FROM, snapshot.fromSlot.lowercase())
        put(FIELD_TO, snapshot.toSlot.lowercase())
        put(FIELD_ROOM_ID, snapshot.roomId.lowercase())
        if (snapshot.keyState != null) {
            put(FIELD_KEY_STATE, CommonJson.parseToJsonElement(snapshot.keyState.toJson()))
        }
        put(
            FIELD_EVENTS,
            buildJsonArray {
                snapshot.events.forEach { add(CommonJson.parseToJsonElement(it.toJson())) }
            },
        )
        put(
            FIELD_CHARTERS,
            buildJsonArray {
                snapshot.charters.forEach { add(CommonJson.parseToJsonElement(it.toJson())) }
            },
        )
    }.toString()

    private fun decodeEventArray(element: JsonElement?): List<Event>? {
        if (element == null || element is JsonNull) return emptyList()
        val array = element as? JsonArray ?: return null
        if (array.size > MAX_SNAPSHOT_EVENTS) return null
        return array.map { item ->
            val obj = item as? JsonObject ?: return null
            Event.fromJsonOrNull(obj.toString()) ?: return null
        }
    }

    private fun verifyKeyStateEvent(event: Event, roomId: HexKey): GroupKeyState? {
        if (event.kind != GroupKeyStateEvent.KIND) return null
        val namedRoom = GroupKeyStateEvent.parseChatRoomId(event.tags) ?: return null
        if (!namedRoom.equals(roomId, ignoreCase = true)) return null
        if (!GroupKeyStateEvent.isSignedByRoom(event, roomId)) return null
        val state = GroupKeyStateManager.stateFrom(roomId, event)?.keyState ?: return null
        if (!state.chatRoomId.equals(roomId, ignoreCase = true)) return null
        return state
    }

    private fun verifyRoomMetadataEvent(event: Event, roomId: HexKey, nowSeconds: Long): Boolean {
        if (event.kind !in ALLOWLISTED_ROOM_EVENT_KINDS || event.kind == GroupKeyStateEvent.KIND) return false
        if (!GroupKeyStateEvent.isSignedByRoom(event, roomId)) return false
        val row = GroupSignedEvent.fromEvent(event, chatRoomId = roomId)
        return when (event.kind) {
            MetadataEvent.KIND -> GroupNostrProfile.of(row, roomId) != null
            TextNoteEvent.KIND -> GroupPost.of(row, roomId) != null && event.content.isNotBlank()
            SubgroupBirthCertificateEvent.KIND -> {
                val subgroupId = SubgroupBirthCertificateEvent.parseSubgroupChatRoomId(event.tags) ?: return false
                SubgroupBirthCertificateEvent.certifies(event, subgroupId, roomId)
            }
            InboxAnnouncement.KEY_KIND ->
                InboxAnnouncement.groupKeyOf(event) != null &&
                    !InboxAnnouncement.overFutureSkew(event.createdAt, nowSeconds)
            in GroupRelaySet.KINDS -> {
                val set = GroupRelaySet.ofKind(event.kind) ?: return false
                GroupRelayList.of(row, roomId, set) != null
            }
            else -> false
        }
    }

    private fun verifyCharterEvent(event: Event, roomId: HexKey): ConfederationCharterEvent.Charter? {
        if (event.kind != ConfederationCharterEvent.KIND) return null
        if (!GroupKeyStateEvent.isSignedByRoom(event, event.pubKey)) return null
        val charter = ConfederationCharterEvent.parse(event) ?: return null
        if (charter.groups.none { it.equals(roomId, ignoreCase = true) }) return null
        return charter
    }

    private fun isNewerKeyState(candidate: GroupKeyState, current: GroupKeyState): Boolean {
        val candidateGen = candidate.generation ?: 0
        val currentGen = current.generation ?: 0
        if (candidateGen != currentGen) return candidateGen > currentGen
        return candidate.announcedAt > current.announcedAt
    }
}
