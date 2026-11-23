package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import kotlin.test.Test
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.ConfederationStatementFixture
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeStatus
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.ProfileChangeProblem
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.model.ConfederationProfileChangeViewModel
import mobi.giza.compose.ui.view.state.ConfederationProfileChangeUIState
import mobi.giza.compose.ui.view.state.ConfederationUIState
import mobi.giza.compose.ui.view.state.EditConfederationProfileUIState

/** A confederation's screen, its profile form and a change to its profile, as a member meets them (docs/confederation-profile.md, Phase 4). */
@OptIn(ExperimentalTestApi::class)
class ConfederationProfileScreensJvmTest {
    private val agora = ConfederationStatementFixture.npub(1)
    private val polis = ConfederationStatementFixture.npub(2)
    private val atlasKey = ConfederationStatementFixture.key(9)
    private val atlas = ConfederationStatementFixture.npub(atlasKey)
    private val now = 1_790_000_000L

    private val localChatRoom = LocalChatRoom(
        chatRoom = ChatRoom(id = agora, userPublicKey = "a".repeat(64), subject = "&Agora", description = null, mlsGroupState = "state")
    )

    private val signedProfile: GroupNostrProfile = run {
        val content = """{"name":"Atlas","about":"Two groups"}"""
        val id = EventHasher.hashId(atlas, now - 100, 0, emptyArray(), content)
        val event = Event(id, atlas, now - 100, 0, emptyArray(), content, Nip01Crypto.sign(id.hexToByteArray(), atlasKey.value.toByteArray()).toHex())
        GroupNostrProfile.of(GroupSignedEvent.fromEvent(event, chatRoomId = atlas), atlas)!!
    }

    private fun change(by: String, content: String = """{"name":"Atlas of the Coast","about":"Two groups"}""") =
        ConfederationProfileStatements.parseChange(
            ConfederationProfileStatements.change(by, listOf(if (by == agora) polis else agora), atlas, 2, signedProfile.signedEvent.id, emptyArray(), content, now, now + 1000)
        )!!

    private fun status(change: ConfederationProfileStatements.Change) =
        ConfederationProfileChangeStatus.of(change, emptyList(), emptyList(), null, published = false, now = now + 1)

    private fun loaded(
        readsChanges: Boolean = true,
        problem: ProfileChangeProblem? = null,
        changes: List<ConfederationProfileChangeStatus> = emptyList(),
        posts: List<mobi.giza.compose.nostr.GroupPost> = emptyList(),
        holdsSeat: Boolean = false,
        charterSigned: Boolean = false,
        attempts: List<ConfederationUIState.Attempt> = emptyList(),
    ) = ConfederationUIState.Loaded(
        localChatRoom = localChatRoom,
        confederationId = atlas,
        name = "Atlas",
        threshold = 2,
        groups = listOf(
            ConfederationUIState.Group(agora, "Agora", listOf("alice", "bob")),
            ConfederationUIState.Group(polis, "Polis", emptyList()),
        ),
        profile = signedProfile,
        changes = changes,
        readsChanges = readsChanges,
        problem = problem,
        names = mapOf(agora to "This group", polis to "Polis"),
        posts = posts,
        holdsSeat = holdsSeat,
        charterSigned = charterSigned,
        attempts = attempts,
    )

    // ---- the confederation's screen ----------------------------------------------------------------

    @Test
    fun `an admin sees the profile, the groups with who holds their roles, the changes and the way to edit`() = renderConfederation(
        loaded(changes = listOf(status(change(by = polis))))
    ) {
        onNodeWithText("Two groups").assertIsDisplayed()
        onNodeWithText("Polis").assertIsDisplayed()
        onNodeWithText("2 admins hold its key").assertIsDisplayed()
        onNodeWithText("alice, bob").assertIsDisplayed()
        onNodeWithText("2 of 2 groups to act").assertIsDisplayed()
        onNodeWithText("Atlas of the Coast").assertIsDisplayed()
        onNodeWithText("Proposed by Polis").assertIsDisplayed()
        onNodeWithText("Endorsed by 1 of the 2 groups it needs").assertIsDisplayed()
        onNodeWithText("Edit profile").assertIsEnabled()
    }

