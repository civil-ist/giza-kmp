package mobi.giza.bridge

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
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
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.routingId

@OptIn(ExperimentalEncodingApi::class)
class BridgeHistoryAndPrReviewTest {

    private val json = Json { ignoreUnknownKeys = true }

    private class RecordingTransport : BridgeNostrTransport {
        val published = CopyOnWriteArrayList<Event>()
        var nextOutcome: BridgePublishOutcome? = null

        override fun connectedRelayCount(): Int = 2
        override suspend fun ensureRelays(relays: Collection<String>) = Unit

        override suspend fun publish(
            event: Event,
            relays: Collection<String>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
        ): Int {
            published += event
            return relays.size.coerceAtLeast(1)
        }

        override suspend fun publishWithOutcome(
            event: Event,
            relays: Collection<String>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
        ): BridgePublishOutcome {
            val forced = nextOutcome
            if (forced != null) {
                if (forced.acceptedCount > 0) published += event
                return forced
            }
            published += event
            return BridgePublishOutcome(
                acceptedCount = relays.size.coerceAtLeast(1),
                relayResults = relays.map { url ->
                    BridgeRelayPublishResult(
                        relayUrl = url,
                        status = BridgeRelayPublishStatus.ACCEPTED,
                    )
                },
            )
        }

        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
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
        val now = TimeUtils.now()
        val rumor = RumorAssembler.assembleRumor(
            pubKey = inviter.pubKey.lowercase(),
            ev = EventTemplate<Event>(
                createdAt = now,
                kind = WelcomeEvent.KIND,
                tags = arrayOf(
                    arrayOf("e", keyPackageEventId),
                    arrayOf("relays") + relays.toTypedArray(),
                ),
                content = Base64.encode(welcomeBytes),
            ),
        )
        val encryptedRumor = inviter.nip44Encrypt(rumor.toJson(), recipientPubkey)
        val seal: SealEvent = inviter.sign(
            EventTemplate(
                createdAt = now,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = encryptedRumor,
            ),
        )
        val wrapper = NostrSignerInternal(KeyPair())
        val encryptedSeal = wrapper.nip44Encrypt(seal.toJson(), recipientPubkey)
        return wrapper.sign(
            EventTemplate(
                createdAt = now,
                kind = GiftWrapEvent.KIND,
                tags = arrayOf(arrayOf("p", recipientPubkey)),
                content = encryptedSeal,
            ),
        )
    }

    private suspend fun encryptChatMessage(
        group: MlsGroup,
        sender: NostrSignerInternal,
        text: String,
        createdAt: Long = TimeUtils.now(),
        extraTags: List<Array<String>> = emptyList(),
    ): Pair<GroupEvent, HexKey> {
        val rumor = RumorAssembler.assembleRumor(
            pubKey = sender.pubKey.lowercase(),
            ev = EventTemplate<Event>(
                createdAt = createdAt,
                kind = ChatEvent.KIND,
                tags = extraTags.toTypedArray(),
                content = text,
            ),
        )
        val payload = MarmotAppEvent.fromEvent(rumor).encodeToPayload()
        val mlsMessageBytes = group.encrypt(payload)
        val encrypted = GroupEventEncryption.encrypt(mlsMessageBytes, group.exporterSecret())
        val ephemeral = NostrSignerInternal(KeyPair())
        val groupEvent: GroupEvent = ephemeral.sign(
            EventTemplate(
                createdAt = createdAt,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", group.routingId())),
                content = encrypted,
            ),
        )
        return groupEvent to rumor.id
    }

