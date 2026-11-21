package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoleId
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoster
import fr.acinq.bitcoin.utils.Either

/**
 * The confederation's roster (upstream's RPD), derived the same way on every device from what the
 * groups signed in Part A (docs/confederation.md, Phase 10).
 *
 * A roster is hashed into every step of the DKG, so two devices that order it differently do not
 * get a weaker key -- they get no key, the same rule ChillDKG's host-key ordering follows
 * (docs/shared-key-ceremony.md). Every choice here is therefore a sort, never a "first come":
 *
 * ```
 * version 1, config_seq 1, outer_epoch 1, previous hash zero        genesis
 * outer threshold  = the proposal's T
 * groups           = the proposal's group npubs, sorted bytewise; groupId = index
 *   share_epoch    = 1
 *   threshold      = the group's sealed threshold
 *   roles          = the group's sealed admins, sorted bytewise; adminId = index
 *     entity_id    = the admin's nostr pubkey
 *     host key     = this role's, from the ceremony
 * attestation_ref  = TaggedHash(ATTESTATION_TAG, proposal id ‖ acceptance ids in groupId order)
 * ```
 *
 * Upstream offers no builder, only [ConfederationRoster.fromData] over canonical bytes, so this
 * writes them: big-endian integers, 33-byte compressed host keys, a 96-byte header, 20 bytes a
 * group and 69 a role. `fromData` then checks everything upstream checks.
 */
object ConfederationRosterBuilder {
    /** Protocol tags, spelled the house way: hash inputs, not brand strings. */
    const val ATTESTATION_TAG = "mantra/confederation/attestation/v1"
    const val HOST_KEY_TAG = "mantra/confederation/host-key/v1"

    private val MAGIC = "CRPD".encodeToByteArray()
    private const val VERSION = 1
    private const val GENESIS: Long = 1

    /** One role before its host key is known: an admin of a group, at its place in the roster. */
    data class Seat(val group: HexKey, val admin: HexKey, val roleId: ConfederationRoleId)

    /**
     * Everything about the roster but the host keys, which only the ceremony brings. Built by
     * [plan] from the proposal and the opened acceptances, by every participant on their own.
     */
    class Plan internal constructor(
        val proposal: ConfederationProposalEvent.Proposal,
        /** The groups in roster order: sorted bytewise, so groupId is the index. */
        val groups: List<HexKey>,
        val adminLists: Map<HexKey, ConfederationAdminList>,
        val acceptanceIds: Map<HexKey, HexKey>,
        val attestationRef: ByteVector32,
    ) {
        /** Every role, in roster order: by group, then by admin. */
        val seats: List<Seat> = groups.flatMapIndexed { groupId, group ->
            adminLists.getValue(group).admins.mapIndexed { adminId, admin ->
                Seat(group, admin, ConfederationRoleId(groupId.toUInt(), adminId.toUInt()))
            }
        }

        fun seatOf(roleId: ConfederationRoleId): Seat? = seats.firstOrNull { it.roleId == roleId }

        fun seatOf(group: HexKey, admin: HexKey): Seat? = seats.firstOrNull { it.group == group && it.admin == admin }

        /** Every role one person holds: one per group they are an admin of. */
        fun seatsOf(admin: HexKey): List<Seat> = seats.filter { it.admin == admin }

        /** Every person with a role, once each. */
        val people: List<HexKey> get() = seats.map { it.admin }.distinct()

        /** The roster's canonical bytes, given every role's host key. */
        fun encode(hostKeys: Map<ConfederationRoleId, PublicKey>): ByteArray {
            require(hostKeys.keys == seats.map { it.roleId }.toSet()) { "a host key for exactly every role" }
            val out = ArrayList<Byte>()
            fun u32(v: Long) = (3 downTo 0).forEach { out += (v ushr (8 * it)).toByte() }
            fun u64(v: Long) = (7 downTo 0).forEach { out += (v ushr (8 * it)).toByte() }
            fun bytes(b: ByteArray) = b.forEach { out += it }

            bytes(MAGIC)
            u32(VERSION.toLong())
            u64(GENESIS)
            u64(GENESIS)
            bytes(ByteArray(32))
            u32(proposal.threshold.toLong())
            u32(groups.size.toLong())
            bytes(attestationRef.toByteArray())
            groups.forEachIndexed { groupId, group ->
                val list = adminLists.getValue(group)
                u32(groupId.toLong())
                u64(GENESIS)
                u32(list.threshold.toLong())
                u32(list.admins.size.toLong())
                list.admins.forEachIndexed { adminId, admin ->
                    u32(adminId.toLong())
                    bytes(admin.hexToByteArray())
                    bytes(hostKeys.getValue(ConfederationRoleId(groupId.toUInt(), adminId.toUInt())).value.toByteArray())
                }
            }
            return out.toByteArray()
        }

        /** The roster, given every role's host key, as upstream parses and checks it. */
        fun roster(hostKeys: Map<ConfederationRoleId, PublicKey>): Either<Throwable, ConfederationRoster> =
            runCatching { encode(hostKeys) }.fold(
                onSuccess = { ConfederationRoster.fromData(ByteVector(it)) },
                onFailure = { Either.Left(it) },
            )
    }

