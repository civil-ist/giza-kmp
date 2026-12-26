package mobi.giza.compose.database.dao

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip01Groups.MarmotGroupData
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.MarmotStandIn
import mobi.giza.compose.nostr.Relays
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A legacy room's backlog read while this device is sending into the same room. Ported from Curare's
 * F3 (curated-kmp 265b2f9f, docs/frost-round-robin-porting.md there).
 *
 * Curare's desktop round-robin run lost nineteen of one member's messages on the coordinator. A relay
 * hands a backlog back newest first, so every older message is read from a skipped key, which only
 * `MlsGroupCache`'s live group holds (docs/mls-skipped-keys.md). The coordinator was publishing as it
 * read, and each send encrypted with a group rebuilt from the row and wrote the state back; the cache
 * took that for another writer and rebuilt too, and the skipped keys went with it.
 *
 * Real MLS on both sides: Alice is the app over a database, Bob a bare group that joined from her
 * Welcome. Current-profile rooms send through marmot-kmp's engine and are not this path.
 */
class MarmotSendDuringCatchUpJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() {
        db.nostrDao().insideLegacyGroupLockForTest = null
        db.nostrDao().beforeLegacyWriterForTest = null
        db.close()
    }

    private val alice = KeyPair()
    private val aliceHex = alice.pubKey.toHexKey()
    private val bobKeys = KeyPair()
    private val bobHex = bobKeys.pubKey.toHexKey()

    /** `MlsGroupCache` is process-wide and keyed by room, so each test has a room of its own. */
    private val roomId = Random.nextBytes(32).toHex()

    private val repository = DatabaseMarmotRepository(
        db,
        CoroutineScope(Dispatchers.Default),
        keyPackageClientName = TestHost.keyPackageClientName,
    )

    private lateinit var bob: MlsGroup

    /** Alice's room, holding the legacy group she made and added Bob to. */
    private suspend fun seedRoom(): LocalChatRoom {
        MarmotStandIn.seedProfile(db, aliceHex, "alice")
        MarmotStandIn.seedProfile(db, bobHex, "bob")

        val aliceGroup = MlsGroup.create(
            identity = aliceHex.hexToByteArray(),
            initialExtensions = listOf(
                MarmotGroupData.bootstrap(
                    nostrGroupId = roomId,
                    creatorPubKey = aliceHex,
                    outboxRelays = Relays.DefaultDMRelayList.map { it.url },
                ).toExtension()
            ),
            policy = MarmotGroupPolicy,
        )
        val bundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(bobKeys))
        val commit = aliceGroup.addMember(bundle.keyPackage.toTlsBytes())
        bob = MlsGroup.processWelcome(commit.welcomeBytes!!, bundle, MarmotGroupPolicy)

        val chatRoom = ChatRoom(
            id = roomId,
            userPublicKey = aliceHex,
            subject = "admins",
            description = null,
            mlsGroupState = aliceGroup.saveState().encodeTls().toHex(),
        )
        db.chatRoomDao().upsert(chatRoom)
        return LocalChatRoom(chatRoom = chatRoom)
    }

    /** A chat line from Bob, built the way the legacy send path builds one. */
    private fun bobSays(text: String): GroupEvent {
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = bobHex,
            ev = EventTemplate(createdAt = TimeUtils.now(), content = text, tags = emptyArray(), kind = ChatEvent.KIND),
        )
        val cipherText = bob.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload())
        val template = GroupEvent.build(
            encryptedContentBase64 = GroupEventEncryption.encrypt(cipherText, bob.exporterSecret()),
            nostrGroupId = roomId,
            createdAt = TimeUtils.now(),
        )
        return NostrSignerSync(KeyPair()).sign(template)
    }

    private suspend fun aliceReceives(event: GroupEvent) = MarmotStandIn.storeInApp(db, alice, event)

    private var sent = 0

    private suspend fun queue(): MarmotInnerEvent {
        val row = MarmotInnerEvent(
            id = Random.nextBytes(32).toHex(),
            publicKey = aliceHex,
            chatRoomId = roomId,
            kind = ChatEvent.KIND,
            tags = emptyArray(),
            content = "alice ${sent++}",
            createdAt = Instant.fromEpochSeconds(TimeUtils.now()),
        )
        db.marmotInnerEventDao().upsert(row)
        return row
    }

    /** Alice publishes into the room as the notary does, on each nonce the coordinator reads. */
    private suspend fun aliceSends() = repository.encryptAndSendMarmotInnerEvent(queue(), NostrSignerSync(alice))

    /** The same send, handed a room read before any of this happened. */
    private suspend fun aliceSendsFrom(staleRoom: LocalChatRoom): GroupEvent =
        db.marmotOutboundDao().encryptAndSendMarmotInnerEvent(
            localChatRoom = staleRoom,
            mlsGroup = staleRoom.chatRoom.toMlsGroup()!!,
            marmotInnerEvent = queue(),
            senderPublicKey = aliceHex,
        )

    private suspend fun bobsLinesAliceRead(): List<String> =
        db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            .map { it.chatMessage.content }
            .filter { it.startsWith("bob ") }
            .sorted()

    @Test
    fun `a backlog read newest first survives sends made while reading it`() = runBlocking {
        seedRoom()
        val backlog = (0 until 6).map { bobSays("bob $it") }

        backlog.reversed().forEach { event ->
            aliceReceives(event)
            aliceSends()
        }

        assertEquals((0 until 6).map { "bob $it" }, bobsLinesAliceRead())
    }

    /**
     * The sends use the ratchet they should, whatever room they are handed: the state is read inside
     * the send's own transaction, so a room the caller read earlier -- here, before any of the
     * backlog -- cannot wind the ratchet back. Before, each encrypted at generation 0 and Bob could
     * read only the first.
     */
    @Test
    fun `the sends made while reading are each readable by the other side`() = runBlocking {
        val room = seedRoom()
        val backlog = (0 until 4).map { bobSays("bob $it") }

        val aliceEvents = backlog.reversed().map { event ->
            aliceReceives(event)
            aliceSendsFrom(room)
        }

        val read = aliceEvents.map { event ->
            val decrypted = bob.decrypt(GroupEventEncryption.decrypt(event.encryptedContent(), bob.exporterSecret()))
            MarmotAppEvent.decodeOrNull(decrypted.content.decodeToString())!!.content
        }
        assertEquals((0 until 4).map { "alice $it" }, read)
    }

    /**
     * A reindex beside a send. The send's transaction holds the writer and then waits on the room's
     * cache lock; a reindex is not a transaction, and used to take that lock first and the writer at
     * its first write -- each held what the other was waiting for, and the writer stayed pinned until
     * the pool's timeout gave up on the reindex.
     *
     * The send starts from inside the reindex's lock, so it is asking for the writer while the reindex
     * holds the lock. The reindex now holds the writer there too, and the send waits its turn. In the
     * old order this test never returned.
     */
    @Test
    fun `a reindex beside a send finishes, and so does the send`() = runBlocking {
        val room = seedRoom()
        // Stored the way a sync stores it, but never read: what a reindex is for.
        val unread = bobSays("bob 0")
        db.nostrEventDao().upsert(
            NostrEvent(
                id = unread.id, pubKey = unread.pubKey, kind = unread.kind, tags = unread.tags,
                content = unread.content, sig = unread.sig, createdAt = Instant.fromEpochSeconds(unread.createdAt),
            )
        )
        val queued = queue()

        val sendScope = CoroutineScope(Dispatchers.Default)
        val send = CompletableDeferred<Deferred<GroupEvent>>()
        db.nostrDao().insideLegacyGroupLockForTest = { chatRoomId ->
            if (chatRoomId == roomId && !send.isCompleted) {
                send.complete(
                    sendScope.async(start = CoroutineStart.UNDISPATCHED) {
                        db.marmotOutboundDao().encryptAndSendMarmotInnerEvent(
                            localChatRoom = room,
                            mlsGroup = room.chatRoom.toMlsGroup()!!,
                            marmotInnerEvent = queued,
                            senderPublicKey = aliceHex,
                        )
                    }
                )
            }
        }

        // A bound, not a wait: in the old order the two never finish, and a hung suite says less
        // than a failed test.
        val (report, sent) = withTimeout(30.seconds) {
            db.nostrDao().reindexMarmotGroupEvents(roomId, alice) to send.await().await()
        }

        assertEquals(0, report.failed)
        assertEquals(listOf("bob 0"), bobsLinesAliceRead())
        val decrypted = bob.decrypt(GroupEventEncryption.decrypt(sent.encryptedContent(), bob.exporterSecret()))
        assertEquals("alice 0", assertNotNull(MarmotAppEvent.decodeOrNull(decrypted.content.decodeToString())).content)
    }

    /**
     * A send that lands between a reindex reading the room and the reindex taking the writer. The
     * reindex used to carry the room it read first -- state S0 -- into the cache, which found its own
     * S1 and took the mismatch for another writer: it rebuilt from S0 and saved that over S1, and the
     * next send encrypted at the generation the first already had. Bob reads one of the two.
     */
    @Test
    fun `a send between a reindex reading the room and writing it is not wound back`() = runBlocking {
        val room = seedRoom()
        val unread = bobSays("bob 0")
        db.nostrEventDao().upsert(
            NostrEvent(
                id = unread.id, pubKey = unread.pubKey, kind = unread.kind, tags = unread.tags,
                content = unread.content, sig = unread.sig, createdAt = Instant.fromEpochSeconds(unread.createdAt),
            )
        )

        val sendScope = CoroutineScope(Dispatchers.Default)
        var first: GroupEvent? = null
        db.nostrDao().beforeLegacyWriterForTest = { chatRoomId ->
            if (chatRoomId == roomId && first == null) {
                // The reindex has read the room and holds neither the writer nor the lock.
                first = sendScope.async { aliceSendsFrom(room) }.await()
            }
        }

        val report = withTimeout(30.seconds) { db.nostrDao().reindexMarmotGroupEvents(roomId, alice) }
        val second = aliceSendsFrom(room)

        assertEquals(0, report.failed)
        assertEquals(listOf("bob 0"), bobsLinesAliceRead())
        val read = listOf(assertNotNull(first), second).map { event ->
            val decrypted = bob.decrypt(GroupEventEncryption.decrypt(event.encryptedContent(), bob.exporterSecret()))
            assertNotNull(MarmotAppEvent.decodeOrNull(decrypted.content.decodeToString())).content
        }
        assertEquals(listOf("alice 0", "alice 1"), read)
    }
}
