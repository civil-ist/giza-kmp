package mobi.giza.compose.database.model

import mobi.giza.compose.nostr.RetiredKinds

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents

/**
 * A key ceremony's or a signing session's message, arriving in a Marmot room,
 * is recognised as one before anything that shares its kind number.
 *
 * 30310-30312 are both ceremony kinds and nip30303 document kinds. Round 1 of a
 * subgroup's ceremony (30312, hex content) was read as a document submission,
 * failed to parse, and reached the parent's chat as a bubble of raw hex on every
 * other admin's device -- docs/ceremony-creation.md, finding F11.
 */
class ProtocolKindDispatchJvmTest {

    private val database: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = database.close()

    private val self = KeyPair()
    private val senderSigner = NostrSignerSync(KeyPair())
    private val sender = senderSigner.pubKey
    private val chatRoomId = "639f".repeat(16)

    private var next = 0

    /** A kind:445 this device has stored, carrying one inner event of [kind]. */
    private suspend fun arrive(kind: Kind, content: String): Pair<GroupEvent, ChatMessage?> = arrive(
        Event(
            id = "%064x".format(2000 + next),
            pubKey = sender,
            createdAt = 1,
            kind = kind,
            tags = DkgRitualEvents.assembleTags(sessionId = "5e55".repeat(16)),
            content = content,
            sig = "",
        )
    )

