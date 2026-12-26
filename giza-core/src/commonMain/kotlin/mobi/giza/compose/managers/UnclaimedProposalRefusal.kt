package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.extension.GizaExtensions

/**
 * What this device declines to sign: a host's own check on a kind it claims, or else the library's
 * wallet rule (docs/giza-library.md, D7).
 *
 * The wallet rule is [WalletRefusal]: Giza keeps no wallet, so it declines a wallet's proposal out
 * loud rather than signing what it cannot check. A host that does keep one -- Curare's and Mantra's
 * own Phoenix wallets, or a future group wallet -- claims the retired kinds it signs, and its check
 * replaces the decline. Every other kind is untouched: the wallet rule does not read it, and no host
 * check applies.
 */
object UnclaimedProposalRefusal {
    /** A refusal: [detail] for this device's log, [reason] for the decline the group reads. */
    data class Refusal(val detail: String, val reason: String)

    fun of(events: List<Event>, extensions: GizaExtensions): Refusal? =
        events.firstNotNullOfOrNull { of(it, extensions) }

    fun of(event: Event, extensions: GizaExtensions): Refusal? {
        val claimed = extensions.kinds[event.kind]
        if (claimed != null) {
            if (claimed.localOnly) {
                return Refusal(
                    detail = "is marked localOnly by the host",
                    reason = "Kind ${event.kind} is kept on this device and cannot be signed by a group",
                )
            }
            return claimed.check?.refusal(event)?.let { Refusal(detail = "is refused by the host's check: $it", reason = it) }
        }
        return WalletRefusal.of(event)?.let { Refusal(detail = it, reason = WalletRefusal.REASON) }
    }
}
