package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationStatus
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.ConfederationProposalUIState
import mobi.giza.compose.ui.view.state.ConfederationRitualUIState
import mobi.giza.compose.ui.view.state.ConfederationSigningAnswer
import mobi.giza.compose.ui.view.state.ConfederationSigningUIState
import mobi.giza.compose.database.model.ConfederationSigningAttempt
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyStage
import mobi.giza.compose.ui.view.state.ConfederationsUIState
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState.GroupLookup
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState.Lookup

/** The confederation's two screens as a member first meets them (docs/confederation.md, Phase 6). */
@OptIn(ExperimentalTestApi::class)
class ConfederationScreensJvmTest {
    private val roomId = mobi.giza.compose.managers.ConfederationStatementFixture.npub(1)
    private val polis = mobi.giza.compose.managers.ConfederationStatementFixture.npub(2)

    private fun proposal(expiresAt: Long) = ConfederationStatements.Proposal(
        id = "p".padEnd(64, '0'), proposingGroup = polis, createdAt = 1, groups = listOf(polis, roomId),
        threshold = 2, name = "Atlas", nonce = "0".repeat(64), expiresAt = expiresAt,
        proposerAdmins = ConfederationAdminList.ofV2(null, polis, 2, listOf(polis, roomId))!!.boundTo("p".padEnd(64, '0')),
    )

    private val localChatRoom = LocalChatRoom(
        chatRoom = ChatRoom(id = roomId, userPublicKey = "a".repeat(64), subject = "&Agora", description = null, mlsGroupState = "state")
    )

    @Test
    fun `the form says what is shown to whom, and waits for a name`() = render(
        propose = ProposeConfederationUIState.Loaded(
            localChatRoom = localChatRoom,
            ownGroup = GroupLookup(roomId, Lookup.Found("Agora", null)),
            invitees = listOf(GroupLookup(polis, Lookup.Found("Polis", null))),
            adminCount = 3,
            groupThreshold = 2,
            isAdmin = true,
            canSign = true,
        )
    ) {
        onNodeWithText("Proposing shows this group's admins to the admins of every group named here", substring = true).assertIsDisplayed()
        onAllNodesWithText("coordinate", substring = true).assertCountEquals(0)
        onNodeWithText("This group shows its 3 admins and its threshold of 2 to the groups it names").assertIsDisplayed()
        onNodeWithText("Agora").assertIsDisplayed()
        onNodeWithText("Polis").assertIsDisplayed()
        onNodeWithText("2 of 2 groups must take part for the confederation to sign").assertIsDisplayed()
        onNodeWithText("Propose confederation").assertIsNotEnabled()
    }

    @Test
    fun `a group the relays know nothing of is said to be unable to take part`() = render(
        propose = ProposeConfederationUIState.Loaded(
            localChatRoom = localChatRoom,
            ownGroup = GroupLookup(roomId, Lookup.NotFound),
            adminCount = 3,
            groupThreshold = 2,
            isAdmin = false,
            canSign = true,
        )
    ) {
        onNodeWithText("This group has no public profile on the relays yet", substring = true).assertIsDisplayed()
        onNodeWithText("Only one of the group's admins can propose a confederation").assertIsDisplayed()
    }

    @Test
    fun `a group with a profile and no inbox is said to be out of reach, and so is this one`() = render(
        propose = ProposeConfederationUIState.Loaded(
            localChatRoom = localChatRoom,
            ownGroup = GroupLookup(roomId, Lookup.Found("Agora", null)),
            invitees = listOf(GroupLookup(polis, Lookup.NoInbox("Polis", null))),
            adminCount = 3,
            groupThreshold = 2,
            isAdmin = true,
            canSign = true,
            hasInbox = false,
        )
    ) {
        onNodeWithText("Polis").assertIsDisplayed()
        onNodeWithText("Has announced no inbox, so the proposal could not reach it").assertIsDisplayed()
        onNodeWithText("Set up this group's inbox first", substring = true).assertIsDisplayed()
        onNodeWithText("Propose confederation").assertIsNotEnabled()
    }

