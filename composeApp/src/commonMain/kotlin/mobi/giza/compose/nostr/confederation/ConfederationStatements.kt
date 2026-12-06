package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import mobi.giza.compose.nostr.confederation.tags.ConfederationThresholdTag

/**
 * What groups say to each other about a confederation, as rumors in their NIP-17 conversation
 * (docs/confederation-without-coordinator.md, D1 and D4).
 *
 * A statement is an unsigned rumor authored by a group's npub, `p`-tagged with every other group
 * the proposal names, so the conversation is the set of the groups. What makes it the group's word
 * is the seal around each copy, which the group's quorum signs (D3); nothing here is signed.
 *
 * ```
 * 9430 rumor   content: the proposing group's own admin list, version 2, with no proposal in it
 *              tags: ["p", <each other group>] …, ["threshold", "<T>"], ["name", …],
 *                    ["nonce", <32 random bytes>], ["expiration", "<unix seconds>"]
 * 9431 rumor   content: the accepting group's admin list, version 2, naming the proposal
 *              tags: ["p", <each other group>] …, ["e", <proposal rumor id>]
 * 9432 rumor   content: a reason, or nothing         tags: ["p", …], ["e", <proposal rumor id>]
 * 9433 rumor   content: a reason, or nothing         tags: ["p", …], ["e", <proposal rumor id>]
 * ```
 *
 * A proposal is its proposer's acceptance (D4): its content is the proposer's admin list, so a
 * proposal never exists without one and the proposer sends one statement, not two.
 *
 * Parsing is all or nothing, as for the public events before them: every device derives the same
 * roster from these, and a field one reader skips is a roster two devices disagree on.
 */
object ConfederationStatements {
    const val NAME_TAG = "name"
    const val NONCE_TAG = "nonce"
    const val EXPIRATION_TAG = "expiration"

    /** The kinds a statement can be. The charter (9434) is not one: it is the confederation's, and public. */
    val KINDS: Set<Kind> = setOf(
        ConfederationKinds.PROPOSAL,
        ConfederationKinds.ACCEPTANCE,
        ConfederationKinds.REJECTION,
        ConfederationKinds.WITHDRAWAL,
    )

    fun isStatementKind(kind: Kind): Boolean = kind in KINDS

    /** A proposal, as [parseProposal] reads it from its rumor. */
    data class Proposal(
        /** The rumor's id: what every answer names, and the supergroup is filed under. */
        val id: HexKey,
        val proposingGroup: HexKey,
        val createdAt: Long,
        /** Every group, the proposer first, then the others in the order the tags give them. */
        val groups: List<HexKey>,
        val threshold: Int,
        val name: String,
        val nonce: HexKey,
        val expiresAt: Long,
        /** The proposing group's own admins and threshold, bound to [id]. */
        val proposerAdmins: ConfederationAdminList,
    ) {
        val groupPublicKeys: List<HexKey> get() = groups

        fun lists(group: HexKey): Boolean = group in groups

        /** Every group but [group]: who a statement by [group] is addressed to. */
        fun othersThan(group: HexKey): List<HexKey> = groups.filter { it != group }

        fun isExpiredAt(epochSeconds: Long): Boolean = epochSeconds >= expiresAt
    }

    /** An answer to a proposal: an acceptance, a rejection or a withdrawal. */
    data class Answer(
        val id: HexKey,
        val kind: Kind,
        val group: HexKey,
        val createdAt: Long,
        val proposalId: HexKey,
        /** Who the answer is addressed to: its `p` tags. */
        val addressees: List<HexKey>,
        /** An acceptance's admin list, naming [proposalId]; null for the others. */
        val admins: ConfederationAdminList?,
        /** A rejection's or a withdrawal's reason; blank for an acceptance. */
        val reason: String,
    ) {
        val isAcceptance: Boolean get() = kind == ConfederationKinds.ACCEPTANCE

        /** Whether this is addressed the way an answer to [proposal] must be: to every other group it names. */
        fun answers(proposal: Proposal): Boolean =
            proposalId == proposal.id && proposal.lists(group) &&
                addressees.toSet() == proposal.othersThan(group).toSet()
    }

    // ---- building --------------------------------------------------------------------------------

    /**
     * The proposal rumor [group] would send to [others], with its own [admins] (a version 2 list
     * with no proposal). [others] leaving [group] in, or naming one twice, is tidied away.
     */
    fun proposal(
        group: HexKey,
        others: List<HexKey>,
        threshold: Int,
        name: String,
        nonce: HexKey,
        expiresAt: Long,
        admins: ConfederationAdminList,
        createdAt: Long,
    ): Event {
        require(admins.group == group) { "a proposal carries its own group's admins" }
        val tags = others.filter { it != group }.distinct().map { arrayOf("p", it) } + listOf(
            ConfederationThresholdTag.assemble(threshold.toString()),
            arrayOf(NAME_TAG, name),
            arrayOf(NONCE_TAG, nonce),
            arrayOf(EXPIRATION_TAG, expiresAt.toString()),
        )
        return rumor(group, ConfederationKinds.PROPOSAL, tags.toTypedArray(), admins.encode(), createdAt)
    }

    /** [group]'s acceptance of [proposal], disclosing [admins] (a version 2 list naming the proposal). */
    fun acceptance(group: HexKey, proposal: Proposal, admins: ConfederationAdminList, createdAt: Long): Event {
        require(admins.group == group && admins.proposalId == proposal.id) { "an acceptance carries its own group's admins, for this proposal" }
        return answer(group, ConfederationKinds.ACCEPTANCE, proposal, admins.encode(), createdAt)
    }

