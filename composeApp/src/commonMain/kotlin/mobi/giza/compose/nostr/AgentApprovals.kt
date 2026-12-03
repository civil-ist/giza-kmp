package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage

/**
 * Structured wire codec, persistence serialization, and transcript status resolution for
 * multi-agent command approval prompts (`TYPE_AGENT_APPROVAL`) and directed approval replies
 * (`TYPE_AGENT_APPROVAL_REPLY`) carried on standard `kind:9` (`ChatEvent.KIND`) Marmot rumors.
 *
 * Wire tags on agent approval prompt:
 * - `["giza-approval", "<request_id>"]`
 * - `["giza-approval-choices", "once,session,always,deny"]`
 * - `["giza-approval-reason", "<reason>"]`
 * - `["giza-approval-command", "<full_command>"]`
 * - Optional: `["giza-approval-expires", "<unix_epoch_seconds>"]`
 *
 * Wire tags on directed human decision:
 * - `["giza-approval-reply", "<request_id>", "<choice>"]`
 * - `["p", "<agent_pubkey_hex>"]` (exactly one distinct target agent pubkey)
 * - Optional: `["e", "<prompt_event_id>", "", "reply"]`
 * - Optional: `["e", "<thread_root_id>", "", "root"]`
 *
 * Backward-compatible: clients unaware of `giza-approval*` ignore the tags and display the
 * plain-text fallback content (`Reply to this message or @agent /approve <short_id> ...`).
 */
object AgentApprovals {
    const val TAG_APPROVAL = "giza-approval"
    const val TAG_CHOICES = "giza-approval-choices"
    const val TAG_REASON = "giza-approval-reason"
    const val TAG_COMMAND = "giza-approval-command"
    const val TAG_EXPIRES = "giza-approval-expires"
    const val TAG_REPLY = "giza-approval-reply"

    private const val MAX_COMMAND_CHARS = 16_384
    private const val MAX_REASON_CHARS = 512
    private val REQUEST_ID_REGEX = Regex("^[A-Za-z0-9._:-]{1,128}$")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    enum class ApprovalChoice(val wireName: String) {
        ONCE("once"),
        SESSION("session"),
        ALWAYS("always"),
        DENY("deny");

        companion object {
            fun fromWireOrNull(raw: String?): ApprovalChoice? =
                raw?.trim()?.lowercase()?.let { normalized ->
                    entries.firstOrNull { it.wireName == normalized }
                }
        }
    }

    @Serializable
    data class ApprovalRequest(
        val requestId: String,
        val command: String,
        val reason: String = "",
        val choices: List<String> = listOf(ApprovalChoice.DENY.wireName),
        val expiresAtEpochSec: Long? = null,
        val fallbackText: String = "",
    ) {
        val shortId: String
            get() = requestId.take(8)

        val allowedChoices: List<ApprovalChoice>
            get() {
                val parsed = choices.mapNotNull { ApprovalChoice.fromWireOrNull(it) }.distinct()
                return if (ApprovalChoice.DENY in parsed) parsed else parsed + ApprovalChoice.DENY
            }

        fun isExpired(nowEpochSec: Long): Boolean =
            expiresAtEpochSec != null && nowEpochSec >= expiresAtEpochSec
    }

    @Serializable
    data class ApprovalReply(
        val requestId: String,
        val choice: String,
        val targetAgentPubkey: HexKey,
        val promptEventId: HexKey? = null,
        val fallbackText: String = "",
    ) {
        val parsedChoice: ApprovalChoice?
            get() = ApprovalChoice.fromWireOrNull(choice)
    }

    data class ApprovalKey(
        val requestId: String,
        val agentPubkey: HexKey,
    )

    sealed interface ApprovalResolution {
        data object Pending : ApprovalResolution
        data object Expired : ApprovalResolution
        data class Decided(
            val choice: ApprovalChoice,
            val deciderPubkey: HexKey,
            val deciderIsUser: Boolean,
            val deciderDisplayName: String?,
        ) : ApprovalResolution
    }

    data class PendingApprovalItem(
        val message: LocalChatMessage,
        val request: ApprovalRequest,
    )

    fun isValidRequestId(raw: String?): Boolean =
        raw != null && REQUEST_ID_REGEX.matches(raw.trim())

    fun encodeRequest(request: ApprovalRequest): String = json.encodeToString(request)

    fun decodeRequestOrNull(encoded: String): ApprovalRequest? =
        runCatching { json.decodeFromString<ApprovalRequest>(encoded) }
            .getOrNull()
            ?.takeIf { isValidRequestId(it.requestId) && it.command.isNotBlank() }

    fun encodeReply(reply: ApprovalReply): String = json.encodeToString(reply)

    fun decodeReplyOrNull(encoded: String): ApprovalReply? =
        runCatching { json.decodeFromString<ApprovalReply>(encoded) }
            .getOrNull()
            ?.takeIf {
                isValidRequestId(it.requestId) &&
                    it.parsedChoice != null &&
                    ChatThreads.normalizeEventIdOrNull(it.targetAgentPubkey) != null
            }

