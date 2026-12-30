package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.activeUserPublicKey
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.chatRoomId
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.post
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures.profile
import mobi.giza.compose.ui.composable.navigation.routes.GroupNostrProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupPostsRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupRelaysRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposeGroupEventRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.extension.HostRoomDetailRow
import mobi.giza.compose.ui.extension.LocalHostRoomDetailRows
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The rows on the group's screen that lead to what the group says as itself on
 * nostr: its profile, its posts, and the paste (docs/group-nostr-profile-and-posts.md).
 *
 * The relay lists were not brought back with them (D1), so their row stays absent.
 */
@OptIn(ExperimentalTestApi::class)
class GroupSignedWorkRowsJvmTest {

    @Test
    fun `a Marmot room names its profile, and the row opens it`() {
        var opened: Route? = null

        render(state(groupNostrProfile = profile), onNavigateToRoute = { opened = it }) {
            onNodeWithText("Nostr profile").assertIsDisplayed()
            onNodeWithText("Translation collective · group@example.com").assertIsDisplayed()
                .performClick()
        }

        assertEquals(GroupNostrProfileRoute(activeUserPublicKey, chatRoomId, relayHint = null), opened)
    }

    @Test
    fun `a room whose profile this device does not hold says it is not described`() = render(
        state(groupNostrProfile = null)
    ) {
        onNodeWithText("Nostr profile").assertIsDisplayed()
        onNodeWithText("Not described yet").assertIsDisplayed()
    }

    @Test
    fun `a NIP-17 room has no nostr identity of its own to show`() = render(
        state(groupNostrProfile = profile, mlsGroupState = null)
    ) {
        onNodeWithText("Nostr profile").assertDoesNotExist()
        onNodeWithText("Subgroups").assertIsDisplayed()
    }

    @Test
    fun `the posts row counts them, and opens them`() {
        var opened: Route? = null

        render(
            state(
                groupNostrProfile = profile,
                groupPosts = listOf(post("One", 1_700_000_000), post("Two", 1_700_000_100)),
            ),
            onNavigateToRoute = { opened = it },
        ) {
            onNodeWithText("Posts").assertIsDisplayed()
            onNodeWithText("2 posts").assertIsDisplayed().performClick()
        }

        assertEquals(GroupPostsRoute(activeUserPublicKey, chatRoomId, relayHint = null), opened)
    }

    @Test
    fun `the posts row says when there are none, or one`() {
        render(state(groupNostrProfile = null)) {
            onNodeWithText("No posts yet").assertIsDisplayed()
        }
        render(state(groupNostrProfile = null, groupPosts = listOf(post("One", 1_700_000_000)))) {
            onNodeWithText("1 post").assertIsDisplayed()
        }
    }

    @Test
    fun `a NIP-17 room has no posts row either`() = render(
        state(groupNostrProfile = null, mlsGroupState = null)
    ) {
        onNodeWithText("Posts").assertDoesNotExist()
    }

    @Test
    fun `a member who can propose is offered the paste, and it opens`() {
        var opened: Route? = null

        render(state(groupNostrProfile = profile), onNavigateToRoute = { opened = it }) {
            onNodeWithText("Propose event").assertIsDisplayed().performClick()
        }

        assertEquals(ProposeGroupEventRoute(activeUserPublicKey, chatRoomId, relayHint = null), opened)
    }

    @Test
    fun `a member who cannot propose is not offered the paste`() = render(
        state(groupNostrProfile = profile, canProposeAsGroup = false)
    ) {
        onNodeWithText("Nostr profile").assertIsDisplayed()
        onNodeWithText("Propose event").assertDoesNotExist()
    }

    @Test
    fun `an identity that cannot sign is not offered the paste`() = render(
        state(groupNostrProfile = profile),
        identityCanSign = false,
    ) {
        onNodeWithText("Propose event").assertDoesNotExist()
    }

    @Test
    fun `the relays row counts the lists the group agreed, and opens them`() {
        var opened: Route? = null

        render(
            state(groupNostrProfile = profile, groupRelayLists = GroupSignedWorkFixtures.signedRelayLists()),
            onNavigateToRoute = { opened = it },
        ) {
            onNodeWithText("Relays").assertIsDisplayed()
            onNodeWithText("2 of 4 lists agreed").assertIsDisplayed().performClick()
        }

        assertEquals(GroupRelaysRoute(activeUserPublicKey, chatRoomId, relayHint = null), opened)
    }

