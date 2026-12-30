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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipeUp
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import kotlin.test.Test
import kotlin.test.assertEquals
import mobi.giza.compose.bunker.Nip34RepositoryState
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.ConfederationStatementFixture
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatus
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.ChangeProblem
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.model.ConfederationChangeViewModel
import mobi.giza.compose.ui.view.state.ConfederationChangeUIState
import mobi.giza.compose.ui.view.state.ConfederationUIState
import mobi.giza.compose.ui.view.state.EditConfederationProfileUIState
import mobi.giza.compose.ui.view.state.FrostSigningUIState

/**
 * A confederation's screen, its profile form and a proposal for it to sign something, as a member
 * meets them (docs/confederation-profile.md, Phase 4; docs/confederation-proposals.md).
 */
@OptIn(ExperimentalTestApi::class)
class ConfederationProfileScreensJvmTest {
    private val agora = ConfederationStatementFixture.npub(1)
    private val polis = ConfederationStatementFixture.npub(2)
    private val atlasKey = ConfederationStatementFixture.key(9)
    private val atlas = ConfederationStatementFixture.npub(atlasKey)
    private val now = 1_790_000_000L
    private val user = "a".repeat(64)

    private val localChatRoom = LocalChatRoom(
        chatRoom = ChatRoom(id = agora, userPublicKey = "a".repeat(64), subject = "Agora", description = null, mlsGroupState = "state")
    )

    private val signedProfile: GroupNostrProfile = run {
        val content = """{"name":"Atlas","about":"Two groups"}"""
        val id = EventHasher.hashId(atlas, now - 100, 0, emptyArray(), content)
        val event = Event(id, atlas, now - 100, 0, emptyArray(), content, Nip01Crypto.sign(id.hexToByteArray(), atlasKey.value.toByteArray()).toHex())
        GroupNostrProfile.of(GroupSignedEvent.fromEvent(event, chatRoomId = atlas), atlas)!!
    }

    private fun change(by: String, content: String = """{"name":"Atlas of the Coast","about":"Two groups"}""", kind: Int = 0) =
        ConfederationChangeStatements.parseChange(
            ConfederationChangeStatements.change(
                by, listOf(if (by == agora) polis else agora), atlas, 2, signedProfile.signedEvent.id.takeIf { kind == 0 }, emptyArray(), content, now, now + 1000, kind,
            )
        )!!

    private fun status(change: ConfederationChangeStatements.Change) =
        ConfederationChangeStatus.of(change, emptyList(), emptyList(), null, published = false, now = now + 1)

    private fun loaded(
        readsChanges: Boolean = true,
        problem: ChangeProblem? = null,
        changes: List<ConfederationChangeStatus> = emptyList(),
        posts: List<mobi.giza.compose.nostr.GroupPost> = emptyList(),
        charterSigned: Boolean = false,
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
        charterSigned = charterSigned,
    )

    // ---- the confederation's screen ----------------------------------------------------------------

    @Test
    fun `an admin sees the profile, the groups with who holds their roles, the proposals and the way to edit`() = renderConfederation(
        loaded(changes = listOf(status(change(by = polis))))
    ) {
        onNodeWithText("Two groups").assertIsDisplayed()
        onNodeWithText("Polis").assertIsDisplayed()
        onNodeWithText("2 admins hold its key").assertIsDisplayed()
        onNodeWithText("alice, bob").assertIsDisplayed()
        onNodeWithText("2 of 2 groups to act").assertIsDisplayed()
        onNodeWithText("Proposals").assertIsDisplayed()
        onNodeWithText("Atlas of the Coast").assertIsDisplayed()
        onNodeWithText("Profile · Open").assertIsDisplayed()
        onNodeWithText("Proposed by Polis").assertIsDisplayed()
        onNodeWithText("Endorsed by 1 of the 2 groups it needs").assertIsDisplayed()
        onNodeWithText("Edit profile").assertIsEnabled()
    }

    @Test
    fun `a member who is not an admin sees what is public, and why the proposals are missing`() = renderConfederation(loaded(readsChanges = false)) {
        onNodeWithText("Two groups").assertIsDisplayed()
        onNodeWithText("Only the group's admins see proposals.").assertIsDisplayed()
        onAllNodesWithText("Edit profile").assertCountEquals(0)
    }

    @Test
    fun `an admin who cannot propose is told why, and can propose nothing`() = renderConfederation(loaded(problem = ChangeProblem.GroupWithoutInbox("Polis"))) {
        onNodeWithText("Polis has no inbox, so it cannot be asked").assertIsDisplayed()
        onNodeWithText("Edit profile").assertIsNotEnabled()
        onNodeWithText("Add post").assertIsNotEnabled()
        onNodeWithText("Propose the charter").assertIsNotEnabled()
    }

    // ---- docs/confederation-proposals.md: posts and the charter are proposals too ------------------

