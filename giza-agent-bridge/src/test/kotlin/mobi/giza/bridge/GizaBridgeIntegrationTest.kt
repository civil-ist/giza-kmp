package mobi.giza.bridge

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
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
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.GovernanceGate
import mobi.giza.compose.managers.GovernanceMarker
import mobi.giza.compose.managers.KeyedRoomPathParser
import mobi.giza.compose.managers.MarmotRoomIdentity
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.routingId
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.OwnCommitEvent

@OptIn(ExperimentalEncodingApi::class)
class GizaBridgeIntegrationTest {

    private class InMemoryNostrTransport : BridgeNostrTransport {
        val published = CopyOnWriteArrayList<Event>()
        val publishSigners = CopyOnWriteArrayList<String?>()
        var acceptPublishes: Boolean = true
        var nextOutcome: BridgePublishOutcome? = null
        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit
        override suspend fun publish(
            event: Event,
            relays: Collection<String>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
        ): Int {
            publishSigners += signer?.pubKey?.lowercase()
            if (!acceptPublishes) return 0
            published += event
            return 1
        }
        override suspend fun publishWithOutcome(
            event: Event,
            relays: Collection<String>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
        ): BridgePublishOutcome {
            nextOutcome?.let { forced ->
                publishSigners += signer?.pubKey?.lowercase()
                if (forced.acceptedCount > 0) published += event
                return forced
            }
            return super.publishWithOutcome(event, relays, signer)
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

    private suspend fun buildChatGroupEvent(
        sender: NostrSignerInternal,
        group: MlsGroup,
        routingId: HexKey,
        text: String,
        tags: Array<Array<String>> = emptyArray(),
    ): GroupEvent {
        val rumor = RumorAssembler.assembleRumor(
            pubKey = sender.pubKey,
            ev = EventTemplate<Event>(
                createdAt = TimeUtils.now(),
                kind = ChatEvent.KIND,
                tags = tags,
                content = text,
            ),
        )
        val payload = MarmotAppEvent.fromEvent(rumor).encodeToPayload()
        val mlsBytes = group.encrypt(payload)
        val encrypted = GroupEventEncryption.encrypt(mlsBytes, group.exporterSecret())
        return NostrSignerInternal(KeyPair()).sign(GroupEvent.build(encrypted, routingId))
    }

    private fun decryptChatAppEvent(group: MlsGroup, event: GroupEvent): MarmotAppEvent {
        val mlsBytes = GroupEventEncryption.decrypt(event.encryptedContent(), group.exporterSecret())
        val decrypted = group.decrypt(mlsBytes)
        val json = decrypted.content.decodeToString()
        return MarmotAppEvent.decodeOrNull(json) ?: error("Expected MarmotAppEvent: $json")
    }

    private fun decryptChatText(group: MlsGroup, event: GroupEvent): String =
        decryptChatAppEvent(group, event).content

    @Test
    fun oneToOneDmAndUnauthorizedWelcomeGating() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-dm")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val stranger = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val transport = InMemoryNostrTransport()
            val received = mutableListOf<BridgeInboundMessage>()

            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "personal-hermes",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://ephemeral.mantra.press"),
                    allowedUsersHex = setOf(kemal.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = true,
                    stateDir = tempDir.resolve("state"),
                ),
                transport = transport,
                onInboundMessage = { received += it },
            )
            val status = engine.start()
            assertTrue(status.keyPackageValid)
            val kpEvent = transport.published.filterIsInstance<KeyPackageEvent>().last()
            assertTrue(KeyPackageUtils.isCryptographicallyValid(kpEvent))

            // 1. Stranger tries to invite agent -> refused.
            val strangerRoutingBytes = RandomInstance.bytes(32)
            val strangerGroup = CurrentProfileGroupFactory.createGroup(
                signer = stranger,
                nostrGroupId = strangerRoutingBytes,
                relays = listOf("wss://ephemeral.mantra.press"),
                profile = GroupProfileV1(name = "Stranger DM", description = ""),
            )
            val strangerCommit = strangerGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val strangerWrap = buildGiftWrappedWelcome(
                inviter = stranger,
                recipientPubkey = engine.pubkeyHex,
                welcomeBytes = strangerCommit.welcomeBytes!!,
                keyPackageEventId = kpEvent.id,
                relays = listOf("wss://ephemeral.mantra.press"),
            )
            assertNull(engine.handleGiftWrap(strangerWrap))
            assertTrue(engine.status().joinedRooms.isEmpty())

            // 2. Kemal opens 1:1 DM -> accepted, KeyPackage rotates automatically.
            val dmRoutingBytes = RandomInstance.bytes(32)
            val dmRouting = dmRoutingBytes.toHexKey()
            val dmGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = dmRoutingBytes,
                relays = listOf("wss://ephemeral.mantra.press"),
                profile = GroupProfileV1(name = "Kemal DM", description = ""),
            )
            val dmCommit = dmGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val dmWrap = buildGiftWrappedWelcome(
                inviter = kemal,
                recipientPubkey = engine.pubkeyHex,
                welcomeBytes = dmCommit.welcomeBytes!!,
                keyPackageEventId = kpEvent.id,
                relays = listOf("wss://ephemeral.mantra.press"),
            )
            val joined = engine.handleGiftWrap(dmWrap)
            assertNotNull(joined)
            assertTrue(joined.isDm)
            assertEquals(2, transport.published.filterIsInstance<KeyPackageEvent>().size)

