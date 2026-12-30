package mobi.giza.compose.managers

import com.vitorpamplona.crypto.sha2.sha256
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
 * Device-group FROST share custody tracking (`frost-custody-v1`) and D4-C unlink rotation
 * obligation management.
 *
 * Anti-lock-in invariants:
 * - Custody is stored as `custodians: Set<HexKey>` (device slots) per `dkgSessionId`.
 *   Under D1-A each set has size 1 (the single custody anchor), so upgrading later to D1-B
 *   (opt-in multi-device share sync) or D1-C (movable anchor handoff) requires zero migration.
 * - All wire payloads are explicitly versioned (`frost-custody-v1`) and carry public metadata
 *   only; secret shares and signing nonces NEVER cross the wire.
 * - Each device may only advertise or retract custody for its own MLS-authenticated `senderSlot`,
 *   preventing a sibling from spoofing or stripping another device's custody record.
 */
object DeviceGroupFrostCustody {
    /** Custom Device Group inner event kind (inside `KindRegistry` library band `30370..30439`). */
    const val FROST_CUSTODY_KIND: Kind = 30431

    /** Version identifier for custody advertisements inside the encrypted Device Group. */
    const val PAYLOAD_VERSION: String = "frost-custody-v1"

    private const val STORE_BLOB_VERSION: Int = 1
    internal const val MAX_CUSTODY_ENTRIES: Int = 512
    private const val MAX_CUSTODIANS_PER_ROOM: Int = 32
    private const val MAX_ROTATION_OBLIGATIONS: Int = 512
    private const val MAX_REVISION_SLOTS: Int = 128
    private const val MAX_GENERATION: Int = 1_000_000
    private const val MAX_ROOM_NAME_BYTES: Int = 128
    private const val MAX_DEVICE_LABEL_BYTES: Int = 128

    private val wireJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal data class LocalShareHolding(
        val dkgSessionId: String,
        val chatRoomId: String,
        val roomName: String,
        val generation: Int,
    )

    @Serializable
    internal data class WireCustodyEntry(
        val dkgSessionId: String,
        val chatRoomId: String,
        val roomName: String = "",
        val custodians: List<String>,
        val generation: Int = 0,
    )

    @Serializable
    internal data class WireCustodyAdvertisement(
        val version: String = PAYLOAD_VERSION,
        val senderSlot: String,
        val revision: Long,
        val advertisedAt: Long,
        val entries: List<WireCustodyEntry> = emptyList(),
    )

    internal fun encodeAdvertisement(ad: WireCustodyAdvertisement): String =
        wireJson.encodeToString(ad)

    internal fun parseAdvertisement(content: String): WireCustodyAdvertisement? {
        val parsed = runCatching {
            wireJson.decodeFromString<WireCustodyAdvertisement>(content)
        }.getOrNull() ?: return null
        if (parsed.version != PAYLOAD_VERSION) return null
        if (!DeviceGroupHistoryPolicy.isHex64(parsed.senderSlot)) return null
        if (parsed.revision <= 0L || parsed.advertisedAt <= 0L) return null
        if (parsed.entries.size > MAX_CUSTODY_ENTRIES) return null
        val seenKeys = HashSet<String>(parsed.entries.size)
        for (entry in parsed.entries) {
            if (entry.dkgSessionId.isBlank() || entry.chatRoomId.isBlank()) return null
            if (entry.generation !in 0..MAX_GENERATION) return null
            if (entry.custodians.size > MAX_CUSTODIANS_PER_ROOM) return null
            if (entry.custodians.any { !DeviceGroupHistoryPolicy.isHex64(it) }) return null
            if (!seenKeys.add(entry.dkgSessionId)) return null
        }
        return parsed
    }

