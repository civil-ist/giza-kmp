package mobi.giza.compose.nostr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.ui.emoji.EmojiCatalog

class ChatRepliesTest {

    private val aliceHex = "a".repeat(64)
    private val bobHex = "b".repeat(64)
    private val targetHex = "1".repeat(64)
    private val rootHex = "2".repeat(64)

    private fun message(
        id: Long = 1L,
        sender: String = aliceHex,
        isUserMessage: Boolean = false,
        content: String = "hello",
        innerId: String? = "c".repeat(64),
        payloadId: String? = null,
        replyToEventId: String? = null,
        replyToMessageId: Long? = null,
        threadRootEventId: String? = null,
        messageType: String = ChatMessage.TYPE_MESSAGE,
        createdAtEpochSec: Long = 1_700_000_000L,
    ): ChatMessage = ChatMessage(
        id = id,
        senderPublicKey = sender,
        isUserMessage = isUserMessage,
        giftWrapPayloadId = payloadId,
        marmotGroupEventId = null,
        marmotInnerEventId = innerId,
        chatRoomId = "r".repeat(64),
        replyToMessageId = replyToMessageId,
        replyToEventId = replyToEventId,
        threadRootEventId = threadRootEventId,
        content = content,
        messageType = messageType,
        createdAt = Instant.fromEpochSeconds(createdAtEpochSec),
    )

    @Test
    fun `assembleReplyTags emits normalized NIP-10 reply tag only for valid 64-hex ids`() {
        val tags = ChatReplies.assembleReplyTags(targetHex.uppercase())
        assertEquals(1, tags.size)
        assertEquals(listOf("e", targetHex, "", "reply"), tags.single().toList())

        assertTrue(ChatReplies.assembleReplyTags(null).isEmpty())
        assertTrue(ChatReplies.assembleReplyTags("not-hex").isEmpty())
    }

    @Test
    fun `extractReplyTargetEventId distinguishes reply markers root markers and unmarked tags`() {
        val explicitReply = arrayOf(
            arrayOf("e", rootHex, "", "root"),
            arrayOf("e", targetHex.uppercase(), "", "reply"),
        )
        assertEquals(targetHex, ChatReplies.extractReplyTargetEventId(explicitReply, allowUnmarked = false))
        assertEquals(targetHex, ChatReplies.extractReplyTargetEventId(explicitReply, allowUnmarked = true))

        val rootOnly = arrayOf(
            arrayOf("e", rootHex, "", "root"),
            arrayOf("e", targetHex),
        )
        assertNull(ChatReplies.extractReplyTargetEventId(rootOnly, allowUnmarked = false))
        assertNull(ChatReplies.extractReplyTargetEventId(rootOnly, allowUnmarked = true))

        val unmarkedOnly = arrayOf(arrayOf("e", targetHex.uppercase()))
        assertNull(ChatReplies.extractReplyTargetEventId(unmarkedOnly, allowUnmarked = false))
        assertEquals(targetHex, ChatReplies.extractReplyTargetEventId(unmarkedOnly, allowUnmarked = true))

        val malformed = arrayOf(arrayOf("e", "short", "", "reply"))
        assertNull(ChatReplies.extractReplyTargetEventId(malformed, allowUnmarked = true))
    }

    @Test
    fun `canReplyInline allows standard messages with protocol ids and blocks group DMs`() {
        assertTrue(ChatReplies.canReplyInline(message(innerId = targetHex)))
        assertTrue(ChatReplies.canReplyInline(message(innerId = null, payloadId = targetHex)))
        assertFalse(ChatReplies.canReplyInline(message(innerId = null, payloadId = null)))
        assertFalse(
            ChatReplies.canReplyInline(
                message(innerId = targetHex, messageType = ChatMessage.TYPE_DIRECT_MESSAGE)
            )
        )
    }

    @Test
    fun `formatQuotePreview resolves mentions collapses whitespace and truncates`() {
        val npubToken = ChatMentions.formatMentionToken(bobHex)
        val preview = ChatReplies.formatQuotePreview(
            content = "  Hey   $npubToken\ncheck   this  ",
            resolveName = { if (it.equals(bobHex, ignoreCase = true)) "Bob" else "unknown" },
            maxChars = 14,
        )
        assertEquals("Hey @Bob chec…", preview)
    }

