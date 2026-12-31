package mobi.giza.compose.ui.view.model

import mobi.giza.compose.managers.NotaryEngine
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.UnsignedNostrEvent
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.MarmotRepository
import mobi.giza.compose.repository.NostrRepository
import okio.Path.Companion.toPath

@OptIn(ExperimentalCoroutinesApi::class)
class NotaryRetryJvmTest {

    private lateinit var prefsDir: java.io.File
    private val keyPair = KeyPair()
    private val pubKey = keyPair.pubKey.toHexKey()

    @BeforeTest
    fun setUp() {
        prefsDir = Files.createTempDirectory("giza-notary-retry").toFile()
    }

    @AfterTest
    fun tearDown() {
        prefsDir.deleteRecursively()
    }

    private fun remoteIdentity(signer: NostrSigner): Identity {
        val id = PrivateKey(keyPair.privKey!!).publicKey().xOnly().toWalletId()
        val config = RemoteSignerConfig(
            userPublicKey = pubKey,
            remoteSignerPublicKey = pubKey,
            relays = listOf("wss://relay.example"),
            clientPrivateKey = PrivateKey(ByteArray(32) { 1 }),
            hostKeySeed = ByteArray(32) { 2 },
        )
        return Identity.remoteSigner(
            id = id,
            config = config,
            signer = signer,
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("user.preferences_pb").path.toPath() }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("internal.preferences_pb").path.toPath() }),
        )
    }

    private class ScriptedSigner(
        private val delegate: NostrSignerInternal,
        private val onSign: suspend (createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String) -> Event = { c, k, t, content ->
            delegate.sign(c, k, t, content)
        },
    ) : NostrSigner(delegate.pubKey) {
        override fun isWriteable(): Boolean = true

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T : Event> sign(
            createdAt: Long,
            kind: Int,
            tags: Array<Array<String>>,
            content: String,
        ): T = onSign(createdAt, kind, tags, content) as T

        override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip04Encrypt(plaintext, toPublicKey)
        override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip04Decrypt(ciphertext, fromPublicKey)
        override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip44Encrypt(plaintext, toPublicKey)
        override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip44Decrypt(ciphertext, fromPublicKey)
        override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent = delegate.decryptZapEvent(event)
        override suspend fun deriveKey(nonce: HexKey): HexKey = throw UnsupportedOperationException()
        override suspend fun signPsbt(psbtHex: String): String = delegate.signPsbt(psbtHex)
        override fun hasForegroundSupport(): Boolean = true
    }

    @Test
    fun `metadata publishes to the finder relays used by manual rebroadcast`() = runTest {
        val signer = ScriptedSigner(NostrSignerInternal(keyPair))
        val unsignedRow = UnsignedNostrEvent(
            id = 41L,
            pubKey = pubKey,
            kind = MetadataEvent.KIND,
            tags = emptyArray(),
            content = "{\"name\":\"Bob\"}",
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )
        val unsignedQueue = MutableStateFlow(listOf(unsignedRow))
        var publishedRelays: List<String>? = null

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = unsignedQueue
            override suspend fun publishNostrEvent(
                unsignedNostrEvent: UnsignedNostrEvent,
                nostrEvent: NostrEvent,
                relayURLs: List<String>,
                activeKeyPair: KeyPair,
            ) {
                publishedRelays = relayURLs
                unsignedQueue.value = emptyList()
            }
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = emptyFlow()
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = emptyFlow()
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> = emptyFlow()
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        try {
            NotaryEngine(
                activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialKeyPackageDelay = Duration.ZERO,
                elapsedMillis = { testScheduler.currentTime },
            )
            runCurrent()

            assertEquals(
                mobi.giza.compose.nostr.Relays.eventFinderRelaySet.map { it.url }.toSet(),
                publishedRelays?.toSet(),
            )
        } finally {
            notaryScope.cancel()
        }
    }

    @Test
    fun `lone transient timeout on unsigned event is automatically retried with backoff until it succeeds`() = runTest {
        val delegate = NostrSignerInternal(keyPair)
        val signAttempts = AtomicInteger(0)
        val signer = ScriptedSigner(delegate) { c, k, t, content ->
            val attempt = signAttempts.incrementAndGet()
            if (attempt <= 2) throw SignerExceptions.TimedOutException("remote bunker offline #$attempt")
            delegate.sign(c, k, t, content)
        }
        val unsignedRow = UnsignedNostrEvent(
            id = 42L,
            pubKey = pubKey,
            kind = 1,
            tags = emptyArray(),
            content = "retry me",
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )
        val unsignedQueue = MutableStateFlow(listOf(unsignedRow))
        val published = mutableListOf<Long>()

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = unsignedQueue
            override suspend fun publishNostrEvent(
                unsignedNostrEvent: UnsignedNostrEvent,
                nostrEvent: NostrEvent,
                relayURLs: List<String>,
                activeKeyPair: KeyPair,
            ) {
                published += unsignedNostrEvent.id
                unsignedQueue.value = emptyList()
            }
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = emptyFlow()
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = emptyFlow()
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> = emptyFlow()
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        try {
            NotaryEngine(
                activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialRetryBackoff = 5.seconds,
                maxRetryBackoff = 60.seconds,
                maxTransientRetries = 5,
                initialKeyPackageDelay = Duration.ZERO,
                elapsedMillis = { testScheduler.currentTime },
            )

            runCurrent()
            assertEquals(1, signAttempts.get(), "initial attempt runs immediately")
            assertEquals(emptyList(), published)

            // Backoff 1: 5s -> attempt 2 (still times out)
            advanceTimeBy(4.seconds)
            runCurrent()
            assertEquals(1, signAttempts.get(), "must not retry before 5s backoff elapses")

            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(2, signAttempts.get(), "second attempt runs after 5s backoff")
            assertEquals(emptyList(), published)

            // Backoff 2: 10s -> attempt 3 succeeds without any external Room emission
            advanceTimeBy(9.seconds)
            runCurrent()
            assertEquals(2, signAttempts.get(), "exponential backoff holds until 10s")

            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(3, signAttempts.get())
            assertEquals(listOf(42L), published)
        } finally {
            notaryScope.cancel()
        }
    }

    @Test
    fun `failed delivery receipt flush retries after a later debt leaves the oldest unchanged`() = runTest {
        val signer = ScriptedSigner(NostrSignerInternal(keyPair))
        val oldest = Instant.fromEpochSeconds(1_700_000_000)
        val owed = MutableSharedFlow<Instant?>(replay = 1, extraBufferCapacity = 4)
        owed.tryEmit(oldest)
        val flushAttempts = AtomicInteger(0)

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = emptyFlow()
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = emptyFlow()
            override fun observeOldestOwedDeliveryReceipt(publicKey: HexKey): Flow<Instant?> = owed
            override suspend fun flushDeliveryReceipts(publicKey: HexKey): Int {
                if (flushAttempts.incrementAndGet() == 1) throw IllegalStateException("database locked")
                owed.tryEmit(null)
                return 1
            }
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = emptyFlow()
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> = emptyFlow()
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        try {
            NotaryEngine(
                activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialRetryBackoff = 5.seconds,
                maxRetryBackoff = 60.seconds,
                maxTransientRetries = 1,
                initialKeyPackageDelay = Duration.ZERO,
                elapsedMillis = { testScheduler.currentTime },
            )

            runCurrent()
            assertEquals(1, flushAttempts.get())

            owed.tryEmit(oldest)
            runCurrent()
            assertEquals(1, flushAttempts.get(), "a later debt must not start a concurrent flush")

            advanceTimeBy(4.seconds)
            runCurrent()
            assertEquals(1, flushAttempts.get(), "retry ran before its backoff")

            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(2, flushAttempts.get(), "unchanged oldest suppressed the retry after a later debt")
        } finally {
            notaryScope.cancel()
        }
    }

    @Test
    fun `a debt arriving during a successful flush is not marked complete`() = runTest {
        val signer = ScriptedSigner(NostrSignerInternal(keyPair))
        val firstDebt = Instant.fromEpochSeconds(1_700_000_000)
        val secondDebt = firstDebt + 1.seconds
        val owed = MutableSharedFlow<Instant?>(replay = 1, extraBufferCapacity = 4)
        owed.tryEmit(firstDebt)
        val flushAttempts = AtomicInteger(0)

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = emptyFlow()
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = emptyFlow()
            override fun observeOldestOwedDeliveryReceipt(publicKey: HexKey): Flow<Instant?> = owed
            override suspend fun flushDeliveryReceipts(publicKey: HexKey): Int {
                when (flushAttempts.incrementAndGet()) {
                    1 -> {
                        owed.tryEmit(secondDebt)
                        // Let Room's requery become the latest snapshot before A's bookkeeping.
                        yield()
                    }
                    2 -> owed.tryEmit(null)
                }
                return 1
            }
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = emptyFlow()
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> = emptyFlow()
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        try {
            NotaryEngine(
                activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialKeyPackageDelay = Duration.ZERO,
                elapsedMillis = { testScheduler.currentTime },
            )

            runCurrent()
            assertEquals(2, flushAttempts.get(), "the newer debt was mistaken for the snapshot just flushed")
        } finally {
            notaryScope.cancel()
        }
    }

    @Test
    fun `lone transient failures on gift wrap, marmot inner event, and key package bundle are automatically retried`() = runTest {
        val signer = ScriptedSigner(NostrSignerInternal(keyPair))
        val giftWrapAttempts = AtomicInteger(0)
        val marmotAttempts = AtomicInteger(0)
        val keyPackageAttempts = AtomicInteger(0)

        val giftWrapRow = GiftWrapPayload(
            id = "gw-1",
            publicKey = pubKey,
            chatRoomId = "room-1",
            kind = ChatMessageEvent.KIND,
            tags = emptyArray(),
            content = "hello",
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )
        val marmotRow = MarmotInnerEvent(
            id = "marmot-1",
            publicKey = pubKey,
            chatRoomId = "room-1",
            tags = emptyArray(),
            content = "hello group",
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )

        val giftWrapQueue = MutableStateFlow(listOf(giftWrapRow))
        val marmotQueue = MutableStateFlow(listOf(marmotRow))
        val activeBundles = MutableStateFlow<List<MarmotKeyPackageBundle>>(emptyList())
        val completed = mutableSetOf<String>()

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = emptyFlow()
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = giftWrapQueue
            override suspend fun sealGiftWrapPayload(giftWrapPayload: GiftWrapPayload, signer: NostrSigner): Boolean {
                if (giftWrapAttempts.incrementAndGet() == 1) {
                    throw SignerExceptions.TimedOutException("gift wrap timeout")
                }
                completed += "gift-wrap"
                giftWrapQueue.value = emptyList()
                return true
            }
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = marmotQueue
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> = activeBundles
            override suspend fun encryptAndSendMarmotInnerEvent(marmotInnerEvent: MarmotInnerEvent, signer: NostrSigner) {
                if (marmotAttempts.incrementAndGet() == 1) {
                    throw SignerExceptions.TimedOutException("marmot timeout")
                }
                completed += "marmot"
                marmotQueue.value = emptyList()
            }
            // The notary fills missing slots (docs/post-quantum-ciphersuites.md, Phase 3).
            override suspend fun refillMarmotKeyPackageSlots(signer: NostrSigner, profiles: Set<MarmotProfile>) {
                if (keyPackageAttempts.incrementAndGet() == 1) {
                    throw SignerExceptions.TimedOutException("key package timeout")
                }
                completed += "key-package"
            }
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        try {
            NotaryEngine(
                activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialRetryBackoff = 5.seconds,
                maxRetryBackoff = 60.seconds,
                maxTransientRetries = 3,
                initialKeyPackageDelay = Duration.ZERO,
                elapsedMillis = { testScheduler.currentTime },
            )

            runCurrent()
            assertEquals(1, giftWrapAttempts.get())
            assertEquals(1, marmotAttempts.get())
            assertEquals(1, keyPackageAttempts.get())
            assertEquals(emptySet(), completed)

            advanceTimeBy(5.seconds)
            runCurrent()
            assertEquals(2, giftWrapAttempts.get())
            assertEquals(2, marmotAttempts.get())
            assertEquals(2, keyPackageAttempts.get())
            assertEquals(setOf("gift-wrap", "marmot", "key-package"), completed)
        } finally {
            notaryScope.cancel()
        }
    }

    @Test
    fun `manual rejection is not auto-retried and does not block subsequent rows, and cancellation stops pending retries`() = runTest {
        val delegate = NostrSignerInternal(keyPair)
        val attemptsByContent = mutableMapOf<String, Int>()
        val signer = ScriptedSigner(delegate) { c, k, t, content ->
            attemptsByContent[content] = (attemptsByContent[content] ?: 0) + 1
            when (content) {
                "rejected-row" -> throw SignerExceptions.ManuallyUnauthorizedException("user tapped reject")
                "timeout-row" -> throw SignerExceptions.TimedOutException("always offline")
                else -> delegate.sign(c, k, t, content)
            }
        }

        val rowRejected = UnsignedNostrEvent(id = 1L, pubKey = pubKey, kind = 1, tags = emptyArray(), content = "rejected-row", createdAt = Instant.fromEpochSeconds(1_700_000_001))
        val rowAllowed = UnsignedNostrEvent(id = 2L, pubKey = pubKey, kind = 1, tags = emptyArray(), content = "allowed-row", createdAt = Instant.fromEpochSeconds(1_700_000_002))
        val rowTimeout = UnsignedNostrEvent(id = 3L, pubKey = pubKey, kind = 1, tags = emptyArray(), content = "timeout-row", createdAt = Instant.fromEpochSeconds(1_700_000_003))
        val unsignedQueue = MutableStateFlow(listOf(rowRejected, rowAllowed, rowTimeout))
        val published = mutableListOf<Long>()

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = unsignedQueue
            override suspend fun publishNostrEvent(
                unsignedNostrEvent: UnsignedNostrEvent,
                nostrEvent: NostrEvent,
                relayURLs: List<String>,
                activeKeyPair: KeyPair,
            ) {
                published += unsignedNostrEvent.id
                unsignedQueue.value = unsignedQueue.value.filterNot { it.id == unsignedNostrEvent.id }
            }
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = emptyFlow()
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = emptyFlow()
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> = emptyFlow()
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        NotaryEngine(
            activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
            nostrRepository = nostrRepo,
            chatRepository = chatRepo,
            marmotRepository = marmotRepo,
            scope = notaryScope,
            initialRetryBackoff = 5.seconds,
            maxRetryBackoff = 60.seconds,
            maxTransientRetries = 5,
            initialKeyPackageDelay = Duration.ZERO,
            elapsedMillis = { testScheduler.currentTime },
        )

        runCurrent()
        assertEquals(listOf(2L), published, "allowed row still publishes behind a rejected row")
        assertEquals(1, attemptsByContent["rejected-row"], "manual rejection must not be retried on the table write from row 2")
        assertEquals(1, attemptsByContent["timeout-row"])

        // Advance past first retry backoff (5s): timeout-row retries once, rejected-row stays at 1.
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(1, attemptsByContent["rejected-row"], "manually rejected row must never auto-retry")
        assertEquals(2, attemptsByContent["timeout-row"])

        // Cancel scope while timeout-row has a pending 10s retry: no further retries may fire.
        notaryScope.cancel()
        advanceTimeBy(120.seconds)
        runCurrent()
        assertEquals(1, attemptsByContent["rejected-row"])
        assertEquals(2, attemptsByContent["timeout-row"])
    }

    @Test
    fun `MarmotDirectMessage wrap rejects a mismatched seal returned by remote signer`() = runTest {
        val delegate = NostrSignerInternal(keyPair)
        val tamperedSigner = ScriptedSigner(delegate) { c, k, t, content ->
            delegate.sign<SealEvent>(c + 1, k, t, content)
        }

        assertFailsWith<IllegalArgumentException> {
            MarmotDirectMessage.wrap(
                signer = tamperedSigner,
                recipientPublicKey = KeyPair().pubKey.toHexKey(),
                kind = ChatMessageEvent.KIND,
                createdAt = 1_700_000_000L,
                tags = emptyArray(),
                content = "secret",
            )
        }
    }

    @Test
    fun `active KeyPackage bundle on startup triggers broadcast backfill onto current DM relays`() = runTest {
        val signer = ScriptedSigner(NostrSignerInternal(keyPair))
        val activeBundle = MarmotKeyPackageBundle(
            id = "kp-event-1",
            publicKey = pubKey,
            tlsEncodedMarmotKeyPackage = ByteArray(16) { 1 },
            ncryptsecInitPrivateKey = "01",
            ncryptsecEncryptionPrivateKey = "02",
            ncryptsecSignaturePrivateKey = "03",
            profile = MarmotProfile.CURRENT.wireName,
            dTag = "slot-1",
        )
        val backfillCalls = mutableListOf<Pair<HexKey, List<String>>>()

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = emptyFlow()
            override suspend fun getNostrEvent(publicKey: HexKey, kind: Int): NostrEvent? = null
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = emptyFlow()
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = emptyFlow()
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> =
                MutableStateFlow(listOf(activeBundle))
            override suspend fun ensureActiveKeyPackageBroadcasts(
                publicKey: HexKey,
                targetRelays: List<String>,
            ): Int {
                backfillCalls += publicKey to targetRelays
                return targetRelays.size
            }
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        try {
            NotaryEngine(
                activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialKeyPackageDelay = Duration.ZERO,
                elapsedMillis = { testScheduler.currentTime },
            )

            runCurrent()
            assertEquals(1, backfillCalls.size)
            assertEquals(pubKey, backfillCalls.single().first)
            assertEquals(
                mobi.giza.compose.nostr.Relays.DefaultDMRelayList.map { it.url },
                backfillCalls.single().second,
            )
        } finally {
            notaryScope.cancel()
        }
    }

    @Test
    fun `stale snapshots emitted while sealing is in flight do not re-seal the same payload`() = runTest {
        val signer = ScriptedSigner(NostrSignerInternal(keyPair))
        val p1Started = CompletableDeferred<Unit>()
        val releaseP1 = CompletableDeferred<Unit>()
        val sealCounts = mutableMapOf<String, Int>()

        val p1 = GiftWrapPayload(
            id = "gw-p1",
            publicKey = pubKey,
            chatRoomId = "room-1",
            kind = ChatMessageEvent.KIND,
            tags = emptyArray(),
            content = "first",
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )
        val p2 = p1.copy(
            id = "gw-p2",
            content = "second",
            createdAt = Instant.fromEpochSeconds(1_700_000_001),
        )
        val queue = MutableSharedFlow<List<GiftWrapPayload>>(replay = 1, extraBufferCapacity = 32)
        queue.tryEmit(listOf(p1))

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = emptyFlow()
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = queue
            override suspend fun sealGiftWrapPayload(giftWrapPayload: GiftWrapPayload, signer: NostrSigner): Boolean {
                sealCounts[giftWrapPayload.id] = (sealCounts[giftWrapPayload.id] ?: 0) + 1
                if (giftWrapPayload.id == p1.id) {
                    p1Started.complete(Unit)
                    releaseP1.await()
                    queue.tryEmit(listOf(p2))
                } else if (giftWrapPayload.id == p2.id) {
                    queue.tryEmit(emptyList())
                }
                return true
            }
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = emptyFlow()
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> = emptyFlow()
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        try {
            NotaryEngine(
                activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialKeyPackageDelay = Duration.ZERO,
                elapsedMillis = { testScheduler.currentTime },
            )

            p1Started.await()
            repeat(5) { queue.tryEmit(listOf(p1)) }
            repeat(5) { queue.tryEmit(listOf(p1, p2)) }
            runCurrent()

            releaseP1.complete(Unit)
            runCurrent()

            assertEquals(1, sealCounts[p1.id], "stale snapshots buffered while P1 was sealing must not re-seal P1")
            assertEquals(1, sealCounts[p2.id], "P2 queued during P1 must still be sealed once")
        } finally {
            notaryScope.cancel()
        }
    }

    @Test
    fun `deferred row that stays in queue is retried even when a newer snapshot arrives while processing is in flight`() = runTest {
        val signer = ScriptedSigner(NostrSignerInternal(keyPair))
        val w1Started = CompletableDeferred<Unit>()
        val releaseW1 = CompletableDeferred<Unit>()
        val sealCounts = mutableMapOf<String, Int>()
        val w1 = GiftWrapPayload(
            id = "gw-deferred-welcome",
            publicKey = pubKey,
            chatRoomId = "room-1",
            kind = ChatMessageEvent.KIND,
            tags = emptyArray(),
            content = "waiting-for-kp",
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )
        val p2 = w1.copy(
            id = "gw-concurrent-message",
            content = "arrived-while-w1-in-flight",
            createdAt = Instant.fromEpochSeconds(1_700_000_001),
        )
        val queue = MutableSharedFlow<List<GiftWrapPayload>>(replay = 1, extraBufferCapacity = 16)
        queue.tryEmit(listOf(w1))

        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> = emptyFlow()
        }
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> = queue
            override suspend fun sealGiftWrapPayload(giftWrapPayload: GiftWrapPayload, signer: NostrSigner): Boolean {
                val count = (sealCounts[giftWrapPayload.id] ?: 0) + 1
                sealCounts[giftWrapPayload.id] = count
                return when {
                    giftWrapPayload.id == w1.id && count == 1 -> {
                        w1Started.complete(Unit)
                        releaseW1.await()
                        // Intentionally deferred on first pass while gen 2 is already buffered.
                        false
                    }
                    giftWrapPayload.id == w1.id -> {
                        // Second evaluation against the newer snapshot succeeds and removes W1.
                        queue.tryEmit(listOf(p2))
                        true
                    }
                    else -> {
                        queue.tryEmit(emptyList())
                        true
                    }
                }
            }
        }
        val marmotRepo = object : MarmotRepository by MarmotRepository.NO_OP_MARMOT_KEY_PACKAGE_BUNDLE {
            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> = emptyFlow()
            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> = emptyFlow()
        }

        val notaryScope = CoroutineScope(coroutineContext + Job())
        try {
            NotaryEngine(
                activeIdentityStateFlow = MutableStateFlow(remoteIdentity(signer)),
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialKeyPackageDelay = Duration.ZERO,
                elapsedMillis = { testScheduler.currentTime },
            )

            w1Started.await()
            // Emit gen 2 while W1's first (deferred) evaluation is still in flight.
            queue.tryEmit(listOf(w1, p2))
            runCurrent()

            releaseW1.complete(Unit)
            runCurrent()

            assertEquals(2, sealCounts[w1.id], "gen 2 arriving while W1 was in flight must immediately re-evaluate deferred W1")
            assertEquals(1, sealCounts[p2.id], "P2 in gen 2 must also be sealed once")
        } finally {
            notaryScope.cancel()
        }
    }
}
