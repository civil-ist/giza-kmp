package mobi.giza.compose.bunker

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.client.EmptyNostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.INostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.reqs.SubscriptionListener
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequest
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestConnect
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestGetPublicKey
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip44Encrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestPing
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSign
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponse
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectURI
import com.vitorpamplona.quartz.nip46RemoteSigner.server.BunkerRequestProcessor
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import okio.Path.Companion.toPath

class GroupBunkerNostrConnectJvmTest {
    private val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(
        thresholdSecretKey = PrivateKey(
            ByteVector32("2c0ffee0000000000000000000000000000000000000000000000000000000c3"),
        ),
        nParticipants = 3,
        threshold = 2,
    )

    private val participants = 3
    private val threshold = 2

    private val thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex()
    private val groupSigningPubKey = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
    private val ceremonyId = "nostrconnectceremony".padEnd(64, '0')
    private val members = listOf("a", "b", "c").map { it.repeat(64) }
    private val hostKeys = listOf("2a", "2b", "2c").map { it.padEnd(66, '0') }

    private val alice = members[0]
    private val bob = members[1]

    private val openDbs = mutableListOf<GizaDatabase>()

    @AfterTest
    fun tearDown() {
        NostrConnectDeepLinks.currentPending?.let(NostrConnectDeepLinks::consumed)
        openDbs.forEach { runCatching { it.close() } }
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
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { openDbs += it }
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
            subject = "OrgSigner",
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
        return Device(owner = owner, db = db, room = LocalChatRoom(chatRoom))
    }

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

    private class MultiRelayLoopbackClient : INostrClient by EmptyNostrClient() {
        val listeningRelays = mutableListOf<Set<NormalizedRelayUrl>>()
        val published = Channel<Pair<Event, Set<NormalizedRelayUrl>>>(Channel.UNLIMITED)
        private val subscriptions = mutableMapOf<String, Pair<Map<NormalizedRelayUrl, List<Filter>>, SubscriptionListener>>()
        val activeSubscriptionCount: Int get() = subscriptions.size

