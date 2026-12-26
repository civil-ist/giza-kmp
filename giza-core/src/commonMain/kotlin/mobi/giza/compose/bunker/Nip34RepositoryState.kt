package mobi.giza.compose.bunker

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.identity.remote.RemoteSignerConfig

/**
 * Pure NIP-34 repository state parser, ref-diff engine, and Layer 2 advisory PR/patch/attestation
 * matcher for Group FROST signing approval screens.
 *
 * Security notes:
 * - Every string sourced from external events or bunker proposals passes through [BunkerSanitizer]
 *   to strip control characters and Unicode bidi overrides before UI rendering.
 * - Fetched relay events (kind 1617/1618/1619/31980/30617/30618) must pass BIP-340 [Event.verify]
 *   and match the exact proposed repo coordinates / commit SHAs before being shown.
 * - Layer 2 matches are strictly advisory context (PR title/link/review attestation); commit
 *   messages/trees are never fetched blindly or treated as proven equal to raw git bytes without
 *   out-of-band object verification.
 */
object Nip34RepositoryState {
    const val KIND_REPO_ANNOUNCEMENT = 30617
    const val KIND_REPO_STATE = 30618
    const val KIND_PATCH = 1617
    const val KIND_PR = 1618
    const val KIND_PR_UPDATE = 1619
    const val KIND_PR_ATTESTATION = 31980

    val EMPTY_CONTENT_KINDS: Set<Int> = setOf(KIND_REPO_STATE, 27235)

    private val COMMIT_SHA_REGEX = Regex("^[0-9a-f]{40}$")
    private val SAFE_REPO_SEGMENT_REGEX = Regex("^[A-Za-z0-9._-]{1,128}$")

    enum class RefKind {
        BRANCH,
        TAG,
        OTHER,
    }

    enum class RefChangeType {
        ADDED,
        UPDATED,
        POSSIBLE_FORCE_PUSH,
        DELETED,
        UNCHANGED,
    }

    data class Nip34RefEntry(
        val ref: String,
        val shortRef: String,
        val kind: RefKind,
        val commitSha: String,
        val ancestors: List<String> = emptyList(),
    )

    data class Nip34ParsedState(
        val repoId: String,
        val ownerPubKey: HexKey,
        val headRef: String?,
        val refs: List<Nip34RefEntry>,
        val hasNonEmptyContent: Boolean,
        val displayRepoId: String = BunkerSanitizer.escapeIdentifier(repoId),
        val hasUnsafeIdentifiers: Boolean = false,
        val hasExtraTags: Boolean = false,
    ) {
        val shortHeadRef: String?
            get() = headRef?.let { BunkerSanitizer.escapeIdentifier(shortenRef(it)) }

        val targetCommitShas: Set<String>
            get() = refs.mapTo(linkedSetOf()) { it.commitSha }
    }

    data class Nip34RefDiff(
        val ref: String,
        val shortRef: String,
        val kind: RefKind,
        val changeType: RefChangeType,
        val previousSha: String?,
        val newSha: String?,
        val isHead: Boolean,
        val hasUnverifiedAncestry: Boolean = false,
    )

    data class Nip34RepoMetadata(
        val repoId: String,
        val ownerPubKey: HexKey = "",
        val name: String? = null,
        val description: String? = null,
        val webUrls: List<String> = emptyList(),
        val cloneUrls: List<String> = emptyList(),
        val relays: List<String> = emptyList(),
    )

    data class Nip34MatchedPr(
        val eventId: HexKey,
        val subject: String?,
        val authorPubKey: HexKey,
        val branchName: String?,
        val commitSha: String,
        val matchedViaUpdate: Boolean,
        val createdAt: Long,
    )

    data class Nip34MatchedPatch(
        val eventId: HexKey,
        val subject: String?,
        val authorPubKey: HexKey,
        val commitSha: String,
        val previewSnippet: String?,
        val createdAt: Long,
    )

