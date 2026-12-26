package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.activeUserPublicKey
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.chatRoomId
import mobi.giza.compose.ui.composable.navigation.routes.GroupSharesRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import mobi.giza.compose.repository.model.GovernanceStatus
import mobi.giza.compose.repository.model.SharesSummary

@OptIn(ExperimentalTestApi::class)
class ChatRoomDetailResponsiveLayoutJvmTest {

    private val bobKey = "b".repeat(64)

    @Test
    fun `compact layout surfaces needs attention, navigates to shares, and confirms danger actions`() {
        var opened: Route? = null
        renderDetail(
            width = 400,
            height = 4000,
            uiState = governedState(),
            onNavigateToRoute = { opened = it },
        ) {
            onNodeWithText("Needs attention").assertIsDisplayed()
            onNodeWithText("Bob asked you to become an admin", substring = true).assertIsDisplayed()
            onNodeWithText("Take part in rotating the shares").assertIsDisplayed()

            onNodeWithText("Shares").assertIsDisplayed()
            onNodeWithText("Generation 2 · 1 of 2 live · Action needed")
                .assertIsDisplayed()
                .performClick()
            assertEquals(GroupSharesRoute(activeUserPublicKey, chatRoomId, relayHint = null), opened)

            onNodeWithText("Leave group").assertIsDisplayed().performClick()
            onNodeWithText("Leave group?").assertIsDisplayed()
        }
    }

    @Test
    fun `expanded desktop layout places hub and members panes side by side`() {
        renderDetail(
            width = 1280,
            height = 900,
            uiState = governedState(),
        ) {
            val hubBounds = onNodeWithTag("detail-hub-pane").getBoundsInRoot()
            val membersBounds = onNodeWithTag("detail-members-pane").getBoundsInRoot()

            assertTrue(
                membersBounds.left > hubBounds.left,
                "Expected members pane (${membersBounds.left}) to sit to the right of hub pane (${hubBounds.left})"
            )
            onNodeWithText("Members (2)").assertIsDisplayed()
            onNodeWithText("Bob").assertIsDisplayed()
        }
    }

    @Test
    fun `expanded layout keeps both panes scrollable when header and needs attention are tall`() {
        val base = governedState()
        val tallState = base.copy(
            localChatRoom = base.localChatRoom.copy(
                chatRoom = base.localChatRoom.chatRoom.copy(
                    description = "Long group description ".repeat(25),
                ),
            ),
            uninvitedFounders = setOf("c".repeat(64)),
            founderNames = mapOf("c".repeat(64) to "Carol"),
            shares = base.shares?.copy(
                pending = List(4) { idx ->
                    SharesSummary.PendingApproval(
                        sessionId = "session-$idx",
                        kind = SharesSummary.PendingApproval.Kind.REFRESH_DEAL,
                    )
                },
            ),
        )
        renderDetail(
            width = 1280,
            height = 520,
            uiState = tallState,
        ) {
            val hubBounds = onNodeWithTag("detail-hub-pane").getBoundsInRoot()
            val membersBounds = onNodeWithTag("detail-members-pane").getBoundsInRoot()

            assertTrue(hubBounds.bottom > hubBounds.top, "Expected hub pane to have positive height")
            assertTrue(membersBounds.bottom > membersBounds.top, "Expected members pane to have positive height")
            onNodeWithText("Members (2)").assertIsDisplayed()
        }
    }

    @Test
    fun `group shares screen displays generation, member standings, and rotation controls`() {
        runDesktopComposeUiTest(width = 1280, height = 900) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) {
                            GroupSharesScreen(
                                activeUserPublicKey = activeUserPublicKey,
                                chatRoomId = chatRoomId,
                                relayHint = null,
                                initialChatRoomDetailUIState = governedState(),
                                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                                onNavigateToRoute = {},
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }

            onNodeWithText("Key shares").assertIsDisplayed()
            onNodeWithText("Generation 2").assertIsDisplayed()
            onNodeWithText("1 of 2 live").assertIsDisplayed()
            onNodeWithText("Alice (you)").assertIsDisplayed()
            onNodeWithText("Holds a share").assertIsDisplayed()
            onNodeWithText("Bob").assertIsDisplayed()
            onNodeWithText("Waiting to be brought back").assertIsDisplayed()
            onNodeWithText("Rotate shares").assertIsDisplayed()
        }
    }

    private fun governedState(): ChatRoomDetailUIState.Loaded {
        val alice = LocalParticipant(
            participant = Participant(
                participantPublicKey = activeUserPublicKey,
                chatRoomId = chatRoomId,
                relayHint = null,
            ),
            profile = Profile(
                publicKey = activeUserPublicKey,
                displayName = "Alice",
                nostrEventId = "1".repeat(64),
            ),
        )
        val bob = LocalParticipant(
            participant = Participant(
                participantPublicKey = bobKey,
                chatRoomId = chatRoomId,
                relayHint = null,
            ),
            profile = Profile(
                publicKey = bobKey,
                displayName = "Bob",
                nostrEventId = "2".repeat(64),
            ),
        )
        return ChatRoomDetailUIState.Loaded(
            localChatRoom = GroupSignedWorkFixtures.localChatRoom("state").copy(
                localParticipants = listOf(alice, bob),
            ),
            groupKeyState = GroupSignedWorkFixtures.groupKeyState,
            governance = GovernanceStatus.Governed(minimumAdmins = 2),
            promotionOffer = "offer-1" to bobKey,
            shareHolders = setOf(activeUserPublicKey),
            shares = SharesSummary(
                generation = 2,
                members = listOf(
                    SharesSummary.Member(activeUserPublicKey, "Alice", ShareStanding.LIVE, isSelf = true),
                    SharesSummary.Member(bobKey, "Bob", ShareStanding.STALE, isSelf = false),
                ),
                pending = listOf(
                    SharesSummary.PendingApproval(
                        sessionId = "session-1",
                        kind = SharesSummary.PendingApproval.Kind.REFRESH_DEAL,
                    )
                ),
                rotation = SharesSummary.Rotation.Available,
                canAskToBeRepaired = false,
            ),
        )
    }

    private fun renderDetail(
        width: Int,
        height: Int,
        uiState: ChatRoomDetailUIState.Loaded,
        onNavigateToRoute: (Route) -> Unit = {},
        assertions: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width = width, height = height) {
        setContent {
            GizaTheme {
                ProvideSnackbarHost {
                    Box(modifier = Modifier.fillMaxSize()) {
                        ChatRoomDetailScreen(
                            activeUserPublicKey = activeUserPublicKey,
                            chatRoomId = chatRoomId,
                            relayHint = null,
                            initialChatRoomDetailUIState = uiState,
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
