package mobi.giza.compose.nostr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage

class AgentApprovalsTest {
    private val agentA = "a".repeat(64)
    private val agentB = "b".repeat(64)
    private val human = "c".repeat(64)
    private val promptId = "1".repeat(64)
    private val rootId = "2".repeat(64)

    private fun localMsg(
        id: Long,
        sender: String,
        type: String,
        content: String,
        isUser: Boolean = false,
        innerId: String? = null,
        threadRoot: String? = null,
        epochSec: Long = 1_800_000_000L,
    ) = LocalChatMessage(
        chatMessage = ChatMessage(
            id = id,
            senderPublicKey = sender,
            isUserMessage = isUser,
            giftWrapPayloadId = null,
            marmotGroupEventId = null,
            marmotInnerEventId = innerId,
            chatRoomId = "room",
            content = content,
            messageType = type,
            threadRootEventId = threadRoot,
            createdAt = Instant.fromEpochSeconds(epochSec),
        ),
        profile = null,
    )

    @Test
    fun `extractApprovalRequest validates tags and fails closed to deny-only when choices are absent`() {
        val full = AgentApprovals.extractApprovalRequest(
            tags = arrayOf(
                arrayOf("giza-approval", "req-1234-abcd"),
                arrayOf("giza-approval-choices", "once,session,deny"),
                arrayOf("giza-approval-reason", "script execution via -e/-c flag"),
                arrayOf("giza-approval-command", "python3 -c 'print(1)'"),
                arrayOf("giza-approval-expires", "1900000300"),
            ),
            content = "fallback text",
        )
        assertNotNull(full)
        assertEquals("req-1234-abcd", full.requestId)
        assertEquals("req-1234", full.shortId)
        assertEquals(
            listOf(
                AgentApprovals.ApprovalChoice.ONCE,
                AgentApprovals.ApprovalChoice.SESSION,
                AgentApprovals.ApprovalChoice.DENY,
            ),
            full.allowedChoices,
        )
        assertEquals(1_900_000_300L, full.expiresAtEpochSec)

        // Missing or bogus choices fail closed to deny-only (never widens permissions).
        val denyOnly = AgentApprovals.extractApprovalRequest(
            tags = arrayOf(
                arrayOf("giza-approval", "req-deny-only"),
                arrayOf("giza-approval-choices", "bogus,invalid"),
                arrayOf("giza-approval-command", "rm -rf /tmp/test"),
            ),
            content = "",
        )
        assertNotNull(denyOnly)
        assertEquals(listOf(AgentApprovals.ApprovalChoice.DENY), denyOnly.allowedChoices)

        // Missing command or malformed request_id is ignored cleanly.
        assertNull(
            AgentApprovals.extractApprovalRequest(
                tags = arrayOf(arrayOf("giza-approval", "bad id with spaces"), arrayOf("giza-approval-command", "ls")),
                content = "",
            )
        )
        assertNull(
            AgentApprovals.extractApprovalRequest(
                tags = arrayOf(arrayOf("giza-approval", "req-no-cmd")),
                content = "",
            )
        )
    }

    @Test
    fun `extractApprovalReply requires single unambiguous target pubkey and round-trips assembleApprovalReplyTags`() {
        val tags = AgentApprovals.assembleApprovalReplyTags(
            requestId = "req-a7c3",
            choice = AgentApprovals.ApprovalChoice.ONCE,
            targetAgentPubkey = agentA,
            promptEventId = promptId,
            threadRootEventId = rootId,
        )
        val parsed = AgentApprovals.extractApprovalReply(tags, "Approved once (req-a7c3)")
        assertNotNull(parsed)
        assertEquals("req-a7c3", parsed.requestId)
        assertEquals(AgentApprovals.ApprovalChoice.ONCE, parsed.parsedChoice)
        assertEquals(agentA, parsed.targetAgentPubkey)
        assertEquals(promptId, parsed.promptEventId)

        // Multi-target p tags must be rejected so one message cannot settle two agents.
        val ambiguous = AgentApprovals.extractApprovalReply(
            tags = arrayOf(
                arrayOf("p", agentA),
                arrayOf("p", agentB),
                arrayOf("giza-approval-reply", "req-a7c3", "once"),
            ),
            content = "ambiguous",
        )
        assertNull(ambiguous)
    }

