package mobi.giza.bridge

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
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
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.extensions.parseEventQuietlyOrNull
import mobi.giza.compose.managers.GIZA_ORDINARY_SUPPORTED_COMPONENTS
import mobi.giza.compose.managers.GovernanceGate
import mobi.giza.compose.managers.GovernanceMarker
import mobi.giza.compose.managers.MarmotRoomIdentity
import mobi.giza.compose.nostr.frost.OwnCommitEvent

@OptIn(ExperimentalEncodingApi::class)
class BridgeLeafCapabilityRefreshTest {

    private class TestTransport : BridgeNostrTransport {
        val published = CopyOnWriteArrayList<Event>()
        var onPublish: (suspend (Event) -> BridgePublishOutcome)? = null
        var onReconnectSaved: (suspend () -> Unit)? = null

        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit

        override suspend fun publish(event: Event, relays: Collection<String>, signer: NostrSigner?): Int =
            publishWithOutcome(event, relays, signer).acceptedCount

        override suspend fun publishWithOutcome(
            event: Event,
            relays: Collection<String>,
            signer: NostrSigner?,
        ): BridgePublishOutcome {
            val handler = onPublish
            if (handler != null) {
                val out = handler(event)
                if (out.acceptedCount > 0) published += event
                return out
            }
            published += event
            return BridgePublishOutcome(acceptedCount = 1)
        }

        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: NostrSigner?,
            onReconnect: (suspend () -> Unit)?,
            onEvent: suspend (Event) -> Unit,
        ) {
            if (onReconnect != null) {
                onReconnectSaved = onReconnect
            }
        }

