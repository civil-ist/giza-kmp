package mobi.giza.compose.database.model

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase

/**
 * What the transcript does with a profile or a post the group signed as itself.
 *
 * `applyInnerEvent` is reached three ways -- a rumor arriving in the room, a
 * signing session completing, a chronicle page -- and these are signed the way a
 * completed session's are: by the key whose public half is the room's id.
 * docs/group-nostr-profile-and-posts.md.
 */
class GroupStatementApplyJvmTest {

    private val database: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = database.close()

    /** The room's own key: its public half is the room's id, as for a derived room. */
    private val room = KeyPair()
    private val roomId = room.pubKey.toHexKey()
    private val member = KeyPair()

    private fun signedBy(keyPair: KeyPair, kind: Int, content: String): Event =
        NostrSignerSync(keyPair).signNormal(
            createdAt = 1_700_000_000,
            kind = kind,
            tags = emptyArray(),
            content = content,
        )

    private suspend fun apply(event: Event): ChatMessage? = ChatMessage.applyInnerEvent(
        database = database,
        groupId = roomId,
        event = event,
        marmotGroupEventId = null,
        marmotInnerEventId = null,
        senderPublicKey = member.pubKey.toHexKey(),
        isUserMessage = false,
        createdAt = Instant.fromEpochSeconds(1_700_000_000),
        groupSignedEventId = event.id,
    )

    @Test
    fun `a profile the room signed is no line`(): Unit = runBlocking {
        val profile = signedBy(room, MetadataEvent.KIND, """{"name":"Translation collective"}""")

        assertNull(apply(profile))
    }

    @Test
    fun `a post the room signed is a raw bubble`(): Unit = runBlocking {
        val post = signedBy(room, TextNoteEvent.KIND, "We meet on Thursday")

        assertEquals("unsupported", apply(post)?.messageType)
    }

    @Test
    fun `a member's own post is a raw bubble`(): Unit = runBlocking {
        val post = signedBy(member, TextNoteEvent.KIND, "We meet on Thursday")

        assertEquals("unsupported", apply(post)?.messageType)
    }

    @Test
    fun `lines older builds wrote for the group's profile and posts stay system lines`() {
        listOf("groupProfileSigned", "groupPostSigned").forEach { type ->
            assertTrue(type in ChatMessage.GROUP_IDENTITY_TYPES, type)
        }
    }
}
