package mobi.giza.compose.extension

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.UnsignedNostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.exceptions.LocalOnlyEventException
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.MarmotStandIn
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.RelayPool
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.network.sockets.buildNostrEVENTMessage
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.CachingImportRepository

/**
 * Verifies the engine seams hosts rely on: `HostKind.localOnly` refusal across outbound and
 * group-signing boundaries, `HostLifecycleHooks` ordering around account forget and DB wipe,
 * and `Relays.installHostDmRelayOverrides`.
 */
class HostLocalOnlyAndLifecycleJvmTest {
    private val db: GizaDatabase =
        getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    private val localOnlyKind = 31950
    private val sender = NostrSignerSync(KeyPair(privKey = ByteArray(32) { (it + 1).toByte() }))
    private val recipient = NostrSignerSync(KeyPair(privKey = ByteArray(32) { (it + 33).toByte() }))

    @AfterTest
    fun tearDown() {
        HostExtensions.install(GizaExtensions.NONE)
        Relays.resetHostDmRelayOverridesForTest()
        db.close()
    }

    private fun signedEvent(kind: Int): Event =
        sender.signNormal(
            createdAt = 1_797_811_200L,
            kind = kind,
            tags = emptyArray(),
            content = """{"k":"v"}""",
        )

    private fun withLocalOnlyKind(block: suspend () -> Unit) = runBlocking {
        HostExtensions.install(GizaExtensions(listOf(HostKind(localOnlyKind, localOnly = true))))
        try {
            block()
        } finally {
            HostExtensions.install(GizaExtensions.NONE)
        }
    }

    @Test
    fun `buildNostrEVENTMessage refuses a localOnly host kind and allows others`() {
        val localJson = Json.parseToJsonElement(signedEvent(localOnlyKind).toJson()).jsonObject
        val otherJson = Json.parseToJsonElement(signedEvent(localOnlyKind + 1).toJson()).jsonObject

        HostExtensions.install(GizaExtensions(listOf(HostKind(localOnlyKind, localOnly = true))))
        val refused = assertFailsWith<LocalOnlyEventException> { localJson.buildNostrEVENTMessage() }
        assertEquals(localOnlyKind, refused.kind)
        assertEquals("a relay", refused.path)
        assertTrue(otherJson.buildNostrEVENTMessage().contains("EVENT"))
    }

    @Test
    fun `relay pool refuses a localOnly host kind before opening any socket`() = withLocalOnlyKind {
        val sockets = mutableListOf<String>()
        val factory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient {
                sockets += wssUrl
                error("no socket should be opened for a local-only event")
            }
        }
        val pool = RelayPool(
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        try {
            val row = NostrEvent.fromEvent(signedEvent(localOnlyKind))!!
            val refused = assertFailsWith<LocalOnlyEventException> {
                pool.publishEvent(row, setOf(RelayDTO(url = "wss://relay.example", read = true, write = true)))
            }
            assertEquals(localOnlyKind, refused.kind)
            assertEquals(emptyList(), sockets)
        } finally {
            pool.closePool()
        }
    }

    @Test
    fun `both MarmotDirectMessage wrap overloads refuse a localOnly host kind`() = withLocalOnlyKind {
        val event = signedEvent(localOnlyKind)
        assertFailsWith<LocalOnlyEventException> {
            MarmotDirectMessage.wrap(sender, recipient.pubKey, event.kind, event.createdAt, event.tags, event.content)
        }
        assertFailsWith<LocalOnlyEventException> {
            MarmotDirectMessage.wrap(
                NostrSignerInternal(sender.keyPair),
                recipient.pubKey,
                event.kind,
                event.createdAt,
                event.tags,
                event.content,
            )
        }

        // A non-local-only host kind wraps normally.
        val allowed = signedEvent(localOnlyKind + 1)
        val wrapped = MarmotDirectMessage.wrap(
            sender,
            recipient.pubKey,
            allowed.kind,
            allowed.createdAt,
            allowed.tags,
            allowed.content,
        )
        assertTrue(wrapped.id.length == 64)
    }

