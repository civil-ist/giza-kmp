package mobi.giza.compose.repository

import mobi.giza.compose.database.model.BroadcastNostrEventReceipt
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.Connection
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.RecentSearch
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.UnsignedNostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalAccount
import mobi.giza.compose.database.model.intermdiate.LocalBroadcastNostrEventRequest
import mobi.giza.compose.database.model.intermdiate.LocalNostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalProfile
import mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowers
import mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowing
import mobi.giza.compose.database.model.types.SynchronizationFilter
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map

interface NostrRepository {
    suspend fun getLocalAccounts(): List<LocalAccount>

    suspend fun observeLocalAccount(publicKey: HexKey): Flow<LocalAccount?>

    suspend fun getProfileWithPublicKey(publicKey: HexKey): Profile?

    suspend fun observeProfileWithPublicKey(publicKey: HexKey): Flow<Profile?>

    /** Observes [Profile] rows for all [publicKeys], emitting updates as profiles resolve. */
    fun observeProfilesByPublicKeys(publicKeys: List<HexKey>): Flow<List<Profile>> = kotlinx.coroutines.flow.flowOf(emptyList())

    suspend fun observeRelation(publicKey: HexKey, activePublicKey: HexKey): Flow<List<Connection>>

    suspend fun deleteConnection(connection: Connection)

    /**
     * The whole unsigned backlog for [publicKey], lowest kind first.
     *
     * See `UnsignedNostrEventDao.observeUnsignedNostrEvents`: a row that cannot be
     * published used to be the entire queue. Callers work through it in order, and a row
     * that fails costs only itself.
     */
    suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>>

    suspend fun observePendingBroadcastNostrEventRequests(): Flow<LocalBroadcastNostrEventRequest?>

    /** Oldest pending broadcast request per target relay, preventing cross-relay head-of-line blocking. */
    suspend fun observePendingBroadcastHeadPerRelay(): Flow<List<LocalBroadcastNostrEventRequest>> =
        observePendingBroadcastNostrEventRequests().map { listOfNotNull(it) }

    /** Atomically claims a pending broadcast request (`pending` -> `processing`) before dispatch. */
    suspend fun claimPendingBroadcastRequest(
        broadcastNostrEventRequest: BroadcastNostrEventRequest,
    ): Boolean {
        broadcastProcessed(broadcastNostrEventRequest)
        return true
    }

    /** The head of the fetch queue for one identity: its own requests and the ones nobody owns. */
    suspend fun observePendingSynchronizeNostrEventRequests(ownerPublicKey: HexKey): Flow<SynchronizeNostrEventRequest?>

    suspend fun observePendingNegentropySynchronizeRequests(ownerPublicKey: HexKey): Flow<NegentropySynchronizeRequest?>

    /**
     * Opens every gift wrap addressed to [activeKeyPair] that the device stored and could
     * not open at the time. Run once per activation, before the live inbox is opened.
     * Returns how many were opened.
     */
    suspend fun reopenInbox(activeKeyPair: KeyPair): Int

    /**
     * Moves every key ceremony [activeKeyPair] has joined, and every share rotation
     * it is in, as far as the messages already stored allow. Run once per
     * activation, after [reopenInbox], since what that opens may be what one was
     * waiting for. Returns how many it looked at. See
     * docs/automatic-key-ceremony.md and docs/rotate-shares-single-approval.md,
     * Phase 3 of each.
     */
    suspend fun resumeRunningCeremonies(activeKeyPair: KeyPair): Int

    suspend fun createNewProfile(
        publicKey: HexKey,
        name: String?,
        biography: String?,
        onCompletion: suspend () -> Unit
    )

    suspend fun signInToProfile(
        publicKey: HexKey
    )

