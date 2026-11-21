package mobi.giza.compose.nostr.confederation.tags

import com.vitorpamplona.quartz.nip01Core.core.has
import com.vitorpamplona.quartz.utils.ensure

/**
 * The ephemeral secret `e` behind an acceptance's seal, riding the FROST signing proposal that
 * asks the group to sign the acceptance (docs/confederation.md, D5).
 *
 * That proposal is a rumor inside the group's own encryption -- an MLS message, or gift wraps to
 * each member -- so only the group's members ever see `e`. Each of them reseals the admin list
 * they see in the group with it and checks the result is the acceptance's content byte for
 * byte. It never goes on the signed acceptance itself, which is public.
 */
class ConfederationSealTag(
    val ephemeralSecret: String,
) {
    fun toTagArray() = assemble(ephemeralSecret)

    companion object {
        const val TAG_NAME = "confederation_seal"

        fun parse(tag: Array<String>): ConfederationSealTag? {
            ensure(tag.has(1)) { return null }
            ensure(tag[0] == TAG_NAME) { return null }
            return ConfederationSealTag(tag[1].ifBlank { return null })
        }

        fun assemble(ephemeralSecret: String): Array<String> = arrayOf(TAG_NAME, ephemeralSecret)

        /** The first such tag's value among [tags], or null. */
        fun valueIn(tags: Array<Array<String>>): String? = tags.firstNotNullOfOrNull(::parse)?.ephemeralSecret
    }
}
