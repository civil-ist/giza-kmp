package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Kind
import fr.acinq.bitcoin.PublicKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArrayOrNull

/**
 * The public events groups use to agree to form a confederation (docs/confederation.md).
 *
 * Unlike every other kind this app defines, these leave the encryption: they are signed by a
 * group's key and sent to relays, because the groups they pass between share no room. So they
 * are **regular** kinds, outside NIP-01's addressable 30000-39999, where a relay keeps only the
 * newest event per address and could drop the proposal every acceptance points at (D1).
 *
 * 9430-9433 are in no NIP, nor in quartz, Curare or Bennu (Phase 0).
 */
object ConfederationKinds {
    const val PROPOSAL: Kind = 9430
    const val ACCEPTANCE: Kind = 9431
    const val REJECTION: Kind = 9432
    const val WITHDRAWAL: Kind = 9433

    /** The confederation's own public statement of which groups it is made of (Phase 15). Signed by the confederation. */
    const val CHARTER: Kind = 9434

    val ALL: Set<Kind> = setOf(PROPOSAL, ACCEPTANCE, REJECTION, WITHDRAWAL, CHARTER)

    /**
     * A formed confederation's groups deciding what it signs (docs/confederation-profile.md,
     * docs/confederation-proposals.md): a group proposing an event -- a profile, a post, the
     * charter -- and every other group endorsing or objecting to it. Rumors only, sealed group to
     * group like the proposal's statements; never on a relay, so never in [ALL].
     */
    const val CHANGE: Kind = 9435
    const val ENDORSEMENT: Kind = 9436
    const val OBJECTION: Kind = 9437

    /**
     * A group vouching, with its own signature, for one event its confederation is to sign: signed in
     * the same session as the group's 9435 or 9436, and carried only into the confederation's room,
     * where it is a role holder's consent (D5). Never published, so never in [ALL].
     */
    const val VOUCHER: Kind = 9438

    /** The statements of a proposal. The voucher is not one: it is signed, not sealed. */
    val CHANGE_KINDS: Set<Kind> = setOf(CHANGE, ENDORSEMENT, OBJECTION)

    /**
     * What a confederation signs, and so what a 9435 may carry: its profile (kind:0), its posts
     * (kind:1) and its charter ([CHARTER]).
     */
    val SIGNABLE: Set<Kind> = setOf(0, 1, CHARTER)

    /** How long a proposal stays open by default, and at most (D2). */
    const val DEFAULT_CHANGE_EXPIRY_SECONDS: Long = 3L * 24 * 60 * 60
    const val MAX_CHANGE_EXPIRY_SECONDS: Long = 7L * 24 * 60 * 60

    /** The answers a group can give, and the one a proposing group can take back. */
    val ANSWERS: Set<Kind> = setOf(ACCEPTANCE, REJECTION, WITHDRAWAL)

    fun isConfederationKind(kind: Kind): Boolean = kind in ALL

    /** Fewest groups a confederation is made of: one group is a group. */
    const val MIN_GROUPS = 2

    /** Most groups upstream's roster can carry. */
    const val MAX_GROUPS = 64

    /**
     * Most groups a confederation proposed between inboxes can name. Every statement is sealed
     * once per group and every seal holds a rumor naming every group, so a statement grows with the
     * square of the groups: 44 KB for 12, 65 KB for 16 (docs/confederation-without-coordinator.md,
     * Phase 0, check 4).
     */
    const val MAX_SUPERGROUP_GROUPS = 12

    /** Most bytes one statement's signing proposal may carry: about a relay's 64 KiB event, less the MLS framing. */
    const val MAX_STATEMENT_BYTES = 60_000

    /**
     * Most bytes of content one carried envelope holds (docs/confederation-dkg-inboxes.md, Phase 0):
     * NIP-44 pads each layer to a step before base64, so a wrap stays under a relay's 64 KiB only
     * while its rumor pads to 28,672 bytes or less. 26,000 leaves room for the escaping inside.
     * Also the most one person's single ceremony message may be: an envelope of one event is that
     * event and two brackets.
     */
    const val MAX_CARRIED_BYTES = 26_000

    /** Most roles, across every group, upstream's roster can carry. */
    const val MAX_ROLES = 128

    /** Most roles upstream's `access()` analysis can look at. Above it, nothing is refused; it is said. */
    const val MAX_ANALYSED_ROLES = 16

    /** Fewest admins a group can sign with inside the confederation: upstream's `t_g >= 2`. */
    const val MIN_INNER_THRESHOLD = 2

    /** How long a proposal stays open by default, and at most. */
    const val DEFAULT_EXPIRY_SECONDS: Long = 7L * 24 * 60 * 60
    const val MAX_EXPIRY_SECONDS: Long = 30L * 24 * 60 * 60

    /**
     * Whether [hex] is a 32-byte x-only public key, as an npub or a room id is: lowercase hex,
     * and a point on the curve. Everything here comes off a relay.
     */
    fun isPublicKey(hex: String?): Boolean {
        if (hex == null || !isHex32(hex)) return false
        val bytes = hex.hexToByteArrayOrNull() ?: return false
        return runCatching { PublicKey(byteArrayOf(2) + bytes).isValid() }.getOrDefault(false)
    }

    /** Whether [hex] is 32 bytes of lowercase hex, for ids and nonces. */
    fun isHex32(hex: String?): Boolean =
        hex != null && hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }
}
