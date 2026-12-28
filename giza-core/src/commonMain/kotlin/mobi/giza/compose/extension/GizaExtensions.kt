package mobi.giza.compose.extension

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.exceptions.LocalOnlyEventException
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.KindRegistry
import mobi.giza.compose.nostr.RetiredKinds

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
)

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
) {
    val kinds: Map<Kind, HostKind> = kinds.associateBy { it.kind }

    init {
        val repeated = kinds.groupBy { it.kind }.filterValues { it.size > 1 }.keys
        require(repeated.isEmpty()) { "kinds claimed twice: $repeated" }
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
