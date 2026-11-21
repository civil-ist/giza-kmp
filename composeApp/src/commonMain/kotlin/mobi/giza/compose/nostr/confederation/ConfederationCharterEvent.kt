package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.nostr.confederation.tags.ConfederationGroupTag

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
 *   ["alt", ...]
 * ```
 *
 * The one public statement that the confederation exists, and the only way a group's members
 * who are not its admins hear of it: the `p` tags reach every member group's devices through the
 * same relay filter that brings them proposals. What it proves is that whoever holds the
 * confederation's key named these groups -- a reader cannot check the roster behind the key, any
 * more than it can tell a group's key from a person's.
 */
object ConfederationCharterEvent {
    val KIND: Kind = ConfederationKinds.CHARTER
    const val ALT = "A confederation of nostr groups, naming its member groups"

    data class Charter(val id: HexKey, val confederation: HexKey, val name: String, val groups: List<HexKey>)

    fun assembleTags(name: String, groups: List<HexKey>): Array<Array<String>> = (
        groups.sorted().map { ConfederationGroupTag.assemble(it, null) } + listOf(
            arrayOf(ConfederationProposalEvent.NAME_TAG, name),
            arrayOf(ConfederationProposalEvent.ALT_TAG, ALT),
        )
    ).toTypedArray()

    fun content(name: String, groupCount: Int): String = "$name, a confederation of $groupCount groups"

    fun parse(event: Event): Charter? = runCatching {
        if (event.kind != KIND || !ConfederationKinds.isPublicKey(event.pubKey)) return null
        val groups = event.tags.mapNotNull(ConfederationGroupTag::parse).map { it.groupPublicKey }
        if (groups.size !in ConfederationKinds.MIN_GROUPS..ConfederationKinds.MAX_GROUPS) return null
        if (groups.any { !ConfederationKinds.isPublicKey(it) } || groups.toSet().size != groups.size) return null
        val name = ConfederationProposalEvent.single(event.tags, ConfederationProposalEvent.NAME_TAG)?.takeIf { it.isNotBlank() } ?: return null
        Charter(event.id, event.pubKey, name, groups)
    }.getOrNull()
}