    /** A kind:445 this device has stored, carrying [inner]. */
    private suspend fun arrive(inner: Event): Pair<GroupEvent, ChatMessage?> {
        val n = next++
        val groupEventId = "%064x".format(1000 + n)

        database.nostrEventDao().upsert(
            NostrEvent(
                id = groupEventId,
                pubKey = sender,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", chatRoomId)),
                content = "ciphertext",
                sig = "0".repeat(128),
            )
        )
        database.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = groupEventId,
                userPublicKey = self.pubKey.toHexKey(),
                publicKey = sender,
                chatRoomId = chatRoomId,
                signature = "0".repeat(128),
                encryptedContent = "ciphertext",
                expiresAt = null,
                createdAt = Instant.fromEpochSeconds(1),
            )
        )

        val groupEvent = GroupEvent(
            id = groupEventId,
            pubKey = sender,
            createdAt = 1,
            tags = arrayOf(arrayOf("h", chatRoomId)),
            content = "ciphertext",
            sig = "0".repeat(128),
        )
        val line = ChatMessage.fromGroupEventResult(
            database = database,
            activeKeyPair = self,
            groupEvent = groupEvent,
            groupEventResult = GroupEventResult.ApplicationMessage(
                groupId = chatRoomId,
                innerEventJson = inner.toJson(),
                senderLeafIndex = 1,
                epoch = 1,
            ),
            senderIdentity = sender,
        )

        return groupEvent to line
    }

    // What a round-1 message actually carries: a ChillDKG pmsg1, hex encoded.
    // Its leading zero is what made it unparseable as an event.
    private val round1Content = "024f99efa68cafafd766eec95ad940cd096a5f1a7b42d14132121ad7d2dc310d03"

    @Test
    fun `a ceremony message writes no chat line, whatever shares its number`(): Unit = runBlocking {
        DkgRitualEvents.ALL.forEach { kind ->
            val (groupEvent, line) = arrive(kind, content = round1Content)

            assertNull(line, "kind $kind is the ceremony's, and writes no line of its own")
            assertNull(
                database.chatMessageDao().getChatMessagesByMarmotGroupEventId(groupEvent.id),
                "and nothing is filed in its place",
            )
        }

        assertEquals(
            DkgRitualEvents.ALL,
            database.marmotInnerEventDao()
                .getByChatRoomAndKinds(chatRoomId, DkgRitualEvents.ALL.toList())
                .map { it.kind }
                .toSet(),
            "every one is still stored, so a ceremony can replay what arrived before its proposal",
        )
    }

    /**
     * A direct message's envelope shares 30330 with a signing session's decline.
     *
     * Treating every 30330 as a decline -- which is what recognising protocol
     * kinds first did at first -- dropped every direct message in a
     * current-profile room before it was opened. What tells the two apart is
     * what the event carries.
     */
    @Test
    fun `a direct message envelope is opened, not taken for a decline`(): Unit = runBlocking {
        val wrap = MarmotDirectMessage.wrap(
            signer = senderSigner,
            recipientPublicKey = self.pubKey.toHexKey(),
            kind = ChatMessageEvent.KIND,
            createdAt = 1,
            tags = arrayOf(PTag.assemble(self.pubKey.toHexKey(), null)),
            content = "the vote is at six",
        )
        val envelope = MarmotDirectMessage.envelope(sender, self.pubKey.toHexKey(), wrap, createdAt = 1)
        assertEquals(FrostSigningEvents.DECLINE, envelope.kind, "the collision this test exists for")

        val (_, line) = arrive(Event.fromJson(envelope.toJson()))

        val opened = assertNotNull(line, "the envelope must reach the direct-message path")
        assertTrue(opened.content.contains("the vote is at six"), "and be opened: ${opened.content}")
    }

    @Test
    fun `a signing message writes no chat line`(): Unit = runBlocking {
        FrostSigningEvents.ALL.forEach { kind ->
            val (_, line) = arrive(kind, content = "{}")
            assertNull(line, "kind $kind is a signing session's")
        }

        assertTrue(
            database.chatMessageDao().getChatMessagesByChatRoomId(chatRoomId).isEmpty(),
            "and the room's transcript is untouched",
        )
    }

    /**
     * Bennu's wallets reach a room Giza shares with Bennu members, and Giza takes no part
     * in them (docs/giza-wallet-removal.md, Phase 1). None of their kinds is ever a
     * raw-JSON bubble: the three that announce a wallet are at most a line saying so, and
     * the rest of the traffic is nothing.
     */
    @Test
    fun `no retired wallet kind is a raw bubble`(): Unit = runBlocking {
        (RetiredKinds.WALLET + RetiredKinds.GROUP_LIGHTNING).forEach { kind ->
            val (_, line) = arrive(kind, content = """{"wallet":"w"}""")
            assertTrue(line?.messageType != "unsupported", "kind $kind is a wallet's, not an unknown kind")
        }
    }

    /**
     * What announces a Bennu wallet -- a group wallet, a member's guarded wallet, a
     * Lightning wallet -- is one line saying Giza takes no part. Nothing else of a
     * wallet is a line at all.
     */
    @Test
    fun `a wallet announcement is one line saying Giza takes no part`(): Unit = runBlocking {
        RetiredKinds.ANNOUNCEMENTS.forEach { kind ->
            val (_, line) = arrive(kind, content = """{"wallet":"w"}""")
            assertEquals(ChatMessage.TYPE_WALLET_NOT_TAKEN_PART_IN, line?.messageType, "kind $kind")
            assertTrue(line!!.messageType in ChatMessage.GROUP_IDENTITY_TYPES, "a system line, not a bubble")
        }
        (RetiredKinds.WALLET + RetiredKinds.GROUP_LIGHTNING - RetiredKinds.ANNOUNCEMENTS - RetiredKinds.TRANSACTION_PROPOSAL).forEach { kind ->
            val (_, line) = arrive(kind, content = """{"wallet":"w"}""")
            assertEquals(null, line, "kind $kind is no line")
        }
    }

    @Test
    fun `a deletion request writes no chat line`(): Unit = runBlocking {
        val (_, line) = arrive(
            Event(
                id = "fd".repeat(32),
                pubKey = sender,
                createdAt = 1,
                kind = DeletionRequestEvent.KIND,
                tags = arrayOf(arrayOf("e", "fc".repeat(32))),
                content = "",
                sig = "",
            )
        )
        assertNull(line, "kind ${DeletionRequestEvent.KIND} is a deletion request, not a chat bubble")
    }
}