    /**
     * The exit from a sign-in whose search found nothing: the key already exists, only
     * the events do not. Gives [publicKey] the same bootstrap [createNewProfile] gives a
     * fresh key, with the kind 0 written *over* the placeholder [signInToProfile] planted
     * -- see the implementation for why over rather than beside.
     */
    suspend fun setUpProfileForExistingKey(
        publicKey: HexKey,
        placeholderUnsignedNostrEventId: Long,
        name: String?,
        biography: String?,
    )

    /**
     * Durably records host intent to erase local data for [publicKey] before any credential,
     * preference, or auxiliary database row is deleted, so a crash mid-forget still completes
     * host erasure on next open.
     */
    suspend fun prepareForgetLocalAccount(publicKey: HexKey) {}

    /**
     * Stops treating [publicKey] as one of this device's own: its unsigned rows go, and
     * with them the requests that hang off them. What it published, and its profile, stay
     * cached as anyone else's would.
     */
    suspend fun forgetLocalAccount(publicKey: HexKey)

    suspend fun createNewTextNote(
        publicKey: HexKey,
        mentionedPublicKeys: List<HexKey>,
        textInput: String,
        inReplyToNostrEvent: LocalNostrEvent?,
        quotedNostrEvent: LocalNostrEvent?,
        onError: () -> Unit,
        onSuccess: () -> Unit
    )

    suspend fun saveUnsignedNostrEvent(unsignedNostrEvent: UnsignedNostrEvent): UnsignedNostrEvent?

    suspend fun saveUnsignedNostrEvents(unsignedNostrEvents: List<UnsignedNostrEvent>)

    suspend fun wipeDatabase()

    suspend fun publishNostrEvent(
        unsignedNostrEvent: UnsignedNostrEvent,
        nostrEvent: NostrEvent,
        relayURLs: List<String> = emptyList(),
        activeKeyPair: KeyPair
    )

    /**
     * Record how a publish attempt ended. [reason] is the relay's own words when it
     * refused, for the line that tells the user a change was rejected.
     */
    suspend fun broadcastProcessed(
        broadcastNostrEventRequest: BroadcastNostrEventRequest,
        status: String = "processing",
        reason: String? = null,
    )

    /** Non-receipt events return true; a receipt returns its author's current opt-in state. */
    suspend fun isDeliveryReceiptBroadcastEnabled(nostrEventId: HexKey): Boolean = true

    /** Atomically checks receipt consent and registers the worker for cancellation on opt-out. */
    suspend fun registerDeliveryReceiptPublish(nostrEventId: HexKey, job: Job): Boolean =
        isDeliveryReceiptBroadcastEnabled(nostrEventId)

    suspend fun unregisterDeliveryReceiptPublish(nostrEventId: HexKey, job: Job) = Unit

    /** Atomically checks link-preview consent for preview-bearing broadcasts and registers cancellation on opt-out. */
    suspend fun registerLinkPreviewPublish(nostrEventId: HexKey, job: Job, requestId: Long = 0L): Boolean = true

    suspend fun unregisterLinkPreviewPublish(nostrEventId: HexKey, job: Job) = Unit

    suspend fun markLinkPreviewBroadcastRevoked(nostrEventId: HexKey) = Unit

    /**
     * Final pre-socket consent fence for preview-bearing broadcasts. Non-preview events invoke
     * [send] directly; preview events run [send] inside the opt-out handoff guard or throw
     * [mobi.giza.compose.database.LinkPreviewRevokedException] if disabled/revoking.
     */
    suspend fun guardLinkPreviewSocketSend(nostrEventId: HexKey, requestId: Long = 0L, send: suspend () -> Unit) = send()

    /**
     * Move broadcasts a previous process left in "processing"/"failed" back to "pending" so an
     * interrupted or rejected publish is retried instead of stranded. Returns the row count.
     */
    suspend fun requeueStaleBroadcastNostrEventRequests(): Int

    /** Failed broadcast rows eligible for bounded in-session retry inspection. */
    suspend fun getFailedBroadcastNostrEventRequests(): List<BroadcastNostrEventRequest> = emptyList()

