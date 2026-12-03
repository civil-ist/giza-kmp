package mobi.giza.compose.nostr

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.ui.composable.insertMentionIntoComposer
import mobi.giza.compose.ui.composable.mentionAutoResolveInputTransformation
import mobi.giza.compose.ui.composable.removeMentionFromComposer
import mobi.giza.compose.ui.composable.widgets.chat.formatChatContentWithMentions
import mobi.giza.compose.ui.composable.widgets.chat.formatChatMessageForClipboard
import mobi.giza.compose.ui.composable.widgets.chat.mentionSpanStyle

class ChatMentionsJvmTest {

    private val alicePubkey = "a".repeat(64)
    private val bobPubkey = "b".repeat(64)
    private val smokePubkey = "00011071795cf632d63880eb9ca84df7152691f2fa7c5145f16286639553a964"

    private fun localParticipant(
        pubkey: String,
        userName: String?,
        displayName: String? = null,
        nip05: String? = null,
        relayHint: String? = null,
        deleted: Boolean = false,
    ): LocalParticipant = LocalParticipant(
        participant = Participant(
            participantPublicKey = pubkey,
            chatRoomId = "room1",
            relayHint = relayHint,
            deletedAt = if (deleted) Instant.fromEpochSeconds(1_700_000_000) else null,
        ),
        profile = Profile(
            publicKey = pubkey,
            userName = userName,
            displayName = displayName,
            nip05 = nip05,
            nostrEventId = "0".repeat(64),
        ),
    )

    @Test
    fun activeMentionQueryDetectsStartWhitespaceAndNewlineBoundaries() {
        assertEquals(
            ChatMentions.MentionQuery(0, 1, ""),
            ChatMentions.activeMentionQuery("@", 1),
        )
        assertEquals(
            ChatMentions.MentionQuery(4, 15, "giza-smoke"),
            ChatMentions.activeMentionQuery("hey @giza-smoke", 15),
        )
        assertEquals(
            ChatMentions.MentionQuery(6, 10, "bob"),
            ChatMentions.activeMentionQuery("hello\n@bob", 10),
        )
        // Email address / mid-word @ must not open picker.
        assertNull(ChatMentions.activeMentionQuery("kemal@civil.ist", 15))
        // Whitespace closes the active query.
        assertNull(ChatMentions.activeMentionQuery("@bob hi", 7))
    }

    @Test
    fun filterCandidatesExcludesSelfAndDeletedAndMatchesCaseInsensitively() {
        val participants = listOf(
            localParticipant(alicePubkey, userName = "Alice"),
            localParticipant(bobPubkey, userName = "Bob", deleted = true),
            localParticipant(smokePubkey, userName = "giza-smoke", displayName = "Giza Smoke"),
        )

        val all = ChatMentions.filterCandidates(participants, activeUserPublicKey = alicePubkey, query = "")
        assertEquals(listOf(smokePubkey), all.map { it.participant.participantPublicKey })

        val byPrefix = ChatMentions.filterCandidates(participants, activeUserPublicKey = alicePubkey, query = "GIZA")
        assertEquals(listOf(smokePubkey), byPrefix.map { it.participant.participantPublicKey })

        val byHex = ChatMentions.filterCandidates(participants, activeUserPublicKey = alicePubkey, query = "00011071")
        assertEquals(listOf(smokePubkey), byHex.map { it.participant.participantPublicKey })
    }

    @Test
    fun extractAndAssembleTagsSupportNpubAndNprofileAndDeduplicate() {
        val npubToken = "nostr:${smokePubkey.hexToByteArray().toNpub()}"
        val nprofileToken = "nostr:${NProfile.create(bobPubkey, null)}"
        val text = "ping $npubToken and $nprofileToken and $npubToken again nostr:npub1invalid"

        assertEquals(
            listOf(smokePubkey, bobPubkey),
            ChatMentions.extractMentionedPubKeys(text),
        )

        val tags = ChatMentions.assembleMentionTags(
            text = text,
            relayHintFor = { pubkey ->
                if (pubkey == smokePubkey) "wss://relay.twentyone.ist" else null
            },
        )
        assertEquals(2, tags.size)
        assertEquals("p", tags[0][0])
        assertEquals(smokePubkey, tags[0][1])
        assertEquals("wss://relay.twentyone.ist/", tags[0][2])
        assertEquals("p", tags[1][0])
        assertEquals(bobPubkey, tags[1][1])
    }

