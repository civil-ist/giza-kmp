package mobi.giza.compose.nostr.confederation.tags

import com.vitorpamplona.quartz.nip01Core.core.has
import com.vitorpamplona.quartz.utils.ensure

/**
 * How many of a confederation's groups must take part for it to sign: upstream's outer
 * threshold `T`, with `2 <= T <= N`. Kept as the decimal string a tag value is; the event's
 * parser turns it into a number and refuses anything that is not one.
 */
class ConfederationThresholdTag(
    val value: String,
) {
    fun toTagArray() = assemble(value)

    companion object {
        const val TAG_NAME = "threshold"

        fun parse(tag: Array<String>): ConfederationThresholdTag? {
            ensure(tag.has(1)) { return null }
            ensure(tag[0] == TAG_NAME) { return null }
            return ConfederationThresholdTag(tag[1].ifBlank { return null })
        }

        fun assemble(value: String): Array<String> = arrayOf(TAG_NAME, value)

        /** The first such tag's value among [tags], or null. */
        fun valueIn(tags: Array<Array<String>>): String? = tags.firstNotNullOfOrNull(::parse)?.value
    }
}