    /**
     * Parses a `kind:9` rumor's tags into an [ApprovalRequest], or null if this rumor is not a
     * valid structured agent command approval prompt.
     */
    fun extractApprovalRequest(tags: Array<Array<String>>, content: String): ApprovalRequest? {
        var requestId: String? = null
        var command: String? = null
        var reason = ""
        var rawChoices: String? = null
        var expiresAt: Long? = null

        for (tag in tags) {
            if (tag.size < 2) continue
            when (tag[0]) {
                TAG_APPROVAL -> {
                    val candidate = tag[1].trim()
                    if (REQUEST_ID_REGEX.matches(candidate)) requestId = candidate
                }
                TAG_COMMAND -> {
                    if (tag[1].isNotBlank() && tag[1].length <= MAX_COMMAND_CHARS) {
                        command = tag[1]
                    }
                }
                TAG_REASON -> {
                    reason = tag[1].trim().take(MAX_REASON_CHARS)
                }
                TAG_CHOICES -> {
                    rawChoices = tag[1]
                }
                TAG_EXPIRES -> {
                    val parsed = tag[1].trim().toLongOrNull()
                    if (parsed != null && parsed > 0L) expiresAt = parsed
                }
            }
        }

        val resolvedId = requestId ?: return null
        val resolvedCommand = command ?: return null

        // Fail closed: unknown or missing choices default to deny-only rather than widening permissions.
        val parsedChoices = rawChoices
            ?.split(",")
            ?.mapNotNull { ApprovalChoice.fromWireOrNull(it)?.wireName }
            ?.distinct()
            .orEmpty()
        val finalChoices = when {
            parsedChoices.isEmpty() -> listOf(ApprovalChoice.DENY.wireName)
            ApprovalChoice.DENY.wireName in parsedChoices -> parsedChoices
            else -> parsedChoices + ApprovalChoice.DENY.wireName
        }

        return ApprovalRequest(
            requestId = resolvedId,
            command = resolvedCommand,
            reason = reason,
            choices = finalChoices,
            expiresAtEpochSec = expiresAt,
            fallbackText = content,
        )
    }

    /**
     * Parses a `kind:9` rumor's tags into an [ApprovalReply], or null if not a valid unambiguous
     * decision addressed to a single agent pubkey.
     */
    fun extractApprovalReply(tags: Array<Array<String>>, content: String): ApprovalReply? {
        var requestId: String? = null
        var choice: ApprovalChoice? = null
        var promptEventId: HexKey? = null
        val targetPubkeys = LinkedHashSet<HexKey>()

        for (tag in tags) {
            if (tag.size >= 3 && tag[0] == TAG_REPLY) {
                val candidateId = tag[1].trim()
                val candidateChoice = ApprovalChoice.fromWireOrNull(tag[2])
                if (REQUEST_ID_REGEX.matches(candidateId) && candidateChoice != null) {
                    requestId = candidateId
                    choice = candidateChoice
                }
            } else if (tag.size >= 2 && tag[0] == "p") {
                ChatThreads.normalizeEventIdOrNull(tag[1])?.let { targetPubkeys += it }
            } else if (tag.size >= 4 && tag[0] == "e" && tag[3] == "reply") {
                ChatThreads.normalizeEventIdOrNull(tag[1])?.let { promptEventId = it }
            }
        }

        val resolvedId = requestId ?: return null
        val resolvedChoice = choice ?: return null
        val singleTarget = targetPubkeys.singleOrNull() ?: return null

        return ApprovalReply(
            requestId = resolvedId,
            choice = resolvedChoice.wireName,
            targetAgentPubkey = singleTarget,
            promptEventId = promptEventId,
            fallbackText = content,
        )
    }

    /**
     * Assembles the `kind:9` rumor tags for an unambiguous directed approval decision.
     */
    fun assembleApprovalReplyTags(
        requestId: String,
        choice: ApprovalChoice,
        targetAgentPubkey: HexKey,
        promptEventId: HexKey? = null,
        threadRootEventId: HexKey? = null,
        targetRelayHint: String? = null,
    ): Array<Array<String>> {
        val cleanId = requestId.trim()
        require(isValidRequestId(cleanId)) { "Invalid approval request_id: $requestId" }
        val normalizedTarget = ChatThreads.normalizeEventIdOrNull(targetAgentPubkey)
            ?: throw IllegalArgumentException("targetAgentPubkey must be 64-char hex")
        val normalizedRoot = ChatThreads.normalizeEventIdOrNull(threadRootEventId)
        val normalizedPrompt = ChatThreads.normalizeEventIdOrNull(promptEventId)

        val tags = ArrayList<Array<String>>(4)
        if (normalizedRoot != null) {
            tags += arrayOf("e", normalizedRoot, "", "root")
        }
        if (normalizedPrompt != null && normalizedPrompt != normalizedRoot) {
            tags += arrayOf("e", normalizedPrompt, "", "reply")
        } else if (normalizedPrompt != null) {
            // Prompt itself is the thread root — still tag reply so bridge matches reply_to_event_id.
            tags += arrayOf("e", normalizedPrompt, "", "reply")
        }
        if (!targetRelayHint.isNullOrBlank()) {
            tags += arrayOf("p", normalizedTarget, targetRelayHint)
        } else {
            tags += arrayOf("p", normalizedTarget)
        }
        tags += arrayOf(TAG_REPLY, cleanId, choice.wireName)
        return tags.toTypedArray()
    }