    @Test
    fun formattingReplacesMultipleMentionsWithoutIndexDrift() {
        val aliceToken = ChatMentions.formatMentionToken(alicePubkey)
        val smokeToken = ChatMentions.formatMentionToken(smokePubkey)
        val raw = "hi $smokeToken cc $aliceToken!"
        val names = mapOf(alicePubkey to "Alice", smokePubkey to "giza-smoke")

        val plain = ChatMentions.replaceMentionsPlainText(raw) { names[it] ?: it }
        assertEquals("hi @giza-smoke cc @Alice!", plain)

        val annotated = formatChatContentWithMentions(
            content = raw,
            resolveName = { names[it] ?: it },
            mentionColor = { Color.Unspecified },
        )
        assertEquals("hi @giza-smoke cc @Alice!", annotated.text)
        assertEquals(2, annotated.spanStyles.size)
        assertEquals("@giza-smoke", annotated.text.substring(annotated.spanStyles[0].start, annotated.spanStyles[0].end))
        assertEquals("@Alice", annotated.text.substring(annotated.spanStyles[1].start, annotated.spanStyles[1].end))
    }

    @Test
    fun insertMentionReplacesActiveQueryAndAdvancesCaret() {
        val state = TextFieldState("hey @giz")
        val query = ChatMentions.activeMentionQuery(state.text, cursor = 8)!!
        insertMentionIntoComposer(state, query, smokePubkey)

        val expected = "hey ${ChatMentions.formatMentionToken(smokePubkey)} "
        assertEquals(expected, state.text.toString())
        assertEquals(expected.length, state.selection.start)
        assertEquals(expected.length, state.selection.end)
    }

    @Test
    fun mentionSpanStyleAppliesTintedPillBackgroundAndSemiBoldWeight() {
        val style = mentionSpanStyle(smokePubkey) { Color(0xFF1A73E8) }
        assertEquals(Color(0xFF1A73E8), style.color)
        assertNotEquals(Color.Unspecified, style.background)
        assertEquals(0.14f, style.background.alpha, 0.01f)
        assertEquals(FontWeight.SemiBold, style.fontWeight)

        val unspecified = mentionSpanStyle(smokePubkey) { Color.Unspecified }
        assertEquals(Color.Unspecified, unspecified.background)
    }

    @Test
    fun formatMessageForClipboardResolvesProseMentionsAndPreservesCodeAndJsonVerbatim() {
        val smokeToken = ChatMentions.formatMentionToken(smokePubkey)
        val aliceToken = ChatMentions.formatMentionToken(alicePubkey)
        val resolve: (String) -> String = { key ->
            when (key) {
                smokePubkey -> "giza-smoke"
                alicePubkey -> "Alice"
                else -> key
            }
        }

        // Fenced signed JSON containing an actual NIP-27 token + inline code token + prose mentions before and after
        val fenced = """
            $smokeToken approved (token `$smokeToken`):
            ```civilist-pr-quorum
            {"pubkey":"$smokePubkey","kind":31980,"content":"{\"summary\":\"co-signed with $aliceToken\"}"}
            ```
            cc $aliceToken
        """.trimIndent()
        val expectedFenced = """
            @giza-smoke approved (token `$smokeToken`):
            ```civilist-pr-quorum
            {"pubkey":"$smokePubkey","kind":31980,"content":"{\"summary\":\"co-signed with $aliceToken\"}"}
            ```
            cc @Alice
        """.trimIndent()
        assertEquals(expectedFenced, formatChatMessageForClipboard(fenced, resolve))

        // Standalone raw JSON event containing a NIP-27 token must stay 100% verbatim
        val rawJson = """{"kind":31980,"content":"{\"summary\":\"reviewed by $smokeToken\"}"}"""
        assertEquals(rawJson, formatChatMessageForClipboard(rawJson, resolve))

        // Non-JSON prose with curly braces (e.g. room names) still resolves mentions
        val braceProse = "{Civilist PR Review} ping $smokeToken {done}"
        assertEquals("{Civilist PR Review} ping @giza-smoke {done}", formatChatMessageForClipboard(braceProse, resolve))

        // Unclosed fence protects remaining payload verbatim
        val unclosed = "$smokeToken:\n```json\n{\"note\":\"$aliceToken\"}"
        assertEquals("@giza-smoke:\n```json\n{\"note\":\"$aliceToken\"}", formatChatMessageForClipboard(unclosed, resolve))
    }

    @Test
    fun removeMentionFromComposerRemovesAllMatchingTokensWithoutLeavingDoubleSpaces() {
        val smokeToken = ChatMentions.formatMentionToken(smokePubkey)
        val aliceToken = ChatMentions.formatMentionToken(alicePubkey)

        // Single mention with trailing space -> empty
        val onlyMention = TextFieldState("$smokeToken ")
        removeMentionFromComposer(onlyMention, smokePubkey)
        assertEquals("", onlyMention.text.toString())

        // Leading mention before text -> cleanly trims trailing space
        val leading = TextFieldState("$smokeToken hello")
        removeMentionFromComposer(leading, smokePubkey)
        assertEquals("hello", leading.text.toString())

        // Multiple occurrences of same mention + another mention preserved
        val mixed = TextFieldState("hi $smokeToken cc $aliceToken ping $smokeToken")
        removeMentionFromComposer(mixed, smokePubkey)
        assertEquals("hi cc $aliceToken ping", mixed.text.toString())

        // Non-matching pubkey -> no-op
        val unchanged = TextFieldState("hi $aliceToken")
        removeMentionFromComposer(unchanged, bobPubkey)
        assertEquals("hi $aliceToken", unchanged.text.toString())
    }