    @Test
    fun `FrostSigningManager refuses a localOnly host kind before touching keys`() = withLocalOnlyKind {
        val room = LocalChatRoom(
            chatRoom = ChatRoom(
                id = "11".repeat(32),
                userPublicKey = sender.pubKey,
                subject = null,
                description = null,
                mlsGroupState = null,
            ),
        )
        val template = EventTemplate<Event>(
            createdAt = 1_797_811_200L,
            kind = localOnlyKind,
            tags = emptyArray(),
            content = "{}",
        )
        val refused = assertFailsWith<LocalOnlyEventException> {
            FrostSigningManager.proposeSigningBatch(
                database = db,
                localChatRoom = room,
                userPublicKey = sender.pubKey,
                lead = template,
                dependents = { emptyList() },
            )
        }
        assertEquals(localOnlyKind, refused.kind)
        assertEquals("a group signing proposal", refused.path)
    }

    @Test
    fun `NIP-17 and Marmot outbound senders enforce HostExtensions localOnly refusal`() {
        val root = File("src/commonMain/kotlin/mobi/giza/compose")
        for ((path, expected) in listOf(
            "database/repository/DatabaseChatRepository.kt" to
                """HostExtensions.current.refuseLocalOnly(current.kind, "a gift wrap")""",
            "database/dao/MarmotOutboundDao.kt" to
                """HostExtensions.current.refuseLocalOnly(marmotInnerEvent.kind, "a Marmot message")""",
            "database/dao/NostrNip17Dao.kt" to
                """HostExtensions.current.refuseLocalOnly(giftWrapPayload.kind, "a gift wrap")""",
        )) {
            val count = Regex(Regex.escape(expected)).findAll(root.resolve(path).readText()).count()
            assertTrue(count >= 1, "$path no longer enforces localOnly refusal")
        }
    }

    @Test
    fun `direct persistAndBroadcastGiftWrap refuses a localOnly payload before persisting or queueing`() = withLocalOnlyKind {
        val payload = GiftWrapPayload(
            id = "p".repeat(64),
            chatRoomId = "r".repeat(64),
            publicKey = sender.pubKey,
            kind = localOnlyKind,
            tags = emptyArray(),
            content = "secret",
            createdAt = Instant.fromEpochSeconds(1_797_811_200L),
        )
        val seal = sender.signNormal<SealEvent>(
            createdAt = 1_797_811_200L,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = sender.nip44Encrypt("""{"kind":$localOnlyKind,"content":"secret"}""", recipient.pubKey),
        )
        val giftWrap = GiftWrapEvent.create(event = seal, recipientPubKey = recipient.pubKey, createdAt = 1_797_811_300L)

        val refused = assertFailsWith<LocalOnlyEventException> {
            db.nostrNip17Dao().persistAndBroadcastGiftWrap(
                giftWrapPayload = payload,
                sealedRumorEvent = seal,
                giftWrapEvent = giftWrap,
                receiverPublicKey = PTag(recipient.pubKey, null),
            )
        }
        assertEquals(localOnlyKind, refused.kind)
        assertNull(db.nostrEventDao().getNostrEventById(giftWrap.id))
        assertTrue(
            db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
                .none { it.nostrEventId == giftWrap.id },
        )
    }