    /**
     * Scans this device's local database for completed ceremony keys that hold an active
     * signable FROST share. Never exposes raw secret share material.
     */
    internal suspend fun scanLocalShareHoldings(
        database: GizaDatabase,
        ownerPublicKey: HexKey,
    ): List<LocalShareHolding> {
        val normalizedOwner = ownerPublicKey.lowercase()
        val keySessions = database.dkgSessionDao().getKeyHoldingSessions(normalizedOwner)
        if (keySessions.isEmpty()) return emptyList()
        val rooms = database.chatRoomDao().getChatRoomListByUserPublicKey(normalizedOwner)
        val holdings = LinkedHashMap<String, LocalShareHolding>()
        for (key in keySessions) {
            if (!key.userPublicKey.equals(normalizedOwner, ignoreCase = true)) continue
            if (key.stage != DkgRitualStage.COMPLETE) continue
            if (!ShareGenerations.canSign(database, key)) continue
            val activeShares = ShareGenerations.active(database, key)
            if (activeShares.secretShare == null || activeShares.signerIds[key.userPublicKey] == null) continue

            val matchedRoom = rooms.firstOrNull { room ->
                FrostSigningManager.isRoomCeremonyKey(database, room.chatRoom.id, key)
            }
            val chatRoomId = matchedRoom?.chatRoom?.id
                ?: key.thresholdPublicKey?.let { tpk ->
                    runCatching { SharedKeyDerivation.marmotGroupId(tpk) }.getOrNull()
                }
                ?: key.chatRoomId
            val roomName = boundedUtf8(
                matchedRoom?.chatRoom?.subject?.takeIf { it.isNotBlank() } ?: chatRoomId.take(12),
                MAX_ROOM_NAME_BYTES,
            )
            holdings[key.id] = LocalShareHolding(
                dkgSessionId = key.id,
                chatRoomId = chatRoomId,
                roomName = roomName,
                generation = activeShares.generation,
            )
        }
        return holdings.values.sortedBy { it.dkgSessionId }
    }

    /**
     * Reconciles this device's locally held shares into [state] for [ownSlot], returning the
     * updated state and whether anything changed. Auto-clears any rotation obligation whose
     * local active generation has advanced beyond `baseGeneration`.
     */
    internal fun reconcileLocalHoldings(
        state: FrostCustodyStoreState,
        ownSlot: HexKey,
        localHoldings: List<LocalShareHolding>,
        now: Long,
    ): Pair<FrostCustodyStoreState, Boolean> {
        val normalizedOwn = ownSlot.lowercase()
        val byKey = localHoldings.associateBy { it.dkgSessionId }
        val nextRecords = LinkedHashMap<String, FrostCustodyRecord>()

        // Retain/update existing records, adjusting only ownSlot membership.
        for ((dkgId, existing) in state.records) {
            val local = byKey[dkgId]
            val updatedCustodians = if (local != null) {
                existing.custodians + normalizedOwn
            } else {
                existing.custodians - normalizedOwn
            }
            if (updatedCustodians.isNotEmpty()) {
                nextRecords[dkgId] = if (local != null) {
                    existing.copy(
                        chatRoomId = local.chatRoomId,
                        roomName = local.roomName.ifBlank { existing.roomName },
                        custodians = updatedCustodians,
                        generation = local.generation.coerceIn(0, MAX_GENERATION),
                        updatedAt = if (
                            normalizedOwn !in existing.custodians ||
                            local.generation != existing.generation ||
                            local.chatRoomId != existing.chatRoomId ||
                            (local.roomName.isNotBlank() && local.roomName != existing.roomName)
                        ) now else existing.updatedAt,
                    )
                } else {
                    existing.copy(
                        custodians = updatedCustodians,
                        updatedAt = if (normalizedOwn in existing.custodians) now else existing.updatedAt,
                    )
                }
            }
        }

        // Add newly discovered local holdings not yet in state.records.
        for (local in localHoldings) {
            if (local.dkgSessionId !in nextRecords) {
                nextRecords[local.dkgSessionId] = FrostCustodyRecord(
                    dkgSessionId = local.dkgSessionId,
                    chatRoomId = local.chatRoomId,
                    roomName = local.roomName,
                    custodians = setOf(normalizedOwn),
                    generation = local.generation.coerceIn(0, MAX_GENERATION),
                    updatedAt = now,
                )
            }
        }

        // Enforce store capacity while always prioritizing locally held shares, then existing
        // custodian records, before any newly discovered remote-only entries.
        val boundedRecords = capRecords(
            records = nextRecords,
            normalizedOwn = normalizedOwn,
            preservedKeys = state.records.keys,
        )

        // Auto-clear obligations ONLY on locally verified active share generation advancement.
        val nextObligations = LinkedHashMap<String, FrostShareRotationObligation>()
        for ((dkgId, obligation) in state.rotationObligations) {
            val local = byKey[dkgId]
            if (local != null && local.generation > obligation.baseGeneration) {
                continue
            }
            nextObligations[dkgId] = obligation
        }

        val updated = state.copy(
            records = boundedRecords,
            rotationObligations = nextObligations,
        )
        val changed = updated.records != state.records || updated.rotationObligations != state.rotationObligations
        return updated to changed
    }

