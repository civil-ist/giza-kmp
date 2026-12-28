package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.signers.eventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Verifies that a newly linked device replaying historical NIP-17 DKG ceremony gift wraps
 * (including out-of-order arrival where CERTIFICATE lands before PROPOSAL) reconstructs
 * the ceremony room, participants, subject, and certificate transcript line cleanly.
 */
class Nip17DkgLinkedDeviceCatchUpJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val relayUrl = "wss://relay.twentyone.ist/"

    @AfterTest
    fun closeDb() = db.close()

    @Test
    fun `out-of-order NIP-17 DKG gift wrap replay materializes room and certificate line`() = runBlocking {
        val deviceKeys = KeyPair()
        val coordinator = KeyPair()
        val member = KeyPair()

        val deviceHex = deviceKeys.pubKey.toHexKey()
        val coordHex = coordinator.pubKey.toHexKey()
        val memberHex = member.pubKey.toHexKey()
        val sessionId = "a".repeat(64)

        val baseTags = arrayOf(
            arrayOf("p", deviceHex),
            arrayOf("p", memberHex),
        )

        fun wrapFrom(sender: KeyPair, kind: Int, tags: Array<Array<String>>, content: String, createdAt: Long): NostrEvent {
            val rumor = RumorAssembler.assembleRumor<Event>(
                pubKey = sender.pubKey.toHexKey(),
                ev = eventTemplate(kind = kind, description = content, createdAt = createdAt) {
                    tags.forEach { add(it) }
                },
            )
            val senderSigner = NostrSignerSync(sender)
            val seal = senderSigner.signNormal<SealEvent>(
                createdAt = rumor.createdAt,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = senderSigner.nip44Encrypt(rumor.toJson(), deviceHex),
            )
            val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = deviceHex, createdAt = rumor.createdAt)
            return NostrEvent(
                id = wrap.id,
                pubKey = wrap.pubKey,
                kind = wrap.kind,
                tags = wrap.tags,
                content = wrap.content,
                sig = wrap.sig,
                createdAt = Instant.fromEpochSeconds(wrap.createdAt),
            )
        }

        val certificateWrap = wrapFrom(
            sender = coordinator,
            kind = DkgRitualEvents.CERTIFICATE,
            tags = DkgRitualEvents.assembleTags(sessionId = sessionId) + baseTags,
            content = "00".repeat(32),
            createdAt = 1_700_000_500L,
        )
        val round1Wrap = wrapFrom(
            sender = member,
            kind = DkgRitualEvents.ROUND_1,
            tags = DkgRitualEvents.assembleTags(sessionId = sessionId) + arrayOf(
                arrayOf("p", deviceHex),
                arrayOf("p", coordHex),
            ),
            content = "11".repeat(32),
            createdAt = 1_700_000_200L,
        )
        val proposalWrap = wrapFrom(
            sender = coordinator,
            kind = DkgRitualEvents.PROPOSAL,
            tags = DkgRitualEvents.assembleTags(
                sessionId = sessionId,
                threshold = 2,
                subject = "androidtest1",
            ) + baseTags,
            content = "",
            createdAt = 1_700_000_100L,
        )

        // Deliver CERTIFICATE and ROUND_1 BEFORE PROPOSAL, matching relay catch-up ordering.
        for (wrap in listOf(certificateWrap, round1Wrap, proposalWrap)) {
            db.nostrDao().storeNostrEvent(
                nostrEvent = wrap,
                relayURL = relayUrl,
                synchronizationRelayURLs = listOf(relayUrl),
                level = 0,
                activeKeyPair = deviceKeys,
            )
        }

        val rooms = db.chatRoomDao().getChatRoomListByUserPublicKey(deviceHex)
        assertEquals(1, rooms.size, "linked device should materialize the NIP-17 DKG room")
        val room = rooms.single()
        assertEquals("androidtest1", room.chatRoom.subject, "subject from late PROPOSAL must name the room")
        assertEquals(
            setOf(deviceHex, coordHex, memberHex),
            room.accountParticipants.map { it.participant.participantPublicKey.lowercase() }.toSet(),
        )

        val certMessage = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id)
            .firstOrNull { it.chatMessage.messageType == ChatMessage.TYPE_DKG_CERTIFICATE }
        assertNotNull(certMessage, "out-of-order CERTIFICATE must be replayed and announced once PROPOSAL lands")
        assertTrue(
            certMessage.chatMessage.content.contains("gathered everyone's confirmations into a certificate"),
            "unexpected certificate content: ${certMessage.chatMessage.content}",
        )
    }
}
