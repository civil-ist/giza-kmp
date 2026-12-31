package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.ReqCmd
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.network.relays.LiveSubscriptionTransport
import mobi.giza.compose.network.relays.isRelayBackPressure
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.endsLiveSubscription
import mobi.giza.compose.nostr.DmRelayRouting
import mobi.giza.compose.nostr.InboxDiscovery
import mobi.giza.compose.nostr.MemberProfileSync
import mobi.giza.compose.nostr.Nip17Filters
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.GroupInboxRepository
import mobi.giza.compose.nostr.inbox.InboxWrap
import kotlinx.coroutines.flow.combine
import mobi.giza.compose.repository.NostrRepository
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Holds the chat subscriptions open for as long as it runs, so relays push new events at us
 * instead of us asking for them once per screen.
 *
 * See `docs/long-running-sync.md`. The short version: every chat sync in this app used to be
 * a pull — a screen queues a request row, a pump drains it, the relay answers, the
 * subscription is closed — which is structurally incapable of delivering a message that
 * arrives one second after EOSE.
 *
 * Two subscriptions, on every DM relay:
 *  - [GIFT_WRAP_SUB_ID], kind 1059 p-tagged to us: direct messages, and the Marmot Welcome
 *    events that make us a member of a group.
 *  - [GROUP_SUB_ID_PREFIX]`<n>`, kind 445 h-tagged with the groups we belong to, in chunks.
 *
 * This deliberately does NOT share `SynchronizationEngine`'s subscription semaphore. That
 * budget is four permits across all relays, sized for requests that finish; a subscription
 * that never finishes would hold one forever and permanently halve the backfill throughput.
 * The two budgets have to be read together against what a relay will actually tolerate
 * (commonly ~20 per connection), which they comfortably are.
 */
