package mobi.giza.compose.ui.composable.widgets.rendering

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.ChatRoomLastMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.nostr.ChatMentions
import mobi.giza.compose.ui.theme.GizaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class LocalChatRoomRenderingJvmTest {

    private val me = "0".repeat(64)
    private val alice = "1".repeat(64)
    private val bob = "2".repeat(64)
    private val carol = "3".repeat(64)
    private val dave = "4".repeat(64)
    private val eve = "5".repeat(64)
    private val resolvedAt = Instant.fromEpochSeconds(1_700_000_000)

    @Test
    fun `unresolved participants render shortened keys instead of LOADING`() = runDesktopComposeUiTest {
        val room = makeRoom(
            participants = listOf(
                participant(me, placeholder(me)),
                participant(alice, placeholder(alice)),
                participant(bob, placeholder(bob)),
            ),
        )

        setContent {
            GizaTheme {
                room.RenderChatRoomTitleText()
            }
        }

        onNodeWithText("${alice.take(8)}, ${bob.take(8)}").assertExists()
        onNodeWithText("LOADING", substring = true).assertDoesNotExist()
    }

    @Test
    fun `unnamed 5-member NIP-17 room compacts to resolved names first plus overflow count`() = runDesktopComposeUiTest {
        val room = makeRoom(
            participants = listOf(
                participant(me, resolved(me, "Me")),
                participant(dave, placeholder(dave)),
                participant(bob, resolved(bob, "Bob")),
                participant(eve, placeholder(eve)),
                participant(carol, placeholder(carol)),
                participant(alice, resolved(alice, "Alice")),
            ),
        )

        val parts = unnamedRoomTitleParts(room)
        assertEquals(listOf("Alice", "Bob", " +3"), parts.map { it.text })

        setContent {
            GizaTheme {
                room.RenderChatRoomTitleText()
            }
        }

        onNodeWithText("Alice, Bob +3").assertExists()
    }

    @Test
    fun `named Marmot room shows braced title and left room shows Left label`() = runDesktopComposeUiTest {
        val room = makeRoom(
            subject = "Civilist",
            mlsGroupState = "00",
            leftGroupAt = Instant.fromEpochSeconds(1_700_000_500),
            participants = listOf(participant(me, resolved(me, "Me"))),
        )

        setContent {
            GizaTheme {
                room.RenderChatRoomTitleText()
            }
        }

        onNodeWithText("{Civilist}").assertExists()
        onNodeWithText("Left").assertExists()
    }

    @Test
    fun `last message preview resolves NIP-27 mentions dynamically from extraProfiles`() = runDesktopComposeUiTest {
        val mentioned = "9".repeat(64)
        val room = makeRoom(
            participants = listOf(
                participant(me, resolved(me, "Me")),
                participant(alice, resolved(alice, "Alice")),
            ),
            lastChatMessage = ChatRoomLastMessage(
                senderPublicKey = alice,
                isUserMessage = false,
                content = "cc ${ChatMentions.formatMentionToken(mentioned)}",
                messageType = "message",
                directMessageRecipientPublicKey = null,
                createdAt = resolvedAt,
            ),
        )

        setContent {
            GizaTheme {
                room.RenderChatRoomLastMessageText(
                    extraProfiles = mapOf(mentioned to resolved(mentioned, "Mammut"))
                )
            }
        }

        onNodeWithText("cc @Mammut").assertExists()
    }

    private fun makeRoom(
        subject: String? = null,
        mlsGroupState: String? = null,
        leftGroupAt: Instant? = null,
        participants: List<LocalParticipant>,
        lastChatMessage: ChatRoomLastMessage? = null,
    ) = LocalChatRoom(
        chatRoom = ChatRoom(
            id = "a".repeat(64),
            userPublicKey = me,
            subject = subject,
            description = null,
            mlsGroupState = mlsGroupState,
            leftGroupAt = leftGroupAt,
        ),
        localParticipants = participants,
        lastChatMessage = lastChatMessage,
    )

    private fun participant(pubKey: String, profile: Profile) = LocalParticipant(
        participant = Participant(participantPublicKey = pubKey, chatRoomId = "a".repeat(64), relayHint = null),
        profile = profile,
    )

    private fun placeholder(pubKey: String) = Profile(
        publicKey = pubKey,
        displayName = "LOADING...",
        nostrEventId = "b".repeat(64),
        createdAt = GENESIS_AT,
    )

    private fun resolved(pubKey: String, name: String) = Profile(
        publicKey = pubKey,
        displayName = name,
        nostrEventId = "b".repeat(64),
        createdAt = resolvedAt,
    )
}
