package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent

/**
 * What Giza declines to sign, now that it has no wallet (docs/giza-wallet-removal.md,
 * Phase 1).
 *
 * A Bennu member can share a group with a Giza member and put a wallet to it: a spend, a
 * guarded member wallet, a guarded subgroup. Giza used to check each of these before it
 * signed. With that code gone it can check none of them, and a device that signs what it
 * cannot check is a rubber stamp -- in a 2-of-3 group, one Giza approval and one dishonest
 * Bennu member are a quorum. So it fails closed: it declines, out loud, so the group counts
 * the refusal rather than waiting on a member who will never answer.
 *
 * Read from the tags as they are on the wire, by name, rather than through the wallet's
 * own parsers -- this has to keep working after those are deleted.
 */
object WalletRefusal {
    /** What a decline says, on the wire and in this device's transcript. */
    const val REASON = "This device doesn't sign for wallets"

    private const val GUARDIAN_TAG = "guardian"
    private const val WALLET_TAG = "wallet"
    private const val UNGUARDED = "unguarded"
    private const val GUARDED = "guarded"

    /**
     * Why [events] are a wallet's to sign, or null when they are not. A birth certificate
     * is one when it grants guardian keys or decides anything but `unguarded`: a plain
     * certificate is the group making a subgroup, which Giza still does.
     */
    fun of(events: List<Event>): String? = events.firstNotNullOfOrNull(::of)

    /**
     * Whether a birth certificate decided its subgroup is guarded: a `wallet` tag saying
     * `guarded`. A Bennu signer refuses an unguarded child of such a group
     * (`refuseCertificate` in Bennu's SubgroupManager), so Giza does not offer to make one
     * (W5). Guardian keys alone, on a certificate from before policies, decide nothing,
     * and Bennu lets such a group make a plain child.
     */
    fun isGuarded(certificate: Event): Boolean =
        certificate.tags.any { it.firstOrNull() == WALLET_TAG && it.getOrNull(1) == GUARDED }

    fun of(event: Event): String? = when {
        RetiredKinds.isRetired(event.kind) -> "is a wallet's (kind ${event.kind})"
        event.kind == SubgroupBirthCertificateEvent.KIND && event.tags.any { it.firstOrNull() == GUARDIAN_TAG } ->
            "grants guardian keys over a subgroup's wallet"
        event.kind == SubgroupBirthCertificateEvent.KIND &&
            event.tags.any { it.firstOrNull() == WALLET_TAG && it.getOrNull(1) != UNGUARDED } ->
            "decides a subgroup's wallet"
        // A subgroup's key state carries its birth certificates whole, and signing
        // the one is agreeing to each of the others.
        event.kind == GroupKeyStateEvent.KIND ->
            GroupKeyStateEvent.parseBirthCertificates(event.tags).firstNotNullOfOrNull(::of)
                ?.let { "carries a certificate that $it" }
        else -> null
    }
}
