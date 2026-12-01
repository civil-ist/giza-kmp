package mobi.giza.compose.text

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.managers.WalletRefusal
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent

/**
 * An event a group is being asked to sign, said in words.
 *
 * Shown as the thing rather than as an event: a member deciding whether to sign
 * is deciding about a subgroup or a key, and "kind 30329" answers a question
 * nobody asked. The raw kind stays for anything not recognised, since
 * refusing to describe an event is better than describing it wrongly.
 *
 * Not a composable, and deliberately: the same words appear on the signing
 * screen and in the room's list of proposals, and two copies of this mapping
 * would drift into two different names for one thing.
 */
object ProposedEvent {
    /**
     * [label] is what kind of thing it is, [detail] which one. Both are shown
     * together, so neither repeats the other.
     */
    data class Summary(val label: String, val detail: String)

    /**
     * [nameOf] names a member by public key, for the one summary that is about a
     * person: a caller with profiles to hand passes them, and one without gets
     * the summary without a name rather than a wrong one.
     */
    /**
     * What a session over a Bennu peer's wallet says: a transaction, a sweep, or a
     * wallet's event. Declined on arrival, so said without reading what it spends.
     */
    val WALLET = Summary(label = "A wallet's to sign", detail = WalletRefusal.REASON)

    fun summarize(event: Event, nameOf: (HexKey) -> String? = { null }): Summary = when (event.kind) {
        // The one thing a group signs that is about the group rather than about
        // its work, and the only one a member sees before the room has done
        // anything. Shown as the path and the ceremony rather than as the key:
        // the key is the room's own id, which the member is already looking at.
        GroupKeyStateEvent.KIND -> Summary(
            label = "This group's shared key",
            detail = listOfNotNull(
                GroupKeyStateEvent.parsePath(event.tags)?.let(SharedKeyDerivation::formatPath),
                GroupKeyStateEvent.parseDkgSessionId(event.tags)?.take(12)
            ).joinToString(" · ")
        )

        // The other thing a group signs that is about groups rather than about
        // work, and the only one where the *proposal* is the last chance to
        // check. A parent admin approving this is putting the group's signature
        // to a room id produced by a ceremony most of them were not in, so the
        // summary is who it is for and what it is called -- the two things they
        // can actually weigh. The id is shown by the screen, and their device has
        // already checked it derives from the key the certificate names.
        SubgroupBirthCertificateEvent.KIND -> Summary(
            label = "A new subgroup of this group",
            detail = listOfNotNull(
                // Verbatim, neither made bare nor drawn in braces: this is what
                // the signer is about to approve, and a certificate proposed
                // before docs/group-name-braces.md says `&name` (or `#name`,
                // before docs/group-name-prefix.md). The summary of a signature
                // shows the bytes being signed, even where the rest of the app
                // draws the name in braces (docs/group-name-braces.md, D5).
                SubgroupBirthCertificateEvent.parseName(event.tags),
                SubgroupBirthCertificateEvent.parseAdminPublicKeys(event.tags)
                    .size
                    .takeIf { it > 0 }
                    ?.let { "run by $it members" },
            ).joinToString(" · ")
        )

        // A change to the room itself, which no single admin may make: who is in
        // it and who governs it, said in names, because a member approving it is
        // approving those lines and not a hash. docs/member-admin-promotion.md,
        // Phase 3.
        GovernanceStatementEvent.KIND -> GovernanceStatementEvent.parse(event)?.let { statement ->
            val name = { key: HexKey -> nameOf(key) ?: key.take(8) }
            val change = statement.change
            Summary(
                label = "A change to who is in this group",
                detail = listOfNotNull(
                    change.adds.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Adds ") { name(it.account) },
                    change.removes.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Removes ") { name(it) },
                    change.admins?.joinToString(prefix = "Admins afterwards: ") { name(it) },
                    "Changes its settings".takeIf { change.components.isNotEmpty() },
                ).joinToString(" · ")
            )
        } ?: Summary(label = "A change to this group that cannot be read", detail = "")

        // The group's inbox (docs/group-inbox.md, D5 and D6): the key anyone writing to
        // the group will encrypt to, shown by its fingerprint, and the relays its mail is
        // to arrive on. Deciding to sign the first is deciding the group has an inbox.
        InboxAnnouncement.KEY_KIND -> Summary(
            label = "The group's inbox key",
            detail = InboxAnnouncement.announcedKeyOf(event)?.let { "Key ${it.take(8)}…${it.takeLast(8)}" }
                ?: "Names no key",
        )
        // A reply from the group's inbox: sealed, so said for what it is. The signing screen
        // reads it out for a device that holds the inbox key (docs/group-inbox.md, D12), and a
        // member without one sees only that it exists (D11).
        // A seal with no `n` tag is the group writing by threshold ECDH instead
        // (docs/group-threshold-ecdh.md, D12): ciphertext to its recipient's own key.
        InboxSeal.KIND -> if (InboxSeal.encryptionKeyOf(event.tags) != null) {
            Summary(
                label = "A private reply from the group's inbox",
                detail = "Sealed: only the group's inbox key opens it",
            )
        } else {
            Summary(label = "A private message from the group", detail = "Sealed to its recipient")
        }
        InboxAnnouncement.RELAYS_KIND -> Summary(
            label = "Where the group receives private messages",
            detail = InboxAnnouncement.announcedRelaysOf(event).joinToString(", ") { it.url.removePrefix("wss://").trimEnd('/') }
                .ifEmpty { "No relays" },
        )

        // The group's own profile. Named by what the group would be called and
        // what it would say about itself, which is the whole of what is being
        // decided; the JSON in the content is the one thing a signer should not
        // have to read to find that out. docs/group-nostr-profile-and-posts.md.
        MetadataEvent.KIND -> Summary(
            label = "Nostr profile",
            detail = MetadataEvent(
                event.id, event.pubKey, event.createdAt, event.tags, event.content, event.sig
            ).contactMetaData()?.let { metadata ->
                listOfNotNull(
                    metadata.anyName()?.takeIf { it.isNotBlank() },
                    metadata.about?.takeIf { it.isNotBlank() }
                ).joinToString(" · ").ifEmpty { "An empty profile" }
            } ?: "Unreadable profile"
        )

        // A post in the group's name. The words are what is being decided, so
        // they are the detail rather than a count of them.
        TextNoteEvent.KIND -> Summary(label = "Post", detail = event.content)

        // The confederation's (docs/confederation.md): what the group would be joining,
        // with whom and on what terms, rather than a number. Giza says these to the other
        // groups' inboxes, sealed, and declines them as public events
        // (docs/confederation-without-coordinator.md, D6); a peer that proposes one still
        // reads as what it is.
        ConfederationKinds.PROPOSAL -> ConfederationStatements.parseProposal(event)?.let { proposal ->
            Summary(
                label = "A confederation, ${proposal.name}",
                detail = "Proposed with ${proposal.groups.size} groups · " +
                    "${proposal.threshold} of ${proposal.groups.size} groups to act",
            )
        } ?: Summary(label = "A confederation that cannot be read", detail = "")

        ConfederationKinds.CHARTER -> ConfederationCharterEvent.parse(event)?.let { charter ->
            Summary(label = "The confederation's charter", detail = "${charter.name}, naming its ${charter.groups.size} groups")
        } ?: Summary(label = "A charter that cannot be read", detail = "")

        ConfederationKinds.ACCEPTANCE -> Summary(
            label = "Accepting a confederation",
            detail = "Shows this group's admins and threshold to the other groups",
        )

        ConfederationKinds.REJECTION -> Summary(label = "Declining a confederation", detail = event.content)

        ConfederationKinds.WITHDRAWAL -> Summary(label = "Withdrawing a confederation proposal", detail = event.content)

        // What makes a group's proposal for its confederation to sign something -- a profile, a
        // post, its charter -- or its endorsement of one, something the confederation can act on
        // (docs/confederation-profile.md, D5; docs/confederation-proposals.md).
        ConfederationKinds.VOUCHER -> Summary(
            label = "Endorsing a proposal for a confederation to sign",
            detail = "Lets the confederation sign it once enough groups endorse it",
        )

        // A Bennu wallet's: declined on arrival, and said as what it is rather than
        // as a number. docs/giza-wallet-removal.md.
        in RetiredKinds.WALLET, in RetiredKinds.GROUP_LIGHTNING -> WALLET

        // External org-signing workflows (reactions, favorite relays, NIP-34 Git,
        // NIP-98 HTTP auth, Blossom, Zapstore, NIP-58 badges).
        // Note: kind 10002 (NIP-65) is intentionally left as "Event of kind 10002" to honor
        // docs/group-nostr-profile-and-posts.md D1 (verified by ProposedEventTest).
        7 -> Summary(
            label = "Reaction",
            detail = listOfNotNull(
                event.content.takeIf { it.isNotBlank() } ?: "+",
                tagValue(event.tags, "a")?.substringAfterLast(':')?.takeIf { it.isNotBlank() },
            ).joinToString(" · "),
        )
        10012 -> Summary(
            label = "Favorite relays",
            detail = event.tags
                .filter { it.size >= 2 && it[0] == "relay" }
                .map { it[1].removePrefix("wss://").trimEnd('/') }
                .filter { it.isNotBlank() }
                .joinToString(", ")
                .ifEmpty { "No relays" },
        )
        30617 -> Summary(
            label = "Git repository announcement (NIP-34)",
            detail = listOfNotNull(
                tagValue(event.tags, "name") ?: tagValue(event.tags, "d"),
                tagValue(event.tags, "description"),
            ).joinToString(" · ").ifEmpty { event.content },
        )
        30618 -> Summary(
            label = "Git repository state (NIP-34)",
            detail = tagValue(event.tags, "d") ?: event.content,
        )
        1617, 1618 -> Summary(
            label = if (event.kind == 1617) "Git patch (NIP-34)" else "Git pull request (NIP-34)",
            detail = tagValue(event.tags, "subject") ?: event.content.lineSequence().firstOrNull().orEmpty(),
        )
        1621 -> Summary(
            label = "Git issue (NIP-34)",
            detail = tagValue(event.tags, "subject") ?: event.content.lineSequence().firstOrNull().orEmpty(),
        )
        27235 -> Summary(
            label = "HTTP authorization (NIP-98)",
            detail = listOfNotNull(
                tagValue(event.tags, "method"),
                tagValue(event.tags, "u"),
            ).joinToString(" ").ifEmpty { event.content },
        )
        24242 -> Summary(
            label = "Blossom media authorization",
            detail = listOfNotNull(
                tagValue(event.tags, "t"),
                event.content.takeIf { it.isNotBlank() },
            ).joinToString(" · "),
        )
        32267, 30063 -> Summary(
            label = if (event.kind == 32267) "App metadata (Zapstore)" else "App release (Zapstore)",
            detail = listOfNotNull(
                tagValue(event.tags, "name") ?: tagValue(event.tags, "d"),
                tagValue(event.tags, "version"),
            ).joinToString(" · ").ifEmpty { event.content },
        )
        30009, 8 -> Summary(
            label = if (event.kind == 30009) "Badge definition (NIP-58)" else "Badge award (NIP-58)",
            detail = tagValue(event.tags, "name") ?: tagValue(event.tags, "d") ?: event.content,
        )

        else -> Summary(label = "Event of kind ${event.kind}", detail = event.content)
    }

    private fun tagValue(tags: Array<Array<String>>, name: String): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotBlank() }
}
