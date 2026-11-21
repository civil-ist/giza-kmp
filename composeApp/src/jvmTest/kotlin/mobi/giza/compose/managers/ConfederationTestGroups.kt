package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import fr.acinq.bitcoin.PrivateKey
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalAcceptanceEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent.Invitee
import mobi.giza.compose.nostr.confederation.ConfederationProposalRejectionEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalWithdrawalEvent
import mobi.giza.compose.nostr.confederation.ConfederationSeal

/**
 * Groups that sign confederation events with a single key standing in for a quorum. A FROST
 * signature is an ordinary BIP 340 one, so a reader cannot tell the difference -- which is the
 * point of the tests that use these, and also why docs/confederation.md says a group cannot be
 * told from a person.
 */
object ConfederationTestGroups {
    fun key(n: Int): PrivateKey = PrivateKey(ByteArray(32).also { it[0] = 0x21; it[31] = n.toByte() })
    fun npub(n: Int): HexKey = key(n).publicKey().xOnly().value.toHex()

    const val CREATED_AT = 1_790_000_000L
    val EXPIRES_AT = CREATED_AT + ConfederationKinds.DEFAULT_EXPIRY_SECONDS

    fun signed(by: PrivateKey, kind: Kind, tags: Array<Array<String>>, content: String = "", createdAt: Long = CREATED_AT): Event {
        val pubKey = by.publicKey().xOnly().value.toHex()
        val id = EventHasher.hashId(pubKey = pubKey, createdAt = createdAt, kind = kind, tags = tags, content = content)
        val sig = Nip01Crypto.sign(data = id.hexToByteArray(), privKey = by.value.toByteArray()).toHex()
        return Event(id, pubKey, createdAt, kind, tags, content, sig)
    }

    fun proposal(
        by: PrivateKey,
        groups: List<HexKey>,
        coordinator: HexKey,
        threshold: Int = 2,
        name: String = "Atlas",
        createdAt: Long = CREATED_AT,
        expiresAt: Long = createdAt + ConfederationKinds.DEFAULT_EXPIRY_SECONDS,
    ): Event =
        signed(
            by, ConfederationKinds.PROPOSAL,
            ConfederationProposalEvent.assembleTags(
                groups = groups.map { Invitee(it, "wss://relay.example") },
                coordinator = coordinator,
                threshold = threshold,
                name = name,
                nonce = "cd".repeat(32),
                expiresAt = expiresAt,
            ),
            ConfederationProposalEvent.content(name, groups.size),
            createdAt = createdAt,
        )

    fun acceptance(by: PrivateKey, proposal: Event, admins: List<HexKey>, threshold: Int = 2, secret: ByteArray = ByteArray(32) { 5 }): Event {
        val parsed = ConfederationProposalEvent.parse(proposal)!!
        val group = by.publicKey().xOnly().value.toHex()
        val sealed = ConfederationSeal.seal(secret, parsed.coordinator, ConfederationAdminList.of(parsed.id, group, threshold, admins)!!)
        return signed(
            by, ConfederationKinds.ACCEPTANCE,
            ConfederationProposalAcceptanceEvent.assembleTags(parsed.id, null, parsed.proposingGroup, parsed.coordinator, sealed.ephemeralPublicKey),
            sealed.content, createdAt = proposal.createdAt + 10,
        )
    }

    fun rejection(by: PrivateKey, proposal: Event): Event = signed(
        by, ConfederationKinds.REJECTION,
        ConfederationProposalRejectionEvent.assembleTags(proposal.id, null, proposal.pubKey), "Not for us",
        createdAt = proposal.createdAt + 10,
    )

    fun withdrawal(by: PrivateKey, proposal: Event): Event = signed(
        by, ConfederationKinds.WITHDRAWAL,
        ConfederationProposalWithdrawalEvent.assembleTags(proposal.id, null, ConfederationProposalEvent.parse(proposal)!!.groupPublicKeys), "",
        createdAt = proposal.createdAt + 20,
    )
}
