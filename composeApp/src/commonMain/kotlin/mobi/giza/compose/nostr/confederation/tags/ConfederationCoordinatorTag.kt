package mobi.giza.compose.nostr.confederation.tags

import com.vitorpamplona.quartz.nip01Core.core.has
import com.vitorpamplona.quartz.utils.ensure

/**
 * The member who proposed a confederation, and who will coordinate its key ceremony.
 *
 * A person's pubkey, not a group's. Every signer checks it is the signing session's proposer
 * and one of the proposing group's current admins (docs/confederation.md, D4), so a member can
 * neither volunteer somebody else nor be volunteered. It is also the only key the acceptances'
 * sealed admin lists open with (D5).
 */
class ConfederationCoordinatorTag(
    val coordinatorPublicKey: String,
) {
    fun toTagArray() = assemble(coordinatorPublicKey)

    companion object {
        const val TAG_NAME = "coordinator"

        fun parse(tag: Array<String>): ConfederationCoordinatorTag? {
            ensure(tag.has(1)) { return null }
            ensure(tag[0] == TAG_NAME) { return null }
            return ConfederationCoordinatorTag(tag[1].ifBlank { return null })
        }

        fun assemble(coordinatorPublicKey: String): Array<String> = arrayOf(TAG_NAME, coordinatorPublicKey)

        /** The first such tag's value among [tags], or null. */
        fun valueIn(tags: Array<Array<String>>): String? = tags.firstNotNullOfOrNull(::parse)?.coordinatorPublicKey
    }
}
