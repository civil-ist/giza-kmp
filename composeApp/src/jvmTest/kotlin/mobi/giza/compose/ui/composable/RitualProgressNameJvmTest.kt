package mobi.giza.compose.ui.composable

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.KeyStateSigningProgress
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A finished ceremony's screen names the group it made, as its transcript line does:
 * the same people may have made more than one group in the room.
 * docs/nip17-multiple-ceremonies.md.
 */
@OptIn(ExperimentalTestApi::class)
class RitualProgressNameJvmTest {

    private fun finished(subject: String?) = DkgSession(
        id = "5e55".repeat(16),
        chatRoomId = "c3a1".repeat(16),
        coordinatorPublicKey = "b".repeat(64),
        userPublicKey = "a".repeat(64),
        threshold = 3,
        participantCount = 3,
        subject = subject,
        stage = DkgRitualStage.COMPLETE,
        hostPublicKey = "02" + "11".repeat(32),
        round1Random = "aa".repeat(32),
        round2AuxRandom = "bb".repeat(32),
        thresholdPublicKey = "03" + "ae".repeat(32),
    )

    private fun render(session: DkgSession, text: String) =
        runDesktopComposeUiTest(width = 400, height = 1600) {
            setContent {
                GizaTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        RitualProgress(
                            session = session,
                            participantCount = 3,
                            activeUserPublicKey = "a".repeat(64),
                            members = emptyList(),
                            hostKeyParticipants = emptySet(),
                            round1Participants = emptySet(),
                            round2Participants = emptySet(),
                            isActionPending = false,
                            adminGroupBlockedOn = emptyList(),
                            keyStateSession = null,
                            isKeyStateSigned = true,
                            isRoomCreated = true,
                            parentChatRoomId = null,
                            isCertified = false,
                            certificateSession = null,
                            onProposeBirthCertificate = {},
                            onProposeKeyState = {},
                            onCreateAdminGroup = {},
                        )
                    }
                }
            }
            onNodeWithText(text).assertExists()
        }

    @Test
    fun `a finished group is named`() = render(finished("Agora"), "{Agora} has a shared key.")

    @Test
    fun `a ceremony from before names keeps its words`() = render(finished(null), "The group has a shared key.")

    private fun signingSession(stage: FrostSigningStage) = FrostSigningSession(
        id = "sign-1",
        chatRoomId = "c3a1".repeat(16),
        coordinatorPublicKey = "b".repeat(64),
        userPublicKey = "b".repeat(64),
        dkgSessionId = "5e55".repeat(16),
        threshold = 3,
        participantCount = 3,
        signerId = 1,
        stage = stage,
    )

    private fun coordinatorSession() = finished("Agora").copy(
        coordinatorPublicKey = "b".repeat(64),
        userPublicKey = "b".repeat(64),
    )

    private fun member(publicKey: String, name: String) = LocalParticipant(
        participant = Participant(
            participantPublicKey = publicKey,
            chatRoomId = "c3a1".repeat(16),
            relayHint = null,
        ),
        profile = Profile(
            publicKey = publicKey,
            displayName = name,
            nostrEventId = "0".repeat(64),
        ),
    )

    @Test
    fun `active key state session shows live nonce count, pending member, and enabled view action`() =
        runDesktopComposeUiTest(width = 400, height = 1600) {
            val activeUser = "b".repeat(64)
            val alice = "a".repeat(64)
            val carol = "c".repeat(64)
            val session = signingSession(FrostSigningStage.COLLECTING_NONCES)
            var opened: FrostSigningSession? = null

            setContent {
                GizaTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        RitualProgress(
                            session = coordinatorSession(),
                            participantCount = 3,
                            activeUserPublicKey = activeUser,
                            members = listOf(
                                member(alice, "alice"),
                                member(activeUser, "bob"),
                                member(carol, "carol"),
                            ),
                            hostKeyParticipants = emptySet(),
                            round1Participants = emptySet(),
                            round2Participants = emptySet(),
                            isActionPending = false,
                            adminGroupBlockedOn = emptyList(),
                            keyStateSession = session,
                            keyStateSigningProgress = KeyStateSigningProgress(
                                offeredNonce = setOf(alice, activeUser),
                                signed = emptySet(),
                                waitingOn = setOf(carol),
                            ),
                            isKeyStateSigned = false,
                            isRoomCreated = false,
                            parentChatRoomId = null,
                            isCertified = false,
                            certificateSession = null,
                            onProposeBirthCertificate = {},
                            onProposeKeyState = {},
                            onOpenSigningSession = { opened = it },
                            onCreateAdminGroup = {},
                        )
                    }
                }
            }

            onNodeWithText("Collecting nonces: 2 of 3").assertExists()
            onNodeWithText("Waiting on carol").assertExists()
            onNodeWithText("Agree the group's signing key").assertDoesNotExist()
            onNodeWithText("View signing request").assertIsEnabled().performClick()
            assertEquals(session.id, opened?.id)
        }

    @Test
    fun `active key state session in partial signature stage shows signature count and waiting member`() =
        runDesktopComposeUiTest(width = 400, height = 1600) {
            val activeUser = "b".repeat(64)
            val alice = "a".repeat(64)
            val carol = "c".repeat(64)

            setContent {
                GizaTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        RitualProgress(
                            session = coordinatorSession(),
                            participantCount = 3,
                            activeUserPublicKey = activeUser,
                            members = listOf(
                                member(alice, "alice"),
                                member(activeUser, "bob"),
                                member(carol, "carol"),
                            ),
                            hostKeyParticipants = emptySet(),
                            round1Participants = emptySet(),
                            round2Participants = emptySet(),
                            isActionPending = false,
                            adminGroupBlockedOn = emptyList(),
                            keyStateSession = signingSession(FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES),
                            keyStateSigningProgress = KeyStateSigningProgress(
                                offeredNonce = setOf(alice, activeUser, carol),
                                signed = setOf(alice, activeUser),
                                waitingOn = setOf(carol),
                            ),
                            isKeyStateSigned = false,
                            isRoomCreated = false,
                            parentChatRoomId = null,
                            isCertified = false,
                            certificateSession = null,
                            onProposeBirthCertificate = {},
                            onProposeKeyState = {},
                            onOpenSigningSession = {},
                            onCreateAdminGroup = {},
                        )
                    }
                }
            }

            onNodeWithText("Collecting signatures: 2 of 3").assertExists()
            onNodeWithText("Waiting on carol").assertExists()
        }

    @Test
    fun `failed key state session hides view request button and offers retry to coordinator`() =
        runDesktopComposeUiTest(width = 400, height = 1600) {
            val activeUser = "b".repeat(64)
            var retried = false

            setContent {
                GizaTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        RitualProgress(
                            session = coordinatorSession(),
                            participantCount = 3,
                            activeUserPublicKey = activeUser,
                            members = emptyList(),
                            hostKeyParticipants = emptySet(),
                            round1Participants = emptySet(),
                            round2Participants = emptySet(),
                            isActionPending = false,
                            adminGroupBlockedOn = emptyList(),
                            keyStateSession = signingSession(FrostSigningStage.FAILED),
                            keyStateSigningProgress = null,
                            isKeyStateSigned = false,
                            isRoomCreated = false,
                            parentChatRoomId = null,
                            isCertified = false,
                            certificateSession = null,
                            onProposeBirthCertificate = {},
                            onProposeKeyState = { retried = true },
                            onOpenSigningSession = {},
                            onCreateAdminGroup = {},
                        )
                    }
                }
            }

            onNodeWithText("View signing request").assertDoesNotExist()
            onNodeWithText("Agree the group's signing key").assertIsEnabled().performClick()
            assertEquals(true, retried)
        }

    @Test
    fun `non-coordinator with signed key state and no room yet sees explicit waiting state and hint`() =
        runDesktopComposeUiTest(width = 400, height = 1600) {
            val alice = "a".repeat(64)
            val bob = "b".repeat(64)

            setContent {
                GizaTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        RitualProgress(
                            session = finished("FrostTest2"),
                            participantCount = 3,
                            activeUserPublicKey = alice,
                            members = listOf(
                                member(bob, "androidtest1"),
                                member(alice, "El Flaco"),
                            ),
                            hostKeyParticipants = emptySet(),
                            round1Participants = emptySet(),
                            round2Participants = emptySet(),
                            isActionPending = false,
                            adminGroupBlockedOn = emptyList(),
                            keyStateSession = null,
                            isKeyStateSigned = true,
                            isRoomCreated = false,
                            parentChatRoomId = null,
                            isCertified = false,
                            certificateSession = null,
                            onProposeBirthCertificate = {},
                            onProposeKeyState = {},
                            onCreateAdminGroup = {},
                        )
                    }
                }
            }

            onNodeWithText("Waiting for androidtest1 to create the room and invite this device…").assertExists()
            onNodeWithText(
                "If you use this account on another device or client and the room does not appear, check that this device has an active key package and ask androidtest1 to invite you again."
            ).assertExists()
            onNodeWithText("Open the room").assertDoesNotExist()
            onNodeWithText("Create the admin room").assertDoesNotExist()
        }
}