    data class Nip34MatchedAttestation(
        val eventId: HexKey,
        val signerPubKey: HexKey,
        val repo: String?,
        val pr: String?,
        val commitSha: String,
        val verdict: String,
        val createdAt: Long,
    )

    data class Nip34LookupResult(
        val matchedPrs: List<Nip34MatchedPr> = emptyList(),
        val matchedPatches: List<Nip34MatchedPatch> = emptyList(),
        val matchedAttestations: List<Nip34MatchedAttestation> = emptyList(),
        val queriedRelays: List<String> = emptyList(),
        val isLoading: Boolean = false,
        val isComplete: Boolean = false,
        val errorMessage: String? = null,
    ) {
        val hasAnyMatch: Boolean
            get() = matchedPrs.isNotEmpty() || matchedPatches.isNotEmpty() || matchedAttestations.isNotEmpty()

        val matchedCommitShas: Set<String>
            get() = buildSet {
                matchedPrs.forEach { add(it.commitSha.lowercase()) }
                matchedPatches.forEach { add(it.commitSha.lowercase()) }
                matchedAttestations.forEach { add(it.commitSha.lowercase()) }
            }
    }

    data class Nip34SigningPreview(
        val state: Nip34ParsedState,
        val previousStateFound: Boolean,
        val previousStateTimestamp: Long?,
        val refDiffs: List<Nip34RefDiff>,
        val repoMetadata: Nip34RepoMetadata?,
        val repoWebUrl: String?,
        val lookup: Nip34LookupResult = Nip34LookupResult(),
    ) {
        val changedCommitShas: Set<String>
            get() = refDiffs
                .mapNotNull { diff ->
                    diff.newSha?.lowercase()?.takeIf { diff.changeType != RefChangeType.UNCHANGED }
                }
                .toCollection(linkedSetOf())

        val unmatchedChangedRefs: List<Nip34RefDiff>
            get() {
                val matched = lookup.matchedCommitShas
                return refDiffs.filter { diff ->
                    diff.changeType != RefChangeType.UNCHANGED &&
                        diff.newSha != null &&
                        diff.newSha.lowercase() !in matched
                }
            }

        val hasUnmatchedChangedRefs: Boolean
            get() = unmatchedChangedRefs.isNotEmpty()

        fun commitWebUrl(sha: String): String? {
            val base = repoWebUrl?.trimEnd('/') ?: return null
            if (!isValidCommitSha(sha)) return base
            return if (base.startsWith("https://gitworkshop.dev/", ignoreCase = true)) {
                "$base/commits/${sha.lowercase()}"
            } else {
                base
            }
        }
    }

    fun isValidCommitSha(sha: String?): Boolean =
        sha != null && COMMIT_SHA_REGEX.matches(sha.lowercase())

