package mobi.giza.compose.extension

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.text.ProposedEvent

/**
 * A host's words for the kinds it claims (docs/giza-library.md, Phase 8): how a proposal of one is
 * said to the member asked to sign it, and the room's line when the group's signature on one
 * arrives. Curare's curated lists are the first to need both.
 */
class HostKindLinesJvmTest {

    private val database: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = database.close()

    /** The room's own key: its public half is the room's id, as for a derived room. */
    private val room = KeyPair()
    private val roomId = room.pubKey.toHexKey()
    private val member = KeyPair()

    private fun signedBy(keyPair: KeyPair, kind: Int, content: String, createdAt: Long = 1_700_000_000): Event =
        NostrSignerSync(keyPair).signNormal(createdAt = createdAt, kind = kind, tags = emptyArray(), content = content)

    private suspend fun apply(event: Event, extensions: GizaExtensions): ChatMessage? = ChatMessage.applyInnerEvent(
        database = database,
        groupId = roomId,
        event = event,
        marmotGroupEventId = null,
        marmotInnerEventId = null,
        senderPublicKey = member.pubKey.toHexKey(),
        isUserMessage = false,
        createdAt = Instant.fromEpochSeconds(1_700_000_000),
        groupSignedEventId = event.id,
        extensions = extensions,
    )

    private val schemaKind = 31888

