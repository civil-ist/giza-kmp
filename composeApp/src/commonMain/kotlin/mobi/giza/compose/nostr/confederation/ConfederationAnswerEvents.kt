package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.nostr.confederation.tags.ConfederationEphemeralKeyTag

/**
 * The `e` tag every answer carries: the proposal it answers, by event id. An id rather than an
 * address because the proposal is a regular event (D1): the thing a group agreed to cannot be
 * replaced under it.
 */
internal object ConfederationProposalReference {
    const val TAG_NAME = "e"

    fun assemble(proposalId: HexKey, relayHint: String?): Array<String> =
        arrayOf(TAG_NAME, proposalId, relayHint.orEmpty())

    /** The one proposal [tags] answer, or null when they name none or more than one. */
    fun parse(tags: Array<Array<String>>): HexKey? =
        tags.filter { it.size >= 2 && it[0] == TAG_NAME }.singleOrNull()?.get(1)
            ?.takeIf(ConfederationKinds::isHex32)

    /** The `p` tags of [tags] that carry no `group` marker: who the answer is addressed to. */
    fun addressees(tags: Array<Array<String>>): List<HexKey> =
        tags.filter { it.size >= 2 && it[0] == "p" && (it.size < 4 || it[3] != "group") }.map { it[1] }
}

/**
 * A group accepting a confederation proposal, and disclosing to its coordinator, sealed, the
 * admins it would take part with (docs/confederation.md, D5).
 *
 * ```
 * kind:    9431
 * pubkey:  <the accepting group's npub>
 * content: <NIP-44 v2 payload: ConfederationAdminList, sealed by ConfederationSeal>
 * tags:
 *   ["e", <proposal id>, <relay hint>]
 *   ["p", <the proposing group's npub>]
 *   ["p", <the coordinator>]
 *   ["epk", <E>]
 *   ["alt", ...]
 * ```
 *
 * Whether the content holds the right list is not something a reader outside the group can
 * check, and [parse] does not try: that is checked by the group's own signers before it exists,
 * and by the coordinator when they open it.
 */
object ConfederationProposalAcceptanceEvent {
    val KIND: Kind = ConfederationKinds.ACCEPTANCE
    const val ALT = "An acceptance of a confederation proposal"

    data class Acceptance(
        val id: HexKey,
        val group: HexKey,
        val createdAt: Long,
        val proposalId: HexKey,
        val addressees: List<HexKey>,
        val ephemeralPublicKey: HexKey,
        val content: String,
    )

    fun assembleTags(
        proposalId: HexKey,
        relayHint: String?,
        proposingGroup: HexKey,
        coordinator: HexKey,
        ephemeralPublicKey: HexKey,
    ): Array<Array<String>> = arrayOf(
        ConfederationProposalReference.assemble(proposalId, relayHint),
        arrayOf("p", proposingGroup),
        arrayOf("p", coordinator),
        ConfederationEphemeralKeyTag.assemble(ephemeralPublicKey),
        arrayOf(ConfederationProposalEvent.ALT_TAG, ALT),
    )

    fun parse(event: Event): Acceptance? = runCatching {
        if (event.kind != KIND) return null
        if (!ConfederationKinds.isPublicKey(event.pubKey)) return null
        val proposalId = ConfederationProposalReference.parse(event.tags) ?: return null
        val epk = ConfederationEphemeralKeyTag.valueIn(event.tags)
            ?.takeIf(ConfederationKinds::isPublicKey) ?: return null
        if (event.content.isBlank()) return null
        Acceptance(
            id = event.id,
            group = event.pubKey,
            createdAt = event.createdAt,
            proposalId = proposalId,
            addressees = ConfederationProposalReference.addressees(event.tags),
            ephemeralPublicKey = epk,
            content = event.content,
        )
    }.getOrNull()

    /** Whether [acceptance] is addressed the way an answer to [proposal] must be. */
    fun answers(acceptance: Acceptance, proposal: ConfederationProposalEvent.Proposal): Boolean =
        acceptance.proposalId == proposal.id &&
            proposal.lists(acceptance.group) &&
            proposal.proposingGroup in acceptance.addressees &&
            proposal.coordinator in acceptance.addressees
}

/**
 * A group declining a confederation proposal. Public, unencrypted, and final: one rejection ends
 * the proposal for every group (docs/confederation.md, D8).
 *
 * ```
 * kind:    9432
 * pubkey:  <the rejecting group's npub>
 * content: <an optional reason>
 * tags:    ["e", <proposal id>, <relay hint>], ["p", <the proposing group's npub>], ["alt", ...]
 * ```
 */
object ConfederationProposalRejectionEvent {
    val KIND: Kind = ConfederationKinds.REJECTION
    const val ALT = "A rejection of a confederation proposal"

    data class Rejection(
        val id: HexKey,
        val group: HexKey,
        val createdAt: Long,
        val proposalId: HexKey,
        val reason: String,
    )

    fun assembleTags(proposalId: HexKey, relayHint: String?, proposingGroup: HexKey): Array<Array<String>> = arrayOf(
        ConfederationProposalReference.assemble(proposalId, relayHint),
        arrayOf("p", proposingGroup),
        arrayOf(ConfederationProposalEvent.ALT_TAG, ALT),
    )

    fun parse(event: Event): Rejection? = runCatching {
        if (event.kind != KIND) return null
        if (!ConfederationKinds.isPublicKey(event.pubKey)) return null
        val proposalId = ConfederationProposalReference.parse(event.tags) ?: return null
        Rejection(event.id, event.pubKey, event.createdAt, proposalId, event.content)
    }.getOrNull()
}

/**
 * The proposing group taking its proposal back before every group has accepted it
 * (docs/confederation.md, Phase 8). Same shape as a rejection; only the proposing group's counts.
 */
object ConfederationProposalWithdrawalEvent {
    val KIND: Kind = ConfederationKinds.WITHDRAWAL
    const val ALT = "A withdrawal of a confederation proposal"

    data class Withdrawal(
        val id: HexKey,
        val group: HexKey,
        val createdAt: Long,
        val proposalId: HexKey,
        val reason: String,
    )

    fun assembleTags(proposalId: HexKey, relayHint: String?, groups: List<HexKey>): Array<Array<String>> = arrayOf(
        ConfederationProposalReference.assemble(proposalId, relayHint),
    ) + groups.map { arrayOf("p", it) } + arrayOf(arrayOf(ConfederationProposalEvent.ALT_TAG, ALT))

    fun parse(event: Event): Withdrawal? = runCatching {
        if (event.kind != KIND) return null
        if (!ConfederationKinds.isPublicKey(event.pubKey)) return null
        val proposalId = ConfederationProposalReference.parse(event.tags) ?: return null
        Withdrawal(event.id, event.pubKey, event.createdAt, proposalId, event.content)
    }.getOrNull()
}
