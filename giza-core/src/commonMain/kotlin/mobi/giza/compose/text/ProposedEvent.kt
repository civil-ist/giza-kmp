package mobi.giza.compose.text

import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlinx.coroutines.CancellationException
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.crypto.sha2.sha256
import mobi.giza.compose.nostr.media.GroupMediaPolicy
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.bunker.BunkerSanitizer
import mobi.giza.compose.extension.GizaExtensions
import mobi.giza.compose.extension.HostExtensions
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.managers.WalletRefusal
import mobi.giza.compose.nostr.GroupRelaySet
import mobi.giza.compose.nostr.RetiredKinds
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.displayUrl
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
     * Full sanitized inspection payload of an [Event] so approvers can verify
     * complete content, kind, timestamp, and every tag before signing (even for
     * up to 64 KiB external NIP-46 payloads).
     */
    data class Inspection(
        val kind: Int,
        val createdAt: Long,
        val sanitizedContent: String,
        val sanitizedTags: List<List<String>>,
        val pubKey: HexKey = "",
    )

    fun inspect(event: Event): Inspection = Inspection(
        kind = event.kind,
        createdAt = event.createdAt,
        sanitizedContent = BunkerSanitizer.escapeControlOrBidi(event.content, Int.MAX_VALUE),
        sanitizedTags = event.tags.map { row ->
            row.map { BunkerSanitizer.escapeControlOrBidi(it, Int.MAX_VALUE) }
        },
        pubKey = event.pubKey,
    )

    /**
     * Whether [summarize] omits tags or truncates/summarizes fields of [event] so the
     * approval screen should show full sanitized inspection details upfront.
     */
    fun hasHiddenDetails(event: Event): Boolean {
        val cleanedContent = BunkerSanitizer.clean(event.content)
        return when (event.kind) {
            ConfederationKinds.CHARTER -> true
            GroupKeyStateEvent.KIND,
            SubgroupBirthCertificateEvent.KIND,
            GovernanceStatementEvent.KIND,
            InboxAnnouncement.KEY_KIND,
            InboxAnnouncement.RELAYS_KIND,
            InboxSeal.KIND,
            in ConfederationKinds.ALL,
            ConfederationKinds.VOUCHER -> false

            TextNoteEvent.KIND ->
                event.tags.isNotEmpty() ||
                    cleanedContent.length > 240 ||
                    event.content != cleanedContent

            // The summary says each relay a stranger could dial, and General's
            // markers. Anything else in the list -- content, a tag of another
            // shape or name, a relay twice, a control or bidi character -- is
            // shown in full, since these also arrive from external NIP-46 clients.
            in GroupRelaySet.KINDS -> GroupRelaySet.ofKind(event.kind)!!.let { set ->
                event.content.isNotEmpty() ||
                    set.invalidRelayIn(event.tags) != null ||
                    event.tags.any { it.isEmpty() || it[0] != set.relayTagName } ||
                    set.parse(event.tags).size != event.tags.size ||
                    event.tags.any { row -> row.any(BunkerSanitizer::hasControlOrBidi) }
            }

            else -> true
        }
    }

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

    /**
     * [currentMediaPolicy] is the group's media policy as it stands, where the caller knows the
     * group: a statement names a changed setting by the hash of its new value, and with the
     * current one a peer-to-peer files change can be said as on or off. Null where it is unknown.
     */
    fun summarize(
        event: Event,
        nameOf: (HexKey) -> String? = { null },
        currentMediaPolicy: (() -> EncryptedMediaPolicyV2?)? = null,
        // A host's own words for a kind it claims come first: a host claims nothing in the library's
        // bands but a retired wallet kind it signs itself, and that one it describes better than
        // the library's refusal does (docs/giza-library.md, Phase 8).
        extensions: GizaExtensions = HostExtensions.current,
    ): Summary = hostSummary(event, extensions) ?: when (event.kind) {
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
            // The statement names a changed setting by its component and the hash of its new
            // value, so the media policy (docs/p2p-media-webtorrent.md, D6) is named for what it
            // governs; whether it turns peer-to-peer files on or off is the commit's, which this
            // device has checked matches the statement before asking.
            val mediaPolicy = change.components.containsKey(EncryptedMediaPolicyV2.COMPONENT_ID)
            val otherSettings = change.components.keys.any { it != EncryptedMediaPolicyV2.COMPONENT_ID }
            val membership = change.adds.isNotEmpty() || change.removes.isNotEmpty() || change.admins != null
            Summary(
                label = if (membership || change.components.isEmpty()) "A change to who is in this group" else "A change to this group's settings",
                detail = listOfNotNull(
                    change.adds.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Adds ") { name(it.account) },
                    change.removes.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Removes ") { name(it) },
                    change.admins?.joinToString(prefix = "Admins afterwards: ") { name(it) },
                    change.components[EncryptedMediaPolicyV2.COMPONENT_ID]?.let { mediaPolicyChange(it, currentMediaPolicy) },
                    "Changes its settings".takeIf { otherSettings },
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

        // One of the group's relay lists (docs/group-nostr-profile-and-posts.md, D1),
        // shown as hosts: every entry starts wss://, so the scheme is the part that
        // never tells two apart. An empty one is a list the group is withdrawing, and
        // says so. Messages is the inbox's 10050, said above in the inbox's words.
        in GroupRelaySet.KINDS -> GroupRelaySet.ofKind(event.kind)!!.let { set ->
            Summary(
                label = "${set.name} relay list",
                detail = set.parse(event.tags).joinToString { relay ->
                    val host = BunkerSanitizer.clean(relay.displayUrl())
                    when {
                        !set.hasReadWriteMarkers || (relay.read && relay.write) -> host
                        relay.read -> "$host (read)"
                        else -> "$host (write)"
                    }
                }.ifEmpty { "No relays" },
            )
        }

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
                    safeExternal(metadata.anyName(), 96),
                    safeExternal(metadata.about, 240),
                ).joinToString(" · ").ifEmpty { "An empty profile" }
            } ?: "Unreadable profile"
        )

        // A post in the group's name. The words are what is being decided, so
        // they are the detail rather than a count of them.
        TextNoteEvent.KIND -> Summary(label = "Post", detail = safeExternal(event.content, 240).orEmpty())

        // The confederation's (docs/confederation.md): what the group would be joining,
        // with whom and on what terms, rather than a number. Giza says these to the other
        // groups' inboxes, sealed, and declines them as public events
        // (docs/confederation-without-coordinator.md, D6); a peer that proposes one still
        // reads as what it is.
        ConfederationKinds.PROPOSAL -> ConfederationStatements.parseProposal(event)?.let { proposal ->
            Summary(
                label = "A confederation, ${BunkerSanitizer.clean(proposal.name)}",
                detail = "Proposed with ${proposal.groups.size} groups · " +
                    "${proposal.threshold} of ${proposal.groups.size} groups to act",
            )
        } ?: Summary(label = "A confederation that cannot be read", detail = "")

        ConfederationKinds.CHARTER -> ConfederationCharterEvent.parse(event)?.let { charter ->
            Summary(label = "The confederation's charter", detail = "${BunkerSanitizer.clean(charter.name)}, naming its ${charter.groups.size} groups")
        } ?: Summary(label = "A charter that cannot be read", detail = "")

        ConfederationKinds.ACCEPTANCE -> Summary(
            label = "Accepting a confederation",
            detail = "Shows this group's admins and threshold to the other groups",
        )

        ConfederationKinds.REJECTION -> Summary(label = "Declining a confederation", detail = BunkerSanitizer.clean(event.content))

        ConfederationKinds.WITHDRAWAL -> Summary(label = "Withdrawing a confederation proposal", detail = BunkerSanitizer.clean(event.content))

        // What makes a group's proposal for its confederation to sign something -- a profile, a
        // post, its charter -- or its endorsement of one, something the confederation can act on
        // (docs/confederation-profile.md, D5; docs/confederation-proposals.md).
        ConfederationKinds.VOUCHER -> Summary(
            label = "Endorsing a proposal for a confederation to sign",
            detail = "Lets the confederation sign it once enough groups endorse it",
        )

        // A Bennu wallet's: declined on arrival, and said as what it is rather than
        // as a number. docs/giza-wallet-removal.md.
        mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.RECORD -> Summary(
            label = "Hold a stored secret",
            detail = "Every admin has its share. Approving records that the group holds it",
        )

        mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.RETIRE -> Summary(
            label = "Stop holding a stored secret",
            detail = "Every admin's share of it will be deleted, and nobody can open it again",
        )

        in RetiredKinds.WALLET, in RetiredKinds.GROUP_LIGHTNING -> WALLET

        // External org-signing workflows (reactions, favorite relays, NIP-34 Git,
        // NIP-98 HTTP auth, Blossom, Zapstore/NIP-82, NIP-58 badges).
        // Client-supplied fields are sanitized against control characters and Unicode
        // bidi overrides (Regent `sanitize.rs` pattern) before reaching admin prompts.
        // Kind 10002 (NIP-65) is the group's General relay list, said above; kind
        // 30023 is still the generic "Event of kind N".
        7 -> Summary(
            label = "Reaction",
            detail = listOfNotNull(
                safeExternal(event.content, 16) ?: "+",
                safeExternal(tagValue(event.tags, "a")?.substringAfterLast(':'), 96),
            ).joinToString(" · "),
        )
        10012 -> Summary(
            label = "Favorite relays",
            detail = event.tags
                .filter { it.size >= 2 && it[0] == "relay" }
                .mapNotNull { safeExternal(it[1].removePrefix("wss://").trimEnd('/'), 96) }
                .take(8)
                .joinToString(", ")
                .ifEmpty { "No relays" },
        )
        30617 -> Summary(
            label = "Git repository announcement (NIP-34)",
            detail = listOfNotNull(
                safeExternal(tagValue(event.tags, "name") ?: tagValue(event.tags, "d"), 96),
                safeExternal(tagValue(event.tags, "description"), 160),
            ).joinToString(" · ").ifEmpty { safeExternal(event.content, 160).orEmpty() },
        )
        30618 -> Summary(
            label = "Git repository state (NIP-34)",
            detail = mobi.giza.compose.bunker.Nip34RepositoryState.summarizeState(event),
        )
        1617, 1618, 1619 -> Summary(
            label = when (event.kind) {
                1617 -> "Git patch (NIP-34)"
                1618 -> "Git pull request (NIP-34)"
                else -> "Git pull request update (NIP-34)"
            },
            detail = safeExternal(
                tagValue(event.tags, "subject") ?: event.content.lineSequence().firstOrNull(),
                160,
            ).orEmpty(),
        )
        1621 -> Summary(
            label = "Git issue (NIP-34)",
            detail = safeExternal(
                tagValue(event.tags, "subject") ?: event.content.lineSequence().firstOrNull(),
                160,
            ).orEmpty(),
        )
        in 1630..1633 -> Summary(
            label = "Git status (NIP-34)",
            detail = safeExternal(event.content.lineSequence().firstOrNull(), 160).orEmpty(),
        )
        27235 -> Summary(
            label = "HTTP authorization (NIP-98)",
            detail = listOfNotNull(
                safeExternal(tagValue(event.tags, "method"), 16),
                safeExternal(tagValue(event.tags, "u"), 160),
            ).joinToString(" ").ifEmpty { safeExternal(event.content, 160).orEmpty() },
        )
        24242 -> Summary(
            label = "Blossom media authorization",
            detail = listOfNotNull(
                safeExternal(tagValue(event.tags, "t"), 32),
                safeExternal(event.content, 160),
            ).joinToString(" · "),
        )
        32267, 30063, 30509 -> Summary(
            label = when (event.kind) {
                32267 -> "App metadata (Zapstore)"
                30063 -> "App release (Zapstore)"
                else -> "Signing certificate link (NIP-82)"
            },
            detail = listOfNotNull(
                safeExternal(tagValue(event.tags, "name") ?: tagValue(event.tags, "d"), 96),
                safeExternal(tagValue(event.tags, "version"), 48),
            ).joinToString(" · ").ifEmpty { safeExternal(event.content, 160).orEmpty() },
        )
        30009, 8, 30008 -> Summary(
            label = when (event.kind) {
                30009 -> "Badge definition (NIP-58)"
                8 -> "Badge award (NIP-58)"
                else -> "Profile badges (NIP-58)"
            },
            detail = safeExternal(
                tagValue(event.tags, "name") ?: tagValue(event.tags, "d") ?: event.content,
                160,
            ).orEmpty(),
        )

        else -> Summary(
            label = "Event of kind ${event.kind}",
            detail = safeExternal(event.content, 240).orEmpty(),
        )
    }

    /**
     * A host's words for [event] (`HostKind.describe`), or null for the library's own.
     *
     * Cleaned and bounded as the library's own branches are: a host's words are often the event's
     * content passed through, and a row or the signing screen's header must not carry a control or
     * bidi character or a page of text because a host forgot to cut it. And asked behind a
     * boundary: this runs during composition, on the signing screen, in the room's list of
     * proposals and on the broadcast screen, and a host's parser that throws on content it did not
     * expect is the library's summary instead, not a crash of the host's app.
     */
    private fun hostSummary(event: Event, extensions: GizaExtensions): Summary? {
        val describe = extensions.kinds[event.kind]?.describe ?: return null
        val hostSummary = try {
            describe.summary(event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.e("The host couldn't describe ${event.id} of kind ${event.kind}", e)
            return null
        }
        return Summary(
            label = safeExternal(hostSummary.label, 96) ?: "Event of kind ${event.kind}",
            detail = safeExternal(hostSummary.detail, 240).orEmpty(),
        )
    }

    private val logger = Logger.withTag("ProposedEvent")

    private fun safeExternal(value: String?, maxChars: Int): String? =
        BunkerSanitizer.cleanOpt(value, maxChars)

    private fun tagValue(tags: Array<Array<String>>, name: String): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotBlank() }

    /**
     * What a change to the media policy whose new value hashes to [digest] does: turns
     * peer-to-peer files on or off when it is the one this device would make from the policy as it
     * stands (docs/p2p-media-webtorrent.md, D6), and otherwise only that it changes how files are
     * shared. The member's device checks the commit says what its statement says before asking.
     */
    private fun mediaPolicyChange(digest: String, currentMediaPolicy: (() -> EncryptedMediaPolicyV2?)?): String {
        val now = runCatching { currentMediaPolicy?.invoke() }.getOrNull()
        if (currentMediaPolicy != null) {
            fun hashOf(allowed: Boolean) = GroupMediaPolicy.change(now, allowed)?.let { sha256(it).toHexKey() }
            if (digest.equals(hashOf(true), ignoreCase = true)) return "Turns peer-to-peer files on"
            if (digest.equals(hashOf(false), ignoreCase = true)) return "Turns peer-to-peer files off"
        }
        return "Changes how files are shared"
    }
}
