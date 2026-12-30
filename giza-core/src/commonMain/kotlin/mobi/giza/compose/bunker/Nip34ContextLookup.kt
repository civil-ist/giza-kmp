package mobi.giza.compose.bunker

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.reqs.SubscriptionListener
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.FrostSigningRepository

typealias Nip34RelayEnricher = suspend (
    preview: Nip34RepositoryState.Nip34SigningPreview,
    proposedEvent: Event,
    trustedAttestationSigners: Set<HexKey>,
) -> Nip34RepositoryState.Nip34SigningPreview

/**
 * Group keys this device already knows through the current room and its verified governance
 * relationships. This is deliberately broader than a designated reviewer allowlist: the signing
 * screen labels the resulting attestations as known-group context, not reviewer authorization.
 */
object Nip34TrustedGroupKeys {
    const val MAX_SIGNERS = 32

    suspend fun resolve(
        chatRoomId: HexKey,
        chatRepository: ChatRepository,
        confederationRepository: ConfederationRepository,
    ): Set<HexKey> {
        val current = chatRoomId.lowercase()
        val candidates = linkedSetOf(current)

        candidates += localOrNull { chatRepository.parentsOf(current) }.orEmpty()
        localOrNull { chatRepository.subgroupsOf(current) }.orEmpty()
            .sortedBy { it.chatRoomId }
            .mapTo(candidates) { it.chatRoomId }

        val confederationIds = localOrNull { chatRepository.memberConfederations(current) }.orEmpty()
            .map { it.first }
            .distinct()
            .sorted()
            .take(MAX_SIGNERS)
        for (confederationId in confederationIds) {
            val membership = localOrNull { confederationRepository.membership(confederationId) } ?: continue
            if (!membership.confederation.equals(confederationId, ignoreCase = true)) continue
            if (membership.groups.none { it.equals(current, ignoreCase = true) }) continue
            candidates += membership.confederation
            candidates += membership.groups.sorted()
        }

        return candidates
            .map { it.lowercase() }
            .filter(RemoteSignerConfig::isValidPublicKey)
            .distinct()
            .take(MAX_SIGNERS)
            .toCollection(linkedSetOf())
    }

    private suspend fun <T> localOrNull(block: suspend () -> T): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}

/**
 * Resolves Layer 1 local history and Layer 2 advisory relay context for a proposed NIP-34
 * `kind:30618` repository state event.
 */
object Nip34ContextLookup {
    private const val TAG = "Nip34ContextLookup"
    private const val DEFAULT_LOOKUP_TIMEOUT_MS = 4_000L
    private const val MAX_QUERY_RELAYS = 6
    private const val MAX_COLLECTED_EVENTS = 256

    private val logger = Logger.withTag(TAG)

    private val defaultGitRelayStrings = listOf(
        "wss://relay.ngit.dev",
        "wss://gitnostr.com",
        "wss://relay.damus.io",
        "wss://nos.lol",
    )

    suspend fun buildLocalPreview(
        chatRoomId: String,
        proposedEvent: Event,
        frostSigningRepository: FrostSigningRepository,
    ): Nip34RepositoryState.Nip34SigningPreview? {
        val state = Nip34RepositoryState.parseState(
            event = proposedEvent,
            fallbackOwnerPubKey = chatRoomId,
        ) ?: return null

        val localStates = runCatching {
            frostSigningRepository.signedEventsByKind(chatRoomId, Nip34RepositoryState.KIND_REPO_STATE)
        }.getOrDefault(emptyList())
        val previousLocal = latestMatchingEvent(
            events = localStates,
            repoId = state.repoId,
            expectedOwnerPubKey = state.ownerPubKey,
            excludeEventId = proposedEvent.id,
            maxCreatedAt = proposedEvent.createdAt.takeIf { it > 0L },
        )

        val localAnnouncements = runCatching {
            frostSigningRepository.signedEventsByKind(chatRoomId, Nip34RepositoryState.KIND_REPO_ANNOUNCEMENT)
        }.getOrDefault(emptyList())
        val localAnnouncement = latestMatchingEvent(
            events = localAnnouncements,
            repoId = state.repoId,
            expectedOwnerPubKey = state.ownerPubKey,
            excludeEventId = null,
            maxCreatedAt = null,
        )

        return Nip34RepositoryState.buildPreview(
            proposed = proposedEvent,
            previousState = previousLocal,
            repoAnnouncement = localAnnouncement,
            lookup = Nip34RepositoryState.Nip34LookupResult(isLoading = true, isComplete = false),
            fallbackOwnerPubKey = state.ownerPubKey,
        )
    }