    /**
     * Builds a `frost-custody-v1` advertisement for [ownSlot]'s locally held shares when the
     * custody fingerprint (including active sibling roster slots so newly linked siblings receive
     * custody automatically) changed since the last advertisement, or when [force] is true.
     */
    internal fun buildAdvertisementIfChanged(
        state: FrostCustodyStoreState,
        ownSlot: HexKey,
        now: Long,
        rosterSlots: Set<HexKey> = emptySet(),
        force: Boolean = false,
    ): Pair<FrostCustodyStoreState, WireCustodyAdvertisement?> {
        val normalizedOwn = ownSlot.lowercase()
        val ownEntries = state.records.values
            .filter { normalizedOwn in it.custodians }
            .sortedBy { it.dkgSessionId }
            .take(MAX_CUSTODY_ENTRIES)
            .map { record ->
                WireCustodyEntry(
                    dkgSessionId = record.dkgSessionId,
                    chatRoomId = record.chatRoomId,
                    roomName = boundedUtf8(record.roomName, MAX_ROOM_NAME_BYTES),
                    custodians = listOf(normalizedOwn),
                    generation = record.generation.coerceIn(0, MAX_GENERATION),
                )
            }
        val siblingSlots = rosterSlots
            .map { it.lowercase() }
            .filter { it != normalizedOwn }
            .sorted()
        val fingerprint = fingerprintFor(normalizedOwn, ownEntries, siblingSlots)
        if (!force && fingerprint == state.lastAdvertisedFingerprint) {
            return state to null
        }
        val nextRevision = state.ownRevision + 1L
        val ad = WireCustodyAdvertisement(
            version = PAYLOAD_VERSION,
            senderSlot = normalizedOwn,
            revision = nextRevision,
            advertisedAt = now,
            entries = ownEntries,
        )
        val nextState = state.copy(
            ownRevision = nextRevision,
            lastAdvertisedFingerprint = fingerprint,
        )
        return nextState to ad
    }

