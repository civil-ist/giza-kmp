package mobi.giza.compose.database.dao

import mobi.giza.compose.database.keyPackageSuite
import mobi.giza.compose.database.primarySuite
import androidx.room3.Room
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.managers.MarmotGroupCreation
import mobi.giza.compose.managers.MarmotStandIn
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.managers.Quorum

/**
 * A Welcome for a group this device already holds under another of its profiles
 * (docs/two-profiles-in-one-group.md, slice 0).
 *
 * `ChatRoom` is keyed by the group id, so the device has room for one member of a group. Such a
 * Welcome used to be ignored without a word, which looks exactly like "the other device never got
 * it": the invitee never joins and the inviter thinks the invite landed. It is refused out loud now,
 * in the room the device holds, until the membership row lets the second profile in.
 *
 * Two databases for real: the inviter's phone, and one device holding two profiles. The Welcomes are
 * the ones the inviter queued, wrapped as a relay carries them.
 */
class WelcomeForOtherProfileJvmTest {

    /** A profile's key and its key package, published on [db]. */
    private inner class Profile(val db: GizaDatabase) {
        val keyPair = KeyPair()
        val publicKey: HexKey = keyPair.pubKey.toHexKey()
        lateinit var keyPackage: MarmotKeyPackage

        suspend fun publish() {
            DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default), keyPackageClientName = TestHost.keyPackageClientName)
                .publishMarmotKeyPackageBundle(keyPair)
            val bundle = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(publicKey).primarySuite().single()
            keyPackage = MarmotKeyPackage(
                id = bundle.id,
                publicKey = publicKey,
                tlsEncodedMarmotKeyPackage = bundle.tlsEncodedMarmotKeyPackage,
                profile = MarmotProfile.CURRENT.wireName,
            )
        }

        override fun toString() = publicKey.take(8)
    }

    private val inviterDb = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val deviceDb = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    private val inviter = Profile(inviterDb)
    private val holder = Profile(deviceDb)
    private val invitee = Profile(deviceDb)

    private val roomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())

    @AfterTest
    fun close() {
        inviterDb.close()
        deviceDb.close()
    }

    /** The inviter makes a group with [members] in it, and queues each a Welcome. */
    private suspend fun group(vararg members: Profile) {
        (listOf(inviter) + members).forEach { it.publish() }
        listOf(inviterDb, deviceDb).forEach { db ->
            (listOf(inviter) + members).forEach { MarmotStandIn.seedProfile(db, it.publicKey) }
        }
        members.forEach { inviterDb.marmotKeyPackageDao().upsert(it.keyPackage) }

        val outcome = MarmotGroupCreation.create(
            database = inviterDb,
            chatRepository = DatabaseChatRepository(inviterDb, CoroutineScope(Dispatchers.Default)),
            groupId = roomId,
            name = "Ekklesia",
            purpose = "Admins of Ekklesia.",
            adminPublicKeys = (listOf(inviter) + members).map { it.publicKey }.toSet(),
            minimumAdmins = Quorum.MINIMUM_GROUP_SIZE,
            userPublicKey = inviter.publicKey,
            keyPair = inviter.keyPair,
            keyPackageLookupTimeout = 2_000L,
            profile = MarmotProfile.CURRENT,
        )
        val created = assertIs<MarmotGroupCreation.Outcome.Created>(outcome)
        assertTrue(created.notAdded.isEmpty(), "the inviter could not invite ${created.notAdded}")
    }

    /** Hands the device the Welcome the inviter queued for [to], opened as [to]. */
    private suspend fun welcome(to: Profile) {
        val payload = inviterDb.giftWrapPayloadDao().getAllGiftWrapUnsigned()
            .filter { it.kind == WelcomeEvent.KIND }
            .single { payload -> payload.tags.any { it.size > 1 && it[1] == to.keyPackage.id } }

        val rumor = RumorAssembler.assembleRumor<WelcomeEvent>(
            pubKey = inviter.publicKey,
            ev = EventTemplate(payload.createdAt.epochSeconds, payload.kind, payload.tags, payload.content),
        )
        val signer = NostrSignerSync(inviter.keyPair)
        val seal = signer.signNormal<SealEvent>(
            createdAt = rumor.createdAt, kind = SealEvent.KIND, tags = emptyArray(),
            content = signer.nip44Encrypt(rumor.toJson(), to.publicKey),
        )
        val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = to.publicKey, createdAt = rumor.createdAt)

        MarmotStandIn.storeInApp(deviceDb, to.keyPair, wrap)
    }

    private suspend fun refusals() = deviceDb.chatMessageDao().getChatMessagesByChatRoomId(roomId)
        .map { it.chatMessage }
        .filter { it.messageType == ChatMessage.TYPE_WELCOME_REFUSED_OTHER_PROFILE }

    @Test
    fun `a Welcome for a group another profile holds is refused, in the holder's room`() = runBlocking {
        group(holder, invitee)
        welcome(to = holder)
        val held = assertNotNull(deviceDb.chatRoomDao().findChatRoomById(roomId), "the holder joined")
        val state = deviceDb.chatRoomDao().getMlsGroupState(roomId)

        welcome(to = invitee)

        val after = assertNotNull(deviceDb.chatRoomDao().findChatRoomById(roomId))
        assertEquals(holder.publicKey, after.chatRoom.userPublicKey, "the room is still the holder's")
        assertEquals(state, deviceDb.chatRoomDao().getMlsGroupState(roomId), "the holder's MLS state is untouched")
        assertEquals(held.chatRoom.joinedGroupAt, after.chatRoom.joinedGroupAt)

        val refusal = refusals().single()
        assertEquals(holder.publicKey, refusal.senderPublicKey)
        listOf(inviter, invitee, holder).forEach { profile ->
            assertTrue(profile.publicKey.take(8) in refusal.content, "the line names $profile: ${refusal.content}")
        }
        assertTrue(ChatMessage.TYPE_WELCOME_REFUSED_OTHER_PROFILE in ChatMessage.MEMBERSHIP_TYPES, "a notice, not a bubble")
        assertEquals(
            1,
            deviceDb.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(invitee.publicKey).primarySuite().size,
            "the invitee's key package is left for an invite it can take"
        )
    }

    @Test
    fun `the same profile welcomed twice writes nothing`() = runBlocking {
        group(holder, invitee)
        welcome(to = holder)

        welcome(to = holder)

        assertTrue(refusals().isEmpty())
        assertEquals(holder.publicKey, deviceDb.chatRoomDao().findChatRoomById(roomId)?.chatRoom?.userPublicKey)
    }

    /**
     * A room the holder deleted is still the holder's row, and the upsert would take it over, history
     * and all. Refused the same way.
     */
    @Test
    fun `a Welcome for a group another profile deleted is refused too`() = runBlocking {
        group(holder, invitee)
        welcome(to = holder)
        val room = assertNotNull(deviceDb.chatRoomDao().getChatRoomByIdIncludingDeleted(roomId))
        deviceDb.chatRoomDao().upsert(room.copy(deletedAt = kotlin.time.Clock.System.now()))

        welcome(to = invitee)

        assertEquals(holder.publicKey, deviceDb.chatRoomDao().getChatRoomByIdIncludingDeleted(roomId)?.userPublicKey)
        assertEquals(1, refusals().size)
    }

    /** With no profile in the way the Welcome is a join, which shows the fixture is real. */
    @Test
    fun `with no other profile holding it, the Welcome is a join`() = runBlocking {
        group(invitee)

        welcome(to = invitee)

        assertEquals(invitee.publicKey, deviceDb.chatRoomDao().findChatRoomById(roomId)?.chatRoom?.userPublicKey)
        assertTrue(refusals().isEmpty())
    }
}