    /** The room a filed `GroupSignedEvent` hangs off, and the profile and event the room hangs off. */
    private suspend fun seedRoom() {
        val nostrEventId = "c".repeat(64)
        val memberKey = member.pubKey.toHexKey()
        database.nostrEventDao().upsert(
            NostrEvent(id = nostrEventId, pubKey = memberKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        database.profileDao().upsert(Profile(publicKey = memberKey, userName = "member", nostrEventId = nostrEventId))
        database.chatRoomDao().upsert(ChatRoom(id = roomId, userPublicKey = memberKey, subject = "Lists", description = SharedKeyDerivation.describe("Admins"), mlsGroupState = null))
    }

    /** Names the list by what the group already signed in the room: the host reads it, not the library. */
    private val lists = GizaExtensions(
        kinds = listOf(
            HostKind(
                kind = schemaKind,
                describe = { event -> ProposedEvent.Summary(label = "List", detail = event.content) },
                line = { event, room ->
                    val before = room.signedEvents(schemaKind).count { it.id != event.id }
                    if (event.content.isBlank()) null else "The group signed list ${event.content}, its ${before + 1} in ${room.chatRoomId.take(4)}"
                },
            ),
        ),
    )

    @Test
    fun `an event of a host's kind the room signed is a line in the host's words`(): Unit = runBlocking {
        seedRoom()
        database.groupSignedEventDao().upsert(GroupSignedEvent.fromEvent(signedBy(room, schemaKind, "Books", 1_699_999_000), chatRoomId = roomId))
        val schema = signedBy(room, schemaKind, "Films")

        val line = assertNotNull(apply(schema, lists))

        assertEquals(ChatMessage.TYPE_GROUP_HOST_SIGNED, line.messageType)
        assertEquals("The group signed list Films, its 2 in ${roomId.take(4)}", line.content)
        assertTrue(line.messageType in ChatMessage.GROUP_IDENTITY_TYPES, "a system line, not a bubble")
    }

    @Test
    fun `a member's own event of a host's kind is never the group's line`(): Unit = runBlocking {
        assertEquals("unsupported", apply(signedBy(member, schemaKind, "Films"), lists)?.messageType)
    }

    @Test
    fun `one claiming the room's key without its signature is never the group's line`(): Unit = runBlocking {
        val forged = signedBy(member, schemaKind, "Films").let {
            Event(it.id, roomId, it.createdAt, it.kind, it.tags, it.content, it.sig)
        }

        assertEquals("unsupported", apply(forged, lists)?.messageType)
    }

    @Test
    fun `a member's event of a kind the host claims is read as the library always read it`(): Unit = runBlocking {
        val walletKind = RetiredKinds.ANNOUNCEMENTS.first()
        val claimed = GizaExtensions(
            kinds = listOf(HostKind(kind = walletKind, line = { _, _ -> "The group's own wallet" })),
        )
        val membersOwn = signedBy(member, walletKind, "")

        val asBefore = apply(membersOwn, GizaExtensions.NONE)?.messageType
        assertNotEquals("unsupported", asBefore)
        assertEquals(asBefore, apply(membersOwn, claimed)?.messageType)
        assertEquals(ChatMessage.TYPE_GROUP_HOST_SIGNED, apply(signedBy(room, walletKind, ""), claimed)?.messageType)
    }

    @Test
    fun `a host's words for a proposal are cleaned and cut like the library's`() {
        val loud = GizaExtensions(
            kinds = listOf(
                HostKind(
                    kind = schemaKind,
                    describe = { event -> ProposedEvent.Summary(label = "Li\u202Est\n", detail = event.content) },
                ),
            ),
        )

        val summary = ProposedEvent.summarize(signedBy(room, schemaKind, "\u202E" + "x".repeat(1_000)), extensions = loud)

        assertEquals("List", summary.label)
        assertEquals("x".repeat(240), summary.detail)
        val blank = GizaExtensions(kinds = listOf(HostKind(kind = schemaKind, describe = { ProposedEvent.Summary(" ", "") })))
        assertEquals("Event of kind $schemaKind", ProposedEvent.summarize(signedBy(room, schemaKind, ""), extensions = blank).label)
    }

    @Test
    fun `a host whose words throw is said in the library's, not a crash`() {
        val throwing = GizaExtensions(
            kinds = listOf(HostKind(kind = schemaKind, describe = { error("the host's schema did not parse") })),
        )
        val event = signedBy(room, schemaKind, "Films")

        assertEquals(
            ProposedEvent.summarize(event, extensions = GizaExtensions.NONE),
            ProposedEvent.summarize(event, extensions = throwing),
        )
        val walletKind = RetiredKinds.WALLET.first()
        val throwingWallet = GizaExtensions(kinds = listOf(HostKind(kind = walletKind, describe = { error("bad") })))
        assertEquals(ProposedEvent.WALLET, ProposedEvent.summarize(signedBy(room, walletKind, ""), extensions = throwingWallet))
    }

    @Test
    fun `a host whose line throws is read as one with no line, not a failed filing`(): Unit = runBlocking {
        val throwing = GizaExtensions(
            kinds = listOf(HostKind(kind = schemaKind, line = { _, _ -> error("the host's schema did not parse") })),
        )

        assertEquals("unsupported", apply(signedBy(room, schemaKind, "Films"), throwing)?.messageType)
    }

    @Test
    fun `a host that has no line for one says nothing`(): Unit = runBlocking {
        assertNull(apply(signedBy(room, schemaKind, ""), lists))
    }

    @Test
    fun `without a host's line it shows as it always did`(): Unit = runBlocking {
        assertEquals("unsupported", apply(signedBy(room, schemaKind, "Films"), GizaExtensions.NONE)?.messageType)
        val claimedWithoutLine = GizaExtensions(kinds = listOf(HostKind(kind = schemaKind)))
        assertEquals("unsupported", apply(signedBy(room, schemaKind, "Films"), claimedWithoutLine)?.messageType)
    }

    @Test
    fun `a proposal of a host's kind is said in the host's words`() {
        val summary = ProposedEvent.summarize(signedBy(room, schemaKind, "Films"), extensions = lists)

        assertEquals(ProposedEvent.Summary(label = "List", detail = "Films"), summary)
        assertEquals("Event of kind $schemaKind", ProposedEvent.summarize(signedBy(room, schemaKind, "Films"), extensions = GizaExtensions.NONE).label)
    }

    @Test
    fun `a retired wallet kind a host signs itself is said in the host's words, not refused`() {
        val walletKind = RetiredKinds.WALLET.first()
        val wallet = GizaExtensions(
            kinds = listOf(HostKind(kind = walletKind, describe = { ProposedEvent.Summary("Wallet", "Curare's own") })),
        )

        assertEquals(ProposedEvent.WALLET, ProposedEvent.summarize(signedBy(room, walletKind, ""), extensions = GizaExtensions.NONE))
        assertEquals("Wallet", ProposedEvent.summarize(signedBy(room, walletKind, ""), extensions = wallet).label)
    }
}
