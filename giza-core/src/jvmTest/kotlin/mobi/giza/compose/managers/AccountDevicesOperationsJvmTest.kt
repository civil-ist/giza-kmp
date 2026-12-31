package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.mls.messages.MlsKeyPackage
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.exceptions.NotGroupAdminException
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays

/**
 * Two installs signed in to one account, A and B, in a room a third account administers:
 * B removes A with one same-account commit, which needs no admin
 * (app-components/account-devices-v1.md). Also the operation's refusals and the leaf limit.
 *
 * No device group links A and B: the operation carries the user's decision, which is all the
 * component's sender rules ask of a same-account Remove.
 */
@OptIn(ExperimentalEncodingApi::class)
class AccountDevicesOperationsJvmTest {
    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private val admin = MarmotStandIn()

    private inner class Device {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val chat = DatabaseChatRepository(db, scope)
        val nostr = DatabaseNostrRepository(db, scope)
        val marmot = DatabaseMarmotRepository(db, scope, keyPackageClientName = TestHost.keyPackageClientName)

        /** Publishes this install's KeyPackage, as its notary would, and returns it signed. */
        suspend fun publishKeyPackage(): Pair<KeyPackageEvent, MlsKeyPackage> {
            MarmotStandIn.seedProfile(db, userHex, "User")
            MarmotStandIn.seedProfile(db, admin.hex, "Admin")
            marmot.publishMarmotKeyPackageBundle(user, setOf(MarmotProfile.CURRENT))
            val unsigned = db.unsignedNostrEventDao().getAllUnprocessedUnsignedNostrEvents()
                .single { it.kind == KeyPackageEvent.KIND && it.pubKey == userHex }
            val event = NostrSignerSync(user).signNormal<KeyPackageEvent>(
                createdAt = unsigned.createdAt.epochSeconds, kind = unsigned.kind, tags = unsigned.tags, content = unsigned.content,
            )
            return event to KeyPackageUtils.decodeKeyPackage(Base64.decode(event.content))
        }

        /** The admin's Welcome, sealed and wrapped to this account, through the sync funnel. */
        suspend fun receiveWelcome(welcomeBytes: ByteArray, keyPackageEventId: String, routingId: String) {
            val template = WelcomeEvent.build(
                welcomeBase64 = Base64.encode(welcomeBytes),
                keyPackageEventId = keyPackageEventId,
                relays = Relays.DefaultDMRelayList,
                nostrGroupId = routingId,
            )
            val sync = NostrSignerSync(admin.keyPair)
            val rumor = RumorAssembler.assembleRumor<WelcomeEvent>(pubKey = admin.hex, ev = template)
            val seal = sync.signNormal<SealEvent>(
                createdAt = rumor.createdAt, kind = SealEvent.KIND, tags = emptyArray(),
                content = sync.nip44Encrypt(rumor.toJson(), userHex),
            )
            MarmotStandIn.storeInApp(db, user, GiftWrapEvent.create(event = seal, recipientPubKey = userHex, createdAt = rumor.createdAt))
        }

        suspend fun room(routingId: String) =
            assertNotNull(db.chatRoomDao().findChatRoomById(db.marmotRoutingDao().chatRoomIdFor(routingId)))

        /** The commit this device made and holds unsent, acknowledged by a relay as the app's broadcaster would. */
        suspend fun publishPendingCommit(): GroupEvent {
            val pending = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByStatus(BroadcastStatus.PENDING)
            val commitId = pending.map { it.nostrEventId }.distinct()
                .single { db.marmotCommitResultDao().getMarmotCommitRequestById(it) != null }
            pending.filter { it.nostrEventId == commitId }.forEach { nostr.broadcastProcessed(it, BroadcastStatus.PUBLISHED) }
            val e = assertNotNull(db.nostrEventDao().getNostrEventById(commitId)).toEvent()
            return GroupEvent(e.id, e.pubKey, e.createdAt, e.tags, e.content, e.sig)
        }

        fun close() {
            runBlocking { db.marmotEngine.awaitDrained() }
            scope.cancel()
            db.close()
        }
    }

    private val a = Device()
    private val b = Device()

    @AfterTest
    fun tearDown() {
        a.close()
        b.close()
    }

