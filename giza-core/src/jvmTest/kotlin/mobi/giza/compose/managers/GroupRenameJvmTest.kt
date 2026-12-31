package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.exceptions.MarmotCommitPendingException
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays

/**
 * Renaming a group: one commit of the group profile (`0x8001`) through the publish gate, which
 * every member applies and every Giza device follows onto its room. MDK's `update_group_data`
 * and `update_group_profile` are the same change (docs/tools/marmot-vectors/README.md).
 *
 * The app administers a room with a stand-in in it, and then is a member of the stand-in's room;
 * the relay's OK is played by hand, as in AdminChangesJvmTest.
 */
class GroupRenameJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val scope = CoroutineScope(Dispatchers.Default)
    private val chatRepository = DatabaseChatRepository(db, scope)
    private val nostrRepository = DatabaseNostrRepository(db, scope)
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

    @AfterTest
    fun closeDb() = db.close()

    private val keyPair = KeyPair()
    private val user = keyPair.pubKey.toHexKey()
    private val roomId = KeyPair().pubKey.toHexKey()
    private val dana = MarmotStandIn()
    private lateinit var routingId: String

    private suspend fun room(id: String = roomId) = db.chatRoomDao().findChatRoomById(id)!!
    private suspend fun appProfile() = db.marmotEngine.groupManager.getGroup(routingId)!!.currentGroupState().profile!!
    private suspend fun danasProfile() = dana.manager.getGroup(routingId)!!.currentGroupState().profile!!
    private suspend fun renameLines(id: String = roomId) =
        db.chatMessageDao().getChatMessagesByChatRoomId(id).map { it.chatMessage }.filter { it.messageType == ChatMessage.TYPE_GROUP_RENAMED }

    /** The app's room, minted as the app mints one, with Dana in it; the app is its only admin. */
    private suspend fun appsRoomWithDana() {
        MarmotStandIn.seedProfile(db, user, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        val created = MarmotGroupFactory.create(
            creator = keyPair, roomId = roomId, name = "room", description = "Where we meet",
            adminPublicKeys = listOf(user), relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
        )
        routingId = created.routingId
        assertNotNull(
            chatRepository.getOrCreateChatRoom(
                chatRoomId = roomId, activeUserPublicKey = user, relayHint = null, defaultSubject = "room",
                description = "Where we meet", mlsGroupState = created.group.saveState().encodeTls().toHex(),
            )
        )
        chatRepository.recordMarmotRouting(chatRoomId = roomId, routingId = routingId)
        chatRepository.reconcileAdmins(roomId)

        dana.makeBundle()
        chatRepository.inviteMember(
            room(), dana.hex,
            MarmotKeyPackage(
                id = dana.hex + "0", publicKey = dana.hex,
                tlsEncodedMarmotKeyPackage = dana.bundle.keyPackage.toTlsBytes(), profile = MarmotProfile.CURRENT.wireName,
            ),
        )
        val welcome = db.giftWrapPayloadDao().getAllGiftWrapUnsigned().single { it.kind == WelcomeEvent.KIND }
        val welcomeEvent = WelcomeEvent(id = welcome.id, pubKey = user, createdAt = welcome.createdAt.epochSeconds, tags = welcome.tags, content = welcome.content, sig = "")
        dana.manager.processWelcome(Base64.decode(welcomeEvent.welcomeBase64()), dana.bundle)
        dana.inbound.trackGroup(routingId)
    }

    /** The relay's OK on the commit the app has waiting, which Dana then applies. */
    private suspend fun okTheLatestCommit() {
        val event = db.nostrEventDao().getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 50)
            .filter { it.kind == GroupEvent.KIND }
            .filter { db.marmotCommitResultDao().getMarmotCommitRequestById(it.id) != null }
            .first { db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(it.id)?.status == "pending" }
        val request = db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(event.id)!!
        nostrRepository.broadcastProcessed(request, "published")
        dana.inbound.processGroupEvent(event.toGroupEvent(user)!!)
    }

    @Test
    fun `an admin renames the group, every member converges, and the room id line survives`() = runBlocking {
        appsRoomWithDana()
        val epoch = db.marmotEngine.groupManager.getGroup(routingId)!!.epoch

        chatRepository.renameGroup(room(), name = "Ekklesia", description = "Where we decide")
        assertEquals("room", appProfile().name, "applied before any relay accepted it")
        assertFailsWith<MarmotCommitPendingException>("a second change got past the publish gate") {
            chatRepository.renameGroup(room(), name = "Agora", description = null)
        }
        okTheLatestCommit()

        assertEquals(epoch + 1, db.marmotEngine.groupManager.getGroup(routingId)!!.epoch)
        for (profile in listOf(appProfile(), danasProfile())) {
            assertEquals("Ekklesia", profile.name)
            assertEquals("Where we decide", MarmotGroupProfileEdit.publicPart(profile.description))
            assertEquals(roomId, MarmotRoomIdentity.parse(profile.description), "the rename dropped the room id a joiner keys on")
        }
        assertEquals("Ekklesia", room().chatRoom.subject, "the room kept the old name")
        assertEquals(listOf("The group is now called {Ekklesia}"), renameLines().map { it.content })
    }

    @Test
    fun `a name alone keeps the description, and a description alone keeps the name`() = runBlocking {
        appsRoomWithDana()

        chatRepository.renameGroup(room(), name = "Ekklesia", description = null)
        okTheLatestCommit()
        assertEquals("Where we meet", MarmotGroupProfileEdit.publicPart(danasProfile().description))

        chatRepository.renameGroup(room(), name = null, description = "Where we decide")
        okTheLatestCommit()
        assertEquals("Ekklesia", danasProfile().name)
        assertEquals("Where we decide", MarmotGroupProfileEdit.publicPart(danasProfile().description))
        assertEquals(roomId, MarmotRoomIdentity.parse(danasProfile().description))
        assertEquals(listOf("The group is now called {Ekklesia}", "The group's description changed"), renameLines().map { it.content }.sorted())
    }

    @Test
    fun `a rename to what the group already says commits nothing`() = runBlocking {
        appsRoomWithDana()

        chatRepository.renameGroup(room(), name = "room", description = "Where we meet")

        assertTrue(db.marmotPublishObligationDao().getAll().isEmpty(), "a no-op rename raised an obligation")
    }

    @Test
    fun `a member renamed by an admin elsewhere follows, and cannot rename it themselves`() = runBlocking {
        MarmotStandIn.seedProfile(db, user, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        routingId = dana.createGroup("Dana's")
        val danasRoom = dana.inviteApp(db, marmotRepository, keyPair, routingId)

        val refusal = assertFailsWith<IllegalStateException> { chatRepository.renameGroup(room(danasRoom), name = "Mine", description = null) }
        assertEquals("Only an admin can rename this group", refusal.message)
        assertTrue(db.marmotPublishObligationDao().getAll().isEmpty(), "a refused rename still raised an obligation")

        val commit = dana.commitLocally(routingId) {
            val staged = dana.manager.stageAppDataUpdate(routingId, GroupProfileV1.COMPONENT_ID, GroupProfileV1("Agora", "").encode())
            dana.manager.installState(routingId, staged.pendingState)
            staged.result
        }
        MarmotStandIn.storeInApp(db, keyPair, dana.outbound.buildCommitEvent(routingId, commit.framedCommitBytes, commit.preCommitExporterSecret).signedEvent)

        assertEquals("Agora", appProfile().name)
        assertEquals("Agora", room(danasRoom).chatRoom.subject)
        assertEquals(listOf("The group is now called {Agora}"), renameLines(danasRoom).map { it.content })
    }

    @Test
    fun `an edit keeps every addressing line and refuses what does not fit`() {
        val room = "ab".repeat(32)
        val keyed = "A room with a key\n\nShared key path: m/9420/0/0\n\nRoom id: $room"
        val edited = MarmotGroupProfileEdit.edit(GroupProfileV1("old", keyed), name = "new", publicDescription = "Ours now")

        assertEquals("Ours now\n\nShared key path: m/9420/0/0\n\nRoom id: $room", edited.description)
        assertEquals("Ours now", MarmotGroupProfileEdit.publicPart(edited.description))
        assertEquals("Room id: $room", MarmotGroupProfileEdit.edit(GroupProfileV1("old", keyed.substringAfterLast("\n\n")), null, "").description)
        assertEquals("old", MarmotGroupProfileEdit.edit(GroupProfileV1("old", ""), null, "x").name)
        assertFailsWith<IllegalArgumentException> { MarmotGroupProfileEdit.edit(null, "n".repeat(GroupProfileV1.NAME_MAX_BYTES + 1), null) }
        assertFailsWith<IllegalArgumentException> {
            MarmotGroupProfileEdit.edit(GroupProfileV1("old", "Room id: $room"), null, "d".repeat(GroupProfileV1.DESCRIPTION_MAX_BYTES))
        }
    }
}
