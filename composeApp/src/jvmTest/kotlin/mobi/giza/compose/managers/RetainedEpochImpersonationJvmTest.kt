package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.MarmotInboundProcessor
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageRotationManager
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.marmot.protocolCore.ConvergencePolicy
import com.vitorpamplona.marmot.protocolCore.MarmotConvergenceEngine
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.crypto.MlsCryptoProvider
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.WireFormat
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.RetainedEpochSecrets
import com.vitorpamplona.mls.schedule.KeySchedule
import com.vitorpamplona.mls.schedule.SecretTree
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.extensions.exporterSecret

/**
 * Adversarial tests for H1 (retained-epoch MLS sender impersonation).
 *
 * Constructs RFC 9420 `PrivateMessage` APPLICATION frames with valid AEAD under symmetric
 * [RetainedEpochSecrets], an attacker-selected `senderLeafIndex` matching a victim member,
 * an inner Nostr event carrying the victim's pubkey, and a forged 64-byte `FramedContentTBS`
 * signature. Verifies that both the current-profile [MarmotEngine] and legacy
 * [MarmotInboundManager] reject the forgery across prior-epoch, current-outer-wrapped,
 * and stale-retained-epoch paths while preserving genuine current-epoch decryption and
 * duplicate detection.
 */
class RetainedEpochImpersonationJvmTest {

