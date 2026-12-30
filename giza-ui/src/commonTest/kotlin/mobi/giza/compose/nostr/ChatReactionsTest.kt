package mobi.giza.compose.nostr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.ui.emoji.EmojiCatalog

class ChatReactionsTest {

    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val carol = "c".repeat(64)
    private val targetId = "1".repeat(64)

    @Test
    fun `normalizeContentOrNull maps nip25 plus and minus and rejects invalid input`() {
        assertEquals("❤️", ChatReactions.normalizeContentOrNull("+"))
        assertEquals("👎", ChatReactions.normalizeContentOrNull(" - "))
        assertEquals("🔥", ChatReactions.normalizeContentOrNull(" 🔥 "))
        assertNull(ChatReactions.normalizeContentOrNull(""))
        assertNull(ChatReactions.normalizeContentOrNull("   "))
        assertNull(ChatReactions.normalizeContentOrNull("hi\nthere"))
        assertNull(ChatReactions.normalizeContentOrNull("a".repeat(ChatReactions.MAX_REACTION_LENGTH + 1)))
    }

    @Test
    fun `emojiKey collapses variation selectors`() {
        assertEquals(ChatReactions.emojiKey("❤️"), ChatReactions.emojiKey("❤"))
        assertEquals(ChatReactions.emojiKey("☀️"), ChatReactions.emojiKey("☀"))
    }

    @Test
    fun `extractTargetEventId uses last valid hex e tag`() {
        val first = "2".repeat(64)
        val second = "AB".repeat(32)
        val tags = arrayOf(
            arrayOf("e", first),
            arrayOf("e", second),
            arrayOf("e", "not-hex"),
            arrayOf("p", alice),
        )
        assertEquals(second.lowercase(), ChatReactions.extractTargetEventId(tags))
    }

    @Test
    fun `extractDeletedEventIds collects all valid hex e tags lowercased`() {
        val id1 = "AA".repeat(32)
        val id2 = "BB".repeat(32)
        val tags = arrayOf(
            arrayOf("e", id1),
            arrayOf("e", "bad"),
            arrayOf("e", id2),
            arrayOf("k", "7"),
        )
        assertEquals(setOf(id1.lowercase(), id2.lowercase()), ChatReactions.extractDeletedEventIds(tags))
    }

    @Test
    fun `assembleNip17ReactionTags preserves all receiver p tags`() {
        val receivers = listOf(arrayOf("p", alice), arrayOf("p", bob, "wss://relay.example"))
        val tags = ChatReactions.assembleNip17ReactionTags(receivers, targetId, 14)
        assertEquals(4, tags.size)
        assertEquals(listOf("p", alice), tags[0].toList())
        assertEquals(listOf("p", bob, "wss://relay.example"), tags[1].toList())
        assertEquals(listOf("e", targetId), tags[2].toList())
        assertEquals(listOf("k", "14"), tags[3].toList())
    }

    @Test
    fun `targetEventIdFor allows ordinary messages and excludes system and direct messages`() {
        val base = ChatMessage(
            senderPublicKey = alice,
            isUserMessage = true,
            giftWrapPayloadId = null,
            marmotGroupEventId = null,
            marmotInnerEventId = targetId,
            chatRoomId = "room",
            content = "hello",
            messageType = ChatMessage.TYPE_MESSAGE,
            createdAt = kotlin.time.Clock.System.now(),
        )
        assertEquals(targetId, ChatReactions.targetEventIdFor(base))
        assertNull(ChatReactions.targetEventIdFor(base.copy(messageType = ChatMessage.TYPE_DIRECT_MESSAGE)))
        assertNull(ChatReactions.targetEventIdFor(base.copy(messageType = ChatMessage.TYPE_DKG_STARTED)))
        assertNull(ChatReactions.targetEventIdFor(base.copy(marmotInnerEventId = null, giftWrapPayloadId = null)))
    }

    @Test
    fun `tallyReactions deduplicates per reactor and emoji variant and sorts correctly`() {
        val t0 = Instant.fromEpochSeconds(100)
        val entries = listOf(
            ChatReactions.ReactionEntry("e1".repeat(32), targetId, alice, "❤️", t0),
            ChatReactions.ReactionEntry("e2".repeat(32), targetId, alice.uppercase(), "❤", t0),
            ChatReactions.ReactionEntry("e3".repeat(32), targetId, bob, "🔥", t0),
            ChatReactions.ReactionEntry("e4".repeat(32), targetId, carol, "🔥", t0),
            ChatReactions.ReactionEntry("e5".repeat(32), targetId, alice, "👍", t0),
        )
        val tallies = ChatReactions.tallyReactions(entries, viewerPublicKey = alice)
        assertEquals(3, tallies.size)
        assertEquals(ChatReactions.ReactionTally("🔥", 2, false), tallies[0])
        assertEquals(ChatReactions.ReactionTally("❤️", 1, true), tallies[1])
        assertEquals(ChatReactions.ReactionTally("👍", 1, true), tallies[2])
    }

    @Test
    fun `buildPills caps visible pills and builds overflow pill`() {
        val tallies = listOf(
            ChatReactions.ReactionTally("❤️", 4, false),
            ChatReactions.ReactionTally("🔥", 3, false),
            ChatReactions.ReactionTally("👍", 2, false),
            ChatReactions.ReactionTally("😂", 2, false),
            ChatReactions.ReactionTally("😮", 1, true),
            ChatReactions.ReactionTally("😢", 1, false),
        )
        val pills = ChatReactions.buildPills(tallies, maxVisible = 4)
        assertEquals(5, pills.size)
        val overflow = pills.last()
        assertNull(overflow.emoji)
        assertEquals(2, overflow.count)
        assertEquals(2, overflow.omittedTypes)
        assertEquals(true, overflow.selected)
    }

    @Test
    fun `recordRecentEmoji prepends, deduplicates variation selectors, and caps list`() {
        val updated = ChatReactions.recordRecentEmoji(
            existing = listOf("❤", "🔥", "👍"),
            picked = "❤️",
            limit = 2,
        )
        assertEquals(listOf("❤️", "🔥"), updated)
    }

    @Test
    fun `emoji catalog searches names and keywords with ranking`() {
        val results = EmojiCatalog.search("rocket")
        assertEquals("🚀", results.first().emoji)
        assertEquals(emptyList(), EmojiCatalog.search("   "))
    }
}