    fun parseState(event: Event, fallbackOwnerPubKey: HexKey = ""): Nip34ParsedState? {
        if (event.kind != KIND_REPO_STATE) return null
        val rawRepoId = rawTagValue(event.tags, "d")?.takeIf { it.isNotEmpty() && it.length <= 256 }
            ?: return null
        val owner = (if (event.pubKey.isNotEmpty()) event.pubKey else fallbackOwnerPubKey).lowercase()

        var seenDTag = false
        var headRef: String? = null
        var hasUnsafe = isUnsafeIdentifier(rawRepoId)
        var hasExtraTags = false
        val refs = ArrayList<Nip34RefEntry>()
        val seenRefs = HashSet<String>()

        for (tag in event.tags) {
            if (tag.size < 2) {
                hasExtraTags = true
                continue
            }
            val key = tag[0]
            if (key == "d") {
                if (seenDTag || tag.size > 2) hasExtraTags = true
                seenDTag = true
                continue
            }
            if (key == "HEAD") {
                if (headRef == null) {
                    if (tag.size > 2) hasExtraTags = true
                    val rawHead = tag[1]
                    val parsedHead = when {
                        rawHead.startsWith("ref: ") -> rawHead.removePrefix("ref: ")
                        rawHead.startsWith("ref:") -> {
                            hasUnsafe = true
                            rawHead.removePrefix("ref:")
                        }
                        else -> rawHead
                    }
                    if (parsedHead.isNotEmpty() && parsedHead.length <= 256) {
                        if (isUnsafeIdentifier(rawHead) || isUnsafeIdentifier(parsedHead)) {
                            hasUnsafe = true
                        }
                        headRef = parsedHead
                    } else {
                        hasExtraTags = true
                    }
                } else {
                    hasExtraTags = true
                }
                continue
            }
            if (!key.startsWith("refs/")) {
                hasExtraTags = true
                continue
            }
            val rawRefName = key
            val rawSha = tag[1]
            val sha = rawSha.lowercase()
            if (rawRefName.isEmpty() || rawRefName.length > 256 || !isValidCommitSha(rawSha) || !seenRefs.add(rawRefName)) {
                hasExtraTags = true
                continue
            }
            if (isUnsafeIdentifier(rawRefName)) {
                hasUnsafe = true
            }
            val extraElements = tag.drop(2)
            if (extraElements.any { !isValidCommitSha(it) }) {
                hasExtraTags = true
            }
            val ancestors = extraElements
                .filter(::isValidCommitSha)
                .map { it.lowercase() }
                .distinct()
            refs += Nip34RefEntry(
                ref = rawRefName,
                shortRef = BunkerSanitizer.escapeIdentifier(shortenRef(rawRefName)),
                kind = classifyRef(rawRefName),
                commitSha = sha,
                ancestors = ancestors,
            )
        }

        return Nip34ParsedState(
            repoId = rawRepoId,
            displayRepoId = BunkerSanitizer.escapeIdentifier(rawRepoId),
            ownerPubKey = owner,
            headRef = headRef,
            refs = refs,
            hasNonEmptyContent = event.content.isNotEmpty(),
            hasUnsafeIdentifiers = hasUnsafe,
            hasExtraTags = hasExtraTags,
        )
    }

    fun parseAnnouncement(event: Event): Nip34RepoMetadata? {
        if (event.kind != KIND_REPO_ANNOUNCEMENT) return null
        val repoId = singleRawTagValue(event.tags, "d")?.takeIf { it.isNotEmpty() && it.length <= 256 }
            ?: return null
        val owner = event.pubKey.lowercase()
        val name = tagValue(event.tags, "name")?.let { BunkerSanitizer.escapeControlOrBidi(it, 96) }?.takeIf { it.isNotEmpty() }
        val description = tagValue(event.tags, "description")?.let { BunkerSanitizer.cleanBound(it, 240) }?.takeIf { it.isNotEmpty() }

        val webUrls = event.tags
            .filter { it.size >= 2 && it[0] == "web" }
            .flatMap { it.drop(1) }
            .mapNotNull(::sanitizePublicHttpsUrl)
            .distinct()

        val cloneUrls = event.tags
            .filter { it.size >= 2 && it[0] == "clone" }
            .flatMap { it.drop(1) }
            .mapNotNull(::sanitizePublicHttpsUrl)
            .distinct()

        val rawRelays = event.tags
            .filter { it.size >= 2 && it[0] == "relays" }
            .flatMap { it.drop(1) }
            .take(GroupBunkerManager.MAX_BUNKER_RELAYS)
        val relays = if (rawRelays.isEmpty()) {
            emptyList()
        } else {
            GroupBunkerManager.validateBunkerRelays(rawRelays).getOrNull()?.map { it.url }.orEmpty()
        }

        return Nip34RepoMetadata(
            repoId = repoId,
            ownerPubKey = owner,
            name = name,
            description = description,
            webUrls = webUrls,
            cloneUrls = cloneUrls,
            relays = relays,
        )
    }

