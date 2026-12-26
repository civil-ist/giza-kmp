package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.nostr.DisappearingMessages.DAY
import mobi.giza.compose.nostr.DisappearingMessages.HOUR
import mobi.giza.compose.nostr.DisappearingMessages.OFF

/** docs/notes-to-self.md, Phase 1: the pure rules. */
class NotesToSelfTest {

    private val user = KeyPair().pubKey.toHexKey()
    private val alice = KeyPair().pubKey.toHexKey()

    private fun nip17Room(id: String, owner: String = user) =
        ChatRoom(id = id, userPublicKey = owner, subject = null, description = null, mlsGroupState = null)

    @Test
    fun `the notes room is the room of one, the same on every device`() {
        assertEquals(ChatRoom.deriveChatRoomId(setOf(user)), NotesToSelf.roomIdFor(user))
        assertEquals(NotesToSelf.roomIdFor(user), NotesToSelf.roomIdFor(user.uppercase()))
        // Another profile on the same device asks next: the cache must not answer for the first.
        assertEquals(ChatRoom.deriveChatRoomId(setOf(alice)), NotesToSelf.roomIdFor(alice))
        assertEquals(ChatRoom.deriveChatRoomId(setOf(user)), NotesToSelf.roomIdFor(user))
    }

    @Test
    fun `only the owner's room of one is notes`() {
        assertTrue(NotesToSelf.isNotesToSelf(nip17Room(NotesToSelf.roomIdFor(user))))
        assertFalse(NotesToSelf.isNotesToSelf(nip17Room(ChatRoom.deriveChatRoomId(setOf(user, alice)))))
        // Alice's notes room, were it ever on this profile's device, is not this profile's notes.
        assertFalse(NotesToSelf.isNotesToSelf(nip17Room(NotesToSelf.roomIdFor(alice))))
        // A Marmot room is never notes, whatever its id.
        assertFalse(
            NotesToSelf.isNotesToSelf(nip17Room(NotesToSelf.roomIdFor(user)).copy(mlsGroupState = "state"))
        )
    }

    @Test
    fun `a note is addressed to its author, and a conversation to everyone else`() {
        assertEquals(listOf(user), NotesToSelf.receiverKeys(listOf(user), user))
        assertEquals(listOf(user), NotesToSelf.receiverKeys(emptyList(), user))
        assertEquals(listOf(alice), NotesToSelf.receiverKeys(listOf(user, alice), user))
        assertEquals(listOf(alice), NotesToSelf.receiverKeys(listOf(user.uppercase(), alice, alice), user))
    }

    @Test
    fun `notes default to Off, and an override still wins`() {
        assertEquals(OFF, DisappearingMessages.policyFor(null, DAY, isNotesToSelf = true))
        assertEquals(HOUR, DisappearingMessages.policyFor(HOUR, DAY, isNotesToSelf = true))
        assertEquals(DAY, DisappearingMessages.policyFor(null, DAY, isNotesToSelf = false))
    }

    @Test
    fun `the notes room is pinned first and the rest keep their order`() {
        fun room(id: String) = mobi.giza.compose.database.model.intermdiate.LocalChatRoom(chatRoom = nip17Room(id))
        val a = room(ChatRoom.deriveChatRoomId(setOf(user, alice)))
        val b = room("b".repeat(64))
        val notes = room(NotesToSelf.roomIdFor(user))
        assertEquals(listOf(notes, a, b), NotesToSelf.pinnedFirst(listOf(a, b, notes)).toList())
        assertEquals(listOf(a, b), NotesToSelf.pinnedFirst(listOf(a, b)))
    }

    @Test
    fun `a message is saved to notes only where that keeps faith with its sender`() {
        fun can(isOwn: Boolean, expires: Boolean, inNotes: Boolean = false, type: String = "message", content: String = "milk") =
            NotesToSelf.canSaveToNotes(inNotes, type, content, isOwn, expires)

        // The three cases D11 names.
        assertTrue(can(isOwn = true, expires = true), "the user's own words are theirs to keep")
        assertTrue(can(isOwn = false, expires = false), "a message never meant to disappear may be kept")
        assertFalse(can(isOwn = false, expires = true), "keeping it would undo the sender's choice")
        // And what is not a message to save at all.
        assertFalse(can(isOwn = true, expires = false, inNotes = true), "it is a note already")
        assertFalse(can(isOwn = false, expires = false, type = "dkg"), "a ceremony's line is nobody's words")
        assertFalse(can(isOwn = true, expires = false, content = " "))
    }
}
