package mobi.giza.compose.network.relays

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.ReqCmd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Relay
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.repository.CachingImportRepository
import mobi.giza.compose.repository.RelayRepository
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The relay observer follows the identity that is open, and stops following the one
 * that was.
 *
 * Before Phase 2 of docs/multiple-profiles.md it kept one observer per pubkey and only
 * ever cancelled the one for the pubkey being started, so after a switch the previous
 * identity's observer was still feeding the pool -- and the pool followed whichever
 * relay list emitted last. The regression this pins is exactly that: after switching
 * from A to B, a re-emission of A's relay list changes nothing.
 */
class RelaysSocketManagerSwitchJvmTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val scope = CoroutineScope(Job() + Dispatchers.Default)

    private val keyA = PrivateKey(ByteVector32("0a".repeat(32)))
    private val keyB = PrivateKey(ByteVector32("0b".repeat(32)))

    /** Each identity's relay list, as the database would emit it. */
    private val relayLists = mutableMapOf<String, MutableStateFlow<List<Relay>>>()

    private val relayRepository = object : RelayRepository {
        override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> =
            relayLists.getOrPut(publicKey) { MutableStateFlow(emptyList()) }
    }

    private fun prefsStore(name: String) = PreferenceDataStoreFactory.createWithPath {
        temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
    }

    private fun identity(key: PrivateKey) = Identity.signing(
        id = key.publicKey().xOnly().toWalletId(),
        kind = IdentityKind.NostrSecret,
        nostrPrivateKey = key,
        userPrefs = UserPrefs(prefsStore("user")),
        internalPrefs = InternalPrefs(prefsStore("internal")),
    )

    private fun relays(key: PrivateKey, vararg urls: String) =
        urls.map { Relay(publicKey = key.nostrPublicKeyHex(), type = "user", url = it, read = true, write = true) }

    private fun emit(key: PrivateKey, vararg urls: String) {
        relayLists.getOrPut(key.nostrPublicKeyHex()) { MutableStateFlow(emptyList()) }.value = relays(key, *urls)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    private suspend fun RelaysSocketManager.awaitRelays(expected: Set<String>) = withTimeout(5_000) {
        while (relayUrls != expected) delay(20)
    }

    @Test
    fun `after a switch the pool follows the new identity, and the old one's list no longer moves it`() = runBlocking<Unit> {
        val activeIdentity = MutableStateFlow<Identity?>(null)
        emit(keyA, "wss://a-one.example", "wss://a-two.example")
        emit(keyB, "wss://b.example")
        val manager = RelaysSocketManager(
            activeIdentityStateFlow = activeIdentity,
            nostrSocketClientFactory = SwitchFakeSocketClientFactory(),
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            relayRepository = relayRepository,
            scope = scope,
        )

        activeIdentity.value = identity(keyA)
        manager.awaitRelays(setOf("wss://a-one.example", "wss://a-two.example"))

        // The switch: cleared, then the next one.
        activeIdentity.value = null
        activeIdentity.value = identity(keyB)
        manager.awaitRelays(setOf("wss://b.example"))

        // A's list moves on -- as it would when a sync for A's rows lands -- and the pool
        // must not care: A is not open.
        emit(keyA, "wss://a-three.example")
        delay(500)
        assertEquals(setOf("wss://b.example"), manager.relayUrls)

        // B's list moves on, and the pool does follow.
        emit(keyB, "wss://b.example", "wss://b-two.example")
        manager.awaitRelays(setOf("wss://b.example", "wss://b-two.example"))
    }

    @Test
    fun `an identity whose list is still empty leaves the pool as it was`() = runBlocking<Unit> {
        val activeIdentity = MutableStateFlow<Identity?>(null)
        emit(keyA, "wss://a.example")
        val manager = RelaysSocketManager(
            activeIdentityStateFlow = activeIdentity,
            nostrSocketClientFactory = SwitchFakeSocketClientFactory(),
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            relayRepository = relayRepository,
            scope = scope,
        )
        activeIdentity.value = identity(keyA)
        manager.awaitRelays(setOf("wss://a.example"))

        // B has no relay list yet: nothing is known to replace A's with, and the pool
        // keeps what it had -- the behaviour `updateRelayPools` has always had for an
        // empty list, unchanged by the switch.
        activeIdentity.value = null
        activeIdentity.value = identity(keyB)
        delay(500)
        assertEquals(setOf("wss://a.example"), manager.relayUrls)

        emit(keyB, "wss://b.example")
        manager.awaitRelays(setOf("wss://b.example"))
    }

    @Test
    fun `updating user relays preserves DM relays added for live subscriptions`() = runBlocking<Unit> {
        val activeIdentity = MutableStateFlow<Identity?>(null)
        emit(keyA, "wss://a-one.example")
        val factory = SwitchFakeSocketClientFactory()
        val manager = RelaysSocketManager(
            activeIdentityStateFlow = activeIdentity,
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            relayRepository = relayRepository,
            scope = scope,
        )
        activeIdentity.value = identity(keyA)
        manager.awaitRelays(setOf("wss://a-one.example"))

        val dmRelay = "wss://dm.twentyone.example"
        val liveFlow = manager.openLiveSubscription(
            ReqCmd(subId = "live-dm", filters = emptyList()),
            dmRelay,
        )
        val liveJob = launch(Dispatchers.Default) { liveFlow.collect {} }
        manager.awaitRelays(setOf("wss://a-one.example", dmRelay))

        // Updating user relays (e.g. from kind:10002 / Relay table re-emission or edit) must
        // NOT evict dmRelay that carries an active live subscription.
        emit(keyA, "wss://a-one.example", "wss://a-two.example")
        manager.awaitRelays(setOf("wss://a-one.example", "wss://a-two.example", dmRelay))

        // Removing a-one keeps a-two and dmRelay intact, even if dmRelay is also removed from user relays.
        emit(keyA, "wss://a-one.example", "wss://a-two.example", dmRelay)
        manager.awaitRelays(setOf("wss://a-one.example", "wss://a-two.example", dmRelay))
        emit(keyA, "wss://a-two.example")
        manager.awaitRelays(setOf("wss://a-two.example", dmRelay))
        assertTrue(factory.created[dmRelay]?.closed == false, "live DM relay socket must stay open")

        liveJob.cancel()
        manager.closeLiveSubscription("live-dm", dmRelay)
    }

    @Test
    fun `publishEvent snapshots userRelays immutably before collection so concurrent relay updates do not fan out or throw`() = runBlocking<Unit> {
        val activeIdentity = MutableStateFlow<Identity?>(null)
        emit(keyA, "wss://a-one.example")
        val factory = SwitchFakeSocketClientFactory()
        val manager = RelaysSocketManager(
            activeIdentityStateFlow = activeIdentity,
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            relayRepository = relayRepository,
            scope = scope,
        )
        activeIdentity.value = identity(keyA)
        manager.awaitRelays(setOf("wss://a-one.example"))

        // Ensure an unrelated socket is present in the pool (which an empty targetRelays would fan out to).
        val unrelatedRelay = "wss://unrelated-room.example"
        val liveFlow = manager.openLiveSubscription(
            ReqCmd(subId = "live-unrelated", filters = emptyList()),
            unrelatedRelay,
        )
        val liveJob = launch(Dispatchers.Default) { liveFlow.collect {} }
        manager.awaitRelays(setOf("wss://a-one.example", unrelatedRelay))

        val event = NostrEvent(
            id = "ab".repeat(32),
            pubKey = keyA.nostrPublicKeyHex(),
            kind = 1,
            tags = emptyArray(),
            content = "snapshot test",
            sig = "cd".repeat(64),
        )

        // Build the cold publish flow BEFORE a concurrent relay update replaces userRelays.
        val publishFlow = manager.publishEvent(event)
        emit(keyA, "wss://a-two.example")
        manager.awaitRelays(setOf("wss://a-two.example", unrelatedRelay))

        val results = withTimeout(2_000) { publishFlow.toList() }
        assertEquals(listOf("wss://a-one.example"), results.map { it.relayUrl })
        assertTrue(
            factory.created[unrelatedRelay]?.sentEvents?.isEmpty() == true,
            "cold publish flow must never fan out to unrelated pool sockets",
        )
        assertTrue(
            factory.created["wss://a-two.example"]?.sentEvents?.isEmpty() == true,
            "cold publish flow must target the pre-update snapshot, not later relay mutations",
        )

        liveJob.cancel()
        manager.closeLiveSubscription("live-unrelated", unrelatedRelay)
    }
}