    suspend fun enrichFromRelays(
        preview: Nip34RepositoryState.Nip34SigningPreview,
        proposedEvent: Event,
        extraRelays: List<NormalizedRelayUrl> = emptyList(),
        trustedAttestationSigners: Set<HexKey> = emptySet(),
        timeoutMs: Long = DEFAULT_LOOKUP_TIMEOUT_MS,
        allowInsecureRelaysForTest: Boolean = false,
        fetchEvents: suspend (Set<NormalizedRelayUrl>, List<Filter>) -> List<Event> = { relays, filters ->
            defaultFetchEvents(
                relays = relays,
                filters = filters,
                timeoutMs = timeoutMs,
                allowInsecureRelaysForTest = allowInsecureRelaysForTest,
            )
        },
    ): Nip34RepositoryState.Nip34SigningPreview {
        val state = preview.state
        val queryRelays = buildQueryRelaySet(
            repoRelays = preview.repoMetadata?.relays.orEmpty(),
            extraRelays = extraRelays,
            allowInsecureRelaysForTest = allowInsecureRelaysForTest,
        )
        if (queryRelays.isEmpty()) {
            return preview.copy(
                lookup = Nip34RepositoryState.Nip34LookupResult(
                    queriedRelays = emptyList(),
                    isLoading = false,
                    isComplete = true,
                    errorMessage = "No public relays available for NIP-34 lookup.",
                ),
            )
        }

        val targetCommitShas = if (preview.previousStateFound) {
            preview.changedCommitShas
        } else {
            state.targetCommitShas
        }
        val filters = buildQueryFilters(state, trustedAttestationSigners, targetCommitShas)
        val relayStrings = queryRelays.map { it.url }

        val fetchedResult = runCatching { fetchEvents(queryRelays, filters) }
        val fetchedEvents = fetchedResult.getOrElse { err ->
            logger.w("NIP-34 relay lookup failed for ${state.displayRepoId}: ${err.message}")
            return preview.copy(
                lookup = Nip34RepositoryState.Nip34LookupResult(
                    queriedRelays = relayStrings,
                    isLoading = false,
                    isComplete = true,
                    errorMessage = "Could not query relays (${err.message ?: "network error"}).",
                ),
            )
        }

        val verifiedEvents = fetchedEvents.filter { event ->
            runCatching { event.verify() }.getOrDefault(false)
        }.distinctBy { it.id }

        val relayPrevState = if (!preview.previousStateFound) {
            latestMatchingEvent(
                events = verifiedEvents.filter { it.kind == Nip34RepositoryState.KIND_REPO_STATE },
                repoId = state.repoId,
                expectedOwnerPubKey = state.ownerPubKey,
                excludeEventId = proposedEvent.id,
                maxCreatedAt = proposedEvent.createdAt.takeIf { it > 0L },
            )
        } else {
            null
        }

        val relayAnnouncement = if (preview.repoMetadata == null) {
            latestMatchingEvent(
                events = verifiedEvents.filter { it.kind == Nip34RepositoryState.KIND_REPO_ANNOUNCEMENT },
                repoId = state.repoId,
                expectedOwnerPubKey = state.ownerPubKey,
                excludeEventId = null,
                maxCreatedAt = null,
            )
        } else {
            null
        }

        val basePreview = if (relayPrevState != null || relayAnnouncement != null) {
            val rebuilt = Nip34RepositoryState.buildPreview(
                proposed = proposedEvent,
                previousState = relayPrevState,
                repoAnnouncement = relayAnnouncement,
                lookup = preview.lookup,
                fallbackOwnerPubKey = state.ownerPubKey,
            )
            rebuilt?.copy(
                previousStateFound = preview.previousStateFound || rebuilt.previousStateFound,
                previousStateTimestamp = preview.previousStateTimestamp ?: rebuilt.previousStateTimestamp,
                refDiffs = if (preview.previousStateFound) preview.refDiffs else rebuilt.refDiffs,
                repoMetadata = preview.repoMetadata ?: rebuilt.repoMetadata,
                repoWebUrl = preview.repoMetadata?.let { preview.repoWebUrl } ?: rebuilt.repoWebUrl,
            ) ?: preview
        } else {
            preview
        }

        val effectiveTargetShas = if (basePreview.previousStateFound) {
            basePreview.changedCommitShas
        } else {
            state.targetCommitShas
        }

        val lookup = Nip34RepositoryState.extractMatches(
            proposed = state,
            fetchedEvents = verifiedEvents,
            queriedRelays = relayStrings,
            trustedAttestationSigners = trustedAttestationSigners,
            targetCommitShas = effectiveTargetShas,
        )

        return basePreview.copy(lookup = lookup)
    }