    @Test
    fun `once every group has accepted, an admin of any group is offered the join, and nobody opens it`() = renderProposal(
        ConfederationProposalUIState.Loaded(
            localChatRoom = localChatRoom,
            status = accepted(),
            names = mapOf(polis to "Polis", roomId to "This group"),
            canSign = true,
            outcome = mobi.giza.compose.managers.ConfederationManager.Outcome(accepted(), emptyMap(), 4, emptyMap(), emptyList(), emptyList()),
            holdsRole = true,
        )
    ) {
        onNodeWithText("Join the key ceremony").assertIsDisplayed()
        onAllNodesWithText("Open the key ceremony").assertCountEquals(0)
    }

    @Test
    fun `a member who holds no role is not offered the join`() = renderProposal(
        ConfederationProposalUIState.Loaded(
            localChatRoom = localChatRoom,
            status = accepted(),
            canSign = true,
            outcome = mobi.giza.compose.managers.ConfederationManager.Outcome(accepted(), emptyMap(), 4, emptyMap(), emptyList(), emptyList()),
            holdsRole = false,
        )
    ) {
        onAllNodesWithText("Join the key ceremony").assertCountEquals(0)
    }

    private fun accepted() = ConfederationStatus(
        proposal = proposal(expiresAt = 4_000_000_000),
        state = mobi.giza.compose.nostr.confederation.ConfederationProposalState.ACCEPTED,
        answers = mapOf(polis to mobi.giza.compose.nostr.confederation.ConfederationAnswer.ACCEPTED, roomId to mobi.giza.compose.nostr.confederation.ConfederationAnswer.ACCEPTED),
        acceptances = emptyMap(),
    )

    @Test
    fun `a proposal is listed with where it stands`() = renderList(
        ConfederationsUIState.Loaded(
            localChatRoom = localChatRoom,
            proposals = listOf(
                ConfederationsUIState.Item(
                    status = ConfederationStatus.of(
                        proposal(expiresAt = Long.MAX_VALUE),
                        emptyList(), now = 2,
                    ),
                    proposerName = "Polis",
                )
            ),
        )
    ) {
        onNodeWithText("Atlas").assertIsDisplayed()
        onNodeWithText("Open").assertIsDisplayed()
        onNodeWithText("Proposed by Polis").assertIsDisplayed()
        onNodeWithText("Waiting on 1 of 2 groups").assertIsDisplayed()
    }

    @Test
    fun `a group with no proposals says this device holds none`() = renderList(ConfederationsUIState.Loaded(localChatRoom = localChatRoom)) {
        onNodeWithText("This device holds no confederation proposals naming this group").assertIsDisplayed()
    }