    /** IDs of currently `pending` or `processing` broadcast requests (for retry-tracker pinning). */
    suspend fun getInFlightBroadcastNostrEventRequestIds(): Set<Long> = emptySet()

    /** Emits request IDs as soon as they reach a terminal state (`published` or `rejected`), including via echo reconciliation. */
    val terminalBroadcastRequestIds: Flow<Long>
        get() = emptyFlow()

    /** Requeue specific failed broadcast rows back to "pending"; returns the updated row count. */
    suspend fun requeueFailedBroadcastNostrEventRequests(ids: List<Long>): Int = 0

    /** Requeue specific failed broadcast rows back to "pending" and return the exact IDs transitioned. */
    suspend fun requeueFailedBroadcastNostrEventRequestsReturningIds(ids: List<Long>): List<Long> =
        if (requeueFailedBroadcastNostrEventRequests(ids) > 0) ids else emptyList()

    suspend fun synchronizeNostrEventRequestProcessed(synchronizeNostrEventRequest: SynchronizeNostrEventRequest)

    /**
     * The relay has finished answering [synchronizeNostrEventRequest] -- EOSE, CLOSED or
     * the bounded timeout -- and the request is still `sent`, meaning nothing arrived. Until
     * this existed "still searching" and "searched, found nothing" were the same row.
     */
    suspend fun synchronizeNostrEventRequestCompleted(synchronizeNostrEventRequest: SynchronizeNostrEventRequest)

    /** Marks a sync request as actively streaming so multi-event handlers defer `processed` acknowledgement until all handlers settle. */
    suspend fun beginSynchronizeRequestTracking(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) = Unit

    /** Resets stale `sent` sync requests (from process death or dual-write failure) back to `pending`. */
    suspend fun requeueStaleSentSynchronizeNostrEventRequests(): Int = 0

    /** Resets a single `sent` sync request back to `pending` (e.g., on backoff/permit cancellation or handler interruption). */
    suspend fun resetSentSynchronizeNostrEventRequestToPending(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) = Unit

    /** Marks a `sent` sync request as terminally `failed` after exhausting transient retries. */
    suspend fun synchronizeNostrEventRequestFailed(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) = Unit

    suspend fun negentropySynchronizeRequestProcessed(negentropySynchronizeRequest: NegentropySynchronizeRequest)

    /**
     * Puts the negentropy requests of [purpose] that are neither pending nor settled, and have not
     * moved since [olderThan], back to pending. A request sits at `sent` from the moment its exchange
     * opens, so one still there long after any exchange would have ended was cut off part-way. Only
     * for a purpose whose requests are settled when they finish ([negentropySynchronizeRequestSettled]):
     * for the others `sent` is where they end. The [excluding] ones are left: an exchange still holds
     * them, waiting for a slot or running.
     */
    suspend fun requeueStaleNegentropySynchronizeRequests(
        purpose: String,
        olderThan: kotlin.time.Instant,
        excluding: Set<String> = emptySet(),
    ): Int = 0

    /**
     * Records how a negentropy exchange ended, as `complete` or `unresolved`: on its own attempt only,
     * so not over a row asked for again (a fresh uuid) since it was claimed.
     */
    suspend fun negentropySynchronizeRequestSettled(
        negentropySynchronizeRequest: NegentropySynchronizeRequest,
        status: String,
    ) = Unit

    suspend fun saveBroadcastReceipt(broadcastNostrEventReceipt: BroadcastNostrEventReceipt)

    /**
     * Save nostrEvent from relays (and index for local viewing)...
     */
    suspend fun saveNostrEvent(
        nostrEvent: NostrEvent,
        synchronizeNostrEventRequest: SynchronizeNostrEventRequest,
        synchronizationRelayURLs: List<String>,
        activeKeyPair: KeyPair
    )

    suspend fun saveNostrEvent(
        nostrEvent: NostrEvent,
        negentropySynchronizeRequest: NegentropySynchronizeRequest,
        synchronizationRelayURLs: List<String>,
        activeKeyPair: KeyPair
    )

