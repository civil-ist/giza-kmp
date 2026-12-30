package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.PendingMarmotDirectMessage
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag

/** Real MLS + Room coverage for the deferred NIP-46 direct-message boundary. */
class RemoteMarmotInboundJvmTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val marmotRepository = DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private val publicUser = KeyPair(pubKey = user.pubKey)
    private val hostSeed = ByteArray(32) { 7 }
    private val amethyst = MarmotStandIn()

    @AfterTest
    fun closeDb() = db.close()

    private class RemoteSigner(
        private val delegate: NostrSignerInternal,
    ) : NostrSigner(delegate.pubKey) {
        var forbidCalls = true
        var failWithTimeout = false
        var decryptions = 0

        override fun isWriteable(): Boolean = true
        override suspend fun <T : Event> sign(createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String): T =
            delegate.sign(createdAt, kind, tags, content)
        override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip04Encrypt(plaintext, toPublicKey)
        override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip04Decrypt(ciphertext, fromPublicKey)
        override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip44Encrypt(plaintext, toPublicKey)
        override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String {
            check(!forbidCalls) { "NIP-46 decrypt ran inside transactional indexing" }
            if (failWithTimeout) throw SignerExceptions.TimedOutException("Amber is offline")
            decryptions++
            return delegate.nip44Decrypt(ciphertext, fromPublicKey)
        }
        override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent = delegate.decryptZapEvent(event)
        override suspend fun deriveKey(nonce: HexKey): HexKey = delegate.deriveKey(nonce)
        override suspend fun signPsbt(psbtHex: String): String = delegate.signPsbt(psbtHex)
        override fun hasForegroundSupport(): Boolean = true
    }

    private suspend fun joinedRoom(): String {
        MarmotStandIn.seedProfile(db, userHex, "us")
        val routingId = amethyst.createGroup("remote-direct")
        return amethyst.inviteApp(db, marmotRepository, user, routingId)
    }

    private suspend fun directEvent(roomId: String, recipient: HexKey, text: String): Event {
        val wrap = MarmotDirectMessage.wrap(
            signer = amethyst.signer,
            recipientPublicKey = recipient,
            kind = ChatMessageEvent.KIND,
            createdAt = TimeUtils.now(),
            tags = emptyArray(),
            content = text,
        )
        val envelope = MarmotDirectMessage.envelope(amethyst.hex, recipient, wrap, wrap.createdAt)
        return amethyst.outbound.buildAppEvent(roomId, envelope).signedEvent
    }

    private suspend fun malformedDirectEvent(roomId: String): Event {
        val createdAt = TimeUtils.now()
        val seal = amethyst.signer.sign<SealEvent>(
            createdAt = createdAt,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = amethyst.signer.nip44Encrypt("not a json event", userHex),
        )
        val wrap = GiftWrapEvent.create(seal, userHex, createdAt = createdAt)
        return amethyst.outbound.buildAppEvent(
            roomId,
            MarmotDirectMessage.envelope(amethyst.hex, userHex, wrap, createdAt),
        ).signedEvent
    }

    private suspend fun store(event: Event, signer: NostrSigner): PendingMarmotDirectMessage? =
        db.nostrDao().storeNostrEvent(
            nostrEvent = NostrEvent(
                id = event.id,
                pubKey = event.pubKey,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                sig = event.sig,
                createdAt = Instant.fromEpochSeconds(event.createdAt),
            ),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = publicUser,
            preOpened = null,
            hostKeySeed = hostSeed,
            signer = signer,
        )

    private suspend fun transcript(roomId: String) =
        db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage }

    private fun prefs(name: String) = PreferenceDataStoreFactory.createWithPath {
        temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
    }

    private fun repository(signer: NostrSigner, local: Boolean = false): DatabaseNostrRepository {
        val id = PrivateKey(user.privKey!!).publicKey().xOnly().toWalletId()
        val identity = if (local) {
            Identity.signing(
                id = id,
                kind = mobi.giza.compose.identity.IdentityKind.NostrSecret,
                nostrPrivateKey = PrivateKey(user.privKey!!),
                userPrefs = UserPrefs(prefs("user")),
                internalPrefs = InternalPrefs(prefs("internal")),
                hostKeySeed = hostSeed,
            )
        } else {
            val config = RemoteSignerConfig(
                userPublicKey = userHex,
                remoteSignerPublicKey = userHex,
                relays = listOf("wss://relay.example"),
                clientPrivateKey = PrivateKey(user.privKey!!),
                hostKeySeed = hostSeed,
            )
            Identity.remoteSigner(
                id = id,
                config = config,
                signer = signer,
                userPrefs = UserPrefs(prefs("user")),
                internalPrefs = InternalPrefs(prefs("internal")),
            )
        }
        return DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default), MutableStateFlow(identity))
    }

    private fun asNostrEvent(event: Event) = NostrEvent(
        id = event.id,
        pubKey = event.pubKey,
        kind = event.kind,
        tags = event.tags,
        content = event.content,
        sig = event.sig,
        createdAt = Instant.fromEpochSeconds(event.createdAt),
    )

    @Test
    fun `transactional indexing defers remote opening and reindex recovers after timeout`() = runBlocking {
        val roomId = joinedRoom()
        val signer = RemoteSigner(NostrSignerInternal(user))

        val pending = assertNotNull(store(directEvent(roomId, userHex, "opened later"), signer))
        assertEquals(0, signer.decryptions)
        val deferred = transcript(roomId).single { it.marmotGroupEventId == pending.groupEventId }
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, deferred.messageType)

        signer.forbidCalls = false
        signer.failWithTimeout = true
        assertFailsWith<SignerExceptions.TimedOutException> {
            db.nostrDao().completeRemoteDirectMessage(pending, publicUser, signer)
        }
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, transcript(roomId).single { it.id == deferred.id }.messageType)

        signer.failWithTimeout = false
        val report = db.nostrDao().reindexMarmotGroupEvents(roomId, publicUser, hostSeed, signer)

        assertEquals(1, report.unresolved)
        assertEquals(1, report.recovered)
        assertEquals(0, report.failed)
        val recovered = transcript(roomId).single { it.id == deferred.id }
        assertEquals(ChatMessage.TYPE_DIRECT_MESSAGE, recovered.messageType)
        assertEquals("opened later", recovered.content)
        assertEquals(amethyst.hex, recovered.senderPublicKey)
        assertEquals(2, signer.decryptions)
    }

    @Test
    fun `reopen retries deferred MLS work even with no personal wraps pending`() = runBlocking {
        val roomId = joinedRoom()
        val signer = RemoteSigner(NostrSignerInternal(user))
        val repository = repository(signer)
        val pending = assertNotNull(store(directEvent(roomId, userHex, "after restart"), signer))
        signer.forbidCalls = false

        repository.reopenInbox(publicUser)

        val recovered = transcript(roomId).single { it.marmotGroupEventId == pending.groupEventId }
        assertEquals("after restart", recovered.content)
        assertEquals(2, signer.decryptions)
    }

    @Test
    fun `remote to local conversion also reopens deferred MLS work`() = runBlocking {
        val roomId = joinedRoom()
        val remoteSigner = RemoteSigner(NostrSignerInternal(user))
        val pending = assertNotNull(store(directEvent(roomId, userHex, "after conversion"), remoteSigner))
        val localRepository = repository(NostrSignerInternal(user), local = true)

        localRepository.reopenInbox(user)

        val recovered = transcript(roomId).single { it.marmotGroupEventId == pending.groupEventId }
        assertEquals("after conversion", recovered.content)
    }

    @Test
    fun `concurrent copies of one MLS event decrypt only once`() = runBlocking {
        val roomId = joinedRoom()
        val signer = RemoteSigner(NostrSignerInternal(user)).apply { forbidCalls = false }
        val repository = repository(signer)
        val event = asNostrEvent(directEvent(roomId, userHex, "only once"))

        listOf(
            async(Dispatchers.Default) { repository.saveNostrEvent(event, "wss://relay.example", listOf("wss://relay.example"), 0, publicUser) },
            async(Dispatchers.Default) { repository.saveNostrEvent(event, "wss://relay.example", listOf("wss://relay.example"), 0, publicUser) },
        ).awaitAll()

        val recovered = transcript(roomId).single { it.content == "only once" }
        assertEquals(ChatMessage.TYPE_DIRECT_MESSAGE, recovered.messageType)
        assertEquals(2, signer.decryptions)
    }

    @Test
    fun `malformed opened layers settle once and are not counted as both recovered and failed`() = runBlocking {
        val roomId = joinedRoom()
        val signer = RemoteSigner(NostrSignerInternal(user)).apply { forbidCalls = false }
        val pending = assertNotNull(store(malformedDirectEvent(roomId), signer))

        val report = db.nostrDao().reindexMarmotGroupEvents(roomId, publicUser, hostSeed, signer)

        assertEquals(1, report.unresolved)
        assertEquals(1, report.recovered)
        assertEquals(0, report.failed)
        val settled = transcript(roomId).single { it.marmotGroupEventId == pending.groupEventId }
        assertEquals(ChatMessage.TYPE_DIRECT_MESSAGE, settled.messageType)
        assertTrue(db.nostrDao().deferredRemoteDirectMessages(roomId).isEmpty())
    }

    @Test
    fun `a rejected deferred message is settled instead of retried forever`() = runBlocking {
        val roomId = joinedRoom()
        val signer = RemoteSigner(NostrSignerInternal(user))
        val pending = assertNotNull(store(directEvent(roomId, userHex, "bad seal"), signer))
        val deferred = transcript(roomId).single { it.marmotGroupEventId == pending.groupEventId }
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, deferred.messageType)

        signer.forbidCalls = false
        db.nostrDao().persistRemoteDirectMessage(pending, publicUser, MarmotDirectMessage.Delivery.Rejected("bad seal"))

        val settled = transcript(roomId).single { it.id == deferred.id }
        assertEquals(ChatMessage.TYPE_DIRECT_MESSAGE, settled.messageType)
        assertTrue(db.nostrDao().deferredRemoteDirectMessages(roomId).isEmpty())
    }

    @Test
    fun `a bystander line never calls the remote signer inside or outside the transaction`() = runBlocking {
        val roomId = joinedRoom()
        val signer = RemoteSigner(NostrSignerInternal(user))
        val other = KeyPair().pubKey.toHexKey()

        val pending = store(directEvent(roomId, other, "not for this device"), signer)

        assertNull(pending)
        assertEquals(0, signer.decryptions)
        val line = transcript(roomId).single { it.content.isEmpty() && it.directMessageRecipientPublicKey == other }
        assertEquals(ChatMessage.TYPE_DIRECT_MESSAGE, line.messageType)
        assertTrue(db.nostrDao().deferredRemoteDirectMessages(roomId).isEmpty())
    }

    @Test
    fun `converted local profile uses preserved hostKeySeed on inbound MLS DKG and resumeRunningCeremonies`() = runBlocking {
        val roomId = joinedRoom()
        val localRepository = repository(NostrSignerInternal(user), local = true)
        val sessionId = "converted-local-dkg-session"
        val now = TimeUtils.now()
        val proposalTags = DkgRitualEvents.assembleTags(sessionId = sessionId, threshold = 2, parentChatRoomId = roomId) +
            arrayOf(PTag.assemble(userHex, null))
        val proposalAppEvent = MarmotAppEvent(
            id = EventHasher.hashId(amethyst.hex, now, DkgRitualEvents.PROPOSAL, proposalTags, ""),
            pubKey = amethyst.hex,
            createdAt = now,
            kind = DkgRitualEvents.PROPOSAL,
            tags = proposalTags,
            content = "",
        )
        val groupEvent = amethyst.outbound.buildAppEvent(roomId, proposalAppEvent).signedEvent

        localRepository.saveNostrEvent(
            nostrEvent = asNostrEvent(groupEvent),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = user,
        )

        val expectedHostPubKey = ChillDkgRitualManager.deriveHostPublicKey(hostSeed).value.toHex()
        val wrongPersonalHostPubKey = ChillDkgRitualManager.deriveHostPublicKey(user.privKey!!).value.toHex()
        val session = assertNotNull(db.dkgSessionDao().getSessionById(sessionId, userHex))
        assertEquals(
            expectedHostPubKey,
            session.hostPublicKey,
            "inbound MLS DKG must derive hostPublicKey from preserved hostKeySeed rather than personal privKey",
        )
        assertTrue(session.hostPublicKey != wrongPersonalHostPubKey)

        // Approve host key + round 1 and supply the peer's host key, then resume: ChillDKG
        // round 1 requires the secret matching session.hostPublicKey, so resumeRunningCeremonies
        // must also pass preserved hostKeySeed.
        val approvedAt = Instant.fromEpochSeconds(now + 1)
        db.dkgSessionDao().upsert(
            session.copy(
                hostKeyApprovedAt = approvedAt,
                round1ApprovedAt = approvedAt,
            )
        )
        val peerHostPubKey = ChillDkgRitualManager.deriveHostPublicKey(amethyst.signer.keyPair.privKey!!).value.toHex()
        db.dkgSessionDao().upsert(
            DkgParticipantMessage(
                sessionId = sessionId,
                userPublicKey = userHex,
                participantPublicKey = amethyst.hex,
                kind = DkgRitualEvents.HOST_KEY,
                payload = peerHostPubKey,
            )
        )
        val resumed = localRepository.resumeRunningCeremonies(user)
        assertEquals(1, resumed)
        val round1Messages = db.dkgSessionDao().getMessagesByKind(sessionId, userHex, DkgRitualEvents.ROUND_1)
        assertTrue(
            round1Messages.any { it.participantPublicKey == userHex },
            "resumeRunningCeremonies must advance ChillDKG round 1 using the preserved hostKeySeed",
        )
    }
}