    internal fun buildQueryFilters(
        state: Nip34RepositoryState.Nip34ParsedState,
        trustedAttestationSigners: Set<HexKey> = emptySet(),
        targetCommitShas: Set<String> = state.targetCommitShas,
    ): List<Filter> {
        val filters = ArrayList<Filter>(3)
        val hasValidOwner = RemoteSignerConfig.isValidPublicKey(state.ownerPubKey)
        if (hasValidOwner) {
            filters += Filter(
                kinds = listOf(Nip34RepositoryState.KIND_REPO_ANNOUNCEMENT, Nip34RepositoryState.KIND_REPO_STATE),
                authors = listOf(state.ownerPubKey.lowercase()),
                tags = mapOf("d" to listOf(state.repoId)),
                limit = 10,
            )
            filters += Filter(
                kinds = listOf(
                    Nip34RepositoryState.KIND_PATCH,
                    Nip34RepositoryState.KIND_PR,
                    Nip34RepositoryState.KIND_PR_UPDATE,
                ),
                tags = mapOf(
                    "a" to listOf("${Nip34RepositoryState.KIND_REPO_ANNOUNCEMENT}:${state.ownerPubKey.lowercase()}:${state.repoId}"),
                ),
                limit = 40,
            )
        }
        val targetShas = targetCommitShas
            .asSequence()
            .map { it.lowercase() }
            .filter(Nip34RepositoryState::isValidCommitSha)
            .distinct()
            .take(32)
            .toList()
        val trustedAuthors = trustedAttestationSigners.map { it.lowercase() }.filter(RemoteSignerConfig::isValidPublicKey)
        if (targetShas.isNotEmpty() && trustedAuthors.isNotEmpty()) {
            targetShas.chunked(8).forEach { shaBatch ->
                filters += Filter(
                    kinds = listOf(Nip34RepositoryState.KIND_PR_ATTESTATION),
                    authors = trustedAuthors,
                    tags = mapOf("commit" to shaBatch),
                    limit = 16,
                )
            }
        }
        return filters
    }