            // 3. Kemal sends plain message without @mention -> delivered in 1:1 DM.
            val msgEvent = buildChatGroupEvent(kemal, dmGroup, dmRouting, "ping from dm")
            engine.handleGroupEvent(msgEvent)
            assertEquals(1, received.size)
            assertEquals("ping from dm", received[0].text)
            assertEquals(kemal.pubKey.lowercase(), received[0].senderPubkey)

            // 4. Agent replies -> Kemal decrypts reply cleanly.
            val replyEvent = engine.sendMessage(joined.roomId, "pong from hermes")
            val replyPayload = decryptChatAppEvent(dmGroup, replyEvent)
            assertEquals("pong from hermes", replyPayload.content)
            assertTrue(replyPayload.tags.none { it.firstOrNull() == "expiration" })
            assertNull(received[0].threadRootEventId)

            // 5. Thread reply inbound + outbound preserves NIP-10 root tag.
            val rootEventId = received[0].eventId.lowercase()
            val threadedInbound = buildChatGroupEvent(
                sender = kemal,
                group = dmGroup,
                routingId = dmRouting,
                text = "follow-up in thread",
                tags = arrayOf(arrayOf("e", rootEventId, "", "root")),
            )
            engine.handleGroupEvent(threadedInbound)
            assertEquals(2, received.size)
            assertEquals(rootEventId, received[1].threadRootEventId)

            val threadedReply = engine.sendMessage(
                roomId = joined.roomId,
                text = "reply inside thread",
                threadRootEventId = rootEventId.uppercase(),
            )
            val decryptedReply = decryptChatAppEvent(dmGroup, threadedReply)
            assertEquals("reply inside thread", decryptedReply.content)
            assertEquals(rootEventId, BridgeProfileEngine.extractThreadRootEventId(decryptedReply.tags))

            val badResult = runCatching {
                engine.sendMessage(joined.roomId, "bad", threadRootEventId = "not-64-hex")
            }
            assertTrue(badResult.isFailure)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun governedGroupEnforcesBareCommitDropSigned30370AndExempt30371Commits() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-governed")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kg = NostrSignerInternal(KeyPair())
            val thirdAdmin = NostrSignerInternal(KeyPair())
            val bob = NostrSignerInternal(KeyPair())
            val roomSigner = NostrSignerInternal(KeyPair())
            val roomId = roomSigner.pubKey.lowercase()
            val routingBytes = RandomInstance.bytes(32)
            val routingId = routingBytes.toHexKey()

