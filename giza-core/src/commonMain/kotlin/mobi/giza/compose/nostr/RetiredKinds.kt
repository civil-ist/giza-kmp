package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.Kind

/**
 * The kinds Bennu's wallets put on the wire, which Giza no longer reads, writes or signs
 * -- and which it never gives to anything else (docs/giza-wallet-removal.md).
 *
 * Retired, not freed. Bennu goes on using every one of them, and a Bennu member can share
 * a group with a Giza member. A Giza kind put on one of these numbers would be read by
 * every Bennu peer as a wallet message, which is how the nip30303 documents and the key
 * ceremony came to collide (docs/ceremony-creation.md, F13). `RetiredKindsTest` fails if a
 * live kind set ever overlaps them.
 *
 * Written out rather than read from the wallet's own classes, for the reason a migration
 * writes out its constants: this has to keep meaning what it means after those classes
 * are deleted.
 */
object RetiredKinds {
    /**
     * The group's on-chain wallet, its member wallets and the guardian notices:
     *
     *  - 30331 a group wallet statement, which the group signs;
     *  - 30332 a signing proposal over a transaction or a sweep (the `chain`, `account`,
     *    `sweep` and `guarded` tags ride it);
     *  - 30333 a guarded wallet notice;
     *  - 30334 a member wallet certificate, which the group signs;
     *  - 30335 a member wallet request;
     *  - 30336 a member wallet key notice;
     *  - 30337 a member wallet policy, which the group signs.
     */
    val WALLET: IntRange = 30331..30337

    /**
     * The group Lightning wallet: its Iceberg ceremony (30350-30354), its statements and
     * authorisations (30355, 30356, 30363, which the group signs), the node seed (30357),
     * co-signing (30358-30361) and the operator's traffic (30362, 30364-30366).
     */
    val GROUP_LIGHTNING: IntRange = 30350..30366

    /** A signing proposal over a transaction or a sweep, rather than over events. */
    const val TRANSACTION_PROPOSAL: Kind = 30332

    /**
     * The kinds that announce a wallet, rather than run one: what the group signed to open
     * a wallet, guard a member's, or open a Lightning wallet. One of these arriving in a
     * room is the only one worth a line; the rest of the traffic is silent.
     */
    val ANNOUNCEMENTS: Set<Kind> = setOf(30331, 30334, 30355)

    fun isRetired(kind: Kind): Boolean = kind in WALLET || kind in GROUP_LIGHTNING
}