    /** The admin founds a group with both installs in one Add, requiring 0x800d when [requireAccountDevices]. */
    private suspend fun foundWithBothDevices(requireAccountDevices: Boolean = true): String {
        val (eventA, kpA) = a.publishKeyPackage()
        val (eventB, kpB) = b.publishKeyPackage()
        val routingId = admin.createGroup("Devices", "Two installs of one account.")
        val commit = admin.commitLocally(routingId) {
            val staged = admin.manager.stageFoundingAdd(
                nostrGroupId = routingId,
                keyPackagesBytes = listOf(kpA.toTlsBytes(), kpB.toTlsBytes()),
                requireAccountDevices = requireAccountDevices,
            )
            admin.manager.installState(routingId, staged.pendingState)
            staged.result
        }
        val welcome = assertNotNull(commit.welcomeBytes)
        a.receiveWelcome(welcome, eventA.id, routingId)
        b.receiveWelcome(welcome, eventB.id, routingId)
        return routingId
    }

    @Test
    fun aSiblingRemovesAnotherDeviceOfItsAccountWithoutAnAdmin() = runBlocking<Unit> {
        val routingId = foundWithBothDevices()
        val roomB = b.room(routingId)
        val leaves = b.chat.ownAccountLeaves(roomB)
        assertEquals(2, leaves.size)
        val leafA = leaves.single { !it.isThisDevice }

        b.chat.removeOwnAccountDevices(roomB, listOf(leafA.leafIndex))
        val commit = b.publishPendingCommit()

        // The admin's engine applies it although B is no admin: it is a same-account commit.
        admin.inbound.processGroupEvent(commit)
        val adminGroup = assertNotNull(admin.manager.getGroup(routingId))
        assertEquals(2, adminGroup.members().size)
        assertEquals(1, adminGroup.members().count { AccountDevicesV1.accountOf(it.second) == userHex })

        // A learns it was removed, and that its account was not.
        MarmotStandIn.storeInApp(a.db, user, commit)
        val roomA = assertNotNull(a.db.chatRoomDao().getChatRoomByIdIncludingDeleted(roomB.chatRoom.id))
        assertNotNull(roomA.leftGroupAt)
        val captions = a.db.chatMessageDao().getChatMessagesByChatRoomId(roomB.chatRoom.id).map { it.chatMessage }
            .filter { it.messageType == ChatMessage.TYPE_MEMBER_LEFT }.map { it.content }
        assertEquals(listOf("This device was removed from the group"), captions)

        assertEquals(1, b.chat.ownAccountLeaves(b.room(routingId)).size)
    }

    @Test
    fun removingOwnDevicesRefusesWhatIsNotAnotherDeviceOfThisAccount() = runBlocking<Unit> {
        val routingId = foundWithBothDevices()
        val roomB = b.room(routingId)
        val own = b.chat.ownAccountLeaves(roomB).single { it.isThisDevice }
        val adminLeaf = assertNotNull(b.db.marmotEngine.groupFor(routingId)).members()
            .single { AccountDevicesV1.accountOf(it.second) == admin.hex }.first

        assertFailsWith<IllegalArgumentException> { b.chat.removeOwnAccountDevices(roomB, emptyList()) }
        assertFailsWith<IllegalArgumentException> { b.chat.removeOwnAccountDevices(roomB, listOf(own.leafIndex)) }
        assertFailsWith<IllegalArgumentException> { b.chat.removeOwnAccountDevices(roomB, listOf(adminLeaf)) }
        assertTrue(b.db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByStatus(BroadcastStatus.PENDING).none {
            b.db.marmotCommitResultDao().getMarmotCommitRequestById(it.nostrEventId) != null
        })
    }

    @Test
    fun withoutAccountDevicesOnlyAnAdminCanRemoveOneOfAnAccountsDevices() = runBlocking<Unit> {
        val routingId = foundWithBothDevices(requireAccountDevices = false)
        val roomB = b.room(routingId)
        val leafA = b.chat.ownAccountLeaves(roomB).single { !it.isThisDevice }
        assertFailsWith<IllegalStateException> { b.chat.removeOwnAccountDevices(roomB, listOf(leafA.leafIndex)) }
    }

    @Test
    fun activationAskedOfANonAdminIsATypedRefusal() = runBlocking<Unit> {
        val routingId = foundWithBothDevices(requireAccountDevices = false)
        assertFailsWith<NotGroupAdminException> { b.chat.activateAccountDevices(b.room(routingId)) }
    }

    @Test
    fun theLeafLimitIsCountedOverTheGroupAndTheAddedPackages() = runBlocking<Unit> {
        val signer = NostrSignerInternal(user)
        val packages = (1..AccountDevicesV1.MAX_LEAVES_PER_ACCOUNT + 1).map { CurrentProfileGroupFactory.createKeyPackage(signer).keyPackage }
        val routingId = admin.createGroup("Many devices", "")
        val group = assertNotNull(admin.manager.getGroup(routingId))

        assertNull(MarmotGroupFactory.accountOverDeviceLimit(group, packages.dropLast(1)))
        assertEquals(userHex to 21, MarmotGroupFactory.accountOverDeviceLimit(group, packages))
    }
}
