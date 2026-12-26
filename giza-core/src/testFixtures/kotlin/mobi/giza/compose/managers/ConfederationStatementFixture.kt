package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import fr.acinq.bitcoin.PrivateKey
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationStatements

/**
 * Statements groups send each other, without a network to send them on
 * (docs/confederation-without-coordinator.md): each group a single key standing in for its quorum,
 * and each statement filed as an inbox would file it, beside a seal that key signed. A FROST
 * signature is an ordinary BIP 340 one, so a reader cannot tell the difference -- which is why
 * docs/confederation.md says a group cannot be told from a person.
 */
object ConfederationStatementFixture {
    fun key(n: Int): PrivateKey = PrivateKey(ByteArray(32).also { it[0] = 0x21; it[31] = n.toByte() })
    fun npub(n: Int): HexKey = npub(key(n))
    fun npub(key: PrivateKey): HexKey = key.publicKey().xOnly().value.toHex()

    const val CREATED_AT = 1_790_000_000L

    fun proposal(
        by: PrivateKey,
        groups: List<HexKey>,
        admins: List<HexKey>,
        threshold: Int = 2,
        innerThreshold: Int = 2,
        name: String = "Atlas",
        createdAt: Long = CREATED_AT,
        expiresAt: Long = createdAt + ConfederationKinds.DEFAULT_EXPIRY_SECONDS,
    ): Event {
        val group = npub(by)
        return ConfederationStatements.proposal(
            group, groups, threshold, name, "cd".repeat(32), expiresAt,
            ConfederationAdminList.ofV2(null, group, innerThreshold, admins)!!, createdAt,
        )
    }

    fun parsed(proposal: Event): ConfederationStatements.Proposal = ConfederationStatements.parseProposal(proposal)!!

    fun acceptance(by: PrivateKey, proposal: Event, admins: List<HexKey>, threshold: Int = 2, createdAt: Long = proposal.createdAt + 10): Event {
        val p = parsed(proposal)
        val group = npub(by)
        return ConfederationStatements.acceptance(group, p, ConfederationAdminList.ofV2(p.id, group, threshold, admins)!!, createdAt)
    }

    fun rejection(by: PrivateKey, proposal: Event, createdAt: Long = proposal.createdAt + 10): Event =
        ConfederationStatements.rejection(npub(by), parsed(proposal), "Not for us", createdAt)

    fun withdrawal(proposal: Event, createdAt: Long = proposal.createdAt + 20): Event =
        ConfederationStatements.withdrawal(parsed(proposal).proposingGroup, parsed(proposal), "", createdAt)

    /** A seal [by] signed around [rumor]: what makes a rumor the group's word. Its content is not read by the store. */
    fun seal(by: PrivateKey, rumor: Event): Event {
        val pubKey = npub(by)
        val tags = arrayOf(arrayOf("n", "ab".repeat(32)))
        val content = "sealed:${rumor.id}"
        val id = EventHasher.hashId(pubKey, rumor.createdAt - 60, 13, tags, content)
        return Event(id, pubKey, rumor.createdAt - 60, 13, tags, content, Nip01Crypto.sign(id.hexToByteArray(), by.value.toByteArray()).toHex())
    }

    /** Files [rumor] on [db] as [by]'s inbox would, opened in the room [inboxRoomId]. */
    suspend fun file(db: GizaDatabase, by: PrivateKey, rumor: Event, inboxRoomId: String? = null): Boolean =
        ConfederationManager.recordStatement(db, rumor, seal(by, rumor), inboxRoomId)
}