    @Test
    fun `isGroupedContinuation groups same sender within 5 minutes unless broken by reply side or thread`() {
        val older = message(id = 1, sender = aliceHex, createdAtEpochSec = 1000)
        assertTrue(
            ChatReplies.isGroupedContinuation(
                current = message(id = 2, sender = aliceHex.uppercase(), createdAtEpochSec = 1300),
                previousOlder = older,
            )
        )
        assertFalse(
            ChatReplies.isGroupedContinuation(
                current = message(id = 2, sender = aliceHex, createdAtEpochSec = 1301),
                previousOlder = older,
            )
        )
        assertFalse(
            ChatReplies.isGroupedContinuation(
                current = message(id = 2, sender = aliceHex, isUserMessage = true, createdAtEpochSec = 1100),
                previousOlder = older,
            )
        )
        assertFalse(
            ChatReplies.isGroupedContinuation(
                current = message(id = 2, sender = aliceHex, replyToEventId = targetHex, createdAtEpochSec = 1100),
                previousOlder = older,
            )
        )
        val olderQuoted = message(id = 1, sender = aliceHex, replyToEventId = targetHex, createdAtEpochSec = 1000)
        assertFalse(
            ChatReplies.isGroupedContinuation(
                current = message(id = 2, sender = aliceHex, createdAtEpochSec = 1100),
                previousOlder = olderQuoted,
            )
        )
        val olderQuotedByRowId = message(id = 1, sender = aliceHex, replyToMessageId = 99L, createdAtEpochSec = 1000)
        assertFalse(
            ChatReplies.isGroupedContinuation(
                current = message(id = 2, sender = aliceHex, createdAtEpochSec = 1100),
                previousOlder = olderQuotedByRowId,
            )
        )
        assertFalse(
            ChatReplies.isGroupedContinuation(
                current = message(id = 2, sender = aliceHex, threadRootEventId = rootHex, createdAtEpochSec = 1100),
                previousOlder = older,
            )
        )
        assertFalse(
            ChatReplies.isGroupedContinuation(
                current = message(id = 2, sender = bobHex, createdAtEpochSec = 1100),
                previousOlder = older,
            )
        )
    }

    @Test
    fun `matchesSearchQuery matches body resolved mention name and sender display name`() {
        val npubToken = ChatMentions.formatMentionToken(bobHex)
        val item = LocalChatMessage(
            chatMessage = message(sender = aliceHex, content = "ping $npubToken on relay"),
            profile = Profile(publicKey = aliceHex, displayName = "Alice", nostrEventId = "0".repeat(64)),
        )
        val resolver: (String) -> String = { if (it == bobHex) "Bobby" else "Alice" }
        assertTrue(ChatReplies.matchesSearchQuery(item, "RELAY", resolver))
        assertTrue(ChatReplies.matchesSearchQuery(item, "@bobby", resolver))
        assertTrue(ChatReplies.matchesSearchQuery(item, "ali", resolver))
        assertFalse(ChatReplies.matchesSearchQuery(item, "   ", resolver))
        assertFalse(ChatReplies.matchesSearchQuery(item, "missing", resolver))
    }

    @Test
    fun `EmojiCatalog search deduplicates before limiting and shortcode query handles boundaries`() {
        assertTrue(EmojiCatalog.search("", limit = 10).isEmpty())
        val faceMatches = EmojiCatalog.search("face", limit = 8)
        assertEquals(8, faceMatches.size)
        assertEquals(8, faceMatches.map { ChatReactions.emojiKey(it.emoji) }.distinct().size)

        assertNull(EmojiCatalog.activeShortcodeQuery(":a", cursor = 2))
        assertNull(EmojiCatalog.activeShortcodeQuery("foo:smile", cursor = 9))

        val active = assertNotNull(EmojiCatalog.activeShortcodeQuery("hi :roc", cursor = 7))
        assertEquals(3, active.startIndex)
        assertEquals(7, active.endIndexExclusive)
        assertEquals("roc", active.query)

        val candidates = EmojiCatalog.searchShortcodes(active.query, limit = 8)
        assertTrue(candidates.any { it.emoji == "🚀" })

        val midToken = assertNotNull(EmojiCatalog.activeShortcodeQuery("hi :rocket", cursor = 7))
        assertEquals("roc", midToken.query)
        assertEquals(3, midToken.startIndex)
        assertEquals(10, midToken.endIndexExclusive)

        val closedMidToken = assertNotNull(EmojiCatalog.activeShortcodeQuery("hi :rocket:", cursor = 7))
        assertEquals("roc", closedMidToken.query)
        assertEquals(11, closedMidToken.endIndexExclusive)
    }