        override fun subscribe(
            subId: String,
            filters: Map<NormalizedRelayUrl, List<Filter>>,
            listener: SubscriptionListener?,
        ) {
            if (listener != null) {
                subscriptions[subId] = filters to listener
                listeningRelays += filters.keys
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

    // ---- 1. GroupBunkerNostrConnectUri parsing & security controls ----

    @Test
    fun `parses valid nostrconnect URI with perms, name, url, secret and discards image`() {
        val clientKey = KeyPair().pubKey.toHexKey()
        val raw = "nostrconnect://$clientKey" +
            "?relay=wss%3A%2F%2Frelay.twentyone.ist" +
            "&relay=wss%3A%2F%2Fephemeral.mantra.press%2F" +
            "&secret=s3cr3t-tok3n+1" +
            "&name=GitWorkshop%20App" +
            "&url=https%3A%2F%2Fgitworkshop.dev" +
            "&image=https%3A%2F%2Fevil.example%2Ftracker.png" +
            "&perms=sign_event%3A1%2Cnip44_encrypt%2Csign_event%3A445%2Cping"

        val parsed = GroupBunkerNostrConnectUri.parse(raw).getOrThrow()
        assertEquals(clientKey, parsed.clientPubKey)
        assertEquals(listOf("wss://relay.twentyone.ist/", "wss://ephemeral.mantra.press/"), parsed.relays.map { it.url })
        assertEquals("s3cr3t-tok3n+1", parsed.secret, "literal '+' must be preserved per RFC 3986")
        assertEquals("GitWorkshop App", parsed.name)
        assertEquals("https://gitworkshop.dev", parsed.url)
        assertFalse(parsed.toString().contains("s3cr3t-tok3n"), "secret must be redacted in toString()")

        val byMethod = parsed.requestedPermissions.associateBy {
            if (it.kind != null) "${it.method}:${it.kind}" else it.method
        }
        assertTrue(byMethod.getValue("sign_event:1").supportedByGroupBunker)
        assertTrue(byMethod.getValue("ping").supportedByGroupBunker)
        assertFalse(byMethod.getValue("nip44_encrypt").supportedByGroupBunker)
        assertFalse(byMethod.getValue("sign_event:445").supportedByGroupBunker)
    }

    @Test
    fun `missing secret succeeds with blank secret for Amber fallback and metadata JSON overrides`() {
        val clientKey = KeyPair().pubKey.toHexKey()
        val raw = "nostrconnect://$clientKey" +
            "?relay=wss%3A%2F%2Frelay.twentyone.ist" +
            "&metadata=%7B%22name%22%3A%22Amethyst%22%2C%22url%22%3A%22https%3A%2F%2Famethyst.social%22%2C%22perms%22%3A%22sign_event%3A1%2Cnip04_decrypt%22%7D"

        val parsed = GroupBunkerNostrConnectUri.parse(raw).getOrThrow()
        assertEquals("", parsed.secret)
        assertEquals("Amethyst", parsed.name)
        assertEquals("https://amethyst.social", parsed.url)
        assertEquals(2, parsed.requestedPermissions.size)
        assertTrue(parsed.requestedPermissions.first { it.method == "sign_event" }.supportedByGroupBunker)
        assertFalse(parsed.requestedPermissions.first { it.method == "nip04_decrypt" }.supportedByGroupBunker)
    }

    @Test
    fun `rejects invalid scheme, off-curve pubkey, insecure relays, relay overflow, malformed escape, and oversized secret`() {
        val validKey = KeyPair().pubKey.toHexKey()
        // Zero x-only point is not a valid secp256k1 pubkey
        val invalidCurveKey = "0".repeat(64)

        assertTrue(GroupBunkerNostrConnectUri.parse("bunker://$validKey?relay=wss://relay.twentyone.ist").isFailure)
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://$invalidCurveKey?relay=wss://relay.twentyone.ist").isFailure)
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://short?relay=wss://relay.twentyone.ist").isFailure)
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://$validKey?relay=ws://localhost:7777").isFailure)
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://$validKey?relay=wss://127.0.0.1").isFailure)
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://$validKey?relay=wss://192.168.1.5").isFailure)
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://$validKey").isFailure)
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://$validKey?relay=wss://relay.twentyone.ist&secret=%ZZ").isFailure)

        val tooManyRelays = (1..6).joinToString("&") { "relay=wss%3A%2F%2Fr$it.example.com" }
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://$validKey?$tooManyRelays").isFailure)

        val longSecret = "x".repeat(GroupBunkerNostrConnectUri.MAX_SECRET_LENGTH + 1)
        assertTrue(GroupBunkerNostrConnectUri.parse("nostrconnect://$validKey?relay=wss://relay.twentyone.ist&secret=$longSecret").isFailure)

        // Sanitizes bidi/control chars and drops javascript: URLs
        val dirty = "nostrconnect://$validKey?relay=wss://relay.twentyone.ist&name=Bad%0A\u202EApp&url=javascript%3Aalert(1)"
        val cleaned = GroupBunkerNostrConnectUri.parse(dirty).getOrThrow()
        assertEquals("BadApp", cleaned.name)
        assertNull(cleaned.url)
    }

    // ---- 2. End-to-end connectNostrConnect + FROST signing + security invariants ----

    @Test
    fun `connectNostrConnect with secret completes 2-of-3 FROST signing and refuses ECDH`() = runBlocking {
        val aliceDev = createDevice(alice)
        val bobDev = createDevice(bob)
        val aliceFrost = frostRepository(aliceDev, this)
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
                aliceDev.room.takeIf { id == groupSigningPubKey }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = MultiRelayLoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepo,
            frostSigningRepository = aliceFrost,
            activeUserPublicKeyProvider = { alice },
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

        try {
            val uri = "nostrconnect://$externalPubKey?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=mysecret&name=WebApp"
            val active = manager.connectNostrConnect(groupSigningPubKey, uri).getOrThrow()
            assertEquals(1, active.pairedClientCount)
            assertEquals("WebApp", active.connectedClients.single().name)

            // 1. Verify connect acknowledgement with exact secret echoed
            val (ackEvent, ackRelays) = withTimeout(10.seconds) { client.published.receive() }
            assertEquals(setOf(relay), ackRelays)
            val ackResponse = assertIs<BunkerResponse>((ackEvent as NostrConnectEvent).decryptMessage(externalSigner))
            assertEquals("mysecret", ackResponse.result)
            assertNull(ackResponse.error)

            // 2. External client fetches group public key
            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(BunkerRequestGetPublicKey(id = "pk-1"), active.transportPublicKey, externalSigner),
                    relay,
                ),
            )
            val (pkEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val pkResp = assertIs<BunkerResponse>((pkEvent as NostrConnectEvent).decryptMessage(externalSigner))
            assertNull(pkResp.error)
            assertEquals(groupSigningPubKey, pkResp.result)

            // 3. ECDH remains refused for nostrconnect-paired clients
            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(
                        BunkerRequestNip44Encrypt(id = "ecdh-1", pubKey = bob, message = "secret"),
                        active.transportPublicKey,
                        externalSigner,
                    ),
                    relay,
                ),
            )
            val (ecdhEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val ecdhResp = assertIs<BunkerResponse>((ecdhEvent as NostrConnectEvent).decryptMessage(externalSigner))
            assertNotNull(ecdhResp.error)

            // 4. External client requests sign_event (kind 1) -> 2-of-3 FROST approval
            val createdAt = Clock.System.now().epochSeconds
            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(
                        BunkerRequestSign(
                            id = "sign-1",
                            event = EventTemplate<Event>(
                                createdAt = createdAt,
                                kind = 1,
                                tags = emptyArray(),
                                content = "hello via nostrconnect",
                            ),
                        ),
                        active.transportPublicKey,
                        externalSigner,
                    ),
                    relay,
                ),
            )
            val sessionId = withTimeout(10.seconds) {
                manager.activeBunkers
                    .first { it[groupSigningPubKey]?.pendingSessionIds?.isNotEmpty() == true }
                    .getValue(groupSigningPubKey)
                    .pendingSessionIds
                    .single()
            }
            pumpFrostPayloads(aliceDev, bobDev)
            assertNotNull(bobDev.db.frostSigningSessionDao().getSessionById(sessionId, bobDev.publicKey))
            FrostSigningManager.approve(aliceDev.db, aliceDev.room, sessionId, aliceDev.publicKey)
            FrostSigningManager.approve(bobDev.db, bobDev.room, sessionId, bobDev.publicKey)
            pumpFrostPayloads(aliceDev, bobDev)

