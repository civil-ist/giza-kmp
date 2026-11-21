package mobi.giza.compose.nostr.confederation.tags

import com.vitorpamplona.quartz.nip01Core.core.has
import com.vitorpamplona.quartz.utils.ensure

/**
 * The ephemeral public key `E = e·G` an acceptance's admin list is sealed under
 * (docs/confederation.md, D5).
 *
 * Nobody holds a group's secret key, so the seal cannot be from the group: it is from `e`, which
 * the acceptance's proposer chose and every signer was given inside the group's encryption. The
 * coordinator opens the seal with `ECDH(coordinator secret, E)`.
 */
class ConfederationEphemeralKeyTag(
    val ephemeralPublicKey: String,
) {
    fun toTagArray() = assemble(ephemeralPublicKey)

    companion object {
        const val TAG_NAME = "epk"

        fun parse(tag: Array<String>): ConfederationEphemeralKeyTag? {
            ensure(tag.has(1)) { return null }
            ensure(tag[0] == TAG_NAME) { return null }
            return ConfederationEphemeralKeyTag(tag[1].ifBlank { return null })
        }

        fun assemble(ephemeralPublicKey: String): Array<String> = arrayOf(TAG_NAME, ephemeralPublicKey)

        /** The first such tag's value among [tags], or null. */
        fun valueIn(tags: Array<Array<String>>): String? = tags.firstNotNullOfOrNull(::parse)?.ephemeralPublicKey
    }
}