    @Test
    fun findResolvableHandleMentionsResolvesUnambiguousProseAndProtectsCodeAmbiguousSelfAndEmails() {
        val kimiPubkey = "1".repeat(64)
        val glmPubkey = "2".repeat(64)
        val gptPubkey = "3".repeat(64)
        val dup1Pubkey = "4".repeat(64)
        val dup2Pubkey = "5".repeat(64)

        val participants = listOf(
            localParticipant(alicePubkey, userName = "self-user"),
            localParticipant(kimiPubkey, userName = "pr-kimi"),
            localParticipant(glmPubkey, userName = "pr-glm"),
            localParticipant(gptPubkey, userName = "pr-gpt"),
            localParticipant(bobPubkey, userName = "deleted-bot", deleted = true),
            localParticipant(dup1Pubkey, userName = "shared"),
            localParticipant(dup2Pubkey, userName = "shared"),
        )

        val pasted = """
            @pr-kimi @pr-glm, @PR-GPT: review PR #10 (fixing `@pr-kimi` and `@pr-gpt`'s finding)
            ```kotlin
            // @pr-kimi inside code fence must stay literal
            ```
            email kemal@pr-kimi.ist @self-user @deleted-bot @shared
        """.trimIndent()

        val spans = ChatMentions.findResolvableHandleMentions(
            text = pasted,
            participants = participants,
            activeUserPublicKey = alicePubkey,
            requireTrailingBoundary = false,
        )

        assertEquals(listOf(kimiPubkey, glmPubkey, gptPubkey), spans.map { it.pubkeyHex })
        assertEquals("@pr-kimi", pasted.substring(spans[0].startIndex, spans[0].endIndexExclusive))
        assertEquals("@pr-glm", pasted.substring(spans[1].startIndex, spans[1].endIndexExclusive))
        assertEquals("@PR-GPT", pasted.substring(spans[2].startIndex, spans[2].endIndexExclusive))

        // Standalone raw JSON is never modified even if it contains @pr-kimi
        val rawJson = """{"note":"@pr-kimi please check"}"""
        assertEquals(
            emptyList(),
            ChatMentions.findResolvableHandleMentions(rawJson, participants, alicePubkey),
        )

        // With requireTrailingBoundary = true, mid-typing "@pr-kimi" does not convert until whitespace/punctuation
        assertEquals(
            emptyList(),
            ChatMentions.findResolvableHandleMentions("@pr-kimi", participants, alicePubkey, requireTrailingBoundary = true),
        )
        assertEquals(
            listOf(kimiPubkey),
            ChatMentions.findResolvableHandleMentions("@pr-kimi ", participants, alicePubkey, requireTrailingBoundary = true)
                .map { it.pubkeyHex },
        )
    }

    @Test
    fun mentionAutoResolveInputTransformationHandlesPasteSpaceTriggerAndMidWordTyping() {
        val kimiPubkey = "1".repeat(64)
        val glmPubkey = "2".repeat(64)
        val participants = listOf(
            localParticipant(alicePubkey, userName = "self"),
            localParticipant(kimiPubkey, userName = "pr-kimi"),
            localParticipant(glmPubkey, userName = "pr-glm"),
        )
        val kimiToken = ChatMentions.formatMentionToken(kimiPubkey)
        val glmToken = ChatMentions.formatMentionToken(glmPubkey)
        val transformation = mentionAutoResolveInputTransformation(
            participantsProvider = { participants },
            activeUserPublicKey = alicePubkey,
        )

        // Simulate pasting a multi-mention prompt with backticked mentions
        val pasteState = TextFieldState("")
        pasteState.edit {
            append("@pr-kimi @pr-glm Please check `@pr-kimi`")
            with(transformation) { transformInput() }
        }
        assertEquals(
            "$kimiToken $glmToken Please check `@pr-kimi`",
            pasteState.text.toString(),
        )
        assertEquals(pasteState.text.length, pasteState.selection.start)

        // Simulate typing final character 'i' of "@pr-kimi" -> must NOT convert yet
        val typingState = TextFieldState("@pr-kim")
        typingState.edit {
            append("i")
            with(transformation) { transformInput() }
        }
        assertEquals("@pr-kimi", typingState.text.toString())

        // Simulate typing space after "@pr-kimi" -> converts cleanly right before the space
        typingState.edit {
            append(" ")
            with(transformation) { transformInput() }
        }
        assertEquals("$kimiToken ", typingState.text.toString())
        assertEquals(typingState.text.length, typingState.selection.start)
    }
}
