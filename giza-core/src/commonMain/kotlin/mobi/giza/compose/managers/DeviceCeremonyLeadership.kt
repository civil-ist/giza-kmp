package mobi.giza.compose.managers

import com.vitorpamplona.marmot.appComponents.DeviceRosterRules
import com.vitorpamplona.marmot.appComponents.DeviceStatusV1
import com.vitorpamplona.marmot.appComponents.DeviceTagV1
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import androidx.room3.withWriteTransaction
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.ShareRepairSession
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.ShareRefreshStage
import mobi.giza.compose.database.model.types.ShareRepairStage
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.toHex

/**
 * Snapshot of one device's local FROST share custody across all keys for an account:
 * - [heldGenerations]: `dkgSessionId -> activeGeneration` for keys whose **active** generation
 *   currently holds a non-null `secretShare` on this device.
 * - [nonHolderGenerations]: `dkgSessionId -> generation` for keys where this device has verified
 *   it holds `secretShare == null` at that exact generation (either from a completed local key
 *   row or in response to a sibling's advertised holding). Used strictly as an exclusion proof so
 *   mutable custody replication can never cause split-brain.
 */
data class LocalShareSnapshot(
    val heldGenerations: Map<HexKey, Int> = emptyMap(),
    val nonHolderGenerations: Map<HexKey, Int> = emptyMap(),
)

/**
 * Replicated CRDT pin binding an in-flight ChillDKG session to its initial acting `deviceSlot`
 * and the logical [anchorVersion] active when pinned.
 *
 * Merge rule (commutative, associative, idempotent): lower [anchorVersion] wins (so the earliest
 * pin created before a mid-ceremony anchor promotion always beats a post-promotion pin on a
 * sibling that received the proposal later); equal [anchorVersion] tie-breaks by lexicographically
 * smallest lowercase [slot].
 */
data class PinnedDkgLeader(
    val slot: HexKey,
    val anchorVersion: Long = 0L,
)

/**
 * Persisted ceremony leadership and share-custody state for one account's device group.
 *
 * Stored as a versioned TLS blob inside [DeviceGroupStores] so Room schema version is untouched.
 * Replicated across linked siblings over the private MLS Device Group via
 * [DeviceCeremonyLeadership.CUSTODY_SYNC_KIND] so every device resolves leadership from identical
 * authenticated inputs.
 *
 * Anti-lock-in invariants:
 * - Leadership is bound explicitly to a lowercase 64-hex `deviceSlot` from the Device Roster,
 *   never assuming linked devices share the same `hostKeySeed` (NIP-46 remote-signer devices
 *   derive per-device host keys).
 * - Per-key custody is modeled as a `Set<HexKey>`, not a single boolean: single-anchor D1-A uses
 *   a 1-element set, and future multi-custodian D1-B/C/D upgrades work without migrating storage
 *   or refactoring the resolver.
 */
data class CeremonyLeadershipConfig(
    /** Explicit anchor `deviceSlot` override, or null to use the deterministic roster rule. */
    val anchorSlot: HexKey? = null,
    /** Bounded monotonic logical version of the winning [anchorSlot] write (LWW tie-breaker). */
    val anchorVersion: Long = 0L,
    /** Authenticated lowercase `deviceSlot` that authored the winning [anchorSlot] write. */
    val anchorSetBySlot: HexKey? = null,
    /** Explicit per-key authorized custodian `deviceSlot`s keyed by lowercase `dkgSessionId`. */
    val custodiansByKey: Map<HexKey, Set<HexKey>> = emptyMap(),
    /**
     * Authenticated per-slot active share holdings replicated over the private MLS Device Group,
     * keyed by lowercase `deviceSlot` -> `(lowercase dkgSessionId -> activeGeneration >= 0)`.
     * Informational for passive UI leader labels and custodian-presence checks; never used for
     * positive-inclusion branching that could split-brain under async delivery.
     */
    val reportedHoldingsBySlot: Map<HexKey, Map<HexKey, Int>> = emptyMap(),
    /**
     * Authenticated per-slot generation-pinned non-holder attestations replicated over the private
     * MLS Device Group, keyed by lowercase `deviceSlot` -> `(lowercase dkgSessionId -> generation >= 0)`.
     * Used strictly to exclude confirmed non-holders from `SHARE_REFRESH` / `SHARE_REPAIR_HELP`
     * candidates at that exact generation.
     */
    val reportedNonHolderBySlot: Map<HexKey, Map<HexKey, Int>> = emptyMap(),
    /**
     * Monotonic per-slot yielded generations replicated over the private MLS Device Group, keyed
     * by lowercase `deviceSlot` -> `(lowercase dkgSessionId -> minYieldedGeneration >= 0)`.
     * Updated whenever a sibling reports either a `nonHolderGenerations` or `yieldedGenerations`
     * entry and NEVER cleared on retraction, so unyielded holders and yielded holders agree on the
     * exact partition without mutual delegation even after out-of-band share acquisition.
     */
    val reportedYieldedBySlot: Map<HexKey, Map<HexKey, Int>> = emptyMap(),
    /**
     * Monotonic per-slot yield rank replicated over the private MLS Device Group
     * (`slot -> (dkgSessionId -> rank >= 1)`). Rank `0` means unyielded; `1` means yielded before
     * observing a rank-1 holder; `r + 1` means this slot attested non-holding after observing a
     * confirmed holder at rank `r`. Strictly lower rank always wins so an acknowledged incumbent
     * never steps down with a zero-leader gap when a non-holder later acquires a share out-of-band.
     */
    val reportedYieldRankBySlot: Map<HexKey, Map<HexKey, Int>> = emptyMap(),
    /**
     * Local-only monotonic commitment recording the minimum generation `g0` for which THIS device
     * has ever published a `nonHolderGenerations` attestation for each key. Persisted durably
     * BEFORE publishing any non-holder attestation and replicated in `yieldedGenerations`.
     */
    val selfYieldedGenerations: Map<HexKey, Int> = emptyMap(),
    /** Local monotonic yield rank per key (`dkgSessionId -> rank >= 1`, replicated in `yieldRanks`). */
    val selfYieldRankByKey: Map<HexKey, Int> = emptyMap(),
    /**
     * Durable, replicated per-session acting `deviceSlot` pinned when a ChillDKG session is
     * created or accepted (`dkgSessionId -> PinnedDkgLeader`), merged across siblings via the
     * commutative CRDT rule `(min anchorVersion, min lowercase slot)`.
     */
    val pinnedDkgLeaderBySession: Map<HexKey, PinnedDkgLeader> = emptyMap(),
    /** Monotonic per-slot transport sequence counter to reject stale or replayed custody updates. */
    val reportedSeqBySlot: Map<HexKey, Long> = emptyMap(),
    /** Monotonic per-slot state-changing sequence counter (unchanged by pure ack broadcasts). */
    val reportedStateSeqBySlot: Map<HexKey, Long> = emptyMap(),
    /**
     * Highest local `stateSeq` of THIS device confirmed observed by each sibling slot
     * (`siblingSlot -> observedLocalStateSeq`). Used to causally confirm held retractions and
     * self-authored anchor promotions before claiming leadership.
     */
    val reportedAckedStateSeqBySlot: Map<HexKey, Long> = emptyMap(),
    /**
     * Highest Device Group MLS epoch confirmed observed by each sibling slot
     * (`siblingSlot -> rosterEpoch > 0`). Used to enforce exact epoch equality across active
     * siblings on one-way roster transitions before claiming leadership.
     */
    val reportedRosterEpochBySlot: Map<HexKey, Long> = emptyMap(),
    /** Latest Device Group MLS epoch locally observed when arming the bounded epoch-ack wait. */
    val observedRosterEpoch: Long = 0L,
    /** Wall-clock epoch seconds when [observedRosterEpoch] was first observed locally (`0L` if unset). */
    val observedRosterEpochSinceEpochSeconds: Long = 0L,
    /** Monotonic local transport sequence counter for outbound custody sync events from this device. */
    val localSeq: Long = 0L,
    /** Monotonic local state-changing sequence counter (advances only when content changes, never on pure acks). */
    val localStateSeq: Long = 0L,
    /**
     * Local `stateSeq` of a self-authored `setCeremonyAnchorSlot` update waiting for 1-RTT sibling
     * acknowledgement (`0L` when none is pending). Prevents a self-promoting device from pinning
     * or emitting `HOST_KEY` before existing siblings acknowledge the promotion and deliver any
     * in-flight DKG pins.
     */
    val localAnchorPendingStateSeq: Long = 0L,
    /**
     * Local `stateSeq` at which THIS device last transitioned into holding each key's active share
     * (`dkgSessionId -> stateSeq`). Cleared if this device no longer holds the key.
     */
    val localHeldSinceStateSeq: Map<HexKey, Long> = emptyMap(),
    /** Last published full custody/ack/roster fingerprint to avoid redundant Device Group broadcasts. */
    val lastPublishedFingerprint: String? = null,
    /** Last published content-only fingerprint (excluding pure ack map) to avoid ping-pong loops. */
    val lastPublishedStateFingerprint: String? = null,
) {
    /** True iff THIS device has previously published a non-holder attestation for `(dkgSessionId, <= generation)`. */
    fun hasSelfYielded(dkgSessionId: HexKey?, generation: Int): Boolean {
        val normalizedKey = dkgSessionId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        val yieldedGen = selfYieldedGenerations[normalizedKey] ?: return false
        return yieldedGen in 0..generation
    }

    /** Local monotonic yield rank for `(dkgSessionId, generation)` (`0` when unyielded, `>= 1` when yielded). */
    fun selfYieldRank(dkgSessionId: HexKey?, generation: Int): Int {
        if (!hasSelfYielded(dkgSessionId, generation)) return 0
        val normalizedKey = dkgSessionId?.trim()?.lowercase() ?: return 1
        return maxOf(1, selfYieldRankByKey[normalizedKey] ?: 1)
    }

    /**
     * Returns monotonic yield ranks (`>= 1`) for eligible siblings that have yielded for
     * `(dkgSessionId, <= requiredGeneration)`.
     */
    fun confirmedYieldRankBySlot(
        dkgSessionId: HexKey?,
        requiredGeneration: Int,
        eligibleSlots: Set<HexKey>? = null,
    ): Map<HexKey, Int> {
        val normalizedKey = dkgSessionId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
        val yieldedSlots = confirmedYielded(normalizedKey, requiredGeneration, eligibleSlots)
        if (yieldedSlots.isEmpty()) return emptyMap()
        val result = linkedMapOf<HexKey, Int>()
        yieldedSlots.forEach { slot ->
            val explicitRank = reportedYieldRankBySlot[slot]?.get(normalizedKey) ?: 1
            result[slot] = maxOf(1, explicitRank)
        }
        return result
    }

    /**
     * True iff THIS device authored an anchor update ([localAnchorPendingStateSeq] > 0 and
     * [anchorSetBySlot] == [ownSlot]) that has not yet been causally acknowledged by every other
     * eligible sibling in [eligibleSlots].
     */
    fun hasUnackedLocalAnchorChange(
        ownSlot: HexKey,
        eligibleSlots: Set<HexKey>,
    ): Boolean {
        if (localAnchorPendingStateSeq <= 0L) return false
        val normalizedOwn = ownSlot.trim().lowercase()
        if (!anchorSetBySlot.equals(normalizedOwn, ignoreCase = true)) return false
        val otherEligible = eligibleSlots.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != normalizedOwn }
        if (otherEligible.isEmpty()) return false
        return !otherEligible.all { sibling ->
            (reportedAckedStateSeqBySlot[sibling] ?: 0L) >= localAnchorPendingStateSeq
        }
    }

    /**
     * True iff the account's Device Group is at MLS epoch [currentRosterEpoch] (> 0) and active
     * siblings in [activeSlots] have not converged to exact epoch equality (`== currentRosterEpoch`):
     * - `INACTIVE` siblings are excluded so an inactive/sleeping device never stalls ceremonies.
     * - If any active sibling has already reported a strictly higher MLS epoch (`> currentRosterEpoch`),
     *   THIS device is provably stale and stays gated without timeout until it catches up.
     * - If an active sibling is lagging (`< currentRosterEpoch`, e.g. offline, lost, or pre-v6), the
     *   wait is bounded to [ackTimeoutSeconds] from when [currentRosterEpoch] was first observed.
     */
    fun hasUnackedRosterEpoch(
        ownSlot: HexKey,
        activeSlots: Set<HexKey>,
        currentRosterEpoch: Long,
        nowEpochSeconds: Long = Clock.System.now().epochSeconds,
        ackTimeoutSeconds: Long = DeviceCeremonyLeadership.ROSTER_EPOCH_ACK_TIMEOUT_SECONDS,
    ): Boolean {
        if (currentRosterEpoch <= 0L) return false
        val normalizedOwn = ownSlot.trim().lowercase()
        val otherActive = activeSlots.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != normalizedOwn }
        if (otherActive.isEmpty()) return false
        if (otherActive.any { sibling -> (reportedRosterEpochBySlot[sibling] ?: 0L) > currentRosterEpoch }) {
            return true
        }
        val timedOut = ackTimeoutSeconds >= 0L &&
            observedRosterEpoch == currentRosterEpoch &&
            observedRosterEpochSinceEpochSeconds > 0L &&
            nowEpochSeconds >= observedRosterEpochSinceEpochSeconds &&
            (nowEpochSeconds - observedRosterEpochSinceEpochSeconds) >= ackTimeoutSeconds
        if (timedOut) return false
        return !otherActive.all { sibling ->
            (reportedRosterEpochBySlot[sibling] ?: 0L) == currentRosterEpoch
        }
    }

    /**
     * Returns slots that have EVER attested non-holding (or yielding) for [dkgSessionId] at any
     * generation `0..requiredGeneration`, restricted to [eligibleSlots] when non-null.
     * Monotonic: never drops a slot when it later retracts its non-holder attestation.
     */
    fun confirmedYielded(
        dkgSessionId: HexKey?,
        requiredGeneration: Int,
        eligibleSlots: Set<HexKey>? = null,
    ): Set<HexKey> {
        val normalizedKey = dkgSessionId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptySet()
        val result = linkedSetOf<HexKey>()
        reportedYieldedBySlot.forEach { (slot, genByKey) ->
            val normalizedSlot = slot.trim().lowercase()
            if (normalizedSlot.isNotEmpty() && (eligibleSlots == null || normalizedSlot in eligibleSlots)) {
                val yieldedGen = genByKey[normalizedKey]
                if (yieldedGen != null && yieldedGen in 0..requiredGeneration) {
                    result += normalizedSlot
                }
            }
        }
        reportedNonHolderBySlot.forEach { (slot, genByKey) ->
            val normalizedSlot = slot.trim().lowercase()
            if (normalizedSlot.isNotEmpty() && (eligibleSlots == null || normalizedSlot in eligibleSlots)) {
                val nonHolderGen = genByKey[normalizedKey]
                if (nonHolderGen != null && nonHolderGen in 0..requiredGeneration) {
                    result += normalizedSlot
                }
            }
        }
        return result
    }

    /**
     * True iff every other eligible sibling in [eligibleSlots] (besides [ownSlot]) has causally
     * confirmed receiving THIS device's custody payload at or after the `stateSeq` when THIS device
     * began holding [dkgSessionId].
     */
    fun hasAllSiblingsAckedHeld(
        dkgSessionId: HexKey?,
        ownSlot: HexKey,
        eligibleSlots: Set<HexKey>,
    ): Boolean {
        val normalizedOwn = ownSlot.trim().lowercase()
        val otherEligible = eligibleSlots.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != normalizedOwn }
        if (otherEligible.isEmpty()) return true
        val normalizedKey = dkgSessionId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        val requiredStateSeq = localHeldSinceStateSeq[normalizedKey] ?: return false
        if (requiredStateSeq <= 0L) return false
        return otherEligible.all { sibling ->
            (reportedAckedStateSeqBySlot[sibling] ?: 0L) >= requiredStateSeq
        }
    }

    /**
     * True iff [slot] currently reports holding at least one key for which it also monotonically
     * yielded at `<= heldGen` (i.e. a retracted non-holder attestation requiring 1-RTT causal ack).
     * Scoping pure-ack replies to this predicate avoids unnecessary Device Group traffic during
     * normal steady-state custody sync while preserving the full Lamport happens-before guarantee
     * for all yielded share acquisitions.
     */
    internal fun hasReportedRetractedYield(slot: HexKey): Boolean {
        val normalizedSlot = slot.trim().lowercase()
        val held = reportedHoldingsBySlot[normalizedSlot] ?: return false
        val yielded = reportedYieldedBySlot[normalizedSlot] ?: return false
        return held.any { (keyId, heldGen) ->
            val yieldedGen = yielded[keyId]
            yieldedGen != null && yieldedGen in 0..heldGen
        }
    }
    /**
     * Returns explicit [custodiansByKey] policy overrides for [dkgSessionId], restricted to
     * [eligibleSlots] when non-null. Never consults asynchronously replicated holdings.
     */
    fun explicitCustodians(
        dkgSessionId: HexKey?,
        eligibleSlots: Set<HexKey>? = null,
    ): Set<HexKey> {
        val normalizedKey = dkgSessionId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptySet()
        val result = linkedSetOf<HexKey>()
        custodiansByKey[normalizedKey]?.forEach { slot ->
            val normalizedSlot = slot.trim().lowercase()
            if (normalizedSlot.isNotEmpty() && (eligibleSlots == null || normalizedSlot in eligibleSlots)) {
                result += normalizedSlot
            }
        }
        return result
    }

    /**
     * Returns slots with authenticated [reportedHoldingsBySlot] matching [dkgSessionId] (and
     * [requiredGeneration] when non-null), restricted to [eligibleSlots] when non-null.
     */
    fun confirmedHolders(
        dkgSessionId: HexKey?,
        eligibleSlots: Set<HexKey>? = null,
        requiredGeneration: Int? = null,
    ): Set<HexKey> {
        val normalizedKey = dkgSessionId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptySet()
        val result = linkedSetOf<HexKey>()
        reportedHoldingsBySlot.forEach { (slot, genByKey) ->
            val normalizedSlot = slot.trim().lowercase()
            if (normalizedSlot.isNotEmpty() && (eligibleSlots == null || normalizedSlot in eligibleSlots)) {
                val heldGen = genByKey[normalizedKey]
                if (heldGen != null && (requiredGeneration == null || heldGen == requiredGeneration)) {
                    result += normalizedSlot
                }
            }
        }
        return result
    }

    /**
     * Returns slots with an authenticated [reportedNonHolderBySlot] attestation for [dkgSessionId]
     * at any generation `0..requiredGeneration`, restricted to [eligibleSlots] when non-null and
     * never including a slot that reports holding [requiredGeneration].
     *
     * Safety: a sibling that did not hold generation `g0 <= requiredGeneration` cannot participate
     * actively in `g0 -> ... -> requiredGeneration` refreshes (nor steal custody while an active
     * custodian remains in the roster), so consecutive refreshes never stall on an offline passive
     * sibling while brand-new keys (`genByKey[key] == null`) still never split-brain.
     */
    fun confirmedNonHolders(
        dkgSessionId: HexKey?,
        requiredGeneration: Int,
        eligibleSlots: Set<HexKey>? = null,
    ): Set<HexKey> {
        val normalizedKey = dkgSessionId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptySet()
        val result = linkedSetOf<HexKey>()
        reportedNonHolderBySlot.forEach { (slot, genByKey) ->
            val normalizedSlot = slot.trim().lowercase()
            if (normalizedSlot.isNotEmpty() && (eligibleSlots == null || normalizedSlot in eligibleSlots)) {
                val nonHolderGen = genByKey[normalizedKey]
                if (nonHolderGen != null &&
                    nonHolderGen in 0..requiredGeneration &&
                    reportedHoldingsBySlot[normalizedSlot]?.get(normalizedKey) != requiredGeneration
                ) {
                    result += normalizedSlot
                }
            }
        }
        return result
    }

    fun isEmpty(): Boolean =
        anchorSlot == null &&
            anchorVersion == 0L &&
            anchorSetBySlot == null &&
            custodiansByKey.isEmpty() &&
            reportedHoldingsBySlot.isEmpty() &&
            reportedNonHolderBySlot.isEmpty() &&
            reportedYieldedBySlot.isEmpty() &&
            reportedYieldRankBySlot.isEmpty() &&
            selfYieldedGenerations.isEmpty() &&
            selfYieldRankByKey.isEmpty() &&
            pinnedDkgLeaderBySession.isEmpty() &&
            reportedSeqBySlot.isEmpty() &&
            reportedStateSeqBySlot.isEmpty() &&
            reportedAckedStateSeqBySlot.isEmpty() &&
            reportedRosterEpochBySlot.isEmpty() &&
            observedRosterEpoch == 0L &&
            observedRosterEpochSinceEpochSeconds == 0L &&
            localSeq == 0L &&
            localStateSeq == 0L &&
            localAnchorPendingStateSeq == 0L &&
            localHeldSinceStateSeq.isEmpty() &&
            lastPublishedFingerprint == null &&
            lastPublishedStateFingerprint == null
}

