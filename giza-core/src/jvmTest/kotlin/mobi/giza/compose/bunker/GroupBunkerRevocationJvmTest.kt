package mobi.giza.compose.bunker

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequest
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestConnect
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestLogout
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSign
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponseError
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponseEvent
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectURI
import kotlin.test.Test
import kotlin.coroutines.coroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import java.util.concurrent.CountDownLatch
import kotlin.time.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.exceptions.SigningRejectedException
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository

class GroupBunkerRevocationJvmTest {
    @Test
    fun `publication gate rejects revoked and re-paired generations after signed return`() = runBlocking {
        var generation = 0L
        var paired = true
        val client = "A".repeat(64)
        val gate = GroupBunkerResponseGate(
            transportPublicKey = "b".repeat(64),
            currentGeneration = { if (paired) generation else null },
        )
        fun correlation(requestId: String, atGeneration: Long = generation) =
            GroupBunkerResponseCorrelation(requestId, client, atGeneration)
        gate.authorizeReturn(correlation("request-1"))
        gate.authorizeReturn(correlation("request-2"))
        gate.onResponseSigned("ping-response", null) {}
        gate.onResponseSigned("signed-response-1", correlation("request-1")) {}
        gate.onResponseSigned("signed-response-2", correlation("request-2")) {}

        paired = false
        assertTrue(gate.publish("ping-response", client) {}, "Unrelated ping must not be consumed by the signed response")
        assertFalse(gate.publish("signed-response-1", client) {})
        paired = true
        generation++
        assertFalse(gate.publish("signed-response-2", client) {}, "A stale response must not survive re-pairing")
        assertFailsWith<SigningRejectedException> {
            gate.authorizeReturn(correlation("old-request", atGeneration = 0L))
        }

        gate.authorizeReturn(correlation("request-2"))
        gate.onResponseSigned("fresh-response", correlation("request-2")) {}
        assertTrue(gate.publish("fresh-response", client) {})
    }

    @Test
    fun `correlation cleanup uses the original job under NonCancellable`() = runBlocking {
        val authorizer = GroupBunkerAuthorizer(initialSecret = "s", rotateSecretOnPair = false)
        val client = KeyPair().pubKey.toHexKey()
        authorizer.onConnect(client, BunkerRequestConnect(id = "connect", remoteKey = "b".repeat(64), secret = "s"))
        val request = BunkerRequestSign(
            id = "request",
            event = EventTemplate(
                createdAt = Clock.System.now().epochSeconds,
                kind = 30_023,
                tags = emptyArray(),
                content = "cleanup",
            ),
        )
        assertTrue(authorizer.authorize(client, request))
        assertFalse(authorizer.authorize(client, request), "Duplicate outstanding RPC ids must be rejected")
        assertNotNull(authorizer.consumePendingSignClient(request.event.createdAt, 30_023, emptyArray(), "cleanup"))
        val callerJob = coroutineContext[Job]
        assertNotNull(authorizer.responseCorrelation())
        withContext(NonCancellable) { authorizer.discardResponseCorrelation(callerJob) }
        assertNull(authorizer.responseCorrelation())

        val signer = FrostGroupNostrSigner(
            groupSigningPubKey = "b".repeat(64),
            proposeExternalSigning = { _, _, _, _ -> null },
            observeSession = { flowOf(null) },
            loadSignedEvent = { null },
            maxConcurrentSessions = 0,
            resolveRequester = { createdAt, kind, tags, content ->
                authorizer.consumePendingSignClient(createdAt, kind, tags, content)
            },
            isStillAuthorized = { authorizer.isPaired(it!!) },
            discardResponseCorrelation = { job -> authorizer.discardResponseCorrelation(job) },
        )
        assertTrue(authorizer.authorize(client, request), "Discard must release the outstanding RPC id")
        assertFailsWith<SigningRejectedException> {
            signer.sign<Event>(request.event.createdAt, 30_023, emptyArray(), "cleanup")
        }
        assertNull(authorizer.responseCorrelation())
    }

    @Test
    fun `revoking pending requests releases their RPC ids after re-pairing`() = runBlocking {
        for (revokeAll in listOf(false, true)) {
            val authorizer = GroupBunkerAuthorizer(initialSecret = "s", rotateSecretOnPair = false)
            val client = KeyPair().pubKey.toHexKey()
            authorizer.onConnect(
                client,
                BunkerRequestConnect(id = "connect", remoteKey = "b".repeat(64), secret = "s"),
            )
            val request = BunkerRequestSign(
                id = "pending-request",
                event = EventTemplate(
                    createdAt = Clock.System.now().epochSeconds,
                    kind = 30_023,
                    tags = emptyArray(),
                    content = "pending during revoke",
                ),
            )
            assertTrue(authorizer.authorize(client, request))
            if (revokeAll) authorizer.revokeAll() else authorizer.revokeClient(client)
            authorizer.onConnect(
                client,
                BunkerRequestConnect(id = "reconnect", remoteKey = "b".repeat(64), secret = "s"),
            )
            assertTrue(
                authorizer.authorize(client, request),
                "Revoke must release the pending RPC id (revokeAll=$revokeAll)",
            )
        }
    }