    internal fun buildQueryRelaySet(
        repoRelays: List<String>,
        extraRelays: List<NormalizedRelayUrl>,
        allowInsecureRelaysForTest: Boolean = false,
    ): Set<NormalizedRelayUrl> {
        val candidateUrls = LinkedHashSet<String>()
        candidateUrls += repoRelays
        candidateUrls += extraRelays.map { it.url }
        candidateUrls += Relays.DefaultDMRelayList.map { it.url }
        candidateUrls += defaultGitRelayStrings

        val accepted = linkedSetOf<NormalizedRelayUrl>()
        for (raw in candidateUrls) {
            if (accepted.size >= MAX_QUERY_RELAYS) break
            val validated = GroupBunkerManager.validateBunkerRelays(
                relayUrls = listOf(raw),
                allowInsecureForTest = allowInsecureRelaysForTest,
            ).getOrNull()?.firstOrNull() ?: continue
            accepted += validated
        }
        return accepted
    }

    suspend fun defaultFetchEvents(
        relays: Set<NormalizedRelayUrl>,
        filters: List<Filter>,
        timeoutMs: Long = DEFAULT_LOOKUP_TIMEOUT_MS,
        allowInsecureRelaysForTest: Boolean = false,
    ): List<Event> {
        if (relays.isEmpty() || filters.isEmpty()) return emptyList()

        val childScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val nostrClient = NostrClient(
            GroupBunkerWebsocketBuilder(
                scope = childScope,
                allowInsecureRelaysForTest = allowInsecureRelaysForTest,
            ),
            childScope,
        )
        val subId = "nip34-${RandomInstance.bytes(8).toHexKey()}"
        val eventsChannel = Channel<Event>(capacity = MAX_COLLECTED_EVENTS, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val doneRelaysChannel = Channel<NormalizedRelayUrl>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        val listener = object : SubscriptionListener {
            override suspend fun onEvent(
                event: Event,
                isLive: Boolean,
                relay: NormalizedRelayUrl,
                forFilters: List<Filter>?,
            ) {
                eventsChannel.trySend(event)
            }

            override fun onEose(relay: NormalizedRelayUrl, forFilters: List<Filter>?) {
                doneRelaysChannel.trySend(relay)
            }

            override fun onCannotConnect(relay: NormalizedRelayUrl, message: String, forFilters: List<Filter>?) {
                doneRelaysChannel.trySend(relay)
            }

            override fun onClosed(message: String, relay: NormalizedRelayUrl, forFilters: List<Filter>?) {
                doneRelaysChannel.trySend(relay)
            }
        }

        return try {
            nostrClient.connect()
            val filtersByRelay = relays.associateWith { filters }
            nostrClient.subscribe(subId = subId, filters = filtersByRelay, listener = listener)

            withTimeoutOrNull(timeoutMs) {
                val finished = HashSet<NormalizedRelayUrl>(relays.size)
                while (finished.size < relays.size) {
                    val doneRelay = doneRelaysChannel.receive()
                    finished += doneRelay
                }
            }

            val collected = LinkedHashMap<HexKey, Event>()
            while (true) {
                val next = eventsChannel.tryReceive().getOrNull() ?: break
                if (next.id !in collected) collected[next.id] = next
            }
            collected.values.toList()
        } finally {
            withContext(NonCancellable) {
                runCatching { nostrClient.unsubscribe(subId) }
                runCatching { nostrClient.disconnect() }
                eventsChannel.close()
                doneRelaysChannel.close()
                childScope.cancel()
            }
        }
    }

    private fun latestMatchingEvent(
        events: List<Event>,
        repoId: String,
        expectedOwnerPubKey: HexKey,
        excludeEventId: HexKey?,
        maxCreatedAt: Long?,
    ): Event? = events
        .asSequence()
        .filter { expectedOwnerPubKey.isNotBlank() && it.pubKey.equals(expectedOwnerPubKey, ignoreCase = true) }
        .filter { excludeEventId == null || it.id != excludeEventId }
        .filter { maxCreatedAt == null || it.createdAt <= maxCreatedAt }
        .filter { event ->
            val dTags = event.tags.filter { it.size >= 2 && it[0] == "d" }.map { it[1] }
            dTags.isNotEmpty() && dTags.distinct().singleOrNull() == repoId
        }
        .maxWithOrNull(compareBy<Event> { it.createdAt }.thenByDescending { it.id })
}
