package mobi.giza.bridge

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import java.nio.charset.StandardCharsets
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BridgePrReviewBlockingFinding(
    val severity: String,
    val location: String,
    val issue: String,
    val fix: String,
)

@Serializable
data class BridgePrReviewNonBlockingNote(
    val severity: String,
    val location: String,
    val note: String,
)

@Serializable
private data class PrReviewAttestationContent(
    val schema: String = BridgePrReviewAttestation.SCHEMA_V1,
    val reviewer: String,
    val repo: String,
    val pr: Int,
    val commit: String,
    val verdict: String,
    val summary: String,
    val blocking: List<BridgePrReviewBlockingFinding> = emptyList(),
    val non_blocking: List<BridgePrReviewNonBlockingNote> = emptyList(),
    val checks: List<String> = emptyList(),
)

data class BridgePrReviewRequest(
    val repo: String,
    val pr: Int,
    val commit: String,
    val verdict: String,
    val panel: String,
    val summary: String,
    val blocking: List<BridgePrReviewBlockingFinding> = emptyList(),
    val nonBlocking: List<BridgePrReviewNonBlockingNote> = emptyList(),
    val checks: List<String> = emptyList(),
    val relays: List<String> = emptyList(),
)

data class BridgePublishedPrReview(
    val signedEvent: Event,
    val dTag: String,
    val acceptedRelays: Int,
    val queuedRetryRelays: Int,
) {
    override fun toString(): String =
        "BridgePublishedPrReview(eventId=${signedEvent.id.take(8)}…, kind=${signedEvent.kind}, " +
            "dTag=$dTag, acceptedRelays=$acceptedRelays, queuedRetryRelays=$queuedRetryRelays)"
}

/**
 * Validates and constructs parameterized-replaceable Nostr `kind:31981` individual PR review
 * attestations (`civilist.pr-review.v1`).
 *
 * Fail-closed guardrails:
 *  - Rejects publication unless [allowedRepos] explicitly contains the requested `owner/repo`
 *    so private repositories or non-reviewer profiles can never publish review findings to relays.
 *  - Rejects `verdict == "approve"` if any blocking (`P0`/`P1`) finding is attached.
 *  - Strictly bounds every field and the UTF-8 byte size of `content` (`<= 16 KiB`).
 */
internal object BridgePrReviewAttestation {
    const val KIND = 31981
    const val SCHEMA_V1 = "civilist.pr-review.v1"
    const val MAX_CONTENT_BYTES = 16 * 1024
    const val MAX_SUMMARY_CHARS = 2_000
    const val MAX_LOCATION_CHARS = 256
    const val MAX_FINDING_TEXT_CHARS = 1_000
    const val MAX_CHECK_CHARS = 256
    const val MAX_BLOCKING_ITEMS = 32
    const val MAX_NON_BLOCKING_ITEMS = 32
    const val MAX_CHECKS = 32
    const val MAX_PR_NUMBER = 10_000_000

    private val REPO_SEGMENT_REGEX = Regex("^[A-Za-z0-9_.-]{1,100}$")
    private val COMMIT_SHA_REGEX = Regex("^[0-9a-fA-F]{40}$")
    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val VALID_VERDICTS = setOf("approve", "request_changes")
    private val VALID_BLOCKING_SEVERITIES = setOf("P0", "P1")
    private val VALID_NON_BLOCKING_SEVERITIES = setOf("P2", "P3")

    private val compactJson = Json {
        encodeDefaults = true
        prettyPrint = false
    }