    fun diffStates(
        proposed: Nip34ParsedState,
        previous: Nip34ParsedState?,
    ): List<Nip34RefDiff> {
        val prevByRef = previous?.refs?.associateBy { it.ref }.orEmpty()
        val proposedByRef = proposed.refs.associateBy { it.ref }
        val diffs = ArrayList<Nip34RefDiff>()

        for (entry in proposed.refs) {
            val prev = prevByRef[entry.ref]
            val change = when {
                prev == null -> RefChangeType.ADDED
                prev.commitSha == entry.commitSha -> RefChangeType.UNCHANGED
                entry.ancestors.isNotEmpty() && prev.commitSha !in entry.ancestors -> RefChangeType.POSSIBLE_FORCE_PUSH
                else -> RefChangeType.UPDATED
            }
            diffs += Nip34RefDiff(
                ref = entry.ref,
                shortRef = entry.shortRef,
                kind = entry.kind,
                changeType = change,
                previousSha = prev?.commitSha,
                newSha = entry.commitSha,
                isHead = entry.ref == proposed.headRef,
                hasUnverifiedAncestry = change == RefChangeType.UPDATED && entry.ancestors.isEmpty(),
            )
        }

        if (previous != null) {
            for (prev in previous.refs) {
                if (prev.ref in proposedByRef) continue
                diffs += Nip34RefDiff(
                    ref = prev.ref,
                    shortRef = prev.shortRef,
                    kind = prev.kind,
                    changeType = RefChangeType.DELETED,
                    previousSha = prev.commitSha,
                    newSha = null,
                    isHead = prev.ref == proposed.headRef,
                )
            }
        }

        return diffs.sortedWith(
            compareBy<Nip34RefDiff> { changePriority(it.changeType) }
                .thenByDescending { it.isHead }
                .thenBy { it.kind.ordinal }
                .thenBy { it.shortRef },
        )
    }

    fun buildRepoWebUrl(
        ownerPubKey: HexKey,
        repoId: String,
        metadata: Nip34RepoMetadata?,
    ): String? {
        metadata?.webUrls?.firstOrNull()?.let { return it }
        if (!RemoteSignerConfig.isValidPublicKey(ownerPubKey)) return null
        if (!SAFE_REPO_SEGMENT_REGEX.matches(repoId)) return null
        val npub = runCatching { ownerPubKey.lowercase().hexToByteArray().toNpub() }.getOrNull() ?: return null
        return "https://gitworkshop.dev/$npub/$repoId"
    }

    fun buildPreview(
        proposed: Event,
        previousState: Event?,
        repoAnnouncement: Event?,
        lookup: Nip34LookupResult = Nip34LookupResult(),
        fallbackOwnerPubKey: HexKey = "",
    ): Nip34SigningPreview? {
        val state = parseState(proposed, fallbackOwnerPubKey = fallbackOwnerPubKey) ?: return null
        val previousParsed = previousState?.let { parseState(it) }
            ?.takeIf { it.repoId == state.repoId && it.ownerPubKey == state.ownerPubKey }
        val metadata = repoAnnouncement?.let(::parseAnnouncement)
            ?.takeIf { it.repoId == state.repoId && it.ownerPubKey == state.ownerPubKey }
        val refDiffs = diffStates(state, previousParsed)
        val repoWebUrl = buildRepoWebUrl(state.ownerPubKey, state.repoId, metadata)

        return Nip34SigningPreview(
            state = state,
            previousStateFound = previousParsed != null,
            previousStateTimestamp = if (previousParsed != null) previousState?.createdAt else null,
            refDiffs = refDiffs,
            repoMetadata = metadata,
            repoWebUrl = repoWebUrl,
            lookup = lookup,
        )
    }