    @Test
    fun `close waits for an admitted publication to leave the delegate`() = runBlocking {
        val client = "a".repeat(64)
        val gate = GroupBunkerResponseGate("b".repeat(64), currentGeneration = { 0L })
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val correlation = GroupBunkerResponseCorrelation("request", client, 0L)
        gate.authorizeReturn(correlation)
        gate.onResponseSigned("response", correlation) {}
        val publication = async(Dispatchers.IO) {
            gate.publish("response", client) {
                entered.complete(Unit)
                release.await()
            }
        }
        withTimeout(10_000) { entered.await() }
        val closing = async(Dispatchers.IO) { gate.close() }
        yield()
        assertFalse(closing.isCompleted)
        release.countDown()
        withTimeout(10_000) {
            publication.await()
            closing.await()
        }
        assertTrue(closing.isCompleted)
    }

    @Test
    fun `logout while signed event loading emits zero signed responses`() = runBlocking {
        val groupKey = KeyPair()
        val roomId = groupKey.pubKey.toHexKey()
        val alice = "a".repeat(64)
        val createdAt = Clock.System.now().epochSeconds
        val signedEvent = NostrSignerInternal(groupKey).sign<Event>(
            createdAt = createdAt,
            kind = 30_023,
            tags = emptyArray(),
            content = "signed before logout",
        )
        val session = FrostSigningSession(
            id = "c".repeat(64),
            chatRoomId = roomId,
            coordinatorPublicKey = alice,
            userPublicKey = alice,
            dkgSessionId = "d".repeat(64),
            threshold = 2,
            participantCount = 3,
            signerId = 0,
            stage = FrostSigningStage.COMPLETE,
        )
        val loadStarted = CompletableDeferred<Unit>()
        val releaseLoad = CompletableDeferred<Unit>()
        val frostRepository = object : FrostSigningRepository by FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY {
            override suspend fun canSign(chatRoomId: String): Boolean = true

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

            override suspend fun getItems(sessionId: String): List<FrostSigningItem> {
                loadStarted.complete(Unit)
                releaseLoad.await()
                return emptyList()
            }

            override fun signedEvents(items: List<FrostSigningItem>): List<Event> = listOf(signedEvent)

            override suspend fun abortExternalSigning(
                localChatRoom: LocalChatRoom,
                sessionId: String,
                reason: String,
            ): Boolean = false
        }
        val room = LocalChatRoom(
            ChatRoom(id = roomId, userPublicKey = alice, subject = "Bunker", description = null, mlsGroupState = null),
        )
        val chatRepository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? = room.takeIf { id == roomId }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = GroupBunkerResourceBoundsJvmTest.LoopbackNostrClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepository,
            frostSigningRepository = frostRepository,
            activeUserPublicKeyProvider = { alice },
            scope = scope,
            clientFactory = { client },
        )
        val relay = NormalizedRelayUrl("wss://relay.twentyone.ist")
        val externalSigner = NostrSignerInternal(KeyPair())

