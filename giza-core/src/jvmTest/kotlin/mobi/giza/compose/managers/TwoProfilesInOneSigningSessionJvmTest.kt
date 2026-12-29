package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.repository.ChatRepository

/**
 * Two profiles on one phone in one signing session (docs/two-profiles-in-one-group.md, D3).
 *
 * A signing session's id is its coordinator's, carried on every message, so while the
 * row was keyed by it alone the second profile on a phone found the first one's row and
 * signed out of it -- the first one's signer id, its nonce seed, its share. Each is a
 * signer of its own, and each has to put a nonce of its own on the wire.
 *
 * Driven end to end: a real ceremony makes the key, and the key state its coordinator
 * then asks the group to sign is the session under test, which every member's device
 * signs without being asked (docs/automatic-key-ceremony.md, Phase 7).
 */
class TwoProfilesInOneSigningSessionJvmTest {

    private val chatRepository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        override suspend fun createMarmotGroup(
            ceremony: DkgSession,
            ceremonyRoom: LocalChatRoom,
            keyPair: KeyPair,
            parentChatRoomId: HexKey?,
        ): MarmotGroupCreation.Outcome = MarmotGroupCreation.Outcome.Failed("not this test's")
    }

    // ---- reads, as a profile ----------------------------------------------------------------------------------

    private suspend fun signing(network: CeremonyNetwork, member: CeremonyNetwork.Device, sessionId: String): FrostSigningSession? =
        member.db.frostSigningSessionDao().getSessionById(sessionId, member.publicKey)

    private suspend fun items(member: CeremonyNetwork.Device, sessionId: String): List<FrostSigningItem> =
        member.db.frostSigningSessionDao().getItems(sessionId, member.publicKey)

    @Test
    fun `two profiles in one signing session each contribute their own nonce`(): Unit = runBlocking {
        CeremonyNetwork.nip17(size = 3, subject = "Two profiles, one key", onOneDevice = 2).use { network ->
            val (alice, bob, carol) = network.devices

            val ceremony = network.propose(threshold = 2)
            network.deliverUntilQuiet()
            network.devices.drop(1).forEach { network.approve(it, ceremony.id, DkgApprovalStep.HOST_KEY) }
            network.deliverUntilQuiet()
            network.devices.forEach {
                assertEquals(DkgRitualStage.COMPLETE, network.session(it, ceremony.id)?.stage, "$it finished the ceremony")
            }

            assertEquals(
                CeremonyFollowThrough.Step.Proposed("key state"),
                CeremonyFollowThrough.takeNextStep(alice.db, chatRepository, assertNotNull(network.session(alice, ceremony.id)), alice.keys),
            )
            val sessionId = assertNotNull(FrostSigningEvents.parseSessionId(network.sent(alice, FrostSigningEvents.PROPOSAL).single().tags))
            network.deliverUntilQuiet()

            val rows = network.devices.associateWith { member ->
                assertNotNull(signing(network, member, sessionId), "$member has the signing session")
            }
            rows.forEach { (member, row) ->
                assertEquals(member.publicKey, row.userPublicKey)
                assertNotNull(row.signApprovedAt, "$member signed its own key state without being asked")
            }
            assertEquals(3, rows.values.map { it.signerId }.toSet().size, "three signers, three ids")

            listOf(alice, bob, carol).forEach { member ->
                assertEquals(1, network.sent(member, FrostSigningEvents.NONCE).size, "$member put a nonce of its own on the wire")
            }
            assertNotEquals(
                network.sent(alice, FrostSigningEvents.NONCE).single().content,
                network.sent(bob, FrostSigningEvents.NONCE).single().content,
                "and the two profiles on the phone sent different ones",
            )
            assertEquals(1, items(alice, sessionId).size)
            assertEquals(1, items(bob, sessionId).size, "each profile holds the item it signs")

            val roomId = SharedKeyDerivation.marmotGroupId(assertNotNull(network.session(alice, ceremony.id)?.thresholdPublicKey))
            assertTrue(
                GroupKeyStateManager.stateAmong(alice.db.groupSignedEventDao().getByKind(GroupKeyStateEvent.KIND), roomId) != null,
                "and the group's key state is signed",
            )
        }
    }
}