/**
 * Versioned public-metadata wire payload for [DeviceCeremonyLeadership.CUSTODY_SYNC_KIND],
 * sent only inside the account's private MLS Device Group.
 *
 * Carries zero secret shares, private keys, or nonces — only 64-hex `dkgSessionId`s with their
 * active generation held / attested non-held / monotonically yielded + yield ranks by the
 * authenticated MLS sender slot, optional logical-version LWW `anchorSlot` policy, replicated CRDT
 * DKG session pins, and `stateSeq` / `observedStateSeqBySlot` causal acknowledgments. Author
 * identity is NEVER read from JSON; the receiver always binds it to the authenticated MLS leaf
 * `senderSlot`.
 */
data class CeremonyCustodyPayloadV1(
    val seq: Long,
    val heldGenerations: Map<HexKey, Int>,
    val nonHolderGenerations: Map<HexKey, Int> = emptyMap(),
    val anchorSlot: HexKey? = null,
    val anchorVersion: Long = 0L,
    val anchorSetBySlot: HexKey? = null,
    val yieldedGenerations: Map<HexKey, Int> = emptyMap(),
    val yieldRanks: Map<HexKey, Int> = emptyMap(),
    val pinnedDkgLeaders: Map<HexKey, PinnedDkgLeader> = emptyMap(),
    val stateSeq: Long = seq,
    val observedStateSeqBySlot: Map<HexKey, Long> = emptyMap(),
    val rosterEpoch: Long = 0L,
) {
    fun encode(): String = buildJsonObject {
        put("v", JsonPrimitive(VERSION))
        put("seq", JsonPrimitive(seq))
        put("stateSeq", JsonPrimitive(stateSeq))
        if (rosterEpoch > 0L) {
            put("rosterEpoch", JsonPrimitive(rosterEpoch))
        }
        put(
            "heldGenerations",
            buildJsonObject {
                heldGenerations.entries
                    .sortedBy { it.key.lowercase() }
                    .forEach { (key, gen) -> put(key.lowercase(), JsonPrimitive(gen)) }
            },
        )
        put(
            "nonHolderGenerations",
            buildJsonObject {
                nonHolderGenerations.entries
                    .sortedBy { it.key.lowercase() }
                    .forEach { (key, gen) -> put(key.lowercase(), JsonPrimitive(gen)) }
            },
        )
        if (yieldedGenerations.isNotEmpty()) {
            put(
                "yieldedGenerations",
                buildJsonObject {
                    yieldedGenerations.entries
                        .sortedBy { it.key.lowercase() }
                        .forEach { (key, gen) -> put(key.lowercase(), JsonPrimitive(gen)) }
                },
            )
        }
        if (yieldRanks.isNotEmpty()) {
            put(
                "yieldRanks",
                buildJsonObject {
                    yieldRanks.entries
                        .sortedBy { it.key.lowercase() }
                        .forEach { (key, rank) -> put(key.lowercase(), JsonPrimitive(rank)) }
                },
            )
        }
        if (pinnedDkgLeaders.isNotEmpty()) {
            put(
                "pinnedDkgLeaders",
                buildJsonObject {
                    pinnedDkgLeaders.entries
                        .sortedBy { it.key.lowercase() }
                        .forEach { (sessionId, pin) ->
                            put(
                                sessionId.lowercase(),
                                buildJsonObject {
                                    put("slot", JsonPrimitive(pin.slot.lowercase()))
                                    put("anchorVersion", JsonPrimitive(pin.anchorVersion))
                                },
                            )
                        }
                },
            )
        }
        if (observedStateSeqBySlot.isNotEmpty()) {
            put(
                "observedStateSeqBySlot",
                buildJsonObject {
                    observedStateSeqBySlot.entries
                        .sortedBy { it.key.lowercase() }
                        .forEach { (slot, obsSeq) -> put(slot.lowercase(), JsonPrimitive(obsSeq)) }
                },
            )
        }
        put("anchorSlot", anchorSlot?.lowercase()?.let(::JsonPrimitive) ?: JsonNull)
        put("anchorVersion", JsonPrimitive(anchorVersion))
        anchorSetBySlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { author ->
            put("anchorSetBySlot", JsonPrimitive(author))
        }
    }.toString()

    companion object {
        const val VERSION: Int = 1
        const val MAX_HELD_KEYS: Int = 512
        const val MAX_ANCHOR_VERSION: Long = Long.MAX_VALUE - 1L

        private val json = Json { ignoreUnknownKeys = false }

        fun decodeOrNull(raw: String): CeremonyCustodyPayloadV1? {
            val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
            val version = obj["v"]?.jsonPrimitive?.intOrNull ?: return null
            if (version != VERSION) return null
            val seq = obj["seq"]?.jsonPrimitive?.longOrNull ?: return null
            if (seq <= 0L) return null
            val stateSeqElem = obj["stateSeq"]
            val stateSeq = if (stateSeqElem == null) {
                seq
            } else {
                val prim = stateSeqElem as? JsonPrimitive ?: return null
                if (prim.isString) return null
                val parsed = prim.longOrNull ?: return null
                if (parsed < 0L) return null
                parsed
            }
            val heldGenerations = parseGenerationMap(obj["heldGenerations"]) ?: return null
            val nonHolderElem = obj["nonHolderGenerations"]
            val nonHolderGenerations = if (nonHolderElem == null) {
                emptyMap()
            } else {
                parseGenerationMap(nonHolderElem) ?: return null
            }
            for ((key, gen) in nonHolderGenerations) {
                if (heldGenerations[key] == gen) return null
            }
            val yieldedElem = obj["yieldedGenerations"]
            val yieldedGenerations = if (yieldedElem == null) {
                emptyMap()
            } else {
                parseGenerationMap(yieldedElem) ?: return null
            }
            val yieldRanksElem = obj["yieldRanks"]
            val yieldRanks = if (yieldRanksElem == null) {
                emptyMap()
            } else {
                val parsed = parseGenerationMap(yieldRanksElem) ?: return null
                if (parsed.values.any { it < 1 }) return null
                parsed
            }
            val pinnedElem = obj["pinnedDkgLeaders"]
            val pinnedDkgLeaders = if (pinnedElem == null) {
                emptyMap()
            } else {
                parsePinnedDkgLeaders(pinnedElem) ?: return null
            }
            val obsElem = obj["observedStateSeqBySlot"]
            val observedStateSeqBySlot = if (obsElem == null) {
                emptyMap()
            } else {
                parseSeqMap(obsElem) ?: return null
            }
            val anchorSlot = parseOptionalHex64(obj, "anchorSlot") ?: return null
            val anchorSetBySlot = parseOptionalHex64(obj, "anchorSetBySlot") ?: return null
            val anchorVersion = obj["anchorVersion"]?.jsonPrimitive?.longOrNull ?: return null
            if (anchorVersion < 0L || anchorVersion > MAX_ANCHOR_VERSION) return null
            if (anchorSlot.value != null && anchorVersion == 0L) return null
            val rosterEpochElem = obj["rosterEpoch"]
            val rosterEpoch = if (rosterEpochElem == null) {
                0L
            } else {
                val prim = rosterEpochElem as? JsonPrimitive ?: return null
                if (prim.isString) return null
                val parsed = prim.longOrNull ?: return null
                if (parsed < 0L) return null
                parsed
            }
            return CeremonyCustodyPayloadV1(
                seq = seq,
                heldGenerations = heldGenerations,
                nonHolderGenerations = nonHolderGenerations,
                anchorSlot = anchorSlot.value,
                anchorVersion = anchorVersion,
                anchorSetBySlot = anchorSetBySlot.value,
                yieldedGenerations = yieldedGenerations,
                yieldRanks = yieldRanks,
                pinnedDkgLeaders = pinnedDkgLeaders,
                stateSeq = stateSeq,
                observedStateSeqBySlot = observedStateSeqBySlot,
                rosterEpoch = rosterEpoch,
            )
        }

        private fun parsePinnedDkgLeaders(elem: kotlinx.serialization.json.JsonElement?): Map<HexKey, PinnedDkgLeader>? {
            val pinObj = elem as? JsonObject ?: return null
            if (pinObj.size > MAX_HELD_KEYS) return null
            val result = linkedMapOf<HexKey, PinnedDkgLeader>()
            for ((rawSessionId, valueElem) in pinObj) {
                val sessionId = rawSessionId.trim().lowercase()
                if (!isValidHex64(sessionId)) return null
                val entryObj = valueElem as? JsonObject ?: return null
                val slotPrim = entryObj["slot"] as? JsonPrimitive ?: return null
                if (!slotPrim.isString) return null
                val slot = slotPrim.contentOrNull?.trim()?.lowercase() ?: return null
                if (!isValidHex64(slot)) return null
                val verPrim = entryObj["anchorVersion"] as? JsonPrimitive ?: return null
                if (verPrim.isString) return null
                val anchorVer = verPrim.longOrNull ?: return null
                if (anchorVer < 0L || anchorVer > MAX_ANCHOR_VERSION) return null
                result[sessionId] = PinnedDkgLeader(slot = slot, anchorVersion = anchorVer)
            }
            return result
        }

        private fun parseSeqMap(elem: kotlinx.serialization.json.JsonElement?): Map<HexKey, Long>? {
            val seqObj = elem as? JsonObject ?: return null
            if (seqObj.size > MAX_HELD_KEYS) return null
            val result = linkedMapOf<HexKey, Long>()
            for ((rawSlot, valueElem) in seqObj) {
                val slot = rawSlot.trim().lowercase()
                if (!isValidHex64(slot)) return null
                val prim = valueElem as? JsonPrimitive ?: return null
                if (prim.isString) return null
                val parsed = prim.longOrNull ?: return null
                if (parsed <= 0L) return null
                result[slot] = parsed
            }
            return result
        }

        private fun parseGenerationMap(elem: kotlinx.serialization.json.JsonElement?): Map<HexKey, Int>? {
            val genObj = elem as? JsonObject ?: return null
            if (genObj.size > MAX_HELD_KEYS) return null
            val result = linkedMapOf<HexKey, Int>()
            for ((rawKey, valueElem) in genObj) {
                val key = rawKey.trim().lowercase()
                if (!isValidHex64(key)) return null
                val primitive = valueElem as? JsonPrimitive ?: return null
                if (primitive.isString) return null
                val gen = primitive.intOrNull ?: return null
                if (gen < 0) return null
                result[key] = gen
            }
            return result
        }

        private data class OptionalHex64(val value: HexKey?)

        private fun parseOptionalHex64(obj: JsonObject, key: String): OptionalHex64? {
            val elem = obj[key] ?: return OptionalHex64(null)
            if (elem is JsonNull) return OptionalHex64(null)
            val primitive = elem as? JsonPrimitive ?: return null
            if (!primitive.isString) return null
            val normalized = primitive.contentOrNull?.trim()?.lowercase() ?: return OptionalHex64(null)
            if (normalized.isEmpty()) return OptionalHex64(null)
            return if (isValidHex64(normalized)) OptionalHex64(normalized) else null
        }

        internal fun isValidHex64(value: String): Boolean {
            if (value.length != 64) return false
            for (ch in value) {
                val ok = (ch in '0'..'9') || (ch in 'a'..'f')
                if (!ok) return false
            }
            return true
        }
    }
}