        try {
            val active = manager.startBunker(roomId, listOf(relay.url)).getOrThrow()
            withTimeout(10_000) { client.subscribed.await() }
            val secret = checkNotNull(NostrConnectURI.parseBunker(active.bunkerUri)).secret
            suspend fun deliver(request: BunkerRequest) {
                client.deliver(NostrConnectEvent.create(request, active.transportPublicKey, externalSigner), relay)
            }
            deliver(BunkerRequestConnect(id = "connect", remoteKey = active.transportPublicKey, secret = secret))
            withTimeout(10_000) { manager.activeBunkers.first { it[roomId]?.pairedClientCount == 1 } }
            deliver(
                BunkerRequestSign(
                    id = "sign-logout",
                    event = EventTemplate(
                        createdAt = createdAt,
                        kind = 30_023,
                        tags = emptyArray(),
                        content = "signed before logout",
                    ),
                ),
            )
            withTimeout(10_000) { loadStarted.await() }
            deliver(BunkerRequestLogout(id = "logout"))
            withTimeout(10_000) { manager.activeBunkers.first { it[roomId]?.pairedClientCount == 0 } }
            releaseLoad.complete(Unit)
            val responses = mutableListOf<com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponse>()
            withTimeout(10_000) {
                while (responses.none { it.id == "sign-logout" }) {
                    val event = client.published.receive() as NostrConnectEvent
                    responses += assertIs<com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponse>(
                        event.decryptMessage(externalSigner),
                    )
                }
            }
            assertIs<BunkerResponseError>(responses.single { it.id == "sign-logout" })
            assertTrue(responses.none { it is BunkerResponseEvent && it.id == "sign-logout" })
        } finally {
            releaseLoad.complete(Unit)
            manager.stopAll()
            scope.cancel()
        }
    }

    @Test
    fun `publish CAS retry rejects concurrent close without underflowing activePublications`() = runBlocking {
        val client = "a".repeat(64)
        val gate = GroupBunkerResponseGate("b".repeat(64), currentGeneration = { 0L })
        val correlation = GroupBunkerResponseCorrelation("request-cas-close", client, 0L)
        gate.authorizeReturn(correlation)
        gate.onResponseSigned("response-cas-close", correlation) {}

        val casEntered = CompletableDeferred<Unit>()
        val proceedCas = CountDownLatch(1)
        var triggered = false
        gate.beforePublishCasForTest = {
            if (!triggered) {
                triggered = true
                casEntered.complete(Unit)
                proceedCas.await()
            }
        }

        var publishCallbacks = 0
        val publication = async(Dispatchers.IO) {
            gate.publish("response-cas-close", client) {
                publishCallbacks++
            }
        }
        withTimeout(10_000) { casEntered.await() }
        withTimeout(10_000) { gate.close() }
        proceedCas.countDown()

        assertFalse(withTimeout(10_000) { publication.await() })
        assertEquals(0, publishCallbacks)
        withTimeout(10_000) { gate.close() }
    }

    @Test
    fun `publish CAS retry rejects concurrent revoke without hanging revoke or close`() = runBlocking {
        val client = "a".repeat(64)
        val gate = GroupBunkerResponseGate("b".repeat(64), currentGeneration = { 0L })
        val siblingCorrelation = GroupBunkerResponseCorrelation("request-sibling", client, 0L)
        val targetCorrelation = GroupBunkerResponseCorrelation("request-cas-revoke", client, 0L)
        gate.authorizeReturn(siblingCorrelation)
        gate.authorizeReturn(targetCorrelation)
        gate.onResponseSigned("response-sibling", siblingCorrelation) {}
        gate.onResponseSigned("response-cas-revoke", targetCorrelation) {}

        val siblingEntered = CompletableDeferred<Unit>()
        val releaseSibling = CountDownLatch(1)
        val siblingPublication = async(Dispatchers.IO) {
            gate.publish("response-sibling", client) {
                siblingEntered.complete(Unit)
                releaseSibling.await()
            }
        }
        withTimeout(10_000) { siblingEntered.await() }

        val casEntered = CompletableDeferred<Unit>()
        val proceedCas = CountDownLatch(1)
        var triggered = false
        gate.beforePublishCasForTest = {
            if (!triggered) {
                triggered = true
                casEntered.complete(Unit)
                proceedCas.await()
            }
        }

        var targetCallbacks = 0
        val targetPublication = async(Dispatchers.IO) {
            gate.publish("response-cas-revoke", client) {
                targetCallbacks++
            }
        }
        withTimeout(10_000) { casEntered.await() }
        val revoking = async(Dispatchers.Unconfined) { gate.revoke() }
        assertFalse(revoking.isCompleted)
        proceedCas.countDown()

        assertFalse(withTimeout(10_000) { targetPublication.await() })
        assertEquals(0, targetCallbacks)

        releaseSibling.countDown()
        withTimeout(10_000) {
            siblingPublication.await()
            revoking.await()
            gate.close()
        }
    }

    @Test
    fun `revocation CAS retry notifies only handles detached by the winning swap`() = runBlocking {
        val bunkerKey = "bunker-lifecycle-cas-retry"
        val gate = GroupBunkerResponseGate("b".repeat(64), currentGeneration = { 0L })
        var revoked = 0
        assertNotNull(GroupBunkerKeyLifecycle.register(bunkerKey, gate) { revoked++ })
        val firstCas = CompletableDeferred<Unit>()
        val proceedCas = CountDownLatch(1)
        var attempts = 0
        GroupBunkerKeyLifecycle.beforeRevocationCasForTest = {
            if (attempts++ == 0) {
                firstCas.complete(Unit)
                proceedCas.await()
            }
        }
        val revoking = async(Dispatchers.IO) {
            GroupBunkerKeyLifecycle.withKeysRevoked(listOf(bunkerKey)) {}
        }

        try {
            withTimeout(10_000) { firstCas.await() }
            val replacement = assertNotNull(GroupBunkerKeyLifecycle.register(bunkerKey, gate) { revoked++ })
            proceedCas.countDown()
            withTimeout(10_000) { revoking.await() }

            assertTrue(attempts >= 2, "The registration must force the revocation CAS to retry")
            assertEquals(1, revoked)
            assertFalse(replacement.isKeyAlive())
        } finally {
            proceedCas.countDown()
            GroupBunkerKeyLifecycle.beforeRevocationCasForTest = null
            withTimeout(10_000) { revoking.await() }
        }
    }
}
