package mobi.giza.compose.nostr

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.graphics.Color
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.ui.composable.insertMentionIntoComposer
import mobi.giza.compose.ui.composable.widgets.chat.formatChatContentWithMentions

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
}
