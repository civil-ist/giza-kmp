package mobi.giza.compose.security

import androidx.room3.Room
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.Log as QuartzLog
import com.vitorpamplona.quartz.utils.LogLevel as QuartzLogLevel
import com.vitorpamplona.quartz.utils.LogSink as QuartzLogSink
import com.vitorpamplona.quartz.utils.TimeUtils
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.GiftWrapMessage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.model.InboxKeyCeremony
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.model.MarmotPublishObligation
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
import mobi.giza.compose.database.model.MarmotSenderRatchet
import mobi.giza.compose.database.model.ShareRepairSession
import mobi.giza.compose.database.model.intermdiate.ChatRoomLastMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.MarmotStandIn

/**
 * Canary tests for H3 (secret & plaintext log redaction).
 *
 * Ensures secret-bearing and plaintext-bearing models redact sensitive fields in `toString()`,
 * and captures live Kermit log output across Welcome/KeyPackageBundle join, MLS send/receive,
 * and NIP-17 gift-wrap unsealing to verify no private keys, exporter secrets, MLS group states,
 * or message plaintexts ever reach logs.
 */
class SecretLoggingCanaryJvmTest {

    private val db: GizaDatabase = getRoomDatabase(
        Room.inMemoryDatabaseBuilder<GizaDatabase>()
    )
    private val scope = CoroutineScope(Dispatchers.Default)
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
    private val chatRepository = DatabaseChatRepository(db, scope)

    @AfterTest
    fun closeDb() = db.close()

