package mobi.giza.bridge

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.routingId

@OptIn(ExperimentalEncodingApi::class)
class BridgeOutboxAndBoundsTest {

    private class RecordingOutcomeTransport : BridgeNostrTransport {
        val published = CopyOnWriteArrayList<Pair<Event, List<String>>>()
        var publishHandler: (suspend (Event, List<String>) -> BridgePublishOutcome)? = null

        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit

        override suspend fun publish(
            event: Event,
            relays: Collection<String>,
            signer: NostrSigner?,
        ): Int = publishWithOutcome(event, relays, signer).acceptedCount

        override suspend fun publishWithOutcome(
            event: Event,
            relays: Collection<String>,
            signer: NostrSigner?,
        ): BridgePublishOutcome {
            val targets = relays.toList()
            published += event to targets
            val handler = publishHandler
            if (handler != null) {
                return handler(event, targets)
            }
            return BridgePublishOutcome(
                acceptedCount = targets.size,
                relayResults = targets.map {
                    BridgeRelayPublishResult(it, BridgeRelayPublishStatus.ACCEPTED)
                },
            )
        }

        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: NostrSigner?,
            onReconnect: (suspend () -> Unit)?,
            onEvent: suspend (Event) -> Unit,
        ) = Unit

        override suspend fun close() = Unit
    }

    private fun KeyPackageEvent.decodedKeyPackageTlsBytes(): ByteArray =
        KeyPackageUtils.decodeKeyPackage(Base64.decode(content)).toTlsBytes()

    private suspend fun buildGiftWrappedWelcome(
        inviter: NostrSignerInternal,
        recipientPubkey: HexKey,
        welcomeBytes: ByteArray,
        keyPackageEventId: HexKey,
        relays: List<String>,
    ): GiftWrapEvent {
        val rumor = RumorAssembler.assembleRumor(
            pubKey = inviter.pubKey,
            ev = WelcomeEvent.build(
                welcomeBase64 = Base64.encode(welcomeBytes),
                keyPackageEventId = keyPackageEventId,
                relays = relays.map { RelayUrlNormalizer.normalize(it) },
                createdAt = TimeUtils.now(),
            ),
        )
        val seal = SealEvent.create(event = rumor, encryptTo = recipientPubkey, signer = inviter)
        return GiftWrapEvent.create(seal, recipientPubkey)
    }

    private fun decryptChatText(group: MlsGroup, event: GroupEvent): String {
        val mlsBytes = GroupEventEncryption.decrypt(event.encryptedContent(), group.exporterSecret())
        val decrypted = group.decrypt(mlsBytes)
        val json = decrypted.content.decodeToString()
        return MarmotAppEvent.decodeOrNull(json)?.content ?: error("Expected MarmotAppEvent: $json")
    }

    @Test
    fun `relay URL policy requires wss by default and restricts ws strictly to opted-in loopback`() {
        val previous = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        try {
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = false
            assertEquals("wss://relay.twentyone.ist", BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("WSS://Relay.Twentyone.ist/"))
            assertEquals("wss://relay.example.com:8443/nostr", BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("wss://relay.example.com:8443/nostr/"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://relay.example.com"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://127.0.0.1:8080"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://localhost:8080"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://[::1]:8080"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("http://relay.example.com"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("https://relay.example.com"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("wss://user:secret@relay.example.com"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("wss://relay.example.com#fragment"))

            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = true
            assertEquals("ws://127.0.0.1:8080", BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://127.0.0.1:8080/"))
            assertEquals("ws://localhost:7777", BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://localhost:7777"))
            assertEquals("ws://[::1]:8080", BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://[::1]:8080"))
            // Non-loopback or deceptive hosts remain rejected even when loopback opt-in is active.
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://relay.example.com"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://0.0.0.0:8080"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://10.0.0.5:8080"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://127.0.0.1.evil.com"))
            assertNull(BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull("ws://localhost.evil.com"))
        } finally {
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = previous
        }
    }

    @Test
    fun `profile config rejects cleartext ws relays and caps relay count`() {
        val tempDir = Files.createTempDirectory("giza-bridge-url-config-")
        val previous = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        try {
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = false
            val key = KeyPair()
            val user = KeyPair().pubKey.toHexKey()

            assertFailsWith<IllegalArgumentException> {
                BridgeProfileConfig(
                    name = "bad-ws",
                    privateKeyHex = key.privKey!!.toHexKey(),
                    relays = listOf("ws://relay.example.com"),
                    allowedUsersHex = setOf(user),
                    allowedGroupsHex = emptySet(),
                    stateDir = tempDir,
                )
            }

            assertFailsWith<IllegalArgumentException> {
                BridgeProfileConfig(
                    name = "too-many",
                    privateKeyHex = key.privKey!!.toHexKey(),
                    relays = (1..20).map { "wss://relay-$it.example.com" },
                    allowedUsersHex = setOf(user),
                    allowedGroupsHex = emptySet(),
                    stateDir = tempDir,
                )
            }

            // loadFromProfileDir drops insecure ws:// and caps to MAX_ROOM_RELAYS.
            val profileDir = tempDir.resolve("cap-profile")
            Files.createDirectories(profileDir)
            val relayArrayJson = buildString {
                append("[")
                append("\"ws://evil-cleartext.example.com\",")
                append((1..24).joinToString(",") { "\"wss://relay-$it.example.com\"" })
                append("]")
            }
            Files.writeString(
                profileDir.resolve("profile.json"),
                """{"name":"cap-profile","pubkey":"${key.pubKey.toHexKey()}","platform":"giza","relays":$relayArrayJson,"allowed_users":["$user"],"allowed_groups":[]}""",
            )
            Files.writeString(profileDir.resolve(".env"), "GIZA_PRIVATE_KEY=${key.privKey!!.toHexKey()}\n")
            val loaded = BridgeProfileConfig.loadFromProfileDir(profileDir)
            assertNotNull(loaded)
            assertEquals(BridgeRelayUrlPolicy.MAX_ROOM_RELAYS, loaded.relays.size)
            assertTrue(loaded.relays.all { it.startsWith("wss://") })
        } finally {
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = previous
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `welcome room relays are filtered for wss and capped while transport enforces frame size and ack classification`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-welcome-bounds-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val previous = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        try {
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = false
            val kemal = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val transport = RecordingOutcomeTransport()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "bounds-bot",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(kemal.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = false,
                    stateDir = tempDir,
                ),
                transport = transport,
                onInboundMessage = { true },
            )
            val kpEvent = engine.ensureActiveKeyPackage()!!

            val mixedRelays = listOf("ws://cleartext.evil.test", "ws://127.0.0.1:8080") +
                (1..14).map { "wss://room-relay-$it.example.com" }
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = mixedRelays,
                profile = GroupProfileV1(name = "Mixed Relays DM", description = ""),
            )
            val add = kemalGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val joined = engine.handleGiftWrap(
                buildGiftWrappedWelcome(
                    inviter = kemal,
                    recipientPubkey = engine.pubkeyHex,
                    welcomeBytes = add.welcomeBytes!!,
                    keyPackageEventId = kpEvent.id,
                    relays = listOf("wss://relay.twentyone.ist"),
                ),
            )
            assertNotNull(joined)
            assertEquals(14, joined.relays.size)
            assertTrue(joined.relays.all { it.startsWith("wss://") })
            assertFalse(joined.relays.any { it.contains("cleartext.evil.test") || it.contains("127.0.0.1") })

            // Sanitizer also caps oversized relay lists (> MAX_RELAYS_PER_PUBLISH) to MAX_RELAYS_PER_PUBLISH.
            val capped = BridgeRelayUrlPolicy.sanitizeRelayUrls(
                rawRelays = (1..30).map { "wss://bulk-relay-$it.example.com" },
                maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
            )
            assertEquals(BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH, capped.size)

            // Verify KtorBridgeNostrTransport enforces frame-size limit, rejects cleartext ws://, and classifies acks.
            val ktorTransport = KtorBridgeNostrTransport(scope = scope)
            try {
                assertEquals(BridgeRelayUrlPolicy.MAX_FRAME_BYTES, ktorTransport.maxFrameSizeBytes())
                assertTrue(ktorTransport.isInboundFrameWithinLimit(BridgeRelayUrlPolicy.MAX_FRAME_BYTES))
                assertFalse(ktorTransport.isInboundFrameWithinLimit(BridgeRelayUrlPolicy.MAX_FRAME_BYTES + 1L))

                val dummyEvent = kemal.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "hi"))
                val rejectedCleartext = ktorTransport.publishWithOutcome(
                    event = dummyEvent,
                    relays = listOf("ws://cleartext.example.com"),
                    signer = kemal,
                )
                assertEquals(0, rejectedCleartext.acceptedCount)
                assertEquals(listOf("no-relays"), rejectedCleartext.failureReasons)

                val aggregated = ktorTransport.aggregatePublishOutcome(
                    eventId = dummyEvent.id,
                    results = listOf(
                        "wss://r1.example.com" to KtorBridgeNostrTransport.PublishAck(true, "", BridgeRelayPublishStatus.ACCEPTED),
                        "wss://r2.example.com" to KtorBridgeNostrTransport.PublishAck(false, "disconnected", BridgeRelayPublishStatus.AMBIGUOUS),
                        "wss://r3.example.com" to KtorBridgeNostrTransport.PublishAck(false, "send-failed", BridgeRelayPublishStatus.AMBIGUOUS),
                        "wss://r4.example.com" to KtorBridgeNostrTransport.PublishAck(false, "ok-timeout", BridgeRelayPublishStatus.AMBIGUOUS),
                        "wss://r5.example.com" to KtorBridgeNostrTransport.PublishAck(false, "connect-timeout", BridgeRelayPublishStatus.RETRYABLE_FAILURE),
                        "wss://r6.example.com" to KtorBridgeNostrTransport.PublishAck(false, "blocked: banned", BridgeRelayPublishStatus.REJECTED),
                    ),
                )
                assertEquals(1, aggregated.acceptedCount)
                assertEquals(1, aggregated.timedOutCount)
                assertEquals(3, aggregated.ambiguousCount)
                assertEquals(listOf("wss://r1.example.com"), aggregated.acceptedRelays)
                assertEquals(
                    listOf("wss://r2.example.com", "wss://r3.example.com", "wss://r4.example.com", "wss://r5.example.com"),
                    aggregated.retryableRelays,
                )
                assertEquals(listOf("wss://r6.example.com"), aggregated.rejectedRelays)
            } finally {
                ktorTransport.close()
            }
        } finally {
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = previous
            scope.cancel()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `outbox is crash-atomic before publish and tracks per-relay retry state across mixed outcomes`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-outbox-m11-")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val relayA = "wss://relay-a.example.com"
            val relayB = "wss://relay-b.example.com"
            val relayC = "wss://relay-c.example.com"
            val config = BridgeProfileConfig(
                name = "outbox-bot",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relayA, relayB),
                allowedUsersHex = setOf(kemal.pubKey.lowercase()),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )

            val transport = RecordingOutcomeTransport()
            val engine = BridgeProfileEngine(config = config, transport = transport, onInboundMessage = { true })
            val kpEvent = engine.ensureActiveKeyPackage()!!

            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relayA, relayB, relayC),
                profile = GroupProfileV1(name = "Outbox DM", description = ""),
            )
            val add = kemalGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val roomId = kemalGroup.roomId().lowercase()
            assertNotNull(
                engine.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = kemal,
                        recipientPubkey = engine.pubkeyHex,
                        welcomeBytes = add.welcomeBytes!!,
                        keyPackageEventId = kpEvent.id,
                        relays = listOf(relayA, relayB, relayC),
                    ),
                ),
            )

            // 1. Crash atomicity: fail inside publishWithOutcome before it returns (simulating process crash).
            class SimulatedProcessCrash : RuntimeException("simulated crash mid-publish")
            transport.publishHandler = { _, _ -> throw SimulatedProcessCrash() }
            assertFailsWith<SimulatedProcessCrash> {
                engine.sendMessageWithReceipt(roomId, "crash-atomic message")
            }
            engine.releaseStateLockForCrashTest()

            // Reconstruct a brand-new engine from disk (cold restart) and flush the outbox.
            val recoveredTransport = RecordingOutcomeTransport()
            val recoveredEngine = BridgeProfileEngine(config = config, transport = recoveredTransport, onInboundMessage = { true })
            assertEquals(1, recoveredEngine.stateStore.pendingPublishes().size)
            assertEquals(1, recoveredEngine.flushPendingPublishes())
            assertTrue(recoveredEngine.stateStore.pendingPublishes().isEmpty())
            val replayedEvent = recoveredTransport.published.single().first as? GroupEvent
                ?: Event.fromJsonOrNull(recoveredTransport.published.single().first.toJson())?.let {
                    GroupEvent(it.id, it.pubKey, it.createdAt, it.tags, it.content, it.sig)
                }!!
            assertEquals("crash-atomic message", decryptChatText(kemalGroup, replayedEvent))

            // 2. Mixed outcome: relayA rejects, relayB disconnects (ambiguous), relayC send-failed (ambiguous).
            // Outbox MUST retain ONLY [relayB, relayC] and NEVER retry rejecting relayA.
            recoveredTransport.published.clear()
            recoveredTransport.publishHandler = { _, _ ->
                BridgePublishOutcome(
                    acceptedCount = 0,
                    timedOutCount = 0,
                    failureReasons = listOf(
                        "$relayA: blocked: spam",
                        "$relayB: disconnected",
                        "$relayC: send-failed",
                    ),
                    relayResults = listOf(
                        BridgeRelayPublishResult(relayA, BridgeRelayPublishStatus.REJECTED, "blocked: spam"),
                        BridgeRelayPublishResult(relayB, BridgeRelayPublishStatus.AMBIGUOUS, "disconnected"),
                        BridgeRelayPublishResult(relayC, BridgeRelayPublishStatus.AMBIGUOUS, "send-failed"),
                    ),
                )
            }
            val mixedErr = assertFailsWith<IllegalStateException> {
                recoveredEngine.sendMessageWithReceipt(roomId, "mixed reject+ambiguous")
            }
            assertTrue(mixedErr.message.orEmpty().contains("queued for idempotent retry"))
            val pendingAfterMixed = recoveredEngine.stateStore.pendingPublishes().single()
            assertEquals(listOf(relayB, relayC), pendingAfterMixed.relays)

            // Flush step 1: relayB accepts, relayC still disconnected -> outbox narrows to ONLY [relayC].
            recoveredTransport.published.clear()
            recoveredTransport.publishHandler = { _, targets ->
                assertEquals(listOf(relayB, relayC), targets)
                BridgePublishOutcome(
                    acceptedCount = 1,
                    failureReasons = listOf("$relayC: disconnected"),
                    relayResults = listOf(
                        BridgeRelayPublishResult(relayB, BridgeRelayPublishStatus.ACCEPTED),
                        BridgeRelayPublishResult(relayC, BridgeRelayPublishStatus.AMBIGUOUS, "disconnected"),
                    ),
                )
            }
            assertEquals(1, recoveredEngine.flushPendingPublishes())
            assertEquals(listOf(relayC), recoveredEngine.stateStore.pendingPublishes().single().relays)

            // Flush step 2: relayC accepts -> outbox empties cleanly.
            recoveredTransport.published.clear()
            recoveredTransport.publishHandler = { _, targets ->
                assertEquals(listOf(relayC), targets)
                BridgePublishOutcome(
                    acceptedCount = 1,
                    relayResults = listOf(BridgeRelayPublishResult(relayC, BridgeRelayPublishStatus.ACCEPTED)),
                )
            }
            assertEquals(1, recoveredEngine.flushPendingPublishes())
            assertTrue(recoveredEngine.stateStore.pendingPublishes().isEmpty())

            // 3. Mixed outcome: relayA accepts, relayB connect-timeout, relayC rejected.
            // sendMessageWithReceipt succeeds AND outbox retains ONLY [relayB] (neither relayA nor relayC).
            recoveredTransport.published.clear()
            recoveredTransport.publishHandler = { _, _ ->
                BridgePublishOutcome(
                    acceptedCount = 1,
                    failureReasons = listOf("$relayB: connect-timeout", "$relayC: blocked: policy"),
                    relayResults = listOf(
                        BridgeRelayPublishResult(relayA, BridgeRelayPublishStatus.ACCEPTED),
                        BridgeRelayPublishResult(relayB, BridgeRelayPublishStatus.RETRYABLE_FAILURE, "connect-timeout"),
                        BridgeRelayPublishResult(relayC, BridgeRelayPublishStatus.REJECTED, "blocked: policy"),
                    ),
                )
            }
            val partialSent = recoveredEngine.sendMessageWithReceipt(roomId, "partial accept+unreachable")
            assertEquals("partial accept+unreachable", decryptChatText(kemalGroup, partialSent.groupEvent))
            val pendingPartial = recoveredEngine.stateStore.pendingPublishes().single()
            assertEquals(partialSent.groupEvent.id, pendingPartial.eventId)
            assertEquals(listOf(relayB), pendingPartial.relays)

            // Flushing retries ONLY relayB and clears outbox once accepted.
            recoveredTransport.published.clear()
            recoveredTransport.publishHandler = { _, targets ->
                assertEquals(listOf(relayB), targets)
                BridgePublishOutcome(
                    acceptedCount = 1,
                    relayResults = listOf(BridgeRelayPublishResult(relayB, BridgeRelayPublishStatus.ACCEPTED)),
                )
            }
            assertEquals(1, recoveredEngine.flushPendingPublishes())
            assertTrue(recoveredEngine.stateStore.pendingPublishes().isEmpty())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pre-proposal DKG and FROST stashes enforce session, count, byte, TTL, and signer bounds`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-frost-stash-l1-")
        try {
            val clock = AtomicLong(1_000_000L)
            val store = BridgeFrostStore(
                stateDir = tempDir,
                maxPendingSessions = 3,
                maxPendingPerSession = 2,
                maxPendingRumorBytes = 512,
                maxTotalPendingBytes = 1024,
                maxPendingAgeSeconds = 60L,
                nowSeconds = { clock.get() },
            )

            // 1. Oversized single rumor is rejected.
            val oversized = StoredPendingRumor(
                transport = BridgeFrostTransportKind.MARMOT,
                chatRoomId = "room1",
                eventJson = """{"pad":"${"x".repeat(600)}"}""",
            )
            assertFalse(store.stashPendingDkg("sess-big", oversized))
            assertEquals(0, store.pendingDkgRumorCount())

            // 2. Per-session cap (2) bounds rumors within a single session.
            repeat(5) { idx ->
                clock.incrementAndGet()
                assertTrue(
                    store.stashPendingDkg(
                        "sess-a",
                        StoredPendingRumor(BridgeFrostTransportKind.MARMOT, "room1", """{"id":"m$idx"}"""),
                    ),
                )
            }
            assertEquals(2, store.pendingDkgRumorCount())

            // 3. Session-count cap (3) evicts oldest session when exceeded.
            for (sid in listOf("sess-b", "sess-c", "sess-d")) {
                clock.incrementAndGet()
                assertTrue(
                    store.stashPendingDkg(
                        sid,
                        StoredPendingRumor(BridgeFrostTransportKind.MARMOT, "room1", """{"sid":"$sid"}"""),
                    ),
                )
            }
            assertEquals(3, store.pendingDkgSessionCount())
            assertTrue(store.takePendingDkg("sess-a").isEmpty(), "Oldest session should have been evicted")

            // 4. Total-bytes cap (1024) evicts oldest rumors across DKG + FROST maps.
            repeat(12) { idx ->
                clock.incrementAndGet()
                store.stashPendingFrost(
                    "frost-${idx % 3}",
                    StoredPendingRumor(
                        BridgeFrostTransportKind.MARMOT,
                        "room1",
                        """{"idx":$idx,"data":"${"a".repeat(200)}"}""",
                    ),
                )
            }
            assertTrue(store.pendingTotalBytes() <= 1024L, "Total pending bytes must stay bounded: ${store.pendingTotalBytes()}")

            // 5. TTL expiry purges stale pre-proposal rumors.
            clock.addAndGet(120L)
            assertTrue(store.takePendingFrost("frost-0").isEmpty())
            assertEquals(0, store.pendingDkgRumorCount())
            assertEquals(0, store.pendingFrostRumorCount())

            // 6. BridgeFrostEngine drops pre-proposal FROST rumors from unknown senders before stashing.
            val agentKey = KeyPair()
            val allowedUser = KeyPair().pubKey.toHexKey().lowercase()
            val stranger = NostrSignerInternal(KeyPair())
            val frostEngine = BridgeFrostEngine(
                profileName = "stash-guard",
                pubkeyHex = agentKey.pubKey.toHexKey().lowercase(),
                privateKeyBytes = agentKey.privKey!!,
                allowedUsersHex = setOf(allowedUser),
                store = store,
                sendRumor = { _, _, _, _, _, _ -> },
                publishSignedEvent = { _ -> },
                onNotify = { _ -> },
            )
            val unknownFrostNonce = RumorAssembler.assembleRumor(
                pubKey = stranger.pubKey,
                ev = EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = BridgeFrostProtocol.FROST_NONCE,
                    tags = arrayOf(arrayOf("d", "unknown-frost-session")),
                    content = "forged-nonce",
                ),
            )
            frostEngine.handleFrostRumor(BridgeFrostTransportKind.MARMOT, "room1", unknownFrostNonce)
            assertEquals(0, store.pendingFrostRumorCount())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun readHttpHeaders(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            buf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        return buf.toString(Charsets.UTF_8)
    }

    private fun writeWsHandshake(output: OutputStream, requestHeaders: String) {
        val keyLine = requestHeaders.lineSequence()
            .firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
            ?: error("Missing Sec-WebSocket-Key")
        val clientKey = keyLine.substringAfter(':').trim()
        val acceptHash = MessageDigest.getInstance("SHA-1")
            .digest((clientKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
        val accept = Base64.encode(acceptHash)
        val response = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun writeServerTextFrame(output: OutputStream, payload: String) {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        output.write(0x81)
        when {
            bytes.size < 126 -> output.write(bytes.size)
            bytes.size <= 0xFFFF -> {
                output.write(126)
                output.write((bytes.size ushr 8) and 0xFF)
                output.write(bytes.size and 0xFF)
            }
            else -> {
                output.write(127)
                val len = bytes.size.toLong()
                for (shift in 56 downTo 0 step 8) {
                    output.write(((len ushr shift) and 0xFFL).toInt())
                }
            }
        }
        output.write(bytes)
        output.flush()
    }

    private fun readClientTextFrame(input: InputStream): String? {
        val b0 = input.read()
        if (b0 == -1) return null
        val opcode = b0 and 0x0F
        val b1 = input.read()
        if (b1 == -1) return null
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val hi = input.read()
            val lo = input.read()
            if (hi == -1 || lo == -1) return null
            len = ((hi shl 8) or lo).toLong()
        } else if (len == 127L) {
            len = 0L
            repeat(8) {
                val next = input.read()
                if (next == -1) return null
                len = (len shl 8) or next.toLong()
            }
        }
        val mask = if (masked) ByteArray(4).also {
            var off = 0
            while (off < 4) {
                val r = input.read(it, off, 4 - off)
                if (r <= 0) return null
                off += r
            }
        } else null
        val data = ByteArray(len.toInt())
        var off = 0
        while (off < data.size) {
            val r = input.read(data, off, data.size - off)
            if (r <= 0) return null
            off += r
        }
        if (mask != null) {
            for (i in data.indices) {
                data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        if (opcode == 0x8) return null
        return data.toString(Charsets.UTF_8)
    }

    @Test
    fun `transient OK false refusals retain durable outbox events while known-terminal prefixes reject`(): Unit = runBlocking {
        // Unit checks on OK classification.
        assertEquals(BridgeRelayPublishStatus.ACCEPTED, KtorBridgeNostrTransport.classifyOkResponse(true, ""))
        assertEquals(BridgeRelayPublishStatus.ACCEPTED, KtorBridgeNostrTransport.classifyOkResponse(false, "duplicate: already have this event"))
        assertEquals(BridgeRelayPublishStatus.RETRYABLE_FAILURE, KtorBridgeNostrTransport.classifyOkResponse(false, "rate-limited: slow down"))
        assertEquals(BridgeRelayPublishStatus.RETRYABLE_FAILURE, KtorBridgeNostrTransport.classifyOkResponse(false, "error: storage busy"))
        assertEquals(BridgeRelayPublishStatus.RETRYABLE_FAILURE, KtorBridgeNostrTransport.classifyOkResponse(false, "auth-required: authenticate first"))
        assertEquals(BridgeRelayPublishStatus.RETRYABLE_FAILURE, KtorBridgeNostrTransport.classifyOkResponse(false, ""))
        assertEquals(BridgeRelayPublishStatus.RETRYABLE_FAILURE, KtorBridgeNostrTransport.classifyOkResponse(false, "temporary overload"))
        assertEquals(BridgeRelayPublishStatus.REJECTED, KtorBridgeNostrTransport.classifyOkResponse(false, "blocked: banned pubkey"))
        assertEquals(BridgeRelayPublishStatus.REJECTED, KtorBridgeNostrTransport.classifyOkResponse(false, "invalid: bad signature"))
        assertEquals(BridgeRelayPublishStatus.REJECTED, KtorBridgeNostrTransport.classifyOkResponse(false, "pow: difficulty 20 required"))
        assertEquals(BridgeRelayPublishStatus.REJECTED, KtorBridgeNostrTransport.classifyOkResponse(false, "replaced: have newer event"))
        assertEquals(BridgeRelayPublishStatus.REJECTED, KtorBridgeNostrTransport.classifyOkResponse(false, "restricted: read-only"))

        // Real-socket loopback test: relay returns `rate-limited:` on attempt 1, then accepts same event ID on retry.
        val prevOverride = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val relayUrl = "ws://127.0.0.1:${server.localPort}"
        val seenEventIds = CopyOnWriteArrayList<String>()
        val json = Json { ignoreUnknownKeys = true }
        val serverJob = scope.launch(Dispatchers.IO) {
            server.use { srv ->
                val sock = srv.accept()
                sock.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    val hdrs = readHttpHeaders(input)
                    writeWsHandshake(output, hdrs)
                    var attempts = 0
                    while (true) {
                        val msg = readClientTextFrame(input) ?: break
                        val arr = runCatching { json.parseToJsonElement(msg).jsonArray }.getOrNull() ?: continue
                        if (arr.firstOrNull()?.jsonPrimitive?.content == "EVENT") {
                            val id = arr[1].jsonObject["id"]!!.jsonPrimitive.content
                            seenEventIds += id
                            attempts += 1
                            if (attempts == 1) {
                                writeServerTextFrame(output, """["OK","$id",false,"rate-limited: slow down"]""")
                            } else {
                                writeServerTextFrame(output, """["OK","$id",true,""]""")
                                break
                            }
                        }
                    }
                }
            }
        }
        val transport = KtorBridgeNostrTransport(scope = scope)
        try {
            val signer = NostrSignerInternal(KeyPair())
            val ev = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "frost-protocol-msg"))
            val first = transport.publishWithOutcome(ev, listOf(relayUrl), signer = signer)
            assertEquals(0, first.acceptedCount)
            assertEquals(listOf(relayUrl), first.retryableRelays)
            assertTrue(first.rejectedRelays.isEmpty())

            val second = transport.publishWithOutcome(ev, first.retryableRelays, signer = signer)
            assertEquals(1, second.acceptedCount)
            assertTrue(second.retryableRelays.isEmpty())
            assertEquals(listOf(ev.id, ev.id), seenEventIds.toList())
        } finally {
            transport.close()
            serverJob.cancel()
            runCatching { server.close() }
            scope.cancel()
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = prevOverride
        }
    }

    @Test
    fun `all-rejected room and pending relay lists fail closed without sending to config relays`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-fail-closed-relays-")
        val prevOverride = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        try {
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = false
            val kemal = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val transport = RecordingOutcomeTransport()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "fail-closed-bot",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://default.example.com"),
                    allowedUsersHex = setOf(kemal.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = false,
                    stateDir = tempDir,
                ),
                transport = transport,
                onInboundMessage = { true },
            )
            val kpEvent = engine.ensureActiveKeyPackage()!!

            // 1. Welcome whose declared room relays are ALL disallowed by policy MUST be refused (not redirected to default).
            val badRelaysGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("ws://cleartext-only.evil.test"),
                profile = GroupProfileV1(name = "Bad Relays DM", description = ""),
            )
            val badAdd = badRelaysGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val rejectedJoin = engine.handleGiftWrap(
                buildGiftWrappedWelcome(
                    inviter = kemal,
                    recipientPubkey = engine.pubkeyHex,
                    welcomeBytes = badAdd.welcomeBytes!!,
                    keyPackageEventId = kpEvent.id,
                    relays = listOf("wss://default.example.com"),
                ),
            )
            assertNull(rejectedJoin, "Welcome with all-rejected room relays must fail closed")
            assertTrue(engine.stateStore.allRooms().isEmpty())
            assertEquals(1, engine.stateStore.unconsumedBundles().size, "Rejected Welcome must leave KeyPackage unconsumed")

            // 2. Existing room whose stored relays are ALL disallowed fails closed on send with ZERO transport calls.
            val goodGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("wss://room-only.example.com"),
                profile = GroupProfileV1(name = "Room Relay DM", description = ""),
            )
            val goodAdd = goodGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val joined = assertNotNull(
                engine.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = kemal,
                        recipientPubkey = engine.pubkeyHex,
                        welcomeBytes = goodAdd.welcomeBytes!!,
                        keyPackageEventId = kpEvent.id,
                        relays = listOf("wss://default.example.com"),
                    ),
                ),
            )
            // Replace stored room relays with a nonempty all-rejected list and verify send fails closed.
            engine.stateStore.saveRoomMapping(joined.copy(relays = listOf("ws://disallowed-room.evil.test")))
            transport.published.clear()
            val persistsBeforeSend = engine.stateStore.bridgeStatePersistCount
            assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(joined.roomId, "must-never-leak-to-default-relay")
            }
            assertEquals(0, transport.published.size, "Zero events may be published when all room relays are rejected")
            assertEquals(persistsBeforeSend, engine.stateStore.bridgeStatePersistCount, "Ratchet must not advance on rejected relays")
            assertTrue(engine.stateStore.pendingPublishes().isEmpty())

            // 3. Pending publish with all-rejected target relays must NOT fall back to config.relays on flush.
            val dummyEvent = kemal.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "queued"))
            engine.stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = dummyEvent.id,
                    eventJson = dummyEvent.toJson(),
                    relays = listOf("ws://disallowed-pending.evil.test"),
                ),
            )
            transport.published.clear()
            assertEquals(0, engine.flushPendingPublishes())
            assertEquals(0, transport.published.size, "Flush must never redirect rejected relays to config.relays")
        } finally {
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = prevOverride
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `legacy frost-state without received_at migrates cleanly and replays pre-proposal rumors`() {
        val tempDir = Files.createTempDirectory("giza-bridge-legacy-frost-migrate-")
        try {
            val clock = AtomicLong(2_000_000L)
            // Write pre-upgrade JSON missing `received_at` on both DKG and FROST pending rumors.
            val legacyJson = """
                {
                  "dkgSessions": {},
                  "frostSessions": {},
                  "pendingDkgBySession": {
                    "legacy-dkg-1": [
                      {"transport":"MARMOT","chat_room_id":"room-a","event_json":"{\"id\":\"dkg1\"}"}
                    ]
                  },
                  "pendingFrostBySession": {
                    "legacy-frost-1": [
                      {"transport":"MARMOT","chat_room_id":"room-a","event_json":"{\"id\":\"frost1\"}"}
                    ]
                  }
                }
            """.trimIndent()
            Files.writeString(tempDir.resolve("frost-state.json"), legacyJson)

            // Opening upgraded store migrates timestamps durably and preserves rumors within TTL.
            val migrated = BridgeFrostStore(
                stateDir = tempDir,
                maxPendingAgeSeconds = 60L,
                nowSeconds = { clock.get() },
            )
            clock.addAndGet(30L)
            val dkgReplayed = migrated.takePendingDkg("legacy-dkg-1")
            assertEquals(1, dkgReplayed.size, "Legacy DKG rumor must survive upgrade and replay")
            assertEquals(2_000_000L, dkgReplayed.single().receivedAt)

            // Re-opening after TTL verifies the migrated timestamp was persisted (not reset on restart).
            clock.addAndGet(90L)
            val afterTtl = BridgeFrostStore(
                stateDir = tempDir,
                maxPendingAgeSeconds = 60L,
                nowSeconds = { clock.get() },
            )
            assertTrue(
                afterTtl.takePendingFrost("legacy-frost-1").isEmpty(),
                "Migrated legacy FROST rumor must expire normally once TTL elapses",
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `outbound commit stages sender ratchet atomically, heals crash before prompt write, and rejects chat at outbox capacity`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-atomic-tx-cap-")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val relay = "wss://relay.twentyone.ist"
            val config = BridgeProfileConfig(
                name = "atomic-bot",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )
            val transport = RecordingOutcomeTransport()
            val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine = BridgeProfileEngine(
                config = config,
                transport = transport,
                onInboundMessage = { delivered += it; true },
                maxPendingOutboundChat = 2,
                maxPendingOutboundProtocol = 2,
            )
            val kp = engine.ensureActiveKeyPackage()!!
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Atomic TX Room", description = ""),
            )
            val add = kemalGroup.addMember(kp.decodedKeyPackageTlsBytes())
            val roomId = kemalGroup.roomId().lowercase()
            assertNotNull(
                engine.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = kemal,
                        recipientPubkey = engine.pubkeyHex,
                        welcomeBytes = add.welcomeBytes!!,
                        keyPackageEventId = kp.id,
                        relays = listOf(relay),
                    ),
                ),
            )

            // 1. Verify sender ratchet is staged and committed in ONE single bridge-state.json write (not two).
            transport.publishHandler = { _, _ ->
                BridgePublishOutcome(
                    acceptedCount = 0,
                    timedOutCount = 1,
                    failureReasons = listOf("$relay: ok-timeout"),
                    relayResults = listOf(BridgeRelayPublishResult(relay, BridgeRelayPublishStatus.AMBIGUOUS, "ok-timeout")),
                )
            }
            val persistsBefore = engine.stateStore.bridgeStatePersistCount
            assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(roomId, "single-write-check")
            }
            // Persist count: 1 atomic commit (ratchet + group + outbox) + 1 updatePendingPublishRelays after publish.
            // Verify ratchet was NOT persisted as a separate write inside buildGroupEventFromBytes.
            assertEquals(persistsBefore + 2, engine.stateStore.bridgeStatePersistCount)
            assertEquals(1, engine.stateStore.pendingChatPublishCount())

            // 2. Crash between bridge-state.json commit and inbound-delivery-state.json saveApprovalPrompt:
            //    cold restart MUST reconcile the embedded approval prompt and settle a reply after replay.
            class SimulatedBetweenWritesCrash : RuntimeException("crash right after bridge-state commit")
            val farFutureExpiry = TimeUtils.now() + 3600L
            engine.stateStore.onBridgeStateDirSynced = { throw SimulatedBetweenWritesCrash() }
            assertFailsWith<SimulatedBetweenWritesCrash> {
                engine.sendMessageWithReceipt(
                    roomId = roomId,
                    text = "Approve crash-reconciled command?",
                    approval = BridgeApprovalPrompt(
                        requestId = "req-crash-heal",
                        command = "deploy --dry-run",
                        reason = "ops",
                        choices = listOf("once", "deny"),
                        expiresAt = farFutureExpiry,
                    ),
                )
            }
            engine.stateStore.onBridgeStateDirSynced = null
            // inbound-delivery-state.json was NOT written yet before the simulated crash:
            assertTrue(
                engine.stateStore.approvalPrompts().none { it.requestId == "req-crash-heal" },
                "Pre-restart in-memory delivery state should not have received saveApprovalPrompt yet",
            )
            engine.releaseStateLockForCrashTest()

            // Cold restart reconciles the embedded prompt from bridge-state.json into inbound-delivery-state.json.
            val recoveredTransport = RecordingOutcomeTransport()
            val recoveredDelivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val recoveredEngine = BridgeProfileEngine(
                config = config,
                transport = recoveredTransport,
                onInboundMessage = { recoveredDelivered += it; true },
                maxPendingOutboundChat = 2,
                maxPendingOutboundProtocol = 2,
            )
            val reconciledPrompt = recoveredEngine.stateStore.approvalPrompts()
                .singleOrNull { it.requestId == "req-crash-heal" }
            assertNotNull(reconciledPrompt, "Cold restart must reconcile embedded approval prompt from bridge-state.json")
            assertFalse(reconciledPrompt.settled)
            assertEquals(2, recoveredEngine.stateStore.pendingChatPublishCount())

            // 3. Outbox at capacity (2/2): a 3rd chat send MUST fail closed BEFORE encrypting/ratcheting
            //    and MUST NOT evict the oldest pending chat message.
            recoveredTransport.published.clear()
            val persistsAtCap = recoveredEngine.stateStore.bridgeStatePersistCount
            val capErr = assertFailsWith<IllegalStateException> {
                recoveredEngine.sendMessageWithReceipt(roomId, "must-fail-at-capacity")
            }
            assertTrue(capErr.message.orEmpty().contains("at capacity"))
            assertEquals(persistsAtCap, recoveredEngine.stateStore.bridgeStatePersistCount, "Must reject before ratchet/disk write")
            assertEquals(0, recoveredTransport.published.size)
            assertEquals(2, recoveredEngine.stateStore.pendingChatPublishCount(), "Oldest pending chat must never be silently evicted")

            // Flush both queued chat messages; verify both decrypt cleanly AND the reconciled prompt settles.
            assertEquals(2, recoveredEngine.flushPendingPublishes())
            assertTrue(recoveredEngine.stateStore.pendingPublishes().isEmpty())
            val replayedEvents = recoveredTransport.published.map { (ev, _) ->
                ev as? GroupEvent ?: GroupEvent(ev.id, ev.pubKey, ev.createdAt, ev.tags, ev.content, ev.sig)
            }
            assertEquals(
                listOf("single-write-check", "Approve crash-reconciled command?"),
                replayedEvents.map { decryptChatText(kemalGroup, it) },
            )
            val replyRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = TimeUtils.now(),
                    kind = ChatEvent.KIND,
                    tags = arrayOf(
                        arrayOf("e", reconciledPrompt.promptEventId, "", "reply"),
                        arrayOf("p", recoveredEngine.pubkeyHex),
                        arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, "req-crash-heal", "once"),
                    ),
                    content = "Approved",
                ),
            )
            val replyGroupEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        kemalGroup.encrypt(MarmotAppEvent.fromEvent(replyRumor).encodeToPayload()),
                        kemalGroup.exporterSecret(),
                    ),
                    nostrGroupId = kemalGroup.routingId(),
                ),
            )
            recoveredEngine.handleGroupEvent(replyGroupEvent)
            assertEquals(1, recoveredDelivered.size)
            assertEquals("req-crash-heal", recoveredDelivered.single().approvalReply?.requestId)
            assertEquals("once", recoveredDelivered.single().approvalReply?.choice)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `bounded websocket incoming channel overflow triggers subscription-wide peer closure, rejects post-gap events, drains accepted events, and reconnects`(): Unit = runBlocking {
        val prevOverride = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server1 = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val server2 = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val relay1Url = "ws://127.0.0.1:${server1.localPort}"
        val relay2Url = "ws://127.0.0.1:${server2.localPort}"
        val signer = NostrSignerInternal(KeyPair())

        val acceptedEvent1Entered = CompletableDeferred<Unit>()
        val releaseAcceptedEvent1 = CompletableDeferred<Unit>()
        val relay1FloodReady = CompletableDeferred<Unit>()
        val releaseRelay1FrameLoop = CompletableDeferred<Unit>()
        val relay1FirstConnClosed = CompletableDeferred<Unit>()
        val relay2FirstConnClosed = CompletableDeferred<Unit>()
        val relay2Connected = CompletableDeferred<Unit>()
        val relay2Reconnected = CompletableDeferred<Unit>()
        val catchUpDelivered = CompletableDeferred<String>()
        val relay1Connections = AtomicInteger(0)
        val relay2Connections = AtomicInteger(0)
        val deliveredIds = CopyOnWriteArrayList<String>()

        val acceptedEvent1 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "pre-gap-accepted-1"))
        val postGapEvent = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "post-gap-must-reject"))
        val catchUpEvent = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "catch-up-after-drain"))
        val noticePayload = """["NOTICE","${"f".repeat(1024)}"]"""

        val server1Job = scope.launch(Dispatchers.IO) {
            val json = Json { ignoreUnknownKeys = true }
            server1.use { srv ->
                val sock1 = srv.accept()
                relay1Connections.incrementAndGet()
                sock1.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    val reqMsg = readClientTextFrame(input) ?: return@use
                    val subId = json.parseToJsonElement(reqMsg).jsonArray[1].jsonPrimitive.content
                    // Wait until peer relay2 is also connected before delivering event1 + flooding relay1.
                    relay2Connected.await()
                    writeServerTextFrame(output, """["EVENT","$subId",${acceptedEvent1.toJson()}]""")
                    acceptedEvent1Entered.await()
                    try {
                        repeat(64) {
                            writeServerTextFrame(output, noticePayload)
                        }
                        while (readClientTextFrame(input) != null) {
                            // wait for client close on ChannelOverflow.CLOSE
                        }
                    } catch (_: Throwable) {
                        // Expected disconnect when Ktor closes the overflowing session.
                    } finally {
                        relay1FirstConnClosed.complete(Unit)
                    }
                }

                // Reconnect after acceptedEvent1 finishes draining -> replay catchUpEvent.
                val sock2 = srv.accept()
                relay1Connections.incrementAndGet()
                sock2.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    val reqMsg = readClientTextFrame(input) ?: return@use
                    val subId = json.parseToJsonElement(reqMsg).jsonArray[1].jsonPrimitive.content
                    writeServerTextFrame(output, """["EVENT","$subId",${catchUpEvent.toJson()}]""")
                    delay(500L)
                }
            }
        }

        val server2Job = scope.launch(Dispatchers.IO) {
            server2.use { srv ->
                val sock1 = srv.accept()
                relay2Connections.incrementAndGet()
                sock1.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    readClientTextFrame(input) ?: return@use
                    relay2Connected.complete(Unit)
                    try {
                        while (readClientTextFrame(input) != null) {
                            // Peer relay2 must be closed by subscription-wide overflow recovery on relay1.
                        }
                    } catch (_: Throwable) {
                        // Expected close frame / EOF from client.
                    } finally {
                        relay2FirstConnClosed.complete(Unit)
                    }
                }

                // Reconnect on relay2 after drain completes.
                val sock2 = srv.accept()
                relay2Connections.incrementAndGet()
                relay2Reconnected.complete(Unit)
                sock2.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    readClientTextFrame(input)
                    delay(500L)
                }
            }
        }

        val transport = KtorBridgeNostrTransport(
            scope = scope,
            subscriptionQueueCapacity = 2048,
            incomingChannelCapacity = 2,
            outgoingChannelCapacity = 4,
        )
        val frameCounter = AtomicInteger(0)
        transport.beforeHandleFrameForTest = {
            // Frame 1 is acceptedEvent1; stall frame 2 (first NOTICE) until the flood closes relay1's socket.
            if (frameCounter.incrementAndGet() == 2 && relay1FloodReady.complete(Unit)) {
                releaseRelay1FrameLoop.await()
            }
        }
        try {
            assertEquals(2, transport.incomingChannelCapacity())
            assertEquals(4, transport.outgoingChannelCapacity())

            transport.updateSubscription(
                subscriptionId = "multi-relay-flood",
                relays = listOf(relay1Url, relay2Url),
                filters = listOf(BridgeSubscriptionFilter(kinds = listOf(1))),
                signer = null,
            ) { ev ->
                deliveredIds += ev.id
                if (ev.id == acceptedEvent1.id && acceptedEvent1Entered.complete(Unit)) {
                    releaseAcceptedEvent1.await()
                }
                if (ev.id == catchUpEvent.id) {
                    catchUpDelivered.complete(ev.id)
                }
            }

            withTimeout(10_000L) {
                acceptedEvent1Entered.await()
                relay1FloodReady.await()
                relay1FirstConnClosed.await()
            }
            // Release relay1 frame loop so maintainRelay catches ChannelOverflowException and triggers
            // subscription-wide gap recovery while acceptedEvent1 is STILL stalled in the dispatcher!
            releaseRelay1FrameLoop.complete(Unit)

            withTimeout(10_000L) {
                relay2FirstConnClosed.await()
            }
            assertTrue(
                transport.isSubscriptionOverflowedForTest("multi-relay-flood"),
                "Ktor incoming channel overflow must latch subscription-wide dispatcher overflow",
            )
            assertFalse(
                transport.acceptIncomingEventForTest(relay2Url, "", "multi-relay-flood", postGapEvent),
                "Post-gap event from peer relay2 must be rejected while subscription is overflowed",
            )
            delay(200L)
            assertEquals(1, relay1Connections.get(), "relay1 must wait for acceptedEvent1 to drain before reconnecting")
            assertEquals(1, relay2Connections.get(), "relay2 must wait for acceptedEvent1 to drain before reconnecting")

            // Unblock acceptedEvent1 so drain completes, overflow latch clears, and relays reconnect & replay.
            releaseAcceptedEvent1.complete(Unit)
            val deliveredCatchUp = withTimeout(10_000L) { catchUpDelivered.await() }
            withTimeout(10_000L) { relay2Reconnected.await() }
            assertEquals(catchUpEvent.id, deliveredCatchUp)
            assertFalse(postGapEvent.id in deliveredIds, "Post-gap event must never have been applied")
            assertTrue(relay1Connections.get() >= 2, "relay1 must reconnect after drain")
            assertTrue(relay2Connections.get() >= 2, "relay2 must reconnect after drain")
        } finally {
            releaseRelay1FrameLoop.complete(Unit)
            releaseAcceptedEvent1.complete(Unit)
            transport.close()
            server1Job.cancel()
            server2Job.cancel()
            runCatching { server1.close() }
            runCatching { server2.close() }
            scope.cancel()
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = prevOverride
        }
    }

    @Test
    fun `in-process prompt write failure reconciles embedded prompt before flush replay and settles reply`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-inproc-prompt-heal-")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val relay = "wss://relay.twentyone.ist"
            val config = BridgeProfileConfig(
                name = "prompt-heal-bot",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )
            val transport = RecordingOutcomeTransport()
            val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine = BridgeProfileEngine(
                config = config,
                transport = transport,
                onInboundMessage = { delivered += it; true },
            )
            val kp = engine.ensureActiveKeyPackage()!!
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Prompt Heal Room", description = ""),
            )
            val add = kemalGroup.addMember(kp.decodedKeyPackageTlsBytes())
            val roomId = kemalGroup.roomId().lowercase()
            assertNotNull(
                engine.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = kemal,
                        recipientPubkey = engine.pubkeyHex,
                        welcomeBytes = add.welcomeBytes!!,
                        keyPackageEventId = kp.id,
                        relays = listOf(relay),
                    ),
                ),
            )

            // 1. Fail inbound-delivery-state.json write AFTER bridge-state.json has committed the outbound row.
            class SimulatedDeliveryWriteError : RuntimeException("simulated delivery-state write error")
            val farFutureExpiry = TimeUtils.now() + 3600L
            engine.stateStore.onDeliveryStateFileSynced = { throw SimulatedDeliveryWriteError() }
            transport.published.clear()
            assertFailsWith<SimulatedDeliveryWriteError> {
                engine.sendMessageWithReceipt(
                    roomId = roomId,
                    text = "Approve in-process recovery?",
                    approval = BridgeApprovalPrompt(
                        requestId = "req-inproc-heal",
                        command = "restart-worker",
                        reason = "ops",
                        choices = listOf("once", "deny"),
                        expiresAt = farFutureExpiry,
                    ),
                )
            }
            assertEquals(1, engine.stateStore.pendingPublishes().size)
            assertTrue(engine.stateStore.approvalPrompts().none { it.requestId == "req-inproc-heal" })

            // 2. While delivery-state persistence still fails, flushPendingPublishes MUST NOT publish
            //    or remove the outbox row (preserving the embedded recovery copy).
            assertEquals(0, engine.flushPendingPublishes())
            assertEquals(0, transport.published.size)
            assertEquals(1, engine.stateStore.pendingPublishes().size)

            // 3. Once delivery-state storage recovers, an IN-PROCESS flush (no restart!) reconciles the
            //    live prompt BEFORE publishing and removes the outbox row cleanly.
            engine.stateStore.onDeliveryStateFileSynced = null
            assertEquals(1, engine.flushPendingPublishes())
            assertEquals(1, transport.published.size)
            assertTrue(engine.stateStore.pendingPublishes().isEmpty())
            val livePrompt = engine.stateStore.approvalPrompts().singleOrNull { it.requestId == "req-inproc-heal" }
            assertNotNull(livePrompt, "In-process flush must reconcile embedded prompt before publishing")
            assertFalse(livePrompt.settled)

            // 4. Reply settles cleanly in-process AND persists settled across cold restart.
            val replyRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = TimeUtils.now(),
                    kind = ChatEvent.KIND,
                    tags = arrayOf(
                        arrayOf("e", livePrompt.promptEventId, "", "reply"),
                        arrayOf("p", engine.pubkeyHex),
                        arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, "req-inproc-heal", "once"),
                    ),
                    content = "Approved",
                ),
            )
            val replyEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        kemalGroup.encrypt(MarmotAppEvent.fromEvent(replyRumor).encodeToPayload()),
                        kemalGroup.exporterSecret(),
                    ),
                    nostrGroupId = kemalGroup.routingId(),
                ),
            )
            engine.handleGroupEvent(replyEvent)
            assertEquals(1, delivered.size)
            assertEquals("req-inproc-heal", delivered.single().approvalReply?.requestId)
            assertEquals("once", delivered.single().approvalReply?.choice)
            assertTrue(BridgeMlsStateStore(tempDir).approvalPrompts().single { it.requestId == "req-inproc-heal" }.settled)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `protocol outbox backpressure keeps multi-recipient NIP-17 DKG atomic, retryable, and never marks session FAILED`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-dkg-backpressure-")
        try {
            val peer1 = NostrSignerInternal(KeyPair())
            val peer2 = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val relay = "wss://relay.twentyone.ist"
            val transport = RecordingOutcomeTransport()
            val config = BridgeProfileConfig(
                name = "dkg-bp-bot",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(peer1.pubKey.lowercase(), peer2.pubKey.lowercase()),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )
            // Capacity = 2 protocol entries total.
            val engine = BridgeProfileEngine(
                config = config,
                transport = transport,
                onInboundMessage = { true },
                maxPendingOutboundProtocol = 2,
            )

            // Pre-fill 1 protocol slot (non-ceremony self-authored KeyPackage) so only 1 slot
            // remains free while a 3-party NIP-17 broadcast needs 2 wraps.
            val filler = engine.signer.sign(EventTemplate<Event>(TimeUtils.now(), KeyPackageEvent.KIND, emptyArray(), "filler"))
            engine.stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = filler.id,
                    eventJson = filler.toJson(),
                    relays = listOf(relay),
                    isProtocolEvent = true,
                ),
            )
            assertEquals(1, engine.stateStore.pendingProtocolPublishCount())

            // 1. proposeDkg needing 2 NIP-17 gift wraps with only 1 free slot MUST fail atomically with
            //    BridgeOutboundOutboxFullException (ZERO partial wraps, ZERO orphaned DKG session).
            assertFailsWith<BridgeOutboundOutboxFullException> {
                engine.proposeDkg(
                    transportKind = BridgeFrostTransportKind.NIP17,
                    chatRoomId = "nip17-room",
                    threshold = 2,
                    participantPubkeys = setOf(peer1.pubKey.lowercase(), peer2.pubKey.lowercase()),
                )
            }
            assertEquals(1, engine.stateStore.pendingProtocolPublishCount(), "Must not commit partial 1-of-2 recipient wrap")
            assertTrue(engine.frostStore.allDkg().isEmpty(), "Failed proposeDkg must not leave orphaned session")

            // 2. Receiving a 3-party NIP-17 DKG_PROPOSAL and approving while only 1 slot is free MUST defer
            //    host-key broadcast cleanly WITHOUT marking session FAILED or recording hostKeys[self].
            val sessionId = RandomInstance.bytes(32).toHexKey()
            val proposalRumor = RumorAssembler.assembleRumor(
                pubKey = peer1.pubKey.lowercase(),
                ev = EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = BridgeFrostProtocol.DKG_PROPOSAL,
                    tags = BridgeFrostProtocol.assembleDkgTags(
                        sessionId = sessionId,
                        recipients = listOf(engine.pubkeyHex, peer2.pubKey.lowercase()),
                        threshold = 2,
                    ),
                    content = "",
                ),
            )
            val seal = SealEvent.create(event = proposalRumor, encryptTo = engine.pubkeyHex, signer = peer1)
            val wrap = GiftWrapEvent.create(seal, engine.pubkeyHex)
            engine.handleGiftWrap(wrap)

            val approvedDeferred = engine.approveDkg(sessionId)
            assertEquals(BridgeDkgStage.COLLECTING_HOST_KEYS, approvedDeferred.stage, "Backpressure must NOT mark DKG FAILED")
            assertFalse(engine.pubkeyHex in approvedDeferred.hostKeys, "Must not mark host key sent before durable enqueue")
            assertEquals(1, engine.stateStore.pendingProtocolPublishCount(), "No partial recipient prefix may be persisted")

            // 3. Once the filler drains via flushPendingPublishes(), resumePendingCeremonies() automatically
            //    enqueues BOTH NIP-17 host-key wraps atomically and publishes them to both peers.
            transport.published.clear()
            assertEquals(1, engine.flushPendingPublishes())
            val resumed = assertNotNull(engine.frostStore.getDkg(sessionId))
            assertEquals(BridgeDkgStage.COLLECTING_HOST_KEYS, resumed.stage)
            assertTrue(engine.pubkeyHex in resumed.hostKeys, "Resumed ceremony must send and record host key")
            val hostKeyWraps = transport.published.map { it.first }.filter { it.id != filler.id && it.kind == GiftWrapEvent.KIND }
            assertEquals(2, hostKeyWraps.size, "Both NIP-17 recipients must receive host-key gift wraps after drain")
            assertTrue(engine.stateStore.pendingPublishes().isEmpty())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `completed public FROST kind 31980 event is not stranded when protocol outbox is full and publishes after drain`(): Unit = runBlocking {
        val tempDir1 = Files.createTempDirectory("giza-bridge-frost-complete-bp-1-")
        val tempDir2 = Files.createTempDirectory("giza-bridge-frost-complete-bp-2-")
        try {
            val relay = "wss://relay.twentyone.ist"
            val key1 = KeyPair()
            val key2 = KeyPair()
            val pub1 = key1.pubKey.toHexKey().lowercase()
            val pub2 = key2.pubKey.toHexKey().lowercase()
            val transport1 = RecordingOutcomeTransport()
            val transport2 = RecordingOutcomeTransport()
            val notes1 = CopyOnWriteArrayList<BridgeFrostNotification>()

            val engine1 = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "coord-bp",
                    privateKeyHex = key1.privKey!!.toHexKey(),
                    relays = listOf(relay),
                    allowedUsersHex = setOf(pub2),
                    allowedGroupsHex = emptySet(),
                    stateDir = tempDir1,
                ),
                transport = transport1,
                onInboundMessage = { true },
                onFrostNotification = { notes1 += it },
                maxPendingOutboundProtocol = 2,
            )
            val engine2 = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "peer-bp",
                    privateKeyHex = key2.privKey!!.toHexKey(),
                    relays = listOf(relay),
                    allowedUsersHex = setOf(pub1),
                    allowedGroupsHex = emptySet(),
                    stateDir = tempDir2,
                ),
                transport = transport2,
                onInboundMessage = { true },
            )

            // Helper to deliver all NIP-17 gift wraps between engine1 and engine2 until quiescent.
            val deliveredWraps = HashSet<String>()
            suspend fun pumpRelays() {
                repeat(12) {
                    var progressed = false
                    for ((ev, _) in transport1.published.toList()) {
                        if (ev.kind == GiftWrapEvent.KIND && deliveredWraps.add("1->2:${ev.id}")) {
                            engine2.handleGiftWrap(ev)
                            progressed = true
                        }
                    }
                    for ((ev, _) in transport2.published.toList()) {
                        if (ev.kind == GiftWrapEvent.KIND && deliveredWraps.add("2->1:${ev.id}")) {
                            engine1.handleGiftWrap(ev)
                            progressed = true
                        }
                    }
                    if (!progressed) return
                }
            }

            // Complete 2-of-2 DKG between engine1 (coordinator) and engine2.
            val dkg = engine1.proposeDkg(BridgeFrostTransportKind.NIP17, "bp-room", 2, setOf(pub2))
            pumpRelays()
            engine2.approveDkg(dkg.id)
            pumpRelays()
            assertEquals(BridgeDkgStage.COMPLETE, engine1.frostStore.getDkg(dkg.id)?.stage)
            assertEquals(BridgeDkgStage.COMPLETE, engine2.frostStore.getDkg(dkg.id)?.stage)

            // Start 2-of-2 FROST signing for a public kind:31980 event.
            val frost = engine1.proposeFrostSigning(
                transportKind = BridgeFrostTransportKind.NIP17,
                chatRoomId = "bp-room",
                dkgSessionId = dkg.id,
                kind = 31980,
                tags = arrayOf(arrayOf("d", "pr-29")),
                content = "APPROVE",
            )
            // Deliver proposal + nonce + signer set up to peer2's partial signature, then fill engine1's
            // protocol outbox (1/1) right before delivering peer2's partial signature!
            pumpRelays()
            engine2.approveFrostSigning(frost.id)
            // Intercept engine2's published wraps: deliver nonces first, then pause before final partial.
            val wrapsFrom2 = transport2.published.map { it.first }.filter { it.kind == GiftWrapEvent.KIND }
            for (w in wrapsFrom2) {
                if (deliveredWraps.add("2->1:${w.id}")) {
                    engine1.handleGiftWrap(w)
                }
            }
            // Now engine1 sent FROST_SIGNER_SET + partial; let engine2 receive signer set and produce its partial.
            for ((ev, _) in transport1.published.toList()) {
                if (ev.kind == GiftWrapEvent.KIND && deliveredWraps.add("1->2:${ev.id}")) {
                    engine2.handleGiftWrap(ev)
                }
            }
            val finalPartialWraps = transport2.published.map { it.first }
                .filter { it.kind == GiftWrapEvent.KIND && "2->1:${it.id}" !in deliveredWraps }
            assertTrue(finalPartialWraps.isNotEmpty(), "Expected peer2 partial signature wrap")

            // Put relay1 in transient outage and pre-fill 1 of 2 protocol outbox slots so
            // FROST_SIGNATURE consumes slot 2/2 and completeFrost's kind:31980 hits backpressure!
            transport1.publishHandler = { _, targets ->
                BridgePublishOutcome(
                    acceptedCount = 0,
                    failureReasons = targets.map { "$it: rate-limited: outage" },
                    relayResults = targets.map {
                        BridgeRelayPublishResult(it, BridgeRelayPublishStatus.RETRYABLE_FAILURE, "rate-limited: outage")
                    },
                )
            }
            val filler = engine1.signer.sign(EventTemplate<Event>(TimeUtils.now(), KeyPackageEvent.KIND, emptyArray(), "bp-filler"))
            engine1.stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = filler.id,
                    eventJson = filler.toJson(),
                    relays = listOf(relay),
                    isProtocolEvent = true,
                ),
            )
            // Deliver peer2's final partial signature while relay1 is in outage with 1/2 slots used:
            // FROST_SIGNATURE fills slot 2/2, and completeFrost's kind:31980 hits BridgeOutboundOutboxFullException.
            for (w in finalPartialWraps) {
                if (deliveredWraps.add("2->1:${w.id}")) {
                    engine1.handleGiftWrap(w)
                }
            }

            // Session MUST have aggregated signatures, MUST NOT be marked COMPLETE (stranding kind:31980),
            // and MUST NOT be marked FAILED.
            val deferredFrost = assertNotNull(engine1.frostStore.getFrost(frost.id))
            assertEquals(BridgeFrostStage.COLLECTING_PARTIALS, deferredFrost.stage)
            assertTrue(deferredFrost.items.all { it.signature != null }, "Signatures should already be aggregated")
            assertTrue(
                transport1.published.none { it.first.kind == 31980 },
                "Public kind:31980 event must not have been dropped or prematurely published while outbox full",
            )

            // Relay recovers -> flushPendingPublishes() drains filler + FROST_SIGNATURE and
            // resumePendingCeremonies() completes FROST and publishes the verified public kind:31980 event!
            transport1.publishHandler = null
            assertEquals(2, engine1.flushPendingPublishes())

            val completedFrost = assertNotNull(engine1.frostStore.getFrost(frost.id))
            assertEquals(BridgeFrostStage.COMPLETE, completedFrost.stage)
            assertTrue(
                transport1.published.any { it.first.kind == 31980 },
                "Verified public kind:31980 event MUST be published once protocol outbox drains",
            )
            assertTrue(
                notes1.any { it.type == "frost_signed" && it.sessionId == frost.id },
                "frost_signed notification must be emitted once completion succeeds",
            )
            assertTrue(engine1.stateStore.pendingPublishes().isEmpty())
        } finally {
            tempDir1.toFile().deleteRecursively()
            tempDir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun `capacity-1 proposal resumes host key immediately and empty or rejection-only flushes resume deferred ceremonies`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-cap1-resume-")
        try {
            val peer = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val relay = "wss://relay.twentyone.ist"
            val config = BridgeProfileConfig(
                name = "cap1-bot",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(peer.pubKey.lowercase()),
                allowedGroupsHex = emptySet(),
                stateDir = tempDir,
            )

            // 1. Capacity-1 proposal: DKG_PROPOSAL fills slot 1/1 and defers DKG_HOST_KEY;
            //    immediate flushSideEffects publishes DKG_PROPOSAL and immediately resumes & publishes DKG_HOST_KEY.
            val transport1 = RecordingOutcomeTransport()
            val engine1 = BridgeProfileEngine(
                config = config,
                transport = transport1,
                onInboundMessage = { true },
                maxPendingOutboundProtocol = 1,
            )
            val dkg1 = engine1.proposeDkg(BridgeFrostTransportKind.NIP17, "cap1-room", 2, setOf(peer.pubKey.lowercase()))
            val wraps1 = transport1.published.map { it.first }.filter { it.kind == GiftWrapEvent.KIND }
            assertEquals(2, wraps1.size, "Both DKG_PROPOSAL and resumed DKG_HOST_KEY must be published at capacity 1")
            val stored1 = assertNotNull(engine1.frostStore.getDkg(dkg1.id))
            assertTrue(stored1.proposalSent)
            assertTrue(engine1.pubkeyHex in stored1.hostKeys)
            assertTrue(engine1.stateStore.pendingPublishes().isEmpty())

            // 2. Empty-outbox restart: session on disk with unsent host key and EMPTY pendingPublishes
            //    must resume on cold-restart flushPendingPublishes().
            val emptyRestartSessionId = RandomInstance.bytes(32).toHexKey()
            engine1.frostStore.saveDkg(
                StoredDkgSession(
                    id = emptyRestartSessionId,
                    transport = BridgeFrostTransportKind.NIP17,
                    chatRoomId = "cap1-room",
                    coordinatorPubkey = peer.pubKey.lowercase(),
                    threshold = 2,
                    participants = listOf(engine1.pubkeyHex, peer.pubKey.lowercase()).sorted(),
                    hostPublicKey = engine1.frostEngine.hostPublicKeyHex,
                    round1Random = RandomInstance.bytes(32).toHexKey(),
                    round2AuxRandom = RandomInstance.bytes(32).toHexKey(),
                    approved = true,
                    stage = BridgeDkgStage.COLLECTING_HOST_KEYS,
                    proposalSent = true,
                ),
            )
            assertTrue(engine1.stateStore.pendingPublishes().isEmpty())
            engine1.stop()

            val restartTransport = RecordingOutcomeTransport()
            val restartedEngine = BridgeProfileEngine(
                config = config,
                transport = restartTransport,
                onInboundMessage = { true },
                maxPendingOutboundProtocol = 1,
            )
            assertEquals(0, restartedEngine.flushPendingPublishes(), "Outbox started empty")
            assertTrue(
                restartedEngine.pubkeyHex in assertNotNull(restartedEngine.frostStore.getDkg(emptyRestartSessionId)).hostKeys,
                "Empty-outbox flush on restart must resume deferred host key",
            )
            assertEquals(1, restartTransport.published.count { it.first.kind == GiftWrapEvent.KIND })

            // 3. Rejection-only drain: filler rejected (accepted == 0, outbox freed) MUST still resume deferred session.
            val rejSessionId = RandomInstance.bytes(32).toHexKey()
            restartedEngine.frostStore.saveDkg(
                StoredDkgSession(
                    id = rejSessionId,
                    transport = BridgeFrostTransportKind.NIP17,
                    chatRoomId = "cap1-room",
                    coordinatorPubkey = peer.pubKey.lowercase(),
                    threshold = 2,
                    participants = listOf(restartedEngine.pubkeyHex, peer.pubKey.lowercase()).sorted(),
                    hostPublicKey = restartedEngine.frostEngine.hostPublicKeyHex,
                    round1Random = RandomInstance.bytes(32).toHexKey(),
                    round2AuxRandom = RandomInstance.bytes(32).toHexKey(),
                    approved = true,
                    stage = BridgeDkgStage.COLLECTING_HOST_KEYS,
                    proposalSent = true,
                ),
            )
            val rejectedFiller = restartedEngine.signer.sign(EventTemplate<Event>(TimeUtils.now(), KeyPackageEvent.KIND, emptyArray(), "rejected-filler"))
            restartedEngine.stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = rejectedFiller.id,
                    eventJson = rejectedFiller.toJson(),
                    relays = listOf(relay),
                    isProtocolEvent = true,
                ),
            )
            restartTransport.published.clear()
            restartTransport.publishHandler = { ev, targets ->
                if (ev.id == rejectedFiller.id) {
                    BridgePublishOutcome(
                        acceptedCount = 0,
                        failureReasons = targets.map { "$it: blocked: policy" },
                        relayResults = targets.map {
                            BridgeRelayPublishResult(it, BridgeRelayPublishStatus.REJECTED, "blocked: policy")
                        },
                    )
                } else {
                    BridgePublishOutcome(
                        acceptedCount = targets.size,
                        relayResults = targets.map { BridgeRelayPublishResult(it, BridgeRelayPublishStatus.ACCEPTED) },
                    )
                }
            }
            assertEquals(0, restartedEngine.flushPendingPublishes(), "Filler was rejected so accepted == 0")
            assertTrue(
                restartedEngine.pubkeyHex in assertNotNull(restartedEngine.frostStore.getDkg(rejSessionId)).hostKeys,
                "Rejection-only drain must still resume deferred DKG ceremony",
            )
            assertTrue(
                restartTransport.published.any { it.first.id != rejectedFiller.id && it.first.kind == GiftWrapEvent.KIND },
                "Deferred host key wrap must be published after rejection-only drain",
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `crash between proposal enqueue and session update recovers both DKG and FROST proposals across restart`(): Unit = runBlocking {
        val tempDir1 = Files.createTempDirectory("giza-bridge-prop-crash-1-")
        val tempDir2 = Files.createTempDirectory("giza-bridge-prop-crash-2-")
        try {
            val relay = "wss://relay.twentyone.ist"
            val key1 = KeyPair()
            val key2 = KeyPair()
            val pub1 = key1.pubKey.toHexKey().lowercase()
            val pub2 = key2.pubKey.toHexKey().lowercase()
            val cfg1 = BridgeProfileConfig(
                name = "coord-crash",
                privateKeyHex = key1.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(pub2),
                allowedGroupsHex = emptySet(),
                stateDir = tempDir1,
            )
            val cfg2 = BridgeProfileConfig(
                name = "peer-crash",
                privateKeyHex = key2.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(pub1),
                allowedGroupsHex = emptySet(),
                stateDir = tempDir2,
            )
            class SimulatedPostEnqueueCrash : RuntimeException("crash right after bridge-state enqueue")

            // 1. Crash right after DKG_PROPOSAL commits to bridge-state.json (before proposalSent=true save).
            val preCrashTransport1 = RecordingOutcomeTransport()
            val preCrashEngine1 = BridgeProfileEngine(config = cfg1, transport = preCrashTransport1, onInboundMessage = { true })
            preCrashEngine1.stateStore.onBridgeStateDirSynced = { throw SimulatedPostEnqueueCrash() }
            assertFailsWith<SimulatedPostEnqueueCrash> {
                preCrashEngine1.proposeDkg(BridgeFrostTransportKind.NIP17, "crash-room", 2, setOf(pub2))
            }
            preCrashEngine1.stateStore.onBridgeStateDirSynced = null
            preCrashEngine1.releaseStateLockForCrashTest()

            // Cold restart coordinator from disk: session (with round randomness) AND queued proposal BOTH survive!
            val transport1 = RecordingOutcomeTransport()
            val transport2 = RecordingOutcomeTransport()
            val engine1 = BridgeProfileEngine(config = cfg1, transport = transport1, onInboundMessage = { true })
            val engine2 = BridgeProfileEngine(config = cfg2, transport = transport2, onInboundMessage = { true })
            val recoveredDkg = engine1.frostStore.allDkg().single()
            assertFalse(recoveredDkg.proposalSent, "Proposal-pending flag should be false prior to recovery")
            assertEquals(1, engine1.stateStore.pendingPublishes().size, "DKG_PROPOSAL must be durably queued")

            val deliveredWraps = HashSet<String>()
            suspend fun pumpRelays() {
                repeat(12) {
                    var progressed = false
                    for ((ev, _) in transport1.published.toList()) {
                        if (ev.kind == GiftWrapEvent.KIND && deliveredWraps.add("1->2:${ev.id}")) {
                            engine2.handleGiftWrap(ev)
                            progressed = true
                        }
                    }
                    for ((ev, _) in transport2.published.toList()) {
                        if (ev.kind == GiftWrapEvent.KIND && deliveredWraps.add("2->1:${ev.id}")) {
                            engine1.handleGiftWrap(ev)
                            progressed = true
                        }
                    }
                    if (!progressed) return
                }
            }

            engine1.flushPendingPublishes()
            pumpRelays()
            engine2.approveDkg(recoveredDkg.id)
            pumpRelays()
            assertEquals(BridgeDkgStage.COMPLETE, engine1.frostStore.getDkg(recoveredDkg.id)?.stage)
            assertEquals(BridgeDkgStage.COMPLETE, engine2.frostStore.getDkg(recoveredDkg.id)?.stage)
            assertTrue(engine1.frostStore.getDkg(recoveredDkg.id)!!.proposalSent)

            // 2. Crash right after FROST_PROPOSAL commits to bridge-state.json (before proposalSent=true save).
            engine1.stateStore.onBridgeStateDirSynced = { throw SimulatedPostEnqueueCrash() }
            assertFailsWith<SimulatedPostEnqueueCrash> {
                engine1.proposeFrostSigning(
                    transportKind = BridgeFrostTransportKind.NIP17,
                    chatRoomId = "crash-room",
                    dkgSessionId = recoveredDkg.id,
                    kind = 31980,
                    tags = arrayOf(arrayOf("d", "pr-29-crash")),
                    content = "APPROVE",
                )
            }
            engine1.stateStore.onBridgeStateDirSynced = null
            engine1.releaseStateLockForCrashTest()

            // Cold restart coordinator from disk: FROST session (with nonceRandom) AND queued proposal BOTH survive!
            val transport1b = RecordingOutcomeTransport()
            val engine1b = BridgeProfileEngine(config = cfg1, transport = transport1b, onInboundMessage = { true })
            val recoveredFrost = engine1b.frostStore.allFrost().single()
            assertFalse(recoveredFrost.proposalSent)
            assertEquals(1, engine1b.stateStore.pendingPublishes().size)

            suspend fun pumpRelaysAfterRestart() {
                repeat(12) {
                    var progressed = false
                    for ((ev, _) in transport1b.published.toList()) {
                        if (ev.kind == GiftWrapEvent.KIND && deliveredWraps.add("1b->2:${ev.id}")) {
                            engine2.handleGiftWrap(ev)
                            progressed = true
                        }
                    }
                    for ((ev, _) in transport2.published.toList()) {
                        if (ev.kind == GiftWrapEvent.KIND && deliveredWraps.add("2->1b:${ev.id}")) {
                            engine1b.handleGiftWrap(ev)
                            progressed = true
                        }
                    }
                    if (!progressed) return
                }
            }

            engine1b.flushPendingPublishes()
            pumpRelaysAfterRestart()
            engine2.approveFrostSigning(recoveredFrost.id)
            pumpRelaysAfterRestart()
            assertEquals(BridgeFrostStage.COMPLETE, engine1b.frostStore.getFrost(recoveredFrost.id)?.stage)
            assertTrue(engine1b.frostStore.getFrost(recoveredFrost.id)!!.proposalSent)
            assertTrue(transport1b.published.any { it.first.kind == 31980 })
        } finally {
            tempDir1.toFile().deleteRecursively()
            tempDir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun `crash after FROST signer-set persistence followed by late lower-ID nonce never forks chosen signer set`(): Unit = runBlocking {
        val dirs = List(3) { Files.createTempDirectory("giza-bridge-signerset-fork-$it-") }
        try {
            val relay = "wss://relay.twentyone.ist"
            val keys = List(3) { KeyPair() }
            val pubs = keys.map { it.pubKey.toHexKey().lowercase() }
            val transports = MutableList(3) { RecordingOutcomeTransport() }
            val configs = List(3) { idx ->
                BridgeProfileConfig(
                    name = "signer-$idx",
                    privateKeyHex = keys[idx].privKey!!.toHexKey(),
                    relays = listOf(relay),
                    allowedUsersHex = pubs.filterIndexed { i, _ -> i != idx }.toSet(),
                    allowedGroupsHex = emptySet(),
                    stateDir = dirs[idx],
                )
            }
            val engines = MutableList(3) { idx ->
                BridgeProfileEngine(config = configs[idx], transport = transports[idx], onInboundMessage = { true })
            }

            // Deliver NIP-17 wraps selectively by p-tag recipient.
            val delivered = HashSet<String>()
            suspend fun pumpAll(activeEngines: List<BridgeProfileEngine>, activeTransports: List<RecordingOutcomeTransport>) {
                repeat(16) {
                    var progressed = false
                    for (src in activeTransports.indices) {
                        for ((ev, _) in activeTransports[src].published.toList()) {
                            if (ev.kind != GiftWrapEvent.KIND) continue
                            val recipient = ev.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)?.lowercase() ?: continue
                            val dst = pubs.indexOf(recipient)
                            if (dst >= 0 && delivered.add("$src->$dst:${ev.id}")) {
                                activeEngines[dst].handleGiftWrap(ev)
                                progressed = true
                            }
                        }
                    }
                    if (!progressed) return
                }
            }

            // Complete 2-of-3 DKG across all 3 participants.
            val dkg = engines[0].proposeDkg(
                transportKind = BridgeFrostTransportKind.NIP17,
                chatRoomId = "fork-room",
                threshold = 2,
                participantPubkeys = setOf(pubs[1], pubs[2]),
            )
            pumpAll(engines, transports)
            engines[1].approveDkg(dkg.id)
            engines[2].approveDkg(dkg.id)
            pumpAll(engines, transports)
            val dkgKey = assertNotNull(engines[0].frostStore.getDkg(dkg.id))
            assertEquals(BridgeDkgStage.COMPLETE, dkgKey.stage)

            // Identify indices by 0-based FROST signerId: pick signerId=2 as coordinator so signers [1, 2]
            // reach threshold FIRST, and signerId=0 arrives LATE after a simulated crash!
            val idMap = dkgKey.participantIds()
            val idx0 = pubs.indexOfFirst { idMap[it] == 0 }
            val idx1 = pubs.indexOfFirst { idMap[it] == 1 }
            val idx2 = pubs.indexOfFirst { idMap[it] == 2 }
            assertTrue(idx0 >= 0 && idx1 >= 0 && idx2 >= 0)

            val frost = engines[idx2].proposeFrostSigning(
                transportKind = BridgeFrostTransportKind.NIP17,
                chatRoomId = "fork-room",
                dkgSessionId = dkg.id,
                kind = 31980,
                tags = arrayOf(arrayOf("d", "pr-29-signerset")),
                content = "APPROVE",
            )

            // Deliver coordinator(idx2)'s proposal + nonce to idx1 and idx0, and have BOTH approve locally
            // WITHOUT delivering idx0's nonce to coordinator yet.
            for ((ev, _) in transports[idx2].published.toList()) {
                if (ev.kind != GiftWrapEvent.KIND) continue
                val recipient = ev.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)?.lowercase() ?: continue
                val dst = pubs.indexOf(recipient)
                if (dst >= 0 && delivered.add("$idx2->$dst:${ev.id}")) {
                    engines[dst].handleGiftWrap(ev)
                }
            }
            engines[idx1].approveFrostSigning(frost.id)
            engines[idx0].approveFrostSigning(frost.id)

            // Collect idx1's nonce wrap destined for coordinator(idx2) and idx0's late nonce wrap destined for coordinator(idx2).
            val idx1WrapsToCoord = transports[idx1].published.map { it.first }
                .filter { ev -> ev.kind == GiftWrapEvent.KIND && ev.tags.any { it.size >= 2 && it[0] == "p" && it[1].equals(pubs[idx2], ignoreCase = true) } }
            val idx0WrapsToCoord = transports[idx0].published.map { it.first }
                .filter { ev -> ev.kind == GiftWrapEvent.KIND && ev.tags.any { it.size >= 2 && it[0] == "p" && it[1].equals(pubs[idx2], ignoreCase = true) } }
            assertTrue(idx1WrapsToCoord.isNotEmpty() && idx0WrapsToCoord.isNotEmpty())

            // Simulate fatal process crash on coordinator(idx2) RIGHT AFTER FROST_SIGNER_SET commits to
            // bridge-state.json (and BEFORE signerSetSent=true is saved to frost-state.json)!
            class SimulatedSignerSetCrash : Error("crash right after signer-set outbox enqueue")
            engines[idx2].stateStore.onBridgeStateDirSynced = { throw SimulatedSignerSetCrash() }
            assertFailsWith<SimulatedSignerSetCrash> {
                for (w in idx1WrapsToCoord) {
                    if (delivered.add("$idx1->$idx2:${w.id}")) {
                        engines[idx2].handleGiftWrap(w)
                    }
                }
            }
            engines[idx2].stateStore.onBridgeStateDirSynced = null
            engines[idx2].releaseStateLockForCrashTest()

            // Cold-restart coordinator(idx2) from disk!
            val restartedCoordTransport = RecordingOutcomeTransport()
            val restartedCoord = BridgeProfileEngine(
                config = configs[idx2],
                transport = restartedCoordTransport,
                onInboundMessage = { true },
            )
            engines[idx2] = restartedCoord
            transports[idx2] = restartedCoordTransport

            val preLateFrost = assertNotNull(restartedCoord.frostStore.getFrost(frost.id))
            assertEquals(listOf(1, 2), preLateFrost.signerIds, "Chosen signer set [1, 2] must be persisted before broadcast")
            assertFalse(preLateFrost.signerSetSent, "signerSetSent must remain false prior to recovery")
            val persistedAggNonce = assertNotNull(preLateFrost.items.single().aggregatedNonce)

            // Deliver LATE lower-ID nonce from signerId=0 BEFORE flushing!
            for (w in idx0WrapsToCoord) {
                if (delivered.add("$idx0->$idx2:${w.id}")) {
                    restartedCoord.handleGiftWrap(w)
                }
            }

            // Chosen signer set and aggregated nonce MUST NOT fork to [0, 1]!
            val afterLateFrost = assertNotNull(restartedCoord.frostStore.getFrost(frost.id))
            assertEquals(listOf(1, 2), afterLateFrost.signerIds, "Late lower-ID nonce must NEVER fork persisted signer set")
            assertEquals(persistedAggNonce, afterLateFrost.items.single().aggregatedNonce)
            assertTrue(afterLateFrost.signerSetSent)

            // Flush & pump remaining messages -> 2-of-3 FROST completes cleanly using [1, 2]!
            restartedCoord.flushPendingPublishes()
            pumpAll(engines, transports)
            assertEquals(BridgeFrostStage.COMPLETE, restartedCoord.frostStore.getFrost(frost.id)?.stage)
            assertTrue(restartedCoordTransport.published.any { it.first.kind == 31980 })
        } finally {
            dirs.forEach { it.toFile().deleteRecursively() }
        }
    }

    @Test
    fun `dispatcher tryEnqueue paused before state lock rejects stale event across overflow-drain-reset cycle`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val delivered = CopyOnWriteArrayList<String>()
        val freshDelivered = CompletableDeferred<String>()
        val overflowInvocations = AtomicInteger(0)
        val signer = NostrSignerInternal(KeyPair())
        val staleEvent = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "stale-before-overflow"))
        val freshEvent = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "fresh-after-reset"))

        val dispatcher = BridgeSubscriptionDispatcher(
            scope = scope,
            capacity = 8,
            onEvent = { ev ->
                delivered += ev.id
                if (ev.id == freshEvent.id) freshDelivered.complete(ev.id)
            },
            onOverflow = { overflowInvocations.incrementAndGet() },
        )
        try {
            val producerPaused = CountDownLatch(1)
            val allowProducerResume = CountDownLatch(1)
            dispatcher.beforeEnqueueCommitForTest = {
                producerPaused.countDown()
                allowProducerResume.await(5, TimeUnit.SECONDS)
            }

            val staleResult = CompletableDeferred<Boolean>()
            val producerJob = launch(Dispatchers.IO) {
                staleResult.complete(dispatcher.tryEnqueue(staleEvent))
            }
            assertTrue(producerPaused.await(5, TimeUnit.SECONDS), "Producer must pause before acquiring stateLock")

            // While producer is paused after passing initial check, another relay triggers overflow,
            // drains (pendingCount == 0), and resets overflowed back to false!
            dispatcher.triggerOverflow()
            assertEquals(1, overflowInvocations.get())
            assertTrue(dispatcher.isOverflowed())
            dispatcher.awaitDrainedAndReset()
            assertFalse(dispatcher.isOverflowed())

            // Resume stale producer -> epoch mismatch inside stateLock MUST reject staleEvent!
            allowProducerResume.countDown()
            assertFalse(withTimeout(5_000L) { staleResult.await() }, "Stale pre-overflow producer must be rejected after reset")
            producerJob.join()

            // Fresh post-reset enqueue succeeds and is the ONLY event delivered.
            dispatcher.beforeEnqueueCommitForTest = null
            assertTrue(dispatcher.tryEnqueue(freshEvent))
            assertEquals(freshEvent.id, withTimeout(5_000L) { freshDelivered.await() })
            assertEquals(listOf(freshEvent.id), delivered.toList())
        } finally {
            dispatcher.close()
            scope.cancel()
        }
    }

    @Test
    fun `stale epoch-1 drainer cannot clear a newer epoch-2 overflow latch`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val signer = NostrSignerInternal(KeyPair())
        val event1 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "epoch1-in-flight"))
        val postEpoch2Event = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "epoch2-must-reject"))
        val event1Entered = CompletableDeferred<Unit>()
        val releaseEvent1 = CompletableDeferred<Unit>()
        val epoch2OnOverflowEntered = CountDownLatch(1)
        val allowEpoch2OnOverflowFinish = CountDownLatch(1)
        val overflowInvocations = AtomicInteger(0)

        val dispatcher = BridgeSubscriptionDispatcher(
            scope = scope,
            capacity = 4,
            onEvent = { ev ->
                if (ev.id == event1.id && event1Entered.complete(Unit)) {
                    releaseEvent1.await()
                }
            },
            onOverflow = {
                if (overflowInvocations.incrementAndGet() == 2) {
                    epoch2OnOverflowEntered.countDown()
                    allowEpoch2OnOverflowFinish.await(5, TimeUnit.SECONDS)
                }
            },
        )
        try {
            // 1. Enqueue event1 and stall worker so pendingCount == 1 during epoch 1 overflow.
            assertTrue(dispatcher.tryEnqueue(event1))
            withTimeout(5_000L) { event1Entered.await() }
            dispatcher.triggerOverflow()
            val epoch1 = assertNotNull(dispatcher.currentOverflowEpochOrNull())
            assertEquals(1L, epoch1)

            // 2. Start Waiter A (becomes epoch-1 owner) and Waiter B (peer waiter on epoch 1)
            //    using explicit registration latches instead of timing sleeps.
            val epoch1OwnerAcquired = CountDownLatch(1)
            val epoch1PeerRegistered = CountDownLatch(1)
            val epoch2OwnerAcquired = CountDownLatch(1)
            val peerBRecheckPaused = CountDownLatch(1)
            val allowPeerBRecheck = CountDownLatch(1)
            dispatcher.onRecoveryOwnerAcquiredForTest = { tok ->
                if (tok == epoch1) epoch1OwnerAcquired.countDown()
                if (tok == 2L) epoch2OwnerAcquired.countDown()
            }
            dispatcher.onPeerWaiterRegisteredForTest = { tok ->
                if (tok == epoch1) epoch1PeerRegistered.countDown()
            }
            dispatcher.beforePeerWaiterRecheckForTest = { tok ->
                if (tok == epoch1) {
                    peerBRecheckPaused.countDown()
                    allowPeerBRecheck.await(5, TimeUnit.SECONDS)
                }
            }

            val waiterA = launch(Dispatchers.IO) { dispatcher.awaitDrainedAndReset(expectedEpoch = epoch1) }
            assertTrue(epoch1OwnerAcquired.await(5, TimeUnit.SECONDS), "Waiter A must acquire epoch-1 ownership")
            val waiterB = launch(Dispatchers.IO) { dispatcher.awaitDrainedAndReset(expectedEpoch = epoch1) }
            assertTrue(epoch1PeerRegistered.await(5, TimeUnit.SECONDS), "Waiter B must register as epoch-1 peer")

            // 3. Drain event1 -> Waiter A clears epoch 1 and finishes; Waiter B wakes and pauses BEFORE recheck.
            releaseEvent1.complete(Unit)
            withTimeout(5_000L) { waiterA.join() }
            assertTrue(peerBRecheckPaused.await(5, TimeUnit.SECONDS), "Stale waiter B must pause before recheck")
            assertFalse(dispatcher.isOverflowed(), "Epoch 1 should be cleared by owner waiter A")

            // 4. Fresh epoch 2 overflow fires with pendingCount == 0 while its onOverflow callback
            //    is still closing peer sessions AND stale epoch-1 waiter B is paused.
            val epoch2TriggerJob = launch(Dispatchers.IO) { dispatcher.triggerOverflow() }
            assertTrue(epoch2OnOverflowEntered.await(5, TimeUnit.SECONDS), "Epoch 2 onOverflow must start")
            val epoch2 = assertNotNull(dispatcher.currentOverflowEpochOrNull())
            assertEquals(2L, epoch2)
            assertTrue(dispatcher.isOverflowed())

            // 5. Resume stale epoch-1 waiter B -> MUST NOT clear epoch 2's overflow latch!
            allowPeerBRecheck.countDown()
            withTimeout(5_000L) { waiterB.join() }
            assertTrue(dispatcher.isOverflowed(), "Stale epoch-1 drainer must NEVER clear epoch-2 overflow latch")
            assertEquals(epoch2, dispatcher.currentOverflowEpochOrNull())
            assertFalse(
                dispatcher.tryEnqueue(postEpoch2Event),
                "Post-gap event must still be rejected while epoch 2 remains overflowed",
            )

            // 6. Even an epoch-2 drainer must wait until epoch-2 onOverflow finishes closing peer sessions.
            val epoch2Drainer = launch(Dispatchers.IO) { dispatcher.awaitDrainedAndReset(expectedEpoch = epoch2) }
            assertTrue(epoch2OwnerAcquired.await(5, TimeUnit.SECONDS), "Epoch-2 drainer must acquire ownership")
            assertTrue(dispatcher.isOverflowed(), "Epoch 2 must remain latched while onOverflow is still running")
            assertFalse(epoch2Drainer.isCompleted)

            // 7. Once epoch-2 onOverflow finishes, the epoch-2 drainer clears epoch 2 cleanly.
            allowEpoch2OnOverflowFinish.countDown()
            withTimeout(5_000L) { epoch2TriggerJob.join() }
            withTimeout(5_000L) { epoch2Drainer.join() }
            assertFalse(dispatcher.isOverflowed())
            assertEquals(2, overflowInvocations.get())
        } finally {
            allowEpoch2OnOverflowFinish.countDown()
            releaseEvent1.complete(Unit)
            dispatcher.close()
            scope.cancel()
        }
    }

    @Test
    fun `reconnect during backoff drains active overflow before issuing REQ and replays events`(): Unit = runBlocking {
        val prevOverride = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverA = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverB = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val relayAUrl = "ws://127.0.0.1:${serverA.localPort}"
        val relayBUrl = "ws://127.0.0.1:${serverB.localPort}"
        val signer = NostrSignerInternal(KeyPair())

        val event1 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "backoff-in-flight-1"))
        val event2 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "backoff-queued-2"))
        val event3Overflow = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "backoff-overflow-3"))
        val replayEvent = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "backoff-replayed-after-drain"))

        val relayAFirstDisconnected = CompletableDeferred<Unit>()
        val relayASecondConnected = CompletableDeferred<Unit>()
        val relayASecondReqReceived = CompletableDeferred<String>()
        val relayBFirstClosed = CompletableDeferred<Unit>()
        val event1Entered = CompletableDeferred<Unit>()
        val releaseEvent1 = CompletableDeferred<Unit>()
        val replayDelivered = CompletableDeferred<String>()
        val drainReleased = AtomicBoolean(false)
        val reqSentBeforeDrainReleased = AtomicBoolean(false)

        val serverAJob = scope.launch(Dispatchers.IO) {
            val json = Json { ignoreUnknownKeys = true }
            serverA.use { srv ->
                // Connection 1: immediately drop after WS handshake so relayA enters normal backoff.
                val sock1 = srv.accept()
                sock1.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    readClientTextFrame(input)
                }
                relayAFirstDisconnected.complete(Unit)

                // Connection 2: relayA wakes from backoff WHILE relayB's overflow is still latched!
                val sock2 = srv.accept()
                sock2.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    relayASecondConnected.complete(Unit)
                    val reqMsg = readClientTextFrame(input) ?: return@use
                    if (!drainReleased.get()) {
                        reqSentBeforeDrainReleased.set(true)
                    }
                    val subId = json.parseToJsonElement(reqMsg).jsonArray[1].jsonPrimitive.content
                    relayASecondReqReceived.complete(subId)
                    writeServerTextFrame(output, """["EVENT","$subId",${replayEvent.toJson()}]""")
                    replayDelivered.await()
                }
            }
        }

        val serverBJob = scope.launch(Dispatchers.IO) {
            val json = Json { ignoreUnknownKeys = true }
            serverB.use { srv ->
                val sock1 = srv.accept()
                sock1.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    val reqMsg = readClientTextFrame(input) ?: return@use
                    val subId = json.parseToJsonElement(reqMsg).jsonArray[1].jsonPrimitive.content
                    // Wait until relayA is in backoff, then overflow the shared subscription on relayB.
                    relayAFirstDisconnected.await()
                    writeServerTextFrame(output, """["EVENT","$subId",${event1.toJson()}]""")
                    event1Entered.await()
                    writeServerTextFrame(output, """["EVENT","$subId",${event2.toJson()}]""")
                    writeServerTextFrame(output, """["EVENT","$subId",${event3Overflow.toJson()}]""")
                    try {
                        while (readClientTextFrame(input) != null) {
                            // Wait for client close on overflow.
                        }
                    } catch (_: Throwable) {
                        // Expected close.
                    } finally {
                        relayBFirstClosed.complete(Unit)
                    }
                }
            }
        }

        val transport = KtorBridgeNostrTransport(scope = scope, subscriptionQueueCapacity = 1)
        try {
            transport.updateSubscription(
                subscriptionId = "shared-backoff-sub",
                relays = listOf(relayAUrl, relayBUrl),
                filters = listOf(BridgeSubscriptionFilter(kinds = listOf(1))),
                signer = null,
            ) { ev ->
                if (ev.id == event1.id && event1Entered.complete(Unit)) {
                    releaseEvent1.await()
                }
                if (ev.id == replayEvent.id) {
                    replayDelivered.complete(ev.id)
                }
            }

            // 1. Wait for relayB to latch overflow AND relayA to reconnect from backoff while STILL overflowed.
            withTimeout(10_000L) {
                relayBFirstClosed.await()
                relayASecondConnected.await()
            }
            assertTrue(
                transport.isSubscriptionOverflowedForTest("shared-backoff-sub"),
                "Subscription must still be overflowed when relayA reconnects from backoff",
            )
            assertFalse(
                relayASecondReqReceived.isCompleted,
                "relayA must NOT issue REQ while shared subscription is still latched in overflow recovery",
            )

            // 2. Release stalled event1 -> drain finishes, overflow clears, relayA issues REQ and replays event.
            drainReleased.set(true)
            releaseEvent1.complete(Unit)
            assertEquals("shared-backoff-sub", withTimeout(10_000L) { relayASecondReqReceived.await() })
            assertFalse(
                reqSentBeforeDrainReleased.get(),
                "relayA must only send REQ after overflow drain completes",
            )
            assertEquals(replayEvent.id, withTimeout(10_000L) { replayDelivered.await() })
        } finally {
            releaseEvent1.complete(Unit)
            replayDelivered.complete("")
            transport.close()
            serverAJob.cancel()
            serverBJob.cancel()
            runCatching { serverA.close() }
            runCatching { serverB.close() }
            scope.cancel()
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = prevOverride
        }
    }

    @Test
    fun `removing an overflowed subscription with queued events unblocks shared-relay recovery for surviving subscriptions`(): Unit = runBlocking {
        val signer = NostrSignerInternal(KeyPair())

        // Part 1: Dispatcher-level terminal close unblocks both recovery owner and peer waiters
        // when pendingCount > 0 without clearing overflowed or admitting post-close events.
        val unitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val unitEv1 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "unit-close-1"))
        val unitEv2 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "unit-close-2"))
        val unitEvPostClose = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "unit-close-post"))
        val unitEv1Entered = CompletableDeferred<Unit>()
        val unitReleaseEv1 = CompletableDeferred<Unit>()
        val unitDispatcher = BridgeSubscriptionDispatcher(
            scope = unitScope,
            capacity = 4,
            onEvent = { ev ->
                if (ev.id == unitEv1.id && unitEv1Entered.complete(Unit)) {
                    unitReleaseEv1.await()
                }
            },
            onOverflow = {},
        )
        try {
            assertTrue(unitDispatcher.tryEnqueue(unitEv1))
            withTimeout(5_000L) { unitEv1Entered.await() }
            assertTrue(unitDispatcher.tryEnqueue(unitEv2))
            unitDispatcher.triggerOverflow()
            val epoch1 = assertNotNull(unitDispatcher.currentOverflowEpochOrNull())

            val ownerLatch = CountDownLatch(1)
            val peerLatch = CountDownLatch(1)
            unitDispatcher.onRecoveryOwnerAcquiredForTest = { tok -> if (tok == epoch1) ownerLatch.countDown() }
            unitDispatcher.onPeerWaiterRegisteredForTest = { tok -> if (tok == epoch1) peerLatch.countDown() }

            val ownerJob = launch(Dispatchers.IO) { unitDispatcher.awaitDrainedAndReset(expectedEpoch = epoch1) }
            assertTrue(ownerLatch.await(5, TimeUnit.SECONDS))
            val peerJob = launch(Dispatchers.IO) { unitDispatcher.awaitDrainedAndReset(expectedEpoch = epoch1) }
            assertTrue(peerLatch.await(5, TimeUnit.SECONDS))

            // Close while unitEv1 is still stalled AND unitEv2 is still queued (pendingCount == 2).
            unitDispatcher.close()
            withTimeout(5_000L) {
                ownerJob.join()
                peerJob.join()
            }
            assertTrue(unitDispatcher.isClosed())
            assertTrue(unitDispatcher.isOverflowed(), "Terminal close must NOT reset overflow latch to false")
            assertEquals(null, unitDispatcher.currentOverflowEpochOrNull())
            assertFalse(unitDispatcher.tryEnqueue(unitEvPostClose), "Closed dispatcher must never admit events")
        } finally {
            unitReleaseEv1.complete(Unit)
            unitDispatcher.close()
            unitScope.cancel()
        }

        // Part 2: End-to-end shared-relay test — removing an overflowed subscription with queued
        // events unblocks the shared relay loop so a surviving subscription reconnects and receives events.
        val prevOverride = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val relayUrl = "ws://127.0.0.1:${server.localPort}"

        val overflowEv1 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "shared-ovf-1"))
        val overflowEv2 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "shared-ovf-2"))
        val overflowEv3 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "shared-ovf-3"))
        val survivorEv = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "shared-survivor-ok"))

        val overflowEv1Entered = CompletableDeferred<Unit>()
        val releaseOverflowEv1 = CompletableDeferred<Unit>()
        val conn1Closed = CompletableDeferred<Unit>()
        val survivorDelivered = CompletableDeferred<String>()
        val conn2SubIds = CopyOnWriteArrayList<String>()

        val serverJob = scope.launch(Dispatchers.IO) {
            val json = Json { ignoreUnknownKeys = true }
            server.use { srv ->
                // Connection 1: wait for both subscriptions' REQs, then overflow sub-overflow.
                val sock1 = srv.accept()
                sock1.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    val seenSubs = mutableSetOf<String>()
                    while (seenSubs.size < 2) {
                        val msg = readClientTextFrame(input) ?: return@use
                        val arr = json.parseToJsonElement(msg).jsonArray
                        if (arr[0].jsonPrimitive.content == "REQ") {
                            seenSubs += arr[1].jsonPrimitive.content
                        }
                    }
                    writeServerTextFrame(output, """["EVENT","sub-overflow",${overflowEv1.toJson()}]""")
                    overflowEv1Entered.await()
                    writeServerTextFrame(output, """["EVENT","sub-overflow",${overflowEv2.toJson()}]""")
                    writeServerTextFrame(output, """["EVENT","sub-overflow",${overflowEv3.toJson()}]""")
                    try {
                        while (readClientTextFrame(input) != null) {
                            // Wait for client close on overflow.
                        }
                    } catch (_: Throwable) {
                        // Expected close.
                    } finally {
                        conn1Closed.complete(Unit)
                    }
                }

                // Connection 2: shared relay MUST unblock after removeSubscription("sub-overflow"),
                // reconnect, re-issue REQ for sub-survivor, and deliver survivorEv.
                val sock2 = srv.accept()
                sock2.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    val reqMsg = readClientTextFrame(input) ?: return@use
                    val arr = json.parseToJsonElement(reqMsg).jsonArray
                    val subId = arr[1].jsonPrimitive.content
                    conn2SubIds += subId
                    writeServerTextFrame(output, """["EVENT","$subId",${survivorEv.toJson()}]""")
                    survivorDelivered.await()
                }
            }
        }

        val transport = KtorBridgeNostrTransport(scope = scope, subscriptionQueueCapacity = 1)
        try {
            transport.updateSubscription(
                subscriptionId = "sub-overflow",
                relays = listOf(relayUrl),
                filters = listOf(BridgeSubscriptionFilter(kinds = listOf(1))),
                signer = null,
            ) { ev ->
                if (ev.id == overflowEv1.id && overflowEv1Entered.complete(Unit)) {
                    releaseOverflowEv1.await()
                }
            }
            transport.updateSubscription(
                subscriptionId = "sub-survivor",
                relays = listOf(relayUrl),
                filters = listOf(BridgeSubscriptionFilter(kinds = listOf(1))),
                signer = null,
            ) { ev ->
                if (ev.id == survivorEv.id) {
                    survivorDelivered.complete(ev.id)
                }
            }

            withTimeout(10_000L) {
                overflowEv1Entered.await()
                conn1Closed.await()
            }
            assertTrue(transport.isSubscriptionOverflowedForTest("sub-overflow"))

            // Remove sub-overflow WITHOUT releasing overflowEv1 while sub-survivor retains the relay!
            transport.removeSubscription("sub-overflow")

            // Shared relay must unblock, reconnect, subscribe ONLY to sub-survivor, and deliver survivorEv.
            assertEquals(survivorEv.id, withTimeout(10_000L) { survivorDelivered.await() })
            assertEquals(listOf("sub-survivor"), conn2SubIds.toList())
        } finally {
            releaseOverflowEv1.complete(Unit)
            survivorDelivered.complete("")
            transport.close()
            serverJob.cancel()
            runCatching { server.close() }
            scope.cancel()
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = prevOverride
        }
    }

    @Test
    fun `updating an overflowed subscription onto an already-connected relay displaces it and replays after drain`(): Unit = runBlocking {
        val prevOverride = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverA = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverB = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val relayAUrl = "ws://127.0.0.1:${serverA.localPort}"
        val relayBUrl = "ws://127.0.0.1:${serverB.localPort}"
        val signer = NostrSignerInternal(KeyPair())

        val ev1 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "expand-ovf-1"))
        val ev2 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "expand-ovf-2"))
        val ev3 = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "expand-ovf-3"))
        val relayBReplayEvent = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "expand-relayB-replay"))
        val survivingEvent = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1, emptyArray(), "surviving-sub-event"))

        val ev1Entered = CompletableDeferred<Unit>()
        val releaseEv1 = CompletableDeferred<Unit>()
        val relayAConn1Closed = CompletableDeferred<Unit>()
        val relayBConn1Ready = CompletableDeferred<Unit>()
        val relayBConn1Closed = CompletableDeferred<Unit>()
        val relayBConn2ExpandedReq = CompletableDeferred<Unit>()
        val relayBReplayDelivered = CompletableDeferred<String>()
        val survivingDelivered = CompletableDeferred<String>()
        val drainReleased = AtomicBoolean(false)
        val reqSentToRelayBConn1ForExpandingSub = AtomicBoolean(false)
        val reqSentToRelayBConn2BeforeDrain = AtomicBoolean(false)

        val serverAJob = scope.launch(Dispatchers.IO) {
            val json = Json { ignoreUnknownKeys = true }
            serverA.use { srv ->
                val sock1 = srv.accept()
                sock1.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    val reqMsg = readClientTextFrame(input) ?: return@use
                    val subId = json.parseToJsonElement(reqMsg).jsonArray[1].jsonPrimitive.content
                    writeServerTextFrame(output, """["EVENT","$subId",${ev1.toJson()}]""")
                    ev1Entered.await()
                    writeServerTextFrame(output, """["EVENT","$subId",${ev2.toJson()}]""")
                    writeServerTextFrame(output, """["EVENT","$subId",${ev3.toJson()}]""")
                    try {
                        while (readClientTextFrame(input) != null) {
                            // Wait for client close on overflow.
                        }
                    } catch (_: Throwable) {
                        // Expected close.
                    } finally {
                        relayAConn1Closed.complete(Unit)
                    }
                }
            }
        }

        val serverBJob = scope.launch(Dispatchers.IO) {
            val json = Json { ignoreUnknownKeys = true }
            serverB.use { srv ->
                // Connection 1: already connected via surviving-sub. If updateSubscription mistakenly
                // sends REQ for expanding-sub on this connection while overflow is latched, replay
                // immediately (which would be dropped by the latched dispatcher!).
                val sock1 = srv.accept()
                sock1.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    val firstReq = readClientTextFrame(input) ?: return@use
                    assertEquals("surviving-sub", json.parseToJsonElement(firstReq).jsonArray[1].jsonPrimitive.content)
                    relayBConn1Ready.complete(Unit)
                    try {
                        while (true) {
                            val msg = readClientTextFrame(input) ?: break
                            val arr = json.parseToJsonElement(msg).jsonArray
                            if (arr[0].jsonPrimitive.content == "REQ" && arr[1].jsonPrimitive.content == "expanding-sub") {
                                reqSentToRelayBConn1ForExpandingSub.set(true)
                                writeServerTextFrame(output, """["EVENT","expanding-sub",${relayBReplayEvent.toJson()}]""")
                            }
                        }
                    } catch (_: Throwable) {
                        // Expected displacement close when updateSubscription expands onto relayB.
                    } finally {
                        relayBConn1Closed.complete(Unit)
                    }
                }

                // Connection 2: relayB must reconnect ONLY after expanding-sub drains and resets,
                // then resubscribe both surviving-sub and expanding-sub and deliver both replays.
                val sock2 = srv.accept()
                sock2.use { s ->
                    val input = s.getInputStream()
                    val output = s.getOutputStream()
                    writeWsHandshake(output, readHttpHeaders(input))
                    val seenSubs = mutableSetOf<String>()
                    while (seenSubs.size < 2) {
                        val msg = readClientTextFrame(input) ?: return@use
                        val arr = json.parseToJsonElement(msg).jsonArray
                        if (arr[0].jsonPrimitive.content == "REQ") {
                            val subId = arr[1].jsonPrimitive.content
                            seenSubs += subId
                            if (subId == "expanding-sub") {
                                if (!drainReleased.get()) {
                                    reqSentToRelayBConn2BeforeDrain.set(true)
                                }
                                relayBConn2ExpandedReq.complete(Unit)
                                writeServerTextFrame(output, """["EVENT","expanding-sub",${relayBReplayEvent.toJson()}]""")
                            } else if (subId == "surviving-sub") {
                                writeServerTextFrame(output, """["EVENT","surviving-sub",${survivingEvent.toJson()}]""")
                            }
                        }
                    }
                    relayBReplayDelivered.await()
                    survivingDelivered.await()
                }
            }
        }

        val transport = KtorBridgeNostrTransport(scope = scope, subscriptionQueueCapacity = 1)
        try {
            // 1. Keep relayB connected via a surviving subscription.
            transport.updateSubscription(
                subscriptionId = "surviving-sub",
                relays = listOf(relayBUrl),
                filters = listOf(BridgeSubscriptionFilter(kinds = listOf(1))),
                signer = null,
            ) { ev ->
                if (ev.id == survivingEvent.id) {
                    survivingDelivered.complete(ev.id)
                }
            }
            withTimeout(10_000L) { relayBConn1Ready.await() }

            // 2. Start expanding-sub on relayA only and overflow it while ev1 stalls the worker.
            val expandingHandler: suspend (Event) -> Unit = { ev ->
                if (ev.id == ev1.id && ev1Entered.complete(Unit)) {
                    releaseEv1.await()
                }
                if (ev.id == relayBReplayEvent.id) {
                    relayBReplayDelivered.complete(ev.id)
                }
            }
            transport.updateSubscription(
                subscriptionId = "expanding-sub",
                relays = listOf(relayAUrl),
                filters = listOf(BridgeSubscriptionFilter(kinds = listOf(1))),
                signer = null,
                onEvent = expandingHandler,
            )
            withTimeout(10_000L) {
                ev1Entered.await()
                relayAConn1Closed.await()
            }
            assertTrue(transport.isSubscriptionOverflowedForTest("expanding-sub"))
            assertFalse(relayBConn1Closed.isCompleted, "relayB should still be connected before subscription expands")

            // 3. Expand overflowed expanding-sub onto already-connected relayB BEFORE releasing ev1.
            transport.updateSubscription(
                subscriptionId = "expanding-sub",
                relays = listOf(relayAUrl, relayBUrl),
                filters = listOf(BridgeSubscriptionFilter(kinds = listOf(1))),
                signer = null,
                onEvent = expandingHandler,
            )

            // relayB's existing session must be displaced WITHOUT receiving a premature REQ for expanding-sub.
            withTimeout(10_000L) { relayBConn1Closed.await() }
            assertFalse(
                reqSentToRelayBConn1ForExpandingSub.get(),
                "updateSubscription must NOT send REQ onto already-connected relayB while overflowed",
            )
            assertFalse(
                relayBConn2ExpandedReq.isCompleted,
                "relayB must wait for expanding-sub drain before issuing REQ on reconnect",
            )

            // 4. Release ev1 -> drain finishes, overflow clears, relayB reconnects and replays both subs cleanly.
            drainReleased.set(true)
            releaseEv1.complete(Unit)
            withTimeout(10_000L) { relayBConn2ExpandedReq.await() }
            assertFalse(
                reqSentToRelayBConn2BeforeDrain.get(),
                "relayB reconnect REQ must only be sent after overflow drain completes",
            )
            assertEquals(relayBReplayEvent.id, withTimeout(10_000L) { relayBReplayDelivered.await() })
            assertEquals(survivingEvent.id, withTimeout(10_000L) { survivingDelivered.await() })
        } finally {
            releaseEv1.complete(Unit)
            relayBReplayDelivered.complete("")
            survivingDelivered.complete("")
            transport.close()
            serverAJob.cancel()
            serverBJob.cancel()
            runCatching { serverA.close() }
            runCatching { serverB.close() }
            scope.cancel()
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = prevOverride
        }
    }
}