    @Test
    fun `the relays row sits between the profile and the posts`() = render(state(groupNostrProfile = profile)) {
        val profileTop = onNodeWithText("Nostr profile").getBoundsInRoot().top
        val relaysTop = onNodeWithText("Relays").getBoundsInRoot().top
        val postsTop = onNodeWithText("Posts").getBoundsInRoot().top

        assertTrue(profileTop < relaysTop && relaysTop < postsTop)
        onNodeWithText("0 of 4 lists agreed").assertIsDisplayed()
    }

    @Test
    fun `a NIP-17 room has no relays row`() = render(state(groupNostrProfile = null, mlsGroupState = null)) {
        onNodeWithText("Relays").assertDoesNotExist()
        onNodeWithText("Subgroups").assertIsDisplayed()
    }

    /** A host's own route, as Curare's curated schemas are. */
    private data class HostListsRoute(val activeUserPublicKey: String, val chatRoomId: String, val relayHint: String?) : Route()

    private val lists = HostRoomDetailRow(
        key = "lists",
        icon = Icons.Default.Checklist,
        headline = { "Curated lists" },
        supporting = { chatRoomId -> "3 lists in ${chatRoomId.take(4)}" },
        route = { activeUserPublicKey, chatRoomId, relayHint -> HostListsRoute(activeUserPublicKey, chatRoomId, relayHint) },
    )

    @Test
    fun `a host's row sits under the posts, says its line for the room, and opens its own screen`() {
        var opened: Route? = null

        render(state(groupNostrProfile = profile), onNavigateToRoute = { opened = it }, hostRows = listOf(lists)) {
            val postsTop = onNodeWithText("Posts").getBoundsInRoot().top
            val listsTop = onNodeWithText("Curated lists").assertIsDisplayed().getBoundsInRoot().top
            assertTrue(postsTop < listsTop)
            onNodeWithTag("hostRoomDetailRow:lists").assertIsDisplayed()
            onNodeWithText("3 lists in ${chatRoomId.take(4)}").assertIsDisplayed().performClick()
        }

        assertEquals(HostListsRoute(activeUserPublicKey, chatRoomId, relayHint = null), opened)
    }

    @Test
    fun `a NIP-17 room has no host rows either`() = render(
        state(groupNostrProfile = null, mlsGroupState = null),
        hostRows = listOf(lists),
    ) {
        onNodeWithText("Curated lists").assertDoesNotExist()
    }

    @Test
    fun `a host that adds no rows leaves the section as it was`() = render(state(groupNostrProfile = profile)) {
        onNodeWithText("Curated lists").assertDoesNotExist()
        onNodeWithText("Posts").assertIsDisplayed()
    }

    private fun state(
        groupNostrProfile: GroupNostrProfile?,
        groupPosts: List<GroupPost> = emptyList(),
        groupRelayLists: List<GroupRelayList> = GroupRelayList.allAmong(emptyList(), GroupSignedWorkFixtures.chatRoomId),
        mlsGroupState: String? = "state",
        canProposeAsGroup: Boolean = true,
    ) = ChatRoomDetailUIState.Loaded(
        localChatRoom = GroupSignedWorkFixtures.localChatRoom(mlsGroupState),
        groupKeyState = GroupSignedWorkFixtures.groupKeyState,
        groupNostrProfile = groupNostrProfile,
        groupPosts = groupPosts,
        groupRelayLists = groupRelayLists,
        canProposeAsGroup = canProposeAsGroup,
    )

    /**
     * The screen at a phone's width and a window tall enough to compose the whole
     * of it. The state is passed in, so the NO_OP repositories are never asked.
     */
    private fun render(
        uiState: ChatRoomDetailUIState,
        onNavigateToRoute: (Route) -> Unit = {},
        identityCanSign: Boolean = true,
        hostRows: List<HostRoomDetailRow> = emptyList(),
        assertions: ComposeUiTest.() -> Unit
    ) = runDesktopComposeUiTest(width = 400, height = 4000) {
        setContent {
            GizaTheme {
                ProvideSnackbarHost {
                    CompositionLocalProvider(LocalCanSign provides identityCanSign, LocalHostRoomDetailRows provides hostRows) {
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
        }

        assertions()
    }
}