    @Test
    fun `decisions bind strictly to requestId and agentPubkey and earliest valid decision wins`() {
        val req = AgentApprovals.ApprovalRequest(
            requestId = "shared-id",
            command = "echo hi",
            reason = "test",
            choices = listOf("once", "deny"),
            expiresAtEpochSec = 1_800_000_300L,
        )
        val promptA = localMsg(
            id = 1,
            sender = agentA,
            type = ChatMessage.TYPE_AGENT_APPROVAL,
            content = AgentApprovals.encodeRequest(req),
            innerId = promptId,
            epochSec = 1_800_000_000L,
        )
        val promptB = localMsg(
            id = 2,
            sender = agentB,
            type = ChatMessage.TYPE_AGENT_APPROVAL,
            content = AgentApprovals.encodeRequest(req),
            innerId = "4".repeat(64),
            epochSec = 1_800_000_001L,
        )
        val replyForAFirst = localMsg(
            id = 3,
            sender = human,
            isUser = true,
            type = ChatMessage.TYPE_AGENT_APPROVAL_REPLY,
            content = AgentApprovals.encodeReply(
                AgentApprovals.ApprovalReply(
                    requestId = "shared-id",
                    choice = "once",
                    targetAgentPubkey = agentA,
                    promptEventId = promptId,
                )
            ),
            epochSec = 1_800_000_010L,
        )
        val replyForASecond = localMsg(
            id = 4,
            sender = human,
            isUser = true,
            type = ChatMessage.TYPE_AGENT_APPROVAL_REPLY,
            content = AgentApprovals.encodeReply(
                AgentApprovals.ApprovalReply(
                    requestId = "shared-id",
                    choice = "deny",
                    targetAgentPubkey = agentA,
                    promptEventId = promptId,
                )
            ),
            epochSec = 1_800_000_020L,
        )

        val all = listOf(replyForASecond, replyForAFirst, promptB, promptA)
        val decisions = AgentApprovals.resolveDecisions(all)

        val resA = AgentApprovals.resolutionFor(promptA, req, decisions, nowEpochSec = 1_800_000_050L)
        assertIs<AgentApprovals.ApprovalResolution.Decided>(resA)
        assertEquals(AgentApprovals.ApprovalChoice.ONCE, resA.choice)

        // Reply addressed to agentA MUST NOT settle agentB's prompt even with identical requestId.
        val resBPending = AgentApprovals.resolutionFor(promptB, req, decisions, nowEpochSec = 1_800_000_050L)
        assertIs<AgentApprovals.ApprovalResolution.Pending>(resBPending)

        val pendingNow = AgentApprovals.pendingApprovals(all, decisions, nowEpochSec = 1_800_000_050L)
        assertEquals(listOf(promptB.chatMessage.id), pendingNow.map { it.message.chatMessage.id })

        // Past expiry, unsettled prompt transitions to Expired and drops out of pendingApprovals.
        val resBExpired = AgentApprovals.resolutionFor(promptB, req, decisions, nowEpochSec = 1_800_000_301L)
        assertIs<AgentApprovals.ApprovalResolution.Expired>(resBExpired)
        assertTrue(AgentApprovals.pendingApprovals(all, decisions, nowEpochSec = 1_800_000_301L).isEmpty())
    }

    @Test
    fun `previewText formats human readable summary without leaking raw JSON`() {
        val req = AgentApprovals.ApprovalRequest(
            requestId = "req-7777",
            command = "secret-cmd --flag",
            reason = "script execution via -e/-c flag",
            choices = listOf("once", "deny"),
        )
        val encoded = AgentApprovals.encodeRequest(req)
        assertEquals("Command approval needed: script execution via -e/-c flag", AgentApprovals.previewText(encoded))
        assertTrue(!AgentApprovals.previewText(encoded).contains("secret-cmd"))
    }

