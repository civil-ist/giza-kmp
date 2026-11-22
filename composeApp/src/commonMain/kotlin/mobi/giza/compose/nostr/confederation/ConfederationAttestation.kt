package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import mobi.giza.compose.extensions.toHex

/**
 * What every device derives on its own once every group has accepted, so that nobody has to
 * choose it (docs/confederation-without-coordinator.md, D8 and D9).
 *
 * ```
 * attestation_ref = TaggedHash(ATTESTATION_TAG, proposal id ‖ each group's acceptance id, in groupId order)
 *                   the proposal's own id standing for the proposing group's acceptance
 * ceremony id     = TaggedHash(CEREMONY_TAG, proposal id ‖ attempt as u32)
 * session seed    = TaggedHash(SEED_TAG, attestation_ref ‖ attempt as u32 ‖ every person's seed, in roster order)
 * ```
 *
 * Two devices holding the same statements compute the same three values; a group that told two
 * groups different things gives them different attestations, which is how that is caught (D3).
 * The ceremony's id is the one value not made from the statements, on purpose: two devices that
 * hold different ones still meet in the same ceremony, where the first message names the
 * difference, rather than each waiting in a ceremony of its own for people who never come.
 *
 * The tags are hash inputs, spelled the house way for protocol tags (CLAUDE.md), and new: version
 * 1 of the attestation hashed public event ids, and these are rumor ids.
 */
object ConfederationAttestation {
    const val ATTESTATION_TAG = "mantra/confederation/attestation/v2"
    const val CEREMONY_TAG = "mantra/confederation/ceremony/v1"
    const val SEED_TAG = "mantra/confederation/session-seed/v1"

    /**
     * The roster's reference to what it was made from: [proposalId], then each group's acceptance
     * id in groupId order. The proposing group's entry is [proposalId] itself.
     */
    fun attestationRef(proposalId: HexKey, acceptanceIdsInGroupOrder: List<HexKey>): ByteVector32 =
        Crypto.taggedHash(
            (listOf(proposalId) + acceptanceIdsInGroupOrder).fold(ByteArray(0)) { acc, id -> acc + id.hexToByteArray() },
            ATTESTATION_TAG,
        )

    /** The id of attempt [attempt] at the ceremony for [proposalId]: the same on every device. */
    fun ceremonyId(proposalId: HexKey, attempt: Int): HexKey =
        Crypto.taggedHash(proposalId.hexToByteArray() + u32(attempt), CEREMONY_TAG).toByteArray().toHex()

    /**
     * The session seed of attempt [attempt]: fresh as long as one person's [contributions] was,
     * and known to nobody until every contribution is in (D9). [contributions] are in roster person
     * order; empty gives the fallback D9 keeps, unique but known in advance.
     */
    fun sessionSeed(attestationRef: ByteVector32, attempt: Int, contributions: List<HexKey>): ByteVector32 =
        Crypto.taggedHash(
            contributions.fold(attestationRef.toByteArray() + u32(attempt)) { acc, seed -> acc + seed.hexToByteArray() },
            SEED_TAG,
        )

    private fun u32(value: Int): ByteArray = ByteArray(4) { i -> (value ushr (8 * (3 - i))).toByte() }
}