    private fun render(propose: ProposeConfederationUIState, assertions: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 400, height = 3000) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) {
                            ProposeConfederationScreen(
                                activeUserPublicKey = "a".repeat(64),
                                chatRoomId = roomId,
                                initialProposeConfederationUIState = propose,
                                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                                confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
                                onNavigateToRouteAndPopUpInclusive = {},
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }
            assertions()
        }

    private fun renderList(state: ConfederationsUIState, assertions: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 400, height = 3000) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) {
                            ConfederationsScreen(
                                activeUserPublicKey = "a".repeat(64),
                                chatRoomId = roomId,
                                initialConfederationsUIState = state,
                                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                                confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
                                onNavigateToRoute = {},
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }
            assertions()
        }

    private fun status(answers: List<com.vitorpamplona.quartz.nip01Core.core.Event> = emptyList()) = ConfederationStatus.of(
        proposal(expiresAt = 4_000_000_000),
        answers, now = 2,
    )

    @Test
    fun `an invited group is offered both answers, and told what accepting discloses`() = renderProposal(
        ConfederationProposalUIState.Loaded(localChatRoom = localChatRoom, status = status(), names = mapOf(polis to "Polis", roomId to "This group"), canSign = true)
    ) {
        onNodeWithText("Atlas").assertIsDisplayed()
        onAllNodesWithText("Coordinated by", substring = true).assertCountEquals(0)
        onNodeWithText("Accepting shows this group's admins and threshold to the admins of every group", substring = true).assertIsDisplayed()
        onNodeWithText("Propose accepting").assertIsDisplayed()
        onNodeWithText("Propose declining").assertIsDisplayed()
    }

    @Test
    fun `while an answer is being signed, the buttons give way to it`() = renderProposal(
        ConfederationProposalUIState.Loaded(localChatRoom = localChatRoom, status = status(), pendingSessionId = "s".repeat(64), canSign = true)
    ) {
        onNodeWithText("Waiting for the group to sign its answer").assertIsDisplayed()
        onAllNodesWithText("Propose accepting").assertCountEquals(0)
    }

    @Test
    fun `a member without a share reads it and is offered nothing`() = renderProposal(
        ConfederationProposalUIState.Loaded(localChatRoom = localChatRoom, status = status(), canSign = false)
    ) {
        onNodeWithText("Atlas").assertIsDisplayed()
        onAllNodesWithText("Propose accepting").assertCountEquals(0)
    }

    private fun renderProposal(state: ConfederationProposalUIState, assertions: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 400, height = 3000) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) {
                            ConfederationProposalScreen(
                                activeUserPublicKey = "a".repeat(64),
                                chatRoomId = roomId,
                                proposalId = "p".padEnd(64, '0'),
                                initialConfederationProposalUIState = state,
                                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                                confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
                                onNavigateToRoute = {},
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }
            assertions()
        }

    private fun ceremony(stage: ConfederationCeremonyStage, approved: Boolean, failure: String? = null) = ConfederationCeremony(
        id = "s".repeat(64), chatRoomId = roomId, proposalId = "p".padEnd(64, '0'),
        userPublicKey = "a".repeat(64), basisJson = "{}", stage = stage,
        approvedAt = if (approved) kotlin.time.Instant.fromEpochSeconds(1) else null, failureReason = failure,
    )

    private fun ritual(stage: ConfederationCeremonyStage, approved: Boolean, failure: String? = null, waiting: List<String> = listOf("Bo")) =
        ConfederationRitualUIState.Loaded(
            ceremony = ceremony(stage, approved, failure),
            name = "Atlas",
            groups = listOf(
                ConfederationRitualUIState.GroupRoles("Polis", 2, listOf("Ana", "Bo", "Cy")),
                ConfederationRitualUIState.GroupRoles("Agora", 2, listOf("Di", "Ed", "Fi")),
            ),
            threshold = 2,
            steps = ConfederationRitualUIState.StepKind.entries.map { ConfederationRitualUIState.Step(it, if (it.ordinal == 0) waiting else listOf("Ana", "Bo")) },
            awaitingJoin = !approved && stage != ConfederationCeremonyStage.FAILED,
        )

    @Test
    fun `a member is asked to join, and told what joining gives them`() = renderRitual(ritual(ConfederationCeremonyStage.WAITING_TO_JOIN, approved = false)) {
        onNodeWithText("Join the key ceremony").assertIsDisplayed()
        onNodeWithText("Joining gives you a share", substring = true).assertIsDisplayed()
        onNodeWithText("Polis: 2 of 3 admins to sign").assertIsDisplayed()
    }

    @Test
    fun `a device that holds no ceremony yet is offered the join, and told the others wait on it`() = renderRitual(
        ConfederationRitualUIState.Joinable(
            name = "Atlas",
            groups = listOf(
                ConfederationRitualUIState.GroupRoles("Polis", 2, listOf("Ana", "Bo", "Cy")),
                ConfederationRitualUIState.GroupRoles("Agora", 2, listOf("Di", "Ed", "Fi")),
            ),
            threshold = 2,
        )
    ) {
        onNodeWithText("The others have started the key ceremony", substring = true).assertIsDisplayed()
        onNodeWithText("Join the key ceremony").assertIsDisplayed()
        onNodeWithText("Agora: 2 of 3 admins to sign").assertIsDisplayed()
        onAllNodesWithText("This device holds no key ceremony for this proposal").assertCountEquals(0)
    }

    @Test
    fun `a running ceremony names whom each step waits on, and can be abandoned`() = renderRitual(ritual(ConfederationCeremonyStage.COLLECTING_HOST_KEYS, approved = true)) {
        onAllNodesWithText("Join the key ceremony").assertCountEquals(0)
        onNodeWithText("Waiting on Bo").assertIsDisplayed()
        onNodeWithText("Abandon the key ceremony").assertIsDisplayed()
    }

    @Test
    fun `an ended ceremony says why`() = renderRitual(ritual(ConfederationCeremonyStage.FAILED, approved = true, failure = "Abandoned by a participant")) {
        onNodeWithText("The ceremony ended: Abandoned by a participant").assertIsDisplayed()
        onAllNodesWithText("Abandon the key ceremony").assertCountEquals(0)
        onNodeWithText("Try the key ceremony again").assertIsDisplayed()
    }

    private fun renderRitual(state: ConfederationRitualUIState, assertions: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 400, height = 3000) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) {
                            ConfederationRitualScreen(
                                activeUserPublicKey = "a".repeat(64),
                                proposalId = "p".padEnd(64, '0'),
                                initialConfederationRitualUIState = state,
                                confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }
            assertions()
        }

    private fun signing(
        stage: ConfederationSigningStage,
        approved: Boolean,
        failure: String? = null,
        kind: Int = 1,
        answers: List<ConfederationSigningAnswer> = listOf(
            ConfederationSigningAnswer("Ana", approvedFor = listOf("Agora")),
            ConfederationSigningAnswer("Bo"),
            ConfederationSigningAnswer("Cy", declinedFor = listOf("Polis")),
        ),
    ) = ConfederationSigningUIState.Loaded(
        attempt = ConfederationSigningAttempt(
            id = "s".repeat(64), confederationId = roomId, proposerPublicKey = polis, userPublicKey = "a".repeat(64),
            eventJson = "{}", stage = stage, approvedAt = if (approved) kotlin.time.Instant.fromEpochSeconds(1) else null, failureReason = failure,
        ),
        event = com.vitorpamplona.quartz.nip01Core.core.Event(
            "e".repeat(64), roomId, 1, kind, emptyArray(),
            if (kind == 0) """{"name":"Atlas"}""" else "The first words of a group of groups", "",
        ),
        answers = answers,
        roleCount = 9,
        groupCount = 3,
    )

    @Test
    fun `a member is asked to approve what the confederation would sign, and sees who has answered`() =
        renderSigning(signing(ConfederationSigningStage.SELECTING, approved = false)) {
            onNodeWithText("The first words of a group of groups").assertIsDisplayed()
            onNodeWithText("Approve").assertIsDisplayed()
            onNodeWithText("Decline").assertIsDisplayed()
            onNodeWithText("Signed by 9 admins of 3 groups together", substring = true).assertIsDisplayed()
            onNodeWithText("Ana").assertIsDisplayed()
            onNodeWithText("Approved").assertIsDisplayed()
        }

    @Test
    fun `somebody seated in several groups is shown answering for each, not as declining`() =
        renderSigning(
            signing(
                ConfederationSigningStage.NONCES, approved = true,
                answers = listOf(ConfederationSigningAnswer("Ana", approvedFor = listOf("Agora", "Polis"), declinedFor = listOf("Ekklesia"))),
            )
        ) {
            onNodeWithText("Approved for Agora, Polis").assertIsDisplayed()
            onNodeWithText("Declined for Ekklesia").assertIsDisplayed()
            onAllNodesWithText("Declined").assertCountEquals(0)
        }

    @Test
    fun `on a profile, a group that had not endorsed it yet is not a refusal`() =
        renderSigning(
            signing(
                ConfederationSigningStage.NONCES, approved = true, kind = 0,
                answers = listOf(
                    ConfederationSigningAnswer("Ana", approvedFor = listOf("Agora"), declinedFor = listOf("Ekklesia")),
                    ConfederationSigningAnswer("Cy", declinedFor = listOf("Ekklesia")),
                ),
            )
        ) {
            onNodeWithText("Approved for Agora").assertIsDisplayed()
            onAllNodesWithText("Not for Ekklesia, which had not endorsed it when signing began").assertCountEquals(2)
            onAllNodesWithText("Declined", substring = true).assertCountEquals(0)
        }

    @Test
    fun `an attempt that did not finish says why, and asks nothing`() =
        renderSigning(signing(ConfederationSigningStage.FAILED, approved = true, failure = "A device restarted while signing")) {
            onNodeWithText("The confederation did not sign it: A device restarted while signing").assertIsDisplayed()
            onAllNodesWithText("Approve").assertCountEquals(0)
        }

    private fun renderSigning(state: ConfederationSigningUIState, assertions: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 400, height = 3000) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) {
                            ConfederationSigningScreen(
                                attemptId = "s".repeat(64),
                                initialConfederationSigningUIState = state,
                                confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }
            assertions()
        }
}