    /**
     * Save a nostrEvent that arrived on a subscription rather than in answer to a queued
     * request.
     *
     * The other two overloads take the request row an event was fetched for, because they
     * also have to record which request produced it and flip that row to "processed". A
     * live subscription has no row and never finishes, so it carries the relay and level
     * itself.
     */
    suspend fun saveNostrEvent(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair
    )

    suspend fun queueSynchronizeNostrEvent(
        synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>,
    )

    suspend fun queueNegentropySynchronizeRequest(
        negentropySynchronizeRequests: List<NegentropySynchronizeRequest>
    )

    /**
     * Queues each of [synchronizeNostrEventRequests] whose id is not queued already, and leaves
     * the rest as they are. For a request keyed on what it asks for -- a backfill's next page --
     * queueing it twice is not a failure. Throws when the write itself fails.
     */
    suspend fun queueSynchronizeNostrEventIfAbsent(
        synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>,
    ) = queueSynchronizeNostrEvent(synchronizeNostrEventRequests)

    /**
     * The newest group event for [groupId] saved before [savedBefore], or null when there is none --
     * see `GroupBackfill`. Null by default, for a repository that keeps none.
     */
    suspend fun newestGroupEventCreatedAt(groupId: HexKey, savedBefore: kotlin.time.Instant): kotlin.time.Instant? = null

    /**
     * How many requests queued under [purpose] are still waiting to go out, across both queues --
     * reconciliations not yet opened and REQs not yet sent or still open. Zero by default, for a
     * repository that queues nothing.
     */
    fun observeUnsentSyncCount(purpose: String): Flow<Int> = kotlinx.coroutines.flow.flowOf(0)

    /** How many group events this device holds under any of [groupIds], kept current. */
    fun observeGroupEventCount(groupIds: List<HexKey>): Flow<Int> = kotlinx.coroutines.flow.flowOf(0)

    suspend fun observeSynchronizeNostrEventRequestByPurposeAndStatusCount(purpose: String): Flow<Int>


    suspend fun getNostrEvent(publicKey: HexKey, kind: Kind): NostrEvent?

    /**
     * Queues our newest inbox and outbox lists to every relay `InboxPublishing` names that they
     * have not been sent to; the number queued. Zero by default, for a repository that keeps none
     * (docs/nip17-inbox-routing.md, Phase 3).
     */
    suspend fun ensureOwnListsAnnounced(publicKey: HexKey): Int = 0

    suspend fun observeNostrFeed(): Flow<List<LocalNostrEvent>>

    suspend fun observeNostrFeed(synchronizationFilter: SynchronizationFilter): Flow<List<LocalNostrEvent>>

    /**
     * Every stored event matching [synchronizationFilter], newest first, for as long as
     * the caller collects.
     *
     * The filter is applied whole -- see `NostrEventFilterQuery` -- where [observeNostrFeed]
     * recognises a handful of shapes and falls back to text notes for the rest. A reader
     * that queued the same filter against a relay watches the answer arrive through this.
     */
    suspend fun observeNostrEventsMatching(synchronizationFilter: SynchronizationFilter): Flow<List<LocalNostrEvent>>

    suspend fun getNegentropicNostrFeedIds(
        synchronizationFilters: Array<SynchronizationFilter>,
        applyLimits: Boolean = true
    ): List<NostrEvent>

    suspend fun observeLocalNostrEventById(nostrEventId: String): Flow<LocalNostrEvent?>

    suspend fun searchableProfiles(
        excludingPublicKeys: Array<HexKey> = emptyArray()
    ): List<Profile>

    suspend fun filterProfiles(searchTerm: String): List<LocalProfile>

    suspend fun observeProfileWithFollowers(publicKey: String): Flow<LocalProfileWithFollowers?>

    suspend fun observeProfileWithFollowing(publicKey: String): Flow<LocalProfileWithFollowing?>

