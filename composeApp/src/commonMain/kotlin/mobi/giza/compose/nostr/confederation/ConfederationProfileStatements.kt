package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import mobi.giza.compose.nostr.confederation.tags.ConfederationThresholdTag

/**
 * What a formed confederation's groups say to each other about its profile
 * (docs/confederation-profile.md, D2, D3 and D5).
 *
 * ```
 * 9435 rumor   a group proposing a new profile
 *              content: the unsigned kind:0, as JSON, its id included and its signature empty
 *              tags: ["p", <each other member group>] …, ["confederation", <id>],
 *                    ["threshold", "<T>"], ["base", <the kind:0 it edits>] (absent when none),
 *                    ["expiration", "<unix seconds>"]
 * 9436 rumor   a group endorsing it          content: empty
 * 9437 rumor   a group objecting to it, or   content: a reason, or nothing
 *              the proposing group withdrawing it
 *              tags (both): ["p", <each other member group>] …, ["confederation", <id>],
 *                           ["e", <the 9435's rumor id>], ["profile", <the kind:0's id>]
 * 9438 signed  a group vouching for the kind:0, signed by its quorum in the same session as its
 *              9435 or 9436 and never published
 *              tags: ["confederation", <id>], ["profile", <the kind:0's id>], ["e", <the 9435>],
 *                    ["expiration", "<unix seconds>"]
 * ```
 *
 * The kind:0 is dated when it is proposed and its `created_at` is the 9435's own, so its id is
 * fixed before anyone answers, and every answer, voucher and signing attempt names that id.
 *
 * Parsing is all or nothing, as for the formation's statements: whether the groups agree is
 * [ConfederationProfileChangeStatus]'s to compute and whether a device signs is the refusal's.
 */
object ConfederationProfileStatements {
    const val CONFEDERATION_TAG = "confederation"
    const val BASE_TAG = "base"
    const val PROFILE_TAG = "profile"
    const val EXPIRATION_TAG = "expiration"

    /** A proposed change, as [parseChange] reads it from its rumor. */
    data class Change(
        /** The rumor's id: what every answer and voucher names. */
        val id: HexKey,
        val proposingGroup: HexKey,
        val createdAt: Long,
        val confederation: HexKey,
        /** Every other member group, in the order the tags give them. */
        val addressees: List<HexKey>,
        /** How many groups must endorse it: the confederation's outer threshold, as the proposer states it. */
        val threshold: Int,
        /** The kind:0 this edits, or null for the confederation's first. */
        val base: HexKey?,
        val expiresAt: Long,
        /** The kind:0 the confederation would sign: unsigned, its id computed. */
        val profile: Event,
    ) {
        /** Every member group, the proposer first. */
        val groups: List<HexKey> get() = listOf(proposingGroup) + addressees

        val profileId: HexKey get() = profile.id

        fun names(group: HexKey): Boolean = group in groups

        fun othersThan(group: HexKey): List<HexKey> = groups.filter { it != group }

        fun isExpiredAt(epochSeconds: Long): Boolean = epochSeconds > expiresAt
    }

    /** An endorsement, an objection, or the proposer's withdrawal. */
    data class Answer(
        val id: HexKey,
        val kind: Kind,
        val group: HexKey,
        val createdAt: Long,
        val changeId: HexKey,
        val confederation: HexKey,
        val profileId: HexKey,
        val addressees: List<HexKey>,
        /** An objection's or a withdrawal's reason; empty for an endorsement. */
        val reason: String,
    ) {
        val isEndorsement: Boolean get() = kind == ConfederationKinds.ENDORSEMENT

        /** Whether this answers [change], addressed to every other group it names. */
        fun answers(change: Change): Boolean =
            changeId == change.id && profileId == change.profileId && confederation == change.confederation &&
                change.names(group) && addressees.toSet() == change.othersThan(group).toSet()
    }

    /** A group's voucher, as [parseVoucher] reads it from the signed event. */
    data class Voucher(
        val id: HexKey,
        val group: HexKey,
        val createdAt: Long,
        val confederation: HexKey,
        val profileId: HexKey,
        val changeId: HexKey,
        val expiresAt: Long,
    ) {
        /** Whether this vouches for exactly [change]'s kind:0. */
        fun vouchesFor(change: Change): Boolean =
            changeId == change.id && profileId == change.profileId && confederation == change.confederation &&
                expiresAt == change.expiresAt && change.names(group)
    }

    // ---- building --------------------------------------------------------------------------------