    fun formatFallbackReplyText(choice: ApprovalChoice, requestId: String): String {
        val shortId = requestId.trim().take(8)
        return when (choice) {
            ApprovalChoice.ONCE -> "Approved once ($shortId)"
            ApprovalChoice.SESSION -> "Allowed for session ($shortId)"
            ApprovalChoice.ALWAYS -> "Allowed permanently ($shortId)"
            ApprovalChoice.DENY -> "Denied ($shortId)"
        }
    }

    fun formatDecisionLabel(choice: ApprovalChoice): String = when (choice) {
        ApprovalChoice.ONCE -> "Approved once"
        ApprovalChoice.SESSION -> "Allowed for session"
        ApprovalChoice.ALWAYS -> "Allowed permanently"
        ApprovalChoice.DENY -> "Denied"
    }

    fun previewText(encodedContent: String): String {
        val req = decodeRequestOrNull(encodedContent) ?: return "Command approval needed"
        return if (req.reason.isNotBlank()) {
            "Command approval needed: ${req.reason}"
        } else {
            "Command approval needed (${req.shortId})"
        }
    }

    fun replyPreviewText(encodedContent: String): String {
        val reply = decodeReplyOrNull(encodedContent) ?: return encodedContent
        val choice = reply.parsedChoice ?: return reply.fallbackText.ifBlank { encodedContent }
        return formatFallbackReplyText(choice, reply.requestId)
    }

    /**
     * Resolves all structured [ChatMessage.TYPE_AGENT_APPROVAL_REPLY] settlements present in
     * [messages], keyed strictly by `(requestId, targetAgentPubkey)`.
     *
     * Chronologically earliest valid reply wins so duplicate clicks cannot overwrite the first
     * decision.
     */
    fun resolveDecisions(messages: List<LocalChatMessage>): Map<ApprovalKey, ApprovalResolution.Decided> {
        val sortedReplies = messages
            .filter { it.chatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL_REPLY }
            .sortedWith(compareBy<LocalChatMessage>({ it.chatMessage.createdAt }, { it.chatMessage.id }))

        val decisions = LinkedHashMap<ApprovalKey, ApprovalResolution.Decided>()
        for (item in sortedReplies) {
            val reply = decodeReplyOrNull(item.chatMessage.content) ?: continue
            val choice = reply.parsedChoice ?: continue
            val target = ChatThreads.normalizeEventIdOrNull(reply.targetAgentPubkey) ?: continue
            val key = ApprovalKey(requestId = reply.requestId, agentPubkey = target)
            if (key !in decisions) {
                decisions[key] = ApprovalResolution.Decided(
                    choice = choice,
                    deciderPubkey = item.chatMessage.senderPublicKey,
                    deciderIsUser = item.chatMessage.isUserMessage,
                    deciderDisplayName = item.profile?.humanReadableNameOrPubkey(),
                )
            }
        }
        return decisions
    }

    fun resolutionFor(
        promptMessage: LocalChatMessage,
        request: ApprovalRequest,
        decisions: Map<ApprovalKey, ApprovalResolution.Decided>,
        nowEpochSec: Long,
    ): ApprovalResolution {
        val key = ApprovalKey(
            requestId = request.requestId,
            agentPubkey = promptMessage.chatMessage.senderPublicKey.lowercase(),
        )
        decisions[key]?.let { return it }
        return if (request.isExpired(nowEpochSec)) {
            ApprovalResolution.Expired
        } else {
            ApprovalResolution.Pending
        }
    }

    /**
     * Returns all currently pending (unsettled, non-expired) approval requests in [messages] in
     * chronological order (oldest pending request first so the user answers in order).
     */
    fun pendingApprovals(
        messages: List<LocalChatMessage>,
        decisions: Map<ApprovalKey, ApprovalResolution.Decided>,
        nowEpochSec: Long,
    ): List<PendingApprovalItem> {
        return messages
            .asSequence()
            .filter { it.chatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL && !it.chatMessage.isUserMessage }
            .sortedWith(compareBy<LocalChatMessage>({ it.chatMessage.createdAt }, { it.chatMessage.id }))
            .mapNotNull { item ->
                val req = decodeRequestOrNull(item.chatMessage.content) ?: return@mapNotNull null
                if (resolutionFor(item, req, decisions, nowEpochSec) is ApprovalResolution.Pending) {
                    PendingApprovalItem(item, req)
                } else {
                    null
                }
            }
            .toList()
    }
}