    fun extractMatches(
        proposed: Nip34ParsedState,
        fetchedEvents: List<Event>,
        queriedRelays: List<String>,
        trustedAttestationSigners: Set<HexKey> = emptySet(),
        targetCommitShas: Set<String> = proposed.targetCommitShas,
    ): Nip34LookupResult {
        val verifiedEvents = fetchedEvents.filter { event ->
            runCatching { event.verify() }.getOrDefault(false)
        }.distinctBy { it.id }

        val targetShas = targetCommitShas.mapTo(linkedSetOf()) { it.lowercase() }
        if (targetShas.isEmpty()) {
            return Nip34LookupResult(
                queriedRelays = queriedRelays,
                isLoading = false,
                isComplete = true,
            )
        }

        val prById = verifiedEvents
            .filter { it.kind == KIND_PR && matchesRepoCoordinate(it, proposed.ownerPubKey, proposed.repoId) }
            .associateBy { it.id }

        val matchedPrs = ArrayList<Nip34MatchedPr>()
        val seenPrCommitPairs = HashSet<Pair<HexKey, String>>()

        for (pr in prById.values) {
            val prShas = rawTagValues(pr.tags, "c").map { it.lowercase() }.filter(::isValidCommitSha)
            val matchedSha = prShas.firstOrNull { it in targetShas } ?: continue
            if (!seenPrCommitPairs.add(pr.id to matchedSha)) continue
            val subject = tagValue(pr.tags, "subject")
                ?.let { BunkerSanitizer.escapeControlOrBidi(it, 140) }
                ?.takeIf { it.isNotEmpty() }
                ?: pr.content.lineSequence().firstOrNull()?.let { BunkerSanitizer.escapeControlOrBidi(it, 140) }?.takeIf { it.isNotEmpty() }
            val branch = tagValue(pr.tags, "branch-name")
                ?.let { BunkerSanitizer.escapeIdentifier(it, 96) }
                ?.takeIf { it.isNotEmpty() }
            matchedPrs += Nip34MatchedPr(
                eventId = pr.id,
                subject = subject,
                authorPubKey = pr.pubKey.lowercase(),
                branchName = branch,
                commitSha = matchedSha,
                matchedViaUpdate = false,
                createdAt = pr.createdAt,
            )
        }

        for (update in verifiedEvents.filter { it.kind == KIND_PR_UPDATE }) {
            if (!matchesRepoCoordinate(update, proposed.ownerPubKey, proposed.repoId)) continue
            val updateShas = rawTagValues(update.tags, "c").map { it.lowercase() }.filter(::isValidCommitSha)
            val matchedSha = updateShas.firstOrNull { it in targetShas } ?: continue
            val rootPrId = singleRawTagValue(update.tags, "E") ?: singleRawTagValue(update.tags, "e") ?: continue
            val rootPr = prById[rootPrId] ?: continue
            val rootAuthor = rootPr.pubKey.lowercase()
            if (!update.pubKey.equals(rootAuthor, ignoreCase = true)) continue
            val pTag = singleRawTagValue(update.tags, "P")?.lowercase()
            if (pTag != null && pTag != rootAuthor) continue
            if (!seenPrCommitPairs.add(rootPrId to matchedSha)) continue
            val subject = (tagValue(rootPr.tags, "subject") ?: tagValue(update.tags, "subject"))
                ?.let { BunkerSanitizer.escapeControlOrBidi(it, 140) }
                ?.takeIf { it.isNotEmpty() }
                ?: rootPr.content.lineSequence().firstOrNull()?.let { BunkerSanitizer.escapeControlOrBidi(it, 140) }?.takeIf { it.isNotEmpty() }
            val branch = (tagValue(rootPr.tags, "branch-name") ?: tagValue(update.tags, "branch-name"))
                ?.let { BunkerSanitizer.escapeIdentifier(it, 96) }
                ?.takeIf { it.isNotEmpty() }
            matchedPrs += Nip34MatchedPr(
                eventId = rootPr.id,
                subject = subject,
                authorPubKey = rootAuthor,
                branchName = branch,
                commitSha = matchedSha,
                matchedViaUpdate = true,
                createdAt = update.createdAt,
            )
        }

        val matchedPatches = verifiedEvents
            .filter { it.kind == KIND_PATCH && matchesRepoCoordinate(it, proposed.ownerPubKey, proposed.repoId) }
            .mapNotNull { patch ->
                val shas = (rawTagValues(patch.tags, "commit") + rawTagValues(patch.tags, "c"))
                    .map { it.lowercase() }
                    .filter(::isValidCommitSha)
                val matchedSha = shas.firstOrNull { it in targetShas } ?: return@mapNotNull null
                val subject = tagValue(patch.tags, "subject")
                    ?.let { BunkerSanitizer.cleanBound(it, 140) }
                    ?.takeIf { it.isNotEmpty() }
                val preview = patch.content.lineSequence()
                    .take(6)
                    .joinToString("\n")
                    .let { BunkerSanitizer.cleanBound(it, 280) }
                    .takeIf { it.isNotEmpty() }
                Nip34MatchedPatch(
                    eventId = patch.id,
                    subject = subject,
                    authorPubKey = patch.pubKey.lowercase(),
                    commitSha = matchedSha,
                    previewSnippet = preview,
                    createdAt = patch.createdAt,
                )
            }
            .sortedByDescending { it.createdAt }

        val trustedSigners = trustedAttestationSigners.mapTo(linkedSetOf()) { it.lowercase() }
        val matchedAttestations = if (trustedSigners.isEmpty()) {
            emptyList()
        } else {
            verifiedEvents
                .filter { it.kind == KIND_PR_ATTESTATION && it.pubKey.lowercase() in trustedSigners }
                .mapNotNull { att ->
                    val verdict = singleRawTagValue(att.tags, "verdict")?.lowercase()
                    if (verdict != "approve") return@mapNotNull null
                    val commit = singleRawTagValue(att.tags, "commit")?.lowercase()?.takeIf { isValidCommitSha(it) && it in targetShas }
                        ?: return@mapNotNull null
                    val repo = singleRawTagValue(att.tags, "repo")?.takeIf { it.isNotEmpty() && it.length <= 256 }
                        ?: return@mapNotNull null
                    val repoMatchesTarget = repo == proposed.repoId || repo.endsWith("/${proposed.repoId}")
                    if (!repoMatchesTarget) return@mapNotNull null
                    val pr = singleRawTagValue(att.tags, "pr")?.takeIf { it.isNotEmpty() && it.length <= 32 }
                        ?: return@mapNotNull null
                    val dTag = singleRawTagValue(att.tags, "d") ?: return@mapNotNull null
                    if (dTag != "$repo#$pr:$commit") return@mapNotNull null
                    Nip34MatchedAttestation(
                        eventId = att.id,
                        signerPubKey = att.pubKey.lowercase(),
                        repo = BunkerSanitizer.escapeIdentifier(repo),
                        pr = BunkerSanitizer.escapeIdentifier(pr, 32),
                        commitSha = commit,
                        verdict = "approve",
                        createdAt = att.createdAt,
                    )
                }
                .sortedByDescending { it.createdAt }
        }

        return Nip34LookupResult(
            matchedPrs = matchedPrs.sortedByDescending { it.createdAt },
            matchedPatches = matchedPatches,
            matchedAttestations = matchedAttestations,
            queriedRelays = queriedRelays,
            isLoading = false,
            isComplete = true,
        )
    }

