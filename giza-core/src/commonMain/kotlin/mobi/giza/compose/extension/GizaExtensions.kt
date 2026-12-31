package mobi.giza.compose.extension

import mobi.giza.compose.nostr.chronicle.ChronicleKinds
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.exceptions.LocalOnlyEventException
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.KindRegistry
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.text.ProposedEvent

/**
 * What a host adds to the engine (docs/giza-library.md, D5 and Phase 5): the kinds it owns, and for
 * each what the engine should do that it would not do on its own.
 *
 * Without a host kind the engine already handles a host's events reasonably: it files them, signs
 * them when the group approves, and wraps them with the unclassified week's expiry. A [HostKind] is
 * for the cases where that is not enough -- a check before signing, a retired kind the host does sign,
 * an expiry of its own, or a kind that must never leave the device.
 */
data class HostKind(
    val kind: Kind,
    /**
     * Checked before this device signs an event of [kind] for its group: a reason to decline, said
     * out loud to the group, or null to sign. Without one, the event is signed once approved.
     */
    val check: ProposalCheck? = null,
    /**
     * How long a wrapped event of [kind] lives (docs/disappearing-messages.md). Without one it falls
     * to the unclassified week, which `DisappearingMessagesTest` refuses for the library's own kinds.
     */
    val expiry: DisappearingMessages.ExpiryClass? = null,
    /**
     * When true, events of [kind] stay strictly on this device: outbound relay, gift-wrap, Marmot,
     * and group-signing boundaries throw [LocalOnlyEventException] rather than sending or proposing.
     */
    val localOnly: Boolean = false,
    /**
     * How a proposal of [kind] is said to the member asked to sign it, on the signing screen and in
     * the room's list of proposals. Without one it is "Event of kind N" and its content.
     */
    val describe: ProposalDescription? = null,
    /**
     * The room's transcript line when the group's own signature on an event of [kind] arrives in
     * the room -- the line `ChatMessage` writes for a post or a profile the group signed. Asked only
     * for an event the group's key verifies, so no member can put a line in the group's mouth.
     * Without one, the event shows as an unsupported one.
     */
    val line: HostChatLine? = null,
    /**
     * That an event of [kind] the group signed is something it says publicly, so a member may send
     * it to relays from the broadcast screen, and the relays it should go to beside the group's own
     * lists. Without one it is never sent from there: the library sends only what it knows is
     * public (docs/group-nostr-profile-and-posts.md, D7).
     */
    val broadcast: HostBroadcast? = null,
    /**
     * A member's own event of [kind] in the room, not the group's signature on one: Mantra's
     * submissions, a member putting work in front of the group to take up. The host files it where it
     * keeps its own data and returns the room's line, or null for none. Asked only for an event whose
     * sender the room authenticated, and never for one the group's key verifies, which is [line]'s.
     * Never on a retired wallet kind, whose member's event the library refuses itself. Without one,
     * or when it throws, such an event goes on to the library's arms, as before the host claimed it.
     */
    val received: HostReceived? = null,
)

/** A host's handling of a member's own event of a kind it claims. */
fun interface HostReceived {
    /** Files [event], sent by [senderPublicKey] into [room]; the room's line for it, or null for none. */
    suspend fun received(event: Event, room: HostChatRoom, senderPublicKey: HexKey): String?
}

/** A host's words for a proposal of a kind it claims. */
fun interface ProposalDescription {
    /**
     * What [event] is, as [ProposedEvent.Summary]'s label, and which one, as its detail. Both are
     * cleaned of control and bidi characters and cut to length before they are shown, as the
     * library's own summaries are, so the event's content can be passed through as it is. One
     * that throws is shown as the library would show the event without it.
     */
    fun summary(event: Event): ProposedEvent.Summary
}

/**
 * A host's transcript line for an event of a kind it claims, which its group signed.
 *
 * The words are stored with the row and shown as a system line, as the library's own group lines
 * are; they are not localised later, the same as the library's.
 */
fun interface HostChatLine {
    /** The line for [event], signed by the group of [room]; null for no line at all. */
    suspend fun line(event: Event, room: HostChatRoom): String?
}

/** A host's say in where an event of a kind it claims is sent, when a member sends it. */
fun interface HostBroadcast {
    /**
     * Relays, as `wss://` URLs, to send [event] to beside the group's General list; empty for none.
     * The member sees them before sending, and a relay the group blocked is dropped whatever this
     * says. A URL that is not a relay is ignored.
     */
    suspend fun relays(event: Event, room: HostChatRoom): List<String>
}

/** The room a [HostChatLine] is asked about, and what the group has already signed in it. */
interface HostChatRoom {
    /** The room's id, which is the group's public key. */
    val chatRoomId: String

    /** Every event of [kind] this group has signed and this device has filed, as `GroupSignedEvent`s. */
    suspend fun signedEvents(kind: Kind): List<GroupSignedEvent>
}

/** A host's check on an event its group proposes to sign. */
fun interface ProposalCheck {
    /** Why this device will not sign [event], in words the group reads; null to sign it. */
    fun refusal(event: Event): String?
}

