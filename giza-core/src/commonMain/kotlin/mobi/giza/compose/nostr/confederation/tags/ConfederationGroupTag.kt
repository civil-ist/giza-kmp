package mobi.giza.compose.nostr.confederation.tags

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.has
import com.vitorpamplona.quartz.utils.ensure

/**
 * A group invited to a confederation: `["p", <npub hex>, <relay hint>, "group"]`.
 *
 * A `p` tag, so a relay indexes it and every invited group's devices can ask for the proposals
 * that name them (`#p`). The `group` marker tells it from the other `p` tags an answer carries,
 * which name the proposing group and the coordinator as addressees rather than as members.
 *
 * The relay hint is where the proposer found the group's public profile, and is where its
 * answer is most likely to be heard. It may be empty.
 */
class ConfederationGroupTag(
    val groupPublicKey: HexKey,
    val relayHint: String?,
) {
    fun toTagArray() = assemble(groupPublicKey, relayHint)

    companion object {
        const val TAG_NAME = "p"
        const val MARKER = "group"

        fun parse(tag: Array<String>): ConfederationGroupTag? {
            ensure(tag.has(3)) { return null }
            ensure(tag[0] == TAG_NAME && tag[3] == MARKER) { return null }
            val group = tag[1].ifBlank { return null }
            return ConfederationGroupTag(groupPublicKey = group, relayHint = tag[2].ifBlank { null })
        }

        fun assemble(groupPublicKey: HexKey, relayHint: String?): Array<String> =
            arrayOf(TAG_NAME, groupPublicKey, relayHint.orEmpty(), MARKER)
    }
}