    /** The unsigned kind:0 [confederation] would sign, with its id. */
    fun unsignedProfile(confederation: HexKey, createdAt: Long, tags: Array<Array<String>>, content: String): Event =
        Event(EventHasher.hashId(confederation, createdAt, MetadataEvent.KIND, tags, content), confederation, createdAt, MetadataEvent.KIND, tags, content, "")

    /**
     * The 9435 [group] would send to [others], proposing that [confederation] sign a kind:0 with
     * [profileTags] and [profileContent], dated [createdAt] like the rumor itself.
     */
    fun change(
        group: HexKey,
        others: List<HexKey>,
        confederation: HexKey,
        threshold: Int,
        base: HexKey?,
        profileTags: Array<Array<String>>,
        profileContent: String,
        createdAt: Long,
        expiresAt: Long,
    ): Event {
        val profile = unsignedProfile(confederation, createdAt, profileTags, profileContent)
        val tags = others.filter { it != group }.distinct().map { arrayOf("p", it) } + listOfNotNull(
            arrayOf(CONFEDERATION_TAG, confederation),
            ConfederationThresholdTag.assemble(threshold.toString()),
            base?.let { arrayOf(BASE_TAG, it) },
            arrayOf(EXPIRATION_TAG, expiresAt.toString()),
        )
        return rumor(group, ConfederationKinds.PROFILE_CHANGE, tags.toTypedArray(), profile.toJson(), createdAt)
    }

    fun endorsement(group: HexKey, change: Change, createdAt: Long): Event =
        answer(group, ConfederationKinds.ENDORSEMENT, change, "", createdAt)

    /** [group] objecting to [change]; from its proposing group, a withdrawal. */
    fun objection(group: HexKey, change: Change, reason: String, createdAt: Long): Event =
        answer(group, ConfederationKinds.OBJECTION, change, reason, createdAt)

    private fun answer(group: HexKey, kind: Kind, change: Change, content: String, createdAt: Long): Event {
        val tags = change.othersThan(group).map { arrayOf("p", it) } + listOf(
            arrayOf(CONFEDERATION_TAG, change.confederation),
            arrayOf("e", change.id),
            arrayOf(PROFILE_TAG, change.profileId),
        )
        return rumor(group, kind, tags.toTypedArray(), content, createdAt)
    }

    /** What a group signs beside its seals to vouch for [change]'s kind:0. The signer sets the author. */
    fun voucherTemplate(change: Change, createdAt: Long): EventTemplate<Event> = EventTemplate(
        createdAt,
        ConfederationKinds.VOUCHER,
        arrayOf(
            arrayOf(CONFEDERATION_TAG, change.confederation),
            arrayOf(PROFILE_TAG, change.profileId),
            arrayOf("e", change.id),
            arrayOf(EXPIRATION_TAG, change.expiresAt.toString()),
        ),
        "",
    )

    private fun rumor(author: HexKey, kind: Kind, tags: Array<Array<String>>, content: String, createdAt: Long): Event =
        RumorAssembler.assembleRumor(pubKey = author, ev = EventTemplate(createdAt, kind, tags, content))

    // ---- reading ---------------------------------------------------------------------------------

    /** The change in [rumor], or null if it is not a well-formed one. */
    fun parseChange(rumor: Event): Change? = runCatching {
        if (rumor.kind != ConfederationKinds.PROFILE_CHANGE) return null
        if (!ConfederationKinds.isPublicKey(rumor.pubKey)) return null
        val addressees = addresseesOf(rumor.tags) ?: return null
        if (rumor.pubKey in addressees) return null
        val groups = addressees.size + 1
        if (groups !in ConfederationKinds.MIN_GROUPS..ConfederationKinds.MAX_SUPERGROUP_GROUPS) return null

        val confederation = single(rumor.tags, CONFEDERATION_TAG)?.takeIf(ConfederationKinds::isPublicKey) ?: return null
        if (confederation == rumor.pubKey || confederation in addressees) return null
        val thresholdText = single(rumor.tags, ConfederationThresholdTag.TAG_NAME) ?: return null
        val threshold = thresholdText.toIntOrNull()?.takeIf { it.toString() == thresholdText } ?: return null
        if (threshold !in ConfederationKinds.MIN_GROUPS..groups) return null
        val bases = rumor.tags.filter { it.isNotEmpty() && it[0] == BASE_TAG }
        if (bases.size > 1) return null
        val base = bases.singleOrNull()?.let { it.getOrNull(1)?.takeIf(ConfederationKinds::isHex32) ?: return null }
        val expiresAt = single(rumor.tags, EXPIRATION_TAG)?.toLongOrNull() ?: return null
        if (expiresAt <= rumor.createdAt) return null
        if (rumor.tags.any { it.isNotEmpty() && it[0] == "e" }) return null

        val profile = Event.fromJsonOrNull(rumor.content) ?: return null
        if (profile.kind != MetadataEvent.KIND || profile.pubKey != confederation) return null
        if (profile.createdAt != rumor.createdAt || profile.sig.isNotEmpty()) return null
        if (profile.id != EventHasher.hashId(profile.pubKey, profile.createdAt, profile.kind, profile.tags, profile.content)) return null

        Change(
            id = rumor.id,
            proposingGroup = rumor.pubKey,
            createdAt = rumor.createdAt,
            confederation = confederation,
            addressees = addressees,
            threshold = threshold,
            base = base,
            expiresAt = expiresAt,
            profile = profile,
        )
    }.getOrNull()