    @Test
    fun `search matches notice runs keeps chronological cursor and steps cleanly`() {
        val newestMsg = LocalChatMessage(chatMessage = message(id = 10L, content = "deploy check ok", createdAtEpochSec = 300), profile = null)
        val runLatest = LocalChatMessage(chatMessage = message(id = 8L, content = "retry check", createdAtEpochSec = 250, messageType = ChatMessage.TYPE_AGENT_PROGRESS), profile = null)
        val runEarlier = LocalChatMessage(chatMessage = message(id = 7L, content = "initial check", createdAtEpochSec = 200, messageType = ChatMessage.TYPE_AGENT_PROGRESS), profile = null)
        val oldestMsg = LocalChatMessage(chatMessage = message(id = 5L, content = "start check", createdAtEpochSec = 100), profile = null)

        val entries = listOf(
            AgentNotices.TranscriptDisplayEntry.Single(newestMsg),
            AgentNotices.TranscriptDisplayEntry.AgentNoticeRun(latest = runLatest, earlier = listOf(runEarlier)),
            AgentNotices.TranscriptDisplayEntry.Single(oldestMsg),
        )
        val matches = ChatReplies.findSearchMatches(entries, "check") { "Alice" }
        assertEquals(listOf(5L, 7L, 8L, 10L), matches.map { it.messageId })
        assertFalse(matches[0].insideEarlierNoticeRun)
        assertTrue(matches[1].insideEarlierNoticeRun)
        assertFalse(matches[2].insideEarlierNoticeRun)

        // Default anchor picks newest (10L), stepping Previous goes older (8L), anchored survives new arrival.
        assertEquals(3, ChatReplies.resolveSearchMatchIndex(matches, null))
        val prevIdx = ChatReplies.stepSearchMatch(matches, 3, delta = -1)
        assertEquals(2, prevIdx)
        val nextIdx = ChatReplies.stepSearchMatch(matches, prevIdx, delta = +1)
        assertEquals(3, nextIdx)

        val arrivalNewest = LocalChatMessage(chatMessage = message(id = 11L, content = "new check", createdAtEpochSec = 400), profile = null)
        val updatedEntries = listOf(AgentNotices.TranscriptDisplayEntry.Single(arrivalNewest)) + entries
        val updatedMatches = ChatReplies.findSearchMatches(updatedEntries, "check") { "Alice" }
        assertEquals(2, ChatReplies.resolveSearchMatchIndex(updatedMatches, anchoredMessageId = 8L))
    }

    @Test
    fun `countUnreadSinceBaseline handles notice runs deletions and backfill`() {
        val m1 = LocalChatMessage(chatMessage = message(id = 1L, createdAtEpochSec = 100), profile = null)
        val m2 = LocalChatMessage(chatMessage = message(id = 2L, createdAtEpochSec = 200), profile = null)
        val baselineIds = setOf(10L, 20L)
        val floor = 20L

        val newerNotice1 = LocalChatMessage(chatMessage = message(id = 30L, createdAtEpochSec = 210, messageType = ChatMessage.TYPE_AGENT_PROGRESS), profile = null)
        val newerNotice2 = LocalChatMessage(chatMessage = message(id = 40L, createdAtEpochSec = 220, messageType = ChatMessage.TYPE_AGENT_PROGRESS), profile = null)
        // An older page of history, filed before the reader scrolled up: a lower id.
        val olderPage = LocalChatMessage(chatMessage = message(id = 5L, createdAtEpochSec = 50), profile = null)

        // Even if baseline m2 expires/leaves the list and an older page loads, only 30 and 40 count.
        val visible = listOf(newerNotice2, newerNotice1, m1.copy(chatMessage = m1.chatMessage.copy(id = 10L)), olderPage)
        assertEquals(2, ChatReplies.countUnreadSinceBaseline(visible, baselineIds, floor))
    }

    /**
     * A message that arrives late is dated when it was sent, so it lands above the reader with an
     * older time than anything they have seen -- and is still new to them (docs/message-timestamps.md, F6).
     */
    @Test
    fun `countUnreadSinceBaseline counts a late arrival dated before the baseline`() {
        val seen = LocalChatMessage(chatMessage = message(id = 10L, createdAtEpochSec = 1_000), profile = null)
        val late = LocalChatMessage(chatMessage = message(id = 11L, createdAtEpochSec = 400), profile = null)

        assertEquals(1, ChatReplies.countUnreadSinceBaseline(listOf(late, seen), setOf(10L), baselineNewestId = 10L))
    }
}
