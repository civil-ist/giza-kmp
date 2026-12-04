package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.crypto.MlsCryptoProvider
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.WireFormat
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
}