    @Test
    fun `rejects self-settlement, missing or mismatched promptEventId, unoffered choices, and late post-expiry replies`() {
        val req = AgentApprovals.ApprovalRequest(
            requestId = "req-hardened",
            command = "rm -rf /tmp/x",
            reason = "cleanup",
            choices = listOf("once", "deny"),
            expiresAtEpochSec = 1_800_000_300L,
        )
        val promptA = localMsg(
            id = 10,
            sender = agentA,
            type = ChatMessage.TYPE_AGENT_APPROVAL,
            content = AgentApprovals.encodeRequest(req),
            innerId = promptId,
            epochSec = 1_800_000_000L,
        )
        // 1. Self-settlement by agentA itself.
        val selfReply = localMsg(
            id = 11,
            sender = agentA,
            type = ChatMessage.TYPE_AGENT_APPROVAL_REPLY,
            content = AgentApprovals.encodeReply(
                AgentApprovals.ApprovalReply(
                    requestId = "req-hardened",
                    choice = "once",
                    targetAgentPubkey = agentA,
                    promptEventId = promptId,
                )
            ),
            epochSec = 1_800_000_010L,
        )
        // 2. Missing promptEventId.
        val missingPromptRef = localMsg(
            id = 12,
            sender = human,
            type = ChatMessage.TYPE_AGENT_APPROVAL_REPLY,
            content = AgentApprovals.encodeReply(
                AgentApprovals.ApprovalReply(
                    requestId = "req-hardened",
                    choice = "once",
                    targetAgentPubkey = agentA,
                    promptEventId = null,
                )
            ),
            epochSec = 1_800_000_011L,
        )
        // 3. Mismatched promptEventId.
        val wrongPromptRef = localMsg(
            id = 13,
            sender = human,
            type = ChatMessage.TYPE_AGENT_APPROVAL_REPLY,
            content = AgentApprovals.encodeReply(
                AgentApprovals.ApprovalReply(
                    requestId = "req-hardened",
                    choice = "once",
                    targetAgentPubkey = agentA,
                    promptEventId = "9".repeat(64),
                )
            ),
            epochSec = 1_800_000_012L,
        )
        // 4. Choice never offered by prompt ("always" not in ["once", "deny"]).
        val unofferedChoice = localMsg(
            id = 14,
            sender = human,
            type = ChatMessage.TYPE_AGENT_APPROVAL_REPLY,
            content = AgentApprovals.encodeReply(
                AgentApprovals.ApprovalReply(
                    requestId = "req-hardened",
                    choice = "always",
                    targetAgentPubkey = agentA,
                    promptEventId = promptId,
                )
            ),
            epochSec = 1_800_000_013L,
        )
        // 5. Late reply stamped at/after expiresAtEpochSec.
        val lateReply = localMsg(
            id = 15,
            sender = human,
            type = ChatMessage.TYPE_AGENT_APPROVAL_REPLY,
            content = AgentApprovals.encodeReply(
                AgentApprovals.ApprovalReply(
                    requestId = "req-hardened",
                    choice = "once",
                    targetAgentPubkey = agentA,
                    promptEventId = promptId,
                )
            ),
            epochSec = 1_800_000_300L,
        )

        val invalidMessages = listOf(promptA, selfReply, missingPromptRef, wrongPromptRef, unofferedChoice, lateReply)
        val decisions = AgentApprovals.resolveDecisions(invalidMessages)
        assertTrue(decisions.isEmpty(), "None of the forged/invalid/late replies may settle the prompt")
        assertIs<AgentApprovals.ApprovalResolution.Pending>(
            AgentApprovals.resolutionFor(promptA, req, decisions, nowEpochSec = 1_800_000_050L)
        )
        assertIs<AgentApprovals.ApprovalResolution.Expired>(
            AgentApprovals.resolutionFor(promptA, req, decisions, nowEpochSec = 1_800_000_301L)
        )
    }

    @Test
    fun `extractApprovalReply rejects multiple distinct e-reply tags, duplicate reply tags, and malformed p tags`() {
        val prompt1 = "1".repeat(64)
        val prompt2 = "2".repeat(64)
        // Multiple distinct e/reply tags must return null so UI and bridge never settle different prompts.
        val multiEReply = arrayOf(
            arrayOf(AgentApprovals.TAG_REPLY, "req-1", "once"),
            arrayOf("p", agentA),
            arrayOf("e", prompt1, "", "reply"),
            arrayOf("e", prompt2, "", "reply"),
        )
        assertNull(AgentApprovals.extractApprovalReply(multiEReply, "/approve req-1 once"))

        // Duplicate identical e/reply tag is unambiguous and allowed.
        val dupIdenticalEReply = arrayOf(
            arrayOf(AgentApprovals.TAG_REPLY, "req-1", "once"),
            arrayOf("p", agentA),
            arrayOf("e", prompt1, "", "reply"),
            arrayOf("e", prompt1, "", "reply"),
        )
        val parsed = AgentApprovals.extractApprovalReply(dupIdenticalEReply, "/approve req-1 once")
        assertNotNull(parsed)
        assertEquals(prompt1, parsed.promptEventId)

        // Duplicate giza-approval-reply tag fails closed.
        val dupReplyTag = arrayOf(
            arrayOf(AgentApprovals.TAG_REPLY, "req-1", "once"),
            arrayOf(AgentApprovals.TAG_REPLY, "req-1", "always"),
            arrayOf("p", agentA),
            arrayOf("e", prompt1, "", "reply"),
        )
        assertNull(AgentApprovals.extractApprovalReply(dupReplyTag, "/approve req-1 once"))

        // Malformed p tag fails closed.
        val malformedPTag = arrayOf(
            arrayOf(AgentApprovals.TAG_REPLY, "req-1", "once"),
            arrayOf("p", agentA),
            arrayOf("p", "not-hex"),
            arrayOf("e", prompt1, "", "reply"),
        )
        assertNull(AgentApprovals.extractApprovalReply(malformedPTag, "/approve req-1 once"))
    }
}