class LiveSubscriptionManager(
    private val relaysSocketManager: LiveSubscriptionTransport,
    private val nostrRepository: NostrRepository,
    private val chatRepository: ChatRepository,
    /** `AppLifecycle.holdConnections`: open while true, closed while false. */
    private val holdConnections: StateFlow<Boolean>,
    /**
     * Where confederation events heard on a relay are filed, rather than as `NostrEvent` rows
     * (docs/confederation.md, Phase 5). Null, or the feature off, and nothing is asked for.
     */
    private val confederationRepository: ConfederationRepository? = null,
    /**
     * Where a group's mail goes, rather than the `NostrEvent` table (docs/group-threshold-ecdh.md,
     * Phase 7). Null, or the feature off, and nothing is asked for.
     */
    private val groupDmRepository: mobi.giza.compose.repository.GroupDmRepository? = null,
    /**
     * Where gift wraps to a group this identity holds an inbox key for are filed
     * (docs/group-inbox.md, D8), never as `NostrEvent` rows nor through the personal inbox.
     * Null, or the feature off, and nothing is asked for.
     */
    private val groupInboxRepository: GroupInboxRepository? = null,
    private val database: GizaDatabase? = null,
) {
    private val logger = Logger.withTag(TAG)

    companion object {
        private const val TAG = "LiveSubscriptionManager"

        /**
         * Stable, and the same on every relay. A subscription id is scoped to its socket, and
         * a relay answers a repeated REQ on an existing id by replacing that subscription's
         * filter — which is what lets a filter be widened later without a close-and-reopen.
         */
        const val GIFT_WRAP_SUB_ID = "live-giftwrap"

        /** Ephemeral gift wraps (kind 21059) carrying WebRTC offers and answers for files in chat. */
        const val PEER_SIGNAL_SUB_ID = "live-peer-signal"

        const val GROUP_SUB_ID_PREFIX = "live-groups-"

        /** Gift wraps to the groups this device reads for, on their 10050 relays (docs/group-threshold-ecdh.md, D9). */
        const val GROUP_DM_SUB_ID = "live-group-dm"

        /** NIP-59 back-dates a wrap by up to two days, so catch-up asks that far before the newest one seen. */
        private const val WRAP_BACKDATE_SECONDS = 2L * 24 * 60 * 60

        /**
         * What `live-group-dm` asks each relay for: kind 1059 p-tagged to the groups that list
         * that relay, or every group on the app's own DM relays. Keyed by relay.
         */
        internal fun groupDmFilters(inboxes: List<mobi.giza.compose.managers.GroupDmInbox>): Map<String, List<Filter>> {
            if (inboxes.isEmpty()) return emptyMap()
            val byRelay = mutableMapOf<String, MutableList<mobi.giza.compose.managers.GroupDmInbox>>()
            inboxes.forEach { inbox ->
                (inbox.relays + Relays.DefaultDMRelayList.map { it.url }).distinct().forEach { relay ->
                    byRelay.getOrPut(relay) { mutableListOf() } += inbox
                }
            }
            return byRelay.mapValues { (_, rooms) ->
                val newest = rooms.mapNotNull { it.newestWrapAt }.minOrNull()
                // The oldest of the rooms' watermarks, so no room on this relay misses a wrap.
                val since = if (rooms.any { it.newestWrapAt == null }) null else newest?.let { it - WRAP_BACKDATE_SECONDS }
                rooms.map { it.roomId }.sorted().chunked(MAX_CONFEDERATION_IDS).map { chunk ->
                    Filter(kinds = listOf(GiftWrapEvent.KIND), tags = mapOf("p" to chunk), since = since, limit = INITIAL_HISTORY_LIMIT)
                }
            }
        }

        /** The confederation's public events, on the public relays they are published to. */
        const val CONFEDERATION_SUB_ID = "live-confederation"

        /** Gift wraps to the groups whose inbox key this identity holds (docs/group-inbox.md, D8). */
        const val GROUP_INBOX_SUB_ID = "live-group-inbox"

        /** Ids per tag array in the confederation filter, for the reason [MAX_GROUPS_PER_SUBSCRIPTION] gives. */
        private const val MAX_CONFEDERATION_IDS = 100

        /** Upper bound on additional per-room Marmot relays beyond the user's DM relay union. */
        internal const val MAX_EXTRA_ROOM_RELAYS = 10

        /**
         * Group ids per `#h` filter. One subscription per group would be simpler, but every
         * Marmot group here lives on the same DM relay set, so carrying many ids in one
         * filter costs a fraction of the subscriptions. Conservative rather than maximal:
         * relays cap the size of a filter's tag arrays, and a chunk that is refused is a
         * chunk of conversations that go quiet.
         */
        private const val MAX_GROUPS_PER_SUBSCRIPTION = 100

        /**
         * How much history to ask for when a subscription is opened.
         *
         * NIP-01 scopes `limit` to the initial query — the stored events a relay sends before
         * EOSE — and explicitly not to the stream that follows. So this bounds what a
         * reconnect costs without touching the live tail at all. Filling in the rest of the
         * history is negentropy's job, not this subscription's.
         */
        private const val INITIAL_HISTORY_LIMIT = 100

        /**
         * A group chunk covers up to [MAX_GROUPS_PER_SUBSCRIPTION] conversations at once, so
         * the same initial window has to stretch much further than the gift wrap one.
         */
        private const val INITIAL_GROUP_HISTORY_LIMIT = 500

        /**
         * Joining a group writes the room, its participants and placeholder profiles in quick
         * succession, each of which re-emits the room list. Without this the group filter
         * would be re-sent several times per join.
         */
        private val GROUP_CHANGE_DEBOUNCE = 500.milliseconds

        /** Room relay hints asked alongside the defaults and indexers when looking for members' inboxes. */
        private const val MAX_INBOX_HINT_RELAYS = 5

        private val INITIAL_AUTH_REQUIRED_REOPEN_DELAY = 500.milliseconds

        private val SECOND_AUTH_REQUIRED_REOPEN_DELAY = 2.seconds

        private val INITIAL_REOPEN_DELAY = 5.seconds

        private val INITIAL_RATE_LIMITED_REOPEN_DELAY = 60.seconds

        private val MAX_REOPEN_DELAY = 5.minutes

        private val QUEUE_RETRY_DELAYS = listOf(2.seconds, 5.seconds, 10.seconds)

        internal fun isRelayAuthRequired(reason: String?): Boolean =
            reason?.contains("auth-required", ignoreCase = true) == true

/**
         * Every gift wrap addressed to us: direct messages, and the Marmot Welcome events
         * that make us a member of a group.
         *
         * Deferred to [Nip17Filters] rather than written here, because this shape has been
         * got wrong in several call sites before and the reasons it is what it is belong in
         * one place — chiefly the absence of a `since`, which looks like an oversight and is
         * the difference between receiving mail and silently not.
         */
        internal fun giftWrapFilter(publicKey: HexKey) =
            Nip17Filters.liveInbox(publicKey, limit = INITIAL_HISTORY_LIMIT)

        /**
         * Marmot group messages for a chunk of the groups we belong to.
         *
         * Unlike gift wraps these carry honest timestamps (`MarmotOutboundDao` stamps them
         * with `TimeUtils.now()`), so a `since` watermark would be safe here. It is still not
         * used: `limit` already bounds the initial burst, and a watermark would have to be
         * recomputed every time the chunk's membership changed.
         */
        internal fun groupFilter(groupIds: List<HexKey>) = Filter(
            kinds = listOf(GroupEvent.KIND),
            tags = mapOf("h" to groupIds),
            limit = INITIAL_GROUP_HISTORY_LIMIT,
        )

        /**
         * The groups a live subscription should be watching.
         *
         * An MLS group is a room with group state; a NIP-17 room has none and is served by
         * the gift wrap subscription instead. A room we have left or deleted keeps its
         * history locally but must stop pulling new messages.
         *
         * Sorted so the same membership in a different row order is the same value, and a
         * re-emit that changes nothing costs nothing downstream.
         */
        internal fun groupIdsFrom(rooms: List<LocalChatRoom>): List<HexKey> =
            rooms
                .filter { it.chatRoom.mlsGroupState != null }
                .filter { it.chatRoom.leftGroupAt == null && it.chatRoom.deletedAt == null }
                // The addresses, not the ids: a relay indexes the `h` tag, and on the
                // current profile that is a routing id apart from the room's own. Every
                // address a room has had, so a message published to a prior one while
                // it is still inside the retention window is not missed.
                .flatMap { it.routingIds }
                .distinct()
                .sorted()

        /**
         * All relays `live-groups-*` and `mlsMessages` catch-up sync should watch: the user's
         * DM relay union plus up to [MAX_EXTRA_ROOM_RELAYS] distinct validated relays announced
         * in active Marmot rooms' `GroupContext`.
         */
        fun groupRelaysFrom(
            rooms: List<LocalChatRoom>,
            dmRelays: List<NormalizedRelayUrl>,
        ): List<String> {
            val base = dmRelays.map { it.url }.distinct()
            val baseSet = base.toSet()
            val extra = rooms.asSequence()
                .filter { it.chatRoom.mlsGroupState != null }
                .filter { it.chatRoom.leftGroupAt == null && it.chatRoom.deletedAt == null }
                .flatMap { DmRelayRouting.parseRoomRelays(it.chatRoom.announcedRoomRelays()).asSequence() }
                .map { it.url }
                .filter { it !in baseSet }
                .distinct()
                .sorted()
                .take(MAX_EXTRA_ROOM_RELAYS)
                .toList()
            return base + extra
        }

        /**
         * What the confederation subscription asks for: every charter that names one of our keyed
         * rooms (docs/confederation.md, Phase 15). It is the one confederation event still
         * public; what groups say to each other about forming one goes between their inboxes
         * (docs/confederation-without-coordinator.md, D12).
         */
        internal fun confederationFilters(roomIds: List<HexKey>, confederationIds: List<HexKey> = emptyList()): List<Filter> =
            roomIds.chunked(MAX_CONFEDERATION_IDS).map { chunk ->
                Filter(kinds = listOf(ConfederationKinds.CHARTER), tags = mapOf("p" to chunk), limit = INITIAL_GROUP_HISTORY_LIMIT)
            } + confederationIds.distinct().sorted().chunked(MAX_CONFEDERATION_IDS).map { chunk ->
                // Each known confederation's own profile: how every member of every member group
                // hears it changed (docs/confederation-profile.md, D7). Replaceable, so one each.
                Filter(kinds = listOf(MetadataEvent.KIND), authors = chunk, limit = chunk.size)
            }

        /**
         * Every gift wrap `p`-tagged to one of [recipients]: a group's npub, which is its room's
         * id and where nostr-protocol/nips#2361 has a sender tag it, and the group's inbox keys,
         * where an app that only encrypts to the announced key tags it instead. No `since`, as
         * for our own inbox: a wrap's `created_at` is back-dated by up to two days, and a
         * `since` that looks safe is how mail goes missing.
         */
        internal fun groupInboxFilters(recipients: List<HexKey>): List<Filter> =
            recipients.distinct().sorted().chunked(MAX_CONFEDERATION_IDS).map { chunk ->
                Filter(kinds = listOf(InboxWrap.KIND), tags = mapOf("p" to chunk), limit = INITIAL_GROUP_HISTORY_LIMIT)
            }

        /** The keyed rooms a confederation could name: Marmot rooms we are still in, by their own ids. */
        internal fun confederationRoomIdsFrom(rooms: List<LocalChatRoom>): List<HexKey> =
            rooms
                .filter { it.chatRoom.mlsGroupState != null }
                .filter { it.chatRoom.leftGroupAt == null && it.chatRoom.deletedAt == null }
                .map { it.chatRoom.id }
                .distinct()
                .sorted()

        internal fun groupChunks(groupIds: List<HexKey>): List<List<HexKey>> =
            groupIds.chunked(MAX_GROUPS_PER_SUBSCRIPTION)

        internal fun groupSubId(index: Int) = "$GROUP_SUB_ID_PREFIX$index"

        internal fun subscriptionKey(relayUrl: String, subId: String) = "$relayUrl|$subId"

        /**
         * The chunk index a [subscriptionKey] refers to, or [Int.MAX_VALUE] for anything that
         * does not parse — which reads as "past the end", so an unrecognised key is closed
         * rather than kept open forever.
         */
        internal fun subscriptionIndex(key: String) =
            key.substringAfterLast(GROUP_SUB_ID_PREFIX).toIntOrNull() ?: Int.MAX_VALUE
    }

    /**
     * The group ids each `live-groups-<n>` subscription is currently responsible for.
     *
     * Read by the subscription coroutines when they (re-)open, written by the single coroutine
     * collecting the room list. Replaced wholesale rather than mutated, so a reader always
     * sees a coherent chunking.
     */
    @Volatile
    private var groupIdChunks: List<List<HexKey>> = emptyList()

    internal var onGiftWrapCatchUpRetryEmptyForTest: (suspend () -> Unit)? = null

    /**
     * Runs until cancelled. Cancellation is the only exit: the caller scopes this to the
     * active wallet, so a wallet switch tears every subscription down and the new wallet's
     * call builds its own.
     */
    suspend fun observe(keyPair: KeyPair) {
        val publicKey = keyPair.pubKey.toHexKey()

        // collectLatest is the whole lifecycle mechanism: going to the background cancels the
        // block below, and every subscription's `finally` sends its CLOSE on the way out.
        holdConnections.collectLatest { foreground ->
            if (!foreground) {
                logger.i("Backgrounded; live subscriptions closed")
                return@collectLatest
            }

            runWhileForeground(publicKey = publicKey, keyPair = keyPair)
        }
    }

    /**
     * Everything below inherits the caller's dispatcher rather than pinning Dispatchers.IO.
     * `SynchronizationEngine` already launches [observe] on IO, so nothing has moved — but
     * a coroutine that picks its own dispatcher cannot be driven by a test scheduler.
     */
    private class ForegroundSyncState {
        val mutex = Mutex()
        val askedProfileKeys = mutableSetOf<HexKey>()
        /** Members whose inbox this foreground session has already looked at ([followMemberInboxes]). */
        val askedInboxKeys = mutableSetOf<HexKey>()
        val inFlightProfileKeys = mutableSetOf<HexKey>()
        val caughtUpGiftWrapRelays = mutableSetOf<String>()
        val inFlightGiftWrapRelays = mutableSetOf<String>()
        val pendingGiftWrapRequeueRelays = mutableSetOf<String>()
        var desiredGiftWrapRelays: Set<String>? = null
    }

    private suspend fun runWhileForeground(publicKey: HexKey, keyPair: KeyPair): Unit = coroutineScope {
        logger.i("Foregrounded; opening live subscriptions for $publicKey")

        // Before anything is asked for. A socket that was open when the OS suspended us
        // reports itself connected on the way back while being functionally dead, and the
        // relay dropped our subscriptions long ago.
        runCatching { relaysSocketManager.reconnectAll() }
            .onFailure { logger.w(throwable = it) { "Reconnect on foreground failed" } }

        val syncState = ForegroundSyncState()
        val foregroundScope = this

        // Live subscriptions cover the window we are online for; this covers the gap we were
        // not. Neither subsumes the other.
        launch {
            queueCatchUpSynchronization(
                publicKey = publicKey,
                scope = foregroundScope,
                syncState = syncState,
            )
        }

        launch {
            followGiftWrapRelays(
                publicKey = publicKey,
                keyPair = keyPair,
                syncState = syncState,
            )
        }

        launch {
            followUnresolvedMemberProfiles(
                publicKey = publicKey,
                syncState = syncState,
            )
        }

        launch { followMemberInboxes(publicKey = publicKey, syncState = syncState) }

        // Our own lists, where other people look for them: once per foreground, and only to
        // relays they have not reached (docs/nip17-inbox-routing.md, Phase 3).
        launch {
            try {
                val queued = nostrRepository.ensureOwnListsAnnounced(publicKey)
                if (queued > 0) logger.i("Announcing our inbox and outbox lists to $queued more relay(s)")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.w(throwable = t) { "Could not queue our inbox and outbox lists" }
            }
        }

        launch { followPeerSignals(publicKey = publicKey, keyPair = keyPair) }

        launch { followGroupMembership(publicKey = publicKey, keyPair = keyPair) }

        confederationRepository?.let { repository ->
            launch { followConfederations(publicKey = publicKey, keyPair = keyPair, repository = repository) }
        }

        groupDmRepository?.let { repository ->
            launch { followGroupDirectMessages(publicKey = publicKey, keyPair = keyPair, repository = repository) }
        }

        groupInboxRepository?.let { repository ->
            launch { followGroupInboxes(publicKey = publicKey, keyPair = keyPair, repository = repository) }
        }
    }

    /**
     * Keeps `live-group-dm` open on every relay a readable group names, re-sent as rooms gain or
     * lose a 10050 or this device's member gains or loses admin. Wraps go to the group's own
     * pipeline, never to the `NostrEvent` table (docs/group-threshold-ecdh.md, D9).
     */
    @OptIn(FlowPreview::class)
    private suspend fun followGroupDirectMessages(publicKey: HexKey, keyPair: KeyPair, repository: mobi.giza.compose.repository.GroupDmRepository) {
        val secret = keyPair.privKey ?: return
        repository.observeReadableRooms(publicKey)
            .map { groupDmFilters(it) }
            .distinctUntilChanged()
            .debounce(GROUP_CHANGE_DEBOUNCE)
            .collectLatest { byRelay ->
                if (byRelay.isEmpty()) return@collectLatest
                coroutineScope {
                    byRelay.forEach { (relay, filters) ->
                        launch {
                            runLiveSubscription(
                                subId = GROUP_DM_SUB_ID,
                                relayUrl = relay,
                                filters = { filters },
                                keyPair = keyPair,
                                onEvent = { nostrEvent, _ ->
                                    runCatching { repository.receiveWrap(nostrEvent.toEvent(), publicKey, secret) }
                                        .onFailure { logger.w(throwable = it) { "Could not take wrap ${nostrEvent.id} for a group" } }
                                },
                            )
                        }
                    }
                }
            }
    }

    /**
     * Keeps one subscription per relay a group's mail is announced to arrive on, for every
     * group this identity holds an inbox key for, re-sent when that set changes. What arrives
     * goes to [repository] (docs/group-inbox.md, D8).
     */
    @OptIn(FlowPreview::class)
    private suspend fun followGroupInboxes(publicKey: HexKey, keyPair: KeyPair, repository: GroupInboxRepository) {
        repository.observeRoutes(publicKey)
            .distinctUntilChanged()
            .debounce(GROUP_CHANGE_DEBOUNCE)
            .collectLatest { routes ->
                if (routes.isEmpty()) return@collectLatest
                val filters = groupInboxFilters(routes.flatMap { listOf(it.chatRoomId) + it.keys })
                val relays = (routes.flatMap { it.relays } + Relays.DefaultDMRelayList).map { it.url }.distinct()
                coroutineScope {
                    relays.forEach { relay ->
                        launch {
                            runLiveSubscription(
                                subId = GROUP_INBOX_SUB_ID,
                                relayUrl = relay,
                                filters = { filters },
                                keyPair = keyPair,
                                onEvent = { nostrEvent, _ ->
                                    runCatching { repository.receive(nostrEvent.toEvent(), publicKey, keyPair.privKey) }
                                        .onFailure { logger.w(throwable = it) { "Could not file inbox wrap ${nostrEvent.id}" } }
                                },
                            )
                        }
                    }
                }
            }
    }

    /**
     * Keeps one subscription per public relay open on [confederationFilters], re-sent whenever
     * the rooms change. Events go to [repository], never to the
     * `NostrEvent` table (docs/confederation.md, Phase 5).
     */
    @OptIn(FlowPreview::class)
    private suspend fun followConfederations(publicKey: HexKey, keyPair: KeyPair, repository: ConfederationRepository) {
        combine(
            chatRepository.observeChatRoomSummaryListByPublicKey(publicKey).map(::confederationRoomIdsFrom).distinctUntilChanged(),
            repository.observeKnownConfederations(),
        ) { roomIds, confederationIds -> confederationFilters(roomIds, confederationIds) }
            .distinctUntilChanged()
            .debounce(GROUP_CHANGE_DEBOUNCE)
            .collectLatest { filters ->
                if (filters.isEmpty()) return@collectLatest
                coroutineScope {
                    Relays.eventPublishRelaySet.forEach { relay ->
                        launch {
                            runLiveSubscription(
                                subId = CONFEDERATION_SUB_ID,
                                relayUrl = relay.url,
                                filters = { filters },
                                keyPair = keyPair,
                                onEvent = { nostrEvent, _ ->
                                    runCatching { repository.record(nostrEvent.toEvent()) }
                                        .onFailure { logger.w(throwable = it) { "Could not file confederation event ${nostrEvent.id}" } }
                                },
                            )
                        }
                    }
                }
            }
    }

    /**
     * Reconciles what we hold against what the relays hold, for the time we were away.
     *
     * A live subscription answers "what is new since I connected"; negentropy answers "what do
     * you have that I don't". Coming back from the background is exactly the question only the
     * second one can answer, and `limit` on the re-opened subscriptions is a window, not a
     * guarantee.
     */
    private suspend fun queueMemberProfileSync(
        pubkeys: List<HexKey>,
        profileRelays: List<NormalizedRelayUrl>,
        scope: CoroutineScope,
        syncState: ForegroundSyncState,
    ) {
        val toQueue = syncState.mutex.withLock {
            pubkeys
                .map { it.lowercase() }
                .distinct()
                .filter { it !in syncState.askedProfileKeys && syncState.inFlightProfileKeys.add(it) }
        }
        if (toQueue.isEmpty()) return
        val toQueueSet = toQueue.toSet()

        suspend fun attemptEnqueue(needNeg: Boolean, needReq: Boolean): Pair<Boolean, Boolean> {
            var negDone = !needNeg
            var reqDone = !needReq
            if (!negDone) {
                try {
                    nostrRepository.queueNegentropySynchronizeRequest(
                        MemberProfileSync.requests(toQueue, profileRelays)
                    )
                    negDone = true
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w(throwable = t) { "Could not queue member profile negentropy sync for ${toQueue.size} member(s)" }
                }
            }
            if (!reqDone) {
                try {
                    nostrRepository.queueSynchronizeNostrEvent(
                        MemberProfileSync.profileRequests(toQueue)
                    )
                    reqDone = true
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w(throwable = t) { "Could not queue member profile REQ sync for ${toQueue.size} member(s)" }
                }
            }
            return negDone to reqDone
        }

        val (initialNegDone, initialReqDone) = try {
            attemptEnqueue(needNeg = true, needReq = true)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                syncState.mutex.withLock {
                    syncState.inFlightProfileKeys.removeAll(toQueueSet)
                }
            }
            throw e
        }

        if (initialNegDone && initialReqDone) {
            syncState.mutex.withLock {
                syncState.inFlightProfileKeys.removeAll(toQueueSet)
                syncState.askedProfileKeys.addAll(toQueueSet)
            }
            return
        }

        scope.launch {
            try {
                var negDone = initialNegDone
                var reqDone = initialReqDone
                for (retryDelay in QUEUE_RETRY_DELAYS) {
                    delay(retryDelay)
                    val (nextNeg, nextReq) = attemptEnqueue(needNeg = !negDone, needReq = !reqDone)
                    negDone = nextNeg
                    reqDone = nextReq
                    if (negDone && reqDone) {
                        syncState.mutex.withLock {
                            syncState.askedProfileKeys.addAll(toQueueSet)
                        }
                        break
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    syncState.mutex.withLock {
                        syncState.inFlightProfileKeys.removeAll(toQueueSet)
                    }
                }
            }
        }
    }

    private suspend fun queueGiftWrapCatchUp(
        relayUrls: List<String>,
        publicKey: HexKey,
        scope: CoroutineScope,
        syncState: ForegroundSyncState,
    ) {
        val unreconciled = syncState.mutex.withLock {
            relayUrls
                .distinct()
                .filter { it !in syncState.caughtUpGiftWrapRelays && syncState.inFlightGiftWrapRelays.add(it) }
        }
        if (unreconciled.isEmpty()) return
        val ownedRelays = unreconciled.toMutableSet()

        fun buildRequests(targets: List<String>): List<NegentropySynchronizeRequest> {
            val giftWrapFilter = Nip17Filters.inbox(publicKey)
            return targets.map { relayUrl ->
                NegentropySynchronizeRequest(
                    id = NegentropySynchronizeRequest.computeId(
                        relayURL = relayUrl,
                        synchronizationFilter = giftWrapFilter,
                    ),
                    purpose = "chat",
                    synchronizationFilter = giftWrapFilter,
                    relayURL = relayUrl,
                    level = 0,
                )
            }
        }

        val initialSuccess = try {
            val catchUpRequests = buildRequests(unreconciled)
            logger.i("Queueing chat catch-up reconciliation for ${catchUpRequests.size} newly added DM relay(s)")
            nostrRepository.queueNegentropySynchronizeRequest(catchUpRequests)
            true
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                syncState.mutex.withLock {
                    if (ownedRelays.isNotEmpty()) {
                        val ownedSnapshot = ownedRelays.toSet()
                        syncState.inFlightGiftWrapRelays.removeAll(ownedSnapshot)
                        syncState.pendingGiftWrapRequeueRelays.removeAll(ownedSnapshot)
                        ownedRelays.clear()
                    }
                }
            }
            throw e
        } catch (t: Throwable) {
            logger.w(throwable = t) { "Failed to queue chat catch-up reconciliation for ${unreconciled.size} DM relay(s)" }
            false
        }

        if (initialSuccess) {
            val requeueTargets = syncState.mutex.withLock {
                val desired = syncState.desiredGiftWrapRelays
                val toRequeue = ownedRelays.filter { relay ->
                    relay in syncState.pendingGiftWrapRequeueRelays &&
                        relay !in syncState.caughtUpGiftWrapRelays &&
                        (desired == null || relay in desired)
                }
                val toRequeueSet = toRequeue.toSet()
                ownedRelays.filterTo(syncState.caughtUpGiftWrapRelays) { relay ->
                    relay !in toRequeueSet && (desired == null || relay in desired)
                }
                val ownedSnapshot = ownedRelays.toSet()
                syncState.inFlightGiftWrapRelays.removeAll(ownedSnapshot)
                syncState.pendingGiftWrapRequeueRelays.removeAll(ownedSnapshot)
                ownedRelays.clear()
                toRequeue
            }
            if (requeueTargets.isNotEmpty()) {
                queueGiftWrapCatchUp(
                    relayUrls = requeueTargets,
                    publicKey = publicKey,
                    scope = scope,
                    syncState = syncState,
                )
            }
            return
        }

        scope.launch {
            var cancelled = false
            try {
                for (retryDelay in QUEUE_RETRY_DELAYS) {
                    delay(retryDelay)
                    val stillDesired = syncState.mutex.withLock {
                        val desired = syncState.desiredGiftWrapRelays
                        val next = ownedRelays.filter { relay ->
                            relay !in syncState.caughtUpGiftWrapRelays && (desired == null || relay in desired)
                        }
                        val toRelease = ownedRelays.filter { it !in next }
                        if (toRelease.isNotEmpty()) {
                            val releaseSet = toRelease.toSet()
                            ownedRelays.removeAll(releaseSet)
                            syncState.inFlightGiftWrapRelays.removeAll(releaseSet)
                            syncState.pendingGiftWrapRequeueRelays.removeAll(releaseSet)
                        }
                        syncState.pendingGiftWrapRequeueRelays.removeAll(next.toSet())
                        next
                    }
                    if (stillDesired.isEmpty()) {
                        onGiftWrapCatchUpRetryEmptyForTest?.invoke()
                        break
                    }
                    val succeeded = try {
                        val catchUpRequests = buildRequests(stillDesired)
                        logger.i("Retrying chat catch-up reconciliation for ${catchUpRequests.size} DM relay(s)")
                        nostrRepository.queueNegentropySynchronizeRequest(catchUpRequests)
                        true
                    } catch (e: CancellationException) {
                        cancelled = true
                        throw e
                    } catch (t: Throwable) {
                        logger.w(throwable = t) { "Retry failed for chat catch-up reconciliation over ${stillDesired.size} DM relay(s)" }
                        false
                    }
                    if (succeeded) {
                        syncState.mutex.withLock {
                            val desired = syncState.desiredGiftWrapRelays
                            stillDesired.filterTo(syncState.caughtUpGiftWrapRelays) { relay ->
                                relay !in syncState.pendingGiftWrapRequeueRelays && (desired == null || relay in desired)
                            }
                        }
                        break
                    }
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                val requeueTargets = withContext(NonCancellable) {
                    syncState.mutex.withLock {
                        if (ownedRelays.isEmpty()) {
                            emptyList()
                        } else {
                            val ownedSnapshot = ownedRelays.toSet()
                            val desired = syncState.desiredGiftWrapRelays
                            val toRequeue = if (cancelled) {
                                emptyList()
                            } else {
                                ownedRelays.filter { relay ->
                                    relay in syncState.pendingGiftWrapRequeueRelays &&
                                        relay !in syncState.caughtUpGiftWrapRelays &&
                                        (desired == null || relay in desired)
                                }
                            }
                            syncState.inFlightGiftWrapRelays.removeAll(ownedSnapshot)
                            syncState.pendingGiftWrapRequeueRelays.removeAll(ownedSnapshot)
                            ownedRelays.clear()
                            toRequeue
                        }
                    }
                }
                if (!cancelled && requeueTargets.isNotEmpty()) {
                    scope.launch {
                        queueGiftWrapCatchUp(
                            relayUrls = requeueTargets,
                            publicKey = publicKey,
                            scope = scope,
                            syncState = syncState,
                        )
                    }
                }
            }
        }
    }

    private suspend fun queueCatchUpSynchronization(
        publicKey: HexKey,
        scope: CoroutineScope,
        syncState: ForegroundSyncState,
    ) {
        try {
            val rooms = chatRepository.getChatRoomListByPublicKey(publicKey)
            val hiddenGroups = database?.marmotDeviceGroupStateDao()?.listGroups(publicKey).orEmpty()
            val groupIds = (groupIdsFrom(rooms) + hiddenGroups).distinct().sorted()
            val dmRelays = chatRepository.getDmRelaysForPublicKey(publicKey)
            val readRelays = (dmRelays + chatRepository.getRetiredInboxRelays(publicKey)).distinctBy { it.url }

            queueGiftWrapCatchUp(
                relayUrls = readRelays.map { it.url },
                publicKey = publicKey,
                scope = scope,
                syncState = syncState,
            )

            val requests = mutableListOf<NegentropySynchronizeRequest>()
            if (groupIds.isNotEmpty()) {
                val groupSynchronizationFilter = SynchronizationFilter(
                    kinds = arrayOf(GroupEvent.KIND),
                    tags = mapOf("h" to groupIds),
                )
                groupRelaysFrom(rooms, dmRelays).forEach { relayUrl ->
                    requests += NegentropySynchronizeRequest(
                        id = NegentropySynchronizeRequest.computeId(
                            relayURL = relayUrl,
                            synchronizationFilter = groupSynchronizationFilter,
                        ),
                        purpose = mobi.giza.compose.nostr.GroupBackfill.RECONCILE_PURPOSE,
                        synchronizationFilter = groupSynchronizationFilter,
                        relayURL = relayUrl,
                        level = 0,
                    )
                }
            }

            logger.i("Queueing ${requests.size} group catch-up reconciliation(s) over ${groupIds.size} group(s)")
            if (requests.isNotEmpty()) {
                nostrRepository.queueNegentropySynchronizeRequest(requests)
            }

            // The members none of our rooms can name yet. Asked for here, where every room
            // this account has is already in hand, because the ask made where a placeholder
            // is first minted happens once and a Marmot group gives it no second chance --
            // see [MemberProfileSync].
            val unnamedMembers = MemberProfileSync.unresolvedMemberPublicKeys(rooms, publicKey)
            if (unnamedMembers.isNotEmpty()) {
                val profileRelays = (dmRelays + Relays.DefaultDMRelayList).distinctBy { it.url }
                queueMemberProfileSync(
                    pubkeys = unnamedMembers,
                    profileRelays = profileRelays,
                    scope = scope,
                    syncState = syncState,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.w(throwable = t) { "Failed to queue catch-up synchronization" }
        }
    }

    /**
     * Watches the account's room list while foregrounded and immediately queues
     * [MemberProfileSync] for any newly appearing unresolved member pubkeys (e.g., from a
     * Welcome or linked-device room arriving after initial startup) without waiting for a
     * background/foreground cycle.
     */
    @OptIn(FlowPreview::class)
    private suspend fun followUnresolvedMemberProfiles(
        publicKey: HexKey,
        syncState: ForegroundSyncState,
    ): Unit = coroutineScope {
        combine(
            chatRepository.observeChatRoomSummaryListByPublicKey(publicKey),
            chatRepository.observeDmRelaysForPublicKey(publicKey),
        ) { rooms, dmRelays ->
            MemberProfileSync.unresolvedMemberPublicKeys(rooms, publicKey) to dmRelays
        }
            .distinctUntilChanged()
            .debounce(GROUP_CHANGE_DEBOUNCE)
            .collect { (unresolved, dmRelays) ->
                if (unresolved.isEmpty()) return@collect
                val profileRelays = (dmRelays + Relays.DefaultDMRelayList).distinctBy { it.url }
                logger.i("Queueing prompt member profile sync check for ${unresolved.size} unresolved member(s)")
                queueMemberProfileSync(
                    pubkeys = unresolved,
                    profileRelays = profileRelays,
                    scope = this@coroutineScope,
                    syncState = syncState,
                )
            }
    }

    /**
     * Asks for the inbox (kind 10050) of every member of every room this account is in, where
     * none is held or the one held is stale -- wherever they announced it ([InboxDiscovery]).
     *
     * Not tied to the member's name: [followUnresolvedMemberProfiles] asks only for people this
     * device cannot name, and a named member with no inbox is the common case it misses. Each
     * member is looked at once per foreground session; [InboxDiscovery]'s day-bucketed ids make
     * the requests themselves idempotent (docs/nip17-inbox-routing.md, Phase 1).
     */
    @OptIn(FlowPreview::class)
    private suspend fun followMemberInboxes(
        publicKey: HexKey,
        syncState: ForegroundSyncState,
    ) {
        val self = publicKey.lowercase()
        chatRepository.observeChatRoomSummaryListByPublicKey(publicKey)
            .map { rooms ->
                val members = rooms.flatMap { it.localParticipants }.map { it.participant }
                    .filter { !it.participantPublicKey.equals(self, ignoreCase = true) }
                members.map { it.participantPublicKey.lowercase() }.distinct().sorted() to
                    members.mapNotNull { it.relayHint }.distinct().sorted().take(MAX_INBOX_HINT_RELAYS)
            }
            .distinctUntilChanged()
            .debounce(GROUP_CHANGE_DEBOUNCE)
            .collect { (members, hints) ->
                val unseen = syncState.mutex.withLock {
                    members.filter { syncState.askedInboxKeys.add(it) }
                }
                if (unseen.isEmpty()) return@collect
                try {
                    val needed = chatRepository.peersNeedingInboxLookup(unseen)
                    if (needed.isEmpty()) return@collect
                    logger.i("Asking for the inbox of ${needed.size} member(s)")
                    nostrRepository.queueSynchronizeNostrEventIfAbsent(
                        InboxDiscovery.requests(needed, hints = hints, ownerPublicKey = publicKey)
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    // Looked at again next foreground: the session's set is what is forgotten.
                    syncState.mutex.withLock { syncState.askedInboxKeys.removeAll(unseen.toSet()) }
                    logger.w(throwable = t) { "Could not queue inbox discovery for ${unseen.size} member(s)" }
                }
            }
    }

    /**
     * Keeps `live-giftwrap` open on every relay in [ChatRepository.observeDmRelaysForPublicKey] and
     * [ChatRepository.getRetiredInboxRelays] -- our DM relays and those our inbox dropped lately --
     * opening newly added relays and closing removed ones without disturbing active sockets.
     */
    private suspend fun followGiftWrapRelays(
        publicKey: HexKey,
        keyPair: KeyPair,
        syncState: ForegroundSyncState,
    ): Unit = coroutineScope {
        val subscriptions = mutableMapOf<String, Job>()

        // The retired relays are read inside this map, not combined in: both come from our own
        // inbox list, so the DM relays re-emit whenever the retired set can change, and the live
        // subscription opens no later than it did before (docs/nip17-inbox-routing.md, Phase 5).
        chatRepository.observeDmRelaysForPublicKey(publicKey)
            .map { relays -> (relays + chatRepository.getRetiredInboxRelays(publicKey)).map { it.url }.distinct() }
            .distinctUntilChanged()
            .collect { relayUrls ->
                reconcileGiftWrapRelays(
                    relayUrls = relayUrls,
                    subscriptions = subscriptions,
                    publicKey = publicKey,
                    keyPair = keyPair,
                    scope = this,
                    syncState = syncState,
                )
            }
    }

    /**
     * Keeps `live-peer-signal` open on every DM relay, beside `live-giftwrap`: the ephemeral wraps
     * carrying WebRTC offers and answers for files in chat (docs/p2p-media-webtorrent.md, D4), and
     * NIP-AC's call events (docs/p2p-voice-calls.md, D1), which go to `CallSignalInbox`.
     * They go to [mobi.giza.compose.nostr.media.PeerSignalInbox], never to the `NostrEvent` table:
     * a relay stores none, and an offer is worth nothing once its connection is made.
     */
    private suspend fun followPeerSignals(publicKey: HexKey, keyPair: KeyPair): Unit = coroutineScope {
        val since = kotlin.time.Clock.System.now().epochSeconds
        val subscriptions = mutableMapOf<String, Job>()
        chatRepository.observeDmRelaysForPublicKey(publicKey)
            .map { relays -> relays.map { it.url }.distinct() }
            .distinctUntilChanged()
            .collect { relayUrls ->
                // Reconciled like `live-giftwrap`: a relay that stays keeps its subscription, so a
                // changed 10050 opens and closes only what changed.
                val desired = relayUrls.toSet()
                subscriptions.keys.filter { it !in desired }.forEach { subscriptions.remove(it)?.cancelAndJoin() }
                relayUrls.forEach { relayUrl ->
                    if (subscriptions[relayUrl]?.isActive != true) {
                        subscriptions[relayUrl] = launch {
                            runLiveSubscription(
                                subId = PEER_SIGNAL_SUB_ID,
                                relayUrl = relayUrl,
                                filters = { listOf(mobi.giza.compose.nostr.media.PeerSignals.liveFilter(publicKey, since)) },
                                keyPair = keyPair,
                                onEvent = { nostrEvent, _ ->
                                    // One kind carries a file's signals and a call's; only opening
                                    // tells them apart, so each inbox gets every wrap and keeps its own.
                                    val wrap = nostrEvent.toEvent()
                                    mobi.giza.compose.nostr.media.PeerSignalInbox.offerWrap(wrap)
                                    mobi.giza.compose.nostr.call.CallSignalInbox.offerWrap(wrap)
                                },
                            )
                        }
                    }
                }
            }
    }

    private suspend fun reconcileGiftWrapRelays(
        relayUrls: List<String>,
        subscriptions: MutableMap<String, Job>,
        publicKey: HexKey,
        keyPair: KeyPair,
        scope: CoroutineScope,
        syncState: ForegroundSyncState,
    ) {
        val desired = relayUrls.toSet()

        subscriptions.keys
            .filter { it !in desired }
            .forEach { removedRelay ->
                logger.i("Closing $GIFT_WRAP_SUB_ID on $removedRelay: removed from DM relay list")
                subscriptions.remove(removedRelay)?.cancelAndJoin()
            }

        syncState.mutex.withLock {
            val previousDesired = syncState.desiredGiftWrapRelays
            syncState.desiredGiftWrapRelays = desired
            syncState.caughtUpGiftWrapRelays.retainAll(desired)
            syncState.pendingGiftWrapRequeueRelays.retainAll(desired)
            if (previousDesired != null) {
                desired.forEach { relay ->
                    if (relay !in previousDesired && relay in syncState.inFlightGiftWrapRelays) {
                        syncState.pendingGiftWrapRequeueRelays.add(relay)
                    }
                }
            }
        }

        queueGiftWrapCatchUp(
            relayUrls = relayUrls,
            publicKey = publicKey,
            scope = scope,
            syncState = syncState,
        )

        relayUrls.forEach { relayUrl ->
            if (subscriptions[relayUrl]?.isActive != true) {
                subscriptions[relayUrl] = scope.launch {
                    runLiveSubscription(
                        subId = GIFT_WRAP_SUB_ID,
                        relayUrl = relayUrl,
                        filters = { listOf(giftWrapFilter(publicKey)) },
                        keyPair = keyPair,
                    )
                }
            }
        }
    }

    /**
     * Keeps the group subscriptions matching the groups we are actually in.
     *
     * Derived from the room list rather than wired into the places a group is joined, because
     * a group id can appear four ways and only one of them is somewhere anyone would think to
     * call a subscribe function: we create a group, we are added to one (a Welcome processed
     * deep inside `NostrDao.storeNostrEvent`), membership shifts under us via a commit, or we
     * leave. Observing the table catches all four.
     *
     * It also closes the loop: a Welcome arrives on the gift wrap subscription above, a
     * ChatRoom row is written, this flow re-emits, and the group filter widens — so the first
     * message in a group we were just added to arrives without anyone opening a chat.
     */
    @OptIn(FlowPreview::class)
    private suspend fun followGroupMembership(publicKey: HexKey, keyPair: KeyPair): Unit = coroutineScope {
        val subscriptions = mutableMapOf<String, Job>()

        combine(
            chatRepository.observeChatRoomListByPublicKey(publicKey),
            chatRepository.observeDmRelaysForPublicKey(publicKey),
            database?.marmotDeviceGroupStateDao()?.observeGroups(publicKey) ?: flowOf(emptyList()),
        ) { rooms, dmRelays, hiddenGroups ->
            (groupIdsFrom(rooms) + hiddenGroups).distinct().sorted() to groupRelaysFrom(rooms, dmRelays)
        }
            .distinctUntilChanged()
            .debounce(GROUP_CHANGE_DEBOUNCE)
            .collect { (groupIds, relayUrls) ->
                reconcileGroupSubscriptions(
                    groupIds = groupIds,
                    relayUrls = relayUrls,
                    subscriptions = subscriptions,
                    keyPair = keyPair,
                    scope = this,
                )
            }
    }

    /**
     * Brings the open group subscriptions in line with [groupIds] across [relayUrls].
     *
     * A chunk that already has a subscription is updated in place — the relay replaces that
     * subscription's filter and the collector never notices — so a new group does not
     * interrupt delivery on the groups that were already being watched. Chunks that no longer
     * exist have their coroutine cancelled, which sends the CLOSE from its `finally`.
     */
    private suspend fun reconcileGroupSubscriptions(
        groupIds: List<HexKey>,
        relayUrls: List<String>,
        subscriptions: MutableMap<String, Job>,
        keyPair: KeyPair,
        scope: CoroutineScope,
    ) {
        val chunks = groupChunks(groupIds)
        groupIdChunks = chunks

        logger.i("Live group membership: ${groupIds.size} group(s) over ${chunks.size} subscription(s) on ${relayUrls.size} relay(s)")

        val desiredRelays = relayUrls.toSet()
        subscriptions.keys
            .filter { it.substringBefore('|') !in desiredRelays }
            .forEach { key ->
                logger.i("Closing $key: relay removed from DM relay list")
                subscriptions.remove(key)?.cancelAndJoin()
            }

        relayUrls.forEach { relayUrl ->

            chunks.forEachIndexed { index, chunk ->
                val subId = groupSubId(index)
                val key = subscriptionKey(relayUrl = relayUrl, subId = subId)

                if (subscriptions[key]?.isActive == true) {
                    relaysSocketManager.updateLiveSubscription(
                        reqCommand = ReqCmd(subId = subId, filters = listOf(groupFilter(chunk))),
                        relayUrl = relayUrl,
                    )
                } else {
                    subscriptions[key] = scope.launch {
                        runLiveSubscription(
                            subId = subId,
                            relayUrl = relayUrl,
                            // Read at every open rather than captured, so a subscription that
                            // has to be re-opened after a CLOSED comes back with the current
                            // membership rather than the membership it was created with.
                            filters = {
                                groupIdChunks.getOrNull(index)
                                    ?.takeIf { it.isNotEmpty() }
                                    ?.let { listOf(groupFilter(it)) }
                                    .orEmpty()
                            },
                            keyPair = keyPair,
                        )
                    }
                }
            }

            // Membership shrank far enough to need fewer subscriptions.
            subscriptions.keys
                .filter { it.startsWith("$relayUrl|$GROUP_SUB_ID_PREFIX") }
                .filter { subscriptionIndex(it) >= chunks.size }
                .forEach { key ->
                    logger.i("Closing $key: no groups left in that chunk")
                    // Joined, not just cancelled. The CLOSE is sent from that coroutine's
                    // finally, so returning before it lands would let a later reconcile open a
                    // subscription on the same id that the old one then closes out from under.
                    subscriptions.remove(key)?.cancelAndJoin()
                }
        }
    }

    /**
     * Keeps one subscription open on one relay, re-opening it if the relay ends it.
     *
     * A socket that merely drops needs nothing from here: the pool replays the REQ on
     * reconnect and the collector below, which is attached to the socket client rather than
     * to a session, simply starts receiving again. This loop is for the other case — a relay
     * that answered with CLOSED, which is terminal for that subscription and needs a new one.
     */
    private suspend fun runLiveSubscription(
        subId: String,
        relayUrl: String,
        filters: () -> List<Filter>,
        keyPair: KeyPair,
        onEvent: (suspend (NostrEvent, String) -> Unit)? = null,
    ) {
        var reopenDelay = INITIAL_REOPEN_DELAY
        var authRequiredAttempts = 0

        try {
            while (currentCoroutineContext().isActive) {
                val currentFilters = filters()
                if (currentFilters.isEmpty()) {
                    // Nothing to ask for right now — a group chunk emptied out and the
                    // reconcile that will cancel this coroutine has not run yet.
                    delay(INITIAL_REOPEN_DELAY)
                    continue
                }

                val end = try {
                    collectUntilClosed(
                        subId = subId,
                        relayUrl = relayUrl,
                        filters = currentFilters,
                        keyPair = keyPair,
                        onEvent = onEvent,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    logger.e("Live subscription $subId on $relayUrl failed", error)
                    SubscriptionEnd(reason = error.message, reachedEose = false)
                }

                // A subscription that got as far as EOSE was working. Whatever ended it is a
                // new problem, not a continuing one, so it does not inherit the old backoff.
                if (end.reachedEose) {
                    reopenDelay = INITIAL_REOPEN_DELAY
                    authRequiredAttempts = 0
                } else if (!isRelayAuthRequired(end.reason)) {
                    authRequiredAttempts = 0
                }

                val waitDelay = if (isRelayBackPressure(end.reason)) {
                    // Answering "you have too many subscriptions" by opening another one
                    // promptly is how one refusal becomes a flood of them; start well past
                    // a plain failure's delay and double up to the ceiling if it persists.
                    logger.w("$relayUrl is rate limiting $subId; backing off")
                    reopenDelay = if (reopenDelay < INITIAL_RATE_LIMITED_REOPEN_DELAY) {
                        INITIAL_RATE_LIMITED_REOPEN_DELAY
                    } else {
                        minOf(reopenDelay * 2, MAX_REOPEN_DELAY)
                    }
                    reopenDelay
                } else if (isRelayAuthRequired(end.reason) && authRequiredAttempts < 2) {
                    authRequiredAttempts++
                    if (authRequiredAttempts == 1) {
                        INITIAL_AUTH_REQUIRED_REOPEN_DELAY
                    } else {
                        SECOND_AUTH_REQUIRED_REOPEN_DELAY
                    }
                } else {
                    reopenDelay = minOf(reopenDelay * 2, MAX_REOPEN_DELAY)
                    reopenDelay
                }

                logger.w("Re-opening $subId on $relayUrl in $waitDelay (ended: ${end.reason})")
                delay(waitDelay)
            }
        } finally {
            // NonCancellable so a cancelled manager still releases the retained REQ, which is
            // what tells the socket it no longer has a reason to reconnect.
            withContext(NonCancellable) {
                runCatching { relaysSocketManager.closeLiveSubscription(subId, relayUrl) }
                    .onFailure { logger.w(throwable = it) { "Failed to close $subId on $relayUrl" } }
            }
        }
    }

    private data class SubscriptionEnd(
        /** The relay's CLOSED reason, or the failure that ended the collection. */
        val reason: String?,
        /** Whether the relay got as far as sending EOSE before it ended. */
        val reachedEose: Boolean,
    )

    private suspend fun collectUntilClosed(
        subId: String,
        relayUrl: String,
        filters: List<Filter>,
        keyPair: KeyPair,
        onEvent: (suspend (NostrEvent, String) -> Unit)? = null,
    ): SubscriptionEnd {
        val handle: suspend (NostrEvent) -> Unit = { event ->
            if (onEvent != null) onEvent(event, relayUrl) else save(event, relayUrl, keyPair)
        }
        var reason: String? = null
        var reachedEose = false

        relaysSocketManager.openLiveSubscription(
            reqCommand = ReqCmd(subId = subId, filters = filters),
            relayUrl = relayUrl,
        ).transformWhile { message ->
            emit(message)
            !message.endsLiveSubscription()
        }.collect { message ->
            when (message) {
                is NostrIncomingMessage.EventMessage -> {
                    message.nostrEvent?.let { handle(it) }
                }

                is NostrIncomingMessage.EventsMessage -> {
                    message.nostrEvents.forEach { handle(it) }
                }

                is NostrIncomingMessage.EoseMessage -> {
                    reachedEose = true
                    logger.i("$subId on $relayUrl has caught up; now live")
                }

                is NostrIncomingMessage.ClosedMessage -> {
                    reason = message.message
                    logger.w("Relay closed $subId ($relayUrl): ${message.message}")
                }

                is NostrIncomingMessage.NoticeMessage -> {
                    // Advisory only. A NOTICE carries no subscription id, so it is delivered
                    // to every collector on the socket — acting on one here would let an
                    // unrelated relay complaint tear this subscription down.
                    logger.d("Notice while running $subId ($relayUrl): ${message.message}")
                }

                else -> logger.d("Unhandled message on $subId ($relayUrl): $message")
            }
        }

        return SubscriptionEnd(reason = reason, reachedEose = reachedEose)
    }

    /**
     * Saved inline rather than in a launched coroutine, on purpose. Sequential writes keep
     * the events in the order the relay sent them and let the socket's buffer do the
     * back-pressure, instead of fanning a burst out into a coroutine per event.
     */
    private suspend fun save(nostrEvent: NostrEvent, relayUrl: String, keyPair: KeyPair) {
        nostrRepository.saveNostrEvent(
            nostrEvent = nostrEvent,
            relayURL = relayUrl,
            synchronizationRelayURLs = listOf(relayUrl),
            level = 0,
            activeKeyPair = keyPair,
        )
    }
}
