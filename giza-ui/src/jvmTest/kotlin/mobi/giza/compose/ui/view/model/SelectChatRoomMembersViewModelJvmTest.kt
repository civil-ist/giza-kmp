package mobi.giza.compose.ui.view.model

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.navigation.routes.SelectQuorumRoute
import mobi.giza.compose.ui.view.state.SelectChatRoomMembersUIState
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The member picker holds the floor every group is made on: two others, the
 * creator being the third. docs/remove-convenient-groups.md, Phase 3.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SelectChatRoomMembersViewModelJvmTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val ada = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val cleo = "c".repeat(64)

    private fun profile(publicKey: HexKey) = Profile(
        publicKey = publicKey,
        displayName = publicKey.take(4),
        nostrEventId = "event-$publicKey",
    )

    /** Hands out everyone it holds except whoever is asked to be left out. */
    private class Store(private val everyone: List<Profile>) : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
        override suspend fun searchableProfiles(excludingPublicKeys: Array<HexKey>): List<Profile> =
            everyone.filterNot { it.publicKey in excludingPublicKeys }

        override suspend fun queueNegentropySynchronizeRequest(negentropySynchronizeRequests: List<NegentropySynchronizeRequest>) = Unit
    }

    private fun viewModel(vararg stored: HexKey) = SelectChatRoomMembersViewModel(
        activeUserPublicKey = ada,
        name = "checkers",
        description = null,
        initialSelectChatRoomMembersUIState = SelectChatRoomMembersUIState.Loading,
        nostrRepository = Store(stored.map(::profile)),
    )

    private suspend fun SelectChatRoomMembersViewModel.awaitLoaded() = withTimeout(5_000) {
        while (selectChatRoomMembersUIState !is SelectChatRoomMembersUIState.Loaded) delay(10)
    }

    @Test
    fun `the picker does not continue with zero others`(): Unit = runBlocking {
        val viewModel = viewModel(bob, cleo)
        val routes = mutableListOf<Route>()

        viewModel.selectQuorum(routes::add)

        assertFalse(viewModel.canContinue())
        assertEquals(emptyList(), routes)
        assertEquals(1, viewModel.stillToPick())
    }

    @Test
    fun `one other is enough`(): Unit = runBlocking {
        val viewModel = viewModel(bob, cleo)
        val routes = mutableListOf<Route>()

        viewModel.toggleMember(bob)
        assertTrue(viewModel.canContinue())
        viewModel.selectQuorum(routes::add)

        val route = assertIs<SelectQuorumRoute>(routes.single())
        assertEquals(listOf(bob), route.memberPublicKeys)
    }

    @Test
    fun `the creator is never offered, so never counted`(): Unit = runBlocking {
        val onlyCreator = viewModel(ada)
        onlyCreator.initiate()
        onlyCreator.awaitLoaded()

        val emptyLoaded = onlyCreator.selectChatRoomMembersUIState as SelectChatRoomMembersUIState.Loaded
        assertEquals(emptyList(), emptyLoaded.profiles.map { it.publicKey })
        assertFalse(onlyCreator.canMakeAGroup(), "zero other people is not enough for a group")

        val withPeer = viewModel(ada, bob)
        withPeer.initiate()
        withPeer.awaitLoaded()

        val loaded = withPeer.selectChatRoomMembersUIState as SelectChatRoomMembersUIState.Loaded
        assertEquals(listOf(bob), loaded.profiles.map { it.publicKey })
        assertTrue(withPeer.canMakeAGroup(), "one other person is enough for a 2-of-2 group")
    }

    @Test
    fun `pasting an npub finds and selects a member outside the initial list`(): Unit = runBlocking {
        val kimiNpub = "npub1qge04segrz06ytk563zajs6ujthf00pyhrnjnf8vj4dgnrzpxffqkms0cm"
        val kimiHex = "0232fac328189fa22ed4d445d9435c92ee97bc24b8e729a4ec955a898c413252"
        val viewModel = viewModel(bob)
        viewModel.initiate()
        viewModel.awaitLoaded()

        viewModel.updateSearchQuery(kimiNpub)
        withTimeout(5_000) {
            while (viewModel.searchResults.isEmpty()) delay(10)
        }
        assertEquals(listOf(kimiHex), viewModel.searchResults.map { it.publicKey })

        viewModel.toggleMember(kimiHex)
        viewModel.updateSearchQuery("")
        val visible = viewModel.visibleProfiles((viewModel.selectChatRoomMembersUIState as SelectChatRoomMembersUIState.Loaded).profiles)
        assertEquals(kimiHex, visible.first().publicKey, "selected member stays pinned at top after clearing search")
    }
}
