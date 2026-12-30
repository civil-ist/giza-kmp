package mobi.giza.compose.database.repository

import androidx.room3.Room
import com.vitorpamplona.crypto.curve25519.Ed25519
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip01Groups.MarmotGroupData
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.closeAfterJoining
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.Relays
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What counts as a conversation between two keys.
 *
 * The rule `ChatRoomMessagingViewModel.initiateNewChat` applied inline since it was
 * written -- the two of us and nobody else, or yourself alone -- now has a name and a
 * test, because the profile preview reads it too and the two must agree.
 */
class FindDirectMessageRoomJvmTest {

    private val db: GizaDatabase = getRoomDatabase(
        Room.inMemoryDatabaseBuilder<GizaDatabase>()
    )
    private val scope = CoroutineScope(Job())
    private val repository = DatabaseChatRepository(db, scope)

    private val me = "a".repeat(64)
    private val alice = "b".repeat(64)
    private val bob = "c".repeat(64)

    @AfterTest
    fun closeDb() {
        runBlocking { db.closeAfterJoining(scope) }
    }

    @Test
    fun `a room with exactly the two of us is the conversation`() = runBlocking {
        seedPeople(me, alice, bob)
        seedRoom("group", me, alice, bob)
        seedRoom("dm", me, alice)

        assertEquals("dm", repository.findDirectMessageRoom(me, alice)?.chatRoom?.id)
    }

    /** A group of two is not told apart from a direct message; a group of three is not one. */
    @Test
    fun `a room with a third member is not`() = runBlocking {
        seedPeople(me, alice, bob)
        seedRoom("group", me, alice, bob)

        assertNull(repository.findDirectMessageRoom(me, alice))
    }

    /** The peer in a room I am not in is not a conversation with me. */
    @Test
    fun `a room the peer has with somebody else is not`() = runBlocking {
        seedPeople(me, alice, bob)
        seedRoom("theirs", alice, bob)

        assertNull(repository.findDirectMessageRoom(me, alice))
    }

    @Test
    fun `a room with myself alone is the conversation with myself`() = runBlocking {
        seedPeople(me, alice)
        seedRoom("notes", me)
        seedRoom("dm", me, alice)

        assertEquals("notes", repository.findDirectMessageRoom(me, me)?.chatRoom?.id)
        assertEquals("dm", repository.findDirectMessageRoom(me, alice)?.chatRoom?.id)
    }

    @Test
    fun `nobody in any room is nothing`() = runBlocking {
        seedPeople(me, alice)

        assertNull(repository.findDirectMessageRoom(me, alice))
    }

    @Test
    fun `a named 2-person NIP-17 ceremony room is not mistaken for a direct message`() = runBlocking {
        seedPeople(me, alice)
        seedRoom("ceremony", me, alice, subject = "Civilist")

        assertNull(repository.findDirectMessageRoom(me, alice))

        seedRoom("dm", me, alice)
        assertEquals("dm", repository.findDirectMessageRoom(me, alice)?.chatRoom?.id)
    }

    @Test
    fun `a 2-person keyed governed group is not mistaken for a direct message`() = runBlocking {
        seedPeople(me, alice)
        seedKeyedRoom("01".repeat(32), me, alice)

        assertNull(repository.findDirectMessageRoom(me, alice))

        seedRoom("dm", me, alice)
        assertEquals("dm", repository.findDirectMessageRoom(me, alice)?.chatRoom?.id)
    }

    @Test
    fun `reusing a 2-person legacy NIP-17 DM to create a named group prevents it from matching as a DM`() = runBlocking {
        seedPeople(me, alice)
        val dmRoom = db.nostrNip17Dao().createNip17ChatRoom(me, listOf(alice), subject = null)!!
        assertEquals(dmRoom.chatRoom.id, repository.findDirectMessageRoom(me, alice)?.chatRoom?.id)

        db.nostrNip17Dao().createNip17ChatRoom(me, listOf(alice), subject = "Civilist")
        assertNull(repository.findDirectMessageRoom(me, alice))
    }

