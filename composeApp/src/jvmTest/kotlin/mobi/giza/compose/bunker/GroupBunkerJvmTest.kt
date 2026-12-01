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
        val authorizer = GroupBunkerAuthorizer(expectedSecret = secret)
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

        val authorizer = GroupBunkerAuthorizer(expectedSecret = "s3cr3t")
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
        val authorizer = GroupBunkerAuthorizer(expectedSecret = "correct-secret")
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
}
