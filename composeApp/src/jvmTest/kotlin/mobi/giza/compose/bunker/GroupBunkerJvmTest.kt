package mobi.giza.compose.bunker

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestConnect
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestGetPublicKey
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestLogout
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip04Decrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip04Encrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip44Decrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip44Encrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestPing
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSign
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSwitchRelays
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponse
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponseError
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponseEvent
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponsePong
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponsePublicKey
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectURI
import com.vitorpamplona.quartz.nip46RemoteSigner.server.BunkerRequestProcessor
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import mobi.giza.compose.text.ProposedEvent

/**
 * End-to-end validation of Spike 1: a Giza 2-of-3 FROST group acting as a standard
 * NIP-46 bunker for external Nostr applications (`gitworkshop.dev`, Zapstore, NIP-98).
 *
 * Uses real FROST key shares, real Room databases for Alice and Bob, real NIP-44
 * `NostrConnectEvent` wrapping, and Quartz's real `BunkerRequestProcessor`.
 */
class GroupBunkerJvmTest {
    private val participants = 3
    private val threshold = 2

    private val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(
        thresholdSecretKey = PrivateKey(
            ByteVector32("1c0ffee0000000000000000000000000000000000000000000000000000000b2")
        ),
        nParticipants = participants,
        threshold = threshold,
    )

    private val thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex()
    private val groupSigningPubKey = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
    private val ceremonyId = "bunkerceremony".padEnd(64, '0')
    private val members = listOf("a", "b", "c").map { it.repeat(64) }
    private val hostKeys = listOf("2a", "2b", "2c").map { it.padEnd(66, '0') }

    private val alice = members[0]
    private val bob = members[1]

    private val openDbs = mutableListOf<GizaDatabase>()

    @AfterTest
    fun tearDown() {
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private data class Device(
        val owner: HexKey,
        val db: GizaDatabase,
        val room: LocalChatRoom,
        val seenPayloadIds: MutableSet<String> = mutableSetOf(),
    )

    private suspend fun createDevice(owner: HexKey): Device {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        openDbs += db
        val index = members.indexOf(owner)

        val nostrEventId = "e$owner".take(64)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = nostrEventId,
                pubKey = owner,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            )
        )
        db.profileDao().upsert(Profile(publicKey = owner, nostrEventId = nostrEventId))

