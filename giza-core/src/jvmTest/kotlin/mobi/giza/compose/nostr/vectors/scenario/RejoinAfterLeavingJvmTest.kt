package mobi.giza.compose.nostr.vectors.scenario

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatMessage

/**
 * A member who is out of a group -- removed by an admin's commit, or gone by its own leave --
 * and is then invited back, rejoins at the Welcome's epoch in the room it already had, and
 * messages flow both ways again.
 *
 * Played on the scenario adapter's real clients (three whole Giza apps over a relay bus), in
 * scenarios written for this rather than vendored from MDK: `readd-after-eviction` covers the
 * removal one way only, and neither MDK vector leaves and comes back.
 */
class RejoinAfterLeavingJvmTest {

    @Test
    fun `a member removed and invited again rejoins, and messages flow both ways`() = runBlocking {
        rejoin(
            out = """
                {"type": "remove_members", "remover": "alice", "members": ["carol"], "pending": "remove-carol"},
                {"type": "acknowledge_outbound", "client": "alice", "publication": "remove-carol", "outcome": "accepted"},
                {"type": "deliver_all"},
                {"type": "tick", "clients": ["bob", "carol"]},
            """,
            outLine = "You were removed from the group",
        )
    }

    @Test
    fun `a member who left and is invited again rejoins, and messages flow both ways`() = runBlocking {
        rejoin(
            // A current-profile room is left by a SelfRemove proposal, which the admin commits
            // on receipt; that commit is the publication alice acknowledges.
            out = """
                {"type": "leave", "client": "carol"},
                {"type": "deliver_all"},
                {"type": "tick", "clients": ["alice"]},
                {"type": "acknowledge_outbound", "client": "alice", "outcome": "accepted"},
                {"type": "deliver_all"},
                {"type": "tick", "clients": ["bob", "carol"]},
            """,
            outLine = "You left the group",
        )
    }

    private suspend fun rejoin(out: String, outLine: String) {
        // Seven steps found the group and exchange a message; then [out]'s, then the invite and its OK.
        val readdAcknowledged = 7 + Regex("\"type\"").findAll(out).count() + 1
        val vector = ScenarioVector.parse(
            "rejoin.v1.json",
            """
            {
              "scenario_name": "rejoin/v1",
              "scenario": {
                "name": "rejoin/v1",
                "spec_version": "2",
                "clients": ["alice", "bob", "carol"],
                "steps": [
                  {"type": "create_group", "creator": "alice", "name": "rejoin", "invitees": ["bob", "carol"], "required_features": [], "pending": "create"},
                  {"type": "acknowledge_outbound", "client": "alice", "publication": "create", "outcome": "accepted"},
                  {"type": "deliver_all"},
                  {"type": "tick", "clients": ["bob", "carol"]},
                  {"type": "send_app_message", "sender": "carol", "payload": "carol:before"},
                  {"type": "deliver_all"},
                  {"type": "tick", "clients": ["alice", "bob"]},
                  $out
                  {"type": "invite_members", "inviter": "alice", "invitees": ["carol"], "pending": "readd-carol"},
                  {"type": "acknowledge_outbound", "client": "alice", "publication": "readd-carol", "outcome": "accepted"},
                  {"type": "deliver_all"},
                  {"type": "tick", "clients": ["bob", "carol"]},
                  {"type": "clear_events", "clients": ["alice", "bob", "carol"]},
                  {"type": "send_app_message", "sender": "carol", "payload": "carol:back"},
                  {"type": "deliver_all"},
                  {"type": "tick", "clients": ["alice", "bob"]},
                  {"type": "send_app_message", "sender": "alice", "payload": "alice:welcome-back"},
                  {"type": "deliver_all"},
                  {"type": "tick", "clients": ["bob", "carol"]},
                  {"type": "observe", "clients": ["alice", "bob", "carol"]}
                ]
              },
              "expected_outcomes": [
                {"type": "pending_resolution", "step_index": $readdAcknowledged, "client": "alice", "pending": "readd-carol", "resolution": "confirmed"},
                {"type": "client_state", "client": "alice", "epoch": 3, "member_count": 3, "received_payloads": ["carol:back"]},
                {"type": "client_state", "client": "bob", "epoch": 3, "member_count": 3, "received_payloads": ["carol:back", "alice:welcome-back"]},
                {"type": "client_state", "client": "carol", "epoch": 3, "member_count": 3, "received_payloads": ["alice:welcome-back"]}
              ]
            }
            """.trimIndent(),
        )
        assertEquals(emptyList(), ScenarioCapabilities.refusals(vector))

        val runner = GizaScenarioRunner(vector)
        val trace = runner.run { clients ->
            val alice = clients.getValue("alice")
            val carol = clients.getValue("carol")
            val roomId = alice.db.chatRoomDao().getChatRoomIdsWithMlsStateForOwner(alice.hex).single()

            // The room carol had, under the same id, live again -- not a second room.
            assertEquals(listOf(roomId), carol.db.chatRoomDao().getChatRoomIdsWithMlsStateForOwner(carol.hex))
            val room = assertNotNull(carol.db.chatRoomDao().findChatRoomById(roomId)).chatRoom
            assertNull(room.leftGroupAt)
            assertNotNull(room.mlsGroupState)

            // Its history kept: what carol said before, and the line that said she was out.
            val lines = carol.db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage }
            assertTrue(lines.any { it.isUserMessage && it.content == "carol:before" }, "carol's earlier message is gone: $lines")
            assertTrue(lines.any { it.messageType == ChatMessage.TYPE_MEMBER_LEFT && it.content == outLine }, "no \"$outLine\" line: $lines")

            // One row per member of the group as joined, none left over from before.
            val participants = carol.db.participantDao().findParticipantsByChatRoomId(roomId).filter { it.deletedAt == null }
            assertEquals(
                listOf(alice.hex, clients.getValue("bob").hex, carol.hex).sorted(),
                participants.map { it.participantPublicKey }.sorted(),
            )
        }
        assertNull(runner.failure)
        assertEquals(emptyList(), ScenarioExpectations.check(vector, trace))
    }
}