/**
 * Host storage lifecycle callbacks for apps that keep a separate database beside the library's
 * (docs/giza-library.md, D4). Called around forgetting a local account and wiping local data so
 * host-owned records stay consistent even if interrupted partway.
 */
interface HostLifecycleHooks {
    suspend fun prepareForgetOwner(publicKey: HexKey) {}
    suspend fun forgetOwner(publicKey: HexKey) {}
    suspend fun prepareWipeData() {}
    suspend fun wipeData() {}

    companion object {
        val NONE: HostLifecycleHooks = object : HostLifecycleHooks {}
    }
}

class GizaExtensions(
    kinds: List<HostKind> = emptyList(),
    val lifecycle: HostLifecycleHooks = HostLifecycleHooks.NONE,
    /** The daily reminders the host shows, scheduled by the runtime on each platform. Null for none. */
    val reminders: HostReminders? = null,
    /**
     * The host's kinds a chronicle carries to a member who joins late, in the order they apply: where
     * one kind's rows hang off another's, the one they hang off comes first (`ChronicleKinds`).
     * Mantra's documents are the first: a dialect before an artifact, an artifact before its
     * chapters.
     *
     * Only kinds the host claims, and none of the library's: the library carries none of its own on
     * purpose (`ChronicleEvent.KINDS`), since a group-signed statement about the group itself, such
     * as an old key state, replays as validly as the day it was signed. A host names only work it
     * can apply twice. Empty, a chronicle is neither asked for nor sent.
     *
     * Never a [HostKind.localOnly] kind: a page travels as kind:30327, and the guards on the way out
     * read that outer kind, never the payloads inside it. Never a retired wallet kind either, which
     * has its own way to a member who joins late.
     */
    chronicle: List<Kind> = emptyList(),
) {
    /** The constructor hosts built before [chronicle] call, kept so they link without a rebuild. */
    @Deprecated("Kept for hosts compiled before chronicle", level = DeprecationLevel.HIDDEN)
    constructor(
        kinds: List<HostKind> = emptyList(),
        lifecycle: HostLifecycleHooks = HostLifecycleHooks.NONE,
        reminders: HostReminders? = null,
    ) : this(kinds, lifecycle, reminders, emptyList())

    val kinds: Map<Kind, HostKind> = kinds.associateBy { it.kind }

    /** [chronicle] as the chronicle machinery reads it. */
    val chronicle: ChronicleKinds = ChronicleKinds(chronicle)

    init {
        val repeated = kinds.groupBy { it.kind }.filterValues { it.size > 1 }.keys
        require(repeated.isEmpty()) { "kinds claimed twice: $repeated" }
        val repeatedInChronicle = chronicle.groupBy { it }.filterValues { it.size > 1 }.keys
        require(repeatedInChronicle.isEmpty()) { "kinds chronicled twice: $repeatedInChronicle" }
        val unclaimed = chronicle.filterNot { it in this.kinds }
        require(unclaimed.isEmpty()) { "a host chronicles only kinds it claims, not $unclaimed" }
        val keptOnDevice = chronicle.filter { this.kinds.getValue(it).localOnly }
        require(keptOnDevice.isEmpty()) { "a host chronicles no kind it keeps on the device, not $keptOnDevice" }
        val wallet = chronicle.filter { RetiredKinds.isRetired(it) }
        require(wallet.isEmpty()) { "a host chronicles no retired wallet kind, not $wallet" }
        val takesWallet = kinds.filter { it.received != null && RetiredKinds.isRetired(it.kind) }.map { it.kind }
        require(takesWallet.isEmpty()) { "a host takes no member's event of a retired wallet kind, not $takesWallet" }
        kinds.forEach { claimed ->
            require(!KindRegistry.isLibraryKind(claimed.kind) || RetiredKinds.isRetired(claimed.kind)) {
                "kind ${claimed.kind} is the library's (docs/kind-registry.md): a host claims a kind outside " +
                    "its bands, or a retired wallet kind it signs itself"
            }
        }
    }

    fun claims(kind: Kind): Boolean = kind in kinds

    fun isLocalOnly(kind: Kind): Boolean = kinds[kind]?.localOnly == true

    /** Throws [LocalOnlyEventException] if [kind] is marked [HostKind.localOnly]. */
    fun refuseLocalOnly(kind: Kind, path: String) {
        if (isLocalOnly(kind)) throw LocalOnlyEventException(kind, path)
    }

    companion object {
        val NONE = GizaExtensions()
    }
}

/**
 * The process's extensions, as `GizaRuntime` installed them. The engine's signing and expiry rules are
 * static functions called from deep in the inbound path, so they read this rather than having the
 * extensions threaded through every caller; each rule also takes them as a parameter, which is what
 * its tests pass.
 */
object HostExtensions {
    @kotlin.concurrent.Volatile
    var current: GizaExtensions = GizaExtensions.NONE
        private set

    fun install(extensions: GizaExtensions) {
        current = extensions
    }
}