    private class CapturingLogWriter : LogWriter() {
        val entries = CopyOnWriteArrayList<String>()
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            entries += "[$severity/$tag] $message ${throwable?.message.orEmpty()}"
        }
    }

    private suspend fun withCapturedLogs(block: suspend (CapturingLogWriter) -> Unit) {
        val previousWriters = Logger.config.logWriterList
        val previousMin = Logger.config.minSeverity
        val previousQuartzSink = QuartzLog.sink
        val previousQuartzMinLevel = QuartzLog.minLevel
        val capture = CapturingLogWriter()
        Logger.setMinSeverity(Severity.Verbose)
        Logger.setLogWriters(previousWriters + capture)
        QuartzLog.minLevel = QuartzLogLevel.DEBUG
        QuartzLog.sink = QuartzLogSink { level, tag, message, throwable ->
            capture.entries += "[QUARTZ-$level/$tag] $message ${throwable?.message.orEmpty()}"
            previousQuartzSink.log(level, tag, message, throwable)
        }
        try {
            block(capture)
        } finally {
            QuartzLog.sink = previousQuartzSink
            QuartzLog.minLevel = previousQuartzMinLevel
            Logger.setLogWriters(previousWriters)
            Logger.setMinSeverity(previousMin)
        }
    }

    private fun assertNoCanaryLeaked(haystack: String, label: String, vararg canaries: String) {
        for (canary in canaries) {
            assertFalse(
                haystack.contains(canary, ignoreCase = true),
                "Canary leaked in $label: found '$canary'",
            )
        }
    }

    @Test
    fun `secret and plaintext models redact sensitive fields in toString`() {
        val mlsStateCanary = "deadbeefcafe00112233445566778899aabbccddeeff00112233445566778899"
        val subjectCanary = "TOP_SECRET_ROOM_SUBJECT_88421"
        val msgCanary = "TOP_SECRET_CHAT_PLAINTEXT_99312"
        val initPrivCanary = "111122223333444455556666777788889999aaaabbbbccccddddeeeeffff0001"
        val encPrivCanary = "111122223333444455556666777788889999aaaabbbbccccddddeeeeffff0002"
        val sigPrivCanary = "111122223333444455556666777788889999aaaabbbbccccddddeeeeffff0003"
        val dkgR1Canary = "22223333444455556666777788889999aaaabbbbccccddddeeeeffff00001111"
        val dkgR2Canary = "3333444455556666777788889999aaaabbbbccccddddeeeeffff000011112222"
        val frostShareCanary = "444455556666777788889999aaaabbbbccccddddeeeeffff0000111122223333"
        val nonceCanary = "55556666777788889999aaaabbbbccccddddeeeeffff00001111222233334444"
        val inboxSecretCanary = "6666777788889999aaaabbbbccccddddeeeeffff000011112222333344445555"
        val dealerSeedCanary = "777788889999aaaabbbbccccddddeeeeffff0000111122223333444455556666"
        val repairRandCanary = "88889999aaaabbbbccccddddeeeeffff00001111222233334444555566667777"

        val room = ChatRoom(
            id = "a".repeat(64),
            userPublicKey = "b".repeat(64),
            subject = subjectCanary,
            description = "SECRET_DESC_77123",
            mlsGroupState = mlsStateCanary,
        )
        val lastMsg = ChatRoomLastMessage(
            senderPublicKey = "b".repeat(64),
            isUserMessage = true,
            content = msgCanary,
            messageType = ChatMessage.TYPE_MESSAGE,
            directMessageRecipientPublicKey = null,
            createdAt = Clock.System.now(),
        )
        val localRoom = LocalChatRoom(chatRoom = room, lastChatMessage = lastMsg)
        val chatMessage = ChatMessage(
            chatRoomId = room.id,
            senderPublicKey = "b".repeat(64),
            content = msgCanary,
            isUserMessage = true,
            giftWrapPayloadId = null,
            marmotGroupEventId = null,
            marmotInnerEventId = null,
            createdAt = kotlin.time.Clock.System.now(),
        )
        val giftWrapPayload = GiftWrapPayload(
            id = "c".repeat(64),
            publicKey = "b".repeat(64),
            chatRoomId = room.id,
            kind = ChatMessageEvent.KIND,
            tags = arrayOf(arrayOf("subject", subjectCanary)),
            content = msgCanary,
            createdAt = kotlin.time.Clock.System.now(),
        )
        val marmotInner = MarmotInnerEvent(
            id = "d".repeat(64),
            publicKey = "b".repeat(64),
            chatRoomId = room.id,
            kind = ChatEvent.KIND,
            tags = arrayOf(arrayOf("subject", subjectCanary)),
            content = msgCanary,
        )
        val bundle = MarmotKeyPackageBundle(
            id = "e".repeat(64),
            publicKey = "b".repeat(64),
            tlsEncodedMarmotKeyPackage = byteArrayOf(1, 2, 3, 4),
            ncryptsecInitPrivateKey = initPrivCanary,
            ncryptsecEncryptionPrivateKey = encPrivCanary,
            ncryptsecSignaturePrivateKey = sigPrivCanary,
        )
        val retained = MarmotRetainedEpochSecret(
            chatRoomId = room.id,
            epoch = 3L,
            senderDataSecret = ByteArray(32) { 0x3A },
            encryptionSecret = ByteArray(32) { 0x4B },
            leafCount = 2,
            exporterSecret = ByteArray(32) { 0x5C },
        )
        val ratchet = MarmotSenderRatchet(
            chatRoomId = room.id,
            epoch = 3L,
            leafIndex = 0,
            applicationGeneration = 4,
            record = ByteArray(32) { 0x6D },
        )
        val obligation = MarmotPublishObligation(
            obligationId = "f".repeat(64),
            bytes = ByteArray(32) { 0x7E },
        )
        val dkg = DkgSession(
            id = "1".repeat(64),
            chatRoomId = room.id,
            coordinatorPublicKey = "b".repeat(64),
            userPublicKey = "b".repeat(64),
            threshold = 2,
            participantCount = 3,
            hostPublicKey = "02" + "a".repeat(64),
            round1Random = dkgR1Canary,
            round2AuxRandom = dkgR2Canary,
            secretShare = frostShareCanary,
        )
        val frostItem = FrostSigningItem(
            sessionId = "2".repeat(64),
            userPublicKey = "b".repeat(64),
            itemIndex = 0,
            unsignedEventJson = "{\"content\":\"$msgCanary\"}",
            eventId = "3".repeat(64),
            nonceRandom = nonceCanary,
        )
        val inboxCeremony = InboxKeyCeremony(
            id = "4".repeat(64),
            chatRoomId = room.id,
            generation = 1,
            coordinatorPublicKey = "b".repeat(64),
            userPublicKey = "b".repeat(64),
            participantPublicKeys = "b".repeat(64),
            round1Random = dkgR1Canary,
            round2AuxRandom = dkgR2Canary,
        )
        val inboxKey = InboxKey(
            chatRoomId = room.id,
            userPublicKey = "b".repeat(64),
            generation = 1,
            publicKey = "c".repeat(64),
            secretKey = inboxSecretCanary,
            recoveryData = null,
            ceremonyId = inboxCeremony.id,
        )
        val confCeremony = ConfederationCeremony(
            id = "5".repeat(64),
            proposalId = "6".repeat(64),
            userPublicKey = "b".repeat(64),
            basisJson = "{\"secret\":\"$msgCanary\"}",
            dealerSeeds = dealerSeedCanary,
            recoveryNonces = nonceCanary,
        )
        val repair = ShareRepairSession(
            id = "7".repeat(64),
            chatRoomId = room.id,
            dkgSessionId = dkg.id,
            generation = 1,
            targetId = 2,
            targetPublicKey = "b".repeat(64),
            targetHostPublicKey = "02" + "a".repeat(64),
            helperIds = "0,1",
            userPublicKey = "b".repeat(64),
            sessionRandom = repairRandCanary,
        )

        val allStrings = listOf(
            room, localRoom, lastMsg, chatMessage, giftWrapPayload, marmotInner,
            bundle, retained, ratchet, obligation, dkg, frostItem,
            inboxCeremony, inboxKey, confCeremony, repair,
        ).joinToString("\n") { it.toString() }

        assertNoCanaryLeaked(
            allStrings,
            "model toString()",
            mlsStateCanary,
            subjectCanary,
            "SECRET_DESC_77123",
            msgCanary,
            initPrivCanary,
            encPrivCanary,
            sigPrivCanary,
            dkgR1Canary,
            dkgR2Canary,
            frostShareCanary,
            nonceCanary,
            inboxSecretCanary,
            dealerSeedCanary,
            repairRandCanary,
            "58, 58, 58", // 0x3A ByteArray contentToString
            "75, 75, 75", // 0x4B
            "92, 92, 92", // 0x5C
            "109, 109, 109", // 0x6D
            "126, 126, 126", // 0x7E
        )
    }

    @Test
    fun `Marmot join, inbound receive, and outbound send emit no secrets or plaintext to Kermit logs`() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        val relay = "wss://relay.example"
        val inboundCanary = "CANARY_INBOUND_MLS_PLAINTEXT_91827364"
        val outboundCanary = "CANARY_OUTBOUND_MLS_PLAINTEXT_56473829"
        val outboundCanaryHex = outboundCanary.encodeToByteArray().toHex()

        MarmotStandIn.seedProfile(db, userHex, "us")

        withCapturedLogs { capture ->
            val routingId = peer.createGroup("canary-group")
            val roomId = peer.inviteApp(db, marmotRepository, user, routingId)

            val bundles = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex)
            val bundleSecrets = bundles.flatMap {
                listOf(
                    it.ncryptsecInitPrivateKey,
                    it.ncryptsecEncryptionPrivateKey,
                    it.ncryptsecSignaturePrivateKey,
                )
            }

            // Inbound MLS message from peer
            val inboundEvent = peer.outbound.buildAppEvent(
                routingId,
                MarmotAppEvent.build(
                    pubKey = peer.hex,
                    kind = ChatEvent.KIND,
                    content = inboundCanary,
                    createdAt = TimeUtils.now(),
                ),
            ).signedEvent
            MarmotStandIn.storeInApp(db, user, inboundEvent, relay)

            // Outbound MLS message through DatabaseChatRepository.sendChatMessage + MarmotOutboundDao
            val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
            val mlsStateHex = assertNotNull(room.chatRoom.mlsGroupState)
            val mlsGroup = assertNotNull(room.chatRoom.toMlsGroup())
            val exporterHex = mlsGroup.exporterSecret().toHex()

            chatRepository.sendChatMessage(
                text = outboundCanary,
                localChatRoom = room,
            )
            val queued = db.marmotInnerEventDao().observeUnprocessedMarmotInnerEvents(userHex).first()
            for (inner in queued) {
                db.marmotOutboundDao().encryptAndSendMarmotInnerEvent(
                    localChatRoom = room,
                    mlsGroup = mlsGroup,
                    marmotInnerEvent = inner,
                    nostrSignerSync = NostrSignerSync(user),
                )
            }

            val combinedLogs = capture.entries.joinToString("\n")
            assertNoCanaryLeaked(
                combinedLogs,
                "Kermit logs during Marmot join/receive/send",
                inboundCanary,
                outboundCanary,
                outboundCanaryHex,
                mlsStateHex.take(64),
                exporterHex,
                *bundleSecrets.toTypedArray(),
            )
        }
    }

    @Test
    fun `NIP-17 GiftWrap unwrap and unseal emit no plaintext rumor to Kermit logs`() = runBlocking {
        val sender = NostrSignerInternal(KeyPair())
        val receiverKey = KeyPair()
        val receiverSigner = NostrSignerInternal(receiverKey)
        val nip17Canary = "CANARY_NIP17_RUMOR_PLAINTEXT_44556677"

        val rumor = RumorAssembler.assembleRumor(
            pubKey = sender.pubKey,
            ev = ChatMessageEvent.build(
                msg = nip17Canary,
                to = listOf(com.vitorpamplona.quartz.nip01Core.tags.people.PTag(receiverSigner.pubKey)),
                createdAt = TimeUtils.now(),
            ),
        )
        val seal = SealEvent.create(event = rumor, encryptTo = receiverSigner.pubKey, signer = sender)
        val wrap = GiftWrapEvent.create(seal, receiverSigner.pubKey)

        val storedWrap = GiftWrapMessage(
            id = wrap.id,
            publicKey = wrap.pubKey,
            receiverPublicKey = receiverSigner.pubKey,
            receiverRelayHit = null,
            content = wrap.content,
            signature = wrap.sig,
            nostrEventId = wrap.id,
            createdAt = Instant.fromEpochSeconds(wrap.createdAt),
        )

        withCapturedLogs { capture ->
            val decryptedSeal = assertNotNull(storedWrap.decryptGiftWrapSeal(receiverKey))
            val decryptedPayload = assertNotNull(decryptedSeal.decryptGiftWrapPayload(receiverKey.privKey!!))
            assertNotNull(decryptedPayload)

            val combinedLogs = capture.entries.joinToString("\n")
            assertNoCanaryLeaked(
                combinedLogs,
                "Kermit logs during NIP-17 unwrap/unseal",
                nip17Canary,
            )
        }
    }

    @Test
    fun `R3 - malformed Marmot inner application event exception and logs never expose decrypted plaintext`() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        val relay = "wss://relay.example"
        val malformedPlaintextCanary = "CANARY_MALFORMED_MARMOT_PLAINTEXT_73918246"
        val inboundMalformedCanary = "CANARY_INBOUND_DECRYPTED_NONJSON_84729163"
        val groupEvent = GroupEvent(
            id = "a".repeat(64),
            pubKey = "b".repeat(64),
            createdAt = TimeUtils.now(),
            tags = arrayOf(arrayOf("h", "c".repeat(64))),
            content = "ciphertext-placeholder",
            sig = "d".repeat(128),
        )
        val result = GroupEventResult.ApplicationMessage(
            groupId = "c".repeat(64),
            epoch = 7L,
            senderLeafIndex = 1,
            innerEventJson = "NOT_VALID_JSON:$malformedPlaintextCanary",
        )

        MarmotStandIn.seedProfile(db, userHex, "us")

        withCapturedLogs { capture ->
            // 1. Direct ChatMessage.fromGroupEventResult path
            val thrown = assertFailsWith<mobi.giza.compose.exceptions.MarmotUnprocessableInnerEventException> {
                ChatMessage.fromGroupEventResult(
                    database = db,
                    activeKeyPair = user,
                    groupEvent = groupEvent,
                    groupEventResult = result,
                )
            }
            val exceptionMessage = thrown.message.orEmpty()
            assertTrue(exceptionMessage.contains("epoch=7"), "Expected diagnostic metadata in exception message")
            assertNoCanaryLeaked(
                exceptionMessage,
                "MarmotUnprocessableInnerEventException.message",
                malformedPlaintextCanary,
            )

            // 2. Full inbound MLS decryption + MarmotInboundManager + NostrDao path with malformed inner JSON
            val routingId = peer.createGroup("malformed-inner-group")
            peer.inviteApp(db, marmotRepository, user, routingId)
            val malformedGroupEvent = peer.outbound.buildGroupEventFromBytes(
                routingId,
                "NOT_VALID_JSON:$inboundMalformedCanary".encodeToByteArray(),
            ).signedEvent
            runCatching {
                MarmotStandIn.storeInApp(db, user, malformedGroupEvent, relay)
            }

            val allLogs = capture.entries.joinToString("\n")
            assertNoCanaryLeaked(
                allLogs,
                "Kermit and Quartz logs on malformed Marmot inner event",
                malformedPlaintextCanary,
                inboundMalformedCanary,
            )
        }
    }

    @Test
    fun `R3 - malformed NIP-17 FROST proposal content logs no plaintext without prior Marmot activity`() = runBlocking {
        val sender = NostrSignerInternal(KeyPair())
        val receiverKey = KeyPair()
        val receiverSigner = NostrSignerInternal(receiverKey)
        val singleCanary = "CANARY_NIP17_FROST_SINGLE_49182736"
        val batchCanary = "CANARY_NIP17_FROST_BATCH_63728194"

        // No MarmotEngine or Marmot activity has run; install a fresh raw Quartz sink in withCapturedLogs
        // to prove neither FrostSigningEvents.decodeProposal nor NIP-17 ingestion logs malformed JSON.
        withCapturedLogs { capture ->
            // 1. Direct single and batch malformed proposal decode (both branches of decodeProposal).
            kotlin.test.assertNull(mobi.giza.compose.nostr.frost.FrostSigningEvents.decodeProposal("NOT_JSON:$singleCanary"))
            kotlin.test.assertNull(mobi.giza.compose.nostr.frost.FrostSigningEvents.decodeProposal("""["NOT_JSON:$batchCanary"]"""))

            // 2. Real NIP-17 GiftWrap carrying a malformed FROST PROPOSAL rumor through NostrDao.storeNostrEvent.
            val rumor = RumorAssembler.assembleRumor<com.vitorpamplona.quartz.nip01Core.core.Event>(
                pubKey = sender.pubKey,
                ev = com.vitorpamplona.quartz.nip01Core.signers.EventTemplate(
                    createdAt = TimeUtils.now(),
                    kind = mobi.giza.compose.nostr.frost.FrostSigningEvents.PROPOSAL,
                    tags = mobi.giza.compose.nostr.frost.FrostSigningEvents.assembleTags(
                        sessionId = "ab".repeat(32),
                        dkgSessionId = "cd".repeat(32),
                    ) + arrayOf(arrayOf("p", receiverSigner.pubKey)),
                    content = "NOT_JSON:$singleCanary",
                ),
            )
            val seal = SealEvent.create(event = rumor, encryptTo = receiverSigner.pubKey, signer = sender)
            val wrap = GiftWrapEvent.create(seal, receiverSigner.pubKey)
            MarmotStandIn.seedProfile(db, receiverSigner.pubKey, "receiver")
            runCatching {
                db.nostrDao().storeNostrEvent(
                    nostrEvent = mobi.giza.compose.database.model.NostrEvent(
                        id = wrap.id,
                        pubKey = wrap.pubKey,
                        createdAt = Instant.fromEpochSeconds(wrap.createdAt),
                        kind = wrap.kind,
                        tags = wrap.tags,
                        content = wrap.content,
                        sig = wrap.sig,
                    ),
                    relayURL = "wss://relay.example",
                    synchronizationRelayURLs = emptyList(),
                    level = 0,
                    activeKeyPair = receiverKey,
                )
            }

            val allLogs = capture.entries.joinToString("\n")
            assertNoCanaryLeaked(
                allLogs,
                "Kermit and Quartz logs on malformed NIP-17 FROST proposal without Marmot activity",
                singleCanary,
                batchCanary,
            )
        }
    }
}