    /**
     * Applies an authenticated inbound `frost-custody-v1` advertisement from [authenticatedSenderSlot].
     * Returns null when rejected (stale revision, mismatched sender, or untrusted roster status).
     *
     * Security invariants:
     * - Self-scoped custody: the sender may ONLY claim or release its own slot in `custodians`.
     * - Metadata integrity: a remote sibling may NEVER overwrite `chatRoomId`, `roomName`, or
     *   `generation` of a record held locally or already backed by another custodian.
     * - Unverified sibling claims NEVER clear local compromised/retired rotation obligations;
     *   obligations clear only on locally verified active share rotation or explicit user dismissal.
     */
    internal fun applyInboundAdvertisement(
        state: FrostCustodyStoreState,
        advertisement: WireCustodyAdvertisement,
        authenticatedSenderSlot: HexKey,
        roster: DeviceRosterV1,
        ownSlot: HexKey,
        now: Long,
    ): FrostCustodyStoreState? {
        val sender = authenticatedSenderSlot.lowercase()
        val normalizedOwn = ownSlot.lowercase()
        if (sender == normalizedOwn) return null
        if (!advertisement.senderSlot.equals(sender, ignoreCase = true)) return null
        val rosterEntry = roster.device(sender) ?: return null
        if (rosterEntry.status != DeviceStatusV1.ACTIVE && rosterEntry.status != DeviceStatusV1.INACTIVE) {
            return null
        }
        val previousRevision = state.revisionBySlot[sender] ?: 0L
        if (advertisement.revision <= previousRevision) {
            return null
        }

        val advertisedForSender = LinkedHashMap<String, WireCustodyEntry>()
        for (entry in advertisement.entries) {
            if (entry.generation !in 0..MAX_GENERATION) continue
            val claimsSelf = entry.custodians.any { it.equals(sender, ignoreCase = true) }
            if (claimsSelf) {
                advertisedForSender[entry.dkgSessionId] = entry
            }
        }

        val nextRecords = LinkedHashMap<String, FrostCustodyRecord>()
        for ((dkgId, existing) in state.records) {
            val rawIncoming = advertisedForSender[dkgId]
            // Reject conflicting chatRoomId claims against an already known ceremony record.
            val incoming = rawIncoming?.takeIf { it.chatRoomId == existing.chatRoomId }
            val updatedCustodians = if (incoming != null) {
                existing.custodians + sender
            } else {
                existing.custodians - sender
            }
            if (updatedCustodians.isNotEmpty()) {
                val otherCustodiansPresent = (existing.custodians - sender).isNotEmpty()
                val locallyHeld = normalizedOwn in existing.custodians
                nextRecords[dkgId] = if (incoming != null) {
                    if (locallyHeld || otherCustodiansPresent) {
                        // Preserve locally verified / existing shared metadata; only add sender slot.
                        existing.copy(
                            custodians = updatedCustodians,
                            updatedAt = if (sender !in existing.custodians) now else existing.updatedAt,
                        )
                    } else {
                        existing.copy(
                            roomName = boundedUtf8(incoming.roomName, MAX_ROOM_NAME_BYTES).ifBlank { existing.roomName },
                            custodians = updatedCustodians,
                            generation = incoming.generation.coerceIn(0, MAX_GENERATION),
                            updatedAt = now,
                        )
                    }
                } else {
                    existing.copy(
                        custodians = updatedCustodians,
                        updatedAt = if (sender in existing.custodians) now else existing.updatedAt,
                    )
                }
            }
        }
        // Admit brand-new remote claims ONLY while capacity remains so a flooding sibling can
        // never evict existing custodian records needed for D4-C compromised-unlink tracking.
        for ((dkgId, incoming) in advertisedForSender) {
            if (dkgId !in nextRecords && nextRecords.size < MAX_CUSTODY_ENTRIES) {
                nextRecords[dkgId] = FrostCustodyRecord(
                    dkgSessionId = dkgId,
                    chatRoomId = incoming.chatRoomId,
                    roomName = boundedUtf8(incoming.roomName, MAX_ROOM_NAME_BYTES).ifBlank { incoming.chatRoomId.take(12) },
                    custodians = setOf(sender),
                    generation = incoming.generation.coerceIn(0, MAX_GENERATION),
                    updatedAt = now,
                )
            }
        }

        val boundedRecords = capRecords(
            records = nextRecords,
            normalizedOwn = normalizedOwn,
            preservedKeys = state.records.keys,
        )

        val nextRevisions = LinkedHashMap(state.revisionBySlot)
        nextRevisions[sender] = advertisement.revision

        return state.copy(
            records = boundedRecords,
            revisionBySlot = nextRevisions,
            // Never clear rotation obligations on an unverified remote sibling claim.
            rotationObligations = state.rotationObligations,
        )
    }