    private const val SUMMARY_MAX_CHARS = 160

    fun summarizeStateFull(event: Event): String {
        val state = parseState(event) ?: return BunkerSanitizer.escapeIdentifier(
            rawTagValue(event.tags, "d") ?: event.content,
        )
        val primaryRef = state.refs.firstOrNull { it.ref == state.headRef } ?: state.refs.firstOrNull()
        return if (primaryRef != null) {
            "${state.displayRepoId} · ${primaryRef.shortRef} → ${primaryRef.commitSha.take(7)}"
        } else {
            state.displayRepoId
        }
    }

    fun summarizeState(event: Event): String {
        val full = summarizeStateFull(event)
        return if (full.length <= SUMMARY_MAX_CHARS) {
            full
        } else {
            BunkerSanitizer.truncatePreservingSurrogates(full, SUMMARY_MAX_CHARS - 1) + "…"
        }
    }

    fun requiresMandatoryRawInspection(
        event: Event,
        parsed: Nip34ParsedState? = parseState(event),
    ): Boolean = parsed == null ||
        event.content.isNotEmpty() ||
        parsed.hasUnsafeIdentifiers ||
        parsed.hasExtraTags ||
        parsed.refs.size > 1 ||
        summarizeStateFull(event).length > SUMMARY_MAX_CHARS

