package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.activeUserPublicKey
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.chatRoomId
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import kotlin.test.Test

/**
 * The group's screen with no wallet on it (docs/giza-wallet-removal.md, Phase 1).
 *
 * It had a row for the group's on-chain wallet, one for its Lightning wallet and a
 * section of the wallets it guards for its members. Giza takes part in none of them,
 * so none is offered -- and a group whose own certificate makes its subgroups guarded
 * says why it cannot make one, rather than offering a ceremony every Bennu signer
 * would refuse (W5).
 */
@OptIn(ExperimentalTestApi::class)
class ChatRoomDetailWithoutWalletsJvmTest {

    @Test
    fun `a group with a key offers no wallet`() = render(state()) {
        onNodeWithText("onchain wallet", substring = true).assertDoesNotExist()
        onNodeWithText("Lightning wallet").assertDoesNotExist()
        onNodeWithText("Members' guarded wallets").assertDoesNotExist()
        onNodeWithText("Ask this group to guard", substring = true).assertDoesNotExist()

        // The rest of the screen is there, so the rows' absence is an absence
        // rather than a screen that failed to draw.
        onNodeWithText("Subgroups").assertIsDisplayed()
    }

    @Test
    fun `the group's screen has no nostr profile, relays, posts or paste`() = render(state()) {
        onNodeWithText("Nostr profile").assertDoesNotExist()
        onNodeWithText("Relays").assertDoesNotExist()
        onNodeWithText("Posts").assertDoesNotExist()
        onNodeWithText("Propose event").assertDoesNotExist()
        onNodeWithText("Subgroups").assertIsDisplayed()
    }

    @Test
    fun `a group that can sign offers a subgroup`() = render(state(canAddSubgroup = true)) {
        onNodeWithText("Add subgroup").assertIsDisplayed()
        onNodeWithText("must keep guarded wallets", substring = true).assertDoesNotExist()
    }

    @Test
    fun `a guarded group says why it cannot add a subgroup, and offers none`() = render(
        state(subgroupsNeedAWallet = true)
    ) {
        onNodeWithText("Add subgroup").assertDoesNotExist()
        onNodeWithText("This group's subgroups must keep guarded wallets", substring = true).assertIsDisplayed()
    }

    private fun state(
        canAddSubgroup: Boolean = false,
        subgroupsNeedAWallet: Boolean = false,
    ) = ChatRoomDetailUIState.Loaded(
        localChatRoom = GroupSignedWorkFixtures.localChatRoom("state"),
        groupKeyState = GroupSignedWorkFixtures.groupKeyState,
        canAddSubgroup = canAddSubgroup,
        subgroupsNeedAWallet = subgroupsNeedAWallet,
    )

    /**
     * The screen at a phone's width and a window tall enough to compose the whole
     * of it, since a `LazyColumn` does not lay out what it would not show.
     *
     * The state is passed in rather than loaded, so the NO_OP repositories are
     * never asked for anything: `initiateChatRoomDetail` only runs for a screen
     * that arrives in [ChatRoomDetailUIState.Loading].
     */
    private fun render(
        uiState: ChatRoomDetailUIState,
        assertions: ComposeUiTest.() -> Unit
    ) = runDesktopComposeUiTest(width = 400, height = 4000) {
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
                            onNavigateToRoute = {},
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