private class SwitchFakeSocketClientFactory : NostrSocketClientFactory {
    val created = mutableMapOf<String, SwitchFakeNostrSocketClient>()

    override fun create(
        wssUrl: String,
        incomingCompressionEnabled: Boolean,
        onSocketConnectionOpened: SocketConnectionOpenedCallback?,
        onSocketConnectionClosed: SocketConnectionClosedCallback?,
        onSocketConnectionReopened: SocketConnectionReopenedCallback?,
    ): NostrSocketClient = SwitchFakeNostrSocketClient(wssUrl).also { created[wssUrl] = it }
}

private class SwitchFakeNostrSocketClient(override val socketUrl: String) : NostrSocketClient {
    var closed = false
    val sentEvents = mutableListOf<JsonObject>()
    private val _incomingMessages = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 8)
    override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incomingMessages.asSharedFlow()
    override var autoReconnect: Boolean = false
    override suspend fun close() { closed = true }
    override suspend fun ensureSocketConnectionOrThrow() = Unit
    override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
    override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
    override suspend fun sendCLOSE(subscriptionId: String) = Unit
    override suspend fun sendCOUNT(data: JsonObject): String = "unused"
    override suspend fun sendEVENT(signedEvent: JsonObject) {
        sentEvents += signedEvent
        val id = signedEvent["id"]?.jsonPrimitive?.content ?: return
        _incomingMessages.emit(NostrIncomingMessage.OkMessage(eventId = id, success = true, message = ""))
    }
    override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
}