            val (signEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val signResp = assertIs<BunkerResponse>((signEvent as NostrConnectEvent).decryptMessage(externalSigner))
            assertEquals("sign-1", signResp.id)
            assertNull(signResp.error)
            val signed = Event.fromJson(signResp.result!!)
            assertEquals("hello via nostrconnect", signed.content)
            assertTrue(GroupKeyStateEvent.isSignedByRoom(signed, groupSigningPubKey))
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `connectNostrConnect without secret echoes ack per Amber fallback`() = runBlocking {
        val aliceDev = createDevice(alice)
        val aliceFrost = frostRepository(aliceDev, this)
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
                aliceDev.room.takeIf { id == groupSigningPubKey }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = MultiRelayLoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepo,
            frostSigningRepository = aliceFrost,
            activeUserPublicKeyProvider = { alice },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { nostrClient, event, relays ->
                nostrClient.publish(event, relays)
                true
            },
        )
        val externalSigner = NostrSignerInternal(KeyPair())
        val externalPubKey = externalSigner.pubKey

        try {
            val uri = "nostrconnect://$externalPubKey?relay=wss%3A%2F%2Frelay.twentyone.ist&name=LegacyClient"
            manager.connectNostrConnect(groupSigningPubKey, uri).getOrThrow()

            val (ackEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val ackResponse = assertIs<BunkerResponse>((ackEvent as NostrConnectEvent).decryptMessage(externalSigner))
            assertEquals(BunkerRequestProcessor.ACK, ackResponse.result)
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `dynamic relay union merges client relays while preserving transport key and existing bunker client`() = runBlocking {
        val aliceDev = createDevice(alice)
        val aliceFrost = frostRepository(aliceDev, this)
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
                aliceDev.room.takeIf { id == groupSigningPubKey }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = MultiRelayLoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepo,
            frostSigningRepository = aliceFrost,
            activeUserPublicKeyProvider = { alice },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { nostrClient, event, relays ->
                nostrClient.publish(event, relays)
                true
            },
        )
        val relayA = RelayUrlNormalizer.normalize("wss://relay.twentyone.ist")
        val relayB = RelayUrlNormalizer.normalize("wss://ephemeral.mantra.press")
        val bunkerSigner = NostrSignerInternal(KeyPair())
        val connectSigner = NostrSignerInternal(KeyPair())

        try {
            val started = manager.startBunker(groupSigningPubKey, listOf(relayA.url)).getOrThrow()
            withTimeout(10.seconds) {
                while (client.activeSubscriptionCount == 0) kotlinx.coroutines.delay(15)
            }
            val parsedBunker = checkNotNull(NostrConnectURI.parseBunker(started.bunkerUri))
            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(BunkerRequestConnect(id = "pair-a", remoteKey = started.transportPublicKey, secret = parsedBunker.secret), started.transportPublicKey, bunkerSigner),
                    relayA,
                ),
            )
            withTimeout(10.seconds) { client.published.receive() }

            val updated = manager.connectNostrConnect(
                groupSigningPubKey,
                "nostrconnect://${connectSigner.pubKey}?relay=wss%3A%2F%2Fephemeral.mantra.press&secret=sec-b&name=MobileApp",
            ).getOrThrow()

            // Same transport keypair preserved, both relays now subscribed, single active listener sub
            assertEquals(started.transportPublicKey, updated.transportPublicKey)
            assertEquals(2, updated.pairedClientCount)
            assertEquals(listOf(relayA.url, relayB.url), updated.relays)
            assertEquals(1, client.activeSubscriptionCount)
            assertEquals(setOf(relayA, relayB), client.listeningRelays.last())

            // Drain connect ack to client B
            withTimeout(10.seconds) { client.published.receive() }

            // Both client A (on relay A) and client B (on relay B) can ping successfully
            assertTrue(client.deliver(NostrConnectEvent.create(BunkerRequestPing(id = "ping-a"), updated.transportPublicKey, bunkerSigner), relayA))
            val (pongAEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val pongA = assertIs<BunkerResponse>((pongAEvent as NostrConnectEvent).decryptMessage(bunkerSigner))
            assertEquals("ping-a", pongA.id)

            assertTrue(client.deliver(NostrConnectEvent.create(BunkerRequestPing(id = "ping-b"), updated.transportPublicKey, connectSigner), relayB))
            val (pongBEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val pongB = assertIs<BunkerResponse>((pongBEvent as NostrConnectEvent).decryptMessage(connectSigner))
            assertEquals("ping-b", pongB.id)

            // Relay union exceeding MAX_BUNKER_RELAYS (5) fails cleanly without breaking existing bunker
            val fourExtra = (1..4).joinToString("&") { "relay=wss%3A%2F%2Fextra$it.example.com" }
            val third = NostrSignerInternal(KeyPair())
            val overflow = manager.connectNostrConnect(groupSigningPubKey, "nostrconnect://${third.pubKey}?$fourExtra&secret=s")
            assertTrue(overflow.isFailure)
            assertEquals(listOf(relayA.url, relayB.url), manager.activeBunkers.value.getValue(groupSigningPubKey).relays)
            assertEquals(2, manager.activeBunkers.value.getValue(groupSigningPubKey).pairedClientCount)
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `publish failure rolls back new pairing and stops freshly started empty bunker`() = runBlocking {
        val aliceDev = createDevice(alice)
        val aliceFrost = frostRepository(aliceDev, this)
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
                aliceDev.room.takeIf { id == groupSigningPubKey }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = MultiRelayLoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepo,
            frostSigningRepository = aliceFrost,
            activeUserPublicKeyProvider = { alice },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { _, _, _ -> false },
        )
        val externalSigner = NostrSignerInternal(KeyPair())

        try {
            val result = manager.connectNostrConnect(
                groupSigningPubKey,
                "nostrconnect://${externalSigner.pubKey}?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=s",
            )
            assertTrue(result.isFailure)
            assertNull(manager.activeBunkers.value[groupSigningPubKey], "fresh bunker with 0 clients must stop on publish failure")
            assertEquals(0, client.activeSubscriptionCount)
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `revokeClient blocks in-flight sign response for revoked client without revoking sibling`() = runBlocking {
        val aliceDev = createDevice(alice)
        val releaseLoad = CompletableDeferred<Unit>()
        val loadStarted = CompletableDeferred<Unit>()
        val signedEvent = Event(
            id = "e".repeat(64),
            pubKey = groupSigningPubKey,
            createdAt = Clock.System.now().epochSeconds,
            kind = 1,
            tags = emptyArray(),
            content = "revoked test",
            sig = "f".repeat(128),
        )
        val fakeFrost = object : FrostSigningRepository by FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY {
            private val session = FrostSigningSession(
                id = "sess".padEnd(64, '0'),
                chatRoomId = groupSigningPubKey,
                coordinatorPublicKey = alice,
                userPublicKey = alice,
                dkgSessionId = ceremonyId,
                threshold = threshold,
                participantCount = participants,
                signerId = 1,
                stage = FrostSigningStage.COMPLETE,
            )

            override suspend fun canSign(chatRoomId: String): Boolean = chatRoomId == groupSigningPubKey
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
            override suspend fun abortExternalSigning(localChatRoom: LocalChatRoom, sessionId: String, reason: String): Boolean = false
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
                aliceDev.room.takeIf { id == groupSigningPubKey }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = MultiRelayLoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepo,
            frostSigningRepository = fakeFrost,
            activeUserPublicKeyProvider = { alice },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { nostrClient, event, relays ->
                nostrClient.publish(event, relays)
                true
            },
        )
        val relay = RelayUrlNormalizer.normalize("wss://relay.twentyone.ist")
        val clientA = NostrSignerInternal(KeyPair())
        val clientB = NostrSignerInternal(KeyPair())

        try {
            val active = manager.connectNostrConnect(
                groupSigningPubKey,
                "nostrconnect://${clientA.pubKey}?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=s1&name=AppA",
            ).getOrThrow()
            withTimeout(10.seconds) { client.published.receive() }

            manager.connectNostrConnect(
                groupSigningPubKey,
                "nostrconnect://${clientB.pubKey}?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=s2&name=AppB",
            ).getOrThrow()
            withTimeout(10.seconds) { client.published.receive() }

            // Start a sign_event from client A and revoke ONLY client A mid-flight
            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(
                        BunkerRequestSign(
                            id = "sign-a",
                            event = EventTemplate(
                                createdAt = Clock.System.now().epochSeconds,
                                kind = 1,
                                tags = emptyArray(),
                                content = "revoked test",
                            ),
                        ),
                        active.transportPublicKey,
                        clientA,
                    ),
                    relay,
                ),
            )
            withTimeout(10.seconds) { loadStarted.await() }
            manager.revokeClient(groupSigningPubKey, clientA.pubKey)
            releaseLoad.complete(Unit)

            // Wait for session completion/abort handling
            withTimeout(10.seconds) {
                manager.activeBunkers.first { it[groupSigningPubKey]?.pendingSessionIds?.isEmpty() == true }
            }
            // Wait briefly for any async error/response frame from clientA's request to flush if emitted,
            // asserting no BunkerResponseEvent with the signed event ever went to clientA.
            kotlinx.coroutines.delay(150)
            while (true) {
                val next = client.published.tryReceive().getOrNull() ?: break
                val resp = (next.first as NostrConnectEvent).decryptMessage(clientA)
                val returnedSignedEvent = (resp as? BunkerResponse)?.error == null &&
                    (resp as? BunkerResponse)?.result?.contains("\"sig\"") == true
                assertFalse(returnedSignedEvent, "revoked client must not receive signed event")
            }

            // Sibling client B remains paired and responsive
            assertEquals(1, manager.activeBunkers.value.getValue(groupSigningPubKey).pairedClientCount)
            assertTrue(
                client.deliver(
                    NostrConnectEvent.create(BunkerRequestPing(id = "ping-sibling"), active.transportPublicKey, clientB),
                    relay,
                ),
            )
            val (pongBEvent, _) = withTimeout(10.seconds) { client.published.receive() }
            val pongB = assertIs<BunkerResponse>((pongBEvent as NostrConnectEvent).decryptMessage(clientB))
            assertEquals("ping-sibling", pongB.id)
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `enforces max 8 paired clients across bunker and nostrconnect pairings`() = runBlocking {
        val aliceDev = createDevice(alice)
        val aliceFrost = frostRepository(aliceDev, this)
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
                aliceDev.room.takeIf { id == groupSigningPubKey }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = MultiRelayLoopbackClient()
        val manager = GroupBunkerManager(
            chatRepository = chatRepo,
            frostSigningRepository = aliceFrost,
            activeUserPublicKeyProvider = { alice },
            scope = scope,
            clientFactory = { client },
            publishConnectAck = { nostrClient, event, relays ->
                nostrClient.publish(event, relays)
                true
            },
        )
        try {
            repeat(8) { idx ->
                val signer = NostrSignerInternal(KeyPair())
                val res = manager.connectNostrConnect(
                    groupSigningPubKey,
                    "nostrconnect://${signer.pubKey}?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=s$idx&name=App$idx",
                )
                assertTrue(res.isSuccess, "client #$idx should pair cleanly")
                withTimeout(10.seconds) { client.published.receive() }
            }
            val ninth = NostrSignerInternal(KeyPair())
            val overflow = manager.connectNostrConnect(
                groupSigningPubKey,
                "nostrconnect://${ninth.pubKey}?relay=wss%3A%2F%2Fephemeral.mantra.press&secret=s8&name=App8",
            )
            assertTrue(overflow.isFailure)
            val active = manager.activeBunkers.value.getValue(groupSigningPubKey)
            assertEquals(8, active.pairedClientCount)
            assertEquals(listOf("wss://relay.twentyone.ist/"), active.relays, "capacity failure must not mutate relays")
        } finally {
            manager.stopAll()
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `NostrConnectDeepLinks queues valid URIs, assigns distinct ids on repeat, and ignores invalid schemes`() = runBlocking {
        NostrConnectDeepLinks.received("bunker://abc")
        assertNull(NostrConnectDeepLinks.currentPending)

        val validKey = KeyPair().pubKey.toHexKey()
        val uri = "nostrconnect://$validKey?relay=wss%3A%2F%2Frelay.twentyone.ist&secret=abc"
        NostrConnectDeepLinks.received(uri)
        val first = assertNotNull(NostrConnectDeepLinks.currentPending)
        assertEquals(uri, first.rawUri)
        NostrConnectDeepLinks.consumed(first)
        assertNull(NostrConnectDeepLinks.currentPending)

        NostrConnectDeepLinks.received(uri)
        val second = assertNotNull(NostrConnectDeepLinks.currentPending)
        assertNotEquals(first.id, second.id)
        NostrConnectDeepLinks.consumed(second)
    }
}