    @Test
    fun `direct encryptAndSendMarmotInnerEventTx refuses a localOnly inner event before queueing`() = withLocalOnlyKind {
        val marmot = DatabaseMarmotRepository(
            database = db,
            scope = CoroutineScope(Dispatchers.Unconfined),
            keyPackageClientName = "test",
        )
        val peer = MarmotStandIn()
        MarmotStandIn.seedProfile(db, sender.pubKey, "us")
        val roomId = peer.inviteApp(db, marmot, sender.keyPair, peer.createGroup("local-only-tx"))
        val localRoom = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        val mlsGroup = assertNotNull(localRoom.chatRoom.toMlsGroup())
        val inner = MarmotInnerEvent(
            id = "m".repeat(64),
            publicKey = sender.pubKey,
            chatRoomId = roomId,
            kind = localOnlyKind,
            tags = emptyArray(),
            content = "secret",
            createdAt = Instant.fromEpochSeconds(1_797_811_200L),
        )

        val beforeEvents = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size
        val refused = assertFailsWith<LocalOnlyEventException> {
            db.marmotOutboundDao().encryptAndSendMarmotInnerEventTx(
                localChatRoom = localRoom,
                mlsGroup = mlsGroup,
                marmotInnerEvent = inner,
                senderPublicKey = sender.pubKey,
            )
        }
        assertEquals(localOnlyKind, refused.kind)
        assertEquals(beforeEvents, db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size)
    }

    @Test
    fun `lifecycle hooks run in order around forgetLocalAccount and wipeDatabase`() = runBlocking {
        val calls = mutableListOf<String>()
        val owner = sender.pubKey
        val hooks = object : HostLifecycleHooks {
            override suspend fun prepareForgetOwner(publicKey: HexKey) {
                val present = db.unsignedNostrEventDao().getAUnsignedNostrEvents().any { it.pubKey == publicKey }
                calls += "prepareForgetOwner:$publicKey:present=$present"
            }

            override suspend fun forgetOwner(publicKey: HexKey) {
                val present = db.unsignedNostrEventDao().getAUnsignedNostrEvents().any { it.pubKey == publicKey }
                calls += "forgetOwner:$publicKey:present=$present"
            }

            override suspend fun prepareWipeData() {
                calls += "prepareWipeData:count=${db.unsignedNostrEventDao().getAUnsignedNostrEvents().size}"
            }

            override suspend fun wipeData() {
                calls += "wipeData:count=${db.unsignedNostrEventDao().getAUnsignedNostrEvents().size}"
            }
        }
        val repo = DatabaseNostrRepository(
            database = db,
            scope = CoroutineScope(Dispatchers.Unconfined),
            lifecycleHooks = hooks,
        )

        db.unsignedNostrEventDao().upsert(
            UnsignedNostrEvent(pubKey = owner, kind = 1, tags = emptyArray(), content = "hi")
        )
        repo.prepareForgetLocalAccount(owner)
        repo.forgetLocalAccount(owner)
        assertEquals(
            listOf(
                "prepareForgetOwner:$owner:present=true",
                "prepareForgetOwner:$owner:present=true",
                "forgetOwner:$owner:present=false",
            ),
            calls,
        )

        calls.clear()
        db.unsignedNostrEventDao().upsert(
            UnsignedNostrEvent(pubKey = owner, kind = 1, tags = emptyArray(), content = "again")
        )
        repo.wipeDatabase()
        assertEquals(
            listOf(
                "prepareWipeData:count=1",
                "wipeData:count=0",
            ),
            calls,
        )
    }

    @Test
    fun `host DM relay overrides merge into relay sets and clear cleanly on reset`() {
        val relayUrl = "wss://host-override.example/"
        assertFalse(Relays.DefaultDMRelayList.any { it.url == relayUrl })

        Relays.installHostDmRelayOverrides(raw = "wss://host-override.example")
        assertTrue(Relays.DefaultDMRelayList.first().url == relayUrl)
        assertTrue(Relays.bootstrapInboxRelaySet.any { it.url == relayUrl })
        assertTrue(Relays.eventFinderRelaySet.any { it.url == relayUrl })
        assertTrue(Relays.eventPublishRelaySet.any { it.url == relayUrl })
        assertTrue(Relays.negentropicRelaySet.any { it.url == relayUrl })
        assertTrue(Relays.DefaultSearchRelayList.any { it.url == relayUrl })

        Relays.resetHostDmRelayOverridesForTest()
        assertFalse(Relays.DefaultDMRelayList.any { it.url == relayUrl })
        assertFalse(Relays.bootstrapInboxRelaySet.any { it.url == relayUrl })
    }
}
