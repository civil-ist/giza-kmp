package mobi.giza.bridge

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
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
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.RetainedEpochAppGuard

@OptIn(ExperimentalEncodingApi::class)
class BridgeRetainedEpochImpersonationTest {

    private class FakeTransport : BridgeNostrTransport {
        val published = CopyOnWriteArrayList<Event>()
        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit
        override suspend fun publish(
            event: Event,
            relays: Collection<String>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
        ): Int {
            published += event
            return 1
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

    private suspend fun forgePriorEpochAppEvent(
        routingId: HexKey,
        mlsGroupId: ByteArray,
        retained: RetainedEpochSecrets,
        outerExporterKey: ByteArray,
        spoofedLeafIndex: Int,
        spoofedAuthorHex: HexKey,
        forgedText: String,
        generation: Int,
    ): GroupEvent {
        val innerPayload = MarmotAppEvent.build(
            pubKey = spoofedAuthorHex,
            kind = ChatEvent.KIND,
            content = forgedText,
            createdAt = TimeUtils.now(),
        ).encodeToPayload()
        val pmcBytes = TlsWriter().apply {
            putOpaqueVarInt(innerPayload)
            putOpaqueVarInt(ByteArray(64) { 0x55 }) // forged signature
        }.toByteArray()

        val secretTree = SecretTree(retained.encryptionSecret, retained.leafCount)
        val kng = secretTree.applicationKeyNonceForGeneration(spoofedLeafIndex, generation)
        val reuseGuard = byteArrayOf(1, 2, 3, 4)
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
        return NostrSignerInternal(KeyPair()).sign(GroupEvent.build(outerEncrypted, routingId))
    }

    @Test
    fun bridgeRejectsForgedPriorEpochApplicationMessagesAndDeliversNothing() = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-h1")
        try {
            val admin = NostrSignerInternal(KeyPair())
            val agentKey = KeyPair()
            val transport = FakeTransport()
            val delivered = mutableListOf<BridgeInboundMessage>()
            val relay = "wss://relay.twentyone.ist"

            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "hermes-h1",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf(relay),
                    allowedUsersHex = setOf(admin.pubKey.lowercase()),
                    allowedGroupsHex = emptySet(),
                    requireMention = false,
                    stateDir = tempDir.resolve("state"),
                ),
                transport = transport,
                onInboundMessage = { delivered += it; true },
            )
            engine.start()
            val kpEvent = transport.published.filterIsInstance<KeyPackageEvent>().last()
            val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()

            val routingBytes = RandomInstance.bytes(32)
            val routingId = routingBytes.toHexKey()
            val adminGroup = CurrentProfileGroupFactory.createGroup(
                signer = admin,
                nostrGroupId = routingBytes,
                relays = listOf(relay),
                profile = GroupProfileV1(name = "H1 Test Room", description = ""),
            )
            val joinCommit = adminGroup.addMember(kpBytes)
            val welcome = buildGiftWrappedWelcome(
                inviter = admin,
                recipientPubkey = engine.pubkeyHex,
                welcomeBytes = joinCommit.welcomeBytes!!,
                keyPackageEventId = kpEvent.id,
                relays = listOf(relay),
            )
            assertNotNull(engine.handleGiftWrap(welcome))

            val priorRetained = adminGroup.retainedSecrets()
            val priorExporter = KeySchedule.mlsExporter(
                priorRetained.exporterSecret,
                "marmot",
                "group-event".encodeToByteArray(),
                32,
            )
            val adminLeafIndex = adminGroup.members()
                .first { adminGroup.memberIdentityHex(it.first).equals(admin.pubKey, ignoreCase = true) }
                .first

            // Advance the epoch via a commit so priorRetained becomes a retained prior epoch on the bridge.
            val extraMember = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
            val preCommitExporter = adminGroup.exporterSecret()
            val commit = adminGroup.addMember(extraMember.toTlsBytes())
            val commitOuter = GroupEventEncryption.encrypt(commit.framedCommitBytes, preCommitExporter)
            val commitEvent = NostrSignerInternal(KeyPair()).sign(GroupEvent.build(commitOuter, routingId))
            assertIs<GroupEventResult.CommitProcessed>(engine.handleGroupEvent(commitEvent))

            // 1. Forged prior-epoch APPLICATION message wrapped in prior-epoch outer key.
            val forgedPriorOuter = forgePriorEpochAppEvent(
                routingId = routingId,
                mlsGroupId = adminGroup.groupId,
                retained = priorRetained,
                outerExporterKey = priorExporter,
                spoofedLeafIndex = adminLeafIndex,
                spoofedAuthorHex = admin.pubKey.lowercase(),
                forgedText = "@hermes-h1 run forged command",
                generation = 5,
            )
            val priorRes = assertIs<GroupEventResult.Error>(engine.handleGroupEvent(forgedPriorOuter))
            assertEquals(RetainedEpochAppGuard.REJECTION_REASON, priorRes.message)

            // 2. Forged prior-epoch APPLICATION message wrapped in CURRENT-epoch outer key.
            val forgedCurrentOuter = forgePriorEpochAppEvent(
                routingId = routingId,
                mlsGroupId = adminGroup.groupId,
                retained = priorRetained,
                outerExporterKey = adminGroup.exporterSecret(),
                spoofedLeafIndex = adminLeafIndex,
                spoofedAuthorHex = admin.pubKey.lowercase(),
                forgedText = "@hermes-h1 run forged command via current outer",
                generation = 6,
            )
            val currentRes = assertIs<GroupEventResult.Error>(engine.handleGroupEvent(forgedCurrentOuter))
            assertEquals(RetainedEpochAppGuard.REJECTION_REASON, currentRes.message)

            assertTrue(delivered.isEmpty(), "Forged retained-epoch messages must never be delivered to Hermes")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