    private val post = mobi.giza.compose.nostr.GroupPost(
        mobi.giza.compose.database.model.GroupSignedEvent(
            id = "p".repeat(64), chatRoomId = atlas, publicKey = atlas, kind = 1, tags = emptyArray(),
            content = "The first words of a group of groups", signature = "0".repeat(128),
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_790_000_000),
        )
    )

    @Test
    fun `an admin sees the posts, and proposes one or the charter from the group, with no signing of their own to answer`() =
        renderConfederation(loaded(posts = listOf(post))) {
            onNodeWithText("The first words of a group of groups").assertIsDisplayed()
            onNodeWithText("Add post").assertIsEnabled()
            onNodeWithText("Propose the charter").assertIsEnabled()
            onAllNodesWithText("Signing").assertCountEquals(0)
            onAllNodesWithText("Waiting for your answer").assertCountEquals(0)
            onAllNodesWithText("Open the confederation's room").assertCountEquals(0)
        }

    @Test
    fun `a post and the charter are listed among the proposals, by what they would sign`() = renderConfederation(
        loaded(changes = listOf(status(change(by = polis, content = "Words for the record", kind = 1)), status(charterChange())))
    ) {
        onNodeWithText("Words for the record").assertIsDisplayed()
        onNodeWithText("Post · Open").assertIsDisplayed()
        onNodeWithText("The confederation's charter").assertIsDisplayed()
        onNodeWithText("Charter · Open").assertIsDisplayed()
        onNodeWithText("The charter has been proposed, and is signed once enough groups endorse it").assertIsDisplayed()
        onAllNodesWithText("Propose the charter").assertCountEquals(0)
    }

    private fun charterChange() = ConfederationChangeStatements.parseChange(
        ConfederationChangeStatements.change(
            agora, listOf(polis), atlas, 2, null,
            mobi.giza.compose.nostr.confederation.ConfederationCharterEvent.assembleTags("Atlas", listOf(agora, polis), 2),
            mobi.giza.compose.nostr.confederation.ConfederationCharterEvent.content("Atlas", 2), now, now + 1000,
            mobi.giza.compose.nostr.confederation.ConfederationKinds.CHARTER,
        )
    )!!

    @Test
    fun `a member who is not an admin reads the posts and the charter, and is offered nothing to propose`() =
        renderConfederation(loaded(readsChanges = false, charterSigned = true)) {
            onNodeWithText("The confederation has posted nothing yet").assertIsDisplayed()
            onNodeWithText("The confederation has signed its charter, naming its groups").assertIsDisplayed()
            onAllNodesWithText("Add post").assertCountEquals(0)
            onAllNodesWithText("Propose the charter").assertCountEquals(0)
            onAllNodesWithText("Signing").assertCountEquals(0)
        }

    @Test
    fun `with no charter, a member who is not an admin is told there is none`() = renderConfederation(loaded(readsChanges = false)) {
        onNodeWithText("The confederation has no charter yet").assertIsDisplayed()
    }

    // ---- a proposal --------------------------------------------------------------------------------

    private fun changeState(change: ConfederationChangeStatements.Change, pending: String? = null) = ConfederationChangeUIState.Loaded(
        localChatRoom = localChatRoom,
        status = status(change),
        confederationName = "Atlas",
        differences = if (!change.isProfile) emptyList() else ConfederationChangeViewModel.differences(
            signedProfile.metadata,
            mobi.giza.compose.managers.ConfederationChangeRefusal.metadataOf(change.event),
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
        onAllNodesWithText("Withdraw the proposal").assertCountEquals(0)
    }

    @Test
    fun `a group outside the change is offered no answer`() = renderChange(
        changeState(change(by = polis)).copy(
            localChatRoom = localChatRoom.copy(chatRoom = localChatRoom.chatRoom.copy(id = ConfederationStatementFixture.npub(4)))
        )
    ) {
        onAllNodesWithText("Endorse").assertCountEquals(0)
        onAllNodesWithText("Object").assertCountEquals(0)
        onAllNodesWithText("Withdraw the proposal").assertCountEquals(0)
    }

    @Test
    fun `another group's post is shown as its words, and answered the same way`() =
        renderChange(changeState(change(by = polis, content = "Words for the record", kind = 1))) {
            onNodeWithText("Proposal").assertIsDisplayed()
            onNodeWithText("Post · Open").assertIsDisplayed()
            onNodeWithText("Words for the record").assertIsDisplayed()
            onAllNodesWithText("Was:", substring = true).assertCountEquals(0)
            onNodeWithText("Endorse").assertIsDisplayed()
            onNodeWithText("Object").assertIsDisplayed()
        }

    @Test
    fun `this group's own proposal can be withdrawn, not endorsed`() = renderChange(changeState(change(by = agora))) {
        onNodeWithText("Withdraw the proposal").assertIsDisplayed()
        onAllNodesWithText("Endorse").assertCountEquals(0)
    }

    @Test
    fun `while an answer is being signed, the buttons give way to it`() = renderChange(changeState(change(by = polis), pending = "s".repeat(64))) {
        onNodeWithText("Waiting for the group to sign its answer").assertIsDisplayed()
        onAllNodesWithText("Endorse").assertCountEquals(0)
    }

    @Test
    fun `proposal text strips controls and bidi marks without changing the proposed event`() {
        val content = """{"name":"Atlas\n\u0007\u202E","about":"About\n\u202E"}"""
        val proposed = change(by = polis, content = content)
        val state = changeState(proposed).copy(
            confederationName = "Atlas\n\u202E",
            names = mapOf(agora to "This group", polis to "Polis\n\u0007\u202E"),
        )
        renderChange(state) {
            onNodeWithText("{{Atlas}}").assertIsDisplayed()
            onNodeWithText("Proposed by Polis").assertIsDisplayed()
            onNodeWithText("Becomes: Atlas").assertIsDisplayed()
            onNodeWithText("Becomes: About").assertIsDisplayed()
        }
        assertEquals(content, proposed.event.content)
    }

    @Test
    fun `charter approval exposes content tags and sanitized notes before enabling sign`() {
        val sessionId = "5".repeat(64)
        val victim = ConfederationStatementFixture.npub(7)
        val content = "misleading\u0007 content\u202E\n" + "x".repeat(10_000)
        val personTag = arrayOf("p", victim, "", "person")
        val tags = ConfederationCharterEvent.assembleTags("Atlas", listOf(agora, polis), 2) + personTag
        val id = EventHasher.hashId(atlas, now, ConfederationKinds.CHARTER, tags, content)
        val event = Event(id, atlas, now, ConfederationKinds.CHARTER, tags, content, "")
        val item = FrostSigningItem(sessionId, user, 0, event.toJson(), id, "c".repeat(64))
        val session = FrostSigningSession(
            id = sessionId,
            chatRoomId = agora,
            coordinatorPublicKey = user,
            userPublicKey = user,
            dkgSessionId = "6".repeat(64),
            threshold = 2,
            participantCount = 2,
            signerId = 0,
            stage = FrostSigningStage.COLLECTING_NONCES,
        )
        val state = FrostSigningUIState.Loaded(
            localChatRoom = localChatRoom,
            session = session,
            items = listOf(item),
            proposalNotes = listOf("Groups: Polis\n\u0007\u202E"),
        )
        renderSigning(state) {
            onAllNodesWithText("Inspect full event").assertCountEquals(0)
            onNodeWithText("Groups: Polis").assertExists()
            onNodeWithText(fullTagText(listOf("p", victim, "", "person"))).assertExists()
            onNodeWithText("Sign").assertIsNotEnabled()
            onNodeWithText("Sign").performScrollTo()
            onNodeWithText("Don't sign").performScrollTo()
            onNodeWithText("Sign").performTouchInput { repeat(3) { swipeUp() } }
            onNodeWithText("Sign").assertIsEnabled()
            onAllNodesWithText("misleading\\u0007 content\\u202E", substring = true).assertCountEquals(1)
        }
        assertEquals(event.toJson(), item.unsignedEventJson)
        assertEquals(content, event.content)
        assertEquals(victim, event.tags.last()[1])
    }

    @Test
    fun `nip34 approval forces visible non-collapsible raw inspection for U+2060 identifiers`() {
        val sessionId = "7".repeat(64)
        val sha = "9".repeat(40)
        val tags = arrayOf(
            arrayOf("d", "repo\u2060name"),
            arrayOf("HEAD", "ref: refs/heads/main"),
            arrayOf("refs/heads/main", sha),
        )
        val id = EventHasher.hashId(atlas, now, Nip34RepositoryState.KIND_REPO_STATE, tags, "")
        val event = Event(id, atlas, now, Nip34RepositoryState.KIND_REPO_STATE, tags, "", "")
        val preview = Nip34RepositoryState.buildPreview(event, previousState = null, repoAnnouncement = null)!!
        val item = FrostSigningItem(sessionId, user, 0, event.toJson(), id, "d".repeat(64))
        val session = FrostSigningSession(
            id = sessionId,
            chatRoomId = agora,
            coordinatorPublicKey = user,
            userPublicKey = user,
            dkgSessionId = "8".repeat(64),
            threshold = 2,
            participantCount = 2,
            signerId = 0,
            stage = FrostSigningStage.COLLECTING_NONCES,
        )
        val state = FrostSigningUIState.Loaded(
            localChatRoom = localChatRoom,
            session = session,
            items = listOf(item),
            nip34Previews = mapOf(id to preview),
        )
        renderSigning(state) {
            onAllNodesWithText("Inspect raw event").assertCountEquals(0)
            onAllNodesWithText("Hide raw event").assertCountEquals(0)
            onNodeWithText(fullTagText(listOf("d", "repo\\u2060name"))).assertExists()
            onNodeWithText("Sign").assertIsNotEnabled()
            onNodeWithText("Sign").performScrollTo()
            onNodeWithText("Don't sign").performScrollTo()
            onNodeWithText("Sign").performTouchInput { repeat(3) { swipeUp() } }
            onNodeWithText("Sign").assertIsEnabled()
        }
    }

    @Test
    fun `nip34 renders a verified known-group attestation with its trust boundary`() {
        val sessionId = "7".repeat(64)
        val sha = "a".repeat(40)
        val tags = arrayOf(
            arrayOf("d", "repo"),
            arrayOf("HEAD", "ref: refs/heads/main"),
            arrayOf("refs/heads/main", sha),
        )
        val id = EventHasher.hashId(agora, now, Nip34RepositoryState.KIND_REPO_STATE, tags, "")
        val event = Event(id, agora, now, Nip34RepositoryState.KIND_REPO_STATE, tags, "", "")
        val attestation = Nip34RepositoryState.Nip34MatchedAttestation(
            eventId = "b".repeat(64),
            signerPubKey = polis,
            repo = "civil-ist/repo",
            pr = "42",
            commitSha = sha,
            verdict = "approve",
            createdAt = now,
        )
        val preview = Nip34RepositoryState.buildPreview(
            proposed = event,
            previousState = null,
            repoAnnouncement = null,
            lookup = Nip34RepositoryState.Nip34LookupResult(
                matchedAttestations = listOf(attestation),
                isComplete = true,
            ),
        )!!
        val state = nip34SigningState(sessionId, event, preview)

        renderSigning(state) {
            onNodeWithText("Known-group review attestations").performScrollTo().assertIsDisplayed()
            onNodeWithText(
                "Verified approval from a known group (civil-ist/repo #42 aaaaaaa · signer ${polis.take(8)})",
            ).assertIsDisplayed()
            onNodeWithText(
                "Known groups come from local governance records, not a designated reviewer allowlist.",
            ).assertIsDisplayed()
        }
    }

    @Test
    fun `nip34 empty attestation result keeps the direct-push warning without a trust badge`() {
        val sessionId = "7".repeat(64)
        val sha = "a".repeat(40)
        val tags = arrayOf(
            arrayOf("d", "repo"),
            arrayOf("HEAD", "ref: refs/heads/main"),
            arrayOf("refs/heads/main", sha),
        )
        val id = EventHasher.hashId(agora, now, Nip34RepositoryState.KIND_REPO_STATE, tags, "")
        val event = Event(id, agora, now, Nip34RepositoryState.KIND_REPO_STATE, tags, "", "")
        val preview = Nip34RepositoryState.buildPreview(
            proposed = event,
            previousState = null,
            repoAnnouncement = null,
            lookup = Nip34RepositoryState.Nip34LookupResult(isComplete = true),
        )!!

        renderSigning(nip34SigningState(sessionId, event, preview)) {
            onNodeWithText(
                "Direct push — no published PR or patch on queried relays matched these commit SHAs.",
            ).performScrollTo().assertIsDisplayed()
            onAllNodesWithText("Known-group review attestations").assertCountEquals(0)
            onAllNodesWithText("Verified approval from a known group", substring = true).assertCountEquals(0)
        }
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

    private fun renderChange(state: ConfederationChangeUIState, assertions: ComposeUiTest.() -> Unit) = render(assertions) {
        ConfederationChangeScreen(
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

    private fun nip34SigningState(
        sessionId: String,
        event: Event,
        preview: Nip34RepositoryState.Nip34SigningPreview,
    ): FrostSigningUIState.Loaded {
        val item = FrostSigningItem(sessionId, user, 0, event.toJson(), event.id, "d".repeat(64))
        val session = FrostSigningSession(
            id = sessionId,
            chatRoomId = agora,
            coordinatorPublicKey = user,
            userPublicKey = user,
            dkgSessionId = "8".repeat(64),
            threshold = 2,
            participantCount = 2,
            signerId = 0,
            stage = FrostSigningStage.COLLECTING_NONCES,
        )
        return FrostSigningUIState.Loaded(
            localChatRoom = localChatRoom,
            session = session,
            items = listOf(item),
            nip34Previews = mapOf(event.id to preview),
        )
    }

    private fun renderSigning(state: FrostSigningUIState, assertions: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 400, height = 600) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) {
                            FrostSigningScreen(
                                activeUserPublicKey = user,
                                chatRoomId = agora,
                                sessionId = "5".repeat(64),
                                initialFrostSigningUIState = state,
                                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                                frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
                                confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }
            assertions()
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
