package mobi.giza.bridge

import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.io.BufferedReader
import java.io.BufferedWriter
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.managers.GovernanceMarker
import mobi.giza.compose.managers.MarmotRoomIdentity
import mobi.giza.compose.nostr.ProtocolLifetimes

class BridgeFrostIntegrationTest {

    /**
     * In-memory Nostr relay bus that delivers published gift wraps (`kind:1059`) and
     * Marmot group events (`kind:445`) to every registered `BridgeProfileEngine`.
     */
    private class InMemoryRelayBus : BridgeNostrTransport {
        val published = CopyOnWriteArrayList<Event>()
        val publishSigners = CopyOnWriteArrayList<String?>()
        var acceptPublishes: Boolean = true
        private val subscribers = mutableListOf<suspend (Event) -> Unit>()
        private val reconnectHooks = CopyOnWriteArrayList<suspend () -> Unit>()
        private val queue = ArrayDeque<Event>()
        private var draining = false

        fun attach(engine: BridgeProfileEngine) {
            subscribers += { event -> engine.handleRelayEvent(event) }
        }

        suspend fun simulateReconnect() {
            for (hook in reconnectHooks) {
                hook()
            }
        }

        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit
        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
            onReconnect: (suspend () -> Unit)?,
            onEvent: suspend (Event) -> Unit,
        ) {
            if (onReconnect != null) {
                reconnectHooks += onReconnect
            }
        }

        override suspend fun publish(
            event: Event,
            relays: Collection<String>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
        ): Int {
            publishSigners += signer?.pubKey?.lowercase()
            if (!acceptPublishes) return 0
            published += event
            queue.addLast(event)
            if (!draining) {
                draining = true
                try {
                    while (queue.isNotEmpty()) {
                        val next = queue.removeFirst()
                        for (sub in subscribers.toList()) {
                            sub(next)
                        }
                    }
                } finally {
                    draining = false
                }
            }
            return 1
        }

