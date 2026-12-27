package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.activeUserPublicKey
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.chatRoomId
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.EditGroupRelaysUIState
import kotlin.test.Test

/**
 * The relay editor as a member meets it: a tab per list, the seeded relay of a group
 * setting up, the inbox's list left empty, and the button
 * offered only to a member who could propose. Curare had no test of this screen.
 */
@OptIn(ExperimentalTestApi::class)
class EditGroupRelaysScreenJvmTest {

    @Test
    fun `a group setting up sees every list and the app's relay in the general one`() = render(state()) {
        listOf("General", "Messages", "Search", "Blocked").forEach { onNodeWithText(it).assertIsDisplayed() }
        onNodeWithText("ephemeral.mantra.press").assertIsDisplayed()
        onNode(hasText("Propose relays") and hasClickAction()).assertIsEnabled()
    }

    @Test
    fun `the inbox's list starts empty, with nothing seeded`() = render(state()) {
        onNodeWithText("Messages").performClick()
        onNodeWithText("No relays in this list").assertIsDisplayed()
    }

    @Test
    fun `an identity that cannot sign cannot propose`() = render(state(), identityCanSign = false) {
        onNode(hasText("Propose relays") and hasClickAction()).assertIsNotEnabled()
    }

    private fun state() = EditGroupRelaysUIState.Loaded(
        localChatRoom = GroupSignedWorkFixtures.localChatRoom(),
        signed = GroupRelayList.allAmong(emptyList(), chatRoomId),
        canSign = true,
    )

    private fun render(
        uiState: EditGroupRelaysUIState,
        identityCanSign: Boolean = true,
        assertions: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width = 400, height = 1600) {
        setContent {
            GizaTheme {
                ProvideSnackbarHost {
                    CompositionLocalProvider(LocalCanSign provides identityCanSign) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            EditGroupRelaysScreen(
                                activeUserPublicKey = activeUserPublicKey,
                                chatRoomId = chatRoomId,
                                relayHint = null,
                                initialEditGroupRelaysUIState = uiState,
                                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                                frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
                                onNavigateToRouteAndPopUpInclusive = {},
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }
        }

        assertions()
    }
}