    /**
     * Applies D4-C unlink consequences for [removedSlot]:
     * - Strips [removedSlot] from every custody record.
     * - If [removedSlot] held shares in 1+ rooms, records a [FrostShareRotationObligation] per
     *   affected room with urgency determined by [reason].
     */
    internal fun flagUnlinkedCustodian(
        state: FrostCustodyStoreState,
        removedSlot: HexKey,
        removedDeviceLabel: String,
        reason: DeviceUnlinkReason,
        now: Long,
    ): FrostCustodyStoreState {
        val targetSlot = removedSlot.lowercase()
        val affected = state.records.values.filter { targetSlot in it.custodians }
        if (affected.isEmpty()) {
            return state
        }
        val urgency = when (reason) {
            DeviceUnlinkReason.LOST_OR_COMPROMISED -> FrostRotationUrgency.URGENT_COMPROMISED
            DeviceUnlinkReason.RETIRED_AND_WIPED,
            DeviceUnlinkReason.THIN_DEVICE -> FrostRotationUrgency.RECOMMENDED_RETIRED
        }
        val boundedLabel = boundedUtf8(removedDeviceLabel.ifBlank { targetSlot.take(8) }, MAX_DEVICE_LABEL_BYTES)

        val nextRecords = LinkedHashMap<String, FrostCustodyRecord>()
        for ((dkgId, record) in state.records) {
            val remaining = record.custodians - targetSlot
            if (remaining.isNotEmpty()) {
                nextRecords[dkgId] = record.copy(
                    custodians = remaining,
                    updatedAt = if (targetSlot in record.custodians) now else record.updatedAt,
                )
            }
        }

        val nextObligations = LinkedHashMap(state.rotationObligations)
        for (record in affected) {
            val existing = nextObligations[record.dkgSessionId]
            // Never downgrade an existing URGENT_COMPROMISED obligation to RECOMMENDED_RETIRED.
            val effectiveUrgency = if (existing?.urgency == FrostRotationUrgency.URGENT_COMPROMISED) {
                FrostRotationUrgency.URGENT_COMPROMISED
            } else {
                urgency
            }
            nextObligations[record.dkgSessionId] = FrostShareRotationObligation(
                dkgSessionId = record.dkgSessionId,
                chatRoomId = record.chatRoomId,
                roomName = record.roomName.ifBlank { record.chatRoomId.take(12) },
                removedSlot = targetSlot,
                removedDeviceLabel = boundedLabel,
                urgency = effectiveUrgency,
                flaggedAt = now,
                baseGeneration = record.generation,
            )
        }

        return state.copy(
            records = nextRecords,
            rotationObligations = nextObligations,
        )
    }

    /** Removes departed slots (no longer in the committed roster) from live custody sets. */
    internal fun pruneDepartedSlots(
        state: FrostCustodyStoreState,
        rosterSlots: Set<HexKey>,
        now: Long,
    ): FrostCustodyStoreState {
        val normalizedRoster = rosterSlots.mapTo(HashSet()) { it.lowercase() }
        var changed = false
        val nextRecords = LinkedHashMap<String, FrostCustodyRecord>()
        for ((dkgId, record) in state.records) {
            val retained = record.custodians.filterTo(LinkedHashSet()) { it in normalizedRoster }
            if (retained.size != record.custodians.size) {
                changed = true
            }
            if (retained.isNotEmpty()) {
                nextRecords[dkgId] = if (retained.size != record.custodians.size) {
                    record.copy(custodians = retained, updatedAt = now)
                } else {
                    record
                }
            }
        }
        val nextRevisions = state.revisionBySlot.filterKeys { it in normalizedRoster }
        if (nextRevisions.size != state.revisionBySlot.size) {
            changed = true
        }
        return if (changed) {
            state.copy(records = nextRecords, revisionBySlot = nextRevisions)
        } else {
            state
        }
    }

    internal fun dismissRotationObligation(
        state: FrostCustodyStoreState,
        dkgSessionId: String,
    ): Pair<FrostCustodyStoreState, Boolean> {
        if (dkgSessionId !in state.rotationObligations) return state to false
        val next = LinkedHashMap(state.rotationObligations)
        next.remove(dkgSessionId)
        return state.copy(rotationObligations = next) to true
    }

    internal fun roomsForSlot(state: FrostCustodyStoreState, slot: HexKey): List<FrostCustodyRoomSummary> {
        val normalized = slot.lowercase()
        return state.records.values
            .filter { normalized in it.custodians }
            .sortedBy { it.roomName.lowercase() }
            .map { it.toSummary() }
    }

    internal fun allRoomSummaries(state: FrostCustodyStoreState): List<FrostCustodyRoomSummary> =
        state.records.values
            .sortedBy { it.roomName.lowercase() }
            .map { it.toSummary() }