    @Test
    fun `a member who is not an admin sees what is public, and why the changes are missing`() = renderConfederation(loaded(readsChanges = false)) {
        onNodeWithText("Two groups").assertIsDisplayed()
        onNodeWithText("Only the group's admins see proposed changes.").assertIsDisplayed()
        onAllNodesWithText("Edit profile").assertCountEquals(0)
    }

    @Test
    fun `an admin who cannot propose is told why`() = renderConfederation(loaded(problem = ProfileChangeProblem.GroupWithoutInbox("Polis"))) {
        onNodeWithText("Polis has no inbox, so it cannot be asked").assertIsDisplayed()
        onNodeWithText("Edit profile").assertIsNotEnabled()
    }

    // ---- docs/confederation-room-removal.md, Phase 6: posts, the charter, and signing ------------------

    private val post = mobi.giza.compose.nostr.GroupPost(
        mobi.giza.compose.database.model.GroupSignedEvent(
            id = "p".repeat(64), chatRoomId = atlas, publicKey = atlas, kind = 1, tags = emptyArray(),
            content = "The first words of a group of groups", signature = "0".repeat(128),
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_790_000_000),
        )
    )

    private val asked = ConfederationUIState.Attempt(
        id = "s".repeat(64),
        event = com.vitorpamplona.quartz.nip01Core.core.Event("e".repeat(64), atlas, 1, 1, emptyArray(), "Words for the record", ""),
        stage = mobi.giza.compose.database.model.ConfederationSigningStage.SELECTING,
        awaitingYou = true,
    )

    @Test
    fun `someone who holds a seat sees the posts, can add one, can propose the charter, and sees what waits on them`() =
        renderConfederation(loaded(posts = listOf(post), holdsSeat = true, attempts = listOf(asked))) {
            onNodeWithText("The first words of a group of groups").assertIsDisplayed()
            onNodeWithText("Add post").assertIsEnabled()
            onNodeWithText("Propose the charter").assertIsDisplayed()
            onNodeWithText("Waiting for your answer").assertIsDisplayed()
            onAllNodesWithText("Open the confederation's room").assertCountEquals(0)
        }

    @Test
    fun `a member who holds no seat reads the posts and the charter, and is offered nothing to sign`() =
        renderConfederation(loaded(readsChanges = false, charterSigned = true)) {
            onNodeWithText("The confederation has posted nothing yet").assertIsDisplayed()
            onNodeWithText("The confederation has signed its charter, naming its groups").assertIsDisplayed()
            onAllNodesWithText("Add post").assertCountEquals(0)
            onAllNodesWithText("Propose the charter").assertCountEquals(0)
            onAllNodesWithText("Signing").assertCountEquals(0)
        }

    @Test
    fun `with no charter and no seat, it says there is none`() = renderConfederation(loaded()) {
        onNodeWithText("The confederation has no charter yet").assertIsDisplayed()
    }

    // ---- a change ----------------------------------------------------------------------------------

    private fun changeState(change: ConfederationProfileStatements.Change, pending: String? = null) = ConfederationProfileChangeUIState.Loaded(
        localChatRoom = localChatRoom,
        status = status(change),
        confederationName = "Atlas",
        differences = ConfederationProfileChangeViewModel.differences(
            signedProfile.metadata,
            mobi.giza.compose.managers.ConfederationProfileRefusal.metadataOf(change.profile),
        ),
        names = mapOf(agora to "This group", polis to "Polis"),
        canAnswer = true,
        pendingSessionId = pending,
    )

    @Test
    fun `another group's change says what it would change, and offers both answers`() = renderChange(changeState(change(by = polis))) {
        onNodeWithText("Was: Atlas").assertIsDisplayed()
        onNodeWithText("Becomes: Atlas of the Coast").assertIsDisplayed()
        onAllNodesWithText("Two groups", substring = true).assertCountEquals(0)
        onNodeWithText("Proposed it").assertIsDisplayed()
        onNodeWithText("Endorse").assertIsDisplayed()
        onNodeWithText("Object").assertIsDisplayed()
        onAllNodesWithText("Withdraw the change").assertCountEquals(0)
    }

    @Test
    fun `this group's own change can be withdrawn, not endorsed`() = renderChange(changeState(change(by = agora))) {
        onNodeWithText("Withdraw the change").assertIsDisplayed()
        onAllNodesWithText("Endorse").assertCountEquals(0)
    }

    @Test
    fun `while an answer is being signed, the buttons give way to it`() = renderChange(changeState(change(by = polis), pending = "s".repeat(64))) {
        onNodeWithText("Waiting for the group to sign its answer").assertIsDisplayed()
        onAllNodesWithText("Endorse").assertCountEquals(0)
    }

    // ---- the form ----------------------------------------------------------------------------------

    private fun form(groups: List<String>) = EditConfederationProfileUIState.Loaded(
        confederationId = atlas, name = "Atlas", threshold = 2, groupCount = 2, profile = signedProfile,
        proposingGroups = groups, names = mapOf(agora to "Agora", polis to "Polis"), problem = null, selectedGroup = groups.firstOrNull(),
    )

    @Test
    fun `the form starts from the signed profile and says who it goes to`() = renderForm(form(listOf(agora))) {
        // The heading, and the name field seeded from the profile the confederation signed.
        onAllNodesWithText("Atlas").assertCountEquals(2)
        onNodeWithText("Two groups").assertIsDisplayed()
        onNodeWithText("The confederation signs it once 2 of its 2 groups have endorsed it", substring = true).assertIsDisplayed()
        onAllNodesWithText("Propose from").assertCountEquals(0)
        onNodeWithText("Propose to the groups").assertIsEnabled()
    }

    @Test
    fun `an admin of two member groups picks which proposes`() = renderForm(form(listOf(agora, polis))) {
        onNodeWithText("Propose from").assertIsDisplayed()
        onNodeWithText("Agora").assertIsDisplayed()
        onNodeWithText("Polis").assertIsDisplayed()
    }

    private fun renderConfederation(state: ConfederationUIState, assertions: ComposeUiTest.() -> Unit) = render(assertions) {
        ConfederationScreen(
            activeUserPublicKey = "a".repeat(64), chatRoomId = agora, confederationId = atlas, initialConfederationUIState = state,
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY, confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
            onNavigateToRoute = {}, onNavigateBack = {},
        )
    }

    private fun renderChange(state: ConfederationProfileChangeUIState, assertions: ComposeUiTest.() -> Unit) = render(assertions) {
        ConfederationProfileChangeScreen(
            activeUserPublicKey = "a".repeat(64), chatRoomId = agora, changeId = "c".repeat(64), initialUIState = state,
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY, confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
            onNavigateToRoute = {}, onNavigateBack = {},
        )
    }

    private fun renderForm(state: EditConfederationProfileUIState, assertions: ComposeUiTest.() -> Unit) = render(assertions) {
        EditConfederationProfileScreen(
            activeUserPublicKey = "a".repeat(64), chatRoomId = agora, confederationId = atlas, initialUIState = state,
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY, confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
            onNavigateToRouteAndPopUpInclusive = {}, onNavigateBack = {},
        )
    }

    private fun render(assertions: ComposeUiTest.() -> Unit, content: @androidx.compose.runtime.Composable () -> Unit) =
        runDesktopComposeUiTest(width = 400, height = 3000) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) { content() }
                    }
                }
            }
            assertions()
        }
}