/** One device entry extracted from the account's Device Roster. */
data class RosterDevice(
    val slot: HexKey,
    val label: String,
    val isActive: Boolean,
    val isEligible: Boolean,
)

/** What the local device knows about the account's trusted device group. */
sealed interface AccountDeviceContext {
    /** No trusted device group (single-device account or unlinked). */
    data object SingleDevice : AccountDeviceContext

    /**
     * This device trusts a device group, but its roster or leadership state could not be read safely.
     * Fail closed so a partially restored/corrupted device never collides on the wire.
     */
    data class Unavailable(val ownSlot: HexKey? = null) : AccountDeviceContext

    /** This device belongs to a trusted device group with a readable Device Roster. */
    data class LinkedGroup(
        val ownSlot: HexKey,
        val devices: List<RosterDevice>,
        val rosterEpoch: Long = 0L,
    ) : AccountDeviceContext
}

/** Which ceremony protocol is asking whether this device leads. */
enum class CeremonyKind {
    CHILL_DKG,
    SHARE_REFRESH,
    SHARE_REPAIR_HELP,
    SHARE_REPAIR_TARGET,
}

/** Inputs to the deterministic ceremony leadership resolver. */
data class CeremonyContext(
    val kind: CeremonyKind,
    val dkgSessionId: HexKey? = null,
    /** Whether THIS device holds a usable secret share for [dkgSessionId] at the relevant generation. */
    val localHoldsShare: Boolean = false,
    /** Explicit anchor `deviceSlot` override, or null. */
    val anchorSlot: HexKey? = null,
    /**
     * Durable per-session pinned acting `deviceSlot` for an in-flight `CHILL_DKG` session.
     * Preserved across roster status transitions (`ACTIVE` -> `INACTIVE` / unlink) so a replacement
     * sibling can never collide with an original in-flight DKG contributor.
     */
    val pinnedSlot: HexKey? = null,
    /** Explicit per-key authorized custodian `deviceSlot`s (`custodiansByKey`), or empty. */
    val custodians: Set<HexKey> = emptySet(),
    /**
     * Authenticated sibling slots confirmed to hold a secret share for [dkgSessionId] at the
     * required generation (used for passive UI leader labels and holder-to-holder delegation).
     */
    val confirmedHolders: Set<HexKey> = emptySet(),
    /**
     * Authenticated sibling slots confirmed NOT to hold a secret share for [dkgSessionId] at the
     * required generation (used strictly to exclude known non-holders from `SHARE_REFRESH` /
     * `SHARE_REPAIR_HELP` candidates without risking split-brain).
     */
    val confirmedNonHolders: Set<HexKey> = emptySet(),
    /**
     * Monotonic set of sibling slots that have EVER attested non-holding (or yielding) for
     * `[dkgSessionId]` at `<= requiredGeneration`. Never drops a sibling when it later retracts
     * its non-holder attestation, so unyielded holders and yielded holders always agree on the
     * exact Tier-1/Tier-2 partition without mutual delegation.
     */
    val confirmedYielded: Set<HexKey> = emptySet(),
    /**
     * True iff THIS device has previously published a non-holder attestation covering
     * `[dkgSessionId]` at `<= requiredGeneration`. When true, this device yields to any
     * non-yielded sibling and, when every eligible sibling has yielded, waits for
     * [localHeldRetractionAckedByAll] before entering contender election.
     */
    val localYieldedNonHolder: Boolean = false,
    /**
     * True iff every other eligible sibling has causally confirmed observing THIS device's custody
     * payload at or after the `stateSeq` when THIS device began holding `[dkgSessionId]`.
     */
    val localHeldRetractionAckedByAll: Boolean = false,
    /**
     * Local monotonic yield rank (`0` = unyielded, `1` = yielded before observing a rank-1 holder,
     * `r + 1` = attested non-holding after observing a rank-`r` holder). Strictly lower rank wins.
     */
    val localYieldRank: Int = 0,
    /** Replicated monotonic yield ranks (`>= 1`) per sibling slot for `[dkgSessionId]`. */
    val confirmedYieldRankBySlot: Map<HexKey, Int> = emptyMap(),
    /**
     * True iff THIS device authored an anchor update that has not yet been causally acknowledged
     * by every other eligible sibling. Prevents a self-promoting device from pinning or emitting
     * `HOST_KEY` before siblings acknowledge the promotion and deliver any in-flight ceremony pins.
     */
    val localAnchorPendingAck: Boolean = false,
    /**
     * True iff the Device Group MLS epoch has advanced and at least one other eligible sibling has
     * not yet confirmed observing that epoch via authenticated custody sync. Prevents a sibling
     * that received a one-way roster transition (such as a newly linked lower-slot device or an
     * `ACTIVE -> INACTIVE` transition) from pinning or contributing before existing siblings
     * observe the new epoch and replicate any prior-epoch pins.
     */
    val rosterEpochPendingAck: Boolean = false,
)

/** Resolution result: either this device leads the ceremony, or it observes passively. */
sealed interface CeremonyLeadership {
    val isLeader: Boolean
    val leaderSlot: HexKey?
    val leaderLabel: String?

    data class Leader(
        override val leaderSlot: HexKey?,
        override val leaderLabel: String?,
        val isSingleDevice: Boolean,
        val reason: Reason,
    ) : CeremonyLeadership {
        override val isLeader: Boolean get() = true

        enum class Reason {
            SINGLE_DEVICE,
            EXPLICIT_CUSTODIAN,
            ANCHOR_SLOT,
            EXISTING_SHARE_HOLDER,
            LOWEST_ACTIVE_SLOT,
        }
    }

    data class Passive(
        val ownSlot: HexKey?,
        override val leaderSlot: HexKey?,
        override val leaderLabel: String?,
        val reason: Reason,
    ) : CeremonyLeadership {
        override val isLeader: Boolean get() = false

        enum class Reason {
            DELEGATED_TO_LEADER,
            NO_LOCAL_SHARE,
            CUSTODY_SYNC_PENDING,
            DEVICE_NOT_ELIGIBLE,
            ROSTER_UNAVAILABLE,
        }

        /** Human-readable explanation for refusal errors or read-only status banners. */
        fun passiveMessage(): String = when (reason) {
            Reason.CUSTODY_SYNC_PENDING -> "Waiting for linked devices to sync share custody"
            else -> leaderLabel
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { "Ceremony handled on $it" }
                ?: "Ceremony handled on another linked device"
        }
    }
}

/**
 * Automatic single-leader election for ChillDKG, Share Refresh, and Share Repair ceremonies
 * when an account has 2+ linked devices in the same room (D2-A).
 *
 * All election logic lives in the pure [resolve] function bound to `deviceSlot` from the
 * Device Roster. Single-device accounts always resolve to [CeremonyLeadership.Leader] with
 * `isSingleDevice = true` and behave identically to pre-multi-device code.
 */
object DeviceCeremonyLeadership {

    /**
     * Private MLS Device Group application event kind carrying [CeremonyCustodyPayloadV1]
     * (public active-generation share holdings, non-holder attestations, and optional logical-version
     * LWW `anchorSlot`). Inside Giza's reserved library band `30370..30439` (`docs/kind-registry.md`).
     */
    const val CUSTODY_SYNC_KIND: Kind = 30435

    /**
     * Bounded wait (in seconds) for lagging active siblings (offline, lost, or pre-v6) to report
     * the current Device Group MLS epoch before ceremonies unblock. A device that has already
     * observed a sibling at a strictly higher epoch remains gated without timeout until caught up.
     */
    const val ROSTER_EPOCH_ACK_TIMEOUT_SECONDS: Long = 30L

    /**
     * Pure deterministic leadership resolver.
     *
     * Rules for a [AccountDeviceContext.LinkedGroup]:
     * - For [CeremonyKind.CHILL_DKG] and [CeremonyKind.SHARE_REPAIR_TARGET]:
     *   Elects strictly from the MLS Device Roster + explicit [CeremonyContext.custodians] +
     *   synced [CeremonyContext.anchorSlot] (`isActive` first -> explicit custodians ->
     *   `anchorSlot` -> lowest lowercase `deviceSlot`). Never branches on asynchronously replicated
     *   share holdings, eliminating post-coverage split-brain by construction.
     * - For [CeremonyKind.SHARE_REFRESH] and [CeremonyKind.SHARE_REPAIR_HELP]:
     *   - A device with `localHoldsShare == false` never leads ([CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE]),
     *     and labels only a confirmed holder (never pointing at a non-holder).
     *   - A device with `localHoldsShare == true` excludes only siblings in
     *     [CeremonyContext.confirmedNonHolders] (generation-pinned non-holder attestations) and
     *     ranks the remaining possible holders by the same strict total order (`isActive` ->
     *     explicit custodians -> `anchorSlot` -> lowest lowercase `deviceSlot`).
     *     - If `ownSlot` ranks first among possible holders (including as an inactive sole holder
     *       when active siblings attested non-holder), it leads.
     *     - If a higher-ranked sibling is a confirmed holder, `ownSlot` delegates to it
     *       ([CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER]).
     *     - If a higher-ranked sibling has neither confirmed holding nor non-holding yet,
     *       `ownSlot` waits safely ([CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING],
     *       `leaderSlot = null`) until custody sync converges — preventing both split-brain and
     *       delegation to a non-holder.
     */
    fun resolve(
        accountContext: AccountDeviceContext,
        ceremony: CeremonyContext,
    ): CeremonyLeadership {
        return when (accountContext) {
            AccountDeviceContext.SingleDevice -> CeremonyLeadership.Leader(
                leaderSlot = null,
                leaderLabel = null,
                isSingleDevice = true,
                reason = CeremonyLeadership.Leader.Reason.SINGLE_DEVICE,
            )

            is AccountDeviceContext.Unavailable -> CeremonyLeadership.Passive(
                ownSlot = accountContext.ownSlot?.lowercase(),
                leaderSlot = null,
                leaderLabel = null,
                reason = CeremonyLeadership.Passive.Reason.ROSTER_UNAVAILABLE,
            )

            is AccountDeviceContext.LinkedGroup -> resolveLinkedGroup(accountContext, ceremony)
        }
    }