        override suspend fun close() = Unit
    }

    private fun makeAgent(
        name: String,
        keyPair: KeyPair,
        allowedUsers: Set<HexKey>,
        bus: InMemoryRelayBus,
        notes: MutableList<BridgeFrostNotification>,
    ): BridgeProfileEngine {
        val stateDir = Files.createTempDirectory("giza-frost-test-$name-")
        val cfg = BridgeProfileConfig(
            name = name,
            privateKeyHex = keyPair.privKey!!.toHexKey(),
            relays = listOf("wss://relay.twentyone.ist"),
            allowedUsersHex = allowedUsers,
            allowedGroupsHex = emptySet(),
            requireMention = true,
            stateDir = stateDir,
        )
        return BridgeProfileEngine(
            config = cfg,
            transport = bus,
            onInboundMessage = {},
            onFrostNotification = { notes += it },
        ).also { bus.attach(it) }
    }

    private fun wrapsTo(events: List<Event>, recipient: HexKey): List<Event> = events.filter { event ->
        event.kind == GiftWrapEvent.KIND && event.tags.any { tag ->
            tag.size >= 2 && tag[0] == "p" && tag[1].equals(recipient, ignoreCase = true)
        }
    }

    private suspend fun unwrap(wrap: Event, recipient: BridgeProfileEngine): Event {
        val seal = Event.fromJson(recipient.signer.nip44Decrypt(wrap.content, wrap.pubKey))
        return Event.fromJson(recipient.signer.nip44Decrypt(seal.content, seal.pubKey))
    }

    private fun assertProtocolExpiration(wrap: Event, rumor: Event, floor: Long) {
        val rumorTag = rumor.tags.single { it.firstOrNull() == BridgeProtocolExpiry.TAG }
        assertEquals(2, rumorTag.size)
        assertEquals(rumor.createdAt + floor, rumorTag[1].toLong())
        val wrapTag = wrap.tags.single { it.firstOrNull() == BridgeProtocolExpiry.TAG }
        assertEquals(2, wrapTag.size)
        assertEquals(wrap.createdAt + floor + ProtocolLifetimes.WRAP_SLACK, wrapTag[1].toLong())
    }

    private suspend fun dkgProposalWrap(
        sender: NostrSignerInternal,
        recipient: HexKey,
        sessionId: HexKey,
        createdAt: Long,
        expirationTags: Array<Array<String>>,
    ): GiftWrapEvent {
        val rumor = RumorAssembler.assembleRumor(
            pubKey = sender.pubKey,
            ev = EventTemplate<Event>(
                createdAt = createdAt,
                kind = BridgeFrostProtocol.DKG_PROPOSAL,
                tags = BridgeFrostProtocol.assembleDkgTags(
                    sessionId = sessionId,
                    recipients = listOf(recipient),
                    threshold = 2,
                ) + expirationTags,
                content = "",
            ),
        )
        val seal = SealEvent.create(event = rumor, encryptTo = recipient, signer = sender)
        val lifetime = expirationTags.singleOrNull()?.get(1)?.toLongOrNull()?.let { it - createdAt }
        return GiftWrapEvent.create(
            event = seal,
            recipientPubKey = recipient,
            createdAt = createdAt,
            expirationDelta = lifetime,
        )
    }

    @Test
    fun threeAgentTwoOfThreeChillDkgAndPrApprovalFrostSigning() = runBlocking {
        val bus = InMemoryRelayBus()
        val kpA = KeyPair()
        val kpB = KeyPair()
        val kpC = KeyPair()
        val pubA = kpA.pubKey.toHexKey()
        val pubB = kpB.pubKey.toHexKey()
        val pubC = kpC.pubKey.toHexKey()
        val panel = setOf(pubA, pubB, pubC)

        val notesA = CopyOnWriteArrayList<BridgeFrostNotification>()
        val notesB = CopyOnWriteArrayList<BridgeFrostNotification>()
        val notesC = CopyOnWriteArrayList<BridgeFrostNotification>()

        val agentA = makeAgent("reviewer-gpt", kpA, panel, bus, notesA)
        val agentB = makeAgent("reviewer-kimi", kpB, panel, bus, notesB)
        val agentC = makeAgent("reviewer-grok", kpC, panel, bus, notesC)

        val nip17RoomId = panel.sorted().joinToString(":")

        // 1. Agent A proposes a 2-of-3 ChillDKG ceremony for the PR review panel.
        val dkgPublishStart = bus.published.size
        val dkgA = agentA.proposeDkg(
            transportKind = BridgeFrostTransportKind.NIP17,
            chatRoomId = nip17RoomId,
            threshold = 2,
            participantPubkeys = panel,
            subject = "civilist-pr-panel",
        )

        // Agents B and C must have received the proposal but MUST NOT auto-enroll before approval.
        assertEquals(BridgeDkgStage.AWAITING_APPROVAL, agentB.frostStore.getDkg(dkgA.id)?.stage)
        assertEquals(BridgeDkgStage.AWAITING_APPROVAL, agentC.frostStore.getDkg(dkgA.id)?.stage)
        assertTrue(notesB.any { it.type == "dkg_proposal" && it.sessionId == dkgA.id })
        assertTrue(notesC.any { it.type == "dkg_proposal" && it.sessionId == dkgA.id })
        val (dkgWrap, dkgRumor) = wrapsTo(bus.published.drop(dkgPublishStart), pubB)
            .map { it to unwrap(it, agentB) }
            .single { it.second.kind == BridgeFrostProtocol.DKG_PROPOSAL }
        assertEquals(BridgeFrostProtocol.DKG_PROPOSAL, dkgRumor.kind)
        assertProtocolExpiration(dkgWrap, dkgRumor, ProtocolLifetimes.CEREMONY_FLOOR)

        // 2. Agents B and C approve joining ChillDKG -> rounds 1 & 2 and finalization run automatically.
        agentB.approveDkg(dkgA.id)
        agentC.approveDkg(dkgA.id)

        val doneA = agentA.frostStore.getDkg(dkgA.id)!!
        val doneB = agentB.frostStore.getDkg(dkgA.id)!!
        val doneC = agentC.frostStore.getDkg(dkgA.id)!!

        assertEquals(BridgeDkgStage.COMPLETE, doneA.stage)
        assertEquals(BridgeDkgStage.COMPLETE, doneB.stage)
        assertEquals(BridgeDkgStage.COMPLETE, doneC.stage)

        // All three agents converge on the exact same threshold pubkey and derived Marmot group ID.
        assertNotNull(doneA.thresholdPublicKey)
        assertEquals(doneA.thresholdPublicKey, doneB.thresholdPublicKey)
        assertEquals(doneA.thresholdPublicKey, doneC.thresholdPublicKey)
        assertNotNull(doneA.derivedRoomId)
        assertEquals(doneA.derivedRoomId, doneB.derivedRoomId)
        assertEquals(doneA.derivedRoomId, doneC.derivedRoomId)

        // Secret shares are distinct per agent.
        assertNotNull(doneA.secretShare)
        assertNotNull(doneB.secretShare)
        assertNotNull(doneC.secretShare)
        assertNotEquals(doneA.secretShare, doneB.secretShare)
        assertNotEquals(doneB.secretShare, doneC.secretShare)
        assertNotEquals(doneA.secretShare, doneC.secretShare)

        // 3. Agent A proposes a PR approval attestation for commit ad02807b on civil-ist/giza-kmp#7.
        val prContent = """{"repo":"civil-ist/giza-kmp","pr":7,"head_sha":"ad02807b","verdict":"approve"}"""
        val frostPublishStart = bus.published.size
        val frostSession = agentA.proposeFrostSigning(
            transportKind = BridgeFrostTransportKind.NIP17,
            chatRoomId = nip17RoomId,
            dkgSessionId = dkgA.id,
            kind = 31980,
            tags = arrayOf(
                arrayOf("d", "civil-ist/giza-kmp#7:ad02807b"),
                arrayOf("repo", "civil-ist/giza-kmp"),
                arrayOf("pr", "7"),
                arrayOf("commit", "ad02807b"),
                arrayOf("verdict", "approve"),
            ),
            content = prContent,
        )

        // With only Agent A (1-of-3), NO signature can exist yet.
        assertEquals(BridgeFrostStage.COLLECTING_NONCES, agentA.frostStore.getFrost(frostSession.id)?.stage)
        assertEquals(BridgeFrostStage.AWAITING_APPROVAL, agentB.frostStore.getFrost(frostSession.id)?.stage)
        assertEquals(BridgeFrostStage.AWAITING_APPROVAL, agentC.frostStore.getFrost(frostSession.id)?.stage)
        assertTrue(agentA.frostStore.getFrost(frostSession.id)!!.signedEventsJson.isEmpty())
        val (frostWrap, frostRumor) = wrapsTo(bus.published.drop(frostPublishStart), pubB)
            .map { it to unwrap(it, agentB) }
            .single { it.second.kind == BridgeFrostProtocol.FROST_PROPOSAL }
        assertEquals(BridgeFrostProtocol.FROST_PROPOSAL, frostRumor.kind)
        assertProtocolExpiration(frostWrap, frostRumor, ProtocolLifetimes.SIGNING_FLOOR)

        // 4. Agent C declines ("Missing edge-case coverage") -> session stays alive because 2-of-3 is still reachable.
        agentC.declineFrostSigning(frostSession.id, "Missing edge-case coverage")
        assertEquals(BridgeFrostStage.COLLECTING_NONCES, agentA.frostStore.getFrost(frostSession.id)?.stage)

        // 5. Agent B independently approves -> 2-of-3 threshold is reached and BIP-340 signature completes!
        agentB.approveFrostSigning(frostSession.id)

        val signedA = agentA.frostStore.getFrost(frostSession.id)!!
        val signedB = agentB.frostStore.getFrost(frostSession.id)!!
        assertEquals(BridgeFrostStage.COMPLETE, signedA.stage)
        assertEquals(BridgeFrostStage.COMPLETE, signedB.stage)
        assertEquals(1, signedA.signedEventsJson.size)

        val signedEvent = Event.fromJson(signedA.signedEventsJson.single())
        assertEquals(doneA.derivedRoomId, signedEvent.pubKey)
        assertEquals(31980, signedEvent.kind)
        assertEquals(prContent, signedEvent.content)
        assertTrue(signedEvent.verify(), "Aggregated FROST BIP-340 signature MUST verify with standard Nostr verification")
        assertTrue(notesA.any { it.type == "frost_signed" && it.sessionId == frostSession.id })
        assertTrue(notesB.any { it.type == "frost_signed" && it.sessionId == frostSession.id })

        // Coordinator auto-publishes the verified kind:31980 PR attestation exactly once to relays.
        val publishedApprovals = bus.published.filter { it.kind == BridgeFrostProtocol.PR_APPROVAL_KIND }
        assertEquals(1, publishedApprovals.size, "Coordinator must auto-publish kind:31980 exactly once")
        assertEquals(signedEvent.id, publishedApprovals.single().id)
        assertTrue(publishedApprovals.single().verify())
        assertTrue(publishedApprovals.single().tags.none { it.firstOrNull() == BridgeProtocolExpiry.TAG })
    }

    @Test
    fun twoDeclinesAbandonTwoOfThreeSigningAndStrangerDkgIsRejected() = runBlocking {
        val bus = InMemoryRelayBus()
        val kpA = KeyPair()
        val kpB = KeyPair()
        val kpC = KeyPair()
        val kpStranger = KeyPair()
        val panel = setOf(kpA.pubKey.toHexKey(), kpB.pubKey.toHexKey(), kpC.pubKey.toHexKey())

        val agentA = makeAgent("a", kpA, panel, bus, CopyOnWriteArrayList())
        val agentB = makeAgent("b", kpB, panel, bus, CopyOnWriteArrayList())
        val agentC = makeAgent("c", kpC, panel, bus, CopyOnWriteArrayList())
        val stranger = makeAgent("stranger", kpStranger, panel + kpStranger.pubKey.toHexKey(), bus, CopyOnWriteArrayList())

        val room = panel.sorted().joinToString(":")

        // Stranger trying to initiate DKG with A & B must be rejected fail-closed.
        val evilDkg = stranger.proposeDkg(
            transportKind = BridgeFrostTransportKind.NIP17,
            chatRoomId = room,
            threshold = 2,
            participantPubkeys = setOf(kpStranger.pubKey.toHexKey(), kpA.pubKey.toHexKey(), kpB.pubKey.toHexKey()),
        )
        assertEquals(null, agentA.frostStore.getDkg(evilDkg.id))
        assertEquals(null, agentB.frostStore.getDkg(evilDkg.id))

        // Legitimate 2-of-3 DKG completes.
        val dkg = agentA.proposeDkg(BridgeFrostTransportKind.NIP17, room, 2, panel)
        agentB.approveDkg(dkg.id)
        agentC.approveDkg(dkg.id)
        assertEquals(BridgeDkgStage.COMPLETE, agentA.frostStore.getDkg(dkg.id)?.stage)

        // Agent A proposes a backdoored PR -> BOTH B and C decline -> session cleanly abandons with zero signature!
        val session = agentA.proposeFrostSigning(
            transportKind = BridgeFrostTransportKind.NIP17,
            chatRoomId = room,
            dkgSessionId = dkg.id,
            kind = 31980,
            tags = arrayOf(arrayOf("verdict", "approve")),
            content = """{"pr":99,"head_sha":"deadbeef"}""",
        )
        agentB.declineFrostSigning(session.id, "Prompt injection detected")
        agentC.declineFrostSigning(session.id, "Unreviewed auth bypass")

        val finalA = agentA.frostStore.getFrost(session.id)!!
        assertEquals(BridgeFrostStage.FAILED, finalA.stage)
        assertTrue(finalA.signedEventsJson.isEmpty())
        assertFalse(finalA.failureReason.isNullOrBlank())
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun marmotGroupFrostSigningAndAutoVouchedGroupKeyState() = runBlocking {
        val bus = InMemoryRelayBus()
        val kpA = KeyPair()
        val kpB = KeyPair()
        val kpC = KeyPair()
        val pubA = kpA.pubKey.toHexKey()
        val pubB = kpB.pubKey.toHexKey()
        val pubC = kpC.pubKey.toHexKey()
        val panel = setOf(pubA, pubB, pubC)
        val nip17Room = panel.sorted().joinToString(":")

        val agentA = makeAgent("gpt", kpA, panel, bus, CopyOnWriteArrayList())
        val agentB = makeAgent("kimi", kpB, panel, bus, CopyOnWriteArrayList())
        val agentC = makeAgent("grok", kpC, panel, bus, CopyOnWriteArrayList())

        // 1. 2-of-3 ChillDKG over NIP-17.
        val dkg = agentA.proposeDkg(BridgeFrostTransportKind.NIP17, nip17Room, 2, panel, subject = "panel")
        agentB.approveDkg(dkg.id)
        agentC.approveDkg(dkg.id)
        val completedDkg = agentA.frostStore.getDkg(dkg.id)!!
        val derivedRoomId = completedDkg.derivedRoomId!!
        val thresholdPub = completedDkg.thresholdPublicKey!!

        // 2. GroupKeyStateEvent (kind:30326) is auto-vouched and signed without extra manual approval!
        val keyStateSession = agentA.proposeFrostSigning(
            transportKind = BridgeFrostTransportKind.NIP17,
            chatRoomId = nip17Room,
            dkgSessionId = dkg.id,
            kind = BridgeFrostProtocol.GROUP_KEY_STATE_KIND,
            tags = arrayOf(
                arrayOf("d", derivedRoomId),
                arrayOf(BridgeFrostProtocol.TAG_FROST_KEY, dkg.id),
                arrayOf(BridgeFrostProtocol.TAG_FROST_PATH, BridgeFrostProtocol.formatPath(BridgeFrostProtocol.MARMOT_ADMIN_GROUP_PATH)),
            ),
            content = thresholdPub,
        )
        val keyStateDone = agentA.frostStore.getFrost(keyStateSession.id)!!
        assertEquals(BridgeFrostStage.COMPLETE, keyStateDone.stage)
        val keyStateEvent = Event.fromJson(keyStateDone.signedEventsJson.single())
        assertTrue(keyStateEvent.verify())

        // 3. Create a real Marmot MLS group for derivedRoomId and welcome B and C.
        val kpEventB = agentB.ensureActiveKeyPackage()!!
        val kpEventC = agentC.ensureActiveKeyPackage()!!
        val routingIdBytes = com.vitorpamplona.crypto.random.RandomInstance.bytes(32)
        val profile = GroupProfileV1(
            name = "civilist-pr-panel",
            description = MarmotRoomIdentity.describe(
                GovernanceMarker.describe("Panel\n\nShared key path: m/9420/0/0", minimumAdmins = 3),
                roomId = derivedRoomId,
            ),
        )
        val group = CurrentProfileGroupFactory.createGroup(
            signer = agentA.signer,
            nostrGroupId = routingIdBytes,
            relays = listOf("wss://relay.twentyone.ist"),
            profile = profile,
            additionalAdmins = listOf(kpB.pubKey, kpC.pubKey),
        )
        val kpBBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEventB.content)).toTlsBytes()
        val kpCBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEventC.content)).toTlsBytes()
        group.proposeAdd(kpBBytes)
        group.proposeAdd(kpCBytes)
        val addRes = group.commit()
        val welcomeBytes = addRes.welcomeBytes!!

        val routingIdHex = routingIdBytes.toHexKey()
        val mappingA = StoredRoomMapping(routingIdHex, derivedRoomId, isDm = false, relays = listOf("wss://relay.twentyone.ist"))
        agentA.stateStore.saveRoomMapping(mappingA)
        agentA.stateStore.save(routingIdHex, group.saveState().encodeTls())
        agentA.groupManager.adoptGroup(routingIdHex, group)
        agentA.inbound.trackGroup(routingIdHex)

        suspend fun sendWelcome(recipient: HexKey, kpEventId: HexKey) {
            val rumor = RumorAssembler.assembleRumor(
                pubKey = agentA.pubkeyHex,
                ev = WelcomeEvent.build(
                    welcomeBase64 = Base64.encode(welcomeBytes),
                    keyPackageEventId = kpEventId,
                    relays = listOf(RelayUrlNormalizer.normalize("wss://relay.twentyone.ist")),
                    createdAt = TimeUtils.now(),
                ),
            )
            val seal: SealEvent = agentA.signer.sign(
                EventTemplate(TimeUtils.now(), SealEvent.KIND, emptyArray(), agentA.signer.nip44Encrypt(rumor.toJson(), recipient)),
            )
            val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = recipient, createdAt = TimeUtils.now())
            bus.publish(wrap, listOf("wss://relay.twentyone.ist"))
        }
        sendWelcome(pubB, kpEventB.id)
        sendWelcome(pubC, kpEventC.id)

        // Both B and C automatically accept the Welcome into the room derived from their approved ChillDKG!
        assertNotNull(agentB.stateStore.roomByRoomId(derivedRoomId))
        assertNotNull(agentC.stateStore.roomByRoomId(derivedRoomId))

        // 4. Propose and co-sign a PR approval INSIDE the encrypted Marmot MLS group (kind:445)!
        val marmotSign = agentA.proposeFrostSigning(
            transportKind = BridgeFrostTransportKind.MARMOT,
            chatRoomId = derivedRoomId,
            kind = 31980,
            tags = arrayOf(arrayOf("repo", "civil-ist/giza-kmp"), arrayOf("pr", "7"), arrayOf("verdict", "approve")),
            content = """{"approved":true}""",
        )
        assertEquals(BridgeFrostStage.AWAITING_APPROVAL, agentB.frostStore.getFrost(marmotSign.id)?.stage)

        agentB.approveFrostSigning(marmotSign.id)

        val doneMarmot = agentA.frostStore.getFrost(marmotSign.id)!!
        assertEquals(BridgeFrostStage.COMPLETE, doneMarmot.stage)
        val signedMarmotEvent = Event.fromJson(doneMarmot.signedEventsJson.single())
        assertEquals(derivedRoomId, signedMarmotEvent.pubKey)
        assertTrue(signedMarmotEvent.verify())

        // Internal kind:30326 birth certificates must NEVER be auto-published publicly;
        // kind:31980 PR approvals ARE auto-published once by the coordinator.
        assertTrue(bus.published.none { it.kind == BridgeFrostProtocol.GROUP_KEY_STATE_KIND })
        val publishedApprovals = bus.published.filter { it.kind == BridgeFrostProtocol.PR_APPROVAL_KIND }
        assertEquals(1, publishedApprovals.size)
        assertEquals(signedMarmotEvent.id, publishedApprovals.single().id)
    }

    @Test
    fun unixSocketIpcFrostWorkflowNeverExposesSecretShare() = runBlocking {
        val bus = InMemoryRelayBus()
        val kpA = KeyPair()
        val kpB = KeyPair()
        val pubA = kpA.pubKey.toHexKey()
        val pubB = kpB.pubKey.toHexKey()
        val rootDir = Files.createTempDirectory("giza-frost-ipc-")
        val profilesDir = rootDir.resolve("profiles")

        fun writeProfile(name: String, kp: KeyPair) {
            val dir = profilesDir.resolve(name)
            Files.createDirectories(dir)
            Files.writeString(
                dir.resolve("profile.json"),
                """{"name":"$name","pubkey":"${kp.pubKey.toHexKey()}","platform":"giza","relays":["wss://relay.twentyone.ist"],"allowed_users":["$pubA","$pubB"],"allowed_groups":[],"require_mention":true}""",
            )
            Files.writeString(dir.resolve(".env"), "GIZA_PRIVATE_KEY=${kp.privKey!!.toHexKey()}\n")
        }
        writeProfile("alpha", kpA)
        writeProfile("beta", kpB)

        val sockPath = rootDir.resolve("bridge.sock")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = BridgeIpcServer(sockPath, rootDir, bus, scope)
        server.startServer()

        val json = Json { ignoreUnknownKeys = true }
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            channel.connect(UnixDomainSocketAddress.of(sockPath))
            val reader = BufferedReader(Channels.newReader(channel, StandardCharsets.UTF_8))
            val writer = BufferedWriter(Channels.newWriter(channel, StandardCharsets.UTF_8))

            fun rpc(payload: String): String {
                writer.write(payload)
                writer.newLine()
                writer.flush()
                return reader.readLine()
            }

            // Load both profiles via IPC and attach them to the bus via publish/relay loop.
            val rA = json.parseToJsonElement(rpc("""{"id":"1","op":"reload_profile","profile":"alpha"}""")).jsonObject
            val rB = json.parseToJsonElement(rpc("""{"id":"2","op":"reload_profile","profile":"beta"}""")).jsonObject
            assertTrue(rA["ok"]!!.jsonPrimitive.boolean)
            assertTrue(rB["ok"]!!.jsonPrimitive.boolean)

            // Verify dkg_propose over IPC succeeds and NEVER leaks secret_share or round1_random.
            val proposeRaw = rpc("""{"id":"3","op":"dkg_propose","profile":"alpha","threshold":2,"participants":["$pubA","$pubB"],"subject":"ipc-panel"}""")
            assertFalse("secret_share" in proposeRaw, "IPC response must never expose secret_share")
            assertFalse("secretShare" in proposeRaw, "IPC response must never expose secretShare")
            assertFalse("round1_random" in proposeRaw, "IPC response must never expose round1_random")
            val proposeObj = json.parseToJsonElement(proposeRaw).jsonObject
            assertTrue(proposeObj["ok"]!!.jsonPrimitive.boolean)

            val listRaw = rpc("""{"id":"4","op":"dkg_list","profile":"alpha"}""")
            assertFalse("secret_share" in listRaw)
            val sessions = json.parseToJsonElement(listRaw).jsonObject["sessions"]!!.jsonArray
            assertEquals(1, sessions.size)
        } finally {
            channel.close()
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun `NIP-17 DKG proposals require a valid unexpired NIP-40 tag before state changes`() = runBlocking {
        val bus = InMemoryRelayBus()
        val senderKeys = KeyPair()
        val recipientKeys = KeyPair()
        val sender = NostrSignerInternal(senderKeys)
        val recipient = recipientKeys.pubKey.toHexKey()
        val notes = CopyOnWriteArrayList<BridgeFrostNotification>()
        val agent = makeAgent(
            "expiry-recipient",
            recipientKeys,
            setOf(sender.pubKey.lowercase(), recipient),
            bus,
            notes,
        )
        val now = TimeUtils.now()
        val future = (now + ProtocolLifetimes.CEREMONY_FLOOR).toString()
        val invalid: List<Triple<Long, Array<Array<String>>, String>> = listOf(
            Triple(now, emptyArray(), "missing"),
            Triple(now, arrayOf(arrayOf("expiration", "not-a-number")), "non-numeric"),
            Triple(now, arrayOf(arrayOf("expiration", now.toString())), "not after created_at"),
            Triple(now - 60, arrayOf(arrayOf("expiration", (now - 1).toString())), "expired"),
            Triple(now, arrayOf(arrayOf("expiration", future), arrayOf("expiration", future)), "duplicate"),
        )

        invalid.forEachIndexed { index, (createdAt, expirationTags, reason) ->
            val sessionId = (index + 1).toString(16).padStart(64, '0')
            val wrap = dkgProposalWrap(sender, recipient, sessionId, createdAt, expirationTags)
            assertEquals(null, agent.handleGiftWrap(wrap))
            assertTrue(agent.frostStore.allDkg().isEmpty(), "$reason expiration created DKG state")
        }
        assertTrue(notes.isEmpty())

        val validSessionId = "f".repeat(64)
        val validWrap = dkgProposalWrap(
            sender = sender,
            recipient = recipient,
            sessionId = validSessionId,
            createdAt = now,
            expirationTags = arrayOf(arrayOf("expiration", future)),
        )
        agent.handleGiftWrap(validWrap)
        assertEquals(BridgeDkgStage.AWAITING_APPROVAL, agent.frostStore.getDkg(validSessionId)?.stage)
    }

    @Test
    fun augmentedKeyStateTagsAreNeverAutoVouched(): Unit = runBlocking {
        val bus = InMemoryRelayBus()
        val kpA = KeyPair()
        val kpB = KeyPair()
        val pubA = kpA.pubKey.toHexKey()
        val pubB = kpB.pubKey.toHexKey()
        val all = setOf(pubA, pubB)
        val notesA = mutableListOf<BridgeFrostNotification>()
        val notesB = mutableListOf<BridgeFrostNotification>()
        val agentA = makeAgent("a", kpA, all, bus, notesA)
        val agentB = makeAgent("b", kpB, all, bus, notesB)
        bus.attach(agentA)
        bus.attach(agentB)

        val nip17RoomId = listOf(pubA, pubB).sorted().joinToString(":")
        val dkg = agentA.proposeDkg(BridgeFrostTransportKind.NIP17, nip17RoomId, 2, all, "vouch-check")
        agentB.approveDkg(dkg.id)
        val doneDkg = agentA.frostStore.getDkg(dkg.id)!!
        assertEquals(BridgeDkgStage.COMPLETE, doneDkg.stage)

        val derivedRoomId = doneDkg.derivedRoomId!!
        val thresholdPub = doneDkg.thresholdPublicKey!!
        val baseTags = arrayOf(
            arrayOf("d", derivedRoomId),
            arrayOf(BridgeFrostProtocol.TAG_FROST_KEY, doneDkg.id),
            arrayOf(BridgeFrostProtocol.TAG_FROST_PATH, BridgeFrostProtocol.formatPath(BridgeFrostProtocol.MARMOT_ADMIN_GROUP_PATH)),
        )
        val exactBirth = BridgeFrostProtocol.unsignedEventOf(
            groupPubKeyHex = derivedRoomId,
            kind = BridgeFrostProtocol.GROUP_KEY_STATE_KIND,
            tags = baseTags,
            content = thresholdPub,
            createdAt = TimeUtils.now(),
        )
        assertTrue(
            BridgeFrostProtocol.isSelfVerifiedGroupKeyState(listOf(exactBirth), doneDkg.id, thresholdPub, derivedRoomId)
        )

        val forbiddenExtras = listOf(
            arrayOf("frost_generation", "1"),
            arrayOf("frost_member", "0:${"a".repeat(64)}:${"02" + "b".repeat(64)}"),
            arrayOf("frost_retired", "1"),
            arrayOf("subgroup_parent", "c".repeat(64)),
            arrayOf("d", derivedRoomId),
            arrayOf("extra", "tag"),
        )
        for (extra in forbiddenExtras) {
            val augmented = BridgeFrostProtocol.unsignedEventOf(
                groupPubKeyHex = derivedRoomId,
                kind = BridgeFrostProtocol.GROUP_KEY_STATE_KIND,
                tags = baseTags + extra,
                content = thresholdPub,
                createdAt = TimeUtils.now(),
            )
            assertFalse(
                BridgeFrostProtocol.isSelfVerifiedGroupKeyState(listOf(augmented), doneDkg.id, thresholdPub, derivedRoomId),
                "Augmented key-state with tag ${extra[0]} must never be auto-vouched",
            )
        }

        // End-to-end: proposing a key state with a member-binding tag must require manual approval on agentB.
        val augmentedProposal = agentA.proposeFrostSigning(
            transportKind = BridgeFrostTransportKind.NIP17,
            chatRoomId = nip17RoomId,
            dkgSessionId = doneDkg.id,
            kind = BridgeFrostProtocol.GROUP_KEY_STATE_KIND,
            tags = baseTags + arrayOf("frost_member", "0:$pubA:${"02" + "a".repeat(64)}"),
            content = thresholdPub,
        )
        val bSession = agentB.frostStore.getFrost(augmentedProposal.id)
        assertNotNull(bSession)
        assertFalse(bSession.approved, "Augmented kind:30326 must NOT be auto-approved")
        assertEquals(BridgeFrostStage.AWAITING_APPROVAL, bSession.stage)
    }

    @Test
    fun malformedFrostStateFailsClosedWithoutOverwritingDisk() {
        val dir = Files.createTempDirectory("giza-frost-malformed-")
        try {
            val file = dir.resolve("frost-state.json")
            val corruptPayload = """{"dkgSessions":{"secret":"corrupt-truncated"""
            Files.writeString(file, corruptPayload)

            assertFailsWith<IllegalStateException> {
                BridgeFrostStore(dir)
            }
            assertEquals(corruptPayload, Files.readString(file), "Malformed frost-state.json must be preserved untouched")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun failedFrostPublishStaysInDurableOutboxAndReplaysWhenRelayRecovers(): Unit = runBlocking {
        val bus = InMemoryRelayBus()
        val kpA = KeyPair()
        val kpB = KeyPair()
        val pubA = kpA.pubKey.toHexKey()
        val pubB = kpB.pubKey.toHexKey()
        val all = setOf(pubA, pubB)
        val notesA = mutableListOf<BridgeFrostNotification>()
        val notesB = mutableListOf<BridgeFrostNotification>()
        val agentA = makeAgent("a-outbox", kpA, all, bus, notesA)
        val agentB = makeAgent("b-outbox", kpB, all, bus, notesB)
        bus.attach(agentA)
        bus.attach(agentB)

        // Register subscriptions so reconnect hook is wired, then fail publishes initially.
        agentA.prepareStart()
        bus.acceptPublishes = false
        val nip17RoomId = listOf(pubA, pubB).sorted().joinToString(":")
        val dkg = agentA.proposeDkg(BridgeFrostTransportKind.NIP17, nip17RoomId, 2, all, "outbox-replay")
        assertTrue(agentA.stateStore.pendingPublishes().isNotEmpty(), "Unaccepted DKG event must stay in durable outbox")
        assertTrue(agentB.frostStore.allDkg().isEmpty(), "Peer should not have received dropped event yet")
        assertTrue(bus.publishSigners.all { it == pubA }, "Publishes must carry profile signer identity")

        // Relay recovers and reconnects: reconnect hook automatically replays durable outbox to agentB!
        bus.acceptPublishes = true
        bus.simulateReconnect()
        assertTrue(agentA.stateStore.pendingPublishes().isEmpty(), "Accepted outbox items must be cleared on reconnect")
        assertEquals(dkg.id, agentB.frostStore.getDkg(dkg.id)?.id, "Peer must receive replayed DKG proposal on reconnect")
    }
}