    private fun FrostCustodyRecord.toSummary(): FrostCustodyRoomSummary = FrostCustodyRoomSummary(
        dkgSessionId = dkgSessionId,
        chatRoomId = chatRoomId,
        roomName = roomName,
        custodians = custodians,
        generation = generation,
    )

    private fun capRecords(
        records: Map<String, FrostCustodyRecord>,
        normalizedOwn: HexKey,
        preservedKeys: Set<String> = emptySet(),
    ): Map<String, FrostCustodyRecord> {
        if (records.size <= MAX_CUSTODY_ENTRIES) return records
        val capped = LinkedHashMap<String, FrostCustodyRecord>(MAX_CUSTODY_ENTRIES)
        // 1. Always retain locally held shares first so remote claims can never evict local custody.
        records.values
            .filter { normalizedOwn in it.custodians }
            .sortedBy { it.dkgSessionId }
            .take(MAX_CUSTODY_ENTRIES)
            .forEach { capped[it.dkgSessionId] = it }
        // 2. Preserve already-known remote custodian records before admitting newly claimed entries
        //    so a sibling flooding 512 newer claims cannot evict an existing custodian record.
        val afterLocal = MAX_CUSTODY_ENTRIES - capped.size
        if (afterLocal > 0 && preservedKeys.isNotEmpty()) {
            records.values
                .filter { it.dkgSessionId !in capped && it.dkgSessionId in preservedKeys }
                .sortedBy { it.dkgSessionId }
                .take(afterLocal)
                .forEach { capped[it.dkgSessionId] = it }
        }
        // 3. Only use any leftover capacity for newly admitted remote-only entries.
        val remaining = MAX_CUSTODY_ENTRIES - capped.size
        if (remaining > 0) {
            records.values
                .filter { it.dkgSessionId !in capped }
                .sortedWith(
                    compareByDescending<FrostCustodyRecord> { it.updatedAt }
                        .thenBy { it.dkgSessionId },
                )
                .take(remaining)
                .forEach { capped[it.dkgSessionId] = it }
        }
        return capped
    }

