package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.nostr.confederation.tags.ConfederationGroupTag
import mobi.giza.compose.nostr.confederation.tags.ConfederationThresholdTag

/**
 * A confederation saying, with its own key, which groups it is made of (docs/confederation.md,
 * Phase 15).
 *
 * ```
 * kind:    9434
 * pubkey:  <the confederation's room id>          set by the signing attempt
 * content: a sentence for clients that know nothing of this kind
 * tags:
 *   ["p", <group npub>, "", "group"]               one per member group
 *   ["name", <the confederation's name>]
 *   ["threshold", "<T>"]                           how many groups must act; absent on early charters
 *   ["alt", ...]
 * ```
 *
 * The one public statement that the confederation exists, and the only way a group's members
 * who are not its admins hear of it: the `p` tags reach every member group's devices through the
 * relay filter that listens for it. What it proves is that whoever holds the
 * confederation's key named these groups -- a reader cannot check the roster behind the key, any
 * more than it can tell a group's key from a person's.
 */
object ConfederationCharterEvent {
    val KIND: Kind = ConfederationKinds.CHARTER
    const val ALT = "A confederation of nostr groups, naming its member groups"
    const val NAME_TAG = "name"
    const val ALT_TAG = "alt"

    /**
     * [threshold] is how many of the groups must act for the confederation to sign: what a device
     * that holds no record of the confederation needs to tell whether a change to its profile has
     * been endorsed (docs/confederation-profile.md, D1). Null on a charter signed before it was said.
     */
    data class Charter(val id: HexKey, val confederation: HexKey, val name: String, val groups: List<HexKey>, val threshold: Int? = null)

    fun assembleTags(name: String, groups: List<HexKey>, threshold: Int? = null): Array<Array<String>> = (
        groups.sorted().map { ConfederationGroupTag.assemble(it, null) } + listOfNotNull(
            arrayOf(NAME_TAG, name),
            threshold?.let { ConfederationThresholdTag.assemble(it.toString()) },
            arrayOf(ALT_TAG, ALT),
        )
    ).toTypedArray()

    fun content(name: String, groupCount: Int): String = "$name, a confederation of $groupCount groups"

    fun parse(event: Event): Charter? = runCatching {
        if (event.kind != KIND || !ConfederationKinds.isPublicKey(event.pubKey)) return null
        val groups = event.tags.mapNotNull(ConfederationGroupTag::parse).map { it.groupPublicKey }
        if (groups.size !in ConfederationKinds.MIN_GROUPS..ConfederationKinds.MAX_GROUPS) return null
        if (groups.any { !ConfederationKinds.isPublicKey(it) } || groups.toSet().size != groups.size) return null
        val name = event.tags.filter { it.size >= 2 && it[0] == NAME_TAG }.singleOrNull()?.get(1)?.takeIf { it.isNotBlank() } ?: return null
        val thresholds = event.tags.filter { it.size >= 2 && it[0] == ConfederationThresholdTag.TAG_NAME }
        if (thresholds.size > 1) return null
        val threshold = thresholds.singleOrNull()?.let { tag ->
            tag[1].toIntOrNull()?.takeIf { it.toString() == tag[1] && it in ConfederationKinds.MIN_GROUPS..groups.size } ?: return null
        }
        Charter(event.id, event.pubKey, name, groups, threshold)
    }.getOrNull()
}