    @Test
    fun `an unnamed 2-person NIP-17 room hosting a DKG ceremony is not mistaken for a DM`() = runBlocking {
        seedPeople(me, alice)
        val ceremonyRoom = db.nostrNip17Dao().createNip17ChatRoom(me, listOf(alice), subject = null)!!
        db.dkgSessionDao().upsert(
            DkgSession(
                id = "dkg-1",
                chatRoomId = ceremonyRoom.chatRoom.id,
                coordinatorPublicKey = me,
                userPublicKey = me,
                threshold = 2,
                participantCount = 2,
                subject = null,
                hostPublicKey = "02" + "11".repeat(32),
                round1Random = "22".repeat(32),
                round2AuxRandom = "33".repeat(32),
                stage = DkgRitualStage.COMPLETE,
            )
        )

        assertNull(repository.findDirectMessageRoom(me, alice))
    }

    @Test
    fun `unreadable MLS state fails closed and does not hide a valid NIP-17 DM`() = runBlocking {
        seedPeople(me, alice)
        val badRoomId = "02".repeat(32)
        db.chatRoomDao().upsert(
            ChatRoom(
                id = badRoomId,
                userPublicKey = me,
                subject = null,
                description = null,
                mlsGroupState = "deadbeef",
            )
        )
        db.participantDao().upsert(
            listOf(me, alice).map { Participant(participantPublicKey = it, chatRoomId = badRoomId, relayHint = null) }
        )
        assertNull(repository.findDirectMessageRoom(me, alice))

        seedRoom("nip17-dm", me, alice)
        assertEquals("nip17-dm", repository.findDirectMessageRoom(me, alice)?.chatRoom?.id)
    }

    // --- fixtures -----------------------------------------------------------------------

    /** A participant row needs a profile, and a profile needs the event it was read off. */
    private suspend fun seedPeople(vararg publicKeys: HexKey) {
        publicKeys.forEach { publicKey ->
            val nostrEventId = publicKey.take(8).repeat(8)
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = nostrEventId,
                    pubKey = publicKey,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                )
            )
            db.profileDao().upsert(Profile(publicKey = publicKey, userName = publicKey.take(4), nostrEventId = nostrEventId))
        }
    }

    private suspend fun seedRoom(id: String, vararg members: HexKey, subject: String? = null) {
        db.chatRoomDao().upsert(
            ChatRoom(
                id = id,
                userPublicKey = me,
                subject = subject,
                description = null,
                mlsGroupState = null,
            )
        )
        db.participantDao().upsert(
            members.map { publicKey ->
                Participant(
                    participantPublicKey = publicKey,
                    chatRoomId = id,
                    relayHint = null,
                )
            }
        )
    }

    private suspend fun seedKeyedRoom(id: String, vararg members: HexKey) {
        val description = SharedKeyDerivation.describe("Governed 2-of-2")
        val metadata = MarmotGroupData(
            nostrGroupId = id,
            name = "Civilist",
            description = description,
            adminPubkeys = members.toList(),
            relays = Relays.DefaultDMRelayList.map { it.url },
        )
        val mlsGroup = MlsGroup.create(
            KeyPair().pubKey,
            Ed25519.generateKeyPair().privateKey,
            listOf(metadata.toExtension()),
            policy = MarmotGroupPolicy,
        )
        db.chatRoomDao().upsert(
            ChatRoom(
                id = id,
                userPublicKey = me,
                subject = null,
                description = description,
                mlsGroupState = mlsGroup.saveState().encodeTls().toHex(),
            )
        )
        db.participantDao().upsert(
            members.map { publicKey ->
                Participant(
                    participantPublicKey = publicKey,
                    chatRoomId = id,
                    relayHint = null,
                )
            }
        )
    }
}
