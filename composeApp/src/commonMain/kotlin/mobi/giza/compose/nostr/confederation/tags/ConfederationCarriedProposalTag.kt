package mobi.giza.compose.nostr.confederation.tags

import com.vitorpamplona.quartz.nip01Core.core.has
import com.vitorpamplona.quartz.utils.ensure

/**
 * The signed proposal a group is being asked to answer, riding the FROST signing proposal for
 * the answer (docs/confederation.md, Phase 3).
 *
 * A signer checks an answer against the proposal it answers, and could otherwise do that only
 * if its relays had already delivered the proposal. Carrying it removes that dependence. It is
 * a signed event, so carrying it costs no trust: the signer verifies it against its author like
 * any copy from a relay, and files it as one.
 */
class ConfederationCarriedProposalTag(
    val proposalJson: String,
) {
    fun toTagArray() = assemble(proposalJson)

    companion object {
        const val TAG_NAME = "confederation_proposal"

        fun parse(tag: Array<String>): ConfederationCarriedProposalTag? {
            ensure(tag.has(1)) { return null }
            ensure(tag[0] == TAG_NAME) { return null }
            return ConfederationCarriedProposalTag(tag[1].ifBlank { return null })
        }

        fun assemble(proposalJson: String): Array<String> = arrayOf(TAG_NAME, proposalJson)

        /** The first such tag's value among [tags], or null. */
        fun valueIn(tags: Array<Array<String>>): String? = tags.firstNotNullOfOrNull(::parse)?.proposalJson
    }
}
