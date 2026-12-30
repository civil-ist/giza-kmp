package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.ShareRefreshSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.ShareRefreshStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.ShareRefreshEvents

/**
 * Two profiles on one phone in one share refresh (docs/two-profiles-in-one-group.md, D3).
 *
 * A refresh's id is its coordinator's, so while its row was keyed by that alone the
 * second profile on a phone found the first one's row and dealt out of it -- and the
 * key the refresh rotates was the first profile's row too, so it ended holding the
 * first one's share of the next generation. Each has to deal, confirm and keep a share
 * of its own, and then sign with it.
 *
 * Alice and Bob are signed in on one phone; Carol has her own. The key comes from a
 * trusted dealer, as in [ShareRefreshRitualJvmTest]; the refresh and the signing after
 * it are the real ones.
 */
class TwoProfilesInOneShareRefreshJvmTest {
    private val databases = mutableSetOf<GizaDatabase>()

    @AfterTest
    fun closeDatabases() = databases.forEach { it.close() }

    private val ceremonyId = "ceremony".padEnd(64, '0')

    private val keyPairs: List<KeyPair> = List(3) { KeyPair() }
    private val members: List<HexKey> = keyPairs.map { it.pubKey.toHexKey() }
    private val hostKeys: List<HexKey> = keyPairs.map { ChillDkgRitualManager.deriveHostPublicKey(it.privKey!!).value.toHex() }
    private val idOf: List<Int> = hostKeys.map { hostKeys.sorted().indexOf(it) }
    private val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(PrivateKey(ByteVector32("7e57ab1e".padEnd(64, '2'))), 3, 2)
    private val thresholdPublicKey: HexKey = keyMaterial.thresholdPublicKey.value.toHex()
    private val roomId: HexKey = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)

    private inner class Member(val index: Int, val db: GizaDatabase, val room: LocalChatRoom) {
        val keyPair: KeyPair get() = keyPairs[index]
        val publicKey: HexKey get() = members[index]
        val privateKey: ByteArray get() = keyPair.privKey!!
        val received = mutableSetOf<String>()
        override fun toString() = listOf("Alice", "Bob", "Carol")[index]
    }

    // ---- reads and acts, as a profile -------------------------------------------------------------------------

    private suspend fun Member.key(): DkgSession? =
        db.dkgSessionDao().getSessionById(ceremonyId, publicKey)

    private suspend fun Member.refresh(id: String): ShareRefreshSession? =
        db.shareRefreshDao().getSessionById(id, publicKey)

    private suspend fun Member.signing(id: String): FrostSigningSession? =
        db.frostSigningSessionDao().getSessionById(id, publicKey)

    private suspend fun Member.approveRefresh(id: String) =
        ShareRefreshManager.approve(db, room, id, publicKey, privateKey)

    private suspend fun Member.approveSigning(id: String) =
        FrostSigningManager.approve(db, room, id, publicKey)

    private fun hostKeyMessage(owner: HexKey, sender: Int) =
        DkgParticipantMessage(sessionId = ceremonyId, userPublicKey = owner, participantPublicKey = members[sender], kind = DkgRitualEvents.HOST_KEY, payload = hostKeys[sender])

    // ---- the phones -------------------------------------------------------------------------------------------

    private suspend fun phone(): GizaDatabase {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        databases += db
        members.forEach { member ->
            val nostrEventId = "e$member".take(64)
            db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = member, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = nostrEventId))
        }
        return db
    }

    /** [index] signed in on [db], holding the share the dealer gave it. */
    private suspend fun signIn(db: GizaDatabase, index: Int): Member {
        val chatRoom = db.chatRoomDao().findChatRoomById(roomId)?.chatRoom
            ?: ChatRoom(id = roomId, userPublicKey = members[index], subject = "Ekklesia", description = SharedKeyDerivation.describe("Admins."), mlsGroupState = "00")
                .also { db.chatRoomDao().upsert(it) }
        val id = idOf[index]
        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = roomId,
                coordinatorPublicKey = members.first(),
                userPublicKey = members[index],
                threshold = 2,
                participantCount = 3,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeys[index],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPublicKey,
                secretShare = keyMaterial.secretShares[id].value.toHex(),
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
            )
        )
        members.indices.forEach { db.dkgSessionDao().upsert(hostKeyMessage(members[index], it)) }
        return Member(index, db, LocalChatRoom(chatRoom = chatRoom))
    }

    // ---- the wire ---------------------------------------------------------------------------------------------

    private val ferried = (ShareRefreshEvents.ALL + FrostSigningEvents.ALL).toList()

    private suspend fun outbox(member: Member): List<MarmotInnerEvent> =
        member.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(chatRoomId = roomId, kinds = ferried)
            .filter { it.publicKey == member.publicKey }
            .sortedWith(compareBy({ it.createdAt }, { it.kind }))

    private suspend fun pump(between: List<Member>) {
        var moved = true
        while (moved) {
            moved = false
            for (from in between) for (to in between) {
                if (from === to) continue
                outbox(from).forEach { queued ->
                    if (queued.id in to.received) return@forEach
                    to.received += queued.id
                    moved = true
                    to.db.marmotInnerEventDao().upsert(queued)
                    val event = Event(queued.id, queued.publicKey, queued.createdAt.epochSeconds, queued.kind, queued.tags, queued.content, "")
                    if (ShareRefreshEvents.isShareRefreshKind(event.kind)) {
                        ShareRefreshManager.processRefreshPayload(to.db, to.room, event, to.publicKey, to.privateKey)
                    } else {
                        FrostSigningManager.processSigningPayload(to.db, to.room, event, to.publicKey)
                    }
                }
            }
        }
    }

    @Test
    fun `two profiles in one share refresh each deal, keep a share of their own, and sign with it`() = runBlocking<Unit> {
        val phone = phone()
        val alice = signIn(phone, 0)
        val bob = signIn(phone, 1)
        val carol = signIn(phone(), 2)
        val all = listOf(alice, bob, carol)
        assertSame(alice.db, bob.db)

        all.forEach { assertEquals(it.publicKey, assertNotNull(it.key(), "$it holds its key").userPublicKey) }

        val refresh = ShareRefreshManager.proposeRefresh(alice.db, alice.room, alice.publicKey, alice.privateKey, assertNotNull(alice.key()), emptyMap())
        pump(all)
        listOf(bob, carol).forEach { it.approveRefresh(refresh.id) }
        pump(all)

        val rows = all.associateWith { assertNotNull(it.refresh(refresh.id), "$it has the refresh") }
        rows.forEach { (member, row) ->
            assertEquals(ShareRefreshStage.COMPLETE, row.stage, "$member: ${row.failureReason}")
            assertEquals(member.publicKey, row.userPublicKey)
        }
        assertNotEquals(rows.getValue(alice).round1Random, rows.getValue(bob).round1Random, "each dealt from randomness of its own")
        all.forEach { member ->
            assertEquals(1, outbox(member).count { it.kind == ShareRefreshEvents.ROUND_1 }, "$member dealt once")
            assertEquals(1, outbox(member).count { it.kind == ShareRefreshEvents.ROUND_2 }, "$member confirmed once")
        }

        val active = all.associateWith { ShareGenerations.active(it.db, assertNotNull(it.key())) }
        active.forEach { (member, shares) ->
            assertEquals(1, shares.generation, "$member is on the new generation")
            val id = idOf[member.index]
            val share = assertNotNull(shares.secretShare, "$member holds a new share")
            assertNotEquals(keyMaterial.secretShares[id], share, "$member's share moved")
            assertEquals(shares.publicShares!![id], share.publicKey(), "$member holds the share at its own place")
        }
        val table = active.getValue(alice).publicShares!!
        val newShares = (0 until 3).map { id -> active.entries.first { idOf[it.key.index] == id }.value.secretShare!! }
        assertTrue(KeyMaterial(keyMaterial.thresholdPublicKey, newShares, table, 2).isValid(), "the new shares are of the same key")

        // And the two profiles on the phone sign together with them, as the room.
        val session = FrostSigningManager.proposeSigning(alice.db, alice.room, alice.publicKey, kind = 1, tags = arrayOf(), content = "After the rotation")
        pump(all)
        bob.approveSigning(session.id)
        pump(all)

        assertEquals(FrostSigningStage.COMPLETE, alice.signing(session.id)?.stage)
        val item = alice.db.frostSigningSessionDao().getItems(session.id, alice.publicKey).single()
        assertTrue(Nip01Crypto.verify(assertNotNull(item.signature).hexToByteArray(), item.eventId.hexToByteArray(), roomId.hexToByteArray()))
    }
}
