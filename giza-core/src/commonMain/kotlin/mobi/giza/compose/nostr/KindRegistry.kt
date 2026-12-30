package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.Kind

/**
 * The kinds the library sends, by band (docs/kind-registry.md, D8 of docs/giza-library.md).
 *
 * Giza, civil.ist, Curare and Mantra share one network, and a kind means one thing on it. A host
 * that sends kinds of its own takes them from outside these bands; [mobi.giza.compose.extension.GizaExtensions]
 * refuses one inside, and `KindRegistryTest` fails when the library itself declares a kind outside.
 *
 * The retired wallet kinds ([RetiredKinds]) sit inside the bands and stay reserved: a Bennu peer
 * still sends them, and reusing one would make its wallet proposal read as something else. They are
 * the one part of the bands a host may claim -- a host with a wallet of its own signs them.
 */
object KindRegistry {
    val LIBRARY_BANDS: List<IntRange> = listOf(
        9430..9439,     // confederation statements and answers
        30310..30349,   // ChillDKG, FROST signing and its decline (30330), key state, chronicle,
                        // subgroup certificates, the retired RetiredKinds.WALLET, share refresh/repair
        // Named, not spelled: wallet-audit.sh fails on a retired kind's number outside RetiredKinds.
        RetiredKinds.GROUP_LIGHTNING,
        30370..30439,   // governance, confederation ceremony and signing, threshold ECDH, inbox,
                        // stored secrets, delivery receipts, device group, the mesh binding (30436)
        31980..31989,   // group bunker policy
    )

    /**
     * Kinds outside any band: WebTorrent's peer signals, ephemeral; and NIP-AC's call events
     * (nips#2301, docs/p2p-voice-calls.md, D7), which are a NIP's and quartz's constants, not the
     * library's, but which the library reads, so no host may claim one for something else.
     */
    val LIBRARY_SINGLES: Set<Kind> = setOf(PEER_SIGNAL_OFFER, PEER_SIGNAL_EPHEMERAL) +
        mobi.giza.compose.nostr.call.CallSignals.KINDS

    /**
     * Kinds the library itself reads in two meanings, and what tells them apart. Each is a debt,
     * kept here so that it is written down rather than found (docs/kind-registry.md).
     */
    val SHARED: Map<Kind, String> = mapOf(
        30330 to "FROST's DECLINE carries a frost_session tag; the Marmot DM envelope carries none, " +
            "and FrostSigningManager drops a payload without one",
    )

    fun isLibraryKind(kind: Kind): Boolean = LIBRARY_BANDS.any { kind in it } || kind in LIBRARY_SINGLES

    private const val PEER_SIGNAL_OFFER: Kind = 21059
    private const val PEER_SIGNAL_EPHEMERAL: Kind = 25100
}