    fun rejection(group: HexKey, proposal: Proposal, reason: String, createdAt: Long): Event =
        answer(group, ConfederationKinds.REJECTION, proposal, reason, createdAt)

    /** [group] taking [proposal] back: only the proposing group's counts, and only its signers sign one. */
    fun withdrawal(group: HexKey, proposal: Proposal, reason: String, createdAt: Long): Event =
        answer(group, ConfederationKinds.WITHDRAWAL, proposal, reason, createdAt)

    private fun answer(group: HexKey, kind: Kind, proposal: Proposal, content: String, createdAt: Long): Event {
        val tags = proposal.othersThan(group).map { arrayOf("p", it) } + listOf(arrayOf("e", proposal.id))
        return rumor(group, kind, tags.toTypedArray(), content, createdAt)
    }

    private fun rumor(author: HexKey, kind: Kind, tags: Array<Array<String>>, content: String, createdAt: Long): Event =
        RumorAssembler.assembleRumor(pubKey = author, ev = EventTemplate(createdAt, kind, tags, content))

    // ---- reading ---------------------------------------------------------------------------------

    /**
     * The proposal in [rumor], or null if it is not a well-formed one. Checks only what the rumor
     * says about itself: whether the groups agree to it is [ConfederationStatus]'s, and whether a
     * device should sign it is `ConfederationRefusal`'s.
     */
    fun parseProposal(rumor: Event): Proposal? = runCatching {
        if (rumor.kind != ConfederationKinds.PROPOSAL) return null
        if (!ConfederationKinds.isPublicKey(rumor.pubKey)) return null

        val others = addresseesOf(rumor.tags) ?: return null
        if (rumor.pubKey in others) return null
        val groups = listOf(rumor.pubKey) + others
        if (groups.size !in ConfederationKinds.MIN_GROUPS..ConfederationKinds.MAX_GROUPS) return null

        val thresholdText = single(rumor.tags, ConfederationThresholdTag.TAG_NAME) ?: return null
        val threshold = thresholdText.toIntOrNull()?.takeIf { it.toString() == thresholdText } ?: return null
        if (threshold !in ConfederationKinds.MIN_GROUPS..groups.size) return null

        val name = single(rumor.tags, NAME_TAG)?.takeIf { it.isNotBlank() } ?: return null
        val nonce = single(rumor.tags, NONCE_TAG)?.takeIf(ConfederationKinds::isHex32) ?: return null
        val expiresAt = single(rumor.tags, EXPIRATION_TAG)?.toLongOrNull() ?: return null
        if (expiresAt <= rumor.createdAt) return null
        if (rumor.tags.any { it.isNotEmpty() && it[0] == "e" }) return null

        val admins = ConfederationAdminList.decode(rumor.content)
            ?.takeIf { it.version == ConfederationAdminList.VERSION_2 && it.proposalId.isEmpty() && it.group == rumor.pubKey }
            ?: return null

        Proposal(
            id = rumor.id,
            proposingGroup = rumor.pubKey,
            createdAt = rumor.createdAt,
            groups = groups,
            threshold = threshold,
            name = name,
            nonce = nonce,
            expiresAt = expiresAt,
            proposerAdmins = admins.boundTo(rumor.id),
        )
    }.getOrNull()

    /** The answer in [rumor], or null if it is not a well-formed one. */
    fun parseAnswer(rumor: Event): Answer? = runCatching {
        if (rumor.kind !in KINDS || rumor.kind == ConfederationKinds.PROPOSAL) return null
        if (!ConfederationKinds.isPublicKey(rumor.pubKey)) return null
        val proposalId = single(rumor.tags, "e")?.takeIf(ConfederationKinds::isHex32) ?: return null
        val addressees = addresseesOf(rumor.tags) ?: return null
        if (rumor.pubKey in addressees) return null

        val admins = if (rumor.kind == ConfederationKinds.ACCEPTANCE) {
            ConfederationAdminList.decode(rumor.content)
                ?.takeIf { it.version == ConfederationAdminList.VERSION_2 && it.proposalId == proposalId && it.group == rumor.pubKey }
                ?: return null
        } else {
            null
        }
        Answer(
            id = rumor.id,
            kind = rumor.kind,
            group = rumor.pubKey,
            createdAt = rumor.createdAt,
            proposalId = proposalId,
            addressees = addressees,
            admins = admins,
            reason = if (admins == null) rumor.content else "",
        )
    }.getOrNull()

    /** The proposal a statement is about: its own id for a proposal, its `e` for an answer. */
    fun proposalIdOf(rumor: Event): HexKey? = when (rumor.kind) {
        ConfederationKinds.PROPOSAL -> parseProposal(rumor)?.id
        else -> parseAnswer(rumor)?.proposalId
    }

    /** The groups a statement's `p` tags name, or null when one is not a key or one is named twice. */
    private fun addresseesOf(tags: Array<Array<String>>): List<HexKey>? {
        val named = tags.filter { it.isNotEmpty() && it[0] == "p" }.map { it.getOrNull(1) ?: return null }
        if (named.any { !ConfederationKinds.isPublicKey(it) }) return null
        if (named.toSet().size != named.size) return null
        return named
    }

    private fun single(tags: Array<Array<String>>, name: String): String? =
        tags.filter { it.size >= 2 && it[0] == name }.singleOrNull()?.get(1)
}
