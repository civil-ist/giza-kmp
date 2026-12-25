package mobi.giza.compose.extension

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.Kind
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
 * an expiry of its own.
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
)

/** A host's check on an event its group proposes to sign. */
fun interface ProposalCheck {
    /** Why this device will not sign [event], in words the group reads; null to sign it. */
    fun refusal(event: Event): String?
}

class GizaExtensions(kinds: List<HostKind> = emptyList()) {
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