    private fun resolveLinkedGroup(
        group: AccountDeviceContext.LinkedGroup,
        ceremony: CeremonyContext,
    ): CeremonyLeadership {
        val ownSlot = group.ownSlot.lowercase()
        val normalizedAnchor = ceremony.anchorSlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normalizedPinnedSlot = ceremony.pinnedSlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val requiresShare = ceremony.kind == CeremonyKind.SHARE_REFRESH ||
            ceremony.kind == CeremonyKind.SHARE_REPAIR_HELP
        if (normalizedPinnedSlot != null) {
            val pinnedDevice = group.devices.firstOrNull { it.slot.equals(normalizedPinnedSlot, ignoreCase = true) }
            if (normalizedPinnedSlot == ownSlot) {
                if (ceremony.localAnchorPendingAck || ceremony.rosterEpochPendingAck) {
                    return CeremonyLeadership.Passive(
                        ownSlot = ownSlot,
                        leaderSlot = null,
                        leaderLabel = null,
                        reason = CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING,
                    )
                }
                if (requiresShare && !ceremony.localHoldsShare) {
                    return CeremonyLeadership.Passive(
                        ownSlot = ownSlot,
                        leaderSlot = null,
                        leaderLabel = null,
                        reason = CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE,
                    )
                }
                return CeremonyLeadership.Leader(
                    leaderSlot = ownSlot,
                    leaderLabel = pinnedDevice?.label,
                    isSingleDevice = false,
                    reason = CeremonyLeadership.Leader.Reason.EXPLICIT_CUSTODIAN,
                )
            }
            return CeremonyLeadership.Passive(
                ownSlot = ownSlot,
                leaderSlot = normalizedPinnedSlot,
                leaderLabel = pinnedDevice?.label,
                reason = CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER,
            )
        }
        val explicitCustodians = ceremony.custodians
            .mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }
            .toSet()
        val confirmedHolders = ceremony.confirmedHolders
            .mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }
            .toSet()
        val confirmedNonHolders = ceremony.confirmedNonHolders
            .mapNotNull { it.trim().lowercase().takeIf { s -> s.isNotEmpty() && s !in confirmedHolders } }
            .toSet()
        val confirmedYielded = ceremony.confirmedYielded
            .mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }
            .toSet() + confirmedNonHolders

        val eligible = group.devices
            .map { it.copy(slot = it.slot.lowercase()) }
            .filter { it.isEligible }
            .distinctBy { it.slot }

        val ownDevice = eligible.firstOrNull { it.slot == ownSlot }
        if (ownDevice == null) {
            val otherEligible = eligible.filter { it.slot != ownSlot }
            val fallbackPool = if (requiresShare) {
                val knownHolderSlots = (confirmedHolders + (explicitCustodians - confirmedNonHolders)) - ownSlot
                otherEligible.filter { it.slot in knownHolderSlots }
            } else {
                otherEligible
            }
            val fallbackLeader = pickWinner(
                eligible = fallbackPool,
                custodians = explicitCustodians,
                anchorSlot = normalizedAnchor,
            )?.first
            return CeremonyLeadership.Passive(
                ownSlot = ownSlot,
                leaderSlot = fallbackLeader?.slot,
                leaderLabel = fallbackLeader?.label,
                reason = CeremonyLeadership.Passive.Reason.DEVICE_NOT_ELIGIBLE,
            )
        }

        if (!requiresShare) {
            if (ceremony.localAnchorPendingAck || ceremony.rosterEpochPendingAck) {
                return CeremonyLeadership.Passive(
                    ownSlot = ownSlot,
                    leaderSlot = null,
                    leaderLabel = null,
                    reason = CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING,
                )
            }
            val (leader, leaderReason) = pickWinner(
                eligible = eligible,
                custodians = explicitCustodians,
                anchorSlot = normalizedAnchor,
            )!!
            return if (leader.slot == ownSlot) {
                CeremonyLeadership.Leader(
                    leaderSlot = ownSlot,
                    leaderLabel = ownDevice.label,
                    isSingleDevice = false,
                    reason = leaderReason,
                )
            } else {
                CeremonyLeadership.Passive(
                    ownSlot = ownSlot,
                    leaderSlot = leader.slot,
                    leaderLabel = leader.label,
                    reason = CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER,
                )
            }
        }

        val normalizedYieldRanks = ceremony.confirmedYieldRankBySlot.entries.associate { (k, v) ->
            k.trim().lowercase() to v.coerceAtLeast(0)
        }
        fun knownYieldRank(slot: HexKey): Int {
            val explicit = normalizedYieldRanks[slot] ?: 0
            return if (slot in confirmedYielded) maxOf(1, explicit) else explicit
        }

        if (!ceremony.localHoldsShare) {
            val knownHolderSlots = (confirmedHolders + (explicitCustodians - confirmedNonHolders)) - ownSlot
            val holderCandidates = eligible.filter { it.slot != ownSlot && it.slot in knownHolderSlots }
            val bestRankPool = if (holderCandidates.isEmpty()) {
                emptyList()
            } else {
                val minRank = holderCandidates.minOf { knownYieldRank(it.slot) }
                holderCandidates.filter { knownYieldRank(it.slot) == minRank }
            }
            val likelyLeader = pickWinner(
                eligible = bestRankPool,
                custodians = explicitCustodians,
                anchorSlot = normalizedAnchor,
            )?.first
            return CeremonyLeadership.Passive(
                ownSlot = ownSlot,
                leaderSlot = likelyLeader?.slot,
                leaderLabel = likelyLeader?.label,
                reason = CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE,
            )
        }

        // This device holds the share at the required generation.
        // Unified monotonic yield-rank election (`0` = unyielded, `1` = yielded before observing
        // any rank-1 holder, `r + 1` = attested non-holding after observing a rank-`r` holder).
        // Because ranks only increase monotonically (`trueRank(s) >= knownYieldRank(s)`), strictly
        // lower rank always wins: an acknowledged incumbent at rank `r` NEVER steps down when a
        // rank-(r+1) sibling later acquires a share out-of-band (zero handoff gap, zero mutual
        // delegation), while same-rank yielded siblings wait for causal `stateSeq` ack before
        // entering contender election (zero split-brain).
        val myRank = if (!ceremony.localYieldedNonHolder) 0 else maxOf(1, ceremony.localYieldRank)
        val betterRankSiblings = eligible.filter { it.slot != ownSlot && knownYieldRank(it.slot) < myRank }
        if (betterRankSiblings.isNotEmpty()) {
            val minBetterRank = betterRankSiblings.minOf { knownYieldRank(it.slot) }
            val topBetterPool = betterRankSiblings.filter { knownYieldRank(it.slot) == minBetterRank }
            val winner = pickWinner(
                eligible = topBetterPool,
                custodians = explicitCustodians,
                anchorSlot = normalizedAnchor,
            )!!.first
            val winnerIsConfirmedHolder = winner.slot in confirmedHolders || winner.slot in explicitCustodians
            return if (winnerIsConfirmedHolder) {
                CeremonyLeadership.Passive(
                    ownSlot = ownSlot,
                    leaderSlot = winner.slot,
                    leaderLabel = winner.label,
                    reason = CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER,
                )
            } else {
                CeremonyLeadership.Passive(
                    ownSlot = ownSlot,
                    leaderSlot = null,
                    leaderLabel = null,
                    reason = CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING,
                )
            }
        }
        val sameRankSiblings = eligible.filter { it.slot != ownSlot && knownYieldRank(it.slot) == myRank }
        if (myRank >= 1 && sameRankSiblings.isNotEmpty() && !ceremony.localHeldRetractionAckedByAll) {
            val confirmedOtherHolders = sameRankSiblings.filter { it.slot in confirmedHolders }
            val knownWinner = if (confirmedOtherHolders.isNotEmpty()) {
                pickWinner(
                    eligible = confirmedOtherHolders,
                    custodians = explicitCustodians,
                    anchorSlot = normalizedAnchor,
                )?.first
            } else {
                null
            }
            return if (knownWinner != null) {
                CeremonyLeadership.Passive(
                    ownSlot = ownSlot,
                    leaderSlot = knownWinner.slot,
                    leaderLabel = knownWinner.label,
                    reason = CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER,
                )
            } else {
                CeremonyLeadership.Passive(
                    ownSlot = ownSlot,
                    leaderSlot = null,
                    leaderLabel = null,
                    reason = CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING,
                )
            }
        }
        val contenders = (
            if (myRank >= 1) {
                sameRankSiblings.filter { it.slot !in confirmedNonHolders }
            } else {
                sameRankSiblings
            }
            ) + ownDevice
        if (ceremony.rosterEpochPendingAck || (sameRankSiblings.isNotEmpty() && ceremony.localAnchorPendingAck)) {
            return CeremonyLeadership.Passive(
                ownSlot = ownSlot,
                leaderSlot = null,
                leaderLabel = null,
                reason = CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING,
            )
        }
        val (winner, baseReason) = pickWinner(
            eligible = contenders,
            custodians = explicitCustodians,
            anchorSlot = normalizedAnchor,
        )!!
        if (winner.slot == ownSlot) {
            val reason = if (
                baseReason == CeremonyLeadership.Leader.Reason.LOWEST_ACTIVE_SLOT &&
                (confirmedYielded.isNotEmpty() || !ownDevice.isActive)
            ) {
                CeremonyLeadership.Leader.Reason.EXISTING_SHARE_HOLDER
            } else {
                baseReason
            }
            return CeremonyLeadership.Leader(
                leaderSlot = ownSlot,
                leaderLabel = ownDevice.label,
                isSingleDevice = false,
                reason = reason,
            )
        }
        val winnerIsConfirmedHolder = winner.slot in confirmedHolders || winner.slot in explicitCustodians
        return if (winnerIsConfirmedHolder) {
            CeremonyLeadership.Passive(
                ownSlot = ownSlot,
                leaderSlot = winner.slot,
                leaderLabel = winner.label,
                reason = CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER,
            )
        } else {
            CeremonyLeadership.Passive(
                ownSlot = ownSlot,
                leaderSlot = null,
                leaderLabel = null,
                reason = CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING,
            )
        }
    }

    /**
     * Unified deterministic winner:
     * active pool over inactive pool -> explicit custodians in pool -> anchorSlot -> lowest lowercase slot.
     */
    private fun pickWinner(
        eligible: List<RosterDevice>,
        custodians: Set<HexKey>,
        anchorSlot: HexKey?,
    ): Pair<RosterDevice, CeremonyLeadership.Leader.Reason>? {
        if (eligible.isEmpty()) return null
        val pool = eligible.filter { it.isActive }.ifEmpty { eligible }
        val poolCustodians = if (custodians.isEmpty()) emptyList() else pool.filter { it.slot in custodians }
        return if (poolCustodians.isNotEmpty()) {
            pickFromPool(poolCustodians, anchorSlot)!! to CeremonyLeadership.Leader.Reason.EXPLICIT_CUSTODIAN
        } else {
            val picked = pickFromPool(pool, anchorSlot)!!
            val reason = if (anchorSlot != null && picked.slot == anchorSlot) {
                CeremonyLeadership.Leader.Reason.ANCHOR_SLOT
            } else {
                CeremonyLeadership.Leader.Reason.LOWEST_ACTIVE_SLOT
            }
            picked to reason
        }
    }

    private fun pickFromPool(
        pool: List<RosterDevice>,
        preferredAnchor: HexKey?,
    ): RosterDevice? {
        if (pool.isEmpty()) return null
        if (preferredAnchor != null) {
            pool.firstOrNull { it.slot == preferredAnchor }?.let { return it }
        }
        return pool.minByOrNull { it.slot }
    }

    /**
     * Commutative, associative, idempotent CRDT join for replicated ChillDKG session pins:
     * lower [PinnedDkgLeader.anchorVersion] wins (earliest pin before an anchor promotion beats a
     * post-promotion pin on a late-receiving sibling); equal [PinnedDkgLeader.anchorVersion]
     * tie-breaks by lexicographically smallest lowercase [PinnedDkgLeader.slot].
     */
    internal fun mergePinnedDkgLeader(a: PinnedDkgLeader, b: PinnedDkgLeader): PinnedDkgLeader {
        val normA = PinnedDkgLeader(a.slot.trim().lowercase(), a.anchorVersion.coerceAtLeast(0L))
        val normB = PinnedDkgLeader(b.slot.trim().lowercase(), b.anchorVersion.coerceAtLeast(0L))
        return when {
            normA.anchorVersion < normB.anchorVersion -> normA
            normB.anchorVersion < normA.anchorVersion -> normB
            normA.slot <= normB.slot -> normA
            else -> normB
        }
    }

    /**
     * Pure CRDT merge for an authenticated [CeremonyCustodyPayloadV1] received from [senderSlot]
     * over the account's private MLS Device Group.
     *
     * Each slot exclusively owns its entry in [CeremonyLeadershipConfig.reportedHoldingsBySlot] and
     * [CeremonyLeadershipConfig.reportedNonHolderBySlot], guarded by monotonic
     * [CeremonyLeadershipConfig.reportedSeqBySlot]. Yielded generations (`reportedYieldedBySlot`),
     * causal acks (`reportedStateSeqBySlot` / `reportedAckedStateSeqBySlot`), and DKG session pins
     * (`pinnedDkgLeaderBySession`) merge monotonically/commutatively. Anchor updates converge
     * identically on all siblings via bounded logical-version LWW `(anchorVersion, senderSlot)`.
     */
    fun mergeRemoteCustody(
        current: CeremonyLeadershipConfig,
        senderSlot: HexKey,
        payload: CeremonyCustodyPayloadV1,
        rosterSlots: Set<HexKey>? = null,
        ownSlot: HexKey? = null,
        terminalPinnedSessions: Set<HexKey> = emptySet(),
    ): CeremonyLeadershipConfig {
        val normalizedSender = senderSlot.trim().lowercase()
        val normalizedOwn = ownSlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normalizedRoster = rosterSlots?.mapTo(HashSet()) { it.trim().lowercase() }
        val prevSeq = current.reportedSeqBySlot[normalizedSender] ?: 0L
        var updated = current
        if (payload.seq > prevSeq) {
            val nextHoldings = current.reportedHoldingsBySlot.toMutableMap()
            val normalizedHeld = linkedMapOf<HexKey, Int>()
            payload.heldGenerations.forEach { (k, gen) ->
                val nk = k.trim().lowercase()
                if (nk.isNotEmpty() && gen >= 0) normalizedHeld[nk] = gen
            }
            if (normalizedHeld.isEmpty()) {
                nextHoldings.remove(normalizedSender)
            } else {
                nextHoldings[normalizedSender] = normalizedHeld
            }
            val nextNonHolders = current.reportedNonHolderBySlot.toMutableMap()
            val normalizedNonHeld = linkedMapOf<HexKey, Int>()
            payload.nonHolderGenerations.forEach { (k, gen) ->
                val nk = k.trim().lowercase()
                if (nk.isNotEmpty() && gen >= 0 && normalizedHeld[nk] != gen) {
                    normalizedNonHeld[nk] = gen
                }
            }
            if (normalizedNonHeld.isEmpty()) {
                nextNonHolders.remove(normalizedSender)
            } else {
                nextNonHolders[normalizedSender] = normalizedNonHeld
            }
            val nextYieldedBySlot = current.reportedYieldedBySlot.toMutableMap()
            val senderYielded = nextYieldedBySlot[normalizedSender]?.toMutableMap() ?: linkedMapOf()
            normalizedNonHeld.forEach { (nk, gen) ->
                val existing = senderYielded[nk]
                if (existing == null || gen < existing) senderYielded[nk] = gen
            }
            payload.yieldedGenerations.forEach { (k, gen) ->
                val nk = k.trim().lowercase()
                if (nk.isNotEmpty() && gen >= 0) {
                    val existing = senderYielded[nk]
                    if (existing == null || gen < existing) senderYielded[nk] = gen
                }
            }
            if (senderYielded.isNotEmpty()) {
                nextYieldedBySlot[normalizedSender] = senderYielded
            }
            val nextYieldRankBySlot = current.reportedYieldRankBySlot.toMutableMap()
            val senderRanks = nextYieldRankBySlot[normalizedSender]?.toMutableMap() ?: linkedMapOf()
            senderYielded.keys.forEach { nk ->
                val existing = senderRanks[nk] ?: 0
                if (existing < 1) senderRanks[nk] = 1
            }
            payload.yieldRanks.forEach { (k, rank) ->
                val nk = k.trim().lowercase()
                if (nk.isNotEmpty() && rank >= 1) {
                    val existing = senderRanks[nk] ?: 0
                    if (rank > existing) senderRanks[nk] = rank
                }
            }
            if (senderRanks.isNotEmpty()) {
                nextYieldRankBySlot[normalizedSender] = senderRanks
            }
            val nextSeqs = current.reportedSeqBySlot.toMutableMap()
            nextSeqs[normalizedSender] = payload.seq
            val nextStateSeqs = current.reportedStateSeqBySlot.toMutableMap()
            if (payload.stateSeq > 0L) {
                val prevStateSeq = nextStateSeqs[normalizedSender] ?: 0L
                if (payload.stateSeq > prevStateSeq) {
                    nextStateSeqs[normalizedSender] = payload.stateSeq
                }
            }
            val nextAckedStateSeqs = current.reportedAckedStateSeqBySlot.toMutableMap()
            if (normalizedOwn != null) {
                val ackedForMe = payload.observedStateSeqBySlot[normalizedOwn]
                if (ackedForMe != null && ackedForMe > 0L) {
                    val prevAck = nextAckedStateSeqs[normalizedSender] ?: 0L
                    if (ackedForMe > prevAck) {
                        nextAckedStateSeqs[normalizedSender] = ackedForMe
                    }
                }
            }
            val nextRosterEpochs = current.reportedRosterEpochBySlot.toMutableMap()
            if (payload.rosterEpoch > 0L) {
                val prevEpoch = nextRosterEpochs[normalizedSender] ?: 0L
                if (payload.rosterEpoch > prevEpoch) {
                    nextRosterEpochs[normalizedSender] = payload.rosterEpoch
                }
            }
            updated = updated.copy(
                reportedHoldingsBySlot = nextHoldings,
                reportedNonHolderBySlot = nextNonHolders,
                reportedYieldedBySlot = nextYieldedBySlot,
                reportedYieldRankBySlot = nextYieldRankBySlot,
                reportedSeqBySlot = nextSeqs,
                reportedStateSeqBySlot = nextStateSeqs,
                reportedAckedStateSeqBySlot = nextAckedStateSeqs,
                reportedRosterEpochBySlot = nextRosterEpochs,
            )
        }
        if (payload.pinnedDkgLeaders.isNotEmpty()) {
            val normalizedTerminal = terminalPinnedSessions.mapTo(HashSet()) { it.trim().lowercase() }
            val nextPinned = updated.pinnedDkgLeaderBySession.toMutableMap()
            var changedPinned = false
            payload.pinnedDkgLeaders.forEach { (rawSession, rawPin) ->
                val ns = rawSession.trim().lowercase()
                val pin = PinnedDkgLeader(rawPin.slot.trim().lowercase(), rawPin.anchorVersion.coerceAtLeast(0L))
                if (ns.isNotEmpty() && pin.slot.isNotEmpty()) {
                    val existing = nextPinned[ns]
                    val mergedPin = when {
                        existing == null -> pin
                        normalizedRoster != null && existing.slot !in normalizedRoster && pin.slot in normalizedRoster -> pin
                        normalizedRoster != null && existing.slot in normalizedRoster && pin.slot !in normalizedRoster -> existing
                        else -> mergePinnedDkgLeader(existing, pin)
                    }
                    if (nextPinned[ns] != mergedPin) {
                        if (nextPinned.size >= DeviceGroupStores.MAX_CEREMONY_PIN_ITEMS && !nextPinned.containsKey(ns)) {
                            // Evict ONLY confirmed terminal sessions on remote merge; NEVER evict
                            // a live in-flight pin at capacity.
                            val evictable = nextPinned.keys.firstOrNull { it in normalizedTerminal }
                            if (evictable != null) {
                                nextPinned.remove(evictable)
                            } else {
                                return@forEach
                            }
                        }
                        nextPinned[ns] = mergedPin
                        changedPinned = true
                    }
                }
            }
            if (changedPinned) {
                updated = updated.copy(pinnedDkgLeaderBySession = nextPinned)
            }
        }
        val incomingVersion = payload.anchorVersion
        val incomingAnchor = payload.anchorSlot?.trim()?.lowercase().orEmpty()
        val currentAnchor = updated.anchorSlot?.trim()?.lowercase().orEmpty()
        val incomingAuthor = payload.anchorSetBySlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: normalizedSender
        val currentAuthor = updated.anchorSetBySlot?.trim()?.lowercase().orEmpty()
        val shouldAdoptAnchor = incomingVersion > 0L && (
            incomingVersion > updated.anchorVersion ||
                (incomingVersion == updated.anchorVersion && incomingAnchor > currentAnchor) ||
                (incomingVersion == updated.anchorVersion && incomingAnchor == currentAnchor && incomingAuthor > currentAuthor)
            )
        if (shouldAdoptAnchor) {
            updated = updated.copy(
                anchorSlot = incomingAnchor.takeIf { it.isNotEmpty() },
                anchorVersion = incomingVersion,
                anchorSetBySlot = incomingAuthor,
                localAnchorPendingStateSeq = 0L,
            )
        }
        return if (rosterSlots != null) pruneDepartedSlots(updated, rosterSlots) else updated
    }

    /** Drops custody references for slots no longer present in [activeRosterSlots]. */
    fun pruneDepartedSlots(
        config: CeremonyLeadershipConfig,
        activeRosterSlots: Set<HexKey>,
    ): CeremonyLeadershipConfig {
        val normalizedRoster = activeRosterSlots.mapTo(HashSet()) { it.lowercase() }
        val nextHoldings = config.reportedHoldingsBySlot.filterKeys { it.lowercase() in normalizedRoster }
        val nextNonHolders = config.reportedNonHolderBySlot.filterKeys { it.lowercase() in normalizedRoster }
        val nextYielded = config.reportedYieldedBySlot.filterKeys { it.lowercase() in normalizedRoster }
        val nextYieldRanks = config.reportedYieldRankBySlot.filterKeys { it.lowercase() in normalizedRoster }
        val nextSeqs = config.reportedSeqBySlot.filterKeys { it.lowercase() in normalizedRoster }
        val nextStateSeqs = config.reportedStateSeqBySlot.filterKeys { it.lowercase() in normalizedRoster }
        val nextAckedStateSeqs = config.reportedAckedStateSeqBySlot.filterKeys { it.lowercase() in normalizedRoster }
        val nextRosterEpochs = config.reportedRosterEpochBySlot.filterKeys { it.lowercase() in normalizedRoster }
        val nextCustodians = linkedMapOf<HexKey, Set<HexKey>>()
        config.custodiansByKey.forEach { (key, slots) ->
            val kept = slots.filterTo(linkedSetOf()) { it.lowercase() in normalizedRoster }
            if (kept.isNotEmpty()) nextCustodians[key] = kept
        }
        // Preserve `pinnedDkgLeaderBySession` across roster lifecycle transitions (ACTIVE -> INACTIVE /
        // unlink) so a replacement sibling never collides with an in-flight DKG contributor; terminal
        // DKG sessions are evicted lazily when new pins are recorded.
        return config.copy(
            custodiansByKey = nextCustodians,
            reportedHoldingsBySlot = nextHoldings,
            reportedNonHolderBySlot = nextNonHolders,
            reportedYieldedBySlot = nextYielded,
            reportedYieldRankBySlot = nextYieldRanks,
            reportedSeqBySlot = nextSeqs,
            reportedStateSeqBySlot = nextStateSeqs,
            reportedAckedStateSeqBySlot = nextAckedStateSeqs,
            reportedRosterEpochBySlot = nextRosterEpochs,
        )
    }

    /**
     * Reads this account's trusted device-group context without taking `DeviceGroupRouter.mutex`
     * or `MarmotEngine` state-transition locks, so it is safe to call from managers, repositories,
     * and write transactions alike.
     */
    suspend fun readAccountDeviceContext(
        database: GizaDatabase,
        userPublicKey: HexKey,
    ): AccountDeviceContext {
        val normalizedUser = userPublicKey.lowercase()
        val engine = runCatching { database.marmotEngine }.getOrElse { e ->
            if (e is CancellationException) throw e
            return AccountDeviceContext.Unavailable(ownSlot = null)
        }
        val stores = engine.deviceStores
            ?.takeIf { it.ownerPublicKey.equals(normalizedUser, ignoreCase = true) }
            ?: return AccountDeviceContext.SingleDevice
        if (!engine.isActive) {
            return AccountDeviceContext.Unavailable(ownSlot = null)
        }
        val trust = runCatching { stores.trust.load() }.getOrElse { e ->
            if (e is CancellationException) throw e
            return AccountDeviceContext.Unavailable(ownSlot = null)
        } ?: return AccountDeviceContext.SingleDevice
        if (!trust.trustsDeviceGroup || trust.unlinked) {
            return AccountDeviceContext.SingleDevice
        }
        val ownSlot = trust.ownSlot.lowercase()
        val deviceGroupId = trust.trustedNostrGroupId?.lowercase()
            ?: return AccountDeviceContext.Unavailable(ownSlot = ownSlot)

        val groups = engine.manager?.deviceGroups
        val liveRoster = runCatching { groups?.roster() }.getOrElse { e ->
            if (e is CancellationException) throw e
            null
        }
        val (roster, madeSlots, rosterEpoch) = if (liveRoster != null) {
            val claims = runCatching {
                groups?.claims(deviceGroupId)?.mapNotNullTo(HashSet()) {
                    (it as? DeviceTagV1.Claim.Device)?.slot?.lowercase()
                }
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                null
            } ?: return AccountDeviceContext.Unavailable(ownSlot = ownSlot)
            val liveEpoch = runCatching {
                engine.manager?.groupManager?.getGroup(deviceGroupId)?.epoch
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                null
            } ?: runCatching {
                stores.mls.load(deviceGroupId)?.let { MlsGroupState.decodeTls(it).groupContext.epoch }
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                null
            } ?: return AccountDeviceContext.Unavailable(ownSlot = ownSlot)
            Triple(liveRoster, claims, liveEpoch)
        } else {
            val stateBytes = runCatching { stores.mls.load(deviceGroupId) }.getOrElse { e ->
                if (e is CancellationException) throw e
                null
            } ?: return AccountDeviceContext.Unavailable(ownSlot = ownSlot)
            val decodedState = runCatching { MlsGroupState.decodeTls(stateBytes) }.getOrElse { e ->
                if (e is CancellationException) throw e
                null
            } ?: return AccountDeviceContext.Unavailable(ownSlot = ownSlot)
            val decodedRoster = DeviceRosterRules.rosterOf(decodedState.groupContext.extensions)
                ?: return AccountDeviceContext.Unavailable(ownSlot = ownSlot)
            val restoredGroup = runCatching { MlsGroup.restore(decodedState, MarmotGroupPolicy) }.getOrElse { e ->
                if (e is CancellationException) throw e
                null
            } ?: return AccountDeviceContext.Unavailable(ownSlot = ownSlot)
            val view = restoredGroup.view()
            val suite = restoredGroup.cipherSuite
            val claims = (0 until view.leafCount).mapNotNullTo(HashSet()) { idx ->
                val leaf = view.leafNode(idx) ?: return@mapNotNullTo null
                (DeviceTagV1.read(leaf, decodedRoster, suite) as? DeviceTagV1.Claim.Device)?.slot?.lowercase()
            }
            Triple(decodedRoster, claims, decodedState.groupContext.epoch)
        }

        val removalDecisions = trust.removalDecisions.mapTo(HashSet()) { it.slot.lowercase() }
        val devices = roster.devices.map { entry ->
            val slot = entry.slot.lowercase()
            val isBeingRemoved = entry.status == DeviceStatusV1.LEAVING || slot in removalDecisions
            val isMoved = entry.status == DeviceStatusV1.MOVED
            val isMade = entry.tagSignatureKey != null && slot in madeSlots
            val isEligible = !isBeingRemoved && !isMoved && isMade
            val isActive = isEligible && entry.status == DeviceStatusV1.ACTIVE
            RosterDevice(
                slot = slot,
                label = entry.label,
                isActive = isActive,
                isEligible = isEligible,
            )
        }
        return AccountDeviceContext.LinkedGroup(
            ownSlot = ownSlot,
            devices = devices,
            rosterEpoch = rosterEpoch,
        )
    }

    private sealed interface ConfigReadResult {
        data class Loaded(val config: CeremonyLeadershipConfig) : ConfigReadResult
        data object Failed : ConfigReadResult
    }

    /**
     * Loads persisted leadership config, failing closed on storage or decode faults so a corrupt
     * local blob never causes silent fallback to empty config and split-brain leadership.
     */
    private suspend fun readConfig(
        database: GizaDatabase,
        userPublicKey: HexKey,
    ): ConfigReadResult {
        val engine = runCatching { database.marmotEngine }.getOrElse { e ->
            if (e is CancellationException) throw e
            return ConfigReadResult.Failed
        }
        val stores = engine.deviceStores
            ?.takeIf { engine.isActive && it.ownerPublicKey.equals(userPublicKey, ignoreCase = true) }
            ?: return ConfigReadResult.Failed
        return runCatching {
            ConfigReadResult.Loaded(stores.loadCeremonyLeadership())
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            ConfigReadResult.Failed
        }
    }

    private fun failClosedFor(accountContext: AccountDeviceContext): CeremonyLeadership.Passive {
        val ownSlot = when (accountContext) {
            is AccountDeviceContext.LinkedGroup -> accountContext.ownSlot
            is AccountDeviceContext.Unavailable -> accountContext.ownSlot
            AccountDeviceContext.SingleDevice -> null
        }
        return CeremonyLeadership.Passive(
            ownSlot = ownSlot,
            leaderSlot = null,
            leaderLabel = null,
            reason = CeremonyLeadership.Passive.Reason.ROSTER_UNAVAILABLE,
        )
    }

    /**
     * Checks whether [sessionId] is known locally as a terminal (`COMPLETE` or `FAILED`) ceremony
     * across ChillDKG, ShareRefresh, and ShareRepair tables:
     * - `true`: confirmed terminal (`COMPLETE` or `FAILED`).
     * - `false`: confirmed live/in-flight in one of the ceremony tables.
     * - `null`: not present locally in any ceremony table (e.g., an unarrived sibling ceremony or
     *   cleaned-up historical row).
     */
    internal suspend fun isTerminalCeremonySession(
        database: GizaDatabase,
        sessionId: HexKey,
        userPublicKey: HexKey,
    ): Boolean? {
        database.dkgSessionDao().getSessionById(sessionId, userPublicKey)?.let { row ->
            return row.stage == DkgRitualStage.COMPLETE || row.stage == DkgRitualStage.FAILED
        }
        database.shareRefreshDao().getSessionById(sessionId, userPublicKey)?.let { row ->
            return row.stage == ShareRefreshStage.COMPLETE || row.stage == ShareRefreshStage.FAILED
        }
        database.shareRepairDao().getSessionById(sessionId, userPublicKey)?.let { row ->
            return row.stage == ShareRepairStage.COMPLETE || row.stage == ShareRepairStage.FAILED
        }
        return null
    }

    private fun pinnedSlotFor(
        config: CeremonyLeadershipConfig,
        sessionId: HexKey?,
    ): HexKey? {
        val normalizedSession = sessionId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return config.pinnedDkgLeaderBySession[normalizedSession]
            ?.slot
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun resolveForDkgWithConfig(
        accountContext: AccountDeviceContext.LinkedGroup,
        config: CeremonyLeadershipConfig,
        dkgSessionId: HexKey? = null,
        ignoreRosterEpochBarrier: Boolean = false,
    ): CeremonyLeadership {
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        val activeSlots = accountContext.devices.filter { it.isActive }.mapTo(HashSet()) { it.slot }
        return resolve(
            accountContext = accountContext,
            ceremony = CeremonyContext(
                kind = CeremonyKind.CHILL_DKG,
                dkgSessionId = dkgSessionId,
                localHoldsShare = false,
                anchorSlot = config.anchorSlot,
                pinnedSlot = pinnedSlotFor(config, dkgSessionId),
                custodians = config.explicitCustodians(dkgSessionId, eligibleSlots),
                localAnchorPendingAck = config.hasUnackedLocalAnchorChange(accountContext.ownSlot, eligibleSlots),
                rosterEpochPendingAck = !ignoreRosterEpochBarrier &&
                    config.hasUnackedRosterEpoch(accountContext.ownSlot, activeSlots, accountContext.rosterEpoch),
            ),
        )
    }

    private fun resolveForShareRefreshWithConfig(
        accountContext: AccountDeviceContext.LinkedGroup,
        config: CeremonyLeadershipConfig,
        keyId: HexKey,
        targetGeneration: Int,
        localHoldsShare: Boolean,
        refreshSessionId: HexKey? = null,
        ignoreRosterEpochBarrier: Boolean = false,
    ): CeremonyLeadership {
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        val activeSlots = accountContext.devices.filter { it.isActive }.mapTo(HashSet()) { it.slot }
        return resolve(
            accountContext = accountContext,
            ceremony = CeremonyContext(
                kind = CeremonyKind.SHARE_REFRESH,
                dkgSessionId = keyId,
                localHoldsShare = localHoldsShare,
                anchorSlot = config.anchorSlot,
                pinnedSlot = pinnedSlotFor(config, refreshSessionId),
                custodians = config.explicitCustodians(keyId, eligibleSlots),
                confirmedHolders = config.confirmedHolders(keyId, eligibleSlots, targetGeneration),
                confirmedNonHolders = config.confirmedNonHolders(keyId, targetGeneration, eligibleSlots),
                confirmedYielded = config.confirmedYielded(keyId, targetGeneration, eligibleSlots),
                localYieldedNonHolder = config.hasSelfYielded(keyId, targetGeneration),
                localHeldRetractionAckedByAll = config.hasAllSiblingsAckedHeld(keyId, accountContext.ownSlot, eligibleSlots),
                localAnchorPendingAck = config.hasUnackedLocalAnchorChange(accountContext.ownSlot, eligibleSlots),
                rosterEpochPendingAck = !ignoreRosterEpochBarrier &&
                    config.hasUnackedRosterEpoch(accountContext.ownSlot, activeSlots, accountContext.rosterEpoch),
                localYieldRank = config.selfYieldRank(keyId, targetGeneration),
                confirmedYieldRankBySlot = config.confirmedYieldRankBySlot(keyId, targetGeneration, eligibleSlots),
            ),
        )
    }

    private fun resolveForShareRepairHelperWithConfig(
        accountContext: AccountDeviceContext.LinkedGroup,
        config: CeremonyLeadershipConfig,
        keyId: HexKey,
        generation: Int,
        localHoldsShare: Boolean,
        repairSessionId: HexKey? = null,
        ignoreRosterEpochBarrier: Boolean = false,
    ): CeremonyLeadership {
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        val activeSlots = accountContext.devices.filter { it.isActive }.mapTo(HashSet()) { it.slot }
        return resolve(
            accountContext = accountContext,
            ceremony = CeremonyContext(
                kind = CeremonyKind.SHARE_REPAIR_HELP,
                dkgSessionId = keyId,
                localHoldsShare = localHoldsShare,
                anchorSlot = config.anchorSlot,
                pinnedSlot = pinnedSlotFor(config, repairSessionId),
                custodians = config.explicitCustodians(keyId, eligibleSlots),
                confirmedHolders = config.confirmedHolders(keyId, eligibleSlots, generation),
                confirmedNonHolders = config.confirmedNonHolders(keyId, generation, eligibleSlots),
                confirmedYielded = config.confirmedYielded(keyId, generation, eligibleSlots),
                localYieldedNonHolder = config.hasSelfYielded(keyId, generation),
                localHeldRetractionAckedByAll = config.hasAllSiblingsAckedHeld(keyId, accountContext.ownSlot, eligibleSlots),
                localAnchorPendingAck = config.hasUnackedLocalAnchorChange(accountContext.ownSlot, eligibleSlots),
                rosterEpochPendingAck = !ignoreRosterEpochBarrier &&
                    config.hasUnackedRosterEpoch(accountContext.ownSlot, activeSlots, accountContext.rosterEpoch),
                localYieldRank = config.selfYieldRank(keyId, generation),
                confirmedYieldRankBySlot = config.confirmedYieldRankBySlot(keyId, generation, eligibleSlots),
            ),
        )
    }

    private fun resolveForShareRepairTargetWithConfig(
        accountContext: AccountDeviceContext.LinkedGroup,
        config: CeremonyLeadershipConfig,
        keyId: HexKey,
        repairSessionId: HexKey? = null,
        ignoreRosterEpochBarrier: Boolean = false,
    ): CeremonyLeadership {
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        val activeSlots = accountContext.devices.filter { it.isActive }.mapTo(HashSet()) { it.slot }
        return resolve(
            accountContext = accountContext,
            ceremony = CeremonyContext(
                kind = CeremonyKind.SHARE_REPAIR_TARGET,
                dkgSessionId = keyId,
                localHoldsShare = false,
                anchorSlot = config.anchorSlot,
                pinnedSlot = pinnedSlotFor(config, repairSessionId),
                custodians = config.explicitCustodians(keyId, eligibleSlots),
                localAnchorPendingAck = config.hasUnackedLocalAnchorChange(accountContext.ownSlot, eligibleSlots),
                rosterEpochPendingAck = !ignoreRosterEpochBarrier &&
                    config.hasUnackedRosterEpoch(accountContext.ownSlot, activeSlots, accountContext.rosterEpoch),
            ),
        )
    }

    /**
     * Atomically resolves and durably pins `(leaderSlot, latestConfig.anchorVersion)` for in-flight
     * ceremony [sessionId] from a single fresh [CeremonyLeadershipConfig] snapshot under
     * `ceremonyLeadershipMutex`, failing closed (`Passive(ROSTER_UNAVAILABLE)`) if the write fails.
     *
     * When [allowReplaceOrphanedPin] is true and [sessionId] is currently pinned to a slot that is
     * no longer eligible in [accountContext] (unlinked/removed), the surviving eligible leader
     * atomically reclaims the pin to its own slot.
     */
    private suspend fun pinCeremonyLeaderIfUnset(
        database: GizaDatabase,
        userPublicKey: HexKey,
        sessionId: HexKey,
        accountContext: AccountDeviceContext.LinkedGroup,
        allowReplaceOrphanedPin: Boolean = false,
        resolveWithConfig: (CeremonyLeadershipConfig, Boolean) -> CeremonyLeadership,
    ): CeremonyLeadership {
        val normalizedSession = sessionId.trim().lowercase()
        if (normalizedSession.isEmpty()) return failClosedFor(accountContext)
        val engine = runCatching { database.marmotEngine }.getOrElse { e ->
            if (e is CancellationException) throw e
            return failClosedFor(accountContext)
        }
        val stores = engine.deviceStores
            ?.takeIf { engine.isActive && it.ownerPublicKey.equals(userPublicKey, ignoreCase = true) }
            ?: return failClosedFor(accountContext)
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        var resolvedDuringPin: CeremonyLeadership? = null
        val wrotePin = runCatching {
            stores.pinDkgSessionLeaderIfUnset(
                dkgSessionId = normalizedSession,
                allowReplaceExisting = allowReplaceOrphanedPin,
            ) { latestConfig ->
                val existingPin = latestConfig.pinnedDkgLeaderBySession[normalizedSession]
                val canReclaimOrphan = allowReplaceOrphanedPin &&
                    existingPin != null &&
                    existingPin.slot.trim().lowercase() !in eligibleSlots
                val leadership = resolveWithConfig(latestConfig, canReclaimOrphan)
                resolvedDuringPin = leadership
                if (existingPin != null && !canReclaimOrphan) {
                    return@pinDkgSessionLeaderIfUnset null
                }
                if (canReclaimOrphan && !leadership.isLeader) {
                    return@pinDkgSessionLeaderIfUnset null
                }
                val leaderSlot = leadership.leaderSlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    ?: return@pinDkgSessionLeaderIfUnset null
                PinnedDkgLeader(slot = leaderSlot, anchorVersion = latestConfig.anchorVersion)
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            return failClosedFor(accountContext)
        }
        if (wrotePin) {
            runCatching { engine.scheduleDeviceGroupRoomSyncPump() }.onFailure { e ->
                if (e is CancellationException) throw e
            }
            val freshConfig = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
                ?: return failClosedFor(accountContext)
            return resolveWithConfig(freshConfig, false)
        }
        return resolvedDuringPin ?: failClosedFor(accountContext)
    }

    suspend fun resolveForDkg(
        database: GizaDatabase,
        userPublicKey: HexKey,
        dkgSessionId: HexKey? = null,
    ): CeremonyLeadership {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) {
            return resolve(accountContext, CeremonyContext(kind = CeremonyKind.CHILL_DKG, dkgSessionId = dkgSessionId))
        }
        if (accountContext !is AccountDeviceContext.LinkedGroup) {
            return failClosedFor(accountContext)
        }
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return failClosedFor(accountContext)
        return resolveForDkgWithConfig(accountContext, config, dkgSessionId)
    }

    /**
     * Resolves and durably pins the acting `deviceSlot` (plus its matching logical `anchorVersion`
     * from a single atomic snapshot under `ceremonyLeadershipMutex`) for ChillDKG session
     * [dkgSessionId] if not already pinned, before any `HOST_KEY` / `ROUND_1` contribution is
     * emitted, and schedules Device Group custody replication so siblings converge via the CRDT
     * rule `(min anchorVersion, min lowercase slot)`.
     *
     * Fails closed (`Passive(ROSTER_UNAVAILABLE)`) if the durable pin write fails so a device
     * never emits DKG wire events without a persisted pin. Must be called OUTSIDE Room
     * `withWriteTransaction` (no-op for single-device accounts).
     */
    suspend fun pinDkgLeaderIfUnset(
        database: GizaDatabase,
        userPublicKey: HexKey,
        dkgSessionId: HexKey,
    ): CeremonyLeadership {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) {
            return resolve(accountContext, CeremonyContext(kind = CeremonyKind.CHILL_DKG, dkgSessionId = dkgSessionId))
        }
        if (accountContext !is AccountDeviceContext.LinkedGroup) {
            return failClosedFor(accountContext)
        }
        return pinCeremonyLeaderIfUnset(
            database = database,
            userPublicKey = userPublicKey,
            sessionId = dkgSessionId,
            accountContext = accountContext,
        ) { latestConfig, _ ->
            resolveForDkgWithConfig(accountContext, latestConfig, dkgSessionId)
        }
    }

    /**
     * Whether this device is authorized to abandon ChillDKG session [dkgSessionId].
     *
     * Normally only the current ceremony leader (`resolveForDkg(...).isLeader`, bypassing the
     * lagging-sibling roster-epoch wait so an offline sibling never blocks abandonment) may abandon.
     * When an in-flight session is pinned to a `deviceSlot` that has since been removed/unlinked
     * from the Device Roster (no longer eligible in `accountContext.devices`), the surviving
     * roster leader is authorized to abandon the orphaned session (emitting `FAILURE` to unblock a
     * fresh ceremony in the room while still never emitting conflicting `HOST_KEY`/`ROUND_1` for
     * the old session).
     */
    suspend fun canAbandonDkg(
        database: GizaDatabase,
        userPublicKey: HexKey,
        dkgSessionId: HexKey,
    ): Boolean {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) return true
        if (accountContext !is AccountDeviceContext.LinkedGroup) return false
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return false
        if (resolveForDkgWithConfig(accountContext, config, dkgSessionId, ignoreRosterEpochBarrier = true).isLeader) {
            return true
        }
        val normalizedSession = dkgSessionId.trim().lowercase().takeIf { it.isNotEmpty() } ?: return false
        val pinnedSlot = config.pinnedDkgLeaderBySession[normalizedSession]?.slot?.trim()?.lowercase()
            ?: return false
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        if (pinnedSlot in eligibleSlots) return false
        return resolveForDkgWithConfig(accountContext, config, dkgSessionId = null, ignoreRosterEpochBarrier = true).isLeader
    }

    suspend fun resolveForShareRefresh(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        baseGeneration: Int? = null,
        refreshSessionId: HexKey? = null,
    ): CeremonyLeadership {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) {
            return resolve(
                accountContext,
                CeremonyContext(kind = CeremonyKind.SHARE_REFRESH, dkgSessionId = key.id),
            )
        }
        if (accountContext !is AccountDeviceContext.LinkedGroup) {
            return failClosedFor(accountContext)
        }
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return failClosedFor(accountContext)
        val activeShares = ShareGenerations.active(database, key)
        val targetGeneration = baseGeneration ?: activeShares.generation
        val localHoldsShare = if (baseGeneration != null) {
            ShareGenerations.at(database, key, baseGeneration)?.secretShare != null
        } else {
            activeShares.secretShare != null
        }
        return resolveForShareRefreshWithConfig(
            accountContext = accountContext,
            config = config,
            keyId = key.id,
            targetGeneration = targetGeneration,
            localHoldsShare = localHoldsShare,
            refreshSessionId = refreshSessionId,
        )
    }

    /**
     * Atomically resolves and durably pins the acting `deviceSlot` for in-flight ShareRefresh
     * session [refreshSessionId] before any `PROPOSAL`/`ROUND_1`/`ROUND_2` or confirmation claim
     * is emitted, preventing dual-leader collisions across `ACTIVE`/`INACTIVE` or removal
     * transitions on dual-holder siblings.
     */
    suspend fun pinShareRefreshLeaderIfUnset(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        baseGeneration: Int? = null,
        refreshSessionId: HexKey,
    ): CeremonyLeadership {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) {
            return resolve(
                accountContext,
                CeremonyContext(kind = CeremonyKind.SHARE_REFRESH, dkgSessionId = key.id),
            )
        }
        if (accountContext !is AccountDeviceContext.LinkedGroup) {
            return failClosedFor(accountContext)
        }
        val activeShares = ShareGenerations.active(database, key)
        val targetGeneration = baseGeneration ?: activeShares.generation
        val localHoldsShare = if (baseGeneration != null) {
            ShareGenerations.at(database, key, baseGeneration)?.secretShare != null
        } else {
            activeShares.secretShare != null
        }
        return pinCeremonyLeaderIfUnset(
            database = database,
            userPublicKey = userPublicKey,
            sessionId = refreshSessionId,
            accountContext = accountContext,
        ) { latestConfig, _ ->
            resolveForShareRefreshWithConfig(
                accountContext = accountContext,
                config = latestConfig,
                keyId = key.id,
                targetGeneration = targetGeneration,
                localHoldsShare = localHoldsShare,
                refreshSessionId = refreshSessionId,
            )
        }
    }

    /**
     * Whether this device is authorized to abandon ShareRefresh session [refreshSessionId]:
     * either the pinned/current leader, or — when the pinned leader slot has been removed/unlinked
     * from the Device Roster — the surviving eligible share-holding leader (emitting `FAILURE` to
     * unblock a fresh rotation without ever emitting conflicting `ROUND_1`/`ROUND_2`, and never
     * blocked behind an offline sibling's roster-epoch ack).
     */
    suspend fun canAbandonShareRefresh(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        baseGeneration: Int,
        refreshSessionId: HexKey,
    ): Boolean {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) return true
        if (accountContext !is AccountDeviceContext.LinkedGroup) return false
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return false
        val localHoldsShare = ShareGenerations.at(database, key, baseGeneration)?.secretShare != null
        if (
            resolveForShareRefreshWithConfig(
                accountContext = accountContext,
                config = config,
                keyId = key.id,
                targetGeneration = baseGeneration,
                localHoldsShare = localHoldsShare,
                refreshSessionId = refreshSessionId,
                ignoreRosterEpochBarrier = true,
            ).isLeader
        ) {
            return true
        }
        val normalizedSession = refreshSessionId.trim().lowercase().takeIf { it.isNotEmpty() } ?: return false
        val pinnedSlot = config.pinnedDkgLeaderBySession[normalizedSession]?.slot?.trim()?.lowercase()
            ?: return false
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        if (pinnedSlot in eligibleSlots) return false
        return resolveForShareRefreshWithConfig(
            accountContext = accountContext,
            config = config,
            keyId = key.id,
            targetGeneration = baseGeneration,
            localHoldsShare = localHoldsShare,
            refreshSessionId = null,
            ignoreRosterEpochBarrier = true,
        ).isLeader
    }

    suspend fun resolveForShareRepairHelper(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        generation: Int,
        repairSessionId: HexKey? = null,
    ): CeremonyLeadership {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) {
            return resolve(
                accountContext,
                CeremonyContext(kind = CeremonyKind.SHARE_REPAIR_HELP, dkgSessionId = key.id),
            )
        }
        if (accountContext !is AccountDeviceContext.LinkedGroup) {
            return failClosedFor(accountContext)
        }
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return failClosedFor(accountContext)
        val localHoldsShare = ShareGenerations.at(database, key, generation)?.secretShare != null
        return resolveForShareRepairHelperWithConfig(
            accountContext = accountContext,
            config = config,
            keyId = key.id,
            generation = generation,
            localHoldsShare = localHoldsShare,
            repairSessionId = repairSessionId,
        )
    }

    /**
     * Atomically resolves and durably pins the acting helper `deviceSlot` for in-flight
     * ShareRepair session [repairSessionId] before emitting any `SHARE`/`SIGMA` messages.
     *
     * When [allowOrphanTakeover] is true (caller has verified no `SHARE`/`SIGMA` contribution has
     * been emitted for this account yet) and [repairSessionId] is pinned to a departed/unlinked
     * slot, the surviving eligible helper leader atomically reclaims the pin so the target is
     * never left waiting forever.
     */
    suspend fun pinShareRepairHelperLeaderIfUnset(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        generation: Int,
        repairSessionId: HexKey,
        allowOrphanTakeover: Boolean = false,
    ): CeremonyLeadership {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) {
            return resolve(
                accountContext,
                CeremonyContext(kind = CeremonyKind.SHARE_REPAIR_HELP, dkgSessionId = key.id),
            )
        }
        if (accountContext !is AccountDeviceContext.LinkedGroup) {
            return failClosedFor(accountContext)
        }
        val localHoldsShare = ShareGenerations.at(database, key, generation)?.secretShare != null
        return pinCeremonyLeaderIfUnset(
            database = database,
            userPublicKey = userPublicKey,
            sessionId = repairSessionId,
            accountContext = accountContext,
            allowReplaceOrphanedPin = allowOrphanTakeover,
        ) { latestConfig, ignoreSessionPin ->
            resolveForShareRepairHelperWithConfig(
                accountContext = accountContext,
                config = latestConfig,
                keyId = key.id,
                generation = generation,
                localHoldsShare = localHoldsShare,
                repairSessionId = if (ignoreSessionPin) null else repairSessionId,
            )
        }
    }

    /**
     * True iff [repairSessionId] is pinned to a departed/unlinked helper slot and THIS device is
     * the surviving eligible share-holding helper leader for `(key, generation)`.
     */
    suspend fun canTakeOverOrphanedShareRepairHelper(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        generation: Int,
        repairSessionId: HexKey,
    ): Boolean {
        val accountContext = readAccountDeviceContext(database, userPublicKey) as? AccountDeviceContext.LinkedGroup
            ?: return false
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return false
        val pinnedSlot = pinnedSlotFor(config, repairSessionId) ?: return false
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        if (pinnedSlot in eligibleSlots) return false
        val localHoldsShare = ShareGenerations.at(database, key, generation)?.secretShare != null
        return resolveForShareRepairHelperWithConfig(
            accountContext = accountContext,
            config = config,
            keyId = key.id,
            generation = generation,
            localHoldsShare = localHoldsShare,
            repairSessionId = null,
        ).isLeader
    }

    suspend fun resolveForShareRepairTarget(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        repairSessionId: HexKey? = null,
    ): CeremonyLeadership {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) {
            return resolve(
                accountContext,
                CeremonyContext(kind = CeremonyKind.SHARE_REPAIR_TARGET, dkgSessionId = key.id),
            )
        }
        if (accountContext !is AccountDeviceContext.LinkedGroup) {
            return failClosedFor(accountContext)
        }
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return failClosedFor(accountContext)
        return resolveForShareRepairTargetWithConfig(
            accountContext = accountContext,
            config = config,
            keyId = key.id,
            repairSessionId = repairSessionId,
        )
    }

    /**
     * Atomically resolves and durably pins the acting target `deviceSlot` for in-flight
     * ShareRepair session [repairSessionId] before emitting `REQUEST`/`DONE`.
     */
    suspend fun pinShareRepairTargetLeaderIfUnset(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        repairSessionId: HexKey,
    ): CeremonyLeadership = pinShareRepairTargetLeaderIfUnset(
        database = database,
        userPublicKey = userPublicKey,
        keyId = key.id,
        repairSessionId = repairSessionId,
    )

    /**
     * Overload accepting [keyId] directly so production enrollment handovers
     * (`PromotionManager.takeHandover`) can durably pin the repair session ID BEFORE entering the
     * Room write transaction that materializes the key row and emits `REQUEST`.
     */
    suspend fun pinShareRepairTargetLeaderIfUnset(
        database: GizaDatabase,
        userPublicKey: HexKey,
        keyId: HexKey,
        repairSessionId: HexKey,
    ): CeremonyLeadership {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) {
            return resolve(
                accountContext,
                CeremonyContext(kind = CeremonyKind.SHARE_REPAIR_TARGET, dkgSessionId = keyId),
            )
        }
        if (accountContext !is AccountDeviceContext.LinkedGroup) {
            return failClosedFor(accountContext)
        }
        return pinCeremonyLeaderIfUnset(
            database = database,
            userPublicKey = userPublicKey,
            sessionId = repairSessionId,
            accountContext = accountContext,
        ) { latestConfig, _ ->
            resolveForShareRepairTargetWithConfig(
                accountContext = accountContext,
                config = latestConfig,
                keyId = keyId,
                repairSessionId = repairSessionId,
            )
        }
    }

    /**
     * True iff [sessionId] is durably pinned to THIS device's `ownSlot` on a linked device group
     * (always `true` for single-device accounts). Used inside transactional entry points such as
     * `ShareRepairManager.requestRepairLocked` to enforce that callers pinned the session before
     * entering Room `withWriteTransaction`.
     */
    internal suspend fun hasOwnSessionPin(
        database: GizaDatabase,
        userPublicKey: HexKey,
        sessionId: HexKey,
    ): Boolean {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) return true
        if (accountContext !is AccountDeviceContext.LinkedGroup) return false
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return false
        val pinnedSlot = pinnedSlotFor(config, sessionId) ?: return false
        return pinnedSlot.equals(accountContext.ownSlot, ignoreCase = true)
    }

    /**
     * True iff [sessionId] is pinned in `ceremony_leadership` to a `deviceSlot` that is no longer
     * eligible in the account's Device Roster (e.g. removed/unlinked mid-ceremony).
     */
    suspend fun isOrphanedPinnedSession(
        database: GizaDatabase,
        userPublicKey: HexKey,
        sessionId: HexKey,
    ): Boolean {
        val accountContext = readAccountDeviceContext(database, userPublicKey) as? AccountDeviceContext.LinkedGroup
            ?: return false
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return false
        val pinnedSlot = pinnedSlotFor(config, sessionId) ?: return false
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        return pinnedSlot !in eligibleSlots
    }

    /**
     * Whether this device is authorized to abandon ShareRepair [session] (either as target or as
     * helper):
     * - Normally only the current/pinned leader for that role may abandon.
     * - When the pinned target/helper leader slot has been removed/unlinked from the Device Roster
     *   (`pinnedSlot !in eligibleSlots`), the surviving eligible leader for that role is
     *   authorized to abandon the orphaned repair locally so `replayPending` and `sharesSummary`
     *   are never wedged.
     */
    suspend fun canAbandonShareRepair(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        session: ShareRepairSession,
    ): Boolean {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) return true
        if (accountContext !is AccountDeviceContext.LinkedGroup) return false
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return false
        val isTarget = session.userPublicKey.equals(session.targetPublicKey, ignoreCase = true)
        val currentLeader = if (isTarget) {
            resolveForShareRepairTargetWithConfig(
                accountContext = accountContext,
                config = config,
                keyId = key.id,
                repairSessionId = session.id,
                ignoreRosterEpochBarrier = true,
            ).isLeader
        } else {
            val localHoldsShare = ShareGenerations.at(database, key, session.generation)?.secretShare != null
            resolveForShareRepairHelperWithConfig(
                accountContext = accountContext,
                config = config,
                keyId = key.id,
                generation = session.generation,
                localHoldsShare = localHoldsShare,
                repairSessionId = session.id,
                ignoreRosterEpochBarrier = true,
            ).isLeader
        }
        if (currentLeader) return true
        val pinnedSlot = pinnedSlotFor(config, session.id) ?: return false
        val eligibleSlots = accountContext.devices.filter { it.isEligible }.mapTo(HashSet()) { it.slot }
        if (pinnedSlot in eligibleSlots) return false
        return if (isTarget) {
            resolveForShareRepairTargetWithConfig(
                accountContext = accountContext,
                config = config,
                keyId = key.id,
                repairSessionId = null,
                ignoreRosterEpochBarrier = true,
            ).isLeader
        } else {
            val localHoldsShare = ShareGenerations.at(database, key, session.generation)?.secretShare != null
            resolveForShareRepairHelperWithConfig(
                accountContext = accountContext,
                config = config,
                keyId = key.id,
                generation = session.generation,
                localHoldsShare = localHoldsShare,
                repairSessionId = null,
                ignoreRosterEpochBarrier = true,
            ).isLeader
        }
    }

    /**
     * Scans this device's local FROST share custody for [userPublicKey]:
     * - [LocalShareSnapshot.heldGenerations] records ONLY keys whose **active** generation currently
     *   has a non-null `secretShare` (so historical/retiring gen-0 shares are never advertised as
     *   current gen-1+ custodians).
     * - [LocalShareSnapshot.nonHolderGenerations] records generation-pinned non-holder attestations:
     *   both completed local keys with `active.secretShare == null` and any `(keyId, gen)` advertised
     *   in [knownSiblingHoldings] that this device does not hold locally (so newly linked siblings
     *   without prior `DkgSession` rows still converge custody cleanly).
     */
    suspend fun localShareSnapshot(
        database: GizaDatabase,
        userPublicKey: HexKey,
        knownSiblingHoldings: Map<HexKey, Map<HexKey, Int>> = emptyMap(),
    ): LocalShareSnapshot {
        val normalizedUser = userPublicKey.lowercase()
        val heldGenerations = linkedMapOf<HexKey, Int>()
        val nonHolderGenerations = linkedMapOf<HexKey, Int>()
        val completedById = hashMapOf<HexKey, DkgSession>()
        for (session in database.dkgSessionDao().getCompletedSessionsForUser(normalizedUser)) {
            val id = session.id.trim().lowercase()
            if (!CeremonyCustodyPayloadV1.isValidHex64(id)) continue
            completedById[id] = session
            val active = ShareGenerations.active(database, session)
            if (active.secretShare != null) {
                if (heldGenerations.size < CeremonyCustodyPayloadV1.MAX_HELD_KEYS) {
                    heldGenerations[id] = active.generation
                }
            } else {
                if (nonHolderGenerations.size < CeremonyCustodyPayloadV1.MAX_HELD_KEYS) {
                    nonHolderGenerations[id] = active.generation
                }
            }
        }
        val highestSiblingGenByKey = linkedMapOf<HexKey, Int>()
        knownSiblingHoldings.values.forEach { genByKey ->
            genByKey.forEach { (rawKey, gen) ->
                val id = rawKey.trim().lowercase()
                if (CeremonyCustodyPayloadV1.isValidHex64(id) && gen >= 0) {
                    val existing = highestSiblingGenByKey[id]
                    if (existing == null || gen > existing) {
                        highestSiblingGenByKey[id] = gen
                    }
                }
            }
        }
        for ((id, siblingGen) in highestSiblingGenByKey.entries.sortedBy { it.key }) {
            val localHeldGen = heldGenerations[id]
            if (localHeldGen != null && siblingGen <= localHeldGen) continue
            val localSession = completedById[id]
                ?: database.dkgSessionDao().getSessionById(id, normalizedUser)
                    ?.takeIf { it.stage == DkgRitualStage.COMPLETE && it.userPublicKey.equals(normalizedUser, ignoreCase = true) }
            val holdsAtGen = localSession != null && ShareGenerations.at(database, localSession, siblingGen)?.secretShare != null
            if (holdsAtGen) continue
            val currentNonHolder = nonHolderGenerations[id]
            if (currentNonHolder != null) {
                if (siblingGen > currentNonHolder) {
                    nonHolderGenerations[id] = siblingGen
                }
            } else if (nonHolderGenerations.size < CeremonyCustodyPayloadV1.MAX_HELD_KEYS) {
                nonHolderGenerations[id] = siblingGen
            }
        }
        return LocalShareSnapshot(
            heldGenerations = heldGenerations,
            nonHolderGenerations = nonHolderGenerations,
        )
    }

    /**
     * Asynchronous, lock-safe notification after a ceremony changes this device's active share
     * holdings (ChillDKG complete, ShareRefresh complete, or ShareRepair target complete).
     *
     * Schedules the engine's Device Group room-sync pump rather than acquiring
     * `DeviceGroupRouter.mutex` inline, preserving lock ordering
     * (`DeviceGroupRouter.mutex -> stateTransitionMutex`) and avoiding relay I/O inside Room
     * write transactions or `withStateTransition`.
     */
    suspend fun notifyLocalShareHoldingsChanged(
        database: GizaDatabase,
        userPublicKey: HexKey,
    ) {
        val engine = runCatching { database.marmotEngine }.getOrElse { e ->
            if (e is CancellationException) throw e
            return
        }
        if (!engine.isActive) return
        val stores = engine.deviceStores
            ?.takeIf { it.ownerPublicKey.equals(userPublicKey, ignoreCase = true) }
            ?: return
        val trust = runCatching { stores.trust.load() }.getOrElse { e ->
            if (e is CancellationException) throw e
            return
        } ?: return
        if (!trust.trustsDeviceGroup || trust.unlinked) return
        engine.scheduleDeviceGroupRoomSyncPump()
    }

    /**
     * True iff no other eligible sibling in the account's Device Roster is currently holding (or
     * unconfirmed for) `(key.id, generation)`. Used to ensure a passive sibling never steals
     * custody while the active custodian is still present in the Device Roster, while unlocking
     * takeover/self-repair immediately once the lost custodian has been removed.
     */
    suspend fun hasNoOtherEligibleCustodianFor(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        generation: Int,
    ): Boolean {
        val accountContext = readAccountDeviceContext(database, userPublicKey)
        if (accountContext is AccountDeviceContext.SingleDevice) return true
        if (accountContext !is AccountDeviceContext.LinkedGroup) return false
        val config = (readConfig(database, userPublicKey) as? ConfigReadResult.Loaded)?.config
            ?: return false
        val otherEligible = accountContext.devices
            .filter { it.isEligible && it.slot != accountContext.ownSlot }
            .mapTo(HashSet()) { it.slot }
        if (otherEligible.isEmpty()) return true
        val confirmedNonHolders = config.confirmedNonHolders(key.id, generation, otherEligible)
        return otherEligible.all { it in confirmedNonHolders }
    }

    /**
     * True when this device is the `SHARE_REPAIR_TARGET` leader for [key], the account is `LIVE`
     * in the active generation with `secretShare == null`, no other eligible sibling holds the
     * active share (e.g. after custodian removal), and either local recovery data or enough `LIVE`
     * peers exist to restore the share.
     */
    suspend fun canRecoverMissingLiveShare(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
    ): Boolean {
        if (key.stage != DkgRitualStage.COMPLETE) return false
        val active = ShareGenerations.active(database, key)
        if (active.secretShare != null) return false
        val isLive = active.roster.any {
            it.memberPublicKey.equals(userPublicKey, ignoreCase = true) && it.standing == ShareStanding.LIVE
        }
        if (!isLive) return false
        if (!resolveForShareRepairTarget(database, userPublicKey, key).isLeader) return false
        if (!hasNoOtherEligibleCustodianFor(database, userPublicKey, key, active.generation)) return false
        val canRecoverLocally = hasRecoveryDataChain(database, key, active.generation)
        if (canRecoverLocally) return true
        val livePeers = active.roster.count {
            it.standing == ShareStanding.LIVE && !it.memberPublicKey.equals(userPublicKey, ignoreCase = true)
        }
        return livePeers >= key.threshold
    }

    private suspend fun hasRecoveryDataChain(
        database: GizaDatabase,
        key: DkgSession,
        targetGeneration: Int,
    ): Boolean {
        if (key.recoveryData == null) return false
        if (targetGeneration == 0) return true
        val byGen = database.keyShareDao().getGenerations(key.id, key.userPublicKey).associateBy { it.generation }
        for (gen in 1..targetGeneration) {
            if (byGen[gen]?.recoveryData == null) return false
        }
        return true
    }

    /**
     * Explicit custodian-loss recovery / custody takeover for a surviving device that observed a
     * ceremony passively (holds `secretShare == null` while the account is `LIVE` in the group key)
     * and has since become the ceremony leader (e.g. after removing a lost custodian device).
     *
     * Uses ChillDKG + FrostRefresh public recovery data (`ShareGenerations.recover`) and verifies
     * the recovered share against the active generation's public share before persisting inside a
     * Room write transaction — works even for 2-of-2 groups where `ShareRepair` cannot run. For
     * NIP-46 per-device host keys where recovery data was encrypted to the lost device's host key,
     * returns `false` (use [ShareRepairManager.requestRepair] when `n >= t + 1`).
     */
    suspend fun recoverShareForCustodyTakeover(
        database: GizaDatabase,
        userPublicKey: HexKey,
        key: DkgSession,
        nostrPrivateKey: ByteArray,
    ): Boolean {
        if (key.stage != DkgRitualStage.COMPLETE) return false
        val active = ShareGenerations.active(database, key)
        if (active.secretShare != null) return true
        val myEntry = active.roster.firstOrNull {
            it.memberPublicKey.equals(userPublicKey, ignoreCase = true) && it.standing == ShareStanding.LIVE
        } ?: return false
        val publicShares = active.publicShares ?: return false
        val expectedPublicShare = publicShares.getOrNull(myEntry.participantId) ?: return false

        // Only allow takeover when this device is the deterministic repair-target leader AND no
        // other eligible sibling in the Device Roster still holds the active generation's share.
        val leadership = resolveForShareRepairTarget(database, userPublicKey, key)
        if (!leadership.isLeader) return false
        if (!hasNoOtherEligibleCustodianFor(database, userPublicKey, key, active.generation)) return false

        val hostSecretKey = ChillDkgRitualManager.deriveHostSecretKey(nostrPrivateKey)
        val recovered = ShareGenerations.recover(database, key, hostSecretKey)[active.generation]
            ?: return false
        if (recovered.publicKey() != expectedPublicShare) return false

        val persisted = database.withWriteTransaction {
            val freshKey = database.dkgSessionDao().getSessionById(key.id, key.userPublicKey)
                ?: return@withWriteTransaction false
            if (freshKey.stage != DkgRitualStage.COMPLETE) return@withWriteTransaction false
            val freshActive = ShareGenerations.active(database, freshKey)
            if (freshActive.secretShare != null) return@withWriteTransaction true
            if (freshActive.generation != active.generation) return@withWriteTransaction false
            val freshEntry = freshActive.roster.firstOrNull {
                it.memberPublicKey.equals(userPublicKey, ignoreCase = true) && it.standing == ShareStanding.LIVE
            } ?: return@withWriteTransaction false
            val freshExpected = freshActive.publicShares?.getOrNull(freshEntry.participantId)
                ?: return@withWriteTransaction false
            if (recovered.publicKey() != freshExpected) return@withWriteTransaction false
            val now = Clock.System.now()
            if (freshActive.generation == 0) {
                database.dkgSessionDao().upsert(freshKey.copy(secretShare = recovered.value.toHex(), updatedAt = now))
            } else {
                val freshRow = database.keyShareDao().getGeneration(freshKey.id, freshKey.userPublicKey, freshActive.generation)
                    ?: return@withWriteTransaction false
                database.keyShareDao().upsert(freshRow.copy(secretShare = recovered.value.toHex(), updatedAt = now))
            }
            true
        }
        if (persisted) {
            notifyLocalShareHoldingsChanged(database, userPublicKey)
        }
        return persisted
    }
}