    private fun fingerprintFor(
        ownSlot: HexKey,
        entries: List<WireCustodyEntry>,
        siblingSlots: List<HexKey>,
    ): String {
        val canonical = buildString {
            append(PAYLOAD_VERSION)
            append('\u0000')
            append(ownSlot)
            for (slot in siblingSlots) {
                append('\u0001')
                append(slot)
            }
            for (entry in entries) {
                append('\u0000')
                append(entry.dkgSessionId)
                append('|')
                append(entry.chatRoomId)
                append('|')
                append(entry.roomName)
                append('|')
                append(entry.generation)
            }
        }
        return sha256(canonical.encodeToByteArray()).toHexKey()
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

    internal fun encodeStoreState(state: FrostCustodyStoreState): ByteArray {
        require(state.records.size <= MAX_CUSTODY_ENTRIES) {
            "Too many FROST custody records: ${state.records.size}"
        }
        require(state.revisionBySlot.size <= MAX_REVISION_SLOTS) {
            "Too many FROST custody revision entries: ${state.revisionBySlot.size}"
        }
        require(state.rotationObligations.size <= MAX_ROTATION_OBLIGATIONS) {
            "Too many FROST rotation obligations: ${state.rotationObligations.size}"
        }
        val writer = TlsWriter()
        writer.putUint16(STORE_BLOB_VERSION)
        writer.putUint64(state.ownRevision)
        writer.putOpaque2(state.lastAdvertisedFingerprint.encodeToByteArray())

        val sortedRecords = state.records.values.sortedBy { it.dkgSessionId }
        writer.putUint32(sortedRecords.size.toLong())
        for (record in sortedRecords) {
            writer.putOpaque2(record.dkgSessionId.encodeToByteArray())
            writer.putOpaque2(record.chatRoomId.encodeToByteArray())
            writer.putOpaque2(boundedUtf8(record.roomName, MAX_ROOM_NAME_BYTES).encodeToByteArray())
            writer.putUint32(record.generation.toLong())
            writer.putUint64(record.updatedAt)
            val sortedCustodians = record.custodians.map { it.lowercase() }.distinct().sorted()
            require(sortedCustodians.size <= MAX_CUSTODIANS_PER_ROOM) {
                "Too many custodians for ${record.dkgSessionId}: ${sortedCustodians.size}"
            }
            writer.putUint16(sortedCustodians.size)
            for (slot in sortedCustodians) {
                require(DeviceGroupHistoryPolicy.isHex64(slot)) { "Invalid custodian slot: $slot" }
                writer.putOpaque2(slot.encodeToByteArray())
            }
        }

        val sortedRevisions = state.revisionBySlot.entries.sortedBy { it.key.lowercase() }
        writer.putUint32(sortedRevisions.size.toLong())
        for ((slot, rev) in sortedRevisions) {
            val normalizedSlot = slot.lowercase()
            require(DeviceGroupHistoryPolicy.isHex64(normalizedSlot)) { "Invalid revision slot: $slot" }
            writer.putOpaque2(normalizedSlot.encodeToByteArray())
            writer.putUint64(rev)
        }

        val sortedObligations = state.rotationObligations.values.sortedBy { it.dkgSessionId }
        writer.putUint32(sortedObligations.size.toLong())
        for (obligation in sortedObligations) {
            writer.putOpaque2(obligation.dkgSessionId.encodeToByteArray())
            writer.putOpaque2(obligation.chatRoomId.encodeToByteArray())
            writer.putOpaque2(boundedUtf8(obligation.roomName, MAX_ROOM_NAME_BYTES).encodeToByteArray())
            writer.putOpaque2(obligation.removedSlot.lowercase().encodeToByteArray())
            writer.putOpaque2(boundedUtf8(obligation.removedDeviceLabel, MAX_DEVICE_LABEL_BYTES).encodeToByteArray())
            writer.putUint8(
                when (obligation.urgency) {
                    FrostRotationUrgency.RECOMMENDED_RETIRED -> 1
                    FrostRotationUrgency.URGENT_COMPROMISED -> 2
                },
            )
            writer.putUint64(obligation.flaggedAt)
            writer.putUint32(obligation.baseGeneration.toLong())
        }

        return writer.toByteArray().also {
            require(it.size <= DeviceGroupStores.MAX_SNAPSHOT_BYTES) {
                "FROST custody state exceeds maximum blob size: ${it.size}"
            }
        }
    }

    internal fun decodeStoreState(bytes: ByteArray): FrostCustodyStoreState {
        require(bytes.size <= DeviceGroupStores.MAX_SNAPSHOT_BYTES) {
            "FROST custody state exceeds maximum blob size: ${bytes.size}"
        }
        val reader = TlsReader(bytes)
        val version = reader.readUint16()
        require(version == STORE_BLOB_VERSION) { "Unsupported FROST custody blob version: $version" }
        val ownRevision = reader.readUint64()
        val lastFingerprint = reader.readOpaque2().decodeToString()

        val recordCount = reader.readUint32().toInt()
        require(recordCount in 0..MAX_CUSTODY_ENTRIES) { "Invalid FROST custody record count: $recordCount" }
        val records = LinkedHashMap<String, FrostCustodyRecord>(recordCount)
        repeat(recordCount) {
            val dkgSessionId = reader.readOpaque2().decodeToString()
            val chatRoomId = reader.readOpaque2().decodeToString()
            val roomName = reader.readOpaque2().decodeToString()
            val generation = reader.readUint32().toInt()
            require(generation in 0..MAX_GENERATION) { "Invalid FROST custody generation: $generation" }
            val updatedAt = reader.readUint64()
            val custodianCount = reader.readUint16()
            require(custodianCount in 0..MAX_CUSTODIANS_PER_ROOM) { "Invalid custodian count: $custodianCount" }
            val custodians = LinkedHashSet<HexKey>(custodianCount)
            repeat(custodianCount) {
                val slot = reader.readOpaque2().decodeToString().lowercase()
                require(DeviceGroupHistoryPolicy.isHex64(slot)) { "Invalid custodian slot: $slot" }
                custodians += slot
            }
            require(dkgSessionId.isNotBlank() && chatRoomId.isNotBlank()) { "Empty FROST custody key/room id" }
            if (custodians.isNotEmpty()) {
                records[dkgSessionId] = FrostCustodyRecord(
                    dkgSessionId = dkgSessionId,
                    chatRoomId = chatRoomId,
                    roomName = roomName,
                    custodians = custodians,
                    generation = generation,
                    updatedAt = updatedAt,
                )
            }
        }

        val revCount = reader.readUint32().toInt()
        require(revCount in 0..MAX_REVISION_SLOTS) { "Invalid FROST custody revision count: $revCount" }
        val revisionBySlot = LinkedHashMap<HexKey, Long>(revCount)
        repeat(revCount) {
            val slot = reader.readOpaque2().decodeToString().lowercase()
            val rev = reader.readUint64()
            require(DeviceGroupHistoryPolicy.isHex64(slot)) { "Invalid revision slot: $slot" }
            revisionBySlot[slot] = maxOf(revisionBySlot[slot] ?: 0L, rev)
        }

        val obligationCount = reader.readUint32().toInt()
        require(obligationCount in 0..MAX_ROTATION_OBLIGATIONS) {
            "Invalid FROST rotation obligation count: $obligationCount"
        }
        val rotationObligations = LinkedHashMap<String, FrostShareRotationObligation>(obligationCount)
        repeat(obligationCount) {
            val dkgSessionId = reader.readOpaque2().decodeToString()
            val chatRoomId = reader.readOpaque2().decodeToString()
            val roomName = reader.readOpaque2().decodeToString()
            val removedSlot = reader.readOpaque2().decodeToString().lowercase()
            val removedLabel = reader.readOpaque2().decodeToString()
            val urgency = when (val code = reader.readUint8()) {
                1 -> FrostRotationUrgency.RECOMMENDED_RETIRED
                2 -> FrostRotationUrgency.URGENT_COMPROMISED
                else -> throw IllegalArgumentException("Unsupported FROST rotation urgency: $code")
            }
            val flaggedAt = reader.readUint64()
            val baseGeneration = reader.readUint32().toInt()
            require(dkgSessionId.isNotBlank() && chatRoomId.isNotBlank()) { "Empty FROST obligation key/room id" }
            require(DeviceGroupHistoryPolicy.isHex64(removedSlot)) { "Invalid removed slot in obligation: $removedSlot" }
            rotationObligations[dkgSessionId] = FrostShareRotationObligation(
                dkgSessionId = dkgSessionId,
                chatRoomId = chatRoomId,
                roomName = roomName,
                removedSlot = removedSlot,
                removedDeviceLabel = removedLabel,
                urgency = urgency,
                flaggedAt = flaggedAt,
                baseGeneration = baseGeneration,
            )
        }

        require(!reader.hasRemaining) { "Trailing data in FROST custody store blob" }
        return FrostCustodyStoreState(
            records = records,
            revisionBySlot = revisionBySlot,
            ownRevision = ownRevision,
            lastAdvertisedFingerprint = lastFingerprint,
            rotationObligations = rotationObligations,
        )
    }
}

/** Durable custody record for one FROST ceremony key across linked devices (`custodians` is a set for D1-B/D1-C readiness). */
internal data class FrostCustodyRecord(
    val dkgSessionId: String,
    val chatRoomId: String,
    val roomName: String,
    val custodians: Set<HexKey>,
    val generation: Int = 0,
    val updatedAt: Long = 0L,
)

/** Durable store state persisted inside `DeviceGroupStores` (`frost_custody` blob). */
internal data class FrostCustodyStoreState(
    val records: Map<String, FrostCustodyRecord> = emptyMap(),
    val revisionBySlot: Map<HexKey, Long> = emptyMap(),
    val ownRevision: Long = 0L,
    val lastAdvertisedFingerprint: String = "",
    val rotationObligations: Map<String, FrostShareRotationObligation> = emptyMap(),
)
