package mobi.giza.compose.extension

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.nostr.RetiredKinds

/**
 * A member's own event of a kind a host claims (giza-library.md, Phase 9c): Mantra's submissions, a
 * member putting a translation in front of the group to take up. The group's signature on one is
 * `HostKind.line`'s (HostKindLinesJvmTest); this is everything else of the kind.
 */
class HostReceivedJvmTest {

    private val database: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = database.close()

    private val room = KeyPair()
    private val roomId = room.pubKey.toHexKey()
    private val member = KeyPair()
    private val memberKey = member.pubKey.toHexKey()

    private val submissionKind = 30512

    private fun signedBy(keyPair: KeyPair, content: String): Event =
        NostrSignerSync(keyPair).signNormal(createdAt = 1_700_000_000, kind = submissionKind, tags = emptyArray(), content = content)

    private suspend fun apply(event: Event, extensions: GizaExtensions, sender: HexKey = memberKey): ChatMessage? =
        ChatMessage.applyInnerEvent(
            database = database,
            groupId = roomId,
            event = event,
            marmotGroupEventId = null,
            marmotInnerEventId = null,
            senderPublicKey = sender,
            isUserMessage = false,
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
            authenticatedSender = sender,
            extensions = extensions,
        )

    /** What the host was handed, as Mantra would file it. */
    private val received = mutableListOf<Triple<String, String, HexKey>>()

    private val documents = GizaExtensions(
        kinds = listOf(
            HostKind(
                kind = submissionKind,
                line = { event, _ -> "The group took up ${event.content}" },
                received = { event, room, sender ->
                    received += Triple(event.content, room.chatRoomId, sender)
                    if (event.content.isBlank()) null else "${sender.take(4)} put ${event.content} to the group"
                },
            ),
        ),
    )

    @Test
    fun `a member's event of a host's kind is the host's to file, and a line in its words`(): Unit = runBlocking {
        val line = assertNotNull(apply(signedBy(member, "chapter 3 in Sepedi"), documents))

        assertEquals(listOf(Triple("chapter 3 in Sepedi", roomId, memberKey)), received)
        assertEquals(ChatMessage.TYPE_HOST_RECEIVED, line.messageType)
        assertEquals("${memberKey.take(4)} put chapter 3 in Sepedi to the group", line.content)
        assertEquals(memberKey, line.senderPublicKey, "from the sender the room authenticated")
        assertTrue(line.messageType in ChatMessage.MEMBERSHIP_TYPES, "a notice, not a bubble")
    }

    @Test
    fun `the group's signature on one is the group's line, and never handed to the host as a member's`(): Unit = runBlocking {
        val line = assertNotNull(apply(signedBy(room, "chapter 3 in Sepedi"), documents))

        assertEquals(ChatMessage.TYPE_GROUP_HOST_SIGNED, line.messageType)
        assertTrue(received.isEmpty())
    }

    @Test
    fun `a host that has no line for one says nothing, having filed it`(): Unit = runBlocking {
        assertNull(apply(signedBy(member, ""), documents))
        assertEquals(1, received.size)
    }

    @Test
    fun `without received, a member's event shows as it always did`(): Unit = runBlocking {
        val linesOnly = GizaExtensions(kinds = listOf(HostKind(kind = submissionKind, line = { _, _ -> "signed" })))

        assertEquals("unsupported", apply(signedBy(member, "chapter 3"), linesOnly)?.messageType)
        assertEquals("unsupported", apply(signedBy(member, "chapter 3"), GizaExtensions.NONE)?.messageType)
    }

    @Test
    fun `a host whose filing throws is read as one with no received, not a failed filing`(): Unit = runBlocking {
        val throwing = GizaExtensions(
            kinds = listOf(HostKind(kind = submissionKind, received = { _, _, _ -> error("the host's store is closed") })),
        )

        // Inside the transaction that files the group's event: a throw here would undo the filing
        // and fail again on every retry, for one line's sake.
        assertEquals("unsupported", apply(signedBy(member, "chapter 3"), throwing)?.messageType)
    }

    @Test
    fun `a host takes no member's event of a retired wallet kind, which the library refuses itself`() {
        val walletKind = RetiredKinds.ANNOUNCEMENTS.first()

        assertFailsWith<IllegalArgumentException> {
            GizaExtensions(kinds = listOf(HostKind(kind = walletKind, received = { _, _, _ -> "taken" })))
        }
        // Signing one itself, and saying the group's signature on one, is still a host's to do.
        GizaExtensions(kinds = listOf(HostKind(kind = walletKind, line = { _, _ -> "signed" })))
    }
}
