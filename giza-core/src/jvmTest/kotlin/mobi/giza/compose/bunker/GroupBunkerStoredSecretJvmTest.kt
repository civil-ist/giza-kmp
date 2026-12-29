package mobi.giza.compose.bunker

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.client.EmptyNostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.INostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.reqs.SubscriptionListener
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestGetPublicKey
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSign
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponse
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.ShareRefreshSession
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretHolder
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.KeyOrigin
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.readingAs
import mobi.giza.compose.managers.ShareRefreshManager
import mobi.giza.compose.managers.StoredSecretManager
import mobi.giza.compose.managers.StoredSecretNetwork
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.StoredSigningIdentity

class GroupBunkerStoredSecretJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2, extraMembers = 1)

    @AfterTest
    fun tearDown() {
        network.close()
    }

    private class LoopbackClient : INostrClient by EmptyNostrClient() {
        val published = Channel<Pair<Event, Set<NormalizedRelayUrl>>>(Channel.UNLIMITED)
        private val subscriptions = mutableMapOf<String, Pair<Map<NormalizedRelayUrl, List<Filter>>, SubscriptionListener>>()

        override fun subscribe(
            subId: String,
            filters: Map<NormalizedRelayUrl, List<Filter>>,
            listener: SubscriptionListener?,
        ) {
            if (listener != null) {
                subscriptions[subId] = filters to listener
            }
        }

        override fun unsubscribe(subId: String) {
            subscriptions.remove(subId)
        }

        override fun publish(event: Event, relayList: Set<NormalizedRelayUrl>) {
            published.trySend(event to relayList)
        }

        suspend fun deliver(event: Event, relay: NormalizedRelayUrl): Boolean {
            var delivered = false
            subscriptions.values.toList().forEach { (filters, listener) ->
                if (relay in filters) {
                    delivered = true
                    listener.onEvent(event, true, relay, null)
                }
            }
            return delivered
        }
    }

    private suspend fun dealAndHold(
        type: StoredSecretType = StoredSecretType.NSEC,
        label: String = "Treasury",
        secretKeyPair: KeyPair = KeyPair(),
    ): Pair<StoredSecret, HexKey> {
        val alice = network.devices.first()
        val holders = network.devices.take(3)
        val payload = if (type == StoredSecretType.NSEC) secretKeyPair.privKey!!.toHex() else "shared-passphrase"
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, type, label, payload)
        network.pump(between = holders)
        network.approveAllSigning(between = holders)
        assertEquals(StoredSecretState.HELD, alice.secret(dealt.id)!!.state)
        return dealt to secretKeyPair.pubKey.toHexKey()
    }

    private fun chatRepoFor(device: StoredSecretNetwork.Device): ChatRepository =
        object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
                device.room.takeIf { id == network.roomId }
        }

    @Test
    fun `connectNostrConnect with signAs completes 2-of-3 FROST signing under stored npub`() = runBlocking<Unit> {
        network.all()
        val alice = network.devices.first()
        val holders = network.devices.take(3)
        val (dealt, storedNpub) = dealAndHold(StoredSecretType.NSEC, "Treasury")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val aliceFrost = DatabaseFrostSigningRepository(alice.db, scope, readingAs(alice.publicKey))
        val client = LoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepoFor(alice),
            frostSigningRepository = aliceFrost,
            activeUserPublicKeyProvider = { alice.publicKey },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { nostrClient, event, relays ->
                nostrClient.publish(event, relays)
                true
            },
        )
        val relay = RelayUrlNormalizer.normalize("wss://relay.twentyone.ist")
        val externalKeyPair = KeyPair()
        val externalSigner = NostrSignerInternal(externalKeyPair)
        val externalPubKey = externalKeyPair.pubKey.toHexKey()
        val bunkerKey = GroupBunkerManager.bunkerKey(network.roomId, dealt.id)

        try {
            val uri = "nostrconnect://$externalPubKey?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=sec1&name=TreasuryApp"
            val active = manager.connectNostrConnect(network.roomId, uri, signAs = dealt.id).getOrThrow()
            assertEquals(dealt.id, active.signAs)
            assertEquals(storedNpub, active.groupSigningPubKey)
            assertEquals(active, manager.activeBunkers.value[bunkerKey])

            // 1. Connect confirmation echoed
            val (ackEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val ackResp = (ackEvent as NostrConnectEvent).decryptMessage(externalSigner) as BunkerResponse
            assertEquals("sec1", ackResp.result)
            assertNull(ackResp.error)

            // 2. get_public_key returns the stored npub, not the room id
            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(BunkerRequestGetPublicKey(id = "pk-stored"), active.transportPublicKey, externalSigner),
                    relay,
                ),
            )
            val (pkEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val pkResp = (pkEvent as NostrConnectEvent).decryptMessage(externalSigner) as BunkerResponse
            assertNull(pkResp.error)
            assertEquals(storedNpub, pkResp.result)

            // 3. sign_event initiates 2-of-3 stored-secret FROST signing and returns a verified event
            val template = EventTemplate<Event>(
                createdAt = Clock.System.now().epochSeconds,
                kind = 1,
                tags = emptyArray(),
                content = "Signed via stored nsec bunker",
            )
            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(BunkerRequestSign(id = "sign-stored", event = template), active.transportPublicKey, externalSigner),
                    relay,
                ),
            )

            // Wait until the signing session is proposed and awaiting approval (no auto-approve)
            val pending = withTimeout(10.seconds) {
                manager.activeBunkers.first { map ->
                    map[bunkerKey]?.pendingSessionIds?.isNotEmpty() == true
                }
            }
            val sessionId = pending.getValue(bunkerKey).pendingSessionIds.single()
            val session = assertNotNull(alice.db.frostSigningSessionDao().getSessionById(sessionId, alice.publicKey))
            assertEquals(dealt.id, session.dkgSessionId)

            // Holders approve 2-of-3 signing
            network.approveAllSigning(between = holders)

            val (signEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val signResp = (signEvent as NostrConnectEvent).decryptMessage(externalSigner) as BunkerResponse
            assertNull(signResp.error)
            val signed = Event.fromJson(assertNotNull(signResp.result))
            assertEquals(storedNpub, signed.pubKey)
            assertEquals("Signed via stored nsec bunker", signed.content)
            assertTrue(signed.verify())
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `group bunker and stored-secret bunkers run independently in the same room`() = runBlocking<Unit> {
        network.all()
        val alice = network.devices.first()
        val (secretA, pubA) = dealAndHold(StoredSecretType.NSEC, "KeyA")
        val (secretB, pubB) = dealAndHold(StoredSecretType.NSEC, "KeyB")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val aliceFrost = DatabaseFrostSigningRepository(alice.db, scope, readingAs(alice.publicKey))
        val manager = GroupBunkerManager(
            chatRepository = chatRepoFor(alice),
            frostSigningRepository = aliceFrost,
            activeUserPublicKeyProvider = { alice.publicKey },
            scope = scope,
            clientFactory = { LoopbackClient() },
        )

        try {
            val groupBunker = manager.startBunker(network.roomId).getOrThrow()
            val bunkerA = manager.startBunker(network.roomId, signAs = secretA.id).getOrThrow()
            val bunkerB = manager.startBunker(network.roomId, signAs = secretB.id).getOrThrow()

            assertNull(groupBunker.signAs)
            assertEquals(network.roomId, groupBunker.groupSigningPubKey)
            assertEquals(pubA, bunkerA.groupSigningPubKey)
            assertEquals(pubB, bunkerB.groupSigningPubKey)
            assertEquals(3, setOf(groupBunker.transportPublicKey, bunkerA.transportPublicKey, bunkerB.transportPublicKey).size)
            assertEquals(3, manager.activeBunkers.value.size)

            manager.stopBunker(network.roomId, signAs = secretA.id)
            assertNull(manager.activeBunkers.value[GroupBunkerManager.bunkerKey(network.roomId, secretA.id)])
            assertNotNull(manager.activeBunkers.value[GroupBunkerManager.bunkerKey(network.roomId, null)])
            assertNotNull(manager.activeBunkers.value[GroupBunkerManager.bunkerKey(network.roomId, secretB.id)])
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `fails closed for opaque secrets, non-holders, and retired stored secrets`() = runBlocking<Unit> {
        network.all()
        val alice = network.devices.first()
        val dave = network.devices[3] // extra member, not a share holder
        val holders = network.devices.take(3)
        val (opaque, _) = dealAndHold(StoredSecretType.OPAQUE, "Wifi")
        val (nsec, _) = dealAndHold(StoredSecretType.NSEC, "Treasury")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val aliceFrost = DatabaseFrostSigningRepository(alice.db, scope, readingAs(alice.publicKey))
        val daveFrost = DatabaseFrostSigningRepository(dave.db, scope, readingAs(dave.publicKey))
        val aliceManager = GroupBunkerManager(
            chatRepository = chatRepoFor(alice),
            frostSigningRepository = aliceFrost,
            activeUserPublicKeyProvider = { alice.publicKey },
            scope = scope,
            clientFactory = { LoopbackClient() },
        )
        val daveManager = GroupBunkerManager(
            chatRepository = chatRepoFor(dave),
            frostSigningRepository = daveFrost,
            activeUserPublicKeyProvider = { dave.publicKey },
            scope = scope,
            clientFactory = { LoopbackClient() },
        )

        try {
            assertTrue(aliceManager.startBunker(network.roomId, signAs = opaque.id).isFailure)
            assertNull(aliceFrost.proposeExternalSigning(alice.room, alice.publicKey, 1, emptyArray(), "nope", 100L, signAs = opaque.id))

            assertTrue(daveManager.startBunker(network.roomId, signAs = nsec.id).isFailure)
            assertNull(daveFrost.proposeExternalSigning(dave.room, dave.publicKey, 1, emptyArray(), "nope", 100L, signAs = nsec.id))

            // Retire the NSEC stored secret via 2-of-3 quorum
            StoredSecretManager.proposeRetire(alice.db, alice.room, alice.publicKey, nsec.id)
            network.pump(between = holders)
            network.approveAllSigning(between = holders)
            assertEquals(StoredSecretState.RETIRED, alice.secret(nsec.id)!!.state)

            assertTrue(aliceManager.startBunker(network.roomId, signAs = nsec.id).isFailure)
            assertNull(aliceFrost.proposeExternalSigning(alice.room, alice.publicKey, 1, emptyArray(), "after-retire", 101L, signAs = nsec.id))
        } finally {
            aliceManager.stopAll()
            daveManager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `mid-flight stored-secret retirement stops bunker and blocks returning signed event`() = runBlocking<Unit> {
        network.all()
        val alice = network.devices.first()
        val storedKey = KeyPair()
        val storedNpub = storedKey.pubKey.toHexKey()
        val secretId = "secret-midflight"
        val sessionId = "session-midflight"
        var stillSignable = true
        val loadStarted = CompletableDeferred<Unit>()
        val releaseLoad = CompletableDeferred<Unit>()

        val externalKeyPair = KeyPair()
        val externalSigner = NostrSignerInternal(externalKeyPair)
        val template = EventTemplate<Event>(Clock.System.now().epochSeconds, 1, emptyArray(), "hello")
        val signedEvent = NostrSignerInternal(storedKey).sign(template)
        val session = FrostSigningSession(
            id = sessionId,
            chatRoomId = network.roomId,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = alice.publicKey,
            dkgSessionId = secretId,
            threshold = 2,
            participantCount = 3,
            signerId = 1,
            stage = FrostSigningStage.COMPLETE,
        )
        val frostRepo = object : FrostSigningRepository by FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY {
            override suspend fun canSign(chatRoomId: String): Boolean = true
            override suspend fun canSignAs(chatRoomId: String, keyId: String): Boolean =
                chatRoomId == network.roomId && keyId == secretId && stillSignable
            override suspend fun storedKeyIdentities(chatRoomId: String): Map<String, StoredSigningIdentity> =
                if (chatRoomId == network.roomId && stillSignable) {
                    mapOf(secretId to StoredSigningIdentity("Treasury", storedNpub))
                } else {
                    emptyMap()
                }
            override suspend fun proposeExternalSigning(
                localChatRoom: LocalChatRoom,
                userPublicKey: HexKey,
                kind: Int,
                tags: Array<Array<String>>,
                content: String,
                createdAt: Long,
                signAs: String?,
            ): FrostSigningSession? = if (signAs == secretId && stillSignable) session else null
            override fun observeSessionById(sessionId: String) = flowOf(session)
            override suspend fun getItems(sessionId: String): List<FrostSigningItem> {
                loadStarted.complete(Unit)
                releaseLoad.await()
                return emptyList()
            }
            override fun signedEvents(items: List<FrostSigningItem>): List<Event> = listOf(signedEvent)
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = LoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepoFor(alice),
            frostSigningRepository = frostRepo,
            activeUserPublicKeyProvider = { alice.publicKey },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { c, e, r -> c.publish(e, r); true },
        )
        val relay = RelayUrlNormalizer.normalize("wss://relay.twentyone.ist")
        val bunkerKey = GroupBunkerManager.bunkerKey(network.roomId, secretId)

        try {
            val uri = "nostrconnect://${externalKeyPair.pubKey.toHexKey()}?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=s1"
            val active = manager.connectNostrConnect(network.roomId, uri, signAs = secretId).getOrThrow()
            withTimeout(10.seconds) { client.published.receive() }

            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(BunkerRequestSign(id = "sign-mid", event = template), active.transportPublicKey, externalSigner),
                    relay,
                ),
            )
            withTimeout(10.seconds) { loadStarted.await() }
            // Stored secret retired mid-flight before loadSignedEvent finishes
            stillSignable = false
            releaseLoad.complete(Unit)

            // Bunker must stop and never return the signed event
            withTimeout(10.seconds) {
                manager.activeBunkers.first { bunkerKey !in it }
            }
            val remaining = generateSequence { client.published.tryReceive().getOrNull() }.toList()
            remaining.forEach { (event, _) ->
                val resp = (event as NostrConnectEvent).decryptMessage(externalSigner) as BunkerResponse
                assertNotEquals(signedEvent.toJson(), resp.result)
            }
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `post-final-check stored-secret retirement blocks response release atomically`() = runBlocking<Unit> {
        network.all()
        val alice = network.devices.first()
        val storedKey = KeyPair()
        val storedNpub = storedKey.pubKey.toHexKey()
        val secretId = "secret-post-check"
        val sessionId = "session-post-check"
        var signedEventsLoaded = false
        var callsAfterLoaded = 0
        var stillSignable = true
        val template = EventTemplate<Event>(Clock.System.now().epochSeconds, 1, emptyArray(), "post-check")
        val signedEvent = NostrSignerInternal(storedKey).sign(template)
        val session = FrostSigningSession(
            id = sessionId,
            chatRoomId = network.roomId,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = alice.publicKey,
            dkgSessionId = secretId,
            threshold = 2,
            participantCount = 3,
            signerId = 1,
            stage = FrostSigningStage.COMPLETE,
        )
        val frostRepo = object : FrostSigningRepository by FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY {
            override suspend fun canSign(chatRoomId: String): Boolean = true
            override suspend fun canSignAs(chatRoomId: String, keyId: String): Boolean {
                if (chatRoomId != network.roomId || keyId != secretId) return false
                if (signedEventsLoaded) {
                    callsAfterLoaded++
                    // 1: FrostGroupNostrSigner post-load isStillAuthorized (passes)
                    // 2: FrostGroupNostrSigner authorizeSignedResponse (flips false -> rejects release!)
                    if (callsAfterLoaded >= 2) {
                        stillSignable = false
                    }
                }
                return stillSignable
            }
            override suspend fun storedKeyIdentities(chatRoomId: String): Map<String, StoredSigningIdentity> =
                if (chatRoomId == network.roomId && stillSignable) {
                    mapOf(secretId to StoredSigningIdentity("Treasury", storedNpub))
                } else {
                    emptyMap()
                }
            override suspend fun proposeExternalSigning(
                localChatRoom: LocalChatRoom,
                userPublicKey: HexKey,
                kind: Int,
                tags: Array<Array<String>>,
                content: String,
                createdAt: Long,
                signAs: String?,
            ): FrostSigningSession = session
            override fun observeSessionById(sessionId: String) = flowOf(session)
            override suspend fun getItems(sessionId: String): List<FrostSigningItem> = emptyList()
            override fun signedEvents(items: List<FrostSigningItem>): List<Event> {
                signedEventsLoaded = true
                return listOf(signedEvent)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = LoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepoFor(alice),
            frostSigningRepository = frostRepo,
            activeUserPublicKeyProvider = { alice.publicKey },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { c, e, r -> c.publish(e, r); true },
        )
        val relay = RelayUrlNormalizer.normalize("wss://relay.twentyone.ist")
        val externalKeyPair = KeyPair()
        val externalSigner = NostrSignerInternal(externalKeyPair)
        val bunkerKey = GroupBunkerManager.bunkerKey(network.roomId, secretId)

        try {
            val uri = "nostrconnect://${externalKeyPair.pubKey.toHexKey()}?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=s2"
            val active = manager.connectNostrConnect(network.roomId, uri, signAs = secretId).getOrThrow()
            withTimeout(10.seconds) { client.published.receive() }

            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(BunkerRequestSign(id = "sign-post", event = template), active.transportPublicKey, externalSigner),
                    relay,
                ),
            )
            withTimeout(10.seconds) {
                manager.activeBunkers.first { bunkerKey !in it }
            }
            assertTrue(signedEventsLoaded)
            assertTrue(callsAfterLoaded >= 2, "Expected authorizeSignedResponse guard to run after post-load isStillAuthorized")
            val published = generateSequence { client.published.tryReceive().getOrNull() }.toList()
            published.forEach { (event, _) ->
                val resp = (event as NostrConnectEvent).decryptMessage(externalSigner) as BunkerResponse
                assertNotEquals(signedEvent.toJson(), resp.result)
            }
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `pre-publish CAS key retirement blocks signed response atomically`() = runBlocking<Unit> {
        network.all()
        val alice = network.devices.first()
        val storedKey = KeyPair()
        val storedNpub = storedKey.pubKey.toHexKey()
        val secretId = "secret-pre-publish"
        val sessionId = "session-pre-publish"
        val template = EventTemplate<Event>(Clock.System.now().epochSeconds, 1, emptyArray(), "pre-publish")
        val signedEvent = NostrSignerInternal(storedKey).sign(template)
        val session = FrostSigningSession(
            id = sessionId,
            chatRoomId = network.roomId,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = alice.publicKey,
            dkgSessionId = secretId,
            threshold = 2,
            participantCount = 3,
            signerId = 1,
            stage = FrostSigningStage.COMPLETE,
        )
        val frostRepo = object : FrostSigningRepository by FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY {
            override suspend fun canSign(chatRoomId: String): Boolean = true
            override suspend fun canSignAs(chatRoomId: String, keyId: String): Boolean =
                chatRoomId == network.roomId && keyId == secretId
            override suspend fun storedKeyIdentities(chatRoomId: String): Map<String, StoredSigningIdentity> =
                mapOf(secretId to StoredSigningIdentity("Treasury", storedNpub))
            override suspend fun proposeExternalSigning(
                localChatRoom: LocalChatRoom,
                userPublicKey: HexKey,
                kind: Int,
                tags: Array<Array<String>>,
                content: String,
                createdAt: Long,
                signAs: String?,
            ): FrostSigningSession = session
            override fun observeSessionById(sessionId: String) = flowOf(session)
            override suspend fun getItems(sessionId: String): List<FrostSigningItem> = emptyList()
            override fun signedEvents(items: List<FrostSigningItem>): List<Event> = listOf(signedEvent)
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = LoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepoFor(alice),
            frostSigningRepository = frostRepo,
            activeUserPublicKeyProvider = { alice.publicKey },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { c, e, r -> c.publish(e, r); true },
        )
        val relay = RelayUrlNormalizer.normalize("wss://relay.twentyone.ist")
        val externalKeyPair = KeyPair()
        val externalSigner = NostrSignerInternal(externalKeyPair)
        val bunkerKey = GroupBunkerManager.bunkerKey(network.roomId, secretId)

        try {
            val uri = "nostrconnect://${externalKeyPair.pubKey.toHexKey()}?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=s3"
            val active = manager.connectNostrConnect(network.roomId, uri, signAs = secretId).getOrThrow()
            withTimeout(10.seconds) { client.published.receive() }

            val gate = assertNotNull(manager.responseGateForTest(network.roomId, secretId))
            val revokedDone = CompletableDeferred<Unit>()
            var hookTriggered = false
            gate.beforePublishCasForTest = {
                if (!hookTriggered) {
                    hookTriggered = true
                    scope.launch {
                        GroupBunkerKeyLifecycle.withKeyRevoked(network.roomId, secretId) {
                            revokedDone.complete(Unit)
                        }
                    }
                    // Wait on IO thread until withKeyRevoked flips gate state closed/revoking before CAS commits.
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!gate.isClosedOrRevoking() && System.nanoTime() < deadline) {
                        Thread.sleep(2)
                    }
                }
            }

            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(BunkerRequestSign(id = "sign-cas", event = template), active.transportPublicKey, externalSigner),
                    relay,
                ),
            )
            withTimeout(10.seconds) {
                revokedDone.await()
                manager.activeBunkers.first { bunkerKey !in it }
            }
            assertTrue(hookTriggered)
            val published = generateSequence { client.published.tryReceive().getOrNull() }.toList()
            published.forEach { (event, _) ->
                val resp = (event as NostrConnectEvent).decryptMessage(externalSigner) as BunkerResponse
                assertNotEquals(signedEvent.toJson(), resp.result)
            }
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `withKeyRevoked drains in-flight publication before retiring share for both stored and group keys`() = runBlocking<Unit> {
        for (signAs in listOf("secret-drain", null)) {
            val roomId = KeyPair().pubKey.toHexKey()
            val client = "c".repeat(64)
            var generation = 0L
            lateinit var gate: GroupBunkerResponseGate
            val registrationRef = CompletableDeferred<GroupBunkerKeyLifecycle.Registration>()
            gate = GroupBunkerResponseGate(
                transportPublicKey = KeyPair().pubKey.toHexKey(),
                currentGeneration = { generation },
                isKeyAlive = { registrationRef.getCompleted().isKeyAlive() },
            )
            val bunkerKey = GroupBunkerManager.bunkerKey(roomId, signAs)
            var callbackFired = false
            val reg = assertNotNull(
                GroupBunkerKeyLifecycle.register(bunkerKey, gate) {
                    callbackFired = true
                },
            )
            registrationRef.complete(reg)

            val correlation = GroupBunkerResponseCorrelation("req-drain", client, generation)
            gate.authorizeReturn(correlation)
            gate.onResponseSigned("resp-drain", correlation) {}

            val enteredPublish = CompletableDeferred<Unit>()
            val releasePublish = CountDownLatch(1)
            val publishJob = async(Dispatchers.IO) {
                gate.publish("resp-drain", client) {
                    enteredPublish.complete(Unit)
                    releasePublish.await(5, TimeUnit.SECONDS)
                }
            }
            withTimeout(5.seconds) { enteredPublish.await() }

            val wipeExecuted = CompletableDeferred<Unit>()
            val retireJob = async(Dispatchers.IO) {
                GroupBunkerKeyLifecycle.withKeyRevoked(roomId, signAs) {
                    wipeExecuted.complete(Unit)
                }
            }
            withTimeout(5.seconds) {
                while (reg.isKeyAlive() || !gate.isClosedOrRevoking()) {
                    yield()
                }
            }
            assertFalse(reg.isKeyAlive())
            assertFalse(wipeExecuted.isCompleted, "Share wipe must wait for active gate publication to drain")

            releasePublish.countDown()
            assertTrue(withTimeout(5.seconds) { publishJob.await() })
            withTimeout(5.seconds) {
                retireJob.await()
                wipeExecuted.await()
            }
            assertTrue(callbackFired)
            assertFalse(reg.isKeyAlive())
        }
    }

    @Test
    fun `share refresh activation fences governed Marmot room bunker when ceremony room differs`() = runBlocking<Unit> {
        network.all()
        val alice = network.devices.first()
        val bob = network.devices[1]
        val ceremonyRoomId = "ceremony-" + KeyPair().pubKey.toHexKey()
        val governedRoomId = KeyPair().pubKey.toHexKey()
        val key = DkgSession(
            id = "dkg-governed",
            chatRoomId = ceremonyRoomId,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = alice.publicKey,
            threshold = 2,
            participantCount = 3,
            stage = DkgRitualStage.COMPLETE,
            hostPublicKey = network.hostKeys.first(),
            round1Random = "1".repeat(64),
            round2AuxRandom = "2".repeat(64),
            origin = KeyOrigin.CEREMONY,
        )
        val refreshSession = ShareRefreshSession(
            id = "refresh-governed",
            chatRoomId = governedRoomId,
            dkgSessionId = key.id,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = alice.publicKey,
            baseGeneration = 0,
            recipientIds = "1,2",
            withheld = "0:RETIRED",
            round1Random = "1".repeat(64),
            auxRandom = "2".repeat(64),
        )

        val client = "c".repeat(64)
        lateinit var gate: GroupBunkerResponseGate
        val regRef = CompletableDeferred<GroupBunkerKeyLifecycle.Registration>()
        gate = GroupBunkerResponseGate(
            transportPublicKey = KeyPair().pubKey.toHexKey(),
            currentGeneration = { 0L },
            isKeyAlive = { regRef.getCompleted().isKeyAlive() },
        )
        var callbackFired = false
        val reg = assertNotNull(
            GroupBunkerKeyLifecycle.register(
                GroupBunkerManager.bunkerKey(governedRoomId, signAs = null),
                gate,
            ) {
                callbackFired = true
            },
        )
        regRef.complete(reg)

        val enteredPublish = CompletableDeferred<Unit>()
        val releasePublish = CountDownLatch(1)
        val correlation = GroupBunkerResponseCorrelation("req-gov", client, 0L)
        gate.authorizeReturn(correlation)
        gate.onResponseSigned("resp-gov", correlation) {}
        val publishJob = async(Dispatchers.IO) {
            gate.publish("resp-gov", client) {
                enteredPublish.complete(Unit)
                releasePublish.await(5, TimeUnit.SECONDS)
            }
        }
        withTimeout(5.seconds) { enteredPublish.await() }

        val affectedKeys = ShareRefreshManager.affectedBunkerKeysForRefresh(alice.db, key, refreshSession)
        assertTrue(governedRoomId in affectedKeys, "Governed room bunker must be included even when ceremonyRoomId differs")
        assertTrue(ceremonyRoomId in affectedKeys)

        val wipeExecuted = CompletableDeferred<Unit>()
        val retireJob = async(Dispatchers.IO) {
            GroupBunkerKeyLifecycle.withKeysRevoked(affectedKeys) {
                wipeExecuted.complete(Unit)
            }
        }
        withTimeout(5.seconds) {
            while (reg.isKeyAlive() || !gate.isClosedOrRevoking()) {
                yield()
            }
        }
        assertFalse(wipeExecuted.isCompleted)
        releasePublish.countDown()
        assertTrue(withTimeout(5.seconds) { publishJob.await() })
        withTimeout(5.seconds) {
            retireJob.await()
            wipeExecuted.await()
        }
        assertTrue(callbackFired)
        assertFalse(reg.isKeyAlive())
    }

    @Test
    fun `late decline after stored secret is held does not detach healthy bunker`() = runBlocking<Unit> {
        network.all()
        val alice = network.devices.first()
        val bob = network.devices[1]
        val secretKey = KeyPair()
        val secretId = KeyPair().pubKey.toHexKey()
        alice.db.storedSecretDao().upsert(
            StoredSecret(
                id = secretId,
                chatRoomId = network.roomId,
                userPublicKey = alice.publicKey,
                type = StoredSecretType.NSEC,
                label = "Treasury",
                thresholdPublicKey = secretKey.pubKey.toHexKey(),
                npub = secretKey.pubKey.toHexKey(),
                threshold = 2,
                dealerPublicKey = alice.publicKey,
                dealEventId = "d".repeat(64),
                dealHash = "e".repeat(64),
                state = StoredSecretState.HELD,
            ),
        )
        alice.db.storedSecretDao().upsertHolders(
            listOf(
                StoredSecretHolder(
                    secretId = secretId,
                    participantId = 1,
                    memberPublicKey = bob.publicKey,
                    hostPublicKey = network.hostKeys[1],
                ),
            ),
        )
        val regRef = CompletableDeferred<GroupBunkerKeyLifecycle.Registration>()
        val gate = GroupBunkerResponseGate(
            transportPublicKey = KeyPair().pubKey.toHexKey(),
            currentGeneration = { 0L },
            isKeyAlive = { regRef.getCompleted().isKeyAlive() },
        )
        var callbackFired = false
        val reg = assertNotNull(
            GroupBunkerKeyLifecycle.register(
                GroupBunkerManager.bunkerKey(network.roomId, signAs = secretId),
                gate,
            ) {
                callbackFired = true
            },
        )
        regRef.complete(reg)

        val declineEvent = NostrSignerInternal(bob.keyPair).sign(
            EventTemplate<Event>(
                createdAt = Clock.System.now().epochSeconds,
                kind = StoredSecretEvents.DECLINE,
                tags = arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secretId)),
                content = "late decline after HELD",
            ),
        )
        val localRoom = assertNotNull(alice.db.chatRoomDao().findChatRoomById(network.roomId))
        StoredSecretManager.process(
            database = alice.db,
            localChatRoom = localRoom,
            innerEvent = declineEvent,
            userPublicKey = alice.publicKey,
            nostrPrivateKey = alice.privateKey,
        )
        assertFalse(callbackFired, "Late decline on HELD secret must be a no-op and keep bunker alive")
        assertTrue(reg.isKeyAlive())
        assertEquals(StoredSecretState.HELD, alice.db.storedSecretDao().getById(secretId)?.state)
        reg.unregister()
    }
}