    private fun shortenRef(ref: String): String = when {
        ref.startsWith("refs/heads/") -> "heads/${ref.removePrefix("refs/heads/")}"
        ref.startsWith("refs/tags/") -> "tags/${ref.removePrefix("refs/tags/")}"
        else -> ref
    }

    private fun classifyRef(ref: String): RefKind = when {
        ref.startsWith("refs/heads/") -> RefKind.BRANCH
        ref.startsWith("refs/tags/") -> RefKind.TAG
        else -> RefKind.OTHER
    }

    private fun changePriority(changeType: RefChangeType): Int = when (changeType) {
        RefChangeType.POSSIBLE_FORCE_PUSH -> 0
        RefChangeType.DELETED -> 1
        RefChangeType.UPDATED -> 2
        RefChangeType.ADDED -> 3
        RefChangeType.UNCHANGED -> 4
    }

    private fun matchesRepoCoordinate(
        event: Event,
        expectedOwnerPubKey: HexKey,
        expectedRepoId: String,
    ): Boolean {
        if (!RemoteSignerConfig.isValidPublicKey(expectedOwnerPubKey)) return false
        val coord = singleRawTagValue(event.tags, "a") ?: return false
        val firstColon = coord.indexOf(':')
        if (firstColon <= 0) return false
        val secondColon = coord.indexOf(':', startIndex = firstColon + 1)
        if (secondColon <= firstColon + 1) return false
        val kindPart = coord.substring(0, firstColon)
        val pubKeyPart = coord.substring(firstColon + 1, secondColon)
        val dTagPart = coord.substring(secondColon + 1)
        return kindPart == KIND_REPO_ANNOUNCEMENT.toString() &&
            pubKeyPart.equals(expectedOwnerPubKey, ignoreCase = true) &&
            dTagPart == expectedRepoId
    }

    private fun sanitizePublicHttpsUrl(raw: String): String? {
        val cleaned = BunkerSanitizer.cleanBound(raw.trim(), 256)
        if (!cleaned.startsWith("https://", ignoreCase = true)) return null
        val host = GroupBunkerManager.extractHost(cleaned) ?: return null
        if (!GroupBunkerManager.isPublicRelayHost(host)) return null
        return cleaned
    }

    private fun isUnsafeIdentifier(value: String): Boolean =
        BunkerSanitizer.hasControlOrBidi(value) ||
            value.contains('\\') ||
            value.firstOrNull()?.let(BunkerSanitizer::isEdgeSpace) == true ||
            value.lastOrNull()?.let(BunkerSanitizer::isEdgeSpace) == true

    private fun rawTagValue(tags: Array<Array<String>>, name: String): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

    private fun rawTagValues(tags: Array<Array<String>>, name: String): List<String> =
        tags.filter { it.size >= 2 && it[0] == name }.mapNotNull { it[1].takeIf { v -> v.isNotEmpty() } }

    private fun singleRawTagValue(tags: Array<Array<String>>, name: String): String? {
        val values = rawTagValues(tags, name).distinct()
        return values.singleOrNull()
    }

    private fun tagValue(tags: Array<Array<String>>, name: String): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun tagValues(tags: Array<Array<String>>, name: String): List<String> =
        tags.filter { it.size >= 2 && it[0] == name }.mapNotNull { it[1].trim().takeIf { v -> v.isNotEmpty() } }
}