        override suspend fun close() = Unit
    }

    private val legacyComponents: List<Int> =
        GIZA_ORDINARY_SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1

    private val relayUrl = "wss://relay.example"

    private suspend fun buildGiftWrappedWelcome(
        inviter: NostrSignerInternal,
        recipientPubkey: HexKey,
        welcomeBytes: ByteArray,
        keyPackageEventId: HexKey,
    ): GiftWrapEvent {
        val rumor = RumorAssembler.assembleRumor(
            pubKey = inviter.pubKey,
            ev = WelcomeEvent.build(
                welcomeBase64 = Base64.encode(welcomeBytes),
                keyPackageEventId = keyPackageEventId,
                relays = listOf(RelayUrlNormalizer.normalize(relayUrl)),
                createdAt = TimeUtils.now(),
            ),
        )
        val seal = SealEvent.create(event = rumor, encryptTo = recipientPubkey, signer = inviter)
        return GiftWrapEvent.create(seal, recipientPubkey)
    }

    private suspend fun seedStaleKeyPackage(
        stateDir: java.nio.file.Path,
        agentKey: KeyPair,
        dTag: String = "slot-legacy-01",
        createdAt: Long = TimeUtils.now() + 10,
    ): StoredKeyPackageBundle {
        val signer = NostrSignerInternal(agentKey)
        val bundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = signer,
            supportedComponents = legacyComponents,
        )
        val event: KeyPackageEvent = signer.sign(
            KeyPackageEvent.buildCurrentProfileFrom(
                keyPackage = bundle.keyPackage,
                dTagSlot = dTag,
                clientName = "old-bridge",
                createdAt = createdAt,
            ),
        )
        val stored = StoredKeyPackageBundle(
            eventId = event.id,
            dTag = dTag,
            keyPackageTlsHex = bundle.keyPackage.toTlsBytes().toHexKey(),
            initPrivateKeyHex = bundle.initPrivateKey.toHexKey(),
            encryptionPrivateKeyHex = bundle.encryptionPrivateKey.toHexKey(),
            signaturePrivateKeyHex = bundle.signaturePrivateKey.toHexKey(),
            createdAt = createdAt,
            consumed = false,
            signedEventJson = event.toJson(),
            ownerPubkey = signer.pubKey.lowercase(),
        )
        val store = BridgeMlsStateStore(stateDir, ownerPubkey = signer.pubKey)
        store.saveBundle(stored)
        return stored
    }

    private suspend fun joinRoomWithLegacyAgentLeaf(
        stateDir: java.nio.file.Path,
        agentKey: KeyPair,
        admin: NostrSignerInternal,
        roomId: HexKey,
        governed: Boolean,
        transport: TestTransport,
    ): Pair<BridgeProfileEngine, MlsGroup> {
        val legacyKp = seedStaleKeyPackage(stateDir, agentKey, createdAt = TimeUtils.now() - 60)
        val routingBytes = RandomInstance.bytes(32)
        val rawDesc = MarmotRoomIdentity.describe(
            if (governed) "Test room.\n\nShared key path: m/9420/0/0" else "Test room.",
            roomId,
        )
        val desc = if (governed) GovernanceMarker.describe(rawDesc, minimumAdmins = 1) else rawDesc
        val adminGroup = CurrentProfileGroupFactory.createGroup(
            signer = admin,
            nostrGroupId = routingBytes,
            relays = listOf(relayUrl),
            profile = GroupProfileV1(name = "Test", description = desc),
            supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
        )
        val commit = adminGroup.addMember(legacyKp.keyPackageTlsHex.hexToByteArray())
        val wrap = buildGiftWrappedWelcome(
            inviter = admin,
            recipientPubkey = agentKey.pubKey.toHexKey(),
            welcomeBytes = commit.welcomeBytes!!,
            keyPackageEventId = legacyKp.eventId,
        )
        val engine = BridgeProfileEngine(
            config = BridgeProfileConfig(
                name = "pr-test",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relayUrl),
                allowedUsersHex = setOf(admin.pubKey.lowercase()),
                allowedGroupsHex = setOf(roomId.lowercase()),
                requireMention = true,
                stateDir = stateDir,
            ),
            transport = transport,
            onInboundMessage = { true },
        )
        engine.start()
        assertNotNull(engine.handleGiftWrap(wrap), "Bridge should join room via legacy bundle")
        transport.published.clear()
        return engine to adminGroup
    }

    @Test
    fun staleKeyPackageRotatesOnceMonotonicallyAndPreservesInFlightWelcomeDecryption() = runBlocking {
        val tempDir = Files.createTempDirectory("bridge-kp-rotate")
        try {
            val stateDir = tempDir.resolve("state")
            val admin = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val futureTs = TimeUtils.now() + 300
            val legacyBundle = seedStaleKeyPackage(stateDir, agentKey, dTag = "slot-keep", createdAt = futureTs)
            assertFalse(BridgeProfileEngine.hasRequiredOrdinaryComponents(legacyBundle.keyPackageTlsHex))

            val transport = TestTransport()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-kp",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf(relayUrl),
                    allowedUsersHex = setOf(admin.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = true,
                    stateDir = stateDir,
                ),
                transport = transport,
                onInboundMessage = { true },
            )
            engine.start()
            val rotated = transport.published.filterIsInstance<KeyPackageEvent>().last()
            assertNotEquals(legacyBundle.eventId, rotated.id)
            assertEquals("slot-keep", rotated.tags.first { it[0] == "d" }[1])
            assertTrue(rotated.createdAt > legacyBundle.createdAt, "Rotated KeyPackage must have strictly newer createdAt")
            val decoded = KeyPackageUtils.decodeKeyPackage(Base64.decode(rotated.content))
            assertTrue(AccountDevicesV1.advertised(decoded.leafNode.extensions).containsAll(GIZA_ORDINARY_SUPPORTED_COMPONENTS))
            engine.stop()

            // Restarting after rotation must NOT rotate a second time when the current active bundle advertises 0x800d.
            val transport2 = TestTransport()
            val engine2 = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-kp",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf(relayUrl),
                    allowedUsersHex = setOf(admin.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = true,
                    stateDir = stateDir,
                ),
                transport = transport2,
                onInboundMessage = { true },
            )
            val (_, startupEvents) = engine2.prepareStart()
            val startupKp = startupEvents.filterIsInstance<KeyPackageEvent>().single()
            assertEquals(rotated.id, startupKp.id, "Restart must reuse current 0x800d-capable KeyPackage without rotating")

            // In-flight Welcome targeting the superseded legacy bundle still decrypts cleanly.
            val dmGroup = CurrentProfileGroupFactory.createGroup(
                signer = admin,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relayUrl),
                profile = GroupProfileV1(name = "In-Flight DM", description = ""),
            )
            val add = dmGroup.addMember(legacyBundle.keyPackageTlsHex.hexToByteArray())
            val wrap = buildGiftWrappedWelcome(admin, engine2.pubkeyHex, add.welcomeBytes!!, legacyBundle.eventId)
            assertNotNull(engine2.handleGiftWrap(wrap))
            engine2.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun governedRoomEmitsExemptOwnCommitAcceptedByPeerGovernanceGate() = runBlocking {
        val tempDir = Files.createTempDirectory("bridge-gov-refresh")
        try {
            val stateDir = tempDir.resolve("state")
            val admin = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val roomId = KeyPair().pubKey.toHexKey()
            val transport = TestTransport()
            val (engine, adminGroup) = joinRoomWithLegacyAgentLeaf(
                stateDir, agentKey, admin, roomId, governed = true, transport = transport,
            )
            val routingId = engine.status().joinedRooms.single().routingId
            val epochBefore = adminGroup.epoch
            assertEquals(epochBefore, engine.status().joinedRooms.single().epoch)
            assertTrue(engine.groupManager.ownLeafMissingComponents(routingId).contains(AppComponentIds.ACCOUNT_DEVICES_V1))

            val refreshed = engine.refreshOwnLeafCapabilities()
            assertEquals(1, refreshed)
            assertEquals(epochBefore + 1L, engine.status().joinedRooms.single().epoch)
            assertTrue(engine.groupManager.ownLeafMissingComponents(routingId).isEmpty())

            val publishedOuter = transport.published.filterIsInstance<GroupEvent>().single()
            val mlsAppBytes = GroupEventEncryption.decrypt(publishedOuter.encryptedContent(), adminGroup.exporterSecret())
            val decrypted = adminGroup.decrypt(mlsAppBytes)
            val appEvent = assertNotNull(MarmotAppEvent.decodeOrNull(decrypted.content.decodeToString()))
            assertEquals(OwnCommitEvent.KIND, appEvent.kind)
            val envelope = Event(appEvent.id, appEvent.pubKey, appEvent.createdAt, appEvent.kind, appEvent.tags, appEvent.content, "")
            val innerCommit = GovernanceGate.admit(adminGroup, roomId, envelope).getOrThrow()
            val innerBytes = GroupEventEncryption.decrypt(innerCommit.encryptedContent(), adminGroup.exporterSecret())
            adminGroup.processFramedCommit(innerBytes)
            assertEquals(epochBefore + 1L, adminGroup.epoch)

            val agentLeaf = adminGroup.members().single {
                adminGroup.memberIdentityHex(it.first).equals(engine.pubkeyHex, ignoreCase = true)
            }.second
            assertTrue(AccountDevicesV1.isAdvertisedBy(agentLeaf))

            // Idempotent: running again is a clean no-op.
            transport.published.clear()
            assertEquals(0, engine.refreshOwnLeafCapabilities())
            assertTrue(transport.published.isEmpty())
            engine.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun ungovernedRoomPublishesBareCommitAndUpdatesLeafCapabilities() = runBlocking {
        val tempDir = Files.createTempDirectory("bridge-ungov-refresh")
        try {
            val stateDir = tempDir.resolve("state")
            val admin = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val roomId = KeyPair().pubKey.toHexKey()
            val transport = TestTransport()
            val (engine, adminGroup) = joinRoomWithLegacyAgentLeaf(
                stateDir, agentKey, admin, roomId, governed = false, transport = transport,
            )
            val routingId = engine.status().joinedRooms.single().routingId
            val epochBefore = adminGroup.epoch

            assertEquals(1, engine.refreshOwnLeafCapabilities())
            assertEquals(epochBefore + 1L, engine.status().joinedRooms.single().epoch)
            assertTrue(engine.groupManager.ownLeafMissingComponents(routingId).isEmpty())

            val commitEvent = transport.published.filterIsInstance<GroupEvent>().single()
            val commitBytes = GroupEventEncryption.decrypt(commitEvent.encryptedContent(), adminGroup.exporterSecret())
            adminGroup.processFramedCommit(commitBytes)
            val agentLeaf = adminGroup.members().single {
                adminGroup.memberIdentityHex(it.first).equals(engine.pubkeyHex, ignoreCase = true)
            }.second
            assertTrue(AccountDevicesV1.isAdvertisedBy(agentLeaf))
            engine.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun fastEchoRejectionCrashRecoveryAndCompetingCommitRace() = runBlocking {
        val tempDir = Files.createTempDirectory("bridge-refresh-races")
        try {
            // 1. Fast relay echo arriving BEFORE publishWithOutcome returns settles cleanly without double-install.
            val dir1 = tempDir.resolve("fast-echo")
            val admin1 = NostrSignerInternal(KeyPair())
            val agent1 = KeyPair()
            val room1 = KeyPair().pubKey.toHexKey()
            val t1 = TestTransport()
            val (e1, g1) = joinRoomWithLegacyAgentLeaf(dir1, agent1, admin1, room1, governed = true, transport = t1)
            val epoch1 = g1.epoch
            t1.onPublish = { ev ->
                val groupEv = ev as GroupEvent
                e1.handleGroupEvent(groupEv)
                BridgePublishOutcome(acceptedCount = 1)
            }
            assertEquals(1, e1.refreshOwnLeafCapabilities())
            assertEquals(epoch1 + 1L, e1.status().joinedRooms.single().epoch)
            e1.stop()

            // 2. Definitive rejection clears pending record and leaves live state untouched.
            val dir2 = tempDir.resolve("reject")
            val admin2 = NostrSignerInternal(KeyPair())
            val agent2 = KeyPair()
            val room2 = KeyPair().pubKey.toHexKey()
            val t2 = TestTransport()
            val (e2, g2) = joinRoomWithLegacyAgentLeaf(dir2, agent2, admin2, room2, governed = false, transport = t2)
            val routing2 = e2.status().joinedRooms.single().routingId
            val epoch2 = g2.epoch
            t2.onPublish = {
                BridgePublishOutcome(acceptedCount = 0, failureReasons = listOf("blocked: rejected"))
            }
            assertEquals(0, e2.refreshOwnLeafCapabilities())
            assertEquals(epoch2, e2.status().joinedRooms.single().epoch)
            assertTrue(e2.groupManager.ownLeafMissingComponents(routing2).contains(AppComponentIds.ACCOUNT_DEVICES_V1))
            e2.stop()

            // 3. Transient failure persists StoredPendingLeafRefresh (with redacted toString) and crash-recovers on restart.
            val dir3 = tempDir.resolve("crash")
            val admin3 = NostrSignerInternal(KeyPair())
            val agent3 = KeyPair()
            val room3 = KeyPair().pubKey.toHexKey()
            val t3 = TestTransport()
            val (e3, g3) = joinRoomWithLegacyAgentLeaf(dir3, agent3, admin3, room3, governed = true, transport = t3)
            val routing3 = e3.status().joinedRooms.single().routingId
            val epoch3 = g3.epoch
            var firstOuterId: String? = null
            t3.onPublish = { ev ->
                firstOuterId = ev.id
                BridgePublishOutcome(acceptedCount = 0, timedOutCount = 1)
            }
            assertEquals(0, e3.refreshOwnLeafCapabilities())
            assertEquals(epoch3, e3.status().joinedRooms.single().epoch)
            e3.stop()

            val store3 = BridgeMlsStateStore(dir3, ownerPubkey = agent3.pubKey.toHexKey())
            val persisted = assertNotNull(store3.pendingLeafRefresh(routing3))
            assertEquals(firstOuterId, persisted.outerEventId)
            val redacted = persisted.toString()
            assertFalse(redacted.contains(persisted.priorStateHex), "toString must redact priorStateHex")
            assertFalse(redacted.contains(persisted.pendingStateHex), "toString must redact pendingStateHex")
            assertFalse(redacted.contains(persisted.framedCommitHex), "toString must redact framedCommitHex")
            assertFalse(redacted.contains(persisted.outerEventJson), "toString must redact outerEventJson")

            // Restart replays exact same outerEventId and settles cleanly.
            val t3Restart = TestTransport()
            val e3Restart = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-test",
                    privateKeyHex = agent3.privKey!!.toHexKey(),
                    relays = listOf(relayUrl),
                    allowedUsersHex = setOf(admin3.pubKey.lowercase()),
                    allowedGroupsHex = setOf(room3.lowercase()),
                    requireMention = true,
                    stateDir = dir3,
                ),
                transport = t3Restart,
                onInboundMessage = { true },
            )
            e3Restart.start()
            val replayed = t3Restart.published.filterIsInstance<GroupEvent>().single()
            assertEquals(firstOuterId, replayed.id, "Restart must replay exact persisted outerEventId")
            assertEquals(epoch3 + 1L, e3Restart.status().joinedRooms.single().epoch)
            assertTrue(e3Restart.groupManager.ownLeafMissingComponents(routing3).isEmpty())
            e3Restart.stop()

            // 4. Competing commit advancing epoch while publish is in flight triggers convergence retry on new epoch.
            val dir4 = tempDir.resolve("race")
            val admin4 = NostrSignerInternal(KeyPair())
            val agent4 = KeyPair()
            val room4 = KeyPair().pubKey.toHexKey()
            val t4 = TestTransport()
            val (e4, g4) = joinRoomWithLegacyAgentLeaf(dir4, agent4, admin4, room4, governed = false, transport = t4)
            val routing4 = e4.status().joinedRooms.single().routingId
            val epoch4 = g4.epoch
            var injected = false
            t4.onPublish = {
                if (!injected) {
                    injected = true
                    val other = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
                    val competing = g4.addMember(other.toTlsBytes())
                    val competingEv = NostrSignerInternal(KeyPair()).sign(
                        GroupEvent.build(
                            GroupEventEncryption.encrypt(competing.framedCommitBytes, competing.preCommitExporterSecret),
                            routing4,
                        ),
                    )
                    assertIs<GroupEventResult.CommitProcessed>(e4.handleGroupEvent(competingEv))
                }
                BridgePublishOutcome(acceptedCount = 1)
            }
            val res4 = e4.refreshOwnLeafCapabilities()
            assertTrue(res4 >= 1)
            assertTrue(e4.status().joinedRooms.single().epoch >= epoch4 + 1L)
            assertTrue(e4.groupManager.ownLeafMissingComponents(routing4).isEmpty())
            e4.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun deleteClearsPendingLeafRefreshInMemoryAndAfterReload() = runBlocking {
        val tempDir = Files.createTempDirectory("bridge-delete-pending-refresh")
        try {
            val stateDir = tempDir.resolve("state")
            val admin = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val roomId = KeyPair().pubKey.toHexKey()
            val transport = TestTransport()
            val (engine, _) = joinRoomWithLegacyAgentLeaf(
                stateDir, agentKey, admin, roomId, governed = true, transport = transport,
            )
            val routingId = engine.status().joinedRooms.single().routingId
            transport.onPublish = { BridgePublishOutcome(acceptedCount = 0, timedOutCount = 1) }
            assertEquals(0, engine.refreshOwnLeafCapabilities())
            engine.stop()

            val store = BridgeMlsStateStore(stateDir, ownerPubkey = agentKey.pubKey.toHexKey())
            assertNotNull(store.pendingLeafRefresh(routingId))
            // Delete with mixed-case routingId to ensure case-insensitive removal.
            store.delete(routingId.uppercase())
            assertNull(store.pendingLeafRefresh(routingId))

            val reloaded = BridgeMlsStateStore(stateDir, ownerPubkey = agentKey.pubKey.toHexKey())
            assertNull(reloaded.pendingLeafRefresh(routingId))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun governedRoomSkipsExemptLeafRefreshWhileProposalPoolNonEmptyThenSucceedsAfterClear() = runBlocking {
        val tempDir = Files.createTempDirectory("bridge-gov-pending-proposal")
        try {
            val stateDir = tempDir.resolve("state")
            val admin = NostrSignerInternal(KeyPair())
            val bystander = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val roomId = KeyPair().pubKey.toHexKey()
            val routingBytes = RandomInstance.bytes(32)
            val legacyKp = seedStaleKeyPackage(stateDir, agentKey, createdAt = TimeUtils.now() - 60)

            val rawDesc = MarmotRoomIdentity.describe("Test room.\n\nShared key path: m/9420/0/0", roomId)
            val desc = GovernanceMarker.describe(rawDesc, minimumAdmins = 1)
            val adminGroup = CurrentProfileGroupFactory.createGroup(
                signer = admin,
                nostrGroupId = routingBytes,
                relays = listOf(relayUrl),
                profile = GroupProfileV1(name = "Test", description = desc),
                supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
            )

            // Add non-admin bystander BEFORE inviting the agent so its SelfRemove is valid.
            val bystanderKp = CurrentProfileGroupFactory.createKeyPackage(signer = bystander)
            val addBystander = adminGroup.addMember(bystanderKp.keyPackage.toTlsBytes())
            val bystanderGroup = MlsGroup.processWelcome(
                welcomeBytes = assertNotNull(addBystander.welcomeBytes),
                bundle = bystanderKp,
                policy = MarmotGroupPolicy,
            )

            // Invite legacy agent into the 3-member governed room.
            val addAgent = adminGroup.addMember(legacyKp.keyPackageTlsHex.hexToByteArray())
            bystanderGroup.processFramedCommit(addAgent.framedCommitBytes)
            val wrap = buildGiftWrappedWelcome(
                inviter = admin,
                recipientPubkey = agentKey.pubKey.toHexKey(),
                welcomeBytes = assertNotNull(addAgent.welcomeBytes),
                keyPackageEventId = legacyKp.eventId,
            )

            val transport = TestTransport()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "pr-test",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf(relayUrl),
                    allowedUsersHex = setOf(admin.pubKey.lowercase()),
                    allowedGroupsHex = setOf(roomId.lowercase()),
                    requireMention = true,
                    stateDir = stateDir,
                ),
                transport = transport,
                onInboundMessage = { true },
            )
            engine.start()
            assertNotNull(engine.handleGiftWrap(wrap))
            transport.published.clear()

            val routingId = engine.status().joinedRooms.single().routingId
            val epochBefore = adminGroup.epoch
            assertTrue(engine.groupManager.ownLeafMissingComponents(routingId).contains(AppComponentIds.ACCOUNT_DEVICES_V1))

            // Stage a valid non-admin SelfRemove proposal into the bridge's pool.
            val (selfRemoveBytes, srExporter) = bystanderGroup.buildSelfRemoveProposalMessage()
            val selfRemoveEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(selfRemoveBytes, srExporter),
                    nostrGroupId = routingId,
                ),
            )
            assertIs<GroupEventResult.ProposalStaged>(engine.handleGroupEvent(selfRemoveEvent))
            assertTrue(engine.groupManager.hasPendingProposals(routingId))

            // Exempt refresh must skip while proposal pool is non-empty.
            assertEquals(0, engine.refreshOwnLeafCapabilities())
            assertTrue(transport.published.isEmpty())
            assertEquals(epochBefore, engine.status().joinedRooms.single().epoch)

            // Admin advances the epoch via an exempt empty OwnCommitEvent (clearing old-epoch proposals).
            val priorAdmin = MlsGroup.restore(adminGroup.saveState(), MarmotGroupPolicy)
            val adminExporter = priorAdmin.exporterSecret()
            val clearCommit = adminGroup.commit()
            val innerClear = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        clearCommit.framedCommitBytes,
                        clearCommit.preCommitExporterSecret,
                    ),
                    nostrGroupId = routingId,
                ),
            )
            val ownApp = MarmotAppEvent.build(
                pubKey = admin.pubKey,
                kind = OwnCommitEvent.KIND,
                content = innerClear.toJson(),
                createdAt = TimeUtils.now(),
                tags = OwnCommitEvent.assembleTags(roomId, epochBefore),
            )
            val adminPriv = priorAdmin.encrypt(ownApp.encodeToPayload())
            val outerClear = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(adminPriv, adminExporter),
                    nostrGroupId = routingId,
                ),
            )
            assertIs<GroupEventResult.ApplicationMessage>(engine.handleGroupEvent(outerClear))
            assertFalse(engine.groupManager.hasPendingProposals(routingId))
            assertEquals(epochBefore + 1L, engine.status().joinedRooms.single().epoch)

            // Now refreshOwnLeafCapabilities() succeeds and peer GovernanceGate.admit accepts it.
            assertEquals(1, engine.refreshOwnLeafCapabilities())
            assertEquals(epochBefore + 2L, engine.status().joinedRooms.single().epoch)
            assertTrue(engine.groupManager.ownLeafMissingComponents(routingId).isEmpty())

            val publishedOuter = transport.published.filterIsInstance<GroupEvent>().single()
            val mlsAppBytes = GroupEventEncryption.decrypt(publishedOuter.encryptedContent(), adminGroup.exporterSecret())
            val decrypted = adminGroup.decrypt(mlsAppBytes)
            val appEvent = assertNotNull(MarmotAppEvent.decodeOrNull(decrypted.content.decodeToString()))
            assertEquals(OwnCommitEvent.KIND, appEvent.kind)
            val envelope = Event(appEvent.id, appEvent.pubKey, appEvent.createdAt, appEvent.kind, appEvent.tags, appEvent.content, "")
            val innerCommit = GovernanceGate.admit(adminGroup, roomId, envelope).getOrThrow()
            adminGroup.processFramedCommit(
                GroupEventEncryption.decrypt(innerCommit.encryptedContent(), adminGroup.exporterSecret()),
            )
            assertEquals(epochBefore + 2L, adminGroup.epoch)
            engine.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