    private fun ipcCall(socketPath: java.nio.file.Path, payload: JsonObject): JsonObject {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
            ch.connect(UnixDomainSocketAddress.of(socketPath))
            val writer = BufferedWriter(Channels.newWriter(ch, StandardCharsets.UTF_8))
            val reader = BufferedReader(Channels.newReader(ch, StandardCharsets.UTF_8))
            writer.write(payload.toString())
            writer.newLine()
            writer.flush()
            val line = reader.readLine()
            assertNotNull(line, "IPC server closed connection before responding")
            assertTrue(
                line.toByteArray(StandardCharsets.UTF_8).size <= 64 * 1024,
                "IPC response line must stay within 64 KiB bound",
            )
            return json.parseToJsonElement(line).jsonObject
        }
    }

    @Test
    fun historyStoreEnforcesRingBufferRoomEvictionPermissionsAndFilters() {
        val dir = Files.createTempDirectory("giza-history-store-test")
        try {
            val store = BridgeMessageHistoryStore(
                stateDir = dir,
                maxRooms = 2,
                maxMessagesPerRoom = 3,
                maxStoredTextChars = 24,
            )
            val roomA = "aa".repeat(32)
            val roomB = "bb".repeat(32)
            val roomC = "cc".repeat(32)
            val sender = "11".repeat(32)
            val rootId = "10".repeat(32)

            assertTrue(
                store.record(
                    BridgeStoredMessage(
                        roomId = roomA,
                        routingId = roomA,
                        isDm = false,
                        eventId = rootId,
                        senderPubkey = sender,
                        createdAt = 100L,
                        text = "Root message",
                    ),
                    activeRoomIds = setOf(roomA, roomC),
                ),
            )
            // Duplicate event_id is ignored cleanly.
            assertFalse(
                store.record(
                    BridgeStoredMessage(
                        roomId = roomA,
                        routingId = roomA,
                        isDm = false,
                        eventId = rootId.uppercase(),
                        senderPubkey = sender,
                        createdAt = 100L,
                        text = "Duplicate",
                    ),
                ),
            )
            store.record(
                BridgeStoredMessage(
                    roomId = roomA,
                    routingId = roomA,
                    isDm = false,
                    eventId = "20".repeat(32),
                    senderPubkey = sender,
                    createdAt = 101L,
                    text = "Notice progress",
                    threadRootEventId = rootId,
                    noticeKind = "progress",
                ),
            )
            store.record(
                BridgeStoredMessage(
                    roomId = roomA,
                    routingId = roomA,
                    isDm = false,
                    eventId = "30".repeat(32),
                    senderPubkey = sender,
                    createdAt = 102L,
                    text = "A very long message body that must be truncated cleanly",
                    threadRootEventId = rootId,
                ),
            )
            store.record(
                BridgeStoredMessage(
                    roomId = roomA,
                    routingId = roomA,
                    isDm = false,
                    eventId = "40".repeat(32),
                    senderPubkey = sender,
                    createdAt = 103L,
                    text = "Fourth message evicts root",
                ),
            )

            // History dir must be 0700 and per-room shard + meta must be 0600 on POSIX filesystems.
            val historyDir = dir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME)
            val roomAShard = historyDir.resolve("$roomA.jsonl")
            assertTrue(Files.isDirectory(historyDir))
            assertTrue(Files.isRegularFile(roomAShard))
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(historyDir))
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(roomAShard))

            // Reload from disk and verify ring-buffer cap (3), truncation, and filters.
            val reloaded = BridgeMessageHistoryStore(
                stateDir = dir,
                maxRooms = 2,
                maxMessagesPerRoom = 3,
                maxStoredTextChars = 24,
            )
            val allA = reloaded.query(roomA, limit = 10)
            assertEquals(3, allA.messages.size)
            assertFalse(allA.truncated)
            assertEquals(listOf("20".repeat(32), "30".repeat(32), "40".repeat(32)), allA.messages.map { it.eventId })
            assertTrue(allA.messages[1].text.length <= 24)
            assertTrue(allA.messages[1].text.endsWith("…"))

            val noNotices = reloaded.query(roomA, threadRootEventId = rootId, includeNotices = false)
            assertEquals(listOf("30".repeat(32)), noNotices.messages.map { it.eventId })

            val limited = reloaded.query(roomA, since = 101L, limit = 2)
            assertTrue(limited.truncated)
            assertEquals(listOf("30".repeat(32), "40".repeat(32)), limited.messages.map { it.eventId })

            // Record inactive roomB and active roomC: maxRooms=2 should evict inactive roomB, keeping active roomA & roomC.
            reloaded.record(
                BridgeStoredMessage(
                    roomId = roomB,
                    routingId = roomB,
                    isDm = false,
                    eventId = "50".repeat(32),
                    senderPubkey = sender,
                    createdAt = 200L,
                    text = "Inactive room",
                ),
                activeRoomIds = setOf(roomA, roomC),
            )
            reloaded.record(
                BridgeStoredMessage(
                    roomId = roomC,
                    routingId = roomC,
                    isDm = false,
                    eventId = "60".repeat(32),
                    senderPubkey = sender,
                    createdAt = 201L,
                    text = "Active room C",
                ),
                activeRoomIds = setOf(roomA, roomC),
            )
            assertEquals(3, reloaded.query(roomA).messages.size)
            assertEquals(0, reloaded.query(roomB).messages.size)
            assertEquals(1, reloaded.query(roomC).messages.size)

            // Corrupt disposable room shard recovers cleanly to empty rather than bricking profile startup.
            Files.writeString(roomAShard, "{not-valid-json\n")
            val recovered = BridgeMessageHistoryStore(stateDir = dir)
            assertEquals(0, recovered.query(roomA).messages.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun ipcListRoomsListMessagesAndByteBudgetWorkEndToEnd() = runBlocking {
        val rootDir = Files.createTempDirectory("giza-ipc-history-test")
        val socketPath = rootDir.resolve("bridge.sock")
        val transport = RecordingTransport()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val admin = NostrSignerInternal(KeyPair())
            val coReviewer = NostrSignerInternal(KeyPair())
            val reviewerKeyPair = KeyPair()
            val reviewerSigner = NostrSignerInternal(reviewerKeyPair)
            val reviewerPrivHex = reviewerKeyPair.privKey!!.toHexKey()

            // Create a 3-member current-profile Marmot group (isDm=false) with a display name and description.
            val group = CurrentProfileGroupFactory.createGroup(
                signer = admin,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("wss://relay.twentyone.ist"),
                profile = GroupProfileV1(
                    name = "Civilist PR Review",
                    description = "Governed PR review room",
                ),
            )
            val coKp = CurrentProfileGroupFactory.createKeyPackage(coReviewer)
            group.addMember(coKp.keyPackage.toTlsBytes())
            val roomId = group.roomId().lowercase()

            // Write profile dir under rootDir/profiles/pr-kimi.
            val profileDir = rootDir.resolve("profiles").resolve("pr-kimi")
            Files.createDirectories(profileDir)
            Files.writeString(
                profileDir.resolve("profile.json"),
                buildJsonObject {
                    put("name", "pr-kimi")
                    put("pubkey", reviewerSigner.pubKey.lowercase())
                    put("platform", "giza")
                    put("relays", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("wss://relay.twentyone.ist")) })
                    put("allowed_users", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(admin.pubKey.lowercase())) })
                    put("allowed_groups", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(roomId)) })
                    put("require_mention", true)
                    put(
                        "pr_review_allowed_repos",
                        buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("civil-ist/giza-kmp")) },
                    )
                }.toString(),
            )
            Files.writeString(profileDir.resolve(".env"), "GIZA_PRIVATE_KEY=$reviewerPrivHex\n")

            // Start engine directly to publish KeyPackage, join the group, and ingest inbound/outbound messages.
            val cfg = BridgeProfileConfig.loadFromProfileDir(profileDir)!!
            val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine = BridgeProfileEngine(
                config = cfg,
                transport = transport,
                onInboundMessage = { msg ->
                    delivered += msg
                    true
                },
            )
            engine.start()
            val kpEvent = transport.published.filterIsInstance<KeyPackageEvent>().lastOrNull()
                ?: error("Expected KeyPackageEvent to be published on start")
            val addResult = group.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val welcomeBytes = addResult.welcomeBytes ?: error("Expected MLS Welcome bytes")
            val wrap = buildGiftWrappedWelcome(
                inviter = admin,
                recipientPubkey = reviewerSigner.pubKey.lowercase(),
                welcomeBytes = welcomeBytes,
                keyPackageEventId = kpEvent.id,
                relays = listOf("wss://relay.twentyone.ist"),
            )
            val joined = engine.handleGiftWrap(wrap)
            assertNotNull(joined)
            assertEquals(roomId, joined.roomId)

            // 1) Unmentioned inbound message: NOT delivered to Hermes (require_mention=true),
            //    but MUST still be recorded in message history for list_messages!
            val baseTs = TimeUtils.now() - 60L
            val (ev1, rumorId1) = encryptChatMessage(
                group = group,
                sender = admin,
                text = "PR #32 ready for review (unmentioned root)",
                createdAt = baseTs,
            )
            engine.handleGroupEvent(ev1)
            assertEquals(0, delivered.size, "Unmentioned room message must not wake mention-gated subscriber")

            // 2) Mentioned inbound notice inside that thread: delivered with noticeKind="progress" AND stored in history.
            val (ev2, rumorId2) = encryptChatMessage(
                group = group,
                sender = admin,
                text = "@pr-kimi working notice",
                createdAt = baseTs + 10L,
                extraTags = listOf(
                    arrayOf("e", rumorId1, "", "root"),
                    arrayOf(BridgeProfileEngine.NOTICE_TAG_NAME, "progress"),
                ),
            )
            engine.handleGroupEvent(ev2)
            assertEquals(1, delivered.size)
            assertEquals("progress", delivered[0].noticeKind)

            // 3) Outbound reply from pr-kimi in that thread: recorded in history once accepted by relay.
            val sent = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = "APPROVE — verified all invariants",
                threadRootEventId = rumorId1,
            )

            // 4) Deferred outbound retry: ok-timeout omits from history until flushPendingPublishes() succeeds.
            transport.nextOutcome = BridgePublishOutcome(
                acceptedCount = 0,
                timedOutCount = 1,
                relayResults = listOf(
                    BridgeRelayPublishResult("wss://relay.twentyone.ist", BridgeRelayPublishStatus.AMBIGUOUS, "ok-timeout"),
                ),
            )
            assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(
                    roomId = roomId,
                    text = "Deferred outbound retry message",
                    threadRootEventId = rumorId1,
                )
            }
            assertEquals(3, engine.listMessages(roomId, threadRootEventId = rumorId1).messages.size)
            transport.nextOutcome = null
            assertEquals(1, engine.flushPendingPublishes())
            val afterRetry = engine.listMessages(roomId, threadRootEventId = rumorId1).messages
            assertEquals(4, afterRetry.size)
            assertEquals("Deferred outbound retry message", afterRetry.last().text)
            engine.stop()

            // Restart IPC server cleanly from persisted state and test list_rooms + list_messages + publish_pr_review.
            val server2 = BridgeIpcServer(
                socketPath = socketPath,
                profilesRoot = rootDir,
                transport = transport,
                scope = scope,
            )
            server2.startServer()
            server2.loadExistingProfiles()
            // Ensure engine finished async start via reload_profile (idempotent).
            val reload2 = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "r2")
                    put("op", "reload_profile")
                    put("profile", "pr-kimi")
                },
            )
            assertTrue(reload2["ok"]!!.jsonPrimitive.boolean)

            val roomsResp = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "lr1")
                    put("op", "list_rooms")
                    put("profile", "pr-kimi")
                },
            )
            assertTrue(roomsResp["ok"]!!.jsonPrimitive.boolean, "list_rooms failed: $roomsResp")
            val roomsArr = roomsResp["rooms"]!!.jsonArray
            assertEquals(1, roomsArr.size)
            val roomObj = roomsArr[0].jsonObject
            assertEquals(roomId, roomObj["room_id"]!!.jsonPrimitive.content)
            assertEquals("Civilist PR Review", roomObj["name"]!!.jsonPrimitive.content)
            assertEquals(3, roomObj["member_count"]!!.jsonPrimitive.int)
            val members = roomObj["members"]!!.jsonArray
            assertTrue(
                members.any {
                    it.jsonObject["pubkey"]!!.jsonPrimitive.content == reviewerSigner.pubKey.lowercase() &&
                        it.jsonObject["name"]!!.jsonPrimitive.content == "pr-kimi"
                },
            )

            // list_messages: full thread including unmentioned root, notice, and self-sent reply.
            val msgsResp = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "lm1")
                    put("op", "list_messages")
                    put("profile", "pr-kimi")
                    put("room_id", roomId)
                    put("thread_root_event_id", rumorId1)
                },
            )
            assertTrue(msgsResp["ok"]!!.jsonPrimitive.boolean, "list_messages failed: $msgsResp")
            assertFalse(msgsResp["truncated"]!!.jsonPrimitive.boolean)
            val msgs = msgsResp["messages"]!!.jsonArray
            assertEquals(4, msgs.size)
            assertEquals(rumorId1, msgs[0].jsonObject["event_id"]!!.jsonPrimitive.content)
            assertEquals(rumorId2, msgs[1].jsonObject["event_id"]!!.jsonPrimitive.content)
            assertEquals("progress", msgs[1].jsonObject["notice_kind"]!!.jsonPrimitive.content)
            assertEquals(sent.rumorId, msgs[2].jsonObject["event_id"]!!.jsonPrimitive.content)
            assertEquals("Deferred outbound retry message", msgs[3].jsonObject["text"]!!.jsonPrimitive.content)

            // include_notices = false filters out the progress notice cleanly.
            val noNoticeResp = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "lm2")
                    put("op", "list_messages")
                    put("profile", "pr-kimi")
                    put("room_id", roomId)
                    put("thread_root_event_id", rumorId1)
                    put("include_notices", false)
                },
            )
            assertTrue(noNoticeResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals(3, noNoticeResp["messages"]!!.jsonArray.size)

            // Unjoined room is rejected fail-closed.
            val badRoomResp = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "lm3")
                    put("op", "list_messages")
                    put("profile", "pr-kimi")
                    put("room_id", "ff".repeat(32))
                },
            )
            assertFalse(badRoomResp["ok"]!!.jsonPrimitive.boolean)

            // Byte-budget packing: send 12 large messages (~6 KiB each) and verify list_messages stays <= 64 KiB and sets truncated=true.
            for (i in 1..12) {
                val sendResp = ipcCall(
                    socketPath,
                    buildJsonObject {
                        put("id", "big-$i")
                        put("op", "send")
                        put("profile", "pr-kimi")
                        put("room_id", roomId)
                        put("text", "MSG-$i-" + "x".repeat(6_000))
                    },
                )
                assertTrue(sendResp["ok"]!!.jsonPrimitive.boolean, "send big-$i failed: $sendResp")
            }
            // Oversized caller id (> 256 bytes) is rejected cleanly.
            val oversizedIdResp = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "x".repeat(BridgeIpcServer.MAX_IPC_ID_BYTES + 1))
                    put("op", "list_rooms")
                    put("profile", "pr-kimi")
                },
            )
            assertFalse(oversizedIdResp["ok"]!!.jsonPrimitive.boolean)

            val packedResp = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "i".repeat(BridgeIpcServer.MAX_IPC_ID_BYTES))
                    put("op", "list_messages")
                    put("profile", "pr-kimi")
                    put("room_id", roomId)
                    put("limit", 50)
                },
            )
            assertTrue(packedResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(packedResp["truncated"]!!.jsonPrimitive.boolean, "Expected byte-budget truncation")
            val packedMsgs = packedResp["messages"]!!.jsonArray
            assertTrue(packedMsgs.size in 1..11, "Expected newest subset packed within byte budget, got ${packedMsgs.size}")
            assertTrue(
                packedMsgs.last().jsonObject["text"]!!.jsonPrimitive.content.startsWith("MSG-12-"),
                "Newest message must be preserved when packing within byte budget",
            )

            // publish_pr_review: allowed repo publishes verifiable BIP-340 kind:31981 event.
            val commitSha = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"
            val panelPubkey = "99".repeat(32)
            val reviewResp = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "pr1")
                    put("op", "publish_pr_review")
                    put("profile", "pr-kimi")
                    put("repo", "civil-ist/giza-kmp")
                    put("pr", 32)
                    put("commit", commitSha)
                    put("verdict", "request_changes")
                    put("panel", panelPubkey)
                    put("summary", "1 P1 blocker in BridgeIpcServer")
                    put(
                        "blocking",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("severity", "P1")
                                    put("location", "BridgeIpcServer.kt:42")
                                    put("issue", "Unbounded payload")
                                    put("fix", "Enforce 56 KiB cap")
                                },
                            )
                        },
                    )
                    put(
                        "non_blocking",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("severity", "P2")
                                    put("location", "BridgeIpcServer.kt:99")
                                    put("note", "Add doc comment")
                                },
                            )
                        },
                    )
                    put(
                        "checks",
                        buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(":giza-agent-bridge:test: pass")) },
                    )
                },
            )
            assertTrue(reviewResp["ok"]!!.jsonPrimitive.boolean, "publish_pr_review failed: $reviewResp")
            assertEquals(31981, reviewResp["kind"]!!.jsonPrimitive.int)
            assertEquals("civil-ist/giza-kmp#32:$commitSha", reviewResp["d_tag"]!!.jsonPrimitive.content)
            assertEquals(1, reviewResp["accepted_relays"]!!.jsonPrimitive.int)
            assertEquals(0, reviewResp["queued_retry_relays"]!!.jsonPrimitive.int)

            val signedEvent = Event.fromJsonOrNull(reviewResp["signed_event_json"]!!.jsonPrimitive.content)
            assertNotNull(signedEvent)
            assertTrue(signedEvent.verify(), "kind:31981 event must carry a valid BIP-340 Schnorr signature")
            assertEquals(reviewerSigner.pubKey.lowercase(), signedEvent.pubKey.lowercase())
            assertEquals("civil-ist/giza-kmp#32:$commitSha", signedEvent.tags.first { it[0] == "d" }[1])
            assertEquals("request_changes", signedEvent.tags.first { it[0] == "verdict" }[1])
            assertEquals(panelPubkey, signedEvent.tags.first { it[0] == "panel" }[1])
            val bodyJson = json.parseToJsonElement(signedEvent.content).jsonObject
            assertEquals("civilist.pr-review.v1", bodyJson["schema"]!!.jsonPrimitive.content)
            assertEquals("pr-kimi", bodyJson["reviewer"]!!.jsonPrimitive.content)
            assertEquals(1, bodyJson["blocking"]!!.jsonArray.size)

            // Disallowed repo is rejected fail-closed!
            val deniedRepoResp = ipcCall(
                socketPath,
                buildJsonObject {
                    put("id", "pr2")
                    put("op", "publish_pr_review")
                    put("profile", "pr-kimi")
                    put("repo", "civil-ist/private-secret-repo")
                    put("pr", 1)
                    put("commit", commitSha)
                    put("verdict", "approve")
                    put("panel", panelPubkey)
                    put("summary", "Should never publish")
                },
            )
            assertFalse(deniedRepoResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(deniedRepoResp["error"]!!.jsonPrimitive.content.contains("pr_review_allowed_repos"))

            server2.stop()
        } finally {
            scope.cancel()
            rootDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun prReviewAttestationEnforcesGuardrailsAndDurableRetryOutbox() = runBlocking {
        val stateDir = Files.createTempDirectory("giza-pr-review-test")
        try {
            val privHex = KeyPair().privKey!!.toHexKey()
            val adminPub = NostrSignerInternal(KeyPair()).pubKey.lowercase()
            val panelPub = "88".repeat(32)
            val commitSha = "0123456789abcdef0123456789abcdef01234567"
            val transport = RecordingTransport()

            // 1) Empty prReviewAllowedRepos fails closed by default.
            val lockedEngine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "coder-kemal",
                    privateKeyHex = privHex,
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(adminPub),
                    allowedGroupsHex = emptySet(),
                    stateDir = stateDir.resolve("locked"),
                    prReviewAllowedRepos = emptySet(),
                ),
                transport = transport,
                onInboundMessage = { true },
            )
            assertFailsWith<IllegalArgumentException> {
                lockedEngine.publishPrReview(
                    BridgePrReviewRequest(
                        repo = "civil-ist/giza-kmp",
                        pr = 32,
                        commit = commitSha,
                        verdict = "approve",
                        panel = panelPub,
                        summary = "LGTM",
                    ),
                )
            }

            // 2) Allowlisted profile enforces verdict/blocking invariants, relay policy, and size limit.
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-glm",
                    privateKeyHex = privHex,
                    relays = listOf("wss://relay.twentyone.ist", "wss://auth.nostr1.com"),
                    allowedUsersHex = setOf(adminPub),
                    allowedGroupsHex = emptySet(),
                    stateDir = stateDir.resolve("reviewer"),
                    prReviewAllowedRepos = setOf("civil-ist/giza-kmp"),
                ),
                transport = transport,
                onInboundMessage = { true },
            )

            // Approve with blocking findings rejected.
            assertFailsWith<IllegalArgumentException> {
                engine.publishPrReview(
                    BridgePrReviewRequest(
                        repo = "civil-ist/giza-kmp",
                        pr = 32,
                        commit = commitSha,
                        verdict = "approve",
                        panel = panelPub,
                        summary = "Contradictory",
                        blocking = listOf(
                            BridgePrReviewBlockingFinding("P1", "Foo.kt:1", "Bug", "Fix"),
                        ),
                    ),
                )
            }

            // Request changes with zero blocking findings rejected.
            assertFailsWith<IllegalArgumentException> {
                engine.publishPrReview(
                    BridgePrReviewRequest(
                        repo = "civil-ist/giza-kmp",
                        pr = 32,
                        commit = commitSha,
                        verdict = "request_changes",
                        panel = panelPub,
                        summary = "Empty blocker list",
                    ),
                )
            }

            // Insecure explicit relay override rejected fail-closed (no silent fallback to config.relays).
            assertFailsWith<IllegalArgumentException> {
                engine.publishPrReview(
                    BridgePrReviewRequest(
                        repo = "civil-ist/giza-kmp",
                        pr = 32,
                        commit = commitSha,
                        verdict = "approve",
                        panel = panelPub,
                        summary = "Bad relay override",
                        relays = listOf("ws://insecure.example.com"),
                    ),
                )
            }

            // Oversized > 16 KiB payload rejected.
            assertFailsWith<IllegalArgumentException> {
                engine.publishPrReview(
                    BridgePrReviewRequest(
                        repo = "civil-ist/giza-kmp",
                        pr = 32,
                        commit = commitSha,
                        verdict = "request_changes",
                        panel = panelPub,
                        summary = "Oversized",
                        blocking = (1..20).map { i ->
                            BridgePrReviewBlockingFinding(
                                severity = "P1",
                                location = "File$i.kt:$i",
                                issue = "I".repeat(500),
                                fix = "F".repeat(500),
                            )
                        },
                    ),
                )
            }

            // 3) Retryable ok-timeout retains kind:31981 event in durable protocol outbox.
            transport.nextOutcome = BridgePublishOutcome(
                acceptedCount = 0,
                timedOutCount = 2,
                relayResults = listOf(
                    BridgeRelayPublishResult("wss://relay.twentyone.ist", BridgeRelayPublishStatus.AMBIGUOUS, "ok-timeout"),
                    BridgeRelayPublishResult("wss://auth.nostr1.com", BridgeRelayPublishStatus.AMBIGUOUS, "ok-timeout"),
                ),
            )
            val err = assertFailsWith<IllegalStateException> {
                engine.publishPrReview(
                    BridgePrReviewRequest(
                        repo = "civil-ist/giza-kmp",
                        pr = 32,
                        commit = commitSha,
                        verdict = "approve",
                        panel = panelPub,
                        summary = "Verified cleanly",
                    ),
                )
            }
            assertTrue(err.message!!.contains("ok-timeout"))
            assertEquals(1, engine.stateStore.pendingProtocolPublishCount())

            // Next reconnect flush drains it once relays recover.
            transport.nextOutcome = null
            val drained = engine.flushPendingPublishes()
            assertEquals(1, drained)
            assertEquals(0, engine.stateStore.pendingProtocolPublishCount())
            assertTrue(transport.published.any { it.kind == BridgePrReviewAttestation.KIND && it.verify() })
            engine.stop()

            // 4) Timeout -> revoke pr_review_allowed_repos -> cold restart -> flush MUST publish zero kind:31981 events.
            val revokeDir = stateDir.resolve("revoke-replay")
            val preRevokeTransport = RecordingTransport().apply {
                nextOutcome = BridgePublishOutcome(
                    acceptedCount = 0,
                    timedOutCount = 1,
                    relayResults = listOf(
                        BridgeRelayPublishResult("wss://relay.twentyone.ist", BridgeRelayPublishStatus.AMBIGUOUS, "ok-timeout"),
                    ),
                )
            }
            val preRevokeEngine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-glm",
                    privateKeyHex = privHex,
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(adminPub),
                    allowedGroupsHex = emptySet(),
                    stateDir = revokeDir,
                    prReviewAllowedRepos = setOf("civil-ist/giza-kmp"),
                ),
                transport = preRevokeTransport,
                onInboundMessage = { true },
            )
            assertFailsWith<IllegalStateException> {
                preRevokeEngine.publishPrReview(
                    BridgePrReviewRequest(
                        repo = "civil-ist/giza-kmp",
                        pr = 32,
                        commit = commitSha,
                        verdict = "approve",
                        panel = panelPub,
                        summary = "Queued before repo revocation",
                    ),
                )
            }
            assertEquals(1, preRevokeEngine.stateStore.pendingProtocolPublishCount())
            preRevokeEngine.stop()

            val postRevokeTransport = RecordingTransport()
            val postRevokeEngine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-glm",
                    privateKeyHex = privHex,
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(adminPub),
                    allowedGroupsHex = emptySet(),
                    stateDir = revokeDir,
                    prReviewAllowedRepos = emptySet(),
                ),
                transport = postRevokeTransport,
                onInboundMessage = { true },
            )
            postRevokeEngine.start()
            val revokedDrained = postRevokeEngine.flushPendingPublishes()
            assertEquals(0, revokedDrained)
            assertEquals(0, postRevokeEngine.stateStore.pendingProtocolPublishCount())
            assertTrue(
                postRevokeTransport.published.none { it.kind == BridgePrReviewAttestation.KIND },
                "Revoked kind:31981 review must never publish on cold-restart replay",
            )
            postRevokeEngine.stop()
        } finally {
            stateDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun outboundHistoryWriteFailureRetainsOutboxAndRecoversAcrossColdRestart() = runBlocking {
        val stateDir = Files.createTempDirectory("giza-history-crash-recovery-test")
        try {
            val admin = NostrSignerInternal(KeyPair())
            val coReviewer = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val agentPrivHex = agentKey.privKey!!.toHexKey()
            val agentPubHex = NostrSignerInternal(agentKey).pubKey.lowercase()

            val group = CurrentProfileGroupFactory.createGroup(
                signer = admin,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("wss://relay.twentyone.ist"),
                profile = GroupProfileV1(name = "Recovery Room", description = ""),
            )
            group.addMember(CurrentProfileGroupFactory.createKeyPackage(coReviewer).keyPackage.toTlsBytes())
            val roomId = group.roomId().lowercase()

            val cfg = BridgeProfileConfig(
                name = "pr-kimi",
                privateKeyHex = agentPrivHex,
                relays = listOf("wss://relay.twentyone.ist"),
                allowedUsersHex = setOf(admin.pubKey.lowercase()),
                allowedGroupsHex = setOf(roomId),
                stateDir = stateDir,
            )

            // 1) Join room and simulate a history-write failure AFTER relay acceptance on the direct path.
            val t1 = RecordingTransport()
            val e1 = BridgeProfileEngine(config = cfg, transport = t1, onInboundMessage = { true })
            e1.start()
            val kpEvent = t1.published.filterIsInstance<KeyPackageEvent>().last()
            val welcomeBytes = group.addMember(kpEvent.decodedKeyPackageTlsBytes()).welcomeBytes!!
            val wrap = buildGiftWrappedWelcome(admin, agentPubHex, welcomeBytes, kpEvent.id, listOf("wss://relay.twentyone.ist"))
            assertNotNull(e1.handleGiftWrap(wrap))

            e1.historyStore.onBeforePersist = { throw IOException("simulated history I/O failure on direct path") }
            assertFailsWith<IOException> {
                e1.sendMessageWithReceipt(roomId = roomId, text = "Must survive direct history failure")
            }
            // Outbox recovery copy must still exist because history persistence failed before outbox deletion.
            assertEquals(1, e1.stateStore.pendingChatPublishCount())
            assertEquals(0, e1.listMessages(roomId).messages.size)
            e1.stop()

            // 2) Cold-restart a brand-new engine: simulate a transient history-write failure on replay too.
            val t2 = RecordingTransport()
            val e2 = BridgeProfileEngine(config = cfg, transport = t2, onInboundMessage = { true })
            e2.historyStore.onBeforePersist = { throw IOException("simulated history I/O failure on replay") }
            e2.start()
            assertEquals(1, e2.stateStore.pendingChatPublishCount())
            assertEquals(0, e2.listMessages(roomId).messages.size)

            // 3) Clear fault and flush again: history is recorded and outbox row is cleaned up.
            e2.historyStore.onBeforePersist = null
            assertEquals(1, e2.flushPendingPublishes())
            assertEquals(0, e2.stateStore.pendingChatPublishCount())
            val recovered = e2.listMessages(roomId).messages
            assertEquals(1, recovered.size)
            assertEquals("Must survive direct history failure", recovered[0].text)
            e2.stop()
        } finally {
            stateDir.toFile().deleteRecursively()
        }
    }
}
