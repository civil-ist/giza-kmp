package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.nostr.confederation.tags.ConfederationCoordinatorTag
import mobi.giza.compose.nostr.confederation.tags.ConfederationGroupTag
import mobi.giza.compose.nostr.confederation.tags.ConfederationThresholdTag

/**
 * A group proposing that it and the groups it names form a confederation
 * (docs/confederation.md).
 *
 * ```
 * kind:    9430
 * pubkey:  <the proposing group's npub>              set by the signing session
 * content: a sentence for clients that know nothing of this kind
 * tags:
 *   ["p", <group npub>, <relay hint>, "group"]       one per group, the proposer's included
 *   ["coordinator", <the member who proposed it>]
 *   ["threshold", "<T>"]
 *   ["name", <the confederation's name>]
 *   ["nonce", <32 random bytes>]                     two otherwise identical proposals differ
 *   ["expiration", "<unix seconds>"]                 NIP-40
 *   ["alt", ...]                                     NIP-31
 * ```
 *
 * Never signed alone. The proposing group signs it in one session with its own acceptance,
 * which e-tags it (D3), so a proposal never exists without its proposer having committed to its
 * own admins.
 *
 * [parse] is all or nothing. A proposal with one field missing or malformed is not a weaker
 * proposal -- every device has to derive the same roster from it later, and a field one reader
 * skips and another reads is a roster two devices disagree on.
 */
object ConfederationProposalEvent {
    val KIND: Kind = ConfederationKinds.PROPOSAL

    const val NAME_TAG = "name"
    const val NONCE_TAG = "nonce"
    const val EXPIRATION_TAG = "expiration"
    const val ALT_TAG = "alt"
    const val ALT = "A proposal to form a confederation of nostr groups"

    /** One group on the invitation: its npub as hex, and where its profile was found. */
    data class Invitee(val groupPublicKey: HexKey, val relayHint: String? = null)

    /** A proposal as [parse] reads it. [groups] are in the order the tags give them. */
    data class Proposal(
        val id: HexKey,
        val proposingGroup: HexKey,
        val createdAt: Long,
        val groups: List<Invitee>,
        val coordinator: HexKey,
        val threshold: Int,
        val name: String,
        val nonce: HexKey,
        val expiresAt: Long,
    ) {
        val groupPublicKeys: List<HexKey> get() = groups.map { it.groupPublicKey }

        fun lists(groupPublicKey: HexKey): Boolean = groups.any { it.groupPublicKey == groupPublicKey }

        fun relayHintFor(groupPublicKey: HexKey): String? =
            groups.firstOrNull { it.groupPublicKey == groupPublicKey }?.relayHint

        fun isExpiredAt(epochSeconds: Long): Boolean = epochSeconds > expiresAt
    }

    fun assembleTags(
        groups: List<Invitee>,
        coordinator: HexKey,
        threshold: Int,
        name: String,
        nonce: HexKey,
        expiresAt: Long,
    ): Array<Array<String>> = (
        groups.map { ConfederationGroupTag.assemble(it.groupPublicKey, it.relayHint) } +
            listOf(
                ConfederationCoordinatorTag.assemble(coordinator),
                ConfederationThresholdTag.assemble(threshold.toString()),
                arrayOf(NAME_TAG, name),
                arrayOf(NONCE_TAG, nonce),
                arrayOf(EXPIRATION_TAG, expiresAt.toString()),
                arrayOf(ALT_TAG, ALT),
            )
        ).toTypedArray()

    /** What a client that does not know this kind shows. Unverified, and never read back. */
    fun content(name: String, groupCount: Int): String =
        "A proposal to form a confederation, $name, of $groupCount groups"

    /**
     * The proposal in [event], or null if it is not a well-formed one. Checks only what the
     * event says about itself: whether the groups agree to it is [ConfederationStatus]'s, and
     * whether a device should sign it is `ConfederationRefusal`'s.
     */
    fun parse(event: Event): Proposal? = runCatching {
        if (event.kind != KIND) return null
        if (!ConfederationKinds.isPublicKey(event.pubKey)) return null

        val groups = event.tags.mapNotNull(ConfederationGroupTag::parse)
            .map { Invitee(it.groupPublicKey, it.relayHint) }
        if (groups.size !in ConfederationKinds.MIN_GROUPS..ConfederationKinds.MAX_GROUPS) return null
        if (groups.any { !ConfederationKinds.isPublicKey(it.groupPublicKey) }) return null
        if (groups.map { it.groupPublicKey }.toSet().size != groups.size) return null
        if (groups.none { it.groupPublicKey == event.pubKey }) return null

        val coordinator = ConfederationCoordinatorTag.valueIn(event.tags)
            ?.takeIf(ConfederationKinds::isPublicKey) ?: return null
        val thresholdText = ConfederationThresholdTag.valueIn(event.tags) ?: return null
        val threshold = thresholdText.toIntOrNull()?.takeIf { it.toString() == thresholdText } ?: return null
        if (threshold !in ConfederationKinds.MIN_GROUPS..groups.size) return null

        val name = single(event.tags, NAME_TAG)?.takeIf { it.isNotBlank() } ?: return null
        val nonce = single(event.tags, NONCE_TAG)?.takeIf(ConfederationKinds::isHex32) ?: return null
        val expiresAt = single(event.tags, EXPIRATION_TAG)?.toLongOrNull() ?: return null
        if (expiresAt <= event.createdAt) return null

        Proposal(
            id = event.id,
            proposingGroup = event.pubKey,
            createdAt = event.createdAt,
            groups = groups,
            coordinator = coordinator,
            threshold = threshold,
            name = name,
            nonce = nonce,
            expiresAt = expiresAt,
        )
    }.getOrNull()

    /** The value of the one tag named [name], or null if there is none or more than one. */
    internal fun single(tags: Array<Array<String>>, name: String): String? =
        tags.filter { it.size >= 2 && it[0] == name }.singleOrNull()?.get(1)
}