    /** The endorsement or objection in [rumor], or null if it is not a well-formed one. */
    fun parseAnswer(rumor: Event): Answer? = runCatching {
        if (rumor.kind != ConfederationKinds.ENDORSEMENT && rumor.kind != ConfederationKinds.OBJECTION) return null
        if (!ConfederationKinds.isPublicKey(rumor.pubKey)) return null
        val addressees = addresseesOf(rumor.tags) ?: return null
        if (rumor.pubKey in addressees) return null
        val confederation = single(rumor.tags, CONFEDERATION_TAG)?.takeIf(ConfederationKinds::isPublicKey) ?: return null
        val changeId = single(rumor.tags, "e")?.takeIf(ConfederationKinds::isHex32) ?: return null
        val profileId = single(rumor.tags, PROFILE_TAG)?.takeIf(ConfederationKinds::isHex32) ?: return null
        if (rumor.kind == ConfederationKinds.ENDORSEMENT && rumor.content.isNotEmpty()) return null
        Answer(
            id = rumor.id,
            kind = rumor.kind,
            group = rumor.pubKey,
            createdAt = rumor.createdAt,
            changeId = changeId,
            confederation = confederation,
            profileId = profileId,
            addressees = addressees,
            reason = rumor.content,
        )
    }.getOrNull()

    /**
     * The voucher [event] is, or null if it is not a well-formed one. Reads its shape only: whether
     * its group's key signed it is for the caller to check against the group it names.
     */
    fun parseVoucher(event: Event): Voucher? = runCatching {
        if (event.kind != ConfederationKinds.VOUCHER || event.content.isNotEmpty()) return null
        if (!ConfederationKinds.isPublicKey(event.pubKey)) return null
        if (event.tags.size != 4) return null
        val confederation = single(event.tags, CONFEDERATION_TAG)?.takeIf(ConfederationKinds::isPublicKey) ?: return null
        val profileId = single(event.tags, PROFILE_TAG)?.takeIf(ConfederationKinds::isHex32) ?: return null
        val changeId = single(event.tags, "e")?.takeIf(ConfederationKinds::isHex32) ?: return null
        val expiresAt = single(event.tags, EXPIRATION_TAG)?.toLongOrNull() ?: return null
        Voucher(event.id, event.pubKey, event.createdAt, confederation, profileId, changeId, expiresAt)
    }.getOrNull()

    /** The change a statement is about: its own id for a change, its `e` for an answer. */
    fun changeIdOf(rumor: Event): HexKey? = when (rumor.kind) {
        ConfederationKinds.PROFILE_CHANGE -> parseChange(rumor)?.id
        else -> parseAnswer(rumor)?.changeId
    }

    /** The confederation a statement or voucher names, read without parsing the rest. */
    fun confederationOf(event: Event): HexKey? = single(event.tags, CONFEDERATION_TAG)

    private fun addresseesOf(tags: Array<Array<String>>): List<HexKey>? {
        val named = tags.filter { it.isNotEmpty() && it[0] == "p" }.map { it.getOrNull(1) ?: return null }
        if (named.isEmpty()) return null
        if (named.any { !ConfederationKinds.isPublicKey(it) }) return null
        if (named.toSet().size != named.size) return null
        return named
    }

    private fun single(tags: Array<Array<String>>, name: String): String? =
        tags.filter { it.size >= 2 && it[0] == name }.singleOrNull()?.get(1)
}