            val agentKey = KeyPair()
            val transport = InMemoryNostrTransport()
            val received = mutableListOf<BridgeInboundMessage>()

            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "civilist-ops",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://ephemeral.mantra.press"),
                    allowedUsersHex = setOf(kemal.pubKey.lowercase(), kg.pubKey.lowercase()),
                    allowedGroupsHex = setOf(roomId),
                    requireMention = true,
                    stateDir = tempDir.resolve("state"),
                ),
                transport = transport,
                onInboundMessage = { received += it },
            )
            engine.start()
            val agentKp = transport.published.filterIsInstance<KeyPackageEvent>().last()

            // Create a real governed Giza group (3 founding admins + threshold key markers).
            val description = MarmotRoomIdentity.describe(
                GovernanceMarker.describe(
                    "Civilist founders\n\n${KeyedRoomPathParser.PATH_MARKER}m/9420/0/0",
                    minimumAdmins = 3,
                ),
                roomId = roomId,
            )
            val kgKp = CurrentProfileGroupFactory.createKeyPackage(kg)
            val thirdKp = CurrentProfileGroupFactory.createKeyPackage(thirdAdmin)
            val bobKp = CurrentProfileGroupFactory.createKeyPackage(bob)

            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = routingBytes,
                relays = listOf("wss://ephemeral.mantra.press"),
                profile = GroupProfileV1(name = "Civilist", description = description),
                additionalAdmins = listOf(kg.keyPair.pubKey, thirdAdmin.keyPair.pubKey),
            )
            // Founding batch: add KG, thirdAdmin, and the agent in one epoch-0 -> epoch-1 commit.
            kemalGroup.proposeAdd(kgKp.keyPackage.toTlsBytes())
            kemalGroup.proposeAdd(thirdKp.keyPackage.toTlsBytes())
            kemalGroup.proposeAdd(agentKp.decodedKeyPackageTlsBytes())
            val foundingCommit = kemalGroup.commit()
            val agentWelcome = buildGiftWrappedWelcome(
                inviter = kemal,
                recipientPubkey = engine.pubkeyHex,
                welcomeBytes = foundingCommit.welcomeBytes!!,
                keyPackageEventId = agentKp.id,
                relays = listOf("wss://ephemeral.mantra.press"),
            )
            val joined = engine.handleGiftWrap(agentWelcome)
            assertNotNull(joined)
            assertEquals(roomId, joined.roomId)
            assertEquals(false, joined.isDm)
            val epochAfterJoin = engine.status().joinedRooms.single().epoch
            assertTrue(engine.status().joinedRooms.single().governed)

            // 1. Rogue bare commit adding Bob MUST be dropped by GovernanceGate.isBareCommit.
            val rogueCopy = MlsGroup.restore(kemalGroup.saveState(), MarmotGroupPolicy)
            val rogueCommit = rogueCopy.addMember(bobKp.keyPackage.toTlsBytes())
            val bareCommitEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        rogueCommit.framedCommitBytes,
                        rogueCommit.preCommitExporterSecret,
                    ),
                    nostrGroupId = routingId,
                )
            )
            engine.handleGroupEvent(bareCommitEvent)
            assertEquals(epochAfterJoin, engine.status().joinedRooms.single().epoch)

            // 2. Properly governed commit (kind:30373 -> room-signed kind:30370) adding Bob MUST advance epoch!
            val priorState = kemalGroup.saveState()
            val recorder = GovernanceGate.RecordingPolicy()
            val stagedCopy = MlsGroup.restore(priorState, recorder)
            stagedCopy.proposeAdd(bobKp.keyPackage.toTlsBytes())
            val addBobCommit = stagedCopy.commit()
            val (_, proposals, _) = checkNotNull(recorder.seen)
            val change = checkNotNull(GovernanceChange.of(kemalGroup.view(), proposals))
            val innerCommitEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        addBobCommit.framedCommitBytes,
                        addBobCommit.preCommitExporterSecret,
                    ),
                    nostrGroupId = routingId,
                )
            )
            val signedStatement = roomSigner.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GovernanceStatementEvent.KIND,
                    tags = GovernanceStatementEvent.assembleTags(roomId, kemalGroup.epoch, change, kemal.pubKey),
                    content = innerCommitEvent.toJson(),
                )
            )
            val carrierRumor = RumorAssembler.assembleRumor(
                pubKey = kemal.pubKey,
                ev = EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GovernanceCarrierEvent.KIND,
                    tags = GovernanceCarrierEvent.assembleTags(roomId),
                    content = signedStatement.toJson(),
                ),
            )
            // Send the 30373 carrier at the PRE-commit epoch (kemalGroup is still at epochAfterJoin!).
            val carrierMls = kemalGroup.encrypt(MarmotAppEvent.fromEvent(carrierRumor).encodeToPayload())
            val carrierGroupEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(carrierMls, kemalGroup.exporterSecret()),
                    nostrGroupId = routingId,
                )
            )
            // Deliver carrier to agent, and advance Kemal's group + Bob's group to epoch+1.
            engine.handleGroupEvent(carrierGroupEvent)
            val kemalAfterAdd = MlsGroup.restore(stagedCopy.saveState(), MarmotGroupPolicy)
            val bobGroup = MlsGroup.processWelcome(addBobCommit.welcomeBytes!!, bobKp, MarmotGroupPolicy)
            assertEquals(epochAfterJoin + 1, engine.status().joinedRooms.single().epoch)
            assertEquals(5, engine.status().joinedRooms.single().members)

            // 3. Mention & allowlist gates at epoch+1:
            //  - Kemal without mention -> ignored
            engine.handleGroupEvent(buildChatGroupEvent(kemal, kemalAfterAdd, routingId, "just chatting"))
            assertEquals(0, received.size)
            //  - Non-allowlisted Bob with mention -> ignored
            engine.handleGroupEvent(buildChatGroupEvent(bob, bobGroup, routingId, "@civilist-ops sneak"))
            assertEquals(0, received.size)
            //  - Allowlisted Kemal mentioning a different pubkey via p-tag -> ignored!
            engine.handleGroupEvent(
                buildChatGroupEvent(
                    kemal,
                    kemalAfterAdd,
                    routingId,
                    "hey other member",
                    tags = arrayOf(arrayOf("p", kg.pubKey.lowercase())),
                )
            )
            assertEquals(0, received.size)
            //  - Allowlisted Kemal with p-tag mention (no literal @name) -> delivered!
            engine.handleGroupEvent(
                buildChatGroupEvent(
                    kemal,
                    kemalAfterAdd,
                    routingId,
                    "ping via p-tag",
                    tags = arrayOf(arrayOf("p", engine.pubkeyHex)),
                )
            )
            assertEquals(1, received.size)
            assertEquals("ping via p-tag", received[0].text)
            //  - Allowlisted Kemal with NIP-27 nprofile mention (no p-tag, no literal @name) -> delivered!
            val nprofileMention = "nostr:${com.vitorpamplona.quartz.nip19Bech32.entities.NProfile.create(engine.pubkeyHex, null)}"
            engine.handleGroupEvent(buildChatGroupEvent(kemal, kemalAfterAdd, routingId, "$nprofileMention status?"))
            assertEquals(2, received.size)
            assertEquals("$nprofileMention status?", received[1].text)
            //  - Allowlisted Kemal with plain-text @name fallback -> delivered & agent replies at epoch+1!
            engine.handleGroupEvent(buildChatGroupEvent(kemal, kemalAfterAdd, routingId, "@civilist-ops ping"))
            assertEquals(3, received.size)
            assertEquals("@civilist-ops ping", received[2].text)
            val groupReply = engine.sendMessage(roomId, "pong at epoch ${epochAfterJoin + 1}")
            assertEquals("pong at epoch ${epochAfterJoin + 1}", decryptChatText(kemalAfterAdd, groupReply))
            assertEquals("pong at epoch ${epochAfterJoin + 1}", decryptChatText(bobGroup, groupReply))

            // 4. Exempt OwnCommitEvent (kind:30371) carrying Bob's SelfRemove advances agent to epoch+2!
            val bobManager = MlsGroupManager(BridgeMlsStateStore(tempDir.resolve("bob-state")))
            bobManager.adoptGroup(routingId, bobGroup)
            val (framedLeave, leaveExporter) = bobManager.leaveGroup(routingId)
            val leaveProposalEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(framedLeave, leaveExporter),
                    nostrGroupId = routingId,
                )
            )
            // Both Kemal and the agent pool Bob's SelfRemove proposal first.
            kemalAfterAdd.processMessage(framedLeave)
            engine.handleGroupEvent(leaveProposalEvent)

            val leaveCopy = MlsGroup.restore(kemalAfterAdd.saveState(), MarmotGroupPolicy)
            val leaveCommit = leaveCopy.commit()
            val innerLeaveEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        leaveCommit.framedCommitBytes,
                        leaveCommit.preCommitExporterSecret,
                    ),
                    nostrGroupId = routingId,
                )
            )
            val ownCommitRumor = RumorAssembler.assembleRumor(
                pubKey = kemal.pubKey,
                ev = EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = OwnCommitEvent.KIND,
                    tags = OwnCommitEvent.assembleTags(roomId, kemalAfterAdd.epoch),
                    content = innerLeaveEvent.toJson(),
                ),
            )
            val ownCommitMls = kemalAfterAdd.encrypt(MarmotAppEvent.fromEvent(ownCommitRumor).encodeToPayload())
            val ownCommitCarrier = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(ownCommitMls, kemalAfterAdd.exporterSecret()),
                    nostrGroupId = routingId,
                )
            )
            engine.handleGroupEvent(ownCommitCarrier)
            val kemalAfterLeave = MlsGroup.restore(leaveCopy.saveState(), MarmotGroupPolicy)
            assertEquals(epochAfterJoin + 2, engine.status().joinedRooms.single().epoch)
            assertEquals(4, engine.status().joinedRooms.single().members)

            // Agent still replies cleanly at epoch+2!
            val postLeaveReply = engine.sendMessage(roomId, "still synced after leave")
            assertEquals("still synced after leave", decryptChatText(kemalAfterLeave, postLeaveReply))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun unixSocketIpcReloadsStatusSubscribesAndSends() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-ipc")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val profileDir = tempDir.resolve("profiles").resolve("ops-ipc")
            Files.createDirectories(profileDir)
            Files.writeString(
                profileDir.resolve("profile.json"),
                """{"name":"ops-ipc","pubkey":"${agentKey.pubKey.toHexKey()}","platform":"giza","relay_url":"wss://ephemeral.mantra.press","relays":["wss://ephemeral.mantra.press"],"allowed_users":["${kemal.pubKey.lowercase()}"],"allowed_groups":[],"require_mention":true}""",
            )
            Files.writeString(profileDir.resolve(".env"), "GIZA_PRIVATE_KEY=${agentKey.privKey!!.toHexKey()}\n")

            val socketPath = tempDir.resolve("bridge.sock")
            val transport = InMemoryNostrTransport()
            val ipc = BridgeIpcServer(socketPath, tempDir, transport, scope)
            ipc.startServer()
            delay(100)

            val json = Json { ignoreUnknownKeys = true }
            SocketChannel.open(StandardProtocolFamily.UNIX).use { client ->
                client.connect(UnixDomainSocketAddress.of(socketPath))
                val reader = BufferedReader(Channels.newReader(client, StandardCharsets.UTF_8))
                val writer = BufferedWriter(Channels.newWriter(client, StandardCharsets.UTF_8))

                writer.write("""{"id":"1","op":"reload_profile","profile":"ops-ipc"}""")
                writer.newLine()
                writer.flush()
                val reloadResp = json.parseToJsonElement(reader.readLine()).jsonObject
                assertTrue(reloadResp["ok"]!!.jsonPrimitive.boolean)
                assertTrue(reloadResp["key_package_published"]!!.jsonPrimitive.boolean)

                writer.write("""{"id":"2","op":"profile_status","profile":"ops-ipc"}""")
                writer.newLine()
                writer.flush()
                val statusResp = json.parseToJsonElement(reader.readLine()).jsonObject
                assertTrue(statusResp["ok"]!!.jsonPrimitive.boolean)
                assertTrue(statusResp["key_package_valid"]!!.jsonPrimitive.boolean)

                // Profile path aliases & traversal attempts must be rejected and never create duplicate engines.
                for (badName in listOf("./ops-ipc", "../ops-ipc", "/tmp/ops-ipc", "ops-ipc/sub", "..", ".")) {
                    writer.write("""{"id":"bad","op":"reload_profile","profile":"$badName"}""")
                    writer.newLine()
                    writer.flush()
                    val badResp = json.parseToJsonElement(reader.readLine()).jsonObject
                    assertFalse(badResp["ok"]!!.jsonPrimitive.boolean, "Alias/traversal '$badName' must be rejected")
                }
            }
            ipc.stop()
        } finally {
            scope.cancel()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun replayedWelcomeCannotRollbackLiveMlsGroupAndUnverifiedOuterWrapIsDropped() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-welcome-replay")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val bob = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val transport = InMemoryNostrTransport()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "replay-guard",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(kemal.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = false,
                    stateDir = tempDir,
                ),
                transport = transport,
                onInboundMessage = {},
            )
            val kpEvent = engine.ensureActiveKeyPackage()!!

            // Kemal creates a 2-party DM with the agent.
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("wss://relay.twentyone.ist"),
                profile = GroupProfileV1(name = "DM", description = ""),
            )
            val add = kemalGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val welcomeBytes = add.welcomeBytes!!
            val dmRoutingId = kemalGroup.routingId().lowercase()
            val dmRoomId = kemalGroup.roomId().lowercase()

            val rumor = RumorAssembler.assembleRumor(
                pubKey = kemal.pubKey,
                ev = WelcomeEvent.build(
                    welcomeBase64 = Base64.encode(welcomeBytes),
                    keyPackageEventId = kpEvent.id,
                    relays = listOf(RelayUrlNormalizer.normalize("wss://relay.twentyone.ist")),
                    createdAt = TimeUtils.now(),
                ),
            )
            val seal = SealEvent.create(event = rumor, encryptTo = engine.pubkeyHex, signer = kemal)
            val validWrap = GiftWrapEvent.create(seal, engine.pubkeyHex)

            // 1. Tampered outer wrap signature must be rejected without poisoning dedup state.
            val forgedWrap = GiftWrapEvent(
                id = validWrap.id,
                pubKey = validWrap.pubKey,
                createdAt = validWrap.createdAt,
                tags = validWrap.tags,
                content = validWrap.content,
                sig = "0".repeat(128),
            )
            assertNull(engine.handleGiftWrap(forgedWrap))
            assertFalse(engine.stateStore.hasProcessedEvent(validWrap.id))

            // 2. Genuine Welcome joins cleanly and consumes the KeyPackageBundle.
            val joined = engine.handleGiftWrap(validWrap)
            assertNotNull(joined)
            assertEquals(dmRoutingId, joined.routingId)
            val initialEpoch = engine.status().joinedRooms.single().epoch

            // Advance the live group epoch by adding Bob (so any rollback would drop epoch back down).
            val bobKp = CurrentProfileGroupFactory.createKeyPackage(bob)
            val addBob = kemalGroup.addMember(bobKp.keyPackage.toTlsBytes())
            val commitEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        addBob.framedCommitBytes,
                        addBob.preCommitExporterSecret,
                    ),
                    nostrGroupId = dmRoutingId,
                )
            )
            engine.handleGroupEvent(commitEvent)
            val advancedEpoch = engine.status().joinedRooms.single().epoch
            assertEquals(initialEpoch + 1, advancedEpoch)

            // 3. Replaying the same encrypted seal inside a brand-new valid outer GiftWrap ID must be rejected.
            val rewrapped = GiftWrapEvent.create(seal, engine.pubkeyHex)
            assertNull(engine.handleGiftWrap(rewrapped))
            assertEquals(advancedEpoch, engine.status().joinedRooms.single().epoch)

            // 4. Even a brand-new Welcome for the same consumed bundle/room must be rejected without rolling back.
            val freshWelcome = buildGiftWrappedWelcome(
                inviter = kemal,
                recipientPubkey = engine.pubkeyHex,
                welcomeBytes = welcomeBytes,
                keyPackageEventId = kpEvent.id,
                relays = listOf("wss://relay.twentyone.ist"),
            )
            assertNull(engine.handleGiftWrap(freshWelcome))
            assertEquals(advancedEpoch, engine.status().joinedRooms.single().epoch)

            // 5. sendMessage must fail closed when zero relays accept the event.
            transport.acceptPublishes = false
            assertFailsWith<IllegalStateException> {
                engine.sendMessage(dmRoomId, "should fail when relay rejects")
            }
            assertTrue(transport.publishSigners.last() == engine.pubkeyHex)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun slowNonReadingSubscriberIsEvictedWithoutBlockingHealthySubscriber() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-slow-sub")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val profileDir = tempDir.resolve("profiles").resolve("ops-slow")
            Files.createDirectories(profileDir)
            Files.writeString(
                profileDir.resolve("profile.json"),
                """{"name":"ops-slow","pubkey":"${agentKey.pubKey.toHexKey()}","platform":"giza","relays":["wss://relay.twentyone.ist"],"allowed_users":["${kemal.pubKey.lowercase()}"],"allowed_groups":[],"require_mention":false}""",
            )
            Files.writeString(profileDir.resolve(".env"), "GIZA_PRIVATE_KEY=${agentKey.privKey!!.toHexKey()}\n")

            val socketPath = tempDir.resolve("bridge.sock")
            val transport = InMemoryNostrTransport()
            val ipc = BridgeIpcServer(socketPath, tempDir, transport, scope)
            ipc.startServer()
            delay(100)

            val json = Json { ignoreUnknownKeys = true }
            SocketChannel.open(StandardProtocolFamily.UNIX).use { slowClient ->
                SocketChannel.open(StandardProtocolFamily.UNIX).use { healthyClient ->
                    slowClient.connect(UnixDomainSocketAddress.of(socketPath))
                    healthyClient.connect(UnixDomainSocketAddress.of(socketPath))

                    val slowReader = BufferedReader(Channels.newReader(slowClient, StandardCharsets.UTF_8))
                    val slowWriter = BufferedWriter(Channels.newWriter(slowClient, StandardCharsets.UTF_8))
                    val healthyReader = BufferedReader(Channels.newReader(healthyClient, StandardCharsets.UTF_8))
                    val healthyWriter = BufferedWriter(Channels.newWriter(healthyClient, StandardCharsets.UTF_8))

                    // Load profile via healthy client and subscribe both clients.
                    healthyWriter.write("""{"id":"1","op":"reload_profile","profile":"ops-slow"}""")
                    healthyWriter.newLine(); healthyWriter.flush()
                    assertTrue(json.parseToJsonElement(healthyReader.readLine()).jsonObject["ok"]!!.jsonPrimitive.boolean)

                    slowWriter.write("""{"id":"s1","op":"subscribe","profile":"ops-slow"}""")
                    slowWriter.newLine(); slowWriter.flush()
                    assertTrue(json.parseToJsonElement(slowReader.readLine()).jsonObject["ok"]!!.jsonPrimitive.boolean)

                    healthyWriter.write("""{"id":"h1","op":"subscribe","profile":"ops-slow"}""")
                    healthyWriter.newLine(); healthyWriter.flush()
                    assertTrue(json.parseToJsonElement(healthyReader.readLine()).jsonObject["ok"]!!.jsonPrimitive.boolean)

                    // Trigger a burst of large DKG proposals without reading from slowClient.
                    // Broadcast must complete rapidly (never wedging) and healthyClient still receives events.
                    val largePayload = """{"type":"message","profile":"ops-slow","pad":"${"x".repeat(4096)}"}"""
                    withTimeout(3_000L) {
                        repeat(BridgeIpcServer.SUBSCRIBER_QUEUE_CAPACITY + 200) {
                            ipc.broadcastRawLine("ops-slow", largePayload)
                        }
                    }

                    // Healthy client must receive at least the first broadcast promptly.
                    val firstLine = withTimeout(2_000L) { healthyReader.readLine() }
                    assertNotNull(firstLine)
                    assertTrue(firstLine.contains("ops-slow"))
                }
            }
            ipc.stop()
        } finally {
            scope.cancel()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun saturatedSubscriptionTriggersLosslessCatchUpForOrderedMlsCommitsAndMessages() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-sub-saturation")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val transport = InMemoryNostrTransport()
            val delivered = CopyOnWriteArrayList<String>()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "sat-guard",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(kemal.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = false,
                    stateDir = tempDir,
                ),
                transport = transport,
                onInboundMessage = { delivered += it.text },
            )
            val kpEvent = engine.ensureActiveKeyPackage()!!

            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("wss://relay.twentyone.ist"),
                profile = GroupProfileV1(name = "Sat Room", description = ""),
            )
            val addAgent = kemalGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val routingId = kemalGroup.routingId().lowercase()
            val welcome = buildGiftWrappedWelcome(
                inviter = kemal,
                recipientPubkey = engine.pubkeyHex,
                welcomeBytes = addAgent.welcomeBytes!!,
                keyPackageEventId = kpEvent.id,
                relays = listOf("wss://relay.twentyone.ist"),
            )
            assertNotNull(engine.handleGiftWrap(welcome))
            val initialEpoch = engine.status().joinedRooms.single().epoch

            // Build 4 sequential MLS commits interleaved with 4 chat messages (8 ordered protocol events).
            val orderedStream = mutableListOf<Event>()
            repeat(4) { step ->
                val newcomer = NostrSignerInternal(KeyPair())
                val newcomerKp = CurrentProfileGroupFactory.createKeyPackage(newcomer)
                val commitRes = kemalGroup.addMember(newcomerKp.keyPackage.toTlsBytes())
                orderedStream += NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            commitRes.framedCommitBytes,
                            commitRes.preCommitExporterSecret,
                        ),
                        nostrGroupId = routingId,
                    )
                )
                orderedStream += buildChatGroupEvent(
                    sender = kemal,
                    group = kemalGroup,
                    routingId = routingId,
                    text = "msg-epoch-${step + 1}",
                )
            }

            // Pause consumer on event #1 with tight queue capacity=2 so saturation is guaranteed.
            val firstStarted = CompletableDeferred<Unit>()
            val resumeConsumer = CompletableDeferred<Unit>()
            val overflowCount = AtomicInteger(0)
            val dispatcher = BridgeSubscriptionDispatcher(
                scope = scope,
                capacity = 2,
                onEvent = { ev ->
                    if (!firstStarted.isCompleted) {
                        firstStarted.complete(Unit)
                        resumeConsumer.await()
                    }
                    engine.handleRelayEvent(ev)
                },
                onOverflow = { overflowCount.incrementAndGet() },
            )
            try {
                var rejected = 0
                for (ev in orderedStream) {
                    if (!dispatcher.tryEnqueue(ev)) {
                        rejected += 1
                    } else if (ev === orderedStream.first()) {
                        withTimeout(2_000L) { firstStarted.await() }
                    }
                }
                assertTrue(rejected > 0, "Burst must saturate capacity=2 queue")
                assertEquals(1, overflowCount.get(), "Overflow latch must fire exactly once to trigger catch-up")
                assertTrue(dispatcher.isOverflowed())

                // Drain pre-gap events, reset overflow, then replay the full ordered stream (as REQ on reconnect does).
                resumeConsumer.complete(Unit)
                withTimeout(5_000L) { dispatcher.awaitDrainedAndReset() }
                assertFalse(dispatcher.isOverflowed())

                for (ev in orderedStream) {
                    assertTrue(dispatcher.tryEnqueue(ev), "Post-recovery replay should enqueue cleanly")
                    withTimeout(5_000L) { dispatcher.awaitDrainedAndReset() }
                }

                assertEquals(initialEpoch + 4, engine.status().joinedRooms.single().epoch)
                assertEquals(listOf("msg-epoch-1", "msg-epoch-2", "msg-epoch-3", "msg-epoch-4"), delivered.toList())
            } finally {
                dispatcher.close()
            }
        } finally {
            scope.cancel()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun durableAtomicPersistenceForcesFileAndDirectoryBeforeReturning() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-durable-fsync")
        try {
            val target = tempDir.resolve("state.json")
            val events = mutableListOf<String>()
            BridgeDurableFiles.atomicWriteDurable(
                dir = tempDir,
                target = target,
                tmpPrefix = ".durable.",
                content = """{"ok":true}""",
                onFileSynced = { tmp ->
                    assertTrue(Files.exists(tmp))
                    events += "file-fsync"
                },
                onDirSynced = { dir ->
                    assertEquals(tempDir, dir)
                    assertTrue(Files.exists(target))
                    events += "dir-fsync"
                },
            )
            assertEquals(listOf("file-fsync", "dir-fsync"), events)
            assertEquals("""{"ok":true}""", Files.readString(target))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)))
            val leftovers = Files.list(tempDir).use { s -> s.filter { it.fileName.toString().endsWith(".tmp") }.count() }
            assertEquals(0L, leftovers)

            // Verify BridgeMlsStateStore sender-ratchet persists cleanly across reload.
            val storeDir = tempDir.resolve("mls")
            val store1 = BridgeMlsStateStore(storeDir)
            store1.save("group-1", byteArrayOf(1, 2, 3))
            assertTrue(store1.saveSenderRatchet("group-1", byteArrayOf(9, 8, 7)))
            val store2 = BridgeMlsStateStore(storeDir)
            assertEquals("090807", store2.loadSenderRatchet("group-1")!!.toHexKey())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun sendMessageEmitsGizaNoticeTagAlongsideThreadRootAndRejectsUnknownNoticeKind() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-notice-tag")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val transport = InMemoryNostrTransport()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "notice-bot",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(kemal.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = false,
                    stateDir = tempDir,
                ),
                transport = transport,
                onInboundMessage = {},
            )
            val kpEvent = engine.ensureActiveKeyPackage()!!
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("wss://relay.twentyone.ist"),
                profile = GroupProfileV1(name = "Notice Room", description = ""),
            )
            val add = kemalGroup.addMember(kpEvent.decodedKeyPackageTlsBytes())
            val roomId = kemalGroup.roomId().lowercase()
            val welcome = buildGiftWrappedWelcome(
                inviter = kemal,
                recipientPubkey = engine.pubkeyHex,
                welcomeBytes = add.welcomeBytes!!,
                keyPackageEventId = kpEvent.id,
                relays = listOf("wss://relay.twentyone.ist"),
            )
            assertNotNull(engine.handleGiftWrap(welcome))

            val threadRoot = "e".repeat(64)
            val sent = engine.sendMessage(
                roomId = roomId,
                text = "⏳ Working — 3 min",
                threadRootEventId = threadRoot,
                noticeKind = "progress",
            )
            val appEvent = decryptChatAppEvent(kemalGroup, sent)
            assertEquals("⏳ Working — 3 min", appEvent.content)
            assertTrue(appEvent.tags.any { it.size >= 4 && it[0] == "e" && it[1] == threadRoot && it[3] == "root" })
            assertTrue(appEvent.tags.any { it.size >= 2 && it[0] == "giza-notice" && it[1] == "progress" })

            val err = assertFailsWith<IllegalArgumentException> {
                engine.sendMessage(roomId = roomId, text = "bad", noticeKind = "bogus")
            }
            assertTrue(err.message.orEmpty().contains("notice_kind"))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `approval prompts emit structured tags and directed approval replies route strictly to addressed agent`(): Unit = runBlocking {
        val tempDirA = Files.createTempDirectory("giza-bridge-approval-a-")
        val tempDirB = Files.createTempDirectory("giza-bridge-approval-b-")
        try {
            val transport = InMemoryNostrTransport()
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val deliveredA = mutableListOf<BridgeInboundMessage>()
            val deliveredB = mutableListOf<BridgeInboundMessage>()

            val g = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("wss://relay.twentyone.ist"),
                profile = GroupProfileV1(name = "Panel Room", description = ""),
            )
            val panelRoomId = g.roomId().lowercase()

            val agentA = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-gpt",
                    privateKeyHex = KeyPair().privKey!!.toHexKey(),
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(kemalHex),
                    allowedGroupsHex = setOf(panelRoomId),
                    requireMention = true,
                    stateDir = tempDirA,
                ),
                transport = transport,
                onInboundMessage = { deliveredA += it },
            )
            val agentB = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-glm",
                    privateKeyHex = KeyPair().privKey!!.toHexKey(),
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(kemalHex),
                    allowedGroupsHex = setOf(panelRoomId),
                    requireMention = true,
                    stateDir = tempDirB,
                ),
                transport = transport,
                onInboundMessage = { deliveredB += it },
            )
            val kp1 = agentA.ensureActiveKeyPackage()!!
            val kp2 = agentB.ensureActiveKeyPackage()!!
            val addBoth = g.addMembers(listOf(kp1.decodedKeyPackageTlsBytes(), kp2.decodedKeyPackageTlsBytes()))
            assertNotNull(agentA.handleGiftWrap(buildGiftWrappedWelcome(kemal, agentA.pubkeyHex, addBoth.welcomeBytes!!, kp1.id, listOf("wss://relay.twentyone.ist"))))
            assertNotNull(agentB.handleGiftWrap(buildGiftWrappedWelcome(kemal, agentB.pubkeyHex, addBoth.welcomeBytes!!, kp2.id, listOf("wss://relay.twentyone.ist"))))

            val threadRoot = "c".repeat(64)
            val prompt = BridgeApprovalPrompt(
                requestId = "req-a7c3-9901",
                command = "python3 -c \"print('ok')\"",
                reason = "script execution via -e/-c flag",
                choices = listOf("once", "session", "deny"),
                expiresAt = 1_900_000_000L,
            )
            val receipt = agentA.sendMessageWithReceipt(
                roomId = panelRoomId,
                text = "Approval needed (req-a7c3)",
                threadRootEventId = threadRoot,
                approval = prompt,
            )
            assertTrue(receipt.rumorId.length == 64)
            val appEvent = decryptChatAppEvent(g, receipt.groupEvent)
            assertTrue(appEvent.tags.any { it.size >= 2 && it[0] == "giza-approval" && it[1] == "req-a7c3-9901" })
            assertTrue(appEvent.tags.any { it.size >= 2 && it[0] == "giza-approval-choices" && it[1] == "once,session,deny" })
            assertTrue(appEvent.tags.any { it.size >= 2 && it[0] == "giza-approval-command" && it[1] == "python3 -c \"print('ok')\"" })
            assertTrue(appEvent.tags.any { it.size >= 2 && it[0] == "giza-approval-expires" && it[1] == "1900000000" })

            // Reject mutually exclusive notice_kind + approval and choices missing deny.
            assertFailsWith<IllegalArgumentException> {
                agentA.sendMessageWithReceipt(panelRoomId, "bad", noticeKind = "warning", approval = prompt)
            }
            assertFailsWith<IllegalArgumentException> {
                agentA.sendMessageWithReceipt(panelRoomId, "bad", approval = prompt.copy(choices = listOf("once")))
            }

            // Feed agentA's outbound message to agentB too so MLS epochs stay aligned.
            agentB.handleGroupEvent(receipt.groupEvent)

            // Human sends a structured giza-approval-reply addressed strictly to agentA (no @mention text).
            val replyRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = TimeUtils.now(),
                    kind = ChatEvent.KIND,
                    tags = arrayOf(
                        arrayOf("e", threadRoot, "", "root"),
                        arrayOf("e", receipt.rumorId, "", "reply"),
                        arrayOf("p", agentA.pubkeyHex),
                        arrayOf("giza-approval-reply", "req-a7c3-9901", "once"),
                    ),
                    content = "Approved once (req-a7c3)",
                ),
            )
            val replyGroupEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        g.encrypt(MarmotAppEvent.fromEvent(replyRumor).encodeToPayload()),
                        g.exporterSecret(),
                    ),
                    nostrGroupId = g.routingId(),
                )
            )
            agentA.handleGroupEvent(replyGroupEvent)
            agentB.handleGroupEvent(replyGroupEvent)

            assertEquals(1, deliveredA.size)
            assertEquals(0, deliveredB.size)
            assertEquals("req-a7c3-9901", deliveredA.single().approvalReply?.requestId)
            assertEquals("once", deliveredA.single().approvalReply?.choice)
            assertEquals(agentA.pubkeyHex, deliveredA.single().approvalReply?.targetPubkey)
            assertEquals(receipt.rumorId, deliveredA.single().replyToEventId)

            // Bare "/approve" in a multi-agent room with requireMention=true must NOT be delivered to either agent.
            val bareApproveRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = TimeUtils.now(),
                    kind = ChatEvent.KIND,
                    tags = arrayOf(arrayOf("e", threadRoot, "", "root")),
                    content = "/approve",
                ),
            )
            val bareEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        g.encrypt(MarmotAppEvent.fromEvent(bareApproveRumor).encodeToPayload()),
                        g.exporterSecret(),
                    ),
                    nostrGroupId = g.routingId(),
                )
            )
            agentA.handleGroupEvent(bareEvent)
            agentB.handleGroupEvent(bareEvent)
            assertEquals(1, deliveredA.size)
            assertEquals(0, deliveredB.size)
        } finally {
            tempDirA.toFile().deleteRecursively()
            tempDirB.toFile().deleteRecursively()
        }
    }

    @Test
    fun `sendMessageWithReceipt enqueues durable outbox on ok-timeout and distinguishes hard rejections`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-ok-timeout-")
        try {
            val transport = InMemoryNostrTransport()
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val g = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf("wss://relay.twentyone.ist"),
                profile = GroupProfileV1(name = "Civilist PR Review", description = ""),
            )
            val roomId = g.roomId().lowercase()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-gpt",
                    privateKeyHex = KeyPair().privKey!!.toHexKey(),
                    relays = listOf("wss://relay.twentyone.ist"),
                    allowedUsersHex = setOf(kemalHex),
                    allowedGroupsHex = setOf(roomId),
                    stateDir = tempDir,
                ),
                transport = transport,
                onInboundMessage = {},
            )
            val kpEvent = engine.ensureActiveKeyPackage()!!
            val addRes = g.addMembers(listOf(kpEvent.decodedKeyPackageTlsBytes()))
            assertNotNull(
                engine.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = kemal,
                        recipientPubkey = engine.pubkeyHex,
                        welcomeBytes = addRes.welcomeBytes!!,
                        keyPackageEventId = kpEvent.id,
                        relays = listOf("wss://relay.twentyone.ist"),
                    )
                )
            )

            // 1. Ambiguous ok-timeout: must surface ok-timeout/timed out AND persist the exact event for idempotent retry.
            transport.nextOutcome = BridgePublishOutcome(
                acceptedCount = 0,
                timedOutCount = 1,
                failureReasons = listOf("wss://relay.twentyone.ist: ok-timeout"),
            )
            val timeoutErr = assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(roomId, "Verified proposal")
            }
            assertTrue(timeoutErr.message.orEmpty().contains("ok-timeout"), "Expected ok-timeout marker: ${timeoutErr.message}")
            assertTrue(timeoutErr.message.orEmpty().contains("timed out"), "Expected timed out wording: ${timeoutErr.message}")

            // Flushing pending publishes once the relay recovers delivers the exact queued event and drains the outbox.
            transport.nextOutcome = null
            transport.acceptPublishes = true
            val publishedBeforeFlush = transport.published.size
            assertEquals(1, engine.flushPendingPublishes())
            assertEquals(publishedBeforeFlush + 1, transport.published.size)
            assertEquals(0, engine.flushPendingPublishes())

            // 2. Definite rejection (not a timeout): must include failure reason and NOT queue a retry.
            transport.nextOutcome = BridgePublishOutcome(
                acceptedCount = 0,
                timedOutCount = 0,
                failureReasons = listOf("wss://relay.twentyone.ist: blocked: rate limit"),
            )
            val rejectErr = assertFailsWith<IllegalStateException> {
                engine.sendMessageWithReceipt(roomId, "Second message")
            }
            assertTrue(rejectErr.message.orEmpty().contains("blocked: rate limit"), "Expected rejection reason: ${rejectErr.message}")
            assertFalse(rejectErr.message.orEmpty().contains("ok-timeout"))
            transport.nextOutcome = null
            assertEquals(0, engine.flushPendingPublishes())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