    suspend fun getRecentSearches(): List<RecentSearch>

    suspend fun removeRecentSearch(recentSearch: RecentSearch)

    suspend fun saveSearchQuery(query: String, synchronizationFilterArray: mobi.giza.compose.database.model.typealiases.SynchronizationFilterArray? = null)

    suspend fun rescheduleBroadcastNostrEventRequests(broadcastNostrEventRequests: List<BroadcastNostrEventRequest>)

    companion object {
        val NO_OP_NOSTR_REPOSITORY = object : NostrRepository {
            override suspend fun getLocalAccounts(): List<LocalAccount> {
                TODO("Not yet implemented")
            }

            override suspend fun observeLocalAccount(publicKey: HexKey): Flow<LocalAccount?> {
                TODO("Not yet implemented")
            }

            override suspend fun getProfileWithPublicKey(publicKey: HexKey): Profile? {
                TODO("Not yet implemented")
            }

            override suspend fun observeProfileWithPublicKey(publicKey: HexKey): Flow<Profile?> {
                TODO("Not yet implemented")
            }

            override suspend fun observeRelation(
                publicKey: HexKey,
                activePublicKey: HexKey
            ): Flow<List<Connection>> {
                TODO("Not yet implemented")
            }

            override suspend fun deleteConnection(connection: Connection) {
                TODO("Not yet implemented")
            }

            override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> {
                TODO("Not yet implemented")
            }

            override suspend fun observePendingBroadcastNostrEventRequests(): Flow<LocalBroadcastNostrEventRequest> {
                TODO("Not yet implemented")
            }

            override suspend fun reopenInbox(activeKeyPair: KeyPair): Int = 0

            override suspend fun resumeRunningCeremonies(activeKeyPair: KeyPair): Int = 0

            override suspend fun observePendingSynchronizeNostrEventRequests(ownerPublicKey: HexKey): Flow<SynchronizeNostrEventRequest?> {
                TODO("Not yet implemented")
            }

            override suspend fun observePendingNegentropySynchronizeRequests(ownerPublicKey: HexKey): Flow<NegentropySynchronizeRequest?> {
                TODO("Not yet implemented")
            }

            override suspend fun createNewProfile(
                publicKey: HexKey,
                name: String?,
                biography: String?,
                onCompletion: suspend () -> Unit
            ) {
                TODO("")
            }

            override suspend fun signInToProfile(publicKey: HexKey) {
                TODO("Not yet implemented")
            }

            override suspend fun setUpProfileForExistingKey(
                publicKey: HexKey,
                placeholderUnsignedNostrEventId: Long,
                name: String?,
                biography: String?,
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun forgetLocalAccount(publicKey: HexKey) {
                TODO("Not yet implemented")
            }

            override suspend fun createNewTextNote(
                publicKey: HexKey,
                mentionedPublicKeys: List<HexKey>,
                textInput: String,
                inReplyToNostrEvent: LocalNostrEvent?,
                quotedNostrEvent: LocalNostrEvent?,
                onError: () -> Unit,
                onSuccess: () -> Unit
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun saveUnsignedNostrEvent(unsignedNostrEvent: UnsignedNostrEvent): UnsignedNostrEvent? {
                return null
            }

            override suspend fun saveUnsignedNostrEvents(unsignedNostrEvents: List<UnsignedNostrEvent>) {
                TODO("Not yet implemented")
            }

            override suspend fun wipeDatabase() {
            }

            override suspend fun publishNostrEvent(
                unsignedNostrEvent: UnsignedNostrEvent,
                nostrEvent: NostrEvent,
                relayURLs: List<String>,
                activeKeyPair: KeyPair
            ) {

            }

            override suspend fun broadcastProcessed(
                broadcastNostrEventRequest: BroadcastNostrEventRequest,
                status: String,
                reason: String?,
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun requeueStaleBroadcastNostrEventRequests(): Int {
                TODO("Not yet implemented")
            }

            override suspend fun synchronizeNostrEventRequestProcessed(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) {
                TODO("Not yet implemented")
            }

            override suspend fun synchronizeNostrEventRequestCompleted(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) {
                TODO("Not yet implemented")
            }

            override suspend fun negentropySynchronizeRequestProcessed(negentropySynchronizeRequest: NegentropySynchronizeRequest) {
                TODO("Not yet implemented")
            }

            override suspend fun saveBroadcastReceipt(broadcastNostrEventReceipt: BroadcastNostrEventReceipt) {
                TODO("Not yet implemented")
            }

            override suspend fun saveNostrEvent(
                nostrEvent: NostrEvent,
                synchronizeNostrEventRequest: SynchronizeNostrEventRequest,
                synchronizationRelayURLs: List<String>,
                activeKeyPair: KeyPair
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun saveNostrEvent(
                nostrEvent: NostrEvent,
                negentropySynchronizeRequest: NegentropySynchronizeRequest,
                synchronizationRelayURLs: List<String>,
                activeKeyPair: KeyPair
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun saveNostrEvent(
                nostrEvent: NostrEvent,
                relayURL: String,
                synchronizationRelayURLs: List<String>,
                level: Int,
                activeKeyPair: KeyPair
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun queueSynchronizeNostrEvent(synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>) {
                TODO("Not yet implemented")
            }

            override suspend fun queueNegentropySynchronizeRequest(negentropySynchronizeRequests: List<NegentropySynchronizeRequest>) {
                TODO("Not yet implemented")
            }

            override suspend fun observeSynchronizeNostrEventRequestByPurposeAndStatusCount(purpose: String): Flow<Int> {
                TODO("Not yet implemented")
            }

            override suspend fun getNostrEvent(
                publicKey: HexKey,
                kind: Kind
            ): NostrEvent? {
                TODO("Not yet implemented")
            }

            override suspend fun observeNostrFeed(): Flow<List<LocalNostrEvent>> {
                TODO("Not yet implemented")
            }

            override suspend fun observeNostrFeed(synchronizationFilter: SynchronizationFilter): Flow<List<LocalNostrEvent>> {
                TODO("Not yet implemented")
            }

            override suspend fun observeNostrEventsMatching(synchronizationFilter: SynchronizationFilter): Flow<List<LocalNostrEvent>> {
                TODO("Not yet implemented")
            }

            override suspend fun getNegentropicNostrFeedIds(
                synchronizationFilters: Array<SynchronizationFilter>,
                applyLimits: Boolean
            ): List<NostrEvent> {
                TODO("Not yet implemented")
            }

            override suspend fun observeLocalNostrEventById(nostrEventId: String): Flow<LocalNostrEvent?> {
                TODO("Not yet implemented")
            }

            override suspend fun searchableProfiles(excludingPublicKeys: Array<HexKey>): List<Profile> {
                TODO("Not yet implemented")
            }

            override suspend fun filterProfiles(searchTerm: String): List<LocalProfile> {
                TODO("Not yet implemented")
            }

            override suspend fun observeProfileWithFollowers(publicKey: String): Flow<LocalProfileWithFollowers?> {
                TODO("Not yet implemented")
            }

            override suspend fun observeProfileWithFollowing(publicKey: String): Flow<LocalProfileWithFollowing?> {
                TODO("Not yet implemented")
            }

            override suspend fun getRecentSearches(): List<RecentSearch> {
                TODO("Not yet implemented")
            }

            override suspend fun removeRecentSearch(recentSearch: RecentSearch) {
                TODO("Not yet implemented")
            }

            override suspend fun saveSearchQuery(
                query: String,
                synchronizationFilterArray: mobi.giza.compose.database.model.typealiases.SynchronizationFilterArray?
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun rescheduleBroadcastNostrEventRequests(broadcastNostrEventRequests: List<BroadcastNostrEventRequest>) {
                TODO("Not yet implemented")
            }
        }
    }
}