    /** Why a roster cannot be planned: something the coordinator or a group got wrong. */
    class Refused(val reason: String)

    /**
     * The roster's plan from [proposal], each group's opened [adminLists] and the ids of the
     * [acceptanceIds] they came from. Refused rather than repaired: every participant runs this
     * on their own, and one that quietly fixed something would disagree with one that did not.
     */
    fun plan(
        proposal: ConfederationProposalEvent.Proposal,
        adminLists: Map<HexKey, ConfederationAdminList>,
        acceptanceIds: Map<HexKey, HexKey>,
    ): Either<Refused, Plan> {
        val groups = proposal.groupPublicKeys.sorted()
        groups.forEach { group ->
            val list = adminLists[group] ?: return Either.Left(Refused("no admin list for ${group.take(12)}"))
            if (list.group != group || list.proposalId != proposal.id) {
                return Either.Left(Refused("the admin list given for ${group.take(12)} is not that group's answer to this proposal"))
            }
            if (acceptanceIds[group] == null) return Either.Left(Refused("no acceptance from ${group.take(12)}"))
        }
        if (adminLists.keys != groups.toSet()) return Either.Left(Refused("admin lists for groups the proposal does not name"))
        val roles = groups.sumOf { adminLists.getValue(it).admins.size }
        if (roles > ConfederationKinds.MAX_ROLES) {
            return Either.Left(Refused("$roles roles, more than the ${ConfederationKinds.MAX_ROLES} a confederation can hold"))
        }
        return Either.Right(
            Plan(
                proposal = proposal,
                groups = groups,
                adminLists = adminLists,
                acceptanceIds = acceptanceIds.filterKeys { it in groups },
                attestationRef = attestationRef(proposal.id, groups.map { acceptanceIds.getValue(it) }),
            )
        )
    }

    /** What the roster says it was made from: the proposal and every acceptance, in groupId order. */
    fun attestationRef(proposalId: HexKey, acceptanceIdsInGroupOrder: List<HexKey>): ByteVector32 =
        Crypto.taggedHash(
            (listOf(proposalId) + acceptanceIdsInGroupOrder).fold(ByteArray(0)) { acc, id -> acc + id.hexToByteArray() },
            ATTESTATION_TAG,
        )

    /**
     * The host secret key for one role: derived from the member's own nostr secret, so a role's
     * recovery package reopens from that member's backup and nobody else's, as a ChillDKG share
     * does. The group and the proposal are inputs, so one person in two groups -- or in two
     * confederations -- holds a different key for each role, which the roster requires.
     */
    fun hostSecretKey(nostrPrivateKey: ByteArray, group: HexKey, proposalId: HexKey): PrivateKey =
        PrivateKey(Crypto.sha256(HOST_KEY_TAG.encodeToByteArray() + nostrPrivateKey + group.hexToByteArray() + proposalId.hexToByteArray()))

    fun hostPublicKey(nostrPrivateKey: ByteArray, group: HexKey, proposalId: HexKey): PublicKey =
        hostSecretKey(nostrPrivateKey, group, proposalId).publicKey()
}