        val chatRoom = ChatRoom(
            id = groupSigningPubKey,
            userPublicKey = owner,
            subject = "Civilist",
            description = SharedKeyDerivation.describe("Org admins."),
            mlsGroupState = null,
        )
        db.chatRoomDao().upsert(chatRoom)

        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = groupSigningPubKey,
                coordinatorPublicKey = alice,
                userPublicKey = owner,
                threshold = threshold,
                participantCount = participants,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeys[index],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPublicKey,
                secretShare = keyMaterial.secretShares[index].value.toHex(),
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
            )
        )
        members.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = ceremonyId,
                    participantPublicKey = member,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = hostKeys[i],
                )
            )
        }
        return Device(owner = owner, db = db, room = LocalChatRoom(chatRoom = chatRoom))
    }

    /** Delivers all newly queued FROST payloads between [devices] until quiescent. */
    private suspend fun pumpFrostPayloads(vararg devices: Device) {
        val allKinds = FrostSigningEvents.ALL.toList()
        var seq = 0
        var deliveredAny: Boolean
        do {
            deliveredAny = false
            for (sender in devices) {
                val queued = sender.db.giftWrapPayloadDao()
                    .getByChatRoomAndKinds(groupSigningPubKey, allKinds)
                    .filter { it.publicKey == sender.owner && it.id !in sender.seenPayloadIds }
                for (payload in queued) {
                    sender.seenPayloadIds += payload.id
                    val tags = payload.tags.filterNot { it.isNotEmpty() && it[0] == "p" }.toTypedArray()
                    for (recipient in devices) {
                        if (recipient.owner == sender.owner) continue
                        FrostSigningManager.processSigningPayload(
                            database = recipient.db,
                            localChatRoom = recipient.room,
                            innerEvent = Event(
                                id = ("msg${seq++}${payload.id}").take(64).padEnd(64, '0'),
                                pubKey = sender.owner,
                                createdAt = Clock.System.now().epochSeconds,
                                kind = payload.kind,
                                tags = tags,
                                content = payload.content,
                                sig = "",
                            ),
                            userPublicKey = recipient.owner,
                        )
                    }
                    deliveredAny = true
                }
            }
        } while (deliveredAny)
    }

    @Test
    fun `external NIP-46 client signs a NIP-34 Git repo announcement through a 2-of-3 FROST quorum`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = DatabaseFrostSigningRepository(aliceDev.db, this)

        val transportKeyPair = KeyPair()
        val transportSigner = NostrSignerInternal(transportKeyPair)
        val transportPubKey = transportKeyPair.pubKey.toHexKey()
        val secret = "bunker-secret-42"

        // Verify bunker URI parses cleanly via Quartz's own parser.
        val uri = GroupBunkerManager.buildBunkerUri(
            transportPubKey = transportPubKey,
            relays = listOf("wss://ephemeral.mantra.press"),
            secret = secret,
        )
        val parsedUri = checkNotNull(NostrConnectURI.parseBunker(uri)) { "Failed to parse bunker URI: $uri" }
        assertEquals(transportPubKey, parsedUri.remoteSignerPubKey)
        assertEquals(secret, parsedUri.secret)
        assertEquals(listOf("wss://ephemeral.mantra.press/"), parsedUri.relays.map { it.url })

        val sessionCreated = CompletableDeferred<String>()
        val authorizer = GroupBunkerAuthorizer(initialSecret = secret)
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(
                    localChatRoom = aliceDev.room,
                    userPublicKey = alice,
                    kind = kind,
                    tags = tags,
                    content = content,
                    createdAt = createdAt,
                )
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { id -> frostRepo.signedEvents(frostRepo.getItems(id)).firstOrNull() },
            signingTimeout = 30.seconds,
            onSessionCreated = { id, _ -> sessionCreated.complete(id) },
        )
        val processor = BunkerRequestProcessor(
            signer = groupSigner,
            relays = { emptySet() },
            authorizer = authorizer,
        )

        // External app (e.g. gitworkshop.dev) keypair + NIP-44 NostrConnectEvent round-trip.
        val externalAppSigner = NostrSignerInternal(KeyPair())
        val externalAppPubKey = externalAppSigner.pubKey

        // 1. Connect with valid secret -> ack.
        val connectResp = processor.process(
            externalAppPubKey,
            BunkerRequestConnect(id = "req-connect", remoteKey = transportPubKey, secret = secret),
        )
        assertEquals(BunkerRequestProcessor.ACK, connectResp.result)
        assertNull(connectResp.error)

        // 2. Ping & get_public_key -> returns derived FROST group pubkey (NOT transport key).
        assertIs<BunkerResponsePong>(processor.process(externalAppPubKey, BunkerRequestPing(id = "req-ping")))
        val pkResp = assertIs<BunkerResponsePublicKey>(
            processor.process(externalAppPubKey, BunkerRequestGetPublicKey(id = "req-pk"))
        )
        assertEquals(groupSigningPubKey, pkResp.pubkey)
        assertNotEquals(transportPubKey, pkResp.pubkey)

        // 3. Wrap a NIP-34 Git repository announcement sign_event in real NIP-44 NostrConnectEvent.
        val repoTemplate = EventTemplate<Event>(
            createdAt = Clock.System.now().epochSeconds,
            kind = 30617,
            tags = arrayOf(
                arrayOf("d", "civilist-desktop"),
                arrayOf("name", "Civilist Desktop"),
                arrayOf("description", "Threshold-governed organization workspace"),
            ),
            content = "",
        )
        val wireRequest = NostrConnectEvent.create(
            BunkerRequestSign(id = "req-sign-git", event = repoTemplate),
            transportPubKey,
            externalAppSigner,
        )
        val unwrappedReq = assertIs<BunkerRequestSign>(wireRequest.decryptMessage(transportSigner))

        // Start processing in background; it must suspend until 2-of-3 humans approve.
        val responseDeferred = async(Dispatchers.IO) {
            processor.process(externalAppPubKey, unwrappedReq)
        }

        val sessionId = sessionCreated.await()
        val initialAliceSession = aliceDev.db.frostSigningSessionDao().getSessionById(sessionId)
        assertNull(
            initialAliceSession?.signApprovedAt,
            "Host admin must NOT be auto-approved for external NIP-46 requests",
        )
        assertFalse(responseDeferred.isCompleted, "Signature must not complete before quorum approval")

        // Verify ProposedEvent renders a clear human-readable approval prompt for admins.
        val proposedItems = frostRepo.getItems(sessionId)
        val preview = frostRepo.unsignedEvents(proposedItems).single()
        val summary = ProposedEvent.summarize(preview)
        assertEquals("Git repository announcement (NIP-34)", summary.label)
        assertTrue(summary.detail.contains("Civilist Desktop"))

        // Deliver proposal to Bob, then both Alice and Bob explicitly approve (2-of-3 quorum).
        pumpFrostPayloads(aliceDev, bobDev)
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId)
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId)
        pumpFrostPayloads(aliceDev, bobDev)

        val signResp = assertIs<BunkerResponseEvent>(responseDeferred.await())

        // Wrap and unwrap response back to the external app via real NIP-44 NostrConnectEvent.
        val wireResponse = NostrConnectEvent.create(signResp, externalAppPubKey, transportSigner)
        val clientReceived = assertIs<BunkerResponse>(wireResponse.decryptMessage(externalAppSigner))
        assertNull(clientReceived.error)
        val signedEvent = Event.fromJson(clientReceived.result!!)
        assertEquals(30617, signedEvent.kind)
        assertEquals(groupSigningPubKey, signedEvent.pubKey)
        assertTrue(signedEvent.verify(), "Returned FROST threshold signature must verify as valid BIP-340 Schnorr")
    }

    @Test
    fun `quorum decline propagates cleanly back to the external NIP-46 client as an error`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = DatabaseFrostSigningRepository(aliceDev.db, this)
        val sessionCreated = CompletableDeferred<String>()

        val authorizer = GroupBunkerAuthorizer(initialSecret = "s3cr3t")
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(aliceDev.room, alice, kind, tags, content, createdAt)
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { id -> frostRepo.signedEvents(frostRepo.getItems(id)).firstOrNull() },
            signingTimeout = 30.seconds,
            onSessionCreated = { id, _ -> sessionCreated.complete(id) },
        )
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)
        val appPubKey = KeyPair().pubKey.toHexKey()

        processor.process(appPubKey, BunkerRequestConnect(id = "c1", remoteKey = groupSigningPubKey, secret = "s3cr3t"))

        val nip98Template = EventTemplate<Event>(
            createdAt = Clock.System.now().epochSeconds,
            kind = 27235,
            tags = arrayOf(
                arrayOf("u", "https://agents.civil.ist/v1/hermes"),
                arrayOf("method", "POST"),
            ),
            content = "",
        )
        val responseDeferred = async(Dispatchers.IO) {
            processor.process(appPubKey, BunkerRequestSign(id = "s1", event = nip98Template))
        }

        val sessionId = sessionCreated.await()
        pumpFrostPayloads(aliceDev, bobDev)

        // Two declines in a 2-of-3 group abandon the session -> FAILED.
        FrostSigningManager.decline(aliceDev.db, aliceDev.room, sessionId)
        FrostSigningManager.decline(bobDev.db, bobDev.room, sessionId)
        pumpFrostPayloads(aliceDev, bobDev)

        val response = assertIs<BunkerResponseError>(responseDeferred.await())
        assertTrue(!response.error.isNullOrBlank())
    }

    @Test
    fun `bad pairing secret, ECDH methods, and internal Giza kinds are rejected fail-closed`() = runBlocking {
        val aliceDev = createDevice(alice)
        val frostRepo = DatabaseFrostSigningRepository(aliceDev.db, this)
        val authorizer = GroupBunkerAuthorizer(initialSecret = "correct-secret")
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(aliceDev.room, alice, kind, tags, content, createdAt)
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { id -> frostRepo.signedEvents(frostRepo.getItems(id)).firstOrNull() },
        )
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)
        val appPubKey = KeyPair().pubKey.toHexKey()

        // 1. Pre-connect switch_relays (as sent by nak/go-nostr) is answered without pairing
        // the client, and wrong/missing secrets are rejected fail-closed.
        val preSwitch = processor.process(appPubKey, BunkerRequestSwitchRelays(id = "pre-connect-switch"))
        assertEquals("pre-connect-switch", preSwitch.id)
        assertFalse(authorizer.isPaired(appPubKey))
        assertIs<BunkerResponseError>(
            processor.process(appPubKey, BunkerRequestConnect(id = "bad1", remoteKey = groupSigningPubKey, secret = "wrong"))
        )
        assertIs<BunkerResponseError>(
            processor.process(appPubKey, BunkerRequestConnect(id = "bad2", remoteKey = groupSigningPubKey, secret = null))
        )
        assertFalse(authorizer.isPaired(appPubKey))

        // Pair properly for subsequent policy checks.
        val ok = processor.process(
            appPubKey,
            BunkerRequestConnect(id = "ok", remoteKey = groupSigningPubKey, secret = "correct-secret"),
        )
        assertEquals(BunkerRequestProcessor.ACK, ok.result)
        assertTrue(authorizer.isPaired(appPubKey))

        // 2. All ECDH methods refused unconditionally.
        val peer = KeyPair().pubKey.toHexKey()
        assertIs<BunkerResponseError>(processor.process(appPubKey, BunkerRequestNip44Encrypt(id = "e1", pubKey = peer, message = "hi")))
        assertIs<BunkerResponseError>(processor.process(appPubKey, BunkerRequestNip44Decrypt(id = "e2", pubKey = peer, ciphertext = "ct")))
        assertIs<BunkerResponseError>(processor.process(appPubKey, BunkerRequestNip04Encrypt(id = "e3", pubKey = peer, message = "hi")))
        assertIs<BunkerResponseError>(processor.process(appPubKey, BunkerRequestNip04Decrypt(id = "e4", pubKey = peer, ciphertext = "ct")))

        // 3. Internal Giza protocol kinds blocked before opening any FROST session.
        val forbiddenKinds = listOf(
            GovernanceStatementEvent.KIND,
            GroupKeyStateEvent.KIND,
            SubgroupBirthCertificateEvent.KIND,
            ConfederationKinds.PROPOSAL,
            ConfederationKinds.CHARTER,
            InboxAnnouncement.KEY_KIND,
            RetiredKinds.WALLET.first,
            DkgRitualEvents.PROPOSAL,
            FrostSigningEvents.PROPOSAL,
            NostrConnectEvent.KIND,
            445,
        )
        for (kind in forbiddenKinds) {
            val resp = processor.process(
                appPubKey,
                BunkerRequestSign(
                    id = "forbid-$kind",
                    event = EventTemplate<Event>(
                        createdAt = Clock.System.now().epochSeconds,
                        kind = kind,
                        tags = emptyArray(),
                        content = "malicious",
                    ),
                ),
            )
            assertIs<BunkerResponseError>(resp, "Expected kind $kind to be rejected by GroupBunkerPolicy")
        }

        // Confirm zero FROST sessions were ever created for any blocked kind.
        delay(50)
        assertEquals(0, aliceDev.db.frostSigningSessionDao().getSessionsForChatRoom(groupSigningPubKey).size)
    }

    @Test
    fun `pairing secret rotates after each new client while paired clients keep reconnecting`() = runBlocking {
        var nextSecretIdx = 0
        val generated = listOf("rotated-secret-1", "rotated-secret-2")
        val rotatedCallbacks = mutableListOf<String>()

        val authorizer = GroupBunkerAuthorizer(
            initialSecret = "initial-secret",
            secretGenerator = { generated[nextSecretIdx++] },
            onSecretRotated = { rotatedCallbacks += it },
        )
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { _, _, _, _ -> null },
            observeSession = { kotlinx.coroutines.flow.emptyFlow() },
            loadSignedEvent = { null },
        )
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)

        val clientA = KeyPair().pubKey.toHexKey()
        val clientB = KeyPair().pubKey.toHexKey()

        // Client A pairs with initial-secret -> secret rotates immediately.
        val respA = processor.process(
            clientA,
            BunkerRequestConnect(id = "a1", remoteKey = groupSigningPubKey, secret = "initial-secret"),
        )
        assertEquals(BunkerRequestProcessor.ACK, respA.result)
        assertEquals(listOf("rotated-secret-1"), rotatedCallbacks)
        assertEquals("rotated-secret-1", authorizer.currentPairingSecret())

        // Reusing the old secret for a second client B must fail.
        assertIs<BunkerResponseError>(
            processor.process(
                clientB,
                BunkerRequestConnect(id = "b-stale", remoteKey = groupSigningPubKey, secret = "initial-secret"),
            ),
        )
        assertFalse(authorizer.isPaired(clientB))

        // Client A (already paired) can reconnect without needing the rotated secret.
        val reconnectA = processor.process(
            clientA,
            BunkerRequestConnect(id = "a2", remoteKey = groupSigningPubKey, secret = null),
        )
        assertEquals(BunkerRequestProcessor.ACK, reconnectA.result)

        // Client B succeeds with the rotated secret, which rotates again.
        val respB = processor.process(
            clientB,
            BunkerRequestConnect(id = "b-fresh", remoteKey = groupSigningPubKey, secret = "rotated-secret-1"),
        )
        assertEquals(BunkerRequestProcessor.ACK, respB.result)
        assertTrue(authorizer.isPaired(clientB))
        assertEquals(listOf("rotated-secret-1", "rotated-secret-2"), rotatedCallbacks)
    }

    @Test
    fun `created_at drift bounds reject far-future and far-past signing templates`() {
        val now = 1_765_000_000L
        assertIs<GroupBunkerPolicy.Decision.Allowed>(
            GroupBunkerPolicy.validate(
                kind = 30617,
                tags = emptyArray(),
                content = "",
                createdAt = now,
                nowEpochSeconds = now,
            ),
        )
        assertIs<GroupBunkerPolicy.Decision.Refused>(
            GroupBunkerPolicy.validate(
                kind = 30617,
                tags = emptyArray(),
                content = "",
                createdAt = now + GroupBunkerPolicy.MAX_FUTURE_DRIFT_SECONDS + 1L,
                nowEpochSeconds = now,
            ),
        )
        assertIs<GroupBunkerPolicy.Decision.Refused>(
            GroupBunkerPolicy.validate(
                kind = 30617,
                tags = emptyArray(),
                content = "",
                createdAt = now - GroupBunkerPolicy.MAX_PAST_DRIFT_SECONDS - 1L,
                nowEpochSeconds = now,
            ),
        )
        assertIs<GroupBunkerPolicy.Decision.Refused>(
            GroupBunkerPolicy.validate(
                kind = 1,
                tags = emptyArray(),
                content = "hi",
                createdAt = 0L,
                nowEpochSeconds = now,
            ),
        )
    }

    @Test
    fun `per-client sign rate limiter bounds proposals and resets after window`() = runBlocking {
        var fakeNowMs = 1_765_000_000_000L
        val authorizer = GroupBunkerAuthorizer(
            initialSecret = "s",
            rotateSecretOnPair = false,
            maxSignRequestsPerWindow = 2,
            rateLimitWindowMs = 60_000L,
            nowMillis = { fakeNowMs },
        )
        val clientA = KeyPair().pubKey.toHexKey()
        val clientB = KeyPair().pubKey.toHexKey()

        authorizer.onConnect(clientA, BunkerRequestConnect(id = "cA", remoteKey = groupSigningPubKey, secret = "s"))
        authorizer.onConnect(clientB, BunkerRequestConnect(id = "cB", remoteKey = groupSigningPubKey, secret = "s"))

        fun signReq(id: String) = BunkerRequestSign(
            id = id,
            event = EventTemplate<Event>(
                createdAt = fakeNowMs / 1000L,
                kind = 1,
                tags = emptyArray(),
                content = "hello",
            ),
        )

        assertTrue(authorizer.authorize(clientA, signReq("s1")))
        assertTrue(authorizer.authorize(clientA, signReq("s2")))
        assertFalse(authorizer.authorize(clientA, signReq("s3")), "Third request in window must be rate-limited")

        // Independent per-client budget for client B.
        assertTrue(authorizer.authorize(clientB, signReq("b1")))

        // Advance past window -> client A budget recovers.
        fakeNowMs += 61_000L
        assertTrue(authorizer.authorize(clientA, signReq("s4")))
    }

    @Test
    fun `concurrent session cap and post-quorum revocation fail closed`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = DatabaseFrostSigningRepository(aliceDev.db, this)

        var authorized = true
        val firstSessionId = CompletableDeferred<String>()

        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(aliceDev.room, alice, kind, tags, content, createdAt)
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { id -> frostRepo.signedEvents(frostRepo.getItems(id)).firstOrNull() },
            signingTimeout = 30.seconds,
            maxConcurrentSessions = 1,
            isStillAuthorized = { authorized },
            onSessionCreated = { id, _ -> firstSessionId.complete(id) },
        )
        val authorizer = GroupBunkerAuthorizer(initialSecret = "s", rotateSecretOnPair = false)
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)
        val appPubKey = KeyPair().pubKey.toHexKey()
        processor.process(appPubKey, BunkerRequestConnect(id = "c1", remoteKey = groupSigningPubKey, secret = "s"))

        val template1 = EventTemplate<Event>(
            createdAt = Clock.System.now().epochSeconds,
            kind = 1,
            tags = emptyArray(),
            content = "first",
        )
        val template2 = EventTemplate<Event>(
            createdAt = Clock.System.now().epochSeconds,
            kind = 1,
            tags = emptyArray(),
            content = "second",
        )

        val firstDeferred = async(Dispatchers.IO) {
            processor.process(appPubKey, BunkerRequestSign(id = "s1", event = template1))
        }
        val sessionId = firstSessionId.await()

        // Second concurrent sign request must fail closed while maxConcurrentSessions=1 is occupied.
        val overflowResp = processor.process(appPubKey, BunkerRequestSign(id = "s2", event = template2))
        assertIs<BunkerResponseError>(overflowResp)
        assertEquals(1, aliceDev.db.frostSigningSessionDao().getSessionsForChatRoom(groupSigningPubKey).size)

        // Revoke authorization mid-ceremony BEFORE quorum finishes.
        authorized = false
        pumpFrostPayloads(aliceDev, bobDev)
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId)
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId)
        pumpFrostPayloads(aliceDev, bobDev)

        val revokedResp = assertIs<BunkerResponseError>(firstDeferred.await())
        assertTrue(revokedResp.error?.contains("revoked", ignoreCase = true) == true)
    }

    @Test
    fun `bunker relay validator rejects plaintext, private IPs, userinfo, and excess relays`() {
        assertTrue(
            GroupBunkerManager.validateBunkerRelays(
                listOf("wss://relay.twentyone.ist", "wss://ephemeral.mantra.press"),
            ).isSuccess,
        )

        val rejected = listOf(
            listOf("ws://relay.twentyone.ist"),
            listOf("wss://localhost:8080"),
            listOf("wss://127.0.0.1:7777"),
            listOf("wss://10.0.0.5"),
            listOf("wss://169.254.169.254"),
            listOf("wss://172.16.0.1"),
            listOf("wss://192.168.1.10"),
            listOf("wss://100.64.0.1"),
            listOf("wss://[::1]:8080"),
            listOf("wss://[fc00::1]"),
            listOf("wss://[fe80::1]"),
            listOf("wss://[::ffff:127.0.0.1]"),
            listOf("wss://127.1"),
            listOf("wss://2130706433"),
            listOf("wss://0x7f.0.0.1"),
            listOf("wss://0177.0.0.1"),
            listOf("wss://nas"),
            listOf("wss://host.docker.internal"),
            listOf("wss://metadata.google.internal"),
            listOf("wss://user@relay.twentyone.ist"),
            listOf("wss://a.example", "wss://b.example", "wss://c.example", "wss://d.example", "wss://e.example", "wss://f.example"),
        )
        for (candidate in rejected) {
            assertTrue(
                GroupBunkerManager.validateBunkerRelays(candidate).isFailure,
                "Expected relay list $candidate to be rejected",
            )
        }

        // Explicit test opt-in allows loopback ws:// relays for hermetic tests.
        assertTrue(
            GroupBunkerManager.validateBunkerRelays(
                listOf("ws://127.0.0.1:7777"),
                allowInsecureForTest = true,
            ).isSuccess,
        )
    }

    @Test
    fun `BunkerSanitizer and ProposedEvent strip control chars and bidi overrides from external events`() {
        assertEquals("safe-name", BunkerSanitizer.clean("  safe\u202E-\u001B\nname  "))
        assertEquals("ab", BunkerSanitizer.cleanBound("a\u202Eb\u2066c", 2))

        val hostileRepo = Event(
            id = "1".repeat(64),
            pubKey = "2".repeat(64),
            createdAt = 1_765_000_000L,
            kind = 30617,
            tags = arrayOf(
                arrayOf("name", "civilist\u202E-evil\nline2"),
                arrayOf("description", "desc\u001B[2J\u200Fclean"),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val summary = ProposedEvent.summarize(hostileRepo)
        assertEquals("Git repository announcement (NIP-34)", summary.label)
        assertFalse(summary.detail.contains('\u202E'))
        assertFalse(summary.detail.contains('\u001B'))
        assertFalse(summary.detail.contains('\n'))
        assertTrue(summary.detail.contains("civilist-evilline2"))

        // Unhandled fallback kinds (e.g. kind:30023), kind:1 posts, and kind:0 profiles must
        // also sanitize and bound client-supplied content before reaching approval prompts.
        val longHostile = "prefix\u202E-\u001B\n" + "x".repeat(300)
        val fallbackSummary = ProposedEvent.summarize(
            Event(
                id = "1".repeat(64),
                pubKey = "2".repeat(64),
                createdAt = 1_765_000_000L,
                kind = 30023,
                tags = emptyArray(),
                content = longHostile,
                sig = "0".repeat(128),
            ),
        )
        assertEquals("Event of kind 30023", fallbackSummary.label)
        assertFalse(fallbackSummary.detail.contains('\u202E'))
        assertFalse(fallbackSummary.detail.contains('\u001B'))
        assertFalse(fallbackSummary.detail.contains('\n'))
        assertTrue(fallbackSummary.detail.length <= 240)
        assertTrue(fallbackSummary.detail.startsWith("prefix-"))

        val postSummary = ProposedEvent.summarize(
            Event(
                id = "1".repeat(64),
                pubKey = "2".repeat(64),
                createdAt = 1_765_000_000L,
                kind = 1,
                tags = emptyArray(),
                content = longHostile,
                sig = "0".repeat(128),
            ),
        )
        assertEquals("Post", postSummary.label)
        assertFalse(postSummary.detail.contains('\u202E'))
        assertFalse(postSummary.detail.contains('\n'))
        assertTrue(postSummary.detail.length <= 240)

        val profileSummary = ProposedEvent.summarize(
            Event(
                id = "1".repeat(64),
                pubKey = "2".repeat(64),
                createdAt = 1_765_000_000L,
                kind = 0,
                tags = emptyArray(),
                content = """{"name":"org\u202E-bad\nname","about":"bio\u001B[2J"}""",
                sig = "0".repeat(128),
            ),
        )
        assertEquals("Nostr profile", profileSummary.label)
        assertFalse(profileSummary.detail.contains('\u202E'))
        assertFalse(profileSummary.detail.contains('\u001B'))
        assertFalse(profileSummary.detail.contains('\n'))

        // ActiveGroupBunker.toString() must redact the pairing secret (H3 secret-logging hygiene).
        val secretCanary = "top-secret-pairing-token-999"
        val active = ActiveGroupBunker(
            chatRoomId = groupSigningPubKey,
            groupSigningPubKey = groupSigningPubKey,
            transportPublicKey = "3".repeat(64),
            bunkerUri = GroupBunkerManager.buildBunkerUri(
                transportPubKey = "3".repeat(64),
                relays = listOf("wss://relay.twentyone.ist"),
                secret = secretCanary,
            ),
            relays = listOf("wss://relay.twentyone.ist"),
        )
        assertFalse(active.toString().contains(secretCanary))
    }

    @Test
    fun `revoking one paired client mid-quorum rejects its signature even when another client stays paired`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = DatabaseFrostSigningRepository(aliceDev.db, this)
        val sessionCreated = CompletableDeferred<String>()

        val authorizer = GroupBunkerAuthorizer(initialSecret = "s", rotateSecretOnPair = false)
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(aliceDev.room, alice, kind, tags, content, createdAt)
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { id -> frostRepo.signedEvents(frostRepo.getItems(id)).firstOrNull() },
            signingTimeout = 30.seconds,
            resolveRequester = { createdAt, kind, tags, content ->
                authorizer.consumePendingSignClient(
                    createdAt = createdAt,
                    kind = kind,
                    tags = tags,
                    content = content,
                )
            },
            isStillAuthorized = { requester ->
                requester != null && authorizer.isPaired(requester)
            },
            onSessionCreated = { id, _ -> sessionCreated.complete(id) },
        )
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)

        val clientA = KeyPair().pubKey.toHexKey()
        val clientB = KeyPair().pubKey.toHexKey()
        assertEquals(
            BunkerRequestProcessor.ACK,
            processor.process(clientA, BunkerRequestConnect(id = "cA", remoteKey = groupSigningPubKey, secret = "s")).result,
        )
        assertEquals(
            BunkerRequestProcessor.ACK,
            processor.process(clientB, BunkerRequestConnect(id = "cB", remoteKey = groupSigningPubKey, secret = "s")).result,
        )

        val deferredA = async(Dispatchers.IO) {
            processor.process(
                clientA,
                BunkerRequestSign(
                    id = "sign-a",
                    event = EventTemplate<Event>(
                        createdAt = Clock.System.now().epochSeconds,
                        kind = 30023,
                        tags = emptyArray(),
                        content = "client A request",
                    ),
                ),
            )
        }
        val sessionId = withTimeout(10.seconds) {
            kotlinx.coroutines.selects.select {
                sessionCreated.onAwait { it }
                deferredA.onAwait { early ->
                    throw AssertionError("Signing returned early before session creation: ${(early as? BunkerResponseError)?.error ?: early}")
                }
            }
        }

        // Client A logs out mid-quorum while client B remains paired (`hasPairedClients()` is still true).
        processor.process(clientA, BunkerRequestLogout(id = "logout-a"))
        assertFalse(authorizer.isPaired(clientA))
        assertTrue(authorizer.isPaired(clientB))
        assertTrue(authorizer.hasPairedClients())

        // Quorum approves and completes; client A must NOT receive the signed event.
        pumpFrostPayloads(aliceDev, bobDev)
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId)
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId)
        pumpFrostPayloads(aliceDev, bobDev)

        val respA = assertIs<BunkerResponseError>(deferredA.await())
        assertTrue(respA.error?.contains("revoked", ignoreCase = true) == true)

        // Client B stays paired and functional.
        assertIs<BunkerResponsePong>(processor.process(clientB, BunkerRequestPing(id = "ping-b")))
        val pkB = assertIs<BunkerResponsePublicKey>(
            processor.process(clientB, BunkerRequestGetPublicKey(id = "pk-b")),
        )
        assertEquals(groupSigningPubKey, pkB.pubkey)
    }
}