    private val db: GizaDatabase = getRoomDatabase(
        Room.inMemoryDatabaseBuilder<GizaDatabase>()
    )
    private val marmotRepository = DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default))

    @AfterTest
    fun closeDb() = db.close()

    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private val relay = "wss://relay.example"
    private val victim = MarmotStandIn()

    private suspend fun joinedRoom(): String {
        MarmotStandIn.seedProfile(db, userHex, "us")
        val routingId = victim.createGroup("h1-impersonation")
        return victim.inviteApp(db, marmotRepository, user, routingId)
    }

    /**
     * Forges an MLS `PrivateMessage` APPLICATION frame using ONLY the shared symmetric
     * [retained] epoch secrets (no leaf signature private key!). Sets `senderLeafIndex`
     * to [spoofedLeafIndex], sets the inner event `pubkey` to [spoofedAuthorHex], and
     * writes a bogus 64-byte `FramedContentTBS` signature.
     */
    private suspend fun forgeApplicationGroupEvent(
        routingId: HexKey,
        mlsGroupId: ByteArray,
        retained: RetainedEpochSecrets,
        outerExporterKey: ByteArray,
        spoofedLeafIndex: Int,
        spoofedAuthorHex: HexKey,
        forgedText: String,
        generation: Int = 7,
    ): GroupEvent {
        val innerPayload = MarmotAppEvent.build(
            pubKey = spoofedAuthorHex,
            kind = ChatEvent.KIND,
            content = forgedText,
            createdAt = TimeUtils.now(),
        ).encodeToPayload()

        // PrivateMessageContent = applicationData<V> || signature<V> || padding
        val pmcWriter = TlsWriter()
        pmcWriter.putOpaqueVarInt(innerPayload)
        pmcWriter.putOpaqueVarInt(ByteArray(64) { 0x42 }) // forged signature
        val pmcBytes = pmcWriter.toByteArray()

        val secretTree = SecretTree(retained.encryptionSecret, retained.leafCount)
        val kng = secretTree.applicationKeyNonceForGeneration(spoofedLeafIndex, generation)
        val reuseGuard = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val guardedNonce = kng.nonce.copyOf()
        for (i in 0 until 4) {
            guardedNonce[i] = (guardedNonce[i].toInt() xor reuseGuard[i].toInt()).toByte()
        }

        val aad = ByteArray(0)
        val contentAad = TlsWriter().apply {
            putOpaqueVarInt(mlsGroupId)
            putUint64(retained.epoch)
            putUint8(ContentType.APPLICATION.value)
            putOpaqueVarInt(aad)
        }.toByteArray()

        val ciphertext = MlsCryptoProvider.aeadEncrypt(kng.key, guardedNonce, contentAad, pmcBytes)
        val ciphertextSample = ciphertext.copyOfRange(0, minOf(ciphertext.size, MlsCryptoProvider.HASH_OUTPUT_LENGTH))

        val senderDataKey = MlsCryptoProvider.expandWithLabel(
            retained.senderDataSecret,
            "key",
            ciphertextSample,
            MlsCryptoProvider.AEAD_KEY_LENGTH,
        )
        val senderDataNonce = MlsCryptoProvider.expandWithLabel(
            retained.senderDataSecret,
            "nonce",
            ciphertextSample,
            MlsCryptoProvider.AEAD_NONCE_LENGTH,
        )
        val senderDataAad = TlsWriter().apply {
            putOpaqueVarInt(mlsGroupId)
            putUint64(retained.epoch)
            putUint8(ContentType.APPLICATION.value)
        }.toByteArray()
        val senderDataPlain = TlsWriter().apply {
            putUint32(spoofedLeafIndex.toLong())
            putUint32(generation.toLong())
            putBytes(reuseGuard)
        }.toByteArray()
        val encryptedSenderData = MlsCryptoProvider.aeadEncrypt(
            senderDataKey,
            senderDataNonce,
            senderDataAad,
            senderDataPlain,
        )

        val privMsg = PrivateMessage(
            groupId = mlsGroupId,
            epoch = retained.epoch,
            contentType = ContentType.APPLICATION,
            authenticatedData = aad,
            encryptedSenderData = encryptedSenderData,
            ciphertext = ciphertext,
        )
        val mlsBytes = MlsMessage(
            version = MlsMessage.MLS_VERSION_10,
            wireFormat = WireFormat.PRIVATE_MESSAGE,
            payload = privMsg.toTlsBytes(),
        ).toTlsBytes()

        val outerEncrypted = GroupEventEncryption.encrypt(mlsBytes, outerExporterKey)
        val ephemeralSigner = NostrSignerInternal(KeyPair())
        return ephemeralSigner.sign(GroupEvent.build(outerEncrypted, routingId))
    }

    private fun exporterKeyOf(retained: RetainedEpochSecrets): ByteArray =
        KeySchedule.mlsExporter(
            retained.exporterSecret,
            "marmot",
            "group-event".encodeToByteArray(),
            32,
        )

    @Test
    fun `MarmotEngine rejects forged prior-epoch APPLICATION message with valid AEAD and false sender signature`() = runBlocking {
        val roomId = joinedRoom()
        val preCommitGroup = assertNotNull(victim.manager.getGroup(roomId))
        val priorRetained = preCommitGroup.retainedSecrets()
        val mlsGroupId = preCommitGroup.groupId
        val victimLeafIndex = preCommitGroup.members()
            .first { preCommitGroup.memberIdentityHex(it.first).equals(victim.hex, ignoreCase = true) }
            .first

        // Advance epoch via a commit so priorRetained becomes a retained prior epoch.
        val third = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        val commit = victim.manager.addMember(roomId, third.toTlsBytes())
        MarmotStandIn.storeInApp(
            db,
            user,
            victim.outbound.buildCommitEvent(roomId, commit.framedCommitBytes, commit.preCommitExporterSecret).signedEvent,
            relay,
        )

        // Case 1: Outer wrapped with prior epoch's exporter key.
        val forgedPriorOuter = forgeApplicationGroupEvent(
            routingId = roomId,
            mlsGroupId = mlsGroupId,
            retained = priorRetained,
            outerExporterKey = exporterKeyOf(priorRetained),
            spoofedLeafIndex = victimLeafIndex,
            spoofedAuthorHex = victim.hex,
            forgedText = "forged via prior-epoch outer",
        )

        // Prove the forged ciphertext is genuinely valid AEAD (the unguarded library path accepts it).
        val unguardedEngine = MarmotEngine(db)
        assertNotNull(unguardedEngine.groupFor(roomId))
        val unguardedResult = assertIs<GroupEventResult.ApplicationMessage>(
            unguardedEngine.inbound.processGroupEvent(forgedPriorOuter),
            "test fixture must produce valid AEAD accepted by the unguarded retained-epoch fallback",
        )
        assertEquals(victimLeafIndex, unguardedResult.senderLeafIndex)

        // Guarded MarmotEngine MUST reject both prior-outer and current-outer wrapped forgeries.
        val guardedEngine = MarmotEngine(db)
        val liveGroup = assertNotNull(guardedEngine.groupFor(roomId))

        val priorOuterResult = assertIs<GroupEventResult.Error>(guardedEngine.processGroupEvent(forgedPriorOuter))
        assertEquals(RetainedEpochAppGuard.REJECTION_REASON, priorOuterResult.message)

        // Case 2: Forged prior-epoch PrivateMessage wrapped in CURRENT epoch's outer exporter key.
        val forgedCurrentOuter = forgeApplicationGroupEvent(
            routingId = roomId,
            mlsGroupId = mlsGroupId,
            retained = priorRetained,
            outerExporterKey = liveGroup.exporterSecret(),
            spoofedLeafIndex = victimLeafIndex,
            spoofedAuthorHex = victim.hex,
            forgedText = "forged via current-epoch outer",
            generation = 8,
        )
        val currentOuterResult = assertIs<GroupEventResult.Error>(guardedEngine.processGroupEvent(forgedCurrentOuter))
        assertEquals(RetainedEpochAppGuard.REJECTION_REASON, currentOuterResult.message)
    }

    @Test
    fun `MarmotEngine rejects forged current-epoch APPLICATION message even if a stale retained row matches current epoch`() = runBlocking {
        val roomId = joinedRoom()
        val liveVictimGroup = assertNotNull(victim.manager.getGroup(roomId))
        val currentRetained = liveVictimGroup.retainedSecrets()
        val victimLeafIndex = liveVictimGroup.members()
            .first { liveVictimGroup.memberIdentityHex(it.first).equals(victim.hex, ignoreCase = true) }
            .first

        // Simulate a crash-stale retained-epoch DB row matching the live epoch's secrets.
        db.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(
                chatRoomId = roomId,
                epoch = currentRetained.epoch,
                senderDataSecret = currentRetained.senderDataSecret,
                encryptionSecret = currentRetained.encryptionSecret,
                leafCount = currentRetained.leafCount,
                exporterSecret = currentRetained.exporterSecret,
            )
        )

        val forgedCurrentEpoch = forgeApplicationGroupEvent(
            routingId = roomId,
            mlsGroupId = liveVictimGroup.groupId,
            retained = currentRetained,
            outerExporterKey = liveVictimGroup.exporterSecret(),
            spoofedLeafIndex = victimLeafIndex,
            spoofedAuthorHex = victim.hex,
            forgedText = "forged current-epoch with bad signature",
            generation = 9,
        )

        val rebuilt = MarmotEngine(db)
        assertNotNull(rebuilt.groupFor(roomId))
        val result = assertIs<GroupEventResult.Error>(rebuilt.processGroupEvent(forgedCurrentEpoch))
        assertEquals(RetainedEpochAppGuard.REJECTION_REASON, result.message)
    }

    @Test
    fun `MarmotInboundManager legacy pipeline rejects forged prior-epoch APPLICATION message`() = runBlocking {
        val roomId = joinedRoom()
        val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        val legacyGroup = assertNotNull(room.chatRoom.toMlsGroup())
        val priorRetained = legacyGroup.retainedSecrets()
        val mlsGroupId = legacyGroup.groupId
        val victimLeafIndex = legacyGroup.members()
            .first { legacyGroup.memberIdentityHex(it.first).equals(victim.hex, ignoreCase = true) }
            .first

        // Advance legacyGroup via a real commit so MarmotInboundManager pushes priorRetained into its retainedEpochs map.
        val third = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        val commit = victim.manager.addMember(roomId, third.toTlsBytes())
        val commitEvent = victim.outbound.buildCommitEvent(roomId, commit.framedCommitBytes, commit.preCommitExporterSecret).signedEvent
        val commitResult = MarmotInboundManager.processGroupEvent(
            database = db,
            activeKeyPair = user,
            localChatRoom = room,
            mlsGroup = legacyGroup,
            groupEvent = commitEvent,
        )
        assertIs<GroupEventResult.CommitProcessed>(commitResult)
        assertTrue(MarmotInboundManager.retainedExporterSecrets(roomId).isNotEmpty())

        val forgedPrior = forgeApplicationGroupEvent(
            routingId = roomId,
            mlsGroupId = mlsGroupId,
            retained = priorRetained,
            outerExporterKey = exporterKeyOf(priorRetained),
            spoofedLeafIndex = victimLeafIndex,
            spoofedAuthorHex = victim.hex,
            forgedText = "legacy forged prior-epoch",
        )

        val result = MarmotInboundManager.processGroupEvent(
            database = db,
            activeKeyPair = user,
            localChatRoom = room,
            mlsGroup = legacyGroup,
            groupEvent = forgedPrior,
        )
        val error = assertIs<GroupEventResult.Error>(result)
        assertEquals(RetainedEpochAppGuard.REJECTION_REASON, error.message)
    }

    @Test
    fun `MarmotEngine still accepts genuine current-epoch APPLICATION messages and reports Duplicate on redelivery`() = runBlocking {
        val roomId = joinedRoom()
        val genuine = victim.outbound.buildAppEvent(
            roomId,
            MarmotAppEvent.build(
                pubKey = victim.hex,
                kind = ChatEvent.KIND,
                content = "authentic current-epoch message",
                createdAt = TimeUtils.now(),
            ),
        ).signedEvent

        val engine = MarmotEngine(db)
        assertNotNull(engine.groupFor(roomId))

        val first = assertIs<GroupEventResult.ApplicationMessage>(engine.processGroupEvent(genuine))
        assertTrue(first.innerEventJson.contains("authentic current-epoch message"))

        val redelivered = assertIs<GroupEventResult.Duplicate>(engine.processGroupEvent(genuine))
        assertEquals(roomId, redelivered.groupId)
    }

    private data class SameEpochForkFixture(
        val routingId: HexKey,
        val observerManager: MlsGroupManager,
        val observerInbound: MarmotInboundProcessor,
        val clockMs: AtomicLong,
        val settlementDeadlineMs: Long,
        val sharedLeafIndex: Int,
        val losingBranchAGroup: MlsGroup,
        val winningBranchBGroup: MlsGroup,
        val attackerOnAHex: HexKey,
        val victimOnBHex: HexKey,
    )

    private fun inMemoryMlsStateStore(): MlsGroupStateStore = object : MlsGroupStateStore {
        private val states = mutableMapOf<String, ByteArray>()
        private val retained = mutableMapOf<String, List<ByteArray>>()
        override suspend fun save(nostrGroupId: String, state: ByteArray) { states[nostrGroupId] = state }
        override suspend fun load(nostrGroupId: String): ByteArray? = states[nostrGroupId]
        override suspend fun delete(nostrGroupId: String) {
            states.remove(nostrGroupId)
            retained.remove(nostrGroupId)
        }
        override suspend fun listGroups(): List<String> = states.keys.toList()
        override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) {
            retained[nostrGroupId] = retainedSecrets
        }
        override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> =
            retained[nostrGroupId].orEmpty()
    }

    private suspend fun buildGroupEventFromMlsBytes(
        routingId: HexKey,
        mlsBytes: ByteArray,
        exporterKey: ByteArray,
    ): GroupEvent {
        val outerEncrypted = GroupEventEncryption.encrypt(mlsBytes, exporterKey)
        return NostrSignerInternal(KeyPair()).sign(GroupEvent.build(outerEncrypted, routingId))
    }

    /**
     * Builds a deterministic same-epoch A->B convergence fork where:
     * - Observer initially holds losing Branch A at epoch 2 (`attackerOnA` at [sharedLeafIndex]).
     * - Winning Branch B at the SAME epoch 2 (`victimOnB` at the SAME [sharedLeafIndex]) is
     *   queued in an open convergence pass with deadline [settlementDeadlineMs].
     */
    private suspend fun setupSameEpochConvergenceFork(
        clockOverride: (() -> Long)? = null,
    ): SameEpochForkFixture {
        val alice = NostrSignerInternal(KeyPair())
        val bob = NostrSignerInternal(KeyPair())
        val observer = NostrSignerInternal(KeyPair())
        val member1 = NostrSignerInternal(KeyPair())
        val member2 = NostrSignerInternal(KeyPair())

        val routingBytes = RandomInstance.bytes(32)
        val routingId = routingBytes.toHexKey()

        val aliceBase = CurrentProfileGroupFactory.createGroup(
            signer = alice,
            nostrGroupId = routingBytes,
            relays = listOf(relay),
            profile = GroupProfileV1(name = "convergence-fork", description = ""),
            additionalAdmins = listOf(bob.keyPair.pubKey),
        )
        val bobKp = CurrentProfileGroupFactory.createKeyPackage(bob)
        val observerKp = CurrentProfileGroupFactory.createKeyPackage(observer)
        val founding = aliceBase.addMembers(listOf(bobKp.keyPackage.toTlsBytes(), observerKp.keyPackage.toTlsBytes()))
        val bobBase = MlsGroup.processWelcome(founding.welcomeBytes!!, bobKp, MarmotGroupPolicy)
        val observerBase = MlsGroup.processWelcome(founding.welcomeBytes!!, observerKp, MarmotGroupPolicy)
        val preForkState = observerBase.saveState()

        val m1Kp = CurrentProfileGroupFactory.createKeyPackage(member1)
        val m2Kp = CurrentProfileGroupFactory.createKeyPackage(member2)
        val commit1 = aliceBase.addMember(m1Kp.keyPackage.toTlsBytes())
        val commit2 = bobBase.addMember(m2Kp.keyPackage.toTlsBytes())

        val commit1Event = buildGroupEventFromMlsBytes(routingId, commit1.framedCommitBytes, commit1.preCommitExporterSecret)
        val commit2Event = buildGroupEventFromMlsBytes(routingId, commit2.framedCommitBytes, commit2.preCommitExporterSecret)
        val m1Group = MlsGroup.processWelcome(commit1.welcomeBytes!!, m1Kp, MarmotGroupPolicy)
        val m2Group = MlsGroup.processWelcome(commit2.welcomeBytes!!, m2Kp, MarmotGroupPolicy)

        // Probe convergence tie-break on a disposable manager to guarantee branch B wins over A.
        val probeClock = AtomicLong(1_000_000L)
        val probeManager = MlsGroupManager(inMemoryMlsStateStore())
        probeManager.adoptGroup(routingId, MlsGroup.restore(preForkState, MarmotGroupPolicy))
        val probeConvergence = MarmotConvergenceEngine(probeManager, ConvergencePolicy.V1, { probeClock.get() })
        val probeInbound = MarmotInboundProcessor(probeManager, KeyPackageRotationManager(), probeConvergence)
        probeInbound.trackGroup(routingId)
        assertIs<GroupEventResult.CommitProcessed>(probeInbound.processGroupEvent(commit1Event))
        probeInbound.processGroupEvent(commit2Event)
        probeClock.addAndGet(ConvergencePolicy.V1.maxConvergencePassMs + 10_000L)
        probeInbound.settleDueConvergence()
        val commit2Wins = probeManager.getGroup(routingId)!!.exporterSecret().contentEquals(m2Group.exporterSecret())

        val losingCommitEvent = if (commit2Wins) commit1Event else commit2Event
        val winningCommitEvent = if (commit2Wins) commit2Event else commit1Event
        val losingGroup = if (commit2Wins) m1Group else m2Group
        val winningGroup = if (commit2Wins) m2Group else m1Group
        val attackerHex = (if (commit2Wins) member1.pubKey else member2.pubKey).lowercase()
        val victimHex = (if (commit2Wins) member2.pubKey else member1.pubKey).lowercase()

        val attackerLeaf = losingGroup.members()
            .first { losingGroup.memberIdentityHex(it.first).equals(attackerHex, ignoreCase = true) }
            .first
        val victimLeaf = winningGroup.members()
            .first { winningGroup.memberIdentityHex(it.first).equals(victimHex, ignoreCase = true) }
            .first
        assertEquals(attackerLeaf, victimLeaf, "Both competing same-epoch branches must assign leaf index $attackerLeaf")

        // Now initialize Observer with losing Branch A canonical and winning Branch B pending settlement.
        val clockMs = AtomicLong(2_000_000L)
        val observerManager = MlsGroupManager(inMemoryMlsStateStore())
        observerManager.adoptGroup(routingId, MlsGroup.restore(preForkState, MarmotGroupPolicy))
        val convergence = MarmotConvergenceEngine(
            observerManager,
            ConvergencePolicy.V1,
            clockOverride ?: { clockMs.get() },
        )
        val observerInbound = MarmotInboundProcessor(observerManager, KeyPackageRotationManager(), convergence)
        observerInbound.trackGroup(routingId)

        assertIs<GroupEventResult.CommitProcessed>(observerInbound.processGroupEvent(losingCommitEvent))
        observerInbound.processGroupEvent(winningCommitEvent)

        val openPasses = observerInbound.openConvergencePasses()
        val remainingMs = assertNotNull(openPasses[routingId], "Expected an open convergence pass for the same-epoch fork")
        val deadline = clockMs.get() + maxOf(remainingMs, ConvergencePolicy.V1.maxConvergencePassMs)
        assertTrue(
            observerManager.getGroup(routingId)!!.exporterSecret().contentEquals(losingGroup.exporterSecret()),
            "Precondition: Observer must still hold losing Branch A before settlement deadline",
        )

        return SameEpochForkFixture(
            routingId = routingId,
            observerManager = observerManager,
            observerInbound = observerInbound,
            clockMs = clockMs,
            settlementDeadlineMs = deadline,
            sharedLeafIndex = attackerLeaf,
            losingBranchAGroup = losingGroup,
            winningBranchBGroup = winningGroup,
            attackerOnAHex = attackerHex,
            victimOnBHex = victimHex,
        )
    }

    @Test
    fun `same-epoch convergence settlement rejects losing-branch A-signed impersonation claiming B victim leaf`(): Unit = runBlocking {
        val fx = setupSameEpochConvergenceFork()

        // Advance clock past settlement deadline so A->B switch is due on next inbound call.
        fx.clockMs.set(fx.settlementDeadlineMs + 1_000L)

        // Attacker holds a real signing key for leaf L on losing Branch A, and crafts a VALID
        // A-signed APPLICATION message naming Branch B's leaf-L occupant (victimOnB) as inner pubkey.
        val impersonationPayload = MarmotAppEvent.build(
            pubKey = fx.victimOnBHex,
            kind = ChatEvent.KIND,
            content = "impersonating branch-B victim via losing branch A",
            createdAt = TimeUtils.now(),
        ).encodeToPayload()
        val aSignedMlsBytes = fx.losingBranchAGroup.encrypt(impersonationPayload)
        val attackerEvent = buildGroupEventFromMlsBytes(
            routingId = fx.routingId,
            mlsBytes = aSignedMlsBytes,
            exporterKey = fx.losingBranchAGroup.exporterSecret(),
        )

        val result = RetainedEpochAppGuard.processGroupEventVerified(
            groupManager = fx.observerManager,
            inbound = fx.observerInbound,
            groupEvent = attackerEvent,
        )
        val error = assertIs<GroupEventResult.Error>(result)
        assertEquals(RetainedEpochAppGuard.REJECTION_REASON, error.message)

        // Canonical state settled to winning Branch B (victim owns sharedLeafIndex), not A.
        val liveGroup = assertNotNull(fx.observerManager.getGroup(fx.routingId))
        assertTrue(liveGroup.exporterSecret().contentEquals(fx.winningBranchBGroup.exporterSecret()))
        assertEquals(fx.victimOnBHex, liveGroup.memberIdentityHex(fx.sharedLeafIndex)?.lowercase())
    }

    @Test
    fun `same-epoch convergence settlement accepts genuine winning-branch B application message without loss`(): Unit = runBlocking {
        val fx = setupSameEpochConvergenceFork()

        // Advance clock past settlement deadline so A->B switch is due on next inbound call.
        fx.clockMs.set(fx.settlementDeadlineMs + 1_000L)

        val genuinePayload = MarmotAppEvent.build(
            pubKey = fx.victimOnBHex,
            kind = ChatEvent.KIND,
            content = "authentic winning-branch B message",
            createdAt = TimeUtils.now(),
        ).encodeToPayload()
        val bSignedMlsBytes = fx.winningBranchBGroup.encrypt(genuinePayload)
        val genuineBEvent = buildGroupEventFromMlsBytes(
            routingId = fx.routingId,
            mlsBytes = bSignedMlsBytes,
            exporterKey = fx.winningBranchBGroup.exporterSecret(),
        )

        val delivered = assertIs<GroupEventResult.ApplicationMessage>(
            RetainedEpochAppGuard.processGroupEventVerified(
                groupManager = fx.observerManager,
                inbound = fx.observerInbound,
                groupEvent = genuineBEvent,
            ),
        )
        assertEquals(fx.winningBranchBGroup.epoch, delivered.epoch)
        assertEquals(fx.sharedLeafIndex, delivered.senderLeafIndex)
        assertTrue(delivered.innerEventJson.contains("authentic winning-branch B message"))

        val liveGroup = assertNotNull(fx.observerManager.getGroup(fx.routingId))
        assertEquals(fx.victimOnBHex, liveGroup.memberIdentityHex(delivered.senderLeafIndex)?.lowercase())

        // Redelivery cleanly reports Duplicate rather than Error.
        assertIs<GroupEventResult.Duplicate>(
            RetainedEpochAppGuard.processGroupEventVerified(
                groupManager = fx.observerManager,
                inbound = fx.observerInbound,
                groupEvent = genuineBEvent,
            ),
        )
    }

    @Test
    fun `mid-call clock-boundary convergence switch fails closed and blocks retained-branch impersonation`(): Unit = runBlocking {
        // Simulate a clock that stays below the settlement deadline during the guard's pre-settlement
        // step (so the probe verifies on Branch A), then crosses the deadline right before inbound's
        // settleIfDue runs (swapping canonical A->B mid-call and sending the A-signed frame into
        // inbound's unverified retained-A fallback).
        val baseTime = 2_000_000L
        val deadlineCrossingReads = AtomicInteger(0)
        var armed = false
        var deadlineMs = baseTime + ConvergencePolicy.V1.maxConvergencePassMs + 10_000L

        val fx = setupSameEpochConvergenceFork(
            clockOverride = {
                if (!armed) {
                    baseTime
                } else {
                    // First read (inside guard's settleDueConvergence) stays before deadline;
                    // subsequent reads (inside inbound.processGroupEvent's settleIfDue) cross deadline.
                    if (deadlineCrossingReads.getAndIncrement() == 0) {
                        baseTime + 1L
                    } else {
                        deadlineMs + 1_000L
                    }
                }
            },
        )
        deadlineMs = fx.settlementDeadlineMs
        armed = true

        val impersonationPayload = MarmotAppEvent.build(
            pubKey = fx.victimOnBHex,
            kind = ChatEvent.KIND,
            content = "clock-boundary race impersonation",
            createdAt = TimeUtils.now(),
        ).encodeToPayload()
        val aSignedMlsBytes = fx.losingBranchAGroup.encrypt(impersonationPayload)
        val attackerEvent = buildGroupEventFromMlsBytes(
            routingId = fx.routingId,
            mlsBytes = aSignedMlsBytes,
            exporterKey = fx.losingBranchAGroup.exporterSecret(),
        )

        val result = RetainedEpochAppGuard.processGroupEventVerified(
            groupManager = fx.observerManager,
            inbound = fx.observerInbound,
            groupEvent = attackerEvent,
        )
        val error = assertIs<GroupEventResult.Error>(result)
        assertEquals(RetainedEpochAppGuard.REJECTION_REASON, error.message)
        assertTrue(
            fx.observerManager.getGroup(fx.routingId)!!.exporterSecret().contentEquals(fx.winningBranchBGroup.exporterSecret()),
            "Canonical state must have swapped to Branch B during the mid-call settlement",
        )
    }

    @Test
    fun `no-probe concurrent advance N to A(N+1) to B(N+1) rejects mixed B-outer and forged A-inner application message`(): Unit = runBlocking {
        // Build epoch 0 -> epoch 1 (N) with Alice, Bob, Observer; then fork at N into
        // competing epoch 2 (N+1) commits A(2) (adds attacker at leaf L) and B(2) (adds victim at leaf L).
        val alice = NostrSignerInternal(KeyPair())
        val bob = NostrSignerInternal(KeyPair())
        val observer = NostrSignerInternal(KeyPair())
        val attacker = NostrSignerInternal(KeyPair())
        val victimMember = NostrSignerInternal(KeyPair())

        val routingBytes = RandomInstance.bytes(32)
        val routingId = routingBytes.toHexKey()

        val aliceBase = CurrentProfileGroupFactory.createGroup(
            signer = alice,
            nostrGroupId = routingBytes,
            relays = listOf(relay),
            profile = GroupProfileV1(name = "mixed-outer-inner", description = ""),
            additionalAdmins = listOf(bob.keyPair.pubKey),
        )
        val bobKp = CurrentProfileGroupFactory.createKeyPackage(bob)
        val observerKp = CurrentProfileGroupFactory.createKeyPackage(observer)
        val founding = aliceBase.addMembers(listOf(bobKp.keyPackage.toTlsBytes(), observerKp.keyPackage.toTlsBytes()))
        val bobBase = MlsGroup.processWelcome(founding.welcomeBytes!!, bobKp, MarmotGroupPolicy)
        val observerAtN = MlsGroup.processWelcome(founding.welcomeBytes!!, observerKp, MarmotGroupPolicy)
        val aliceStateAtN = aliceBase.saveState()
        val stateAtN = observerAtN.saveState()

        // Epoch N+1 branches: A(2) and B(2), both at epoch 2 with shared leaf index L.
        val attackerKp = CurrentProfileGroupFactory.createKeyPackage(attacker)
        val victimKp = CurrentProfileGroupFactory.createKeyPackage(victimMember)
        val commitA = aliceBase.addMember(attackerKp.keyPackage.toTlsBytes())
        val commitB = bobBase.addMember(victimKp.keyPackage.toTlsBytes())
        val groupA = MlsGroup.processWelcome(commitA.welcomeBytes!!, attackerKp, MarmotGroupPolicy)
        val groupB = MlsGroup.processWelcome(commitB.welcomeBytes!!, victimKp, MarmotGroupPolicy)
        val victimHex = victimMember.pubKey.lowercase()
        val victimLeafOnB = groupB.members()
            .first { groupB.memberIdentityHex(it.first).equals(victimHex, ignoreCase = true) }
            .first

        // Build the mixed forgery:
        // - Outer NIP-44 layer encrypted under B(N+1)'s exporter secret
        // - Inner MLS PrivateMessage encrypted under A(N+1)'s symmetric secrets with a BOGUS
        //   signature, claiming victimLeafOnB and inner pubkey = victimHex.
        val mixedForgery = forgeApplicationGroupEvent(
            routingId = routingId,
            mlsGroupId = groupA.groupId,
            retained = groupA.retainedSecrets(),
            outerExporterKey = groupB.exporterSecret(),
            spoofedLeafIndex = victimLeafOnB,
            spoofedAuthorHex = victimHex,
            forgedText = "forged A-inner wrapped in B-outer",
            generation = 5,
        )

        // Prepare Observer's epoch-N manager + inbound processor with an open pass at epoch N,
        // and simulate a concurrent out-of-band N -> A(N+1) -> B(N+1) (retaining A) transition
        // inside inbound.processGroupEvent right after the guard's pre-inbound snapshot at N.
        val observerManager = MlsGroupManager(inMemoryMlsStateStore())
        observerManager.adoptGroup(routingId, MlsGroup.restore(stateAtN, MarmotGroupPolicy))

        // Build observer states for A(N+1) and B(N+1) by applying commitA and commitB to copies of stateAtN.
        val observerOnA = MlsGroup.restore(stateAtN, MarmotGroupPolicy).apply {
            processMessage(commitA.framedCommitBytes)
        }
        val observerOnB = MlsGroup.restore(stateAtN, MarmotGroupPolicy).apply {
            processMessage(commitB.framedCommitBytes)
        }

        // First prove the unguarded library path accepts this mixed B-outer / forged A-inner frame
        // once canonical is B(N+1) and A(N+1) is retained.
        val unguardedManager = MlsGroupManager(inMemoryMlsStateStore())
        unguardedManager.adoptGroup(routingId, MlsGroup.restore(observerOnA.saveState(), MarmotGroupPolicy))
        unguardedManager.installState(routingId, observerOnB.saveState())
        val unguardedInbound = MarmotInboundProcessor(unguardedManager, KeyPackageRotationManager())
        val unguardedResult = assertIs<GroupEventResult.ApplicationMessage>(
            unguardedInbound.processGroupEvent(mixedForgery),
            "Precondition: unguarded inbound must accept the mixed B-outer / forged A-inner frame via retained A",
        )
        assertEquals(groupB.epoch, unguardedResult.epoch)
        assertEquals(victimLeafOnB, unguardedResult.senderLeafIndex)

        // Now exercise RetainedEpochAppGuard with concurrent N -> A(N+1) -> B(N+1) firing
        // between the guard's snapshot at N (no probe match) and inbound's decryption.
        val baseTime = 3_000_000L
        var armed = false
        val clockReads = AtomicInteger(0)
        val convergence = MarmotConvergenceEngine(
            observerManager,
            ConvergencePolicy.V1,
            {
                if (!armed) {
                    baseTime
                } else {
                    val read = clockReads.getAndIncrement()
                    if (read == 1) {
                        // Fires inside inbound.processGroupEvent -> convergence.settleIfDue
                        // right AFTER the guard took its epoch-N snapshot and skipped probing.
                        runBlocking<Unit> {
                            observerManager.installState(routingId, observerOnA.saveState())
                            observerManager.installState(routingId, observerOnB.saveState())
                        }
                    }
                    baseTime + 1L
                }
            },
        )
        val observerInbound = MarmotInboundProcessor(observerManager, KeyPackageRotationManager(), convergence)
        observerInbound.trackGroup(routingId)

        // Open a pending convergence pass on routingId so settleIfDue invokes our clock callback,
        // then reset observerManager to epoch N (1) before arming the concurrent N -> A(2) -> B(2) hook.
        val aliceUpdate = MlsGroup.restore(aliceStateAtN, MarmotGroupPolicy).commit()
        val aliceUpdateEvent = buildGroupEventFromMlsBytes(
            routingId = routingId,
            mlsBytes = aliceUpdate.framedCommitBytes,
            exporterKey = aliceUpdate.preCommitExporterSecret,
        )
        val competingCommitAEvent = buildGroupEventFromMlsBytes(
            routingId = routingId,
            mlsBytes = commitA.framedCommitBytes,
            exporterKey = commitA.preCommitExporterSecret,
        )
        assertIs<GroupEventResult.CommitProcessed>(observerInbound.processGroupEvent(aliceUpdateEvent))
        observerInbound.processGroupEvent(competingCommitAEvent)
        observerManager.installState(routingId, stateAtN)
        assertEquals(1L, observerManager.getGroup(routingId)!!.epoch)
        assertNotNull(observerInbound.openConvergencePasses()[routingId])

        armed = true
        val guardedResult = RetainedEpochAppGuard.processGroupEventVerified(
            groupManager = observerManager,
            inbound = observerInbound,
            groupEvent = mixedForgery,
        )
        val error = assertIs<GroupEventResult.Error>(guardedResult)
        assertEquals(RetainedEpochAppGuard.REJECTION_REASON, error.message)
        assertEquals(2L, observerManager.getGroup(routingId)!!.epoch)
        assertTrue(
            observerManager.getGroup(routingId)!!.exporterSecret().contentEquals(groupB.exporterSecret()),
            "Postcondition: concurrent N -> A(N+1) -> B(N+1) must have occurred mid-call",
        )
    }
}