    internal fun validateRepoSlugOrNull(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash != trimmed.lastIndexOf('/') || slash == trimmed.lastIndex) return null
        val owner = trimmed.substring(0, slash)
        val repo = trimmed.substring(slash + 1)
        if (!isValidRepoSegment(owner) || !isValidRepoSegment(repo)) return null
        return "$owner/$repo"
    }

    /**
     * Re-verifies a queued `kind:31981` event against the profile's current [allowedRepos] before
     * every durable replay so revoking a repository from `pr_review_allowed_repos` immediately
     * prevents previously queued reviews from publishing on restart or reconnect.
     */
    internal fun isAuthorizedForReplay(event: Event, allowedRepos: Set<String>): Boolean {
        if (event.kind != KIND) return true
        if (allowedRepos.isEmpty()) return false
        val repoTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "repo" }?.get(1)
        val parsedTagRepo = validateRepoSlugOrNull(repoTag) ?: return false
        if (allowedRepos.none { it.equals(parsedTagRepo, ignoreCase = true) }) return false
        val body = runCatching { compactJson.decodeFromString<PrReviewAttestationContent>(event.content) }.getOrNull()
            ?: return false
        val parsedBodyRepo = validateRepoSlugOrNull(body.repo) ?: return false
        if (!parsedBodyRepo.equals(parsedTagRepo, ignoreCase = true)) return false
        return allowedRepos.any { it.equals(parsedBodyRepo, ignoreCase = true) }
    }

    private fun isValidRepoSegment(segment: String): Boolean {
        if (!REPO_SEGMENT_REGEX.matches(segment)) return false
        if (segment == "." || segment == ".." || segment.contains("..")) return false
        return true
    }

    internal fun buildEventTemplate(
        reviewerName: String,
        allowedRepos: Set<String>,
        request: BridgePrReviewRequest,
        createdAt: Long,
    ): Pair<EventTemplate<Event>, String> {
        val parsedRepo = validateRepoSlugOrNull(request.repo)
            ?: throw IllegalArgumentException("repo must be a valid owner/repo slug")
        val canonicalRepo = allowedRepos.firstOrNull { it.equals(parsedRepo, ignoreCase = true) }
            ?: throw IllegalArgumentException(
                "Repository '$parsedRepo' is not in pr_review_allowed_repos for profile '$reviewerName'",
            )

        if (request.pr !in 1..MAX_PR_NUMBER) {
            throw IllegalArgumentException("pr must be an integer in 1..$MAX_PR_NUMBER")
        }
        val commit = request.commit.trim().lowercase()
        if (!COMMIT_SHA_REGEX.matches(commit)) {
            throw IllegalArgumentException("commit must be a 40-char hex git SHA")
        }
        val verdict = request.verdict.trim().lowercase()
        if (verdict !in VALID_VERDICTS) {
            throw IllegalArgumentException("verdict must be one of ${VALID_VERDICTS.joinToString()}")
        }
        val panel = request.panel.trim().lowercase()
        if (!HEX_64_REGEX.matches(panel)) {
            throw IllegalArgumentException("panel must be a 64-char hex threshold group pubkey")
        }
        val summary = request.summary.trim()
        if (summary.isEmpty() || summary.length > MAX_SUMMARY_CHARS) {
            throw IllegalArgumentException("summary must be 1..$MAX_SUMMARY_CHARS characters")
        }

        if (request.blocking.size > MAX_BLOCKING_ITEMS) {
            throw IllegalArgumentException("blocking findings cannot exceed $MAX_BLOCKING_ITEMS items")
        }
        val normalizedBlocking = request.blocking.mapIndexed { idx, item ->
            val sev = item.severity.trim().uppercase()
            if (sev !in VALID_BLOCKING_SEVERITIES) {
                throw IllegalArgumentException("blocking[$idx].severity must be P0 or P1")
            }
            val loc = item.location.trim()
            if (loc.isEmpty() || loc.length > MAX_LOCATION_CHARS) {
                throw IllegalArgumentException("blocking[$idx].location must be 1..$MAX_LOCATION_CHARS chars")
            }
            val issue = item.issue.trim()
            if (issue.isEmpty() || issue.length > MAX_FINDING_TEXT_CHARS) {
                throw IllegalArgumentException("blocking[$idx].issue must be 1..$MAX_FINDING_TEXT_CHARS chars")
            }
            val fix = item.fix.trim()
            if (fix.isEmpty() || fix.length > MAX_FINDING_TEXT_CHARS) {
                throw IllegalArgumentException("blocking[$idx].fix must be 1..$MAX_FINDING_TEXT_CHARS chars")
            }
            BridgePrReviewBlockingFinding(severity = sev, location = loc, issue = issue, fix = fix)
        }
        if (verdict == "approve" && normalizedBlocking.isNotEmpty()) {
            throw IllegalArgumentException("verdict 'approve' cannot include blocking findings")
        }
        if (verdict == "request_changes" && normalizedBlocking.isEmpty()) {
            throw IllegalArgumentException("verdict 'request_changes' must include at least one P0/P1 blocking finding")
        }

        if (request.nonBlocking.size > MAX_NON_BLOCKING_ITEMS) {
            throw IllegalArgumentException("non_blocking notes cannot exceed $MAX_NON_BLOCKING_ITEMS items")
        }
        val normalizedNonBlocking = request.nonBlocking.mapIndexed { idx, item ->
            val sev = item.severity.trim().uppercase()
            if (sev !in VALID_NON_BLOCKING_SEVERITIES) {
                throw IllegalArgumentException("non_blocking[$idx].severity must be P2 or P3")
            }
            val loc = item.location.trim()
            if (loc.isEmpty() || loc.length > MAX_LOCATION_CHARS) {
                throw IllegalArgumentException("non_blocking[$idx].location must be 1..$MAX_LOCATION_CHARS chars")
            }
            val note = item.note.trim()
            if (note.isEmpty() || note.length > MAX_FINDING_TEXT_CHARS) {
                throw IllegalArgumentException("non_blocking[$idx].note must be 1..$MAX_FINDING_TEXT_CHARS chars")
            }
            BridgePrReviewNonBlockingNote(severity = sev, location = loc, note = note)
        }

        if (request.checks.size > MAX_CHECKS) {
            throw IllegalArgumentException("checks cannot exceed $MAX_CHECKS items")
        }
        val normalizedChecks = request.checks.mapIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_CHECK_CHARS) {
                throw IllegalArgumentException("checks[$idx] must be 1..$MAX_CHECK_CHARS chars")
            }
            trimmed
        }

        val contentObj = PrReviewAttestationContent(
            reviewer = reviewerName,
            repo = canonicalRepo,
            pr = request.pr,
            commit = commit,
            verdict = verdict,
            summary = summary,
            blocking = normalizedBlocking,
            non_blocking = normalizedNonBlocking,
            checks = normalizedChecks,
        )
        val contentJson = compactJson.encodeToString(contentObj)
        val contentBytes = contentJson.toByteArray(StandardCharsets.UTF_8).size
        if (contentBytes > MAX_CONTENT_BYTES) {
            throw IllegalArgumentException(
                "Serialized PR review content exceeds $MAX_CONTENT_BYTES byte limit ($contentBytes bytes)",
            )
        }

        val dTag = "$canonicalRepo#${request.pr}:$commit"
        val tags = arrayOf(
            arrayOf("d", dTag),
            arrayOf("repo", canonicalRepo),
            arrayOf("pr", request.pr.toString()),
            arrayOf("commit", commit),
            arrayOf("verdict", verdict),
            arrayOf("panel", panel),
        )
        val template = EventTemplate<Event>(
            createdAt = createdAt,
            kind = KIND,
            tags = tags,
            content = contentJson,
        )
        return template to dTag
    }
}
