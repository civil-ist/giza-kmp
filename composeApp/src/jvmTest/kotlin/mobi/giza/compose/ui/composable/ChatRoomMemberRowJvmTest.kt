package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.activeUserPublicKey
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.chatRoomId
import mobi.giza.compose.ui.composable.navigation.routes.ProfilePreviewRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import mobi.giza.compose.ui.view.state.MemberAction
import mobi.giza.compose.ui.view.state.MemberActionOption
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The member rows on the room's screen, and what one opens.
 *
 * A row is a promise about the screen behind it, and this one was a stub for long
 * enough that the promise is worth pinning: a member opens the profile preview,
 * keyed by the member's public key, with the active identity beside it so the
 * preview can say whether a chat with them already exists.
 *
 * Two members, because the screen names them differently and the row has to open
 * the same screen either way. One has a profile and is named by it. The other has
 * none yet -- the "LOADING..." row `MemberProfileSync` exists for -- and is named
 * by the key; that member is the reason the row opens the preview rather than the
 * profile detail, which is keyed by a kind 0's event id and has nothing to open for
 * a member whose kind 0 has not arrived.
 */
@OptIn(ExperimentalTestApi::class)
class ChatRoomMemberRowJvmTest {

    private val named = "b".repeat(64)
    private val stillLoading = "c".repeat(64)

    @Test
    fun `a member with a profile opens the preview by their key`() {
        var opened: Route? = null

        render(onNavigateToRoute = { opened = it }) {
            onNodeWithText("Nomvula").performClick()
        }

        assertEquals(ProfilePreviewRoute(activeUserPublicKey, named), opened)
    }

    @Test
    fun `a member whose profile has not arrived opens the preview by their key too`() {
        var opened: Route? = null

        render(onNavigateToRoute = { opened = it }) {
            onNodeWithText(stillLoading).performClick()
        }

        assertEquals(ProfilePreviewRoute(activeUserPublicKey, stillLoading), opened)
    }

    /**
     * An admin's row menu offers what the view model decided, and promotion asks
     * first, saying what it gives away. docs/member-admin-promotion.md, Phase 11.
     */
    @Test
    fun `an admin makes a member an admin from the row's menu, after being told what it gives`() {
        render(
            onNavigateToRoute = {},
            state = state().copy(
                adminPublicKeys = setOf(activeUserPublicKey),
                memberActions = mapOf(named to listOf(MemberActionOption(MemberAction.MAKE_ADMIN), MemberActionOption(MemberAction.REMOVE_FROM_GROUP))),
            ),
        ) {
            onAllNodesWithContentDescription("Member actions").assertCountEquals(1)
            onNodeWithContentDescription("Member actions").performClick()
            onNodeWithText("Remove from group").assertExists()
            onNodeWithText("Make admin").performClick()

            onNodeWithText("Make Nomvula an admin?").assertExists()
            onNodeWithText("including you", substring = true).assertExists()
        }
    }

    @Test
    fun `an admin's row says so, and a share holder's says that apart`() {
        render(
            onNavigateToRoute = {},
            state = state().let { loaded ->
                loaded.copy(
                    localChatRoom = loaded.localChatRoom.copy(
                        localParticipants = loaded.localChatRoom.localParticipants.map {
                            if (it.participant.participantPublicKey == named) it.copy(participant = it.participant.copy(adminAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_000))) else it
                        },
                    ),
                    shareHolders = setOf(stillLoading),
                )
            },
        ) {
            onNodeWithText("Admin").assertExists()
            onNodeWithText("Holds a share").assertExists()
        }
    }

    private fun member(publicKey: String, profile: Profile?) = LocalParticipant(
        participant = Participant(
            participantPublicKey = publicKey,
            chatRoomId = chatRoomId,
            relayHint = null,
        ),
        profile = profile,
    )

    private fun state() = ChatRoomDetailUIState.Loaded(
        localChatRoom = GroupSignedWorkFixtures.localChatRoom().copy(
            localParticipants = listOf(
                member(
                    named,
                    Profile(
                        publicKey = named,
                        displayName = "Nomvula",
                        nostrEventId = "e".repeat(64),
                    ),
                ),
                member(stillLoading, profile = null),
            ),
        ),
    )

    /**
     * The screen at a phone's width and a window tall enough to compose the whole
     * of it, as `GroupSignedWorkRowsJvmTest` renders it: the members are near the
     * bottom, and a `LazyColumn` does not lay out what it would not show.
     */
    private fun render(
        onNavigateToRoute: (Route) -> Unit,
        state: ChatRoomDetailUIState.Loaded = state(),
        assertions: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width = 400, height = 4000) {
        setContent {
            GizaTheme {
                ProvideSnackbarHost {
                    Box(modifier = Modifier.fillMaxSize()) {
                        ChatRoomDetailScreen(
                            activeUserPublicKey = activeUserPublicKey,
                            chatRoomId = chatRoomId,
                            relayHint = null,
                            initialChatRoomDetailUIState = state,
                            nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                            onNavigateToRoute = onNavigateToRoute,
                            onPopBackToRoute = {},
                            onNavigateBack = {},
                        )
                    }
                }
            }
        }

        assertions()
    }
}
