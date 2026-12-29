package mobi.giza.compose.bunker

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequest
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
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.XonlyPublicKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.ProtocolRetention
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.text.ProposedEvent
import okio.Path.Companion.toPath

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
    private val carol = members[2]

    private val openDbs = mutableListOf<GizaDatabase>()

    @AfterTest
    fun tearDown() {
        FrostSigningManager.applySignaturesInterceptorForTest = null
        openDbs.forEach { it.close() }
        openDbs.clear()
        prefsDirs.forEach { it.deleteRecursively() }
        prefsDirs.clear()
    }

    private val prefsDirs = mutableListOf<File>()

    /**
     * A signing repository reading as [device]'s profile, which is what the app's reads as: its
     * active identity (docs/two-profiles-in-one-group.md, D3). Without one it reads no rows.
     */
    private fun frostRepository(device: Device, scope: CoroutineScope): DatabaseFrostSigningRepository {
        val prefsDir = createTempDirectory("group-bunker-prefs").toFile().also { prefsDirs += it }
        val identity = Identity.readOnly(
            id = XonlyPublicKey(ByteVector32(device.publicKey)).toWalletId(),
            nostrPublicKey = device.publicKey,
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("u.preferences_pb").path.toPath() }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("i.preferences_pb").path.toPath() }),
        )
        return DatabaseFrostSigningRepository(device.db, scope, MutableStateFlow<Identity?>(identity))
    }

    private data class Device(
        val owner: HexKey,
        val db: GizaDatabase,
        val room: LocalChatRoom,
        val seenPayloadIds: MutableSet<String> = mutableSetOf(),
    ) {
        /** The profile on this device: whose session and ceremony rows it holds. */
        val publicKey: HexKey get() = owner
    }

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
                    userPublicKey = owner,
                    participantPublicKey = member,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = hostKeys[i],
                )
            )
        }
        return Device(owner = owner, db = db, room = LocalChatRoom(chatRoom = chatRoom))
    }

    private suspend fun deliverKinds(
        sender: Device,
        recipients: List<Device>,
        kinds: List<Int>,
        seqStart: Int = 100,
        transformContent: (String) -> String = { it },
    ): Int {
        var seq = seqStart
        val queued = sender.db.giftWrapPayloadDao()
            .getByChatRoomAndKinds(groupSigningPubKey, kinds)
            .filter { it.publicKey == sender.owner && it.id !in sender.seenPayloadIds }
        for (payload in queued) {
            sender.seenPayloadIds += payload.id
            val tags = payload.tags.filterNot { it.isNotEmpty() && it[0] == "p" }.toTypedArray()
            for (recipient in recipients) {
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
                        content = transformContent(payload.content),
                        sig = "",
                    ),
                    userPublicKey = recipient.owner,
                )
            }
        }
        return seq
    }

    private suspend fun deleteQueuedKind(device: Device, kind: Int) {
        device.db.useWriterConnection { conn ->
            conn.usePrepared("DELETE FROM GiftWrapPayload WHERE kind = $kind") { it.step() }
        }
    }

    private suspend fun deleteMarker(device: Device, sessionId: String, kind: Int) {
        device.db.useWriterConnection { conn ->
            conn.usePrepared("DELETE FROM FrostSignerMessage WHERE sessionId = '$sessionId' AND kind = $kind") { it.step() }
        }
    }

    private data class PreparedSignatureDelivery(
        val sender: Device,
        val recipient: Device,
        val recipientRepository: DatabaseFrostSigningRepository,
        val sessionId: String,
        val payload: GiftWrapPayload,
    )

    private suspend fun prepareSignatureDelivery(
        scope: CoroutineScope,
        content: String,
    ): PreparedSignatureDelivery {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val aliceRepository = frostRepository(aliceDev, scope)
        val bobRepository = frostRepository(bobDev, scope)
        val session = checkNotNull(
            aliceRepository.proposeExternalSigning(
                aliceDev.room,
                alice,
                30_023,
                emptyArray(),
                content,
                Clock.System.now().epochSeconds,
            )
        )
        deliverKinds(aliceDev, listOf(bobDev), listOf(FrostSigningEvents.PROPOSAL))
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, session.id, aliceDev.publicKey)
        FrostSigningManager.approve(bobDev.db, bobDev.room, session.id, bobDev.publicKey)
        deliverKinds(bobDev, listOf(aliceDev), listOf(FrostSigningEvents.NONCE), seqStart = 200)
        deliverKinds(aliceDev, listOf(bobDev), listOf(FrostSigningEvents.SIGNER_SET), seqStart = 300)
        deliverKinds(bobDev, listOf(aliceDev), listOf(FrostSigningEvents.PARTIAL_SIGNATURE), seqStart = 400)
        val payload = aliceDev.db.giftWrapPayloadDao()
            .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE))
            .single { FrostSigningEvents.parseSessionId(it.tags) == session.id }
        assertEquals(
            FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
            bobDev.db.frostSigningSessionDao().getSessionById(session.id, bobDev.publicKey)?.stage,
        )
        assertTrue(bobDev.db.frostSigningSessionDao().getItems(session.id, bobDev.publicKey).none { it.isSigned() })
        return PreparedSignatureDelivery(aliceDev, bobDev, bobRepository, session.id, payload)
    }

    private suspend fun deliverSignature(
        prepared: PreparedSignatureDelivery,
        eventId: String,
        content: String,
    ) {
        FrostSigningManager.processSigningPayload(
            database = prepared.recipient.db,
            localChatRoom = prepared.recipient.room,
            innerEvent = Event(
                id = eventId,
                pubKey = prepared.sender.owner,
                createdAt = prepared.payload.createdAt.epochSeconds,
                kind = prepared.payload.kind,
                tags = prepared.payload.tags.filterNot { it.isNotEmpty() && it[0] == "p" }.toTypedArray(),
                content = content,
                sig = "",
            ),
            userPublicKey = prepared.recipient.owner,
        )
    }

    private suspend fun blockFailureBroadcast(device: Device, sessionId: String, reason: String) {
        val session = checkNotNull(device.db.frostSigningSessionDao().getSessionById(sessionId, device.publicKey))
        val store = DisappearingSettingsStore(device.db)
        val baseTags = FrostSigningEvents.assembleTags(sessionId = sessionId, generation = session.generation)
        val firstCreatedAt = Clock.System.now().epochSeconds
        for (createdAt in firstCreatedAt..firstCreatedAt + 8) {
            val tags = store.stamp(
                device.room.chatRoom.id,
                device.owner,
                FrostSigningEvents.FAILURE,
                createdAt,
                baseTags,
            )
            device.db.giftWrapPayloadDao().upsert(
                GiftWrapPayload(
                    id = EventHasher.hashId(device.owner, createdAt, FrostSigningEvents.FAILURE, tags, reason),
                    publicKey = device.owner,
                    chatRoomId = device.room.chatRoom.id,
                    kind = FrostSigningEvents.FAILURE,
                    tags = tags,
                    content = reason,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                )
            )
        }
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
        val frostRepo = frostRepository(aliceDev, this)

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
        val initialAliceSession = aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)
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
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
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

        val wrongRoom = LocalChatRoom(aliceDev.room.chatRoom.copy(id = "f".repeat(64)))
        assertFalse(frostRepo.abortExternalSigning(wrongRoom, sessionId, "cross-room abort"))
        assertFalse(frostRepo.abortExternalSigning(aliceDev.room, sessionId, "late client timeout"))
        assertEquals(FrostSigningStage.COMPLETE, aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)?.stage)
        assertTrue(aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(
            groupSigningPubKey,
            listOf(FrostSigningEvents.FAILURE),
        ).isEmpty())
        assertEquals(signedEvent.id, frostRepo.signedEvents(frostRepo.getItems(sessionId)).single().id)
    }

    @Test
    fun `quorum decline propagates cleanly back to the external NIP-46 client as an error`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = frostRepository(aliceDev, this)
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
        FrostSigningManager.decline(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        FrostSigningManager.decline(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
        pumpFrostPayloads(aliceDev, bobDev)

        val response = assertIs<BunkerResponseError>(responseDeferred.await())
        assertTrue(!response.error.isNullOrBlank())
    }

    @Test
    fun `bad pairing secret, ECDH methods, and internal Giza kinds are rejected fail-closed`() = runBlocking {
        val aliceDev = createDevice(alice)
        val frostRepo = frostRepository(aliceDev, this)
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
            InboxAnnouncement.RELAYS_KIND,
            InboxKeyRitualEvents.PROPOSAL,
            InboxKeyRitualEvents.CERTIFICATE,
            GroupEcdhEvents.PARTIALS,
            GroupEcdhEvents.FAILURE,
            ChatEvent.KIND,
            KeyPackageEvent.KIND,
            MarmotAppEvent.KIND_SYSTEM,
            MarmotAppEvent.KIND_EDIT,
            RetiredKinds.WALLET.first,
            DkgRitualEvents.PROPOSAL,
            FrostSigningEvents.PROPOSAL,
            NostrConnectEvent.KIND,
            445,
            31980,
            31981,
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
            assertNull(
                frostRepo.proposeExternalSigning(
                    localChatRoom = aliceDev.room,
                    userPublicKey = alice,
                    kind = kind,
                    tags = emptyArray(),
                    content = "malicious",
                    createdAt = Clock.System.now().epochSeconds,
                ),
                "proposeExternalSigning must fail closed on blocked kind $kind",
            )
        }

        // Confirm zero FROST sessions were ever created for any blocked kind.
        delay(50)
        assertEquals(0, aliceDev.db.frostSigningSessionDao().getSessionsForChatRoom(groupSigningPubKey, aliceDev.publicKey).size)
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
    fun `a stored secret's kinds are never signed for an outside app`() {
        val now = 1_765_000_000L
        mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.ALL.forEach { kind ->
            assertIs<GroupBunkerPolicy.Decision.Refused>(
                GroupBunkerPolicy.validate(kind = kind, tags = emptyArray(), content = "{}", createdAt = now, nowEpochSeconds = now),
                "kind $kind",
            )
        }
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
    fun `invalid kinds and oversized tags are refused before any FROST state is persisted`() = runBlocking {
        val aliceDev = createDevice(alice)
        val frostRepo = frostRepository(aliceDev, this)
        val authorizer = GroupBunkerAuthorizer(initialSecret = "s", rotateSecretOnPair = false)
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(aliceDev.room, alice, kind, tags, content, createdAt)
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { null },
        )
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)
        val client = KeyPair().pubKey.toHexKey()
        processor.process(client, BunkerRequestConnect(id = "connect", remoteKey = groupSigningPubKey, secret = "s"))

        val now = Clock.System.now().epochSeconds
        val oversizedElement = "é".repeat(GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES / 2) + "x"
        val maxElement = "x".repeat(GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES)
        val exactTotal = Array(GroupBunkerPolicy.MAX_TOTAL_TAG_BYTES / GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES) {
            arrayOf(maxElement)
        }
        val rejectedTemplates = listOf(-1, 65_536, Int.MAX_VALUE).map { kind ->
            EventTemplate<Event>(createdAt = now, kind = kind, tags = emptyArray(), content = "bad kind")
        } + listOf(
            EventTemplate<Event>(
                createdAt = now,
                kind = 30_023,
                tags = arrayOf(arrayOf(oversizedElement)),
                content = "oversized element",
            ),
            EventTemplate<Event>(
                createdAt = now,
                kind = 30_023,
                tags = exactTotal + arrayOf("x"),
                content = "oversized aggregate",
            ),
        )

        rejectedTemplates.forEachIndexed { index, template ->
            assertIs<BunkerResponseError>(
                processor.process(client, BunkerRequestSign(id = "rejected-$index", event = template)),
                "request $index must be rejected",
            )
        }
        assertEquals(0, aliceDev.db.frostSigningSessionDao().getSessionsForChatRoom(groupSigningPubKey, aliceDev.publicKey).size)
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
    fun `repeated bunker timeouts terminally fail ceremonies and late approvals cannot sign`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = frostRepository(aliceDev, this)
        val createdSessions = Channel<String>(Channel.UNLIMITED)
        val authorizer = GroupBunkerAuthorizer(initialSecret = "s", rotateSecretOnPair = false)
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(aliceDev.room, alice, kind, tags, content, createdAt)
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { id -> frostRepo.signedEvents(frostRepo.getItems(id)).firstOrNull() },
            signingTimeout = 200.milliseconds,
            abortExternalSigning = { id, reason -> frostRepo.abortExternalSigning(aliceDev.room, id, reason) },
            onSessionCreated = { id, _ -> createdSessions.trySend(id) },
        )
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)
        val client = KeyPair().pubKey.toHexKey()
        processor.process(client, BunkerRequestConnect(id = "connect", remoteKey = groupSigningPubKey, secret = "s"))
        val sessionIds = mutableListOf<String>()

        repeat(3) { index ->
            val response = async(Dispatchers.IO) {
                processor.process(
                    client,
                    BunkerRequestSign(
                        id = "timeout-$index",
                        event = EventTemplate<Event>(
                            createdAt = Clock.System.now().epochSeconds,
                            kind = 30_023,
                            tags = emptyArray(),
                            content = "request left unanswered $index",
                        ),
                    ),
                )
            }
            val sessionId = withTimeout(10.seconds) { createdSessions.receive() }
            sessionIds += sessionId
            if (index == 0) {
                val wrongRoom = LocalChatRoom(aliceDev.room.chatRoom.copy(id = "f".repeat(64)))
                assertFalse(frostRepo.abortExternalSigning(wrongRoom, sessionId, "cross-room abort"))
                assertTrue(aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)?.stage != FrostSigningStage.FAILED)
            }
            pumpFrostPayloads(aliceDev, bobDev)
            val error = assertIs<BunkerResponseError>(withTimeout(10.seconds) { response.await() })
            assertTrue(error.error?.contains("Timed out", ignoreCase = true) == true)
            val session = aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)!!
            val items = frostRepo.getItems(sessionId)
            assertEquals(FrostSigningStage.FAILED, session.stage)
            assertFalse(FrostSigningManager.isAwaitingApproval(session, items))
            assertTrue(frostRepo.signedEvents(items).isEmpty())
        }

        val failures = aliceDev.db.giftWrapPayloadDao()
            .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.FAILURE))
        assertEquals(3, failures.size)
        sessionIds.forEach { id ->
            assertEquals(1, aliceDev.db.frostSigningSessionDao().countMessagesByKind(id, aliceDev.publicKey, FrostSigningEvents.FAILURE))
            assertFalse(frostRepo.abortExternalSigning(aliceDev.room, id, "duplicate timeout cleanup"))
        }
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        assertEquals(3, aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(
            groupSigningPubKey,
            listOf(FrostSigningEvents.FAILURE),
        ).size)

        pumpFrostPayloads(aliceDev, bobDev)
        sessionIds.forEach { id ->
            FrostSigningManager.approve(aliceDev.db, aliceDev.room, id, aliceDev.publicKey)
            FrostSigningManager.approve(bobDev.db, bobDev.room, id, bobDev.publicKey)
        }
        pumpFrostPayloads(aliceDev, bobDev)
        sessionIds.forEach { id ->
            assertEquals(FrostSigningStage.FAILED, aliceDev.db.frostSigningSessionDao().getSessionById(id, aliceDev.publicKey)?.stage)
            assertEquals(FrostSigningStage.FAILED, bobDev.db.frostSigningSessionDao().getSessionById(id, bobDev.publicKey)?.stage)
            assertTrue(frostRepo.signedEvents(frostRepo.getItems(id)).isEmpty())
        }
        assertTrue(aliceDev.db.frostSigningSessionDao().getOpenUnansweredSessionsFor(alice).isEmpty())
        assertTrue(bobDev.db.frostSigningSessionDao().getOpenUnansweredSessionsFor(bob).isEmpty())
        createdSessions.close()
        Unit
    }

    @Test
    fun `internal signing errors publish one durable FAILURE when bunker cleanup follows`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = frostRepository(aliceDev, this)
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
            abortExternalSigning = { id, reason -> frostRepo.abortExternalSigning(aliceDev.room, id, reason) },
            onSessionCreated = { id, _ -> sessionCreated.complete(id) },
        )
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)
        val client = KeyPair().pubKey.toHexKey()
        processor.process(client, BunkerRequestConnect(id = "connect", remoteKey = groupSigningPubKey, secret = "s"))
        val response = async(Dispatchers.IO) {
            processor.process(
                client,
                BunkerRequestSign(
                    id = "malformed-partial",
                    event = EventTemplate<Event>(
                        createdAt = Clock.System.now().epochSeconds,
                        kind = 30_023,
                        tags = emptyArray(),
                        content = "force signing error",
                    ),
                ),
            )
        }
        val sessionId = withTimeout(10.seconds) { sessionCreated.await() }
        deliverKinds(aliceDev, listOf(bobDev), listOf(FrostSigningEvents.PROPOSAL), seqStart = 100)
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
        deliverKinds(bobDev, listOf(aliceDev), listOf(FrostSigningEvents.NONCE), seqStart = 200)
        deliverKinds(aliceDev, listOf(bobDev), listOf(FrostSigningEvents.SIGNER_SET), seqStart = 300)
        deliverKinds(
            bobDev,
            listOf(aliceDev),
            listOf(FrostSigningEvents.PARTIAL_SIGNATURE),
            seqStart = 400,
            transformContent = { "not-a-valid-partial-signature" },
        )

        assertIs<BunkerResponseError>(withTimeout(10.seconds) { response.await() })
        assertEquals(FrostSigningStage.FAILED, aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)?.stage)
        assertEquals(
            1,
            aliceDev.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.FAILURE)).size,
        )
        assertEquals(1, aliceDev.db.frostSigningSessionDao().countMessagesByKind(sessionId, aliceDev.publicKey, FrostSigningEvents.FAILURE))
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        assertFalse(frostRepo.abortExternalSigning(aliceDev.room, sessionId, "duplicate cleanup"))
        assertEquals(
            1,
            aliceDev.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.FAILURE)).size,
        )
    }

    @Test
    fun `refused FAILURE broadcast rolls back and a retry publishes exactly once`() = runBlocking {
        val aliceDev = createDevice(alice)
        val repository = frostRepository(aliceDev, this)
        val session = checkNotNull(
            repository.proposeExternalSigning(
                aliceDev.room,
                alice,
                30_023,
                emptyArray(),
                "retry refused abort",
                Clock.System.now().epochSeconds,
            )
        )
        val reason = "client withdrew"
        val beforeSession = checkNotNull(aliceDev.db.frostSigningSessionDao().getSessionById(session.id, aliceDev.publicKey))
        val beforeItems = aliceDev.db.frostSigningSessionDao().getItems(session.id, aliceDev.publicKey)
        blockFailureBroadcast(aliceDev, session.id, reason)

        assertFalse(repository.abortExternalSigning(aliceDev.room, session.id, reason))
        assertEquals(beforeSession, aliceDev.db.frostSigningSessionDao().getSessionById(session.id, aliceDev.publicKey))
        assertEquals(beforeItems, aliceDev.db.frostSigningSessionDao().getItems(session.id, aliceDev.publicKey))
        assertEquals(0, aliceDev.db.frostSigningSessionDao().countMessagesByKind(session.id, aliceDev.publicKey, FrostSigningEvents.FAILURE))

        deleteQueuedKind(aliceDev, FrostSigningEvents.FAILURE)
        assertTrue(repository.abortExternalSigning(aliceDev.room, session.id, reason))
        assertEquals(FrostSigningStage.FAILED, aliceDev.db.frostSigningSessionDao().getSessionById(session.id, aliceDev.publicKey)?.stage)
        assertEquals(1, aliceDev.db.frostSigningSessionDao().countMessagesByKind(session.id, aliceDev.publicKey, FrostSigningEvents.FAILURE))
        assertEquals(
            1,
            aliceDev.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.FAILURE))
                .count { FrostSigningEvents.parseSessionId(it.tags) == session.id },
        )

        assertFalse(repository.abortExternalSigning(aliceDev.room, session.id, "duplicate cleanup"))
        assertEquals(1, aliceDev.db.frostSigningSessionDao().countMessagesByKind(session.id, aliceDev.publicKey, FrostSigningEvents.FAILURE))
        assertEquals(
            1,
            aliceDev.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.FAILURE))
                .count { FrostSigningEvents.parseSessionId(it.tags) == session.id },
        )
    }

    @Test
    fun `concurrent SIGNATURE deliveries cannot overwrite a stored signature`() = runBlocking {
        val prepared = prepareSignatureDelivery(this, "write once signatures")
        val invalidSignature = "0".repeat(128)
        val invalidEntered = CompletableDeferred<Unit>()
        val validStored = CompletableDeferred<Unit>()
        val invalidFinished = CompletableDeferred<Unit>()
        try {
            FrostSigningManager.applySignaturesInterceptorForTest = { sessionId, signatures, write ->
                when {
                    sessionId != prepared.sessionId -> write()
                    signatures.single() == invalidSignature -> {
                        invalidEntered.complete(Unit)
                        validStored.await()
                        write().also { invalidFinished.complete(Unit) }
                    }
                    else -> {
                        val written = write()
                        validStored.complete(Unit)
                        invalidFinished.await()
                        written
                    }
                }
            }
            val invalidDelivery = async(Dispatchers.IO) {
                deliverSignature(prepared, "1".repeat(64), invalidSignature)
            }
            withTimeout(10.seconds) { invalidEntered.await() }
            val validDelivery = async(Dispatchers.IO) {
                deliverSignature(prepared, "2".repeat(64), prepared.payload.content)
            }
            withTimeout(10.seconds) {
                invalidDelivery.await()
                validDelivery.await()
            }
        } finally {
            validStored.complete(Unit)
            invalidFinished.complete(Unit)
            FrostSigningManager.applySignaturesInterceptorForTest = null
        }

        assertEquals(
            FrostSigningStage.COMPLETE,
            prepared.recipient.db.frostSigningSessionDao().getSessionById(prepared.sessionId, prepared.recipient.publicKey)?.stage,
        )
        val items = prepared.recipient.db.frostSigningSessionDao().getItems(prepared.sessionId, prepared.recipient.publicKey)
        assertEquals(prepared.payload.content, items.single().signature)
        assertTrue(prepared.recipientRepository.signedEvents(items).single().verify())
    }

    @Test
    fun `abort after invalid SIGNATURE storage clears it before terminal failure`() = runBlocking {
        val prepared = prepareSignatureDelivery(this, "invalid signature abort")
        val invalidSignature = "0".repeat(128)
        val invalidStored = CompletableDeferred<Unit>()
        val abortFinished = CompletableDeferred<Unit>()
        try {
            FrostSigningManager.applySignaturesInterceptorForTest = { sessionId, signatures, write ->
                val written = write()
                if (sessionId == prepared.sessionId && signatures.single() == invalidSignature) {
                    invalidStored.complete(Unit)
                    abortFinished.await()
                }
                written
            }
            val invalidDelivery = async(Dispatchers.IO) {
                deliverSignature(prepared, "3".repeat(64), invalidSignature)
            }
            withTimeout(10.seconds) { invalidStored.await() }
            try {
                assertTrue(
                    prepared.recipientRepository.abortExternalSigning(
                        prepared.recipient.room,
                        prepared.sessionId,
                        "revoked after invalid signature",
                    )
                )
            } finally {
                abortFinished.complete(Unit)
            }
            withTimeout(10.seconds) { invalidDelivery.await() }
        } finally {
            abortFinished.complete(Unit)
            FrostSigningManager.applySignaturesInterceptorForTest = null
        }

        assertEquals(
            FrostSigningStage.FAILED,
            prepared.recipient.db.frostSigningSessionDao().getSessionById(prepared.sessionId, prepared.recipient.publicKey)?.stage,
        )
        val items = prepared.recipient.db.frostSigningSessionDao().getItems(prepared.sessionId, prepared.recipient.publicKey)
        assertTrue(items.none { it.isSigned() })
        assertTrue(prepared.recipientRepository.signedEvents(items).isEmpty())
        assertEquals(
            1,
            prepared.recipient.db.frostSigningSessionDao()
                .countMessagesByKind(prepared.sessionId, prepared.recipient.publicKey, FrostSigningEvents.FAILURE),
        )
    }

    @Test
    fun `signature and abort races never leave signed items in a FAILED session`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val aliceRepo = frostRepository(aliceDev, this)
        val bobRepo = frostRepository(bobDev, this)

        repeat(8) { index ->
            val session = aliceRepo.proposeExternalSigning(
                aliceDev.room,
                alice,
                30_023,
                emptyArray(),
                "signature abort race $index",
                Clock.System.now().epochSeconds,
            )!!
            val sessionId = session.id
            deliverKinds(aliceDev, listOf(bobDev), listOf(FrostSigningEvents.PROPOSAL), seqStart = 1_000 + index * 100)
            FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
            FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
            deliverKinds(bobDev, listOf(aliceDev), listOf(FrostSigningEvents.NONCE), seqStart = 2_000 + index * 100)
            deliverKinds(aliceDev, listOf(bobDev), listOf(FrostSigningEvents.SIGNER_SET), seqStart = 3_000 + index * 100)
            deliverKinds(bobDev, listOf(aliceDev), listOf(FrostSigningEvents.PARTIAL_SIGNATURE), seqStart = 4_000 + index * 100)

            val gate = CompletableDeferred<Unit>()
            val incoming = async(Dispatchers.IO) {
                gate.await()
                deliverKinds(aliceDev, listOf(bobDev), listOf(FrostSigningEvents.SIGNATURE), seqStart = 5_000 + index * 100)
            }
            val abort = async(Dispatchers.IO) {
                gate.await()
                bobRepo.abortExternalSigning(bobDev.room, sessionId, "raced revocation")
            }
            gate.complete(Unit)
            incoming.await()
            abort.await()
            FrostSigningManager.resumeAnswered(bobDev.db, bobDev.room, bobDev.publicKey)

            val terminal = bobDev.db.frostSigningSessionDao().getSessionById(sessionId, bobDev.publicKey)!!
            val items = bobDev.db.frostSigningSessionDao().getItems(sessionId, bobDev.publicKey)
            when (terminal.stage) {
                FrostSigningStage.COMPLETE -> {
                    assertTrue(items.all { it.isSigned() })
                    assertTrue(bobRepo.signedEvents(items).single().verify())
                }
                FrostSigningStage.FAILED -> {
                    assertTrue(items.none { it.isSigned() }, "A failed session must not retain a late valid signature")
                    assertEquals(
                        1,
                        bobDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(
                            groupSigningPubKey,
                            listOf(FrostSigningEvents.FAILURE),
                        ).count { FrostSigningEvents.parseSessionId(it.tags) == sessionId },
                    )
                }
                else -> throw AssertionError("Race left nonterminal stage ${terminal.stage}")
            }
        }
    }

    @Test
    fun `stopping a running bunker aborts its in-flight external ceremony`() = runBlocking {
        val aliceDev = createDevice(alice)
        val frostRepo = frostRepository(aliceDev, this)
        val chatRepository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
                aliceDev.room.takeIf { id == groupSigningPubKey }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = GroupBunkerResourceBoundsJvmTest.LoopbackNostrClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepository,
            frostSigningRepository = frostRepo,
            activeUserPublicKeyProvider = { alice },
            scope = scope,
            clientFactory = { client },
        )
        val relay = NormalizedRelayUrl("wss://relay.twentyone.ist")
        val externalSigner = NostrSignerInternal(KeyPair())

        try {
            val active = manager.startBunker(groupSigningPubKey, listOf(relay.url)).getOrThrow()
            withTimeout(10.seconds) { client.subscribed.await() }
            val parsed = checkNotNull(NostrConnectURI.parseBunker(active.bunkerUri))
            suspend fun deliver(request: BunkerRequest) {
                client.deliver(NostrConnectEvent.create(request, active.transportPublicKey, externalSigner), relay)
            }
            deliver(BunkerRequestConnect(id = "pair", remoteKey = active.transportPublicKey, secret = parsed.secret))
            withTimeout(10.seconds) {
                manager.activeBunkers.first { it[groupSigningPubKey]?.pairedClientCount == 1 }
            }
            deliver(
                BunkerRequestSign(
                    id = "stop-sign",
                    event = EventTemplate<Event>(
                        createdAt = Clock.System.now().epochSeconds,
                        kind = 30_023,
                        tags = emptyArray(),
                        content = "stop before quorum",
                    ),
                ),
            )
            val sessionId = withTimeout(10.seconds) {
                frostRepo.observeSessionsForChatRoom(groupSigningPubKey).first { it.isNotEmpty() }
                    .single().session.id
            }

            manager.stopBunker(groupSigningPubKey)
            val failed = withTimeout(10.seconds) {
                frostRepo.observeSessionById(sessionId).first { it?.stage == FrostSigningStage.FAILED }
            }
            assertEquals(FrostSigningStage.FAILED, failed?.stage)
            assertTrue(frostRepo.signedEvents(frostRepo.getItems(sessionId)).isEmpty())
            assertEquals(
                1,
                aliceDev.db.giftWrapPayloadDao()
                    .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.FAILURE)).size,
            )
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `concurrent session cap and post-quorum revocation fail closed`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = frostRepository(aliceDev, this)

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
        assertEquals(1, aliceDev.db.frostSigningSessionDao().getSessionsForChatRoom(groupSigningPubKey, aliceDev.publicKey).size)

        // Revoke authorization mid-ceremony BEFORE quorum finishes.
        authorized = false
        pumpFrostPayloads(aliceDev, bobDev)
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
        pumpFrostPayloads(aliceDev, bobDev)

        val revokedResp = assertIs<BunkerResponseError>(firstDeferred.await())
        assertTrue(revokedResp.error?.contains("revoked", ignoreCase = true) == true)
    }

    @Test
    fun `per-client ceremony slots prevent starvation and cancellation releases only that client's allocation`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val frostRepo = frostRepository(aliceDev, this)
        val createdSessions = Channel<String>(Channel.UNLIMITED)
        val authorizer = GroupBunkerAuthorizer(initialSecret = "s", rotateSecretOnPair = false)
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(aliceDev.room, alice, kind, tags, content, createdAt)
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { id -> frostRepo.signedEvents(frostRepo.getItems(id)).firstOrNull() },
            signingTimeout = 30.seconds,
            maxConcurrentSessions = 4,
            maxConcurrentSessionsPerClient = 2,
            resolveRequester = { createdAt, kind, tags, content ->
                authorizer.consumePendingSignClient(createdAt, kind, tags, content)
            },
            isStillAuthorized = { requester -> requester != null && authorizer.isPaired(requester) },
            abortExternalSigning = { id, reason ->
                frostRepo.abortExternalSigning(aliceDev.room, id, reason)
            },
            onSessionCreated = { id, _ -> createdSessions.trySend(id) },
        )
        val processor = BunkerRequestProcessor(signer = groupSigner, relays = { emptySet() }, authorizer = authorizer)
        val clientA = KeyPair().pubKey.toHexKey()
        val clientB = KeyPair().pubKey.toHexKey()
        processor.process(clientA, BunkerRequestConnect(id = "connect-a", remoteKey = groupSigningPubKey, secret = "s"))
        processor.process(clientB, BunkerRequestConnect(id = "connect-b", remoteKey = groupSigningPubKey, secret = "s"))
        val now = Clock.System.now().epochSeconds
        fun request(id: String, content: String) = BunkerRequestSign(
            id = id,
            event = EventTemplate<Event>(
                createdAt = now,
                kind = 30_023,
                tags = emptyArray(),
                content = content,
            ),
        )

        val a1 = async(Dispatchers.IO) { processor.process(clientA, request("a1", "A one")) }
        val a2 = async(Dispatchers.IO) { processor.process(clientA, request("a2", "A two")) }
        val aSessionIds = listOf(
            withTimeout(10.seconds) { createdSessions.receive() },
            withTimeout(10.seconds) { createdSessions.receive() },
        )
        val overflow = assertIs<BunkerResponseError>(processor.process(clientA, request("a3", "A overflow")))
        assertTrue(overflow.error?.contains("client", ignoreCase = true) == true)
        assertEquals(2, aliceDev.db.frostSigningSessionDao().getSessionsForChatRoom(groupSigningPubKey, aliceDev.publicKey).size)

        val b1 = async(Dispatchers.IO) { processor.process(clientB, request("b1", "B must not starve")) }
        val bSessionId = withTimeout(10.seconds) { createdSessions.receive() }
        assertEquals(3, aliceDev.db.frostSigningSessionDao().getSessionsForChatRoom(groupSigningPubKey, aliceDev.publicKey).size)
        pumpFrostPayloads(aliceDev, bobDev)
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, bSessionId, aliceDev.publicKey)
        FrostSigningManager.approve(bobDev.db, bobDev.room, bSessionId, bobDev.publicKey)
        pumpFrostPayloads(aliceDev, bobDev)
        assertTrue(assertIs<BunkerResponseEvent>(b1.await()).event.verify())

        a1.cancel()
        a2.cancel()
        a1.join()
        a2.join()
        aSessionIds.forEach { id ->
            assertEquals(FrostSigningStage.FAILED, aliceDev.db.frostSigningSessionDao().getSessionById(id, aliceDev.publicKey)?.stage)
        }

        val a4 = async(Dispatchers.IO) { processor.process(clientA, request("a4", "A after cleanup")) }
        withTimeout(10.seconds) { createdSessions.receive() }
        assertEquals(4, aliceDev.db.frostSigningSessionDao().getSessionsForChatRoom(groupSigningPubKey, aliceDev.publicKey).size)
        a4.cancel()
        a4.join()
        createdSessions.close()
        Unit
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

        val hostileRepo: Event = Event(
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

        val longName = "x".repeat(GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES) + "-signed-security-suffix"
        val longTagEvent = Event(
            id = hostileRepo.id,
            pubKey = hostileRepo.pubKey,
            createdAt = hostileRepo.createdAt,
            kind = hostileRepo.kind,
            tags = arrayOf(arrayOf("name", longName)),
            content = hostileRepo.content,
            sig = hostileRepo.sig,
        )
        assertTrue(ProposedEvent.summarize(longTagEvent).detail.length <= 96)
        assertEquals(longName, ProposedEvent.inspect(longTagEvent).sanitizedTags.single()[1])
        // fullTagText, the screen's rendering of a tag, is checked in giza-ui: FullTagTextJvmTest.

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
        val frostRepo = frostRepository(aliceDev, this)
        val sessionCreated = CompletableDeferred<String>()

        lateinit var groupSigner: FrostGroupNostrSigner
        val authorizer = GroupBunkerAuthorizer(
            initialSecret = "s",
            rotateSecretOnPair = false,
            onClientRevoked = { revoked ->
                if (revoked == null) groupSigner.abortAll() else groupSigner.abortClient(revoked)
            },
        )
        groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = groupSigningPubKey,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                frostRepo.proposeExternalSigning(aliceDev.room, alice, kind, tags, content, createdAt)
            },
            observeSession = { id -> frostRepo.observeSessionById(id) },
            loadSignedEvent = { id -> frostRepo.signedEvents(frostRepo.getItems(id)).firstOrNull() },
            signingTimeout = 30.seconds,
            abortExternalSigning = { id, reason -> frostRepo.abortExternalSigning(aliceDev.room, id, reason) },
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

        val respA = assertIs<BunkerResponseError>(deferredA.await())
        assertTrue(respA.error?.contains("revoked", ignoreCase = true) == true)
        assertEquals(FrostSigningStage.FAILED, aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)?.stage)
        assertEquals(
            1,
            aliceDev.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.FAILURE)).size,
        )

        // Late quorum attempts cannot approve or sign the revoked request.
        pumpFrostPayloads(aliceDev, bobDev)
        FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
        pumpFrostPayloads(aliceDev, bobDev)
        assertTrue(frostRepo.signedEvents(frostRepo.getItems(sessionId)).isEmpty())
        assertEquals(FrostSigningStage.FAILED, bobDev.db.frostSigningSessionDao().getSessionById(sessionId, bobDev.publicKey)?.stage)

        // Client B stays paired and functional.
        assertIs<BunkerResponsePong>(processor.process(clientB, BunkerRequestPing(id = "ping-b")))
        val pkB = assertIs<BunkerResponsePublicKey>(
            processor.process(clientB, BunkerRequestGetPublicKey(id = "pk-b")),
        )
        assertEquals(groupSigningPubKey, pkB.pubkey)
    }

    @Test
    fun `bunker host declining in a 2-of-3 group does not wedge completion by the other two admins`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val carolDev = createDevice(carol)
        val frostRepo = frostRepository(aliceDev, this)

        val secret = "host-decline-secret"
        val authorizer = GroupBunkerAuthorizer(initialSecret = secret)
        val sessionCreated = CompletableDeferred<String>()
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
        val processor = BunkerRequestProcessor(
            signer = groupSigner,
            relays = { emptySet() },
            authorizer = authorizer,
        )
        val externalAppPubKey = KeyPair().pubKey.toHexKey()
        assertEquals(
            BunkerRequestProcessor.ACK,
            processor.process(
                externalAppPubKey,
                BunkerRequestConnect(id = "conn-hd", remoteKey = groupSigningPubKey, secret = secret),
            ).result,
        )

        val responseDeferred = async(Dispatchers.IO) {
            processor.process(
                externalAppPubKey,
                BunkerRequestSign(
                    id = "req-host-decline",
                    event = EventTemplate<Event>(
                        createdAt = Clock.System.now().epochSeconds,
                        kind = 30617,
                        tags = arrayOf(arrayOf("d", "civilist-core"), arrayOf("name", "Civilist Core")),
                        content = "Signed without host contribution",
                    ),
                ),
            )
        }

        val sessionId = withTimeout(10.seconds) { sessionCreated.await() }

        // Deliver the proposal to Bob and Carol, then have the host (Alice) explicitly decline.
        pumpFrostPayloads(aliceDev, bobDev, carolDev)
        FrostSigningManager.decline(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        pumpFrostPayloads(aliceDev, bobDev, carolDev)

        // Bob and Carol approve; coordinator Alice must still aggregate nonces and partials.
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
        FrostSigningManager.approve(carolDev.db, carolDev.room, sessionId, carolDev.publicKey)
        pumpFrostPayloads(aliceDev, bobDev, carolDev)

        val signResp = assertIs<BunkerResponseEvent>(withTimeout(10.seconds) { responseDeferred.await() })
        assertEquals(groupSigningPubKey, signResp.event.pubKey)
        assertTrue(signResp.event.verify(), "Signed event must verify when non-host 2-of-3 quorum completes")

        val aliceSession = aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)
        assertEquals(FrostSigningStage.COMPLETE, aliceSession?.stage)
        assertNull(aliceSession?.signApprovedAt)
        assertTrue(aliceSession?.signDeclinedAt != null)
        assertNull(aliceSession?.ownPartialSignedAt)

        val sessionDao = aliceDev.db.frostSigningSessionDao()
        assertTrue(sessionDao.getMessage(sessionId, aliceDev.publicKey, FrostSigningEvents.DECLINE, alice) != null)
        assertNull(sessionDao.getMessage(sessionId, aliceDev.publicKey, FrostSigningEvents.NONCE, alice))
        assertNull(sessionDao.getMessage(sessionId, aliceDev.publicKey, FrostSigningEvents.PARTIAL_SIGNATURE, alice))
    }

    @Test
    fun `coordinator crash right after applyAggregate resumes SIGNER_SET publication under host decline`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val carolDev = createDevice(carol)
        val frostRepo = frostRepository(aliceDev, this)

        val secret = "crash-after-agg"
        val authorizer = GroupBunkerAuthorizer(initialSecret = secret)
        val sessionCreated = CompletableDeferred<String>()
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
        val processor = BunkerRequestProcessor(
            signer = groupSigner,
            relays = { emptySet() },
            authorizer = authorizer,
        )
        val externalAppPubKey = KeyPair().pubKey.toHexKey()
        assertEquals(
            BunkerRequestProcessor.ACK,
            processor.process(
                externalAppPubKey,
                BunkerRequestConnect(id = "conn-c1", remoteKey = groupSigningPubKey, secret = secret),
            ).result,
        )

        val responseDeferred = async(Dispatchers.IO) {
            processor.process(
                externalAppPubKey,
                BunkerRequestSign(
                    id = "req-crash-agg",
                    event = EventTemplate<Event>(
                        createdAt = Clock.System.now().epochSeconds,
                        kind = 1,
                        tags = emptyArray(),
                        content = "Crash after applyAggregate",
                    ),
                ),
            )
        }
        val sessionId = withTimeout(10.seconds) { sessionCreated.await() }

        deliverKinds(aliceDev, listOf(bobDev, carolDev), listOf(FrostSigningEvents.PROPOSAL), seqStart = 100)
        FrostSigningManager.decline(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        deliverKinds(aliceDev, listOf(bobDev, carolDev), listOf(FrostSigningEvents.DECLINE), seqStart = 200)

        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
        FrostSigningManager.approve(carolDev.db, carolDev.room, sessionId, carolDev.publicKey)
        deliverKinds(bobDev, listOf(aliceDev), listOf(FrostSigningEvents.NONCE), seqStart = 300)
        deliverKinds(carolDev, listOf(aliceDev), listOf(FrostSigningEvents.NONCE), seqStart = 400)

        // Simulate crash right after applyAggregate persisted signerIds/aggregatedNonce before SIGNER_SET broadcast.
        deleteQueuedKind(aliceDev, FrostSigningEvents.SIGNER_SET)
        deleteMarker(aliceDev, sessionId, FrostSigningEvents.SIGNER_SET)
        val aliceMid = aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)!!
        assertTrue(aliceMid.signerIds != null)
        assertTrue(aliceDev.db.frostSigningSessionDao().getItems(sessionId, aliceDev.publicKey).all { it.aggregatedNonce != null })
        assertTrue(
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNER_SET)).isEmpty(),
        )

        // Re-entry must repair the missing SIGNER_SET broadcast exactly once.
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        assertEquals(
            1,
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNER_SET)).size,
        )

        pumpFrostPayloads(aliceDev, bobDev, carolDev)
        val signResp = assertIs<BunkerResponseEvent>(withTimeout(10.seconds) { responseDeferred.await() })
        assertTrue(signResp.event.verify())
        assertEquals(FrostSigningStage.COMPLETE, bobDev.db.frostSigningSessionDao().getSessionById(sessionId, bobDev.publicKey)?.stage)
        assertEquals(FrostSigningStage.COMPLETE, carolDev.db.frostSigningSessionDao().getSessionById(sessionId, carolDev.publicKey)?.stage)
    }

    @Test
    fun `coordinator crash right after applySignatures resumes SIGNATURE publication under host decline`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val carolDev = createDevice(carol)
        val frostRepo = frostRepository(aliceDev, this)

        val secret = "crash-after-sigs"
        val authorizer = GroupBunkerAuthorizer(initialSecret = secret)
        val sessionCreated = CompletableDeferred<String>()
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
        val processor = BunkerRequestProcessor(
            signer = groupSigner,
            relays = { emptySet() },
            authorizer = authorizer,
        )
        val externalAppPubKey = KeyPair().pubKey.toHexKey()
        assertEquals(
            BunkerRequestProcessor.ACK,
            processor.process(
                externalAppPubKey,
                BunkerRequestConnect(id = "conn-c2", remoteKey = groupSigningPubKey, secret = secret),
            ).result,
        )

        val responseDeferred = async(Dispatchers.IO) {
            processor.process(
                externalAppPubKey,
                BunkerRequestSign(
                    id = "req-crash-sigs",
                    event = EventTemplate<Event>(
                        createdAt = Clock.System.now().epochSeconds,
                        kind = 1,
                        tags = emptyArray(),
                        content = "Crash after applySignatures",
                    ),
                ),
            )
        }
        val sessionId = withTimeout(10.seconds) { sessionCreated.await() }

        deliverKinds(aliceDev, listOf(bobDev, carolDev), listOf(FrostSigningEvents.PROPOSAL), seqStart = 500)
        FrostSigningManager.decline(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        deliverKinds(aliceDev, listOf(bobDev, carolDev), listOf(FrostSigningEvents.DECLINE), seqStart = 600)

        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
        FrostSigningManager.approve(carolDev.db, carolDev.room, sessionId, carolDev.publicKey)
        deliverKinds(bobDev, listOf(aliceDev), listOf(FrostSigningEvents.NONCE), seqStart = 700)
        deliverKinds(carolDev, listOf(aliceDev), listOf(FrostSigningEvents.NONCE), seqStart = 800)
        deliverKinds(aliceDev, listOf(bobDev, carolDev), listOf(FrostSigningEvents.SIGNER_SET), seqStart = 900)
        deliverKinds(bobDev, listOf(aliceDev), listOf(FrostSigningEvents.PARTIAL_SIGNATURE), seqStart = 1000)
        deliverKinds(carolDev, listOf(aliceDev), listOf(FrostSigningEvents.PARTIAL_SIGNATURE), seqStart = 1100)

        // Simulate crash right after applySignatures saved signatures, before SIGNATURE broadcast or COMPLETE transition.
        deleteQueuedKind(aliceDev, FrostSigningEvents.SIGNATURE)
        deleteMarker(aliceDev, sessionId, FrostSigningEvents.SIGNATURE)
        val postSigSession = aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)!!
        aliceDev.db.frostSigningSessionDao().upsert(postSigSession.copy(stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES))
        assertTrue(aliceDev.db.frostSigningSessionDao().getItems(sessionId, aliceDev.publicKey).all { it.isSigned() })
        assertTrue(
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE)).isEmpty(),
        )
        assertEquals(FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES, bobDev.db.frostSigningSessionDao().getSessionById(sessionId, bobDev.publicKey)?.stage)

        // Pre-COMPLETE resume repairs missing SIGNATURE and completes.
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        assertEquals(FrostSigningStage.COMPLETE, aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)?.stage)
        assertEquals(
            1,
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE)).size,
        )
        assertTrue(
            aliceDev.db.frostSigningSessionDao().getMessage(sessionId, aliceDev.publicKey, FrostSigningEvents.SIGNATURE, alice) != null,
        )

        // Crash-prefix regression: crash AFTER atomic SIGNATURE + marker write, BEFORE stage = COMPLETE,
        // followed by expiry sweep removing the payload while keeping the durable marker intact.
        deleteQueuedKind(aliceDev, FrostSigningEvents.SIGNATURE)
        aliceDev.db.frostSigningSessionDao().upsert(
            aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)!!
                .copy(stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES),
        )
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        assertEquals(FrostSigningStage.COMPLETE, aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)?.stage)
        assertTrue(
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE)).isEmpty(),
            "Durable marker written atomically must prevent duplicate SIGNATURE after pre-COMPLETE crash + expiry",
        )

        // Restore SIGNATURE payload to finish peer delivery.
        deleteMarker(aliceDev, sessionId, FrostSigningEvents.SIGNATURE)
        FrostSigningManager.broadcastCompletedSignatureIfMissing(aliceDev.db, sessionId, aliceDev.publicKey)
        assertEquals(
            1,
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE)).size,
        )

        pumpFrostPayloads(aliceDev, bobDev, carolDev)
        val signResp = assertIs<BunkerResponseEvent>(withTimeout(10.seconds) { responseDeferred.await() })
        assertTrue(signResp.event.verify())
        assertEquals(FrostSigningStage.COMPLETE, bobDev.db.frostSigningSessionDao().getSessionById(sessionId, bobDev.publicKey)?.stage)
        assertEquals(FrostSigningStage.COMPLETE, carolDev.db.frostSigningSessionDao().getSessionById(sessionId, carolDev.publicKey)?.stage)
    }

    @Test
    fun `completed FROST SIGNATURE purged by ProtocolRetention expiry is not re-published on resumeAnswered`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val carolDev = createDevice(carol)
        val frostRepo = frostRepository(aliceDev, this)

        val secret = "retention-expiry-secret"
        val authorizer = GroupBunkerAuthorizer(initialSecret = secret)
        val sessionCreated = CompletableDeferred<String>()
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
        val processor = BunkerRequestProcessor(
            signer = groupSigner,
            relays = { emptySet() },
            authorizer = authorizer,
        )
        val externalAppPubKey = KeyPair().pubKey.toHexKey()
        assertEquals(
            BunkerRequestProcessor.ACK,
            processor.process(
                externalAppPubKey,
                BunkerRequestConnect(id = "conn-ret", remoteKey = groupSigningPubKey, secret = secret),
            ).result,
        )

        val responseDeferred = async(Dispatchers.IO) {
            processor.process(
                externalAppPubKey,
                BunkerRequestSign(
                    id = "req-ret",
                    event = EventTemplate<Event>(
                        createdAt = Clock.System.now().epochSeconds,
                        kind = 1,
                        tags = emptyArray(),
                        content = "Completed before expiry sweep",
                    ),
                ),
            )
        }
        val sessionId = withTimeout(10.seconds) { sessionCreated.await() }

        pumpFrostPayloads(aliceDev, bobDev, carolDev)
        FrostSigningManager.decline(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
        FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
        FrostSigningManager.approve(carolDev.db, carolDev.room, sessionId, carolDev.publicKey)
        pumpFrostPayloads(aliceDev, bobDev, carolDev)

        val signResp = assertIs<BunkerResponseEvent>(withTimeout(10.seconds) { responseDeferred.await() })
        assertTrue(signResp.event.verify())
        assertEquals(FrostSigningStage.COMPLETE, aliceDev.db.frostSigningSessionDao().getSessionById(sessionId, aliceDev.publicKey)?.stage)

        // Verify ProtocolRetention releases completed SIGNATURE payloads and durable marker exists.
        val sigPayload = aliceDev.db.giftWrapPayloadDao()
            .getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE))
            .single()
        assertTrue(ProtocolRetention.isReleased(aliceDev.db, sigPayload))
        val marker = aliceDev.db.frostSigningSessionDao()
            .getMessage(sessionId, aliceDev.publicKey, FrostSigningEvents.SIGNATURE, alice)
        assertTrue(marker != null)

        val initialTranscriptSigs = aliceDev.db.chatMessageDao()
            .getChatMessagesByChatRoomId(groupSigningPubKey)
            .count { it.chatMessage.messageType == ChatMessage.TYPE_FROST_SIGNATURE }

        // Simulate ProtocolRetention sweeping the expired GiftWrapPayload while durable marker remains.
        deleteQueuedKind(aliceDev, FrostSigningEvents.SIGNATURE)
        assertTrue(
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE)).isEmpty(),
        )

        // Opening the room multiple times calls resumeAnswered: must NOT re-queue SIGNATURE or duplicate transcript lines.
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)

        assertTrue(
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE)).isEmpty(),
            "Expired completed SIGNATURE must not be re-published on room resume",
        )

        // Legacy/markerless COMPLETE session whose payload already expired must ALSO not be resurrected on room resume.
        deleteMarker(aliceDev, sessionId, FrostSigningEvents.SIGNATURE)
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        FrostSigningManager.resumeAnswered(aliceDev.db, aliceDev.room, aliceDev.publicKey)
        assertTrue(
            aliceDev.db.giftWrapPayloadDao().getByChatRoomAndKinds(groupSigningPubKey, listOf(FrostSigningEvents.SIGNATURE)).isEmpty(),
            "Legacy markerless COMPLETE session must not resurrect expired SIGNATURE on resumeAnswered",
        )

        val afterTranscriptSigs = aliceDev.db.chatMessageDao()
            .getChatMessagesByChatRoomId(groupSigningPubKey)
            .count { it.chatMessage.messageType == ChatMessage.TYPE_FROST_SIGNATURE }
        assertEquals(initialTranscriptSigs, afterTranscriptSigs)
    }
}
