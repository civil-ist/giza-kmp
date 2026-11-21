package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.confederation.Confederation
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoleId
import fr.acinq.bitcoin.crypto.confederation.ConfederationSignerSelection
import fr.acinq.bitcoin.crypto.confederation.ConfederationTweak
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import mobi.giza.compose.ConfederationFixture
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent.Invitee

/**
 * The roster every participant derives on its own (docs/confederation.md, Phase 10): it parses as
 * upstream's, comes out byte for byte the same whatever order its inputs arrive in, and makes a
 * key that signs as the confederation's room.
 */
class ConfederationRosterBuilderJvmTest {
    private fun secret(n: Int) = PrivateKey(ByteArray(32).also { it[0] = 0x51; it[31] = n.toByte() })
    private fun npub(n: Int): HexKey = secret(n).publicKey().xOnly().value.toHex()

    private val groups = listOf(npub(1), npub(2), npub(3))
    private val proposal = ConfederationProposalEvent.Proposal(
        id = "a1".repeat(32), proposingGroup = groups[0], createdAt = 1, coordinator = npub(11),
        groups = groups.map { Invitee(it) }, threshold = 2, name = "Atlas", nonce = "00".repeat(32), expiresAt = 2,
    )

    /** Admins by group: three each, the person 11 in both of the first two groups. */
    private val admins = mapOf(
        groups[0] to listOf(11, 12, 13),
        groups[1] to listOf(11, 22, 23),
        groups[2] to listOf(31, 32, 33),
    )

    private val lists = admins.mapValues { (group, people) -> ConfederationAdminList.of(proposal.id, group, 2, people.map(::npub))!! }
    private val acceptanceIds = groups.withIndex().associate { (i, g) -> g to (i + 1).toString().repeat(64).take(64) }

    private val plan = ConfederationRosterBuilder.plan(proposal, lists, acceptanceIds).right!!

    /** Who holds a role, by its x-only key, so each role's host key can be derived from their secret. */
    private val secretOf: Map<HexKey, PrivateKey> = admins.values.flatten().distinct().associate { npub(it) to secret(it) }

    private fun hostSecret(seat: ConfederationRosterBuilder.Seat) =
        ConfederationRosterBuilder.hostSecretKey(secretOf.getValue(seat.admin).value.toByteArray(), seat.group, proposal.id)

    private val hostSecrets = plan.seats.associate { it.roleId to hostSecret(it) }
    private val hostKeys = hostSecrets.mapValues { it.value.publicKey() }

    @Test
    fun `the roster parses as upstream's, with the proposal's threshold and every group's`() {
        val roster = plan.roster(hostKeys).right!!
        assertEquals(2, roster.outerThreshold)
        assertEquals(3, roster.groups.size)
        assertEquals(9, roster.roleIds.size)
        assertEquals(groups.sorted(), plan.groups)
        roster.groups.forEach { assertEquals(2, it.threshold) }
        assertEquals(plan.attestationRef, roster.attestationRef)
    }

    @Test
    fun `the same inputs in another order give the same bytes`() {
        val shuffled = ConfederationRosterBuilder.plan(
            proposal.copy(groups = proposal.groups.reversed()),
            lists.entries.reversed().associate { it.key to it.value },
            acceptanceIds.entries.reversed().associate { it.key to it.value },
        ).right!!
        assertContentEquals(plan.encode(hostKeys), shuffled.encode(hostKeys.entries.reversed().associate { it.key to it.value }))
    }

    @Test
    fun `one person in two groups holds two roles, with a key for each`() {
        val seats = plan.seatsOf(npub(11))
        assertEquals(2, seats.size)
        assertNotEquals(hostKeys.getValue(seats[0].roleId), hostKeys.getValue(seats[1].roleId))
        assertEquals(8, plan.people.size)
    }

    @Test
    fun `a host key differs by confederation`() {
        val raw = secret(11).value.toByteArray()
        assertNotEquals(
            ConfederationRosterBuilder.hostPublicKey(raw, groups[0], proposal.id),
            ConfederationRosterBuilder.hostPublicKey(raw, groups[0], "b2".repeat(32)),
        )
    }

    @Test
    fun `the key it makes signs as the confederation's room`() {
        val roster = plan.roster(hostKeys).right!!
        val seed = { tag: Int, id: ConfederationRoleId -> ByteVector32(Crypto.sha256(byteArrayOf(tag.toByte(), id.groupId.toByte(), id.adminId.toByte()))) }
        val dkg = Confederation.dkgLocal(
            roster,
            ByteVector32(Crypto.sha256("session".encodeToByteArray())),
            hostSecrets,
            roster.roleIds.associateWith { seed(1, it) },
            roster.roleIds.associateWith { seed(2, it) },
        ).right!!

        val threshold = "02" + dkg.keyState.publicKey.value.toHex()
        val derived = SharedKeyDerivation.derive(threshold)
        val selection = ConfederationSignerSelection(mapOf(0u to setOf(0u, 1u), 2u to setOf(1u, 2u)))
        val message = ByteVector32(Crypto.sha256("hello".encodeToByteArray()))
        val signature = Confederation.signLocal(
            dkg.keyState, dkg.shares, hostSecrets, selection,
            derived.tweaks.map { ConfederationTweak(it, isXonly = true) },
            ByteVector32(Crypto.sha256("signing".encodeToByteArray())), message,
            ConfederationFixture.nonces(9, selection),
        ).right!!

        assertTrue(Crypto.verifySignatureSchnorr(message, signature, derived.publicKey))
    }

    @Test
    fun `a list that is not the group's answer, or a missing acceptance, is refused`() {
        val wrong = lists + (groups[1] to ConfederationAdminList.of(proposal.id, groups[2], 2, listOf(npub(22), npub(23)))!!)
        assertTrue(ConfederationRosterBuilder.plan(proposal, wrong, acceptanceIds).isLeft)
        assertTrue(ConfederationRosterBuilder.plan(proposal, lists, acceptanceIds - groups[2]).isLeft)
    }

    @Test
    fun `more roles than a confederation holds is refused`() {
        val crowd = groups.associateWith { group ->
            ConfederationAdminList.of(proposal.id, group, 2, (0 until 43).map { npub(100 + it + groups.indexOf(group) * 43) })!!
        }
        val refused = ConfederationRosterBuilder.plan(proposal, crowd, acceptanceIds)
        assertTrue(refused.isLeft)
        assertTrue(refused.left!!.reason.startsWith("129 roles"))
    }
}
