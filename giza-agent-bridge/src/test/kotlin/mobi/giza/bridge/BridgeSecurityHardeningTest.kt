package mobi.giza.bridge

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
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
import java.io.BufferedReader
import java.io.BufferedWriter
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.routingId

/**
 * Security hardening tests for PR 3:
 * - H4: Command approvals bound to live persisted prompt, command hash, offered choices, expiry, and single-use settlement
 * - M1: `reload_profile` atomically replaces engine on config/key/allowlist change and fails closed on invalid/recreate configs
 * - M5: Bridge NIP-17 protocol wraps carry NIP-40 expiration and reject expired/malformed/stale protocol rumors
 * - M6: Relay `EVENT` frames are strictly bound to receiving relay URL, auth pubkey, and subscription filters
 */
@OptIn(ExperimentalEncodingApi::class)
class BridgeSecurityHardeningTest {

    private class RecordingTransport : BridgeNostrTransport {
        val published = CopyOnWriteArrayList<Event>()
        val removedSubscriptions = CopyOnWriteArrayList<String>()
        val subscriptionHandlers = ConcurrentHashMap<String, suspend (Event) -> Unit>()
        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit
        override suspend fun publish(event: Event, relays: Collection<String>, signer: NostrSigner?): Int {
            published += event
            return 1
        }
        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: NostrSigner?,
            onReconnect: (suspend () -> Unit)?,
            onEvent: suspend (Event) -> Unit,
        ) {
            subscriptionHandlers[subscriptionId] = onEvent
        }
        override suspend fun removeSubscription(subscriptionId: String) {
            subscriptionHandlers.remove(subscriptionId)
            removedSubscriptions += subscriptionId
        }
        override suspend fun close() = Unit
    }

    private suspend fun buildWelcomeWrap(
        inviter: NostrSignerInternal,
        recipientPubkey: HexKey,
        welcomeBytes: ByteArray,
        kpEventId: HexKey,
        relay: String,
    ): GiftWrapEvent {
        val rumor = RumorAssembler.assembleRumor(
            pubKey = inviter.pubKey,
            ev = WelcomeEvent.build(
                welcomeBase64 = Base64.encode(welcomeBytes),
                keyPackageEventId = kpEventId,
                relays = listOf(RelayUrlNormalizer.normalize(relay)),
                createdAt = TimeUtils.now(),
            ),
        )
        val seal = SealEvent.create(event = rumor, encryptTo = recipientPubkey, signer = inviter)
        return GiftWrapEvent.create(seal, recipientPubkey)
    }

    @Test
    fun `H4 bridge binds approval replies to live persisted prompt, offered choices, expiry, command hash, and single-use`() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-h4-")
        try {
            val transport = RecordingTransport()
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val relay = "wss://relay.twentyone.ist"
            val group = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "H4 Room", description = ""),
            )
            val roomId = group.roomId().lowercase()
            val delivered = mutableListOf<BridgeInboundMessage>()
            val agentKey = KeyPair()
            val cfg = BridgeProfileConfig(
                name = "hermes-h4",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = setOf(roomId),
                requireMention = true,
                stateDir = tempDir.resolve("state"),
            )
            val engine = BridgeProfileEngine(cfg, transport, onInboundMessage = { delivered += it; true })
            engine.start()
            val kpEvent = transport.published.filterIsInstance<KeyPackageEvent>().last()
            val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
            val addRes = group.addMember(kpBytes)
            assertNotNull(engine.handleGiftWrap(buildWelcomeWrap(kemal, engine.pubkeyHex, addRes.welcomeBytes!!, kpEvent.id, relay)))

            suspend fun sendReplyFromHuman(
                requestId: String,
                choice: String,
                promptEventId: HexKey?,
                createdAt: Long = TimeUtils.now(),
            ) {
                val tagList = mutableListOf<Array<String>>()
                if (promptEventId != null) tagList += arrayOf("e", promptEventId, "", "reply")
                tagList += arrayOf("p", engine.pubkeyHex)
                tagList += arrayOf("giza-approval-reply", requestId, choice)
                val rumor = RumorAssembler.assembleRumor(
                    pubKey = kemalHex,
                    ev = EventTemplate(
                        createdAt = createdAt,
                        kind = ChatEvent.KIND,
                        tags = tagList.toTypedArray(),
                        content = "Decision ($requestId)",
                    ),
                )
                val ev = NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            group.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload()),
                            group.exporterSecret(),
                        ),
                        nostrGroupId = group.routingId(),
                    )
                )
                engine.handleGroupEvent(ev)
            }

            // 1. Unknown request_id must be dropped.
            sendReplyFromHuman("never-issued-req", "once", "a".repeat(64))
            assertEquals(0, delivered.size)

            // Issue a live prompt offering only ["once", "deny"].
            val command = "git push origin main"
            val now = TimeUtils.now()
            val receipt = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve push?",
                approval = BridgeApprovalPrompt(
                    requestId = "req-live-1",
                    command = command,
                    reason = "push",
                    choices = listOf("once", "deny"),
                    expiresAt = now + 120L,
                ),
            )
            // Keep human's group ratchet synced with agent's outbound message.
            group.decrypt(GroupEventEncryption.decrypt(receipt.groupEvent.encryptedContent(), group.exporterSecret()))

            // 2. Missing promptEventId must be dropped.
            sendReplyFromHuman("req-live-1", "once", promptEventId = null)
            assertEquals(0, delivered.size)

            // 3. Wrong promptEventId must be dropped.
            sendReplyFromHuman("req-live-1", "once", promptEventId = "b".repeat(64))
            assertEquals(0, delivered.size)

            // 4. Unoffered choice ("always" not in ["once", "deny"]) must be dropped.
            sendReplyFromHuman("req-live-1", "always", promptEventId = receipt.rumorId)
            assertEquals(0, delivered.size)

            // 5. Late decision stamped at/after expiresAt must be dropped.
            sendReplyFromHuman("req-live-1", "once", promptEventId = receipt.rumorId, createdAt = now + 120L)
            assertEquals(0, delivered.size)

            // 6. Valid decision settles once and includes verified command_hash.
            sendReplyFromHuman("req-live-1", "once", promptEventId = receipt.rumorId, createdAt = now + 5L)
            assertEquals(1, delivered.size)
            val accepted = delivered.single().approvalReply
            assertNotNull(accepted)
            assertEquals("req-live-1", accepted.requestId)
            assertEquals("once", accepted.choice)
            assertEquals(receipt.rumorId, accepted.promptEventId)
            assertEquals(BridgeProfileEngine.sha256Hex(command), accepted.commandHash)

            // 7. Replaying a second decision for the already-settled prompt must be dropped (even after restart!).
            sendReplyFromHuman("req-live-1", "deny", promptEventId = receipt.rumorId, createdAt = now + 10L)
            assertEquals(1, delivered.size)
            engine.stop()

            val restartedDelivered = mutableListOf<BridgeInboundMessage>()
            val restarted = BridgeProfileEngine(cfg, transport, onInboundMessage = { restartedDelivered += it; true })
            restarted.start()
            val replayRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = now + 15L,
                    kind = ChatEvent.KIND,
                    tags = arrayOf(
                        arrayOf("e", receipt.rumorId, "", "reply"),
                        arrayOf("p", engine.pubkeyHex),
                        arrayOf("giza-approval-reply", "req-live-1", "once"),
                    ),
                    content = "Replayed approval",
                ),
            )
            val replayEv = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        group.encrypt(MarmotAppEvent.fromEvent(replayRumor).encodeToPayload()),
                        group.exporterSecret(),
                    ),
                    nostrGroupId = group.routingId(),
                )
            )
            restarted.handleGroupEvent(replayEv)
            assertEquals(0, restartedDelivered.size, "Already-settled prompt must remain consumed across restarts")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M1 reload_profile atomically replaces engine on key or allowlist change and fails closed on recreate or invalid config`() = runBlocking {
        val tempRoot = Files.createTempDirectory("giza-bridge-m1-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val transport = RecordingTransport()
        val socketPath = tempRoot.resolve("bridge.sock")
        val server = BridgeIpcServer(socketPath, tempRoot, transport, scope)
        val json = Json { ignoreUnknownKeys = true }

        fun writeProfile(
            name: String,
            privKeyHex: String,
            allowedUsers: List<String>,
            recreateMarker: Boolean = false,
            brokenJson: Boolean = false,
        ): Path {
            val dir = tempRoot.resolve("profiles").resolve(name)
            Files.createDirectories(dir)
            Files.writeString(dir.resolve(".env"), "GIZA_PRIVATE_KEY=$privKeyHex\n")
            val jsonContent = if (brokenJson) {
                "{not valid json"
            } else {
                val usersJson = allowedUsers.joinToString(",") { "\"$it\"" }
                """{"name":"$name","pubkey":"00","platform":"giza","relays":["wss://relay.twentyone.ist"],"allowed_users":[$usersJson],"allowed_groups":[]}"""
            }
            Files.writeString(dir.resolve("profile.json"), jsonContent)
            val marker = dir.resolve(".hermes-profiles-recreate.json")
            if (recreateMarker) {
                Files.writeString(marker, """{"reason":"recreate"}""")
            } else {
                Files.deleteIfExists(marker)
            }
            return dir
        }

        try {
            val aliceHex = KeyPair().pubKey.toHexKey()
            val bobHex = KeyPair().pubKey.toHexKey()
            val key1 = KeyPair()
            val key2 = KeyPair()
            val pub1 = key1.pubKey.toHexKey()
            val pub2 = key2.pubKey.toHexKey()

            writeProfile("ops-m1", key1.privKey!!.toHexKey(), listOf(aliceHex, bobHex))
            server.startServer()

            SocketChannel.open(StandardProtocolFamily.UNIX).use { sock ->
                sock.connect(UnixDomainSocketAddress.of(socketPath))
                val reader = BufferedReader(Channels.newReader(sock, StandardCharsets.UTF_8))
                val writer = BufferedWriter(Channels.newWriter(sock, StandardCharsets.UTF_8))

                fun rpc(req: String): kotlinx.serialization.json.JsonObject {
                    writer.write(req)
                    writer.newLine()
                    writer.flush()
                    return json.parseToJsonElement(reader.readLine()).jsonObject
                }

                // Initial load with key1.
                val r1 = rpc("""{"id":"1","op":"reload_profile","profile":"ops-m1"}""")
                assertTrue(r1["ok"]!!.jsonPrimitive.boolean)
                assertEquals(pub1, r1["pubkey"]!!.jsonPrimitive.content)

                // Rotate private key to key2 and revoke alice from allowed_users.
                writeProfile("ops-m1", key2.privKey!!.toHexKey(), listOf(bobHex))
                val r2 = rpc("""{"id":"2","op":"reload_profile","profile":"ops-m1"}""")
                assertTrue(r2["ok"]!!.jsonPrimitive.boolean)
                assertEquals(pub2, r2["pubkey"]!!.jsonPrimitive.content, "reload_profile must replace engine with new private key")
                assertTrue(
                    transport.removedSubscriptions.any { it.startsWith("giza:gw:ops-m1:") },
                    "old engine subscriptions must be torn down",
                )

                val s2 = rpc("""{"id":"3","op":"profile_status","profile":"ops-m1"}""")
                assertTrue(s2["ok"]!!.jsonPrimitive.boolean)
                assertEquals(pub2, s2["pubkey"]!!.jsonPrimitive.content)

                // Recreation marker must fail closed and unload the running engine.
                writeProfile("ops-m1", key2.privKey!!.toHexKey(), listOf(bobHex), recreateMarker = true)
                val r3 = rpc("""{"id":"4","op":"reload_profile","profile":"ops-m1"}""")
                assertFalse(r3["ok"]!!.jsonPrimitive.boolean)
                val s3 = rpc("""{"id":"5","op":"profile_status","profile":"ops-m1"}""")
                assertFalse(s3["ok"]!!.jsonPrimitive.boolean, "recreation marker must unload stale engine")

                // Reload cleanly, then corrupt profile.json -> must fail closed and unload engine.
                writeProfile("ops-m1", key2.privKey!!.toHexKey(), listOf(bobHex))
                assertTrue(rpc("""{"id":"6","op":"reload_profile","profile":"ops-m1"}""")["ok"]!!.jsonPrimitive.boolean)

                writeProfile("ops-m1", key2.privKey!!.toHexKey(), listOf(bobHex), brokenJson = true)
                val r4 = rpc("""{"id":"7","op":"reload_profile","profile":"ops-m1"}""")
                assertFalse(r4["ok"]!!.jsonPrimitive.boolean)
                val s4 = rpc("""{"id":"8","op":"profile_status","profile":"ops-m1"}""")
                assertFalse(s4["ok"]!!.jsonPrimitive.boolean, "invalid config reload must fail closed and stop old engine")
            }
        } finally {
            server.stop()
            scope.cancel()
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M5 outgoing NIP-17 DKG rumors carry NIP-40 expiration and expired or malformed incoming protocol rumors are rejected`() = runBlocking {
        val tempDirA = Files.createTempDirectory("giza-bridge-m5-a-")
        val tempDirB = Files.createTempDirectory("giza-bridge-m5-b-")
        try {
            val transportA = RecordingTransport()
            val transportB = RecordingTransport()
            val keyA = KeyPair()
            val keyB = KeyPair()
            val pubA = keyA.pubKey.toHexKey()
            val pubB = keyB.pubKey.toHexKey()
            val relay = "wss://relay.twentyone.ist"

            val engineA = BridgeProfileEngine(
                BridgeProfileConfig("a", keyA.privKey!!.toHexKey(), listOf(relay), setOf(pubB), emptySet(), stateDir = tempDirA),
                transportA,
                onInboundMessage = { true },
            )
            val engineB = BridgeProfileEngine(
                BridgeProfileConfig("b", keyB.privKey!!.toHexKey(), listOf(relay), setOf(pubA), emptySet(), stateDir = tempDirB),
                transportB,
                onInboundMessage = { true },
            )

            // 1. Outgoing DKG proposal over NIP-17 must stamp expiration on both inner rumor (before hashing) and outer wrap.
            val before = TimeUtils.now()
            engineA.proposeDkg(
                transportKind = BridgeFrostTransportKind.NIP17,
                chatRoomId = listOf(pubA, pubB).sorted().joinToString(":"),
                threshold = 2,
                participantPubkeys = setOf(pubA, pubB),
            )
            val wrapToB = transportA.published.filterIsInstance<GiftWrapEvent>().first { ev ->
                ev.tags.any { it.size >= 2 && it[0] == "p" && it[1].equals(pubB, ignoreCase = true) }
            }
            val wrapExpiry = wrapToB.tags.firstOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull()
            assertNotNull(wrapExpiry, "Outer NIP-17 GiftWrap must carry NIP-40 expiration tag")
            assertTrue(wrapExpiry >= before + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS + BridgeProfileEngine.WRAP_EXPIRY_SLACK_SECONDS - 5L)

            val seal = Event.fromJsonOrNull(engineB.signer.nip44Decrypt(wrapToB.content, wrapToB.pubKey))!!
            val rumor = Event.fromJsonOrNull(engineB.signer.nip44Decrypt(seal.content, seal.pubKey))!!
            val rumorExpiry = rumor.tags.firstOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull()
            assertNotNull(rumorExpiry, "Inner DKG rumor must carry NIP-40 expiration tag")
            assertTrue(rumorExpiry >= before + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS - 5L)
            assertEquals(
                EventHasher.hashId(rumor.pubKey, rumor.createdAt, rumor.kind, rumor.tags, rumor.content),
                rumor.id,
                "Expiration tag must be stamped before hashing rumor id",
            )

            // 2. Incoming expired DKG rumor must be rejected before creating any DKG session on B.
            suspend fun sendCustomDkgWrap(tags: Array<Array<String>>, createdAt: Long = TimeUtils.now()) {
                val customRumor = RumorAssembler.assembleRumor(
                    pubKey = pubA,
                    ev = EventTemplate(
                        createdAt = createdAt,
                        kind = BridgeFrostProtocol.DKG_PROPOSAL,
                        tags = tags,
                        content = "",
                    ),
                )
                val customSeal: SealEvent = engineA.signer.sign(
                    EventTemplate(TimeUtils.now(), SealEvent.KIND, emptyArray(), engineA.signer.nip44Encrypt(customRumor.toJson(), pubB))
                )
                val customWrap = GiftWrapEvent.create(event = customSeal, recipientPubKey = pubB, createdAt = TimeUtils.now())
                engineB.handleGiftWrap(customWrap)
            }

            val baseTags = arrayOf(
                arrayOf("dkg_session", "a".repeat(64)),
                arrayOf("threshold", "2"),
                arrayOf("p", pubA),
                arrayOf("p", pubB),
            )
            // Expired expiration tag
            sendCustomDkgWrap(baseTags + arrayOf("expiration", (TimeUtils.now() - 10L).toString()))
            // Malformed expiration tag
            sendCustomDkgWrap(baseTags + arrayOf("expiration", "not-a-timestamp"))
            // Stale timestamp without explicit expiration tag
            sendCustomDkgWrap(baseTags, createdAt = TimeUtils.now() - BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS - 60L)

            assertTrue(engineB.frostStore.allDkg().isEmpty(), "Expired, malformed, and stale protocol wraps must never mutate DKG state")
        } finally {
            tempDirA.toFile().deleteRecursively()
            tempDirB.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M6 relay EVENT frames are strictly bound to receiving relay URL, auth pubkey, and subscription filters`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val transport = KtorBridgeNostrTransport(scope)
        try {
            val signerA = NostrSignerInternal(KeyPair())
            val signerB = NostrSignerInternal(KeyPair())
            val receivedB = CompletableDeferred<Event>()
            val allB = CopyOnWriteArrayList<Event>()

            transport.updateSubscription(
                subscriptionId = "giza-profile-b",
                relays = listOf("wss://relay-b.example"),
                filters = listOf(
                    BridgeSubscriptionFilter(
                        kinds = listOf(GiftWrapEvent.KIND),
                        pTags = listOf(signerB.pubKey.lowercase()),
                    )
                ),
                signer = signerB,
            ) { ev ->
                allB += ev
                receivedB.complete(ev)
            }

            val matchingWrap = signerA.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GiftWrapEvent.KIND,
                    tags = arrayOf(arrayOf("p", signerB.pubKey.lowercase())),
                    content = "ciphertext",
                )
            )
            val wrongKindEvent = signerA.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("p", signerB.pubKey.lowercase())),
                    content = "wrong-kind",
                )
            )
            val wrongPTagWrap = signerA.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GiftWrapEvent.KIND,
                    tags = arrayOf(arrayOf("p", signerA.pubKey.lowercase())),
                    content = "wrong-p",
                )
            )

            // 1. Wrong relay URL (relay A injecting profile B's subId) -> dropped.
            assertFalse(transport.acceptIncomingEventForTest("wss://relay-a.example", signerB.pubKey, "giza-profile-b", matchingWrap))
            // 2. Wrong auth pubkey (profile A's connection injecting profile B's subId) -> dropped.
            assertFalse(transport.acceptIncomingEventForTest("wss://relay-b.example", signerA.pubKey, "giza-profile-b", matchingWrap))
            // 3. Wrong kind for subscription filter -> dropped.
            assertFalse(transport.acceptIncomingEventForTest("wss://relay-b.example", signerB.pubKey, "giza-profile-b", wrongKindEvent))
            // 4. Wrong #p tag for subscription filter -> dropped.
            assertFalse(transport.acceptIncomingEventForTest("wss://relay-b.example", signerB.pubKey, "giza-profile-b", wrongPTagWrap))
            assertTrue(allB.isEmpty())

            // 5. Bound relay URL + auth pubkey + matching filter -> accepted and dispatched.
            assertTrue(transport.acceptIncomingEventForTest("wss://relay-b.example", signerB.pubKey, "giza-profile-b", matchingWrap))
            val got = withTimeout(5_000L) { receivedB.await() }
            assertEquals(matchingWrap.id, got.id)
        } finally {
            transport.close()
            scope.cancel()
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun `H4 malformed structured replies never fall through to text or mention and text approvals settle atomically`() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-h4-text-")
        try {
            val transport = RecordingTransport()
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val otherPub = KeyPair().pubKey.toHexKey()
            val relay = "wss://relay.twentyone.ist"
            val group = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Approvals Room", description = ""),
            )
            val roomId = group.roomId().lowercase()
            val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val agentKey = KeyPair()
            val engine = BridgeProfileEngine(
                BridgeProfileConfig(
                    name = "ops",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf(relay),
                    allowedUsersHex = setOf(kemalHex),
                    allowedGroupsHex = setOf(roomId),
                    requireMention = true,
                    stateDir = tempDir.resolve("state"),
                ),
                transport = transport,
                onInboundMessage = { delivered += it; true },
            )
            val agentPub = engine.pubkeyHex
            engine.start()
            val kpEvent = transport.published.filterIsInstance<KeyPackageEvent>().last()
            val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
            val addRes = group.addMember(kpBytes)
            assertNotNull(engine.handleGiftWrap(buildWelcomeWrap(kemal, agentPub, addRes.welcomeBytes!!, kpEvent.id, relay)))

            val sentPrompt = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve command?",
                approval = BridgeApprovalPrompt(
                    requestId = "req-text-1",
                    command = "ls -la",
                    reason = "inspect",
                    choices = listOf("once", "deny"),
                ),
            )
            val promptId = sentPrompt.rumorId

            suspend fun sendFromHuman(tags: Array<Array<String>>, text: String) {
                val rumor = RumorAssembler.assembleRumor(
                    pubKey = kemalHex,
                    ev = EventTemplate(TimeUtils.now(), ChatEvent.KIND, tags, text),
                )
                val ev = NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            group.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload()),
                            group.exporterSecret(),
                        ),
                        nostrGroupId = group.routingId(),
                    )
                )
                engine.handleGroupEvent(ev)
            }

            // 1. Malformed structured reply (multiple p tags) with @ops and `/approve` text MUST be dropped,
            // never falling through to mention or text approval delivery.
            sendFromHuman(
                tags = arrayOf(
                    arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, "req-text-1", "always"),
                    arrayOf("p", agentPub),
                    arrayOf("p", otherPub),
                    arrayOf("e", promptId, "", "reply"),
                ),
                text = "@ops /approve req-text-1 always",
            )
            // 2. Multiple distinct e/reply tags MUST be rejected consistently by both bridge and UI parsers.
            sendFromHuman(
                tags = arrayOf(
                    arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, "req-text-1", "once"),
                    arrayOf("p", agentPub),
                    arrayOf("e", promptId, "", "reply"),
                    arrayOf("e", "9".repeat(64), "", "reply"),
                ),
                text = "@ops /approve req-text-1 once",
            )
            // 3. Text approval requesting an unoffered choice ("always") MUST be dropped even when mentioning @ops.
            sendFromHuman(
                tags = arrayOf(arrayOf("e", promptId, "", "reply")),
                text = "/approve req-text-1 always",
            )
            // 3b. Text approval addressed to a different agent (`p = otherPub`) MUST be dropped.
            sendFromHuman(
                tags = arrayOf(
                    arrayOf("p", otherPub),
                    arrayOf("e", promptId, "", "reply"),
                ),
                text = "/approve req-text-1 once",
            )
            // 3c. Untargeted text approval (no `p` tag and no `e/reply`) MUST be dropped.
            sendFromHuman(
                tags = emptyArray(),
                text = "/approve req-text-1 once",
            )
            // 3d. Text approval with malformed or multiple distinct `e/reply` tags (even with `p = agentPub`)
            // MUST be rejected instead of falling back to matching by requestId alone.
            sendFromHuman(
                tags = arrayOf(
                    arrayOf("p", agentPub),
                    arrayOf("e", "not-valid-hex", "", "reply"),
                ),
                text = "/approve req-text-1 once",
            )
            sendFromHuman(
                tags = arrayOf(
                    arrayOf("p", agentPub),
                    arrayOf("e", promptId, "", "reply"),
                    arrayOf("e", "8".repeat(64), "", "reply"),
                ),
                text = "/approve req-text-1 once",
            )
            assertTrue(delivered.isEmpty(), "Malformed, untargeted, cross-agent, and unoffered text approvals must be dropped")
            assertFalse(engine.stateStore.approvalPrompts().single { it.promptEventId == promptId }.settled)

            // 4. Valid text approval settles atomically once and attaches verified BridgeApprovalReply + commandHash.
            sendFromHuman(
                tags = arrayOf(arrayOf("e", promptId, "", "reply")),
                text = "/approve req-text-1 once",
            )
            assertEquals(1, delivered.size)
            val settledReply = assertNotNull(delivered.single().approvalReply)
            assertEquals("req-text-1", settledReply.requestId)
            assertEquals("once", settledReply.choice)
            assertEquals(promptId, settledReply.promptEventId)
            assertEquals(BridgeProfileEngine.sha256Hex("ls -la"), settledReply.commandHash)
            assertTrue(engine.stateStore.approvalPrompts().single { it.promptEventId == promptId }.settled)

            // 5. Second text approval replay for the already-settled prompt MUST be dropped.
            sendFromHuman(
                tags = arrayOf(arrayOf("e", promptId, "", "reply")),
                text = "/approve req-text-1 once",
            )
            assertEquals(1, delivered.size, "Already-settled text approval must not be replayed")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M1 stopped engine refuses DKG and FROST mutations and profile a teardown never removes a-groups subscriptions`() = runBlocking {
        val tempDirA = Files.createTempDirectory("giza-bridge-sub-a-")
        val tempDirAGroups = Files.createTempDirectory("giza-bridge-sub-agroups-")
        try {
            val transport = RecordingTransport()
            val keyA = KeyPair()
            val keyAGroups = KeyPair()
            val ownerPub = KeyPair().pubKey.toHexKey()
            val relay = "wss://relay.twentyone.ist"

            val engineA = BridgeProfileEngine(
                BridgeProfileConfig("a", keyA.privKey!!.toHexKey(), listOf(relay), setOf(ownerPub), emptySet(), stateDir = tempDirA),
                transport,
                onInboundMessage = { true },
            )
            val engineAGroups = BridgeProfileEngine(
                BridgeProfileConfig("a-groups", keyAGroups.privKey!!.toHexKey(), listOf(relay), setOf(ownerPub), emptySet(), stateDir = tempDirAGroups),
                transport,
                onInboundMessage = { true },
            )

            engineA.prepareStart()
            engineAGroups.prepareStart()
            assertTrue(engineA.giftWrapSubscriptionId != engineAGroups.giftWrapSubscriptionId)
            assertTrue(engineA.groupsSubscriptionId != engineAGroups.giftWrapSubscriptionId)

            // Stopping profile `a` must NOT touch profile `a-groups`'s subscriptions.
            engineA.stop()
            assertTrue(engineA.giftWrapSubscriptionId in transport.removedSubscriptions)
            assertTrue(engineA.groupsSubscriptionId in transport.removedSubscriptions)
            assertFalse(engineAGroups.giftWrapSubscriptionId in transport.removedSubscriptions)
            assertFalse(engineAGroups.groupsSubscriptionId in transport.removedSubscriptions)

            // Stopped engine `a` must reject every DKG / FROST / KeyPackage mutation without publishing.
            val beforePublishes = transport.published.size
            assertFailsWith<IllegalStateException> {
                engineA.proposeDkg(
                    transportKind = BridgeFrostTransportKind.NIP17,
                    chatRoomId = "r".repeat(64),
                    threshold = 2,
                    participantPubkeys = setOf(engineA.pubkeyHex, engineAGroups.pubkeyHex),
                )
            }
            assertFailsWith<IllegalStateException> { engineA.approveDkg("d".repeat(64)) }
            assertFailsWith<IllegalStateException> { engineA.approveFrostSigning("f".repeat(64)) }
            assertFailsWith<IllegalStateException> { engineA.declineFrostSigning("f".repeat(64), "no") }
            assertFailsWith<IllegalStateException> { engineA.ensureActiveKeyPackage(forceRotate = true) }
            assertEquals(beforePublishes, transport.published.size, "Stopped engine must publish nothing")
        } finally {
            tempDirA.toFile().deleteRecursively()
            tempDirAGroups.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M5 stashed pre-proposal DKG rumors that expire before delayed proposal arrives are dropped on replay`() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-m5-stash-")
        try {
            var nowSec = 1_800_000_000L
            val peerA = KeyPair()
            val peerB = KeyPair()
            val pubA = peerA.pubKey.toHexKey()
            val pubB = peerB.pubKey.toHexKey()
            val sessionId = "b".repeat(64)
            val roomId = listOf(pubA, pubB).sorted().joinToString(":")

            val store = BridgeFrostStore(tempDir)
            val frostEngine = BridgeFrostEngine(
                profileName = "b",
                pubkeyHex = pubB,
                privateKeyBytes = peerB.privKey!!,
                allowedUsersHex = setOf(pubA),
                store = store,
                sendRumor = { _, _, _, _, _, _ -> },
                nowEpochSecProvider = { nowSec },
            )

            // 1. Stash a fresh HOST_KEY rumor from peerA before the proposal arrives (expires at now + 60s).
            val hostKeyExpiry = nowSec + 60L
            val hostKeyRumor = RumorAssembler.assembleRumor(
                pubKey = pubA,
                ev = EventTemplate(
                    createdAt = nowSec,
                    kind = BridgeFrostProtocol.DKG_HOST_KEY,
                    tags = BridgeFrostProtocol.assembleDkgTags(sessionId = sessionId, recipients = listOf(pubA, pubB)) +
                        arrayOf("expiration", hostKeyExpiry.toString()),
                    content = BridgeFrostProtocol.deriveHostPublicKey(peerA.privKey!!).value.toByteArray().toHexKey(),
                ),
            )
            frostEngine.handleDkgRumor(BridgeFrostTransportKind.NIP17, roomId, hostKeyRumor)

            // 2. Advance clock past the stashed HOST_KEY's expiration, then deliver a fresh DKG_PROPOSAL.
            nowSec = hostKeyExpiry + 10L
            val proposalRumor = RumorAssembler.assembleRumor(
                pubKey = pubA,
                ev = EventTemplate(
                    createdAt = nowSec,
                    kind = BridgeFrostProtocol.DKG_PROPOSAL,
                    tags = BridgeFrostProtocol.assembleDkgTags(
                        sessionId = sessionId,
                        threshold = 2,
                        recipients = listOf(pubA, pubB),
                    ) + arrayOf("expiration", (nowSec + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS).toString()),
                    content = "",
                ),
            )
            frostEngine.handleDkgRumor(BridgeFrostTransportKind.NIP17, roomId, proposalRumor)

            val session = assertNotNull(store.getDkg(sessionId))
            assertTrue(
                pubA !in session.hostKeys,
                "Expired stashed HOST_KEY must be dropped on replay rather than mutating the session",
            )

            // 3. Per-item clock sampling during backlog replay: item 1 is fresh when checked, then
            // clock advances past item 2's expiry before item 2 is replayed -> item 1 kept, item 2 dropped.
            val peerC = KeyPair()
            val pubC = peerC.pubKey.toHexKey()
            val sessionId2 = "c".repeat(64)
            val roomId2 = listOf(pubA, pubB, pubC).sorted().joinToString(":")
            val store2 = BridgeFrostStore(Files.createTempDirectory("giza-bridge-m5-peritem-"))
            var dynamicNow = 1_800_010_000L
            var replayTicks = 0
            val frostEngine2 = BridgeFrostEngine(
                profileName = "b2",
                pubkeyHex = pubB,
                privateKeyBytes = peerB.privKey!!,
                allowedUsersHex = setOf(pubA, pubC),
                store = store2,
                sendRumor = { _, _, _, _, _, _ -> },
                nowEpochSecProvider = {
                    if (replayTicks > 0) {
                        val t = dynamicNow
                        dynamicNow += 20L
                        t
                    } else {
                        dynamicNow
                    }
                },
            )
            val hkA = RumorAssembler.assembleRumor(
                pubKey = pubA,
                ev = EventTemplate(
                    createdAt = dynamicNow,
                    kind = BridgeFrostProtocol.DKG_HOST_KEY,
                    tags = BridgeFrostProtocol.assembleDkgTags(sessionId = sessionId2, recipients = listOf(pubA, pubB, pubC)) +
                        arrayOf("expiration", (dynamicNow + 100L).toString()),
                    content = BridgeFrostProtocol.deriveHostPublicKey(peerA.privKey!!).value.toByteArray().toHexKey(),
                ),
            )
            val hkC = RumorAssembler.assembleRumor(
                pubKey = pubC,
                ev = EventTemplate(
                    createdAt = dynamicNow,
                    kind = BridgeFrostProtocol.DKG_HOST_KEY,
                    tags = BridgeFrostProtocol.assembleDkgTags(sessionId = sessionId2, recipients = listOf(pubA, pubB, pubC)) +
                        arrayOf("expiration", (dynamicNow + 10L).toString()),
                    content = BridgeFrostProtocol.deriveHostPublicKey(peerC.privKey!!).value.toByteArray().toHexKey(),
                ),
            )
            frostEngine2.handleDkgRumor(BridgeFrostTransportKind.NIP17, roomId2, hkA)
            frostEngine2.handleDkgRumor(BridgeFrostTransportKind.NIP17, roomId2, hkC)

            // Enable per-call clock advance right before delivering the proposal:
            // entry check sees t0 (+0), item 1 (hkA, exp t0+100) sees t0+20 -> fresh,
            // item 2 (hkC, exp t0+10) sees t0+40 -> expired and dropped!
            replayTicks = 1
            val proposal2 = RumorAssembler.assembleRumor(
                pubKey = pubA,
                ev = EventTemplate(
                    createdAt = dynamicNow,
                    kind = BridgeFrostProtocol.DKG_PROPOSAL,
                    tags = BridgeFrostProtocol.assembleDkgTags(sessionId = sessionId2, threshold = 2, recipients = listOf(pubA, pubB, pubC)) +
                        arrayOf("expiration", (dynamicNow + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS).toString()),
                    content = "",
                ),
            )
            frostEngine2.handleDkgRumor(BridgeFrostTransportKind.NIP17, roomId2, proposal2)
            val session2 = assertNotNull(store2.getDkg(sessionId2))
            assertTrue(pubA in session2.hostKeys, "Fresh stashed item 1 must be replayed")
            assertFalse(pubC in session2.hostKeys, "Item 2 that expired mid-backlog must be dropped on per-item check")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun `M1 stop cancels and joins slow in-flight publishes and durable delivery outbox recovers settled approvals across reload`() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-durable-stop-")
        try {
            val stateDir = tempDir.resolve("state")
            val agentKey = KeyPair()
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val relay = "wss://relay.twentyone.ist"
            val slowPublishEntered = CompletableDeferred<Unit>()
            val slowPublishCompletedAfterStop = java.util.concurrent.atomic.AtomicBoolean(false)

            val slowTransport = object : BridgeNostrTransport {
                val base = RecordingTransport()
                var delayNextOutcome = false
                override fun connectedRelayCount(): Int = 1
                override suspend fun ensureRelays(relays: Collection<String>) = Unit
                override suspend fun publish(event: Event, relays: Collection<String>, signer: NostrSigner?): Int =
                    base.publish(event, relays, signer)
                override suspend fun publishWithOutcome(
                    event: Event,
                    relays: Collection<String>,
                    signer: NostrSigner?,
                ): BridgePublishOutcome {
                    if (delayNextOutcome) {
                        slowPublishEntered.complete(Unit)
                        kotlinx.coroutines.delay(30_000L)
                        slowPublishCompletedAfterStop.set(true)
                    }
                    return BridgePublishOutcome(acceptedCount = 1)
                }
                override suspend fun updateSubscription(
                    subscriptionId: String,
                    relays: Collection<String>,
                    filters: List<BridgeSubscriptionFilter>,
                    signer: NostrSigner?,
                    onReconnect: (suspend () -> Unit)?,
                    onEvent: suspend (Event) -> Unit,
                ) = Unit
                override suspend fun removeSubscription(subscriptionId: String) = Unit
                override suspend fun close() = Unit
            }

            val group = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Durable Room", description = ""),
            )
            val roomId = group.roomId().lowercase()
            val cfg = BridgeProfileConfig(
                name = "durable-ops",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = setOf(roomId),
                requireMention = true,
                stateDir = stateDir,
            )

            var failSink = true
            val engine1 = BridgeProfileEngine(
                config = cfg,
                transport = slowTransport,
                onInboundMessage = {
                    if (failSink) throw IllegalStateException("transient sink failure during reload")
                    true
                },
            )
            engine1.start()
            val kpEvent = slowTransport.base.published.filterIsInstance<KeyPackageEvent>().last()
            val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
            val addRes = group.addMember(kpBytes)
            assertNotNull(engine1.handleGiftWrap(buildWelcomeWrap(kemal, engine1.pubkeyHex, addRes.welcomeBytes!!, kpEvent.id, relay)))

            val receipt = engine1.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve deploy?",
                approval = BridgeApprovalPrompt(
                    requestId = "req-durable-1",
                    command = "deploy.sh",
                    reason = "release",
                    choices = listOf("once", "deny"),
                ),
            )

            // 1. Settled approval whose sink throws (or is interrupted by reload) stays in durable outbox.
            val replyRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = TimeUtils.now(),
                    kind = ChatEvent.KIND,
                    tags = arrayOf(
                        arrayOf("e", receipt.rumorId, "", "reply"),
                        arrayOf("p", engine1.pubkeyHex),
                        arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, "req-durable-1", "once"),
                    ),
                    content = "Approved",
                ),
            )
            val replyGroupEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        group.encrypt(MarmotAppEvent.fromEvent(replyRumor).encodeToPayload()),
                        group.exporterSecret(),
                    ),
                    nostrGroupId = group.routingId(),
                )
            )
            assertFailsWith<IllegalStateException> { engine1.handleGroupEvent(replyGroupEvent) }
            assertTrue(engine1.stateStore.approvalPrompts().single { it.promptEventId == receipt.rumorId }.settled)
            assertEquals(1, engine1.stateStore.pendingInboundDeliveries().size)

            // 2. A slow in-flight publish (30s timeout) MUST be cancelled and joined immediately by stop().
            slowTransport.delayNextOutcome = true
            val slowJob = async(Dispatchers.IO) {
                runCatching { engine1.sendMessageWithReceipt(roomId = roomId, text = "should-be-cancelled") }
            }
            withTimeout(5_000L) { slowPublishEntered.await() }
            withTimeout(2_000L) { engine1.stop() }
            val slowResult = withTimeout(2_000L) { slowJob.await() }
            assertTrue(slowResult.isFailure, "In-flight publish must fail when engine is stopped")
            assertFalse(slowPublishCompletedAfterStop.get(), "Cancelled publish must never complete after stop()")

            // 3. Replacement engine loading the same stateDir delivers the persisted settled approval once.
            val recovered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine2 = BridgeProfileEngine(
                config = cfg,
                transport = RecordingTransport(),
                onInboundMessage = { recovered += it; true },
            )
            engine2.start()
            assertEquals(1, recovered.size, "Replacement engine must deliver persisted settled approval on startup")
            val deliveredApproval = assertNotNull(recovered.single().approvalReply)
            assertEquals("req-durable-1", deliveredApproval.requestId)
            assertEquals("once", deliveredApproval.choice)
            assertEquals(BridgeProfileEngine.sha256Hex("deploy.sh"), deliveredApproval.commandHash)
            assertTrue(engine2.stateStore.pendingInboundDeliveries().isEmpty(), "Delivered approval must be removed from outbox")
            engine2.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `IPC durable inbound outbox retains approvals across zero or closed subscribers, server restart, late subscribe replay, and large backlogs`() = runBlocking {
        val tempRoot = Files.createTempDirectory("giza-bridge-ipc-durable-")
        val relay = "wss://relay.twentyone.ist"
        val json = Json { ignoreUnknownKeys = true }

        var server1: BridgeIpcServer? = null
        var server2: BridgeIpcServer? = null
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
            withTimeout(timeoutMs) {
                while (!predicate()) {
                    delay(20L)
                }
            }
        }

        try {
            // Part A: Explicit tiered outbox retention policy:
            // - Chat backlog beyond MAX_PENDING_CHAT_DELIVERIES (512) bounds disk growth and removes
            //   evicted IDs from processedEventIds, without ever evicting pending settled approvals.
            // - Expired entries older than MAX_PENDING_INBOUND_AGE_SECONDS are pruned.
            val backlogDir = tempRoot.resolve("backlog-state")
            Files.createDirectories(backlogDir)
            val backlogStore = BridgeMlsStateStore(backlogDir)
            val nowSec = TimeUtils.now()
            val expiredEventId = "f".repeat(64)
            backlogStore.recordInboundDelivery(
                eventId = expiredEventId,
                delivery = BridgeInboundMessage(
                    profile = "backlog-profile",
                    roomId = "a".repeat(64),
                    routingId = "b".repeat(64),
                    isDm = false,
                    senderPubkey = "c".repeat(64),
                    eventId = expiredEventId,
                    createdAt = nowSec - BridgeMlsStateStore.MAX_PENDING_INBOUND_AGE_SECONDS - 60L,
                    text = "too-old",
                ),
                nowEpochSec = nowSec,
            )
            assertTrue(backlogStore.pendingInboundDeliveries().isEmpty(), "Expired outbox entry must be pruned")
            assertFalse(backlogStore.hasProcessedEvent(expiredEventId), "Pruned entry must not retain processed mark")

            val approvalEventId = "%064x".format(1)
            backlogStore.recordInboundDelivery(
                eventId = approvalEventId,
                delivery = BridgeInboundMessage(
                    profile = "backlog-profile",
                    roomId = "a".repeat(64),
                    routingId = "b".repeat(64),
                    isDm = false,
                    senderPubkey = "c".repeat(64),
                    eventId = approvalEventId,
                    createdAt = nowSec - 600L,
                    text = "approved-oldest",
                    approvalReply = BridgeApprovalReply(
                        requestId = "req-oldest-0",
                        choice = "once",
                        targetPubkey = "d".repeat(64),
                        promptEventId = "e".repeat(64),
                        commandHash = BridgeProfileEngine.sha256Hex("critical-op"),
                    ),
                ),
                nowEpochSec = nowSec,
            )
            val chatFloodCount = BridgeMlsStateStore.MAX_PENDING_CHAT_DELIVERIES + 40
            for (idx in 1..chatFloodCount) {
                val eventId = "%064x".format(idx + 1)
                backlogStore.recordInboundDelivery(
                    eventId = eventId,
                    delivery = BridgeInboundMessage(
                        profile = "backlog-profile",
                        roomId = "a".repeat(64),
                        routingId = "b".repeat(64),
                        isDm = false,
                        senderPubkey = "c".repeat(64),
                        eventId = eventId,
                        createdAt = nowSec - chatFloodCount + idx,
                        text = "msg-$idx",
                    ),
                    nowEpochSec = nowSec,
                )
            }
            val reloadedStore = BridgeMlsStateStore(backlogDir)
            val reloadedBacklog = reloadedStore.pendingInboundDeliveries()
            assertEquals(
                1 + BridgeMlsStateStore.MAX_PENDING_CHAT_DELIVERIES,
                reloadedBacklog.size,
                "Chat flood must be capped at MAX_PENDING_CHAT_DELIVERIES while preserving pending approvals",
            )
            assertEquals("req-oldest-0", reloadedBacklog.first().approvalReply?.requestId, "Oldest settled approval must survive chat flood in FIFO order")
            assertEquals("msg-$chatFloodCount", reloadedBacklog.last().text)
            assertFalse(
                reloadedStore.hasProcessedEvent("%064x".format(2)),
                "Evicted chat event must not retain processed mark",
            )
            assertTrue(
                Files.isRegularFile(backlogDir.resolve("inbound-delivery-state.json")),
                "Pending inbound deliveries and processed marks must persist together in inbound-delivery-state.json",
            )

            // Part B: Real BridgeIpcServer restart + zero/non-matching/closed subscribers + late subscriber replay.
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val agentPrivHex = agentKey.privKey!!.toHexKey()
            val agentPubHex = agentKey.pubKey.toHexKey().lowercase()

            val group = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "IPC Durable Room", description = ""),
            )
            val roomId = group.roomId().lowercase()
            val profileName = "ipc-durable"
            val profileDir = tempRoot.resolve("profiles").resolve(profileName)
            val stateDir = profileDir.resolve("giza-bridge-state")
            Files.createDirectories(profileDir)
            Files.writeString(profileDir.resolve(".env"), "GIZA_PRIVATE_KEY=$agentPrivHex\n")
            Files.writeString(
                profileDir.resolve("profile.json"),
                """{"name":"$profileName","pubkey":"$agentPubHex","platform":"giza","relays":["$relay"],"allowed_users":["$kemalHex"],"allowed_groups":["$roomId"],"require_mention":true}""",
            )

            val socketPath = tempRoot.resolve("bridge.sock")
            val transport1 = RecordingTransport()
            server1 = BridgeIpcServer(socketPath, tempRoot, transport1, scope1)
            server1.startServer()

            suspend fun buildApprovalReplyGroupEvent(requestId: String, promptEventId: String, choice: String): GroupEvent {
                val replyRumor = RumorAssembler.assembleRumor(
                    pubKey = kemalHex,
                    ev = EventTemplate(
                        createdAt = TimeUtils.now(),
                        kind = ChatEvent.KIND,
                        tags = arrayOf(
                            arrayOf("e", promptEventId, "", "reply"),
                            arrayOf("p", agentPubHex),
                            arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, requestId, choice),
                        ),
                        content = "Approved $requestId",
                    ),
                )
                return NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            group.encrypt(MarmotAppEvent.fromEvent(replyRumor).encodeToPayload()),
                            group.exporterSecret(),
                        ),
                        nostrGroupId = group.routingId(),
                    ),
                )
            }

            val prompt1RumorId: String
            SocketChannel.open(StandardProtocolFamily.UNIX).use { adminSock ->
                adminSock.connect(UnixDomainSocketAddress.of(socketPath))
                val reader = BufferedReader(Channels.newReader(adminSock, StandardCharsets.UTF_8))
                val writer = BufferedWriter(Channels.newWriter(adminSock, StandardCharsets.UTF_8))
                fun rpc(req: String): kotlinx.serialization.json.JsonObject {
                    writer.write(req)
                    writer.newLine()
                    writer.flush()
                    return json.parseToJsonElement(reader.readLine()).jsonObject
                }

                assertTrue(rpc("""{"id":"r1","op":"reload_profile","profile":"$profileName"}""")["ok"]!!.jsonPrimitive.boolean)
                waitUntil {
                    transport1.published.any { it is KeyPackageEvent } &&
                        transport1.subscriptionHandlers.keys.any { it.startsWith("giza:gw:$profileName:") }
                }

                // Join the room through the server's real GiftWrap subscription callback.
                val kpEvent = transport1.published.filterIsInstance<KeyPackageEvent>().last()
                val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
                val addRes = group.addMember(kpBytes)
                val gwHandler = transport1.subscriptionHandlers.entries.first { it.key.startsWith("giza:gw:$profileName:") }.value
                gwHandler(buildWelcomeWrap(kemal, agentPubHex, addRes.welcomeBytes!!, kpEvent.id, relay))

                waitUntil {
                    transport1.subscriptionHandlers.keys.any { it.startsWith("giza:grp:$profileName:") }
                }

                // Issue an approval prompt via real IPC `send`.
                val sendResp = rpc(
                    """{"id":"s1","op":"send","profile":"$profileName","room_id":"$roomId","text":"Approve deploy?","approval":{"request_id":"req-ipc-restart-1","command":"deploy-prod.sh","reason":"release","choices":["once","deny"]}}""",
                )
                assertTrue(sendResp["ok"]!!.jsonPrimitive.boolean)
                prompt1RumorId = sendResp["rumor_id"]!!.jsonPrimitive.content

                // Deliver a valid approval reply with ZERO IPC subscribers connected.
                val grpHandler = transport1.subscriptionHandlers.entries.first { it.key.startsWith("giza:grp:$profileName:") }.value
                grpHandler(buildApprovalReplyGroupEvent("req-ipc-restart-1", prompt1RumorId, "once"))
            }

            // Settled approval MUST remain persisted in the outbox because no subscriber accepted it.
            val persistedAfterZeroSubs = BridgeMlsStateStore(stateDir)
            assertTrue(
                persistedAfterZeroSubs.approvalPrompts().single { it.promptEventId == prompt1RumorId }.settled,
                "Approval prompt must be durably settled",
            )
            assertEquals(
                1,
                persistedAfterZeroSubs.pendingInboundDeliveries().size,
                "Settled approval must not be discarded when zero IPC subscribers are connected",
            )

            // Real server restart: stop server1 completely, then start server2 loading profiles BEFORE startServer().
            server1.stop()
            server1 = null
            scope1.cancel()

            val transport2 = RecordingTransport()
            server2 = BridgeIpcServer(socketPath, tempRoot, transport2, scope2)
            server2.loadExistingProfiles()
            server2.startServer()

            // Wait until server2's background engine.start() has finished startup publish + outbox flush attempt.
            waitUntil {
                transport2.subscriptionHandlers.keys.any { it.startsWith("giza:grp:$profileName:") } &&
                    transport2.published.isNotEmpty()
            }
            // Give the post-publish flushPendingInboundDeliveries() a moment to complete with 0 subscribers.
            delay(100L)
            assertEquals(
                1,
                BridgeMlsStateStore(stateDir).pendingInboundDeliveries().size,
                "Server restart before any subscriber connects must retain pending approval in outbox",
            )

            // A subscriber for a different profile must NOT consume or clear ipc-durable's outbox.
            SocketChannel.open(StandardProtocolFamily.UNIX).use { otherSub ->
                otherSub.connect(UnixDomainSocketAddress.of(socketPath))
                val otherReader = BufferedReader(Channels.newReader(otherSub, StandardCharsets.UTF_8))
                val otherWriter = BufferedWriter(Channels.newWriter(otherSub, StandardCharsets.UTF_8))
                otherWriter.write("""{"id":"sub-other","op":"subscribe","profile":"other-profile"}""")
                otherWriter.newLine()
                otherWriter.flush()
                val otherAck = json.parseToJsonElement(withTimeout(3_000L) { otherReader.readLine() }).jsonObject
                assertTrue(otherAck["ok"]!!.jsonPrimitive.boolean)
                delay(100L)
                assertEquals(1, BridgeMlsStateStore(stateDir).pendingInboundDeliveries().size)
            }

            // Connect a late matching subscriber: subscribe ack must arrive first, followed by the replayed approval.
            SocketChannel.open(StandardProtocolFamily.UNIX).use { lateSub ->
                lateSub.connect(UnixDomainSocketAddress.of(socketPath))
                val subReader = BufferedReader(Channels.newReader(lateSub, StandardCharsets.UTF_8))
                val subWriter = BufferedWriter(Channels.newWriter(lateSub, StandardCharsets.UTF_8))
                subWriter.write("""{"id":"sub-late","op":"subscribe","profile":"$profileName"}""")
                subWriter.newLine()
                subWriter.flush()

                val ackLine = withTimeout(3_000L) { subReader.readLine() }
                val ackJson = json.parseToJsonElement(ackLine).jsonObject
                assertEquals("sub-late", ackJson["id"]!!.jsonPrimitive.content)
                assertTrue(ackJson["ok"]!!.jsonPrimitive.boolean)
                assertEquals(profileName, ackJson["subscribed"]!!.jsonPrimitive.content)

                val replayedLine = withTimeout(3_000L) { subReader.readLine() }
                val replayed = json.decodeFromString<BridgeInboundMessage>(replayedLine)
                assertEquals(profileName, replayed.profile)
                val approval = assertNotNull(replayed.approvalReply, "Replayed message must carry verified approval_reply")
                assertEquals("req-ipc-restart-1", approval.requestId)
                assertEquals("once", approval.choice)
                assertEquals(prompt1RumorId, approval.promptEventId)
                assertEquals(BridgeProfileEngine.sha256Hex("deploy-prod.sh"), approval.commandHash)
            }

            waitUntil { BridgeMlsStateStore(stateDir).pendingInboundDeliveries().isEmpty() }

            // After the subscriber closes, a new settled approval must be retained until a wildcard subscriber connects.
            val prompt2RumorId: String
            SocketChannel.open(StandardProtocolFamily.UNIX).use { adminSock2 ->
                adminSock2.connect(UnixDomainSocketAddress.of(socketPath))
                val reader = BufferedReader(Channels.newReader(adminSock2, StandardCharsets.UTF_8))
                val writer = BufferedWriter(Channels.newWriter(adminSock2, StandardCharsets.UTF_8))
                writer.write(
                    """{"id":"s2","op":"send","profile":"$profileName","room_id":"$roomId","text":"Approve second?","approval":{"request_id":"req-ipc-restart-2","command":"rotate-keys.sh","reason":"ops","choices":["once","deny"]}}""",
                )
                writer.newLine()
                writer.flush()
                val sendResp2 = json.parseToJsonElement(withTimeout(3_000L) { reader.readLine() }).jsonObject
                assertTrue(sendResp2["ok"]!!.jsonPrimitive.boolean)
                prompt2RumorId = sendResp2["rumor_id"]!!.jsonPrimitive.content
            }

            val grpHandler2 = transport2.subscriptionHandlers.entries.first { it.key.startsWith("giza:grp:$profileName:") }.value
            grpHandler2(buildApprovalReplyGroupEvent("req-ipc-restart-2", prompt2RumorId, "deny"))
            assertEquals(
                1,
                BridgeMlsStateStore(stateDir).pendingInboundDeliveries().size,
                "Settled approval after previous subscriber disconnected must stay retained",
            )

            SocketChannel.open(StandardProtocolFamily.UNIX).use { wildcardSub ->
                wildcardSub.connect(UnixDomainSocketAddress.of(socketPath))
                val subReader = BufferedReader(Channels.newReader(wildcardSub, StandardCharsets.UTF_8))
                val subWriter = BufferedWriter(Channels.newWriter(wildcardSub, StandardCharsets.UTF_8))
                subWriter.write("""{"id":"sub-wild","op":"subscribe"}""")
                subWriter.newLine()
                subWriter.flush()

                val ackJson = json.parseToJsonElement(withTimeout(3_000L) { subReader.readLine() }).jsonObject
                assertEquals("*", ackJson["subscribed"]!!.jsonPrimitive.content)

                val replayed2 = json.decodeFromString<BridgeInboundMessage>(withTimeout(3_000L) { subReader.readLine() })
                val approval2 = assertNotNull(replayed2.approvalReply)
                assertEquals("req-ipc-restart-2", approval2.requestId)
                assertEquals("deny", approval2.choice)
                assertEquals(prompt2RumorId, approval2.promptEventId)
            }

            waitUntil { BridgeMlsStateStore(stateDir).pendingInboundDeliveries().isEmpty() }
        } finally {
            server1?.stop()
            server2?.stop()
            scope1.cancel()
            scope2.cancel()
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `non-draining AF_UNIX subscriber times out without wedging inbound path, retains undelivered entries, and does not delay healthy subscribers`() = runBlocking {
        val tempRoot = Files.createTempDirectory("giza-bridge-stalled-sub-")
        val relay = "wss://relay.twentyone.ist"
        val json = Json { ignoreUnknownKeys = true }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val socketPath = tempRoot.resolve("bridge.sock")
        val transport = RecordingTransport()
        val server = BridgeIpcServer(
            socketPath = socketPath,
            profilesRoot = tempRoot,
            transport = transport,
            scope = scope,
            subscriberAckTimeoutMs = 600L,
        )

        suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
            withTimeout(timeoutMs) {
                while (!predicate()) {
                    delay(20L)
                }
            }
        }

        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val agentPrivHex = agentKey.privKey!!.toHexKey()
            val agentPubHex = agentKey.pubKey.toHexKey().lowercase()

            val group = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Stall Room", description = ""),
            )
            val roomId = group.roomId().lowercase()
            val profileName = "stalled-ops"
            val profileDir = tempRoot.resolve("profiles").resolve(profileName)
            val stateDir = profileDir.resolve("giza-bridge-state")
            Files.createDirectories(profileDir)
            Files.writeString(profileDir.resolve(".env"), "GIZA_PRIVATE_KEY=$agentPrivHex\n")
            Files.writeString(
                profileDir.resolve("profile.json"),
                """{"name":"$profileName","pubkey":"$agentPubHex","platform":"giza","relays":["$relay"],"allowed_users":["$kemalHex"],"allowed_groups":["$roomId"],"require_mention":false}""",
            )

            server.startServer()

            // Load profile and join MLS group.
            val prompt1RumorId: String
            SocketChannel.open(StandardProtocolFamily.UNIX).use { adminSock ->
                adminSock.connect(UnixDomainSocketAddress.of(socketPath))
                val reader = BufferedReader(Channels.newReader(adminSock, StandardCharsets.UTF_8))
                val writer = BufferedWriter(Channels.newWriter(adminSock, StandardCharsets.UTF_8))
                fun rpc(req: String): kotlinx.serialization.json.JsonObject {
                    writer.write(req)
                    writer.newLine()
                    writer.flush()
                    return json.parseToJsonElement(reader.readLine()).jsonObject
                }

                assertTrue(rpc("""{"id":"r1","op":"reload_profile","profile":"$profileName"}""")["ok"]!!.jsonPrimitive.boolean)
                waitUntil {
                    transport.published.any { it is KeyPackageEvent } &&
                        transport.subscriptionHandlers.keys.any { it.startsWith("giza:gw:$profileName:") }
                }

                val kpEvent = transport.published.filterIsInstance<KeyPackageEvent>().last()
                val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
                val addRes = group.addMember(kpBytes)
                val gwHandler = transport.subscriptionHandlers.entries.first { it.key.startsWith("giza:gw:$profileName:") }.value
                gwHandler(buildWelcomeWrap(kemal, agentPubHex, addRes.welcomeBytes!!, kpEvent.id, relay))

                waitUntil { transport.subscriptionHandlers.keys.any { it.startsWith("giza:grp:$profileName:") } }

                val sendResp = rpc(
                    """{"id":"s1","op":"send","profile":"$profileName","room_id":"$roomId","text":"Approve while stalled?","approval":{"request_id":"req-stalled-1","command":"migrate.sh","reason":"ops","choices":["once","deny"]}}""",
                )
                assertTrue(sendResp["ok"]!!.jsonPrimitive.boolean)
                prompt1RumorId = sendResp["rumor_id"]!!.jsonPrimitive.content
            }

            val grpHandler = transport.subscriptionHandlers.entries.first { it.key.startsWith("giza:grp:$profileName:") }.value

            suspend fun buildChatGroupEvent(text: String): GroupEvent {
                val rumor = RumorAssembler.assembleRumor(
                    pubKey = kemalHex,
                    ev = EventTemplate(
                        createdAt = TimeUtils.now(),
                        kind = ChatEvent.KIND,
                        tags = emptyArray(),
                        content = text,
                    ),
                )
                return NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            group.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload()),
                            group.exporterSecret(),
                        ),
                        nostrGroupId = group.routingId(),
                    ),
                )
            }

            suspend fun buildApprovalGroupEvent(requestId: String, promptEventId: String, choice: String): GroupEvent {
                val rumor = RumorAssembler.assembleRumor(
                    pubKey = kemalHex,
                    ev = EventTemplate(
                        createdAt = TimeUtils.now(),
                        kind = ChatEvent.KIND,
                        tags = arrayOf(
                            arrayOf("e", promptEventId, "", "reply"),
                            arrayOf("p", agentPubHex),
                            arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, requestId, choice),
                        ),
                        content = "Approved $requestId",
                    ),
                )
                return NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            group.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload()),
                            group.exporterSecret(),
                        ),
                        nostrGroupId = group.routingId(),
                    ),
                )
            }

            // 1. Connect a real AF_UNIX subscriber, read its subscribe ack, then STOP reading (simulating
            //    Hermes adapter paused inside an agent turn). Send 8 KiB messages until kernel SO_SNDBUF fills.
            SocketChannel.open(StandardProtocolFamily.UNIX).use { stalledSock ->
                stalledSock.connect(UnixDomainSocketAddress.of(socketPath))
                val stalledReader = BufferedReader(Channels.newReader(stalledSock, StandardCharsets.UTF_8))
                val stalledWriter = BufferedWriter(Channels.newWriter(stalledSock, StandardCharsets.UTF_8))
                stalledWriter.write("""{"id":"sub-stall","op":"subscribe","profile":"$profileName"}""")
                stalledWriter.newLine()
                stalledWriter.flush()
                assertTrue(json.parseToJsonElement(withTimeout(3_000L) { stalledReader.readLine() }).jsonObject["ok"]!!.jsonPrimitive.boolean)

                // Do NOT read any further lines from stalledSock!
                val pad = "x".repeat(8 * 1024)
                withTimeout(8_000L) {
                    for (i in 1..64) {
                        grpHandler(buildChatGroupEvent("stall-burst-$i:$pad"))
                        if (BridgeMlsStateStore(stateDir).pendingInboundDeliveries().isNotEmpty()) {
                            break
                        }
                    }
                }

                // After the stalled sink timed out and was evicted, the inbound path MUST remain
                // responsive and retain a subsequent settled approval in the durable outbox.
                withTimeout(2_000L) {
                    grpHandler(buildApprovalGroupEvent("req-stalled-1", prompt1RumorId, "once"))
                }
                val retained = BridgeMlsStateStore(stateDir).pendingInboundDeliveries()
                assertTrue(retained.isNotEmpty(), "Timed-out delivery must remain persisted in inbound outbox")
                assertTrue(
                    retained.any { it.approvalReply?.requestId == "req-stalled-1" },
                    "Settled approval arriving after stalled subscriber timeout must be retained in outbox",
                )
            }

            // Reconnecting a fresh healthy subscriber replays every retained message including the approval.
            SocketChannel.open(StandardProtocolFamily.UNIX).use { recoverySock ->
                recoverySock.connect(UnixDomainSocketAddress.of(socketPath))
                val reader = BufferedReader(Channels.newReader(recoverySock, StandardCharsets.UTF_8))
                val writer = BufferedWriter(Channels.newWriter(recoverySock, StandardCharsets.UTF_8))
                writer.write("""{"id":"sub-rec","op":"subscribe","profile":"$profileName"}""")
                writer.newLine()
                writer.flush()
                assertTrue(json.parseToJsonElement(withTimeout(3_000L) { reader.readLine() }).jsonObject["ok"]!!.jsonPrimitive.boolean)

                val replayed = mutableListOf<BridgeInboundMessage>()
                withTimeout(5_000L) {
                    while (replayed.none { it.approvalReply?.requestId == "req-stalled-1" }) {
                        replayed += json.decodeFromString<BridgeInboundMessage>(reader.readLine())
                    }
                }
                val approval = replayed.single { it.approvalReply?.requestId == "req-stalled-1" }.approvalReply!!
                assertEquals("once", approval.choice)
                assertEquals(prompt1RumorId, approval.promptEventId)
            }
            waitUntil { BridgeMlsStateStore(stateDir).pendingInboundDeliveries().isEmpty() }

            // 2. A stalled subscriber MUST NOT delay delivery/acceptance to a concurrent healthy subscriber.
            val prompt2RumorId: String
            SocketChannel.open(StandardProtocolFamily.UNIX).use { adminSock2 ->
                adminSock2.connect(UnixDomainSocketAddress.of(socketPath))
                val reader = BufferedReader(Channels.newReader(adminSock2, StandardCharsets.UTF_8))
                val writer = BufferedWriter(Channels.newWriter(adminSock2, StandardCharsets.UTF_8))
                writer.write(
                    """{"id":"s2","op":"send","profile":"$profileName","room_id":"$roomId","text":"Approve concurrent?","approval":{"request_id":"req-stalled-2","command":"sync.sh","reason":"ops","choices":["once","deny"]}}""",
                )
                writer.newLine()
                writer.flush()
                val resp = json.parseToJsonElement(withTimeout(3_000L) { reader.readLine() }).jsonObject
                assertTrue(resp["ok"]!!.jsonPrimitive.boolean)
                prompt2RumorId = resp["rumor_id"]!!.jsonPrimitive.content
            }

            SocketChannel.open(StandardProtocolFamily.UNIX).use { stalledSock2 ->
                stalledSock2.connect(UnixDomainSocketAddress.of(socketPath))
                val stalledReader = BufferedReader(Channels.newReader(stalledSock2, StandardCharsets.UTF_8))
                val stalledWriter = BufferedWriter(Channels.newWriter(stalledSock2, StandardCharsets.UTF_8))
                stalledWriter.write("""{"id":"sub-stall-2","op":"subscribe","profile":"$profileName"}""")
                stalledWriter.newLine()
                stalledWriter.flush()
                assertTrue(json.parseToJsonElement(withTimeout(3_000L) { stalledReader.readLine() }).jsonObject["ok"]!!.jsonPrimitive.boolean)

                // Saturate stalledSock2's kernel AF_UNIX buffer before connecting healthySock.
                val fillerLine = """{"type":"message","profile":"$profileName","pad":"${"y".repeat(8 * 1024)}"}"""
                repeat(48) { server.broadcastRawLine(profileName, fillerLine) }

                SocketChannel.open(StandardProtocolFamily.UNIX).use { healthySock ->
                    healthySock.connect(UnixDomainSocketAddress.of(socketPath))
                    val healthyReader = BufferedReader(Channels.newReader(healthySock, StandardCharsets.UTF_8))
                    val healthyWriter = BufferedWriter(Channels.newWriter(healthySock, StandardCharsets.UTF_8))
                    healthyWriter.write("""{"id":"sub-healthy","op":"subscribe","profile":"$profileName"}""")
                    healthyWriter.newLine()
                    healthyWriter.flush()
                    assertTrue(json.parseToJsonElement(withTimeout(3_000L) { healthyReader.readLine() }).jsonObject["ok"]!!.jsonPrimitive.boolean)

                    val startNs = System.nanoTime()
                    grpHandler(buildApprovalGroupEvent("req-stalled-2", prompt2RumorId, "once"))
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    assertTrue(
                        elapsedMs < 450L,
                        "Healthy subscriber acceptance must not wait behind stalled subscriber's 600ms timeout (elapsed=${elapsedMs}ms)",
                    )

                    val delivered = json.decodeFromString<BridgeInboundMessage>(withTimeout(2_000L) { healthyReader.readLine() })
                    assertEquals("req-stalled-2", delivered.approvalReply?.requestId)
                }
            }
            waitUntil { BridgeMlsStateStore(stateDir).pendingInboundDeliveries().isEmpty() }
        } finally {
            server.stop()
            scope.cancel()
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `crash-atomic delivery state prevents split eviction and bounded approval ingress prevents approval loss`() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-atomic-delivery-")
        val relay = "wss://relay.twentyone.ist"
        try {
            // 1. Pre-rename crash during chat eviction MUST NOT split pending deliveries from processedEventIds.
            val crashDir = tempDir.resolve("crash-eviction")
            Files.createDirectories(crashDir)
            val store = BridgeMlsStateStore(crashDir)
            val nowSec = TimeUtils.now()

            // Fill chat tier exactly to cap (512 entries).
            val oldestChatId = "%064x".format(1)
            for (idx in 1..BridgeMlsStateStore.MAX_PENDING_CHAT_DELIVERIES) {
                val id = "%064x".format(idx)
                store.recordInboundDelivery(
                    eventId = id,
                    delivery = BridgeInboundMessage(
                        profile = "atomic-ops",
                        roomId = "a".repeat(64),
                        routingId = "b".repeat(64),
                        isDm = false,
                        senderPubkey = "c".repeat(64),
                        eventId = id,
                        createdAt = nowSec - 600L + idx,
                        text = "chat-$idx",
                    ),
                    nowEpochSec = nowSec,
                )
            }
            assertEquals(BridgeMlsStateStore.MAX_PENDING_CHAT_DELIVERIES, store.pendingInboundDeliveries().size)
            assertTrue(store.hasProcessedEvent(oldestChatId))

            // Inject a crash right after temp-file fsync (before ATOMIC_MOVE) on the 513th insert that triggers eviction.
            val overflowChatId = "%064x".format(BridgeMlsStateStore.MAX_PENDING_CHAT_DELIVERIES + 1)
            store.onDeliveryStateFileSynced = { throw java.io.IOException("simulated power loss before rename") }
            assertFailsWith<java.io.IOException> {
                store.recordInboundDelivery(
                    eventId = overflowChatId,
                    delivery = BridgeInboundMessage(
                        profile = "atomic-ops",
                        roomId = "a".repeat(64),
                        routingId = "b".repeat(64),
                        isDm = false,
                        senderPubkey = "c".repeat(64),
                        eventId = overflowChatId,
                        createdAt = nowSec,
                        text = "chat-overflow",
                    ),
                    nowEpochSec = nowSec,
                )
            }

            // Restart from disk: oldestChatId MUST STILL be present in BOTH outbox and processedEventIds
            // (never evicted from outbox while remaining marked processed), and overflowChatId MUST NOT be marked processed.
            val afterCrash = BridgeMlsStateStore(crashDir)
            assertEquals(BridgeMlsStateStore.MAX_PENDING_CHAT_DELIVERIES, afterCrash.pendingInboundDeliveries().size)
            assertTrue(afterCrash.pendingInboundDeliveries().any { it.eventId == oldestChatId })
            assertTrue(afterCrash.hasProcessedEvent(oldestChatId))
            assertFalse(afterCrash.hasProcessedEvent(overflowChatId))

            // Retrying cleanly commits eviction + processed-mark removal atomically in one rename.
            afterCrash.recordInboundDelivery(
                eventId = overflowChatId,
                delivery = BridgeInboundMessage(
                    profile = "atomic-ops",
                    roomId = "a".repeat(64),
                    routingId = "b".repeat(64),
                    isDm = false,
                    senderPubkey = "c".repeat(64),
                    eventId = overflowChatId,
                    createdAt = nowSec,
                    text = "chat-overflow",
                ),
                nowEpochSec = nowSec,
            )
            val afterCommit = BridgeMlsStateStore(crashDir)
            assertEquals(BridgeMlsStateStore.MAX_PENDING_CHAT_DELIVERIES, afterCommit.pendingInboundDeliveries().size)
            assertFalse(afterCommit.pendingInboundDeliveries().any { it.eventId == oldestChatId })
            assertFalse(afterCommit.hasProcessedEvent(oldestChatId), "Evicted chat ID must be atomically cleared from processedEventIds")
            assertTrue(afterCommit.hasProcessedEvent(overflowChatId))

            // 2. Bounded approval ingress + non-evicting settled approvals + atomic settlement crash safety.
            val engineDir = tempDir.resolve("bounded-approvals")
            Files.createDirectories(engineDir)
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val transport = RecordingTransport()
            val group = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Approval Cap Room", description = ""),
            )
            val roomId = group.roomId().lowercase()
            val cfg = BridgeProfileConfig(
                name = "approval-cap",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = setOf(roomId),
                requireMention = false,
                stateDir = engineDir,
            )

            var acceptDeliveries = false
            val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine = BridgeProfileEngine(
                config = cfg,
                transport = transport,
                onInboundMessage = { msg ->
                    if (!acceptDeliveries) {
                        false
                    } else {
                        delivered += msg
                        true
                    }
                },
                maxPendingApprovalDeliveries = 2,
            )
            engine.start()
            val kpEvent = transport.published.filterIsInstance<KeyPackageEvent>().last()
            val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
            val addRes = group.addMember(kpBytes)
            assertNotNull(engine.handleGiftWrap(buildWelcomeWrap(kemal, engine.pubkeyHex, addRes.welcomeBytes!!, kpEvent.id, relay)))

            suspend fun buildApprovalReplyEvent(requestId: String, promptEventId: String, choice: String): GroupEvent {
                val rumor = RumorAssembler.assembleRumor(
                    pubKey = kemalHex,
                    ev = EventTemplate(
                        createdAt = TimeUtils.now(),
                        kind = ChatEvent.KIND,
                        tags = arrayOf(
                            arrayOf("e", promptEventId, "", "reply"),
                            arrayOf("p", engine.pubkeyHex),
                            arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, requestId, choice),
                        ),
                        content = "Approved $requestId",
                    ),
                )
                return NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            group.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload()),
                            group.exporterSecret(),
                        ),
                        nostrGroupId = group.routingId(),
                    ),
                )
            }

            // Issue 2 prompts (reaches maxPendingApprovalDeliveries = 2).
            val p1 = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve 1?",
                approval = BridgeApprovalPrompt("req-cap-1", "cmd-1", "ops", listOf("once", "deny")),
            )
            val p2 = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve 2?",
                approval = BridgeApprovalPrompt("req-cap-2", "cmd-2", "ops", listOf("once", "deny")),
            )

            // 3rd prompt MUST be rejected at ingress while 2 prompts/deliveries are pending.
            assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(
                    roomId = roomId,
                    text = "Approve 3?",
                    approval = BridgeApprovalPrompt("req-cap-3", "cmd-3", "ops", listOf("once", "deny")),
                )
            }

            // Simulated crash during trySettleAndRecordApprovalDelivery before ATOMIC_MOVE:
            // prompt MUST stay unsettled and outbox MUST remain unchanged.
            engine.stateStore.onDeliveryStateFileSynced = { throw java.io.IOException("simulated crash during settlement") }
            assertFailsWith<java.io.IOException> {
                engine.handleGroupEvent(buildApprovalReplyEvent("req-cap-1", p1.rumorId, "once"))
            }
            engine.stateStore.onDeliveryStateFileSynced = null
            assertFalse(
                BridgeMlsStateStore(engineDir).approvalPrompts().single { it.promptEventId == p1.rumorId }.settled,
                "Failed atomic settlement must leave prompt unsettled",
            )
            assertTrue(BridgeMlsStateStore(engineDir).pendingInboundDeliveries().isEmpty())

            // Cleanly settle both prompts with no subscriber connected (acceptDeliveries = false).
            engine.handleGroupEvent(buildApprovalReplyEvent("req-cap-1", p1.rumorId, "once"))
            engine.handleGroupEvent(buildApprovalReplyEvent("req-cap-2", p2.rumorId, "deny"))
            assertEquals(2, engine.stateStore.pendingApprovalDeliveryCount())

            // Even after 600 chat messages and >7 days of simulated age, settled approvals are NEVER evicted.
            val futureNow = TimeUtils.now() + BridgeMlsStateStore.MAX_PENDING_INBOUND_AGE_SECONDS + 3600L
            for (i in 1..600) {
                val cid = "%064x".format(10_000 + i)
                engine.stateStore.recordInboundDelivery(
                    eventId = cid,
                    delivery = BridgeInboundMessage(
                        profile = cfg.name,
                        roomId = roomId,
                        routingId = group.routingId(),
                        isDm = false,
                        senderPubkey = kemalHex,
                        eventId = cid,
                        createdAt = futureNow - 600 + i,
                        text = "flood-$i",
                    ),
                    nowEpochSec = futureNow,
                )
            }
            val pendingAfterFlood = BridgeMlsStateStore(engineDir).pendingInboundDeliveries()
            assertEquals(2 + BridgeMlsStateStore.MAX_PENDING_CHAT_DELIVERIES, pendingAfterFlood.size)
            assertEquals(
                listOf("req-cap-1", "req-cap-2"),
                pendingAfterFlood.mapNotNull { it.approvalReply?.requestId },
                "Settled approvals must never be evicted by chat floods or age",
            )

            // 3rd prompt is STILL rejected at ingress while the 2 settled approvals remain undelivered.
            assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(
                    roomId = roomId,
                    text = "Approve 3 still blocked?",
                    approval = BridgeApprovalPrompt("req-cap-3", "cmd-3", "ops", listOf("once", "deny")),
                )
            }

            // Connect subscriber and drain outbox: both approvals are delivered intact, and new prompts succeed.
            acceptDeliveries = true
            engine.flushPendingInboundDeliveries()
            assertEquals(
                listOf("req-cap-1", "req-cap-2"),
                delivered.mapNotNull { it.approvalReply?.requestId },
                "All settled approvals must be delivered upon subscriber drain",
            )
            assertTrue(BridgeMlsStateStore(engineDir).pendingInboundDeliveries().isEmpty())

            val p3 = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve 3 allowed now?",
                approval = BridgeApprovalPrompt("req-cap-3", "cmd-3", "ops", listOf("once", "deny")),
            )
            assertNotNull(p3.rumorId)
            engine.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `unpublished approval prompts roll back on pre-send cancellation and relay rejection while ok-timeout retains prompt for retry`() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-prompt-rollback-")
        val relay = "wss://relay.twentyone.ist"
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val group = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Rollback Room", description = ""),
            )
            val roomId = group.roomId().lowercase()

            var nextOutcome: BridgePublishOutcome = BridgePublishOutcome(acceptedCount = 1)
            val publishedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val baseTransport = RecordingTransport()
            val controllableTransport = object : BridgeNostrTransport by baseTransport {
                override suspend fun publish(event: Event, relays: Collection<String>, signer: NostrSigner?): Int {
                    return if (event is GroupEvent) {
                        publishedCount.incrementAndGet()
                        baseTransport.published += event
                        nextOutcome.acceptedCount
                    } else {
                        baseTransport.publish(event, relays, signer)
                    }
                }

                override suspend fun publishWithOutcome(
                    event: Event,
                    relays: Collection<String>,
                    signer: NostrSigner?,
                ): BridgePublishOutcome {
                    publishedCount.incrementAndGet()
                    baseTransport.published += event
                    return nextOutcome
                }
            }

            val cfg = BridgeProfileConfig(
                name = "rollback-ops",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = setOf(roomId),
                requireMention = false,
                stateDir = tempDir,
            )
            val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine = BridgeProfileEngine(
                config = cfg,
                transport = controllableTransport,
                onInboundMessage = { delivered += it; true },
                maxPendingApprovalDeliveries = 2,
            )
            engine.start()

            val kpEvent = baseTransport.published.filterIsInstance<KeyPackageEvent>().last()
            val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
            val addRes = group.addMember(kpBytes)
            assertNotNull(engine.handleGiftWrap(buildWelcomeWrap(kemal, engine.pubkeyHex, addRes.welcomeBytes!!, kpEvent.id, relay)))

            suspend fun buildApprovalReplyEvent(requestId: String, promptEventId: String, choice: String): GroupEvent {
                val rumor = RumorAssembler.assembleRumor(
                    pubKey = kemalHex,
                    ev = EventTemplate(
                        createdAt = TimeUtils.now(),
                        kind = ChatEvent.KIND,
                        tags = arrayOf(
                            arrayOf("e", promptEventId, "", "reply"),
                            arrayOf("p", engine.pubkeyHex),
                            arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, requestId, choice),
                        ),
                        content = "Approved $requestId",
                    ),
                )
                return NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            group.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload()),
                            group.exporterSecret(),
                        ),
                        nostrGroupId = group.routingId(),
                    ),
                )
            }

            val farFutureExpiry = TimeUtils.now() + 365L * 24L * 3600L

            // 1. Cancellation after saveApprovalPrompt but before publishWithOutcome MUST roll back the prompt
            //    and never invoke publishWithOutcome.
            publishedCount.set(0)
            var sendJob: kotlinx.coroutines.Job? = null
            engine.stateStore.onDeliveryStateFileSynced = {
                sendJob?.cancel()
            }
            sendJob = async(Dispatchers.IO) {
                engine.sendMessageWithReceipt(
                    roomId = roomId,
                    text = "Cancelled before send?",
                    approval = BridgeApprovalPrompt("req-cancel-1", "cmd-cancel", "ops", listOf("once", "deny"), expiresAt = farFutureExpiry),
                )
            }
            assertFailsWith<kotlinx.coroutines.CancellationException> { sendJob.await() }
            engine.stateStore.onDeliveryStateFileSynced = null
            assertEquals(0, publishedCount.get(), "Cancelled send must never invoke transport publish")
            assertEquals(0, engine.stateStore.activeApprovalPromptCount(), "Cancelled prompt must be rolled back in memory")
            assertTrue(
                BridgeMlsStateStore(tempDir).approvalPrompts().isEmpty(),
                "Cancelled prompt must be rolled back durably on disk",
            )

            // 2. Definitive relay rejections beyond cap (5 > cap 2) with far-future expiries MUST roll back
            //    every unpublished prompt so ingress is NEVER wedged once the relay recovers.
            nextOutcome = BridgePublishOutcome(
                acceptedCount = 0,
                timedOutCount = 0,
                failureReasons = listOf("$relay: blocked"),
            )
            for (i in 1..5) {
                assertFailsWith<IllegalStateException> {
                    engine.sendMessageWithReceipt(
                        roomId = roomId,
                        text = "Rejected $i?",
                        approval = BridgeApprovalPrompt("req-rej-$i", "cmd-rej-$i", "ops", listOf("once", "deny"), expiresAt = farFutureExpiry),
                    )
                }
            }
            assertEquals(0, engine.stateStore.activeApprovalPromptCount(), "Rejected prompts must not consume approval capacity")
            assertTrue(BridgeMlsStateStore(tempDir).approvalPrompts().isEmpty(), "Rejected prompts must be removed from disk")
            assertTrue(engine.stateStore.pendingPublishes().isEmpty(), "Definitively rejected messages must not queue for retry")

            // Recovery after relay starts accepting again: prompt persists and settles cleanly.
            nextOutcome = BridgePublishOutcome(acceptedCount = 1)
            val recoveredPrompt = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve after recovery?",
                approval = BridgeApprovalPrompt("req-recovered-1", "cmd-recovered", "ops", listOf("once", "deny"), expiresAt = farFutureExpiry),
            )
            engine.handleGroupEvent(buildApprovalReplyEvent("req-recovered-1", recoveredPrompt.rumorId, "once"))
            assertEquals(1, delivered.size)
            assertEquals("req-recovered-1", delivered.single().approvalReply?.requestId)

            // 3. Ambiguous OK-timeout MUST retain the prompt and queue the event for idempotent retry.
            nextOutcome = BridgePublishOutcome(
                acceptedCount = 0,
                timedOutCount = 1,
                failureReasons = listOf("$relay: ok-timeout"),
            )
            assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(
                    roomId = roomId,
                    text = "Approve after ok-timeout?",
                    approval = BridgeApprovalPrompt("req-timeout-1", "cmd-timeout", "ops", listOf("once", "deny"), expiresAt = farFutureExpiry),
                )
            }
            assertEquals(1, engine.stateStore.pendingPublishes().size, "OK-timeout must queue message for idempotent retry")
            val retainedTimeoutPrompt = BridgeMlsStateStore(tempDir).approvalPrompts()
                .single { it.requestId == "req-timeout-1" }
            assertFalse(retainedTimeoutPrompt.settled, "OK-timeout prompt must remain live on disk for retry")

            // Once relay recovers and pending publish replays, a reply settles the retained prompt cleanly.
            nextOutcome = BridgePublishOutcome(acceptedCount = 1)
            assertEquals(1, engine.flushPendingPublishes())
            assertTrue(engine.stateStore.pendingPublishes().isEmpty())
            engine.handleGroupEvent(buildApprovalReplyEvent("req-timeout-1", retainedTimeoutPrompt.promptEventId, "deny"))
            assertEquals(2, delivered.size)
            assertEquals("req-timeout-1", delivered.last().approvalReply?.requestId)
            assertEquals("deny", delivered.last().approvalReply?.choice)

            engine.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `disconnect after writing EVENT frame classifies as ambiguous, retains approval prompt, and replays same event ID on reconnect`() = runBlocking {
        val prevLoopbackOverride = BridgeRelayUrlPolicy.allowLoopbackCleartextOverride
        BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = true
        val tempDir = Files.createTempDirectory("giza-bridge-disconnect-ambiguous-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val json = Json { ignoreUnknownKeys = true }
        val serverSocket = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val relayUrl = "ws://127.0.0.1:${serverSocket.localPort}"
        val groupEventAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        val disconnectedGroupEventId = CompletableDeferred<String>()
        val replayedGroupEventId = CompletableDeferred<String>()
        val keyPackageEventReceived = CompletableDeferred<KeyPackageEvent>()

        fun readHttpHeaders(input: java.io.InputStream): String {
            val out = java.io.ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b < 0) break
                out.write(b)
                state = when (state) {
                    0 -> if (b == '\r'.code) 1 else 0
                    1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                    2 -> if (b == '\r'.code) 3 else 0
                    3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                    else -> 0
                }
                if (state == 4) break
            }
            return out.toString(StandardCharsets.US_ASCII)
        }

        fun readExact(input: java.io.InputStream, len: Int): ByteArray? {
            val buf = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = input.read(buf, off, len - off)
                if (n < 0) return null
                off += n
            }
            return buf
        }

        fun readWsFrame(input: java.io.InputStream): Pair<Int, ByteArray>? {
            val h = readExact(input, 2) ?: return null
            val opcode = h[0].toInt() and 0x0F
            val masked = (h[1].toInt() and 0x80) != 0
            var length = (h[1].toInt() and 0x7F).toLong()
            if (length == 126L) {
                val ext = readExact(input, 2) ?: return null
                length = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
            } else if (length == 127L) {
                val ext = readExact(input, 8) ?: return null
                length = 0L
                for (b in ext) length = (length shl 8) or (b.toLong() and 0xFFL)
            }
            val mask = if (masked) (readExact(input, 4) ?: return null) else null
            val payload = readExact(input, length.toInt()) ?: return null
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            return opcode to payload
        }

        fun sendWsText(output: java.io.OutputStream, text: String) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            synchronized(output) {
                output.write(0x81)
                when {
                    bytes.size < 126 -> output.write(bytes.size)
                    bytes.size <= 0xFFFF -> {
                        output.write(126)
                        output.write((bytes.size ushr 8) and 0xFF)
                        output.write(bytes.size and 0xFF)
                    }
                    else -> error("test frame too large")
                }
                output.write(bytes)
                output.flush()
            }
        }

        val relayAcceptJob = scope.launch(Dispatchers.IO) {
            while (!serverSocket.isClosed) {
                val sock = runCatching { serverSocket.accept() }.getOrNull() ?: break
                launch(Dispatchers.IO) {
                    sock.use { client ->
                        val input = client.getInputStream()
                        val output = client.getOutputStream()
                        val headers = readHttpHeaders(input)
                        val keyLine = headers.lineSequence()
                            .firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                            ?: return@use
                        val wsKey = keyLine.substringAfter(":").trim()
                        val acceptHash = java.security.MessageDigest.getInstance("SHA-1")
                            .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(StandardCharsets.US_ASCII))
                        val acceptVal = Base64.encode(acceptHash)
                        val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $acceptVal\r\n\r\n"
                        output.write(handshake.toByteArray(StandardCharsets.US_ASCII))
                        output.flush()

                        while (!client.isClosed) {
                            val (opcode, payload) = readWsFrame(input) ?: break
                            when (opcode) {
                                8 -> break
                                9 -> {
                                    // Pong
                                    synchronized(output) {
                                        output.write(0x8A)
                                        output.write(payload.size)
                                        output.write(payload)
                                        output.flush()
                                    }
                                }
                                1 -> {
                                    val text = payload.toString(StandardCharsets.UTF_8)
                                    val arr = runCatching { json.parseToJsonElement(text).jsonArray }.getOrNull() ?: continue
                                    val frameType = arr.getOrNull(0)?.jsonPrimitive?.content ?: continue
                                    when (frameType) {
                                        "REQ" -> {
                                            val subId = arr.getOrNull(1)?.jsonPrimitive?.content ?: continue
                                            sendWsText(output, """["EOSE","$subId"]""")
                                        }
                                        "EVENT" -> {
                                            val evObj = arr.getOrNull(1)?.jsonObject ?: continue
                                            val evId = evObj["id"]?.jsonPrimitive?.content ?: continue
                                            val evKind = evObj["kind"]?.jsonPrimitive?.content?.toIntOrNull() ?: continue
                                            if (evKind == KeyPackageEvent.KIND) {
                                                Event.fromJsonOrNull(evObj.toString())?.let { ev ->
                                                    if (ev is KeyPackageEvent) keyPackageEventReceived.complete(ev)
                                                }
                                                sendWsText(output, """["OK","$evId",true,""]""")
                                            } else if (evKind == GroupEvent.KIND) {
                                                val attempt = groupEventAttempts.incrementAndGet()
                                                if (attempt == 1) {
                                                    // Drop connection AFTER receiving the EVENT frame and BEFORE sending OK.
                                                    disconnectedGroupEventId.complete(evId)
                                                    break
                                                } else {
                                                    replayedGroupEventId.complete(evId)
                                                    sendWsText(output, """["OK","$evId",true,""]""")
                                                }
                                            } else {
                                                sendWsText(output, """["OK","$evId",true,""]""")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val transport = KtorBridgeNostrTransport(scope)
        val kemal = NostrSignerInternal(KeyPair())
        val kemalHex = kemal.pubKey.lowercase()
        val agentKey = KeyPair()
        val group = CurrentProfileGroupFactory.createGroup(
            signer = kemal,
            nostrGroupId = RandomInstance.bytes(32),
            relays = listOf(relayUrl),
            profile = GroupProfileV1(name = "Disconnect Room", description = ""),
        )
        val roomId = group.roomId().lowercase()
        val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
        val engine = BridgeProfileEngine(
            config = BridgeProfileConfig(
                name = "disconnect-ops",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relayUrl),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = setOf(roomId),
                requireMention = false,
                stateDir = tempDir,
            ),
            transport = transport,
            onInboundMessage = { delivered += it; true },
        )

        try {
            engine.start()
            val kpEvent = withTimeout(5_000L) { keyPackageEventReceived.await() }
            val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
            val addRes = group.addMember(kpBytes)
            assertNotNull(engine.handleGiftWrap(buildWelcomeWrap(kemal, engine.pubkeyHex, addRes.welcomeBytes!!, kpEvent.id, relayUrl)))

            // First publish hits the real loopback relay: server receives the EVENT frame, then drops socket without OK.
            val err = assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(
                    roomId = roomId,
                    text = "Approve across disconnect?",
                    approval = BridgeApprovalPrompt(
                        requestId = "req-disconnect-1",
                        command = "deploy-disconnect.sh",
                        reason = "ops",
                        choices = listOf("once", "deny"),
                    ),
                )
            }
            assertTrue(
                err.message.orEmpty().contains("disconnected", ignoreCase = true) &&
                    err.message.orEmpty().contains("queued for idempotent retry", ignoreCase = true),
                "Expected ambiguous disconnect retry error, got: ${err.message}",
            )
            val firstId = withTimeout(3_000L) { disconnectedGroupEventId.await() }

            // Prompt MUST be retained on disk and the exact signed event MUST be queued for same-ID replay.
            assertEquals(1, engine.stateStore.pendingPublishes().size, "Disconnect-after-EVENT must enqueue pendingPublishes")
            assertEquals(firstId, engine.stateStore.pendingPublishes().single().eventId)
            val retainedPrompt = BridgeMlsStateStore(tempDir).approvalPrompts().single { it.requestId == "req-disconnect-1" }
            assertFalse(retainedPrompt.settled, "Prompt must stay live after ambiguous post-write disconnect")

            // Once KtorBridgeNostrTransport reconnects (automatic 1s backoff + onReconnect -> flushPendingPublishes),
            // the exact same signed event ID is replayed and accepted with OK true.
            val replayedId = withTimeout(8_000L) { replayedGroupEventId.await() }
            assertEquals(firstId, replayedId, "Reconnect replay must publish the exact same signed event ID")
            withTimeout(5_000L) {
                while (engine.stateStore.pendingPublishes().isNotEmpty()) {
                    delay(50L)
                }
            }

            // Human approval reply settles the retained prompt cleanly.
            val replyRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = TimeUtils.now(),
                    kind = ChatEvent.KIND,
                    tags = arrayOf(
                        arrayOf("e", retainedPrompt.promptEventId, "", "reply"),
                        arrayOf("p", engine.pubkeyHex),
                        arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, "req-disconnect-1", "once"),
                    ),
                    content = "Approved after reconnect",
                ),
            )
            val replyEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        group.encrypt(MarmotAppEvent.fromEvent(replyRumor).encodeToPayload()),
                        group.exporterSecret(),
                    ),
                    nostrGroupId = group.routingId(),
                ),
            )
            engine.handleGroupEvent(replyEvent)
            assertEquals(1, delivered.size)
            assertEquals("req-disconnect-1", delivered.single().approvalReply?.requestId)
            assertEquals("once", delivered.single().approvalReply?.choice)
            assertEquals(retainedPrompt.promptEventId, delivered.single().approvalReply?.promptEventId)
        } finally {
            engine.stop()
            transport.close()
            relayAcceptJob.cancel()
            runCatching { serverSocket.close() }
            scope.cancel()
            BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = prevLoopbackOverride
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Low-5 - approval prompt expiry is clamped to tombstone retention across send, store, and reload`() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-expiry-clamp-")
        try {
            val transport = RecordingTransport()
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val relay = "wss://relay.twentyone.ist"
            val group = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Clamp Room", description = ""),
            )
            val roomId = group.roomId().lowercase()
            val agentKey = KeyPair()
            val stateDir = tempDir.resolve("state")
            val cfg = BridgeProfileConfig(
                name = "hermes-clamp",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = setOf(roomId),
                requireMention = true,
                stateDir = stateDir,
            )
            val engine = BridgeProfileEngine(cfg, transport, onInboundMessage = { true })
            engine.start()
            val kpEvent = transport.published.filterIsInstance<KeyPackageEvent>().last()
            val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
            val addRes = group.addMember(kpBytes)
            assertNotNull(engine.handleGiftWrap(buildWelcomeWrap(kemal, engine.pubkeyHex, addRes.welcomeBytes!!, kpEvent.id, relay)))

            // 1. Far-future expires_at requested via sendMessageWithReceipt must be clamped to tombstone retention.
            val before = TimeUtils.now()
            val farFutureRequested = before + 365L * 24L * 3600L
            val sent = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve long-lived request?",
                approval = BridgeApprovalPrompt(
                    requestId = "req-clamp-1",
                    command = "echo hi",
                    reason = "test",
                    choices = listOf("once", "deny"),
                    expiresAt = farFutureRequested,
                ),
            )
            val after = TimeUtils.now()
            val maxAllowedExpiry = after + BridgeProfileEngine.MAX_APPROVAL_TTL_SECONDS
            val decrypted = requireNotNull(
                MarmotAppEvent.decodeOrNull(
                    group.decrypt(GroupEventEncryption.decrypt(sent.groupEvent.encryptedContent(), group.exporterSecret())).content.decodeToString(),
                ),
            )
            val wireExpiry = decrypted.tags.firstOrNull {
                it.size >= 2 && it[0] == BridgeProfileEngine.APPROVAL_EXPIRES_TAG_NAME
            }?.get(1)?.toLongOrNull()
            assertNotNull(wireExpiry)
            assertTrue(
                wireExpiry in (before + BridgeProfileEngine.MAX_APPROVAL_TTL_SECONDS)..maxAllowedExpiry,
                "Wire prompt expiry must clamp to MAX_APPROVAL_TTL_SECONDS ($wireExpiry vs max $maxAllowedExpiry)",
            )
            val storedPrompt = engine.stateStore.approvalPrompts().single { it.promptEventId == sent.rumorId.lowercase() }
            assertEquals(wireExpiry, storedPrompt.expiresAt)

            // 2. Direct saveApprovalPrompt also clamps expiresAt <= createdAt + MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS.
            val customCreatedAt = 1_750_000_000L
            val customPromptId = "e1".repeat(32)
            engine.stateStore.saveApprovalPrompt(
                StoredApprovalPrompt(
                    roomId = roomId,
                    agentPubkey = engine.pubkeyHex,
                    requestId = "req-clamp-direct",
                    promptEventId = customPromptId,
                    commandHash = "f1".repeat(32),
                    choices = listOf("once", "deny"),
                    createdAt = customCreatedAt,
                    expiresAt = customCreatedAt + 400L * 24L * 3600L,
                ),
                nowEpochSec = customCreatedAt,
            )
            val savedDirect = engine.stateStore.approvalPrompts().single { it.promptEventId == customPromptId }
            assertEquals(
                customCreatedAt + BridgeMlsStateStore.MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS,
                savedDirect.expiresAt,
            )

            // 3. Settling the clamped prompt produces a tombstone expiry >= storedPrompt.expiresAt (never outlived).
            val settleNow = before + 10L
            val settled = engine.stateStore.trySettleAndRecordApprovalDelivery(
                roomId = roomId,
                agentPubkey = engine.pubkeyHex,
                requestId = "req-clamp-1",
                promptEventId = sent.rumorId,
                choice = "once",
                deciderPubkey = kemalHex,
                replyEventId = "d2".repeat(32),
                nowEpochSec = settleNow,
                replyCreatedAt = settleNow,
            ) { prompt ->
                BridgeInboundMessage(
                    profile = cfg.name,
                    roomId = roomId,
                    routingId = roomId,
                    isDm = false,
                    senderPubkey = kemalHex,
                    eventId = "d2".repeat(32),
                    createdAt = settleNow,
                    text = "once",
                    approvalReply = BridgeApprovalReply(
                        requestId = prompt.requestId,
                        choice = "once",
                        targetPubkey = kemalHex,
                        promptEventId = prompt.promptEventId,
                        commandHash = prompt.commandHash,
                    ),
                )
            }
            assertNotNull(settled)
            val tombstoneExpiry = assertNotNull(
                engine.stateStore.settledApprovalTombstones()[sent.rumorId.lowercase()],
            )
            assertTrue(
                tombstoneExpiry >= storedPrompt.expiresAt,
                "Tombstone expiry ($tombstoneExpiry) must cover clamped prompt expiry (${storedPrompt.expiresAt})",
            )
            engine.stop()

            // 4. Reloading pre-existing unclamped prompt in inbound-delivery-state.json clamps it on init.
            val legacyUnclampedId = "c3".repeat(32)
            val seeded = buildJsonObject {
                put("version", 1)
                put("owner_pubkey", engine.pubkeyHex)
                put(
                    "approvalPrompts",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("room_id", roomId)
                                put("agent_pubkey", engine.pubkeyHex)
                                put("request_id", "req-legacy-unclamped")
                                put("prompt_event_id", legacyUnclampedId)
                                put("command_hash", "a4".repeat(32))
                                put("choices", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("once")) })
                                put("created_at", customCreatedAt)
                                put("expires_at", Long.MAX_VALUE)
                                put("settled", false)
                            },
                        )
                    },
                )
                put("settled_approval_tombstones", buildJsonObject {})
            }
            Files.writeString(stateDir.resolve("inbound-delivery-state.json"), seeded.toString())
            val reloadedStore = BridgeMlsStateStore(stateDir = stateDir, ownerPubkey = engine.pubkeyHex)
            val clampedOnReload = reloadedStore.approvalPrompts().single { it.promptEventId == legacyUnclampedId }
            assertEquals(
                customCreatedAt + BridgeMlsStateStore.MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS,
                clampedOnReload.expiresAt,
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
