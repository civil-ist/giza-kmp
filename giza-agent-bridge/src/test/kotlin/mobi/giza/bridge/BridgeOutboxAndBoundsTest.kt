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
import com.vitorpamplona.quartz.utils.TimeUtils
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.roomId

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
}
