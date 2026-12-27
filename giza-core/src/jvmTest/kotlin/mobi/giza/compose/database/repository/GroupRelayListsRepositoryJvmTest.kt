package mobi.giza.compose.database.repository

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.GroupRelay
import mobi.giza.compose.nostr.GroupRelaySet
import mobi.giza.compose.nostr.GroupSignedEventFixture

/**
 * `ChatRepository.groupRelayLists` over the rows `FrostSigningManager.complete` files:
 * a row per set whatever the group has said, the newest signed list for each, and
 * nothing a forged row could put in the group's mouth.
 */
class GroupRelayListsRepositoryJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val repository = DatabaseChatRepository(db, CoroutineScope(Dispatchers.Unconfined))
    private val group = GroupSignedEventFixture()

    private val one = RelayUrlNormalizer.normalize("wss://relay.one.example")
    private val two = RelayUrlNormalizer.normalize("wss://relay.two.example")

    private var closed = false

    @AfterTest
    fun closeDb() {
        if (!closed) db.close()
    }

    /**
     * The room the rows hang off, and the two it hangs off in turn: `ChatRoom.userPublicKey`
     * is a foreign key onto `Profile`, which is one onto `NostrEvent` (`GroupSignedEventDaoJvmTest`).
     */
    private suspend fun room() {
        val member = "a".repeat(64)
        db.nostrEventDao().upsert(NostrEvent(id = "c".repeat(64), pubKey = member, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = member, userName = "member", nostrEventId = "c".repeat(64)))
        db.chatRoomDao().upsert(
            ChatRoom(id = group.chatRoomId, userPublicKey = member, subject = "Ekklesia", description = null, mlsGroupState = null)
        )
    }

    @Test
    fun `a group that has signed nothing reads four unsigned sets`() = runTest {
        val lists = repository.groupRelayLists(group.chatRoomId)

        assertEquals(GroupRelaySet.entries.toList(), lists.map { it.set })
        assertTrue(lists.none { it.isAgreed })
    }

    @Test
    fun `the newest list the group signed for each set is the one read`() = runTest {
        room()
        val dao = db.groupSignedEventDao()
        dao.upsert(group.signed(GroupRelaySet.General.template(listOf(GroupRelay(one)), createdAt = 1_700_000_000)))
        dao.upsert(group.signed(GroupRelaySet.General.template(listOf(GroupRelay(two)), createdAt = 1_700_000_900)))
        dao.upsert(group.signed(GroupRelaySet.Blocked.template(listOf(GroupRelay(one)), createdAt = 1_700_000_100)))

        val lists = repository.groupRelayLists(group.chatRoomId).associateBy { it.set }

        assertEquals(listOf(two), lists.getValue(GroupRelaySet.General).relays.map { it.url })
        assertEquals(listOf(one), lists.getValue(GroupRelaySet.Blocked).relays.map { it.url })
        assertFalse(lists.getValue(GroupRelaySet.Search).isAgreed)
    }

    @Test
    fun `a row the room's key did not sign is not the group's list`() = runTest {
        val forged = group.signed(GroupRelaySet.General.template(listOf(GroupRelay(one)), createdAt = 1_700_000_000))
            .copy(signature = "f".repeat(128))
        room()
        db.groupSignedEventDao().upsert(forged)

        assertFalse(repository.groupRelayLists(group.chatRoomId).first { it.set == GroupRelaySet.General }.isAgreed)
    }

    @Test
    fun `a read that fails says so, rather than reading as four lists never agreed`() = runTest {
        // Never-agreed would lose the Blocked list, and broadcast would seed relays
        // the group refused. A caller that routes by these has to know it cannot.
        db.close()
        closed = true

        assertFailsWith<Throwable> { repository.groupRelayLists(group.chatRoomId) }
    }
}
