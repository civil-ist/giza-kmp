package mobi.giza.compose.database.repository

import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageRelayListEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.hints.EventHintBundle
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.tags.hashtags.hashtags
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip01Core.tags.references.references
import com.vitorpamplona.quartz.nip02FollowList.ContactListEvent
import com.vitorpamplona.quartz.nip02FollowList.RelaySet
import com.vitorpamplona.quartz.nip02FollowList.tags.ContactTag
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import com.vitorpamplona.quartz.nip10Notes.content.findHashtags
import com.vitorpamplona.quartz.nip10Notes.content.findNostrUris
import com.vitorpamplona.quartz.nip10Notes.content.findURLs
import com.vitorpamplona.quartz.nip10Notes.tags.markedETags
import com.vitorpamplona.quartz.nip10Notes.tags.notify
import com.vitorpamplona.quartz.nip10Notes.tags.prepareETagsAsReplyTo
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip18Reposts.RepostEvent
import com.vitorpamplona.quartz.nip18Reposts.quotes.QEventTag
import com.vitorpamplona.quartz.nip18Reposts.quotes.quotes
import com.vitorpamplona.quartz.nip21UriScheme.toNostrUri
import com.vitorpamplona.quartz.nip25Reactions.ReactionEvent
import com.vitorpamplona.quartz.nip31Alts.AltTag
import com.vitorpamplona.quartz.nip50Search.SearchRelayListEvent
import com.vitorpamplona.quartz.nip51Lists.relayLists.FavoriteRelayListEvent
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.LinkPreviewRevokedException
import mobi.giza.compose.database.dao.NostrEventDao
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GiftWrapSeal
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.UnsignedNostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalAccount
import mobi.giza.compose.database.model.intermdiate.LocalBroadcastNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.database.query.NostrEventFilterQuery
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.DeliveryReceipt
import mobi.giza.compose.nostr.Relays
// NIP-51 has two RelayTag classes with identical `assemble` signatures: the generic list one
// uses "r", while the relay-list events (kind 10007 search, kind 10012 feeds) parse "relay".
// Importing the wrong one compiled cleanly and produced lists nothing could read back.
import com.vitorpamplona.quartz.nip51Lists.relayLists.tags.RelayTag
import com.vitorpamplona.quartz.nip57Zaps.ZapReceiptEvent
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.dao.MarmotOutboundDao
import mobi.giza.compose.database.dao.StoreNostrEventOutcome
import mobi.giza.compose.managers.ChillDkgRitualManager
import mobi.giza.compose.managers.DeviceGroupGiftWrapRouteResult
import mobi.giza.compose.managers.DeviceGroupRouteOutcome
import mobi.giza.compose.managers.DeviceGroupRoutingGuard
import mobi.giza.compose.managers.DeviceGroupStores
import mobi.giza.compose.managers.PendingInboundLinkWelcome
import mobi.giza.compose.managers.ConfederationActor
import mobi.giza.compose.managers.ConfederationRitualManager
import mobi.giza.compose.managers.ConfederationSigningManager
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.InboxFollowThrough
import mobi.giza.compose.managers.ShareRefreshManager
import mobi.giza.compose.managers.StoredSecretManager
import mobi.giza.compose.managers.InboxKeyRitualManager
import mobi.giza.compose.managers.InboxRotation
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import mobi.giza.compose.database.model.PreOpenedGiftWrap
import mobi.giza.compose.database.model.PendingMarmotDirectMessage
import mobi.giza.compose.database.model.deferredRemoteDirectMessageMutex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.normalizedRelayComparisonKey

/**
 * @param activeIdentity whose requests the two fetch queues are stamped with. Every
 *   request queued through here is queued *as* the active identity -- a screen cannot
 *   queue anything as anyone else -- so the stamp is the repository's, not the call
 *   site's, and no call site can forget it. Defaults to nobody, which stamps nothing
 *   and is what a test that has no identity gets.
 */
class DatabaseNostrRepository(
    private val database: mobi.giza.compose.database.GizaDatabase,
    private val scope: CoroutineScope,
    private val activeIdentity: StateFlow<Identity?> = MutableStateFlow(null),
    private val lifecycleHooks: mobi.giza.compose.extension.HostLifecycleHooks =
        mobi.giza.compose.extension.HostLifecycleHooks.NONE,
): mobi.giza.compose.repository.NostrRepository, mobi.giza.compose.repository.RelayRepository {
    companion object {
        const val TAG = "DatabaseNostrRepository"

        /** Falls back to the same window the per-shape queries this replaced hard-coded. */
        private const val DEFAULT_NEGENTROPY_LIMIT = 50

        /** Keeps Room `IN (:publicKeys)` queries comfortably below SQLite's 999-bind limit. */
        private const val PROFILE_IN_QUERY_CHUNK_SIZE = 500

        /**
         * Bound on how old a previously `failed` broadcast request may be and still get
         * resurrected automatically on process startup. Older failures stay `failed` unless the
         * in-session retry sweeper sees their target relay connect (or negentropy reconciles).
         */
        internal val STARTUP_FAILED_REQUEUE_WINDOW = 24.hours

        private val storeNostrEventMutex = Mutex()

        /** Serializes remote pre-open attempts; the stored/seal checks run again after waiting. */
        private val remotePreOpenMutex = Mutex()

        private const val DEVICE_GROUP_RETRY_ID_PREFIX = "dg-retry:"

        internal fun parseDeviceGroupRetryAttempt(requestId: String): Int {
            if (!requestId.startsWith(DEVICE_GROUP_RETRY_ID_PREFIX)) return 0
            return requestId.removePrefix(DEVICE_GROUP_RETRY_ID_PREFIX)
                .substringBefore(':')
                .toIntOrNull()
                ?.coerceAtLeast(1)
                ?: 1
        }

        internal fun parseDeviceGroupRetryEventId(requestId: String): String? {
            if (!requestId.startsWith(DEVICE_GROUP_RETRY_ID_PREFIX)) return null
            val parts = requestId.removePrefix(DEVICE_GROUP_RETRY_ID_PREFIX).split(':')
            return parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
        }

        internal fun defaultDeviceGroupRetryDelay(attempt: Int): Duration =
            minOf(1L shl minOf((attempt - 1).coerceAtLeast(0), 5), 30L).seconds
    }

    private data class DeferredDeviceGroupEvent(
        val nostrEvent: NostrEvent,
        val relayURL: String,
        val ownerPublicKey: HexKey,
        val purpose: String,
        val level: Int,
        var nextAttempt: Int,
        val sourceRequestIds: MutableSet<String> = linkedSetOf(),
        val activeKeyPair: KeyPair,
    )

    private val deviceGroupRetryMutex = Mutex()
    private val unpersistedDeferredRequestIds = LinkedHashSet<String>()
    private val inMemoryDeferredDeviceGroupEvents = LinkedHashMap<HexKey, DeferredDeviceGroupEvent>()
    private val activeSynchronizeRequestIds = LinkedHashSet<String>()
    private val receivedDurableEventByRequestId = LinkedHashMap<String, HexKey?>()
    private val unpersistedResetRequests = LinkedHashMap<String, Int>()
    private val unpersistedFailedRequests = LinkedHashMap<String, Int>()
    private var deferredRetryFlusherJob: Job? = null
    internal val deferredRetryFlusherJobForTest: Job? get() = deferredRetryFlusherJob
    internal var beforeDeferredSyncInsertHookForTest: (() -> Unit)? = null
    internal var beforeDeferredSyncResetHookForTest: (() -> Unit)? = null
    internal var beforeStaleSyncRequeueHookForTest: (() -> Unit)? = null
    internal var beforeStoreNostrEventHookForTest: ((NostrEvent) -> Unit)? = null
    internal var beforeSyncCompletionWriteHookForTest: ((String) -> Unit)? = null
    internal var deferredInMemoryRetryDelayForTest: ((Int) -> Duration)? = null
    internal var onBeforeRouteDeviceGroupEventForTest: (suspend (NostrEvent) -> Unit)? = null

    val logger = Logger.withTag(TAG)

    /** Serializes status transitions on broadcast rows so concurrent OK/timeout/echo paths cannot regress `published`. */
    private val broadcastStatusMutex = Mutex()

    private val _terminalBroadcastRequestIds = MutableSharedFlow<Long>(extraBufferCapacity = 256)
    override val terminalBroadcastRequestIds: Flow<Long> = _terminalBroadcastRequestIds.asSharedFlow()

    override suspend fun getLocalAccounts(): List<LocalAccount> {
        return database.unsignedNostrEventDao().getLocalAccounts()
    }

    override suspend fun observeLocalAccount(publicKey: HexKey): Flow<LocalAccount?> {
        return database.unsignedNostrEventDao().observeProfile(publicKey)
    }

    override suspend fun getProfileWithPublicKey(publicKey: HexKey): Profile? {
        return database.profileDao().getProfileByPublicKey(publicKey)
    }

    override suspend fun observeProfileWithPublicKey(publicKey: HexKey): Flow<Profile?> {
        return database.profileDao().observeProfileByPublicKey(publicKey)
    }

    override fun observeProfilesByPublicKeys(publicKeys: List<HexKey>): Flow<List<Profile>> {
        val distinctKeys = publicKeys.distinct()
        if (distinctKeys.isEmpty()) return kotlinx.coroutines.flow.flowOf(emptyList())
        if (distinctKeys.size <= PROFILE_IN_QUERY_CHUNK_SIZE) {
            return database.profileDao().observeProfilesByPublicKeys(distinctKeys)
        }
        val chunkFlows = distinctKeys
            .chunked(PROFILE_IN_QUERY_CHUNK_SIZE)
            .map { chunk -> database.profileDao().observeProfilesByPublicKeys(chunk) }
        return kotlinx.coroutines.flow.combine(chunkFlows) { batches ->
            batches.flatMap { it }
        }
    }

    override suspend fun observeRelation(
        publicKey: HexKey,
        activePublicKey: HexKey
    ): Flow<List<mobi.giza.compose.database.model.Connection>> {
        return database.connectionDao().observeRelation(
            alicePublicKey = publicKey,
            bobPublicKey = activePublicKey
        )
    }

    override suspend fun deleteConnection(connection: mobi.giza.compose.database.model.Connection) {
        database.connectionDao().delete(connection)
    }

    override suspend fun observeUnsignedNostrEvents(publicKey: HexKey): Flow<List<UnsignedNostrEvent>> {
        return database.unsignedNostrEventDao().observeUnsignedNostrEvents(publicKey)
    }

    override suspend fun observePendingBroadcastNostrEventRequests(): Flow<LocalBroadcastNostrEventRequest?> {
        return database.broadcastNostrEventRequestDao().observeBroadcastNostrEventRequestsByStatus("pending")
    }

    override suspend fun observePendingBroadcastHeadPerRelay(): Flow<List<LocalBroadcastNostrEventRequest>> =
        database.broadcastNostrEventRequestDao().observePendingBroadcastHeadPerRelay()

    override suspend fun claimPendingBroadcastRequest(
        broadcastNostrEventRequest: BroadcastNostrEventRequest,
    ): Boolean = broadcastStatusMutex.withLock {
        if (broadcastNostrEventRequest.id == 0L) {
            return@withLock false
        }
        database.broadcastNostrEventRequestDao().claimPendingBroadcastRequest(
            id = broadcastNostrEventRequest.id,
            updatedAt = Clock.System.now(),
        ) > 0
    }

    override suspend fun observePendingSynchronizeNostrEventRequests(ownerPublicKey: HexKey): Flow<mobi.giza.compose.database.model.SynchronizeNostrEventRequest?> {
        return database.synchronizeNostrEventRequestDao().observeSynchronizeNostrEventRequestsByStatusFor("pending", ownerPublicKey)
    }

    override suspend fun observePendingNegentropySynchronizeRequests(ownerPublicKey: HexKey): Flow<mobi.giza.compose.database.model.NegentropySynchronizeRequest?> {
        return database.negentropySynchronizeRequestDao().observeNegentropySynchronizeRequestsByStatusFor("pending", ownerPublicKey)
    }

    private fun signerOf(activeKeyPair: KeyPair): NostrSigner? =
        activeIdentity.value
            ?.takeIf { it.nostrPublicKey.equals(activeKeyPair.pubKey.toHexKey(), ignoreCase = true) }
            ?.signer

    private fun hostKeySeedOf(activeKeyPair: KeyPair): ByteArray? =
        activeIdentity.value
            ?.takeIf { it.nostrPublicKey.equals(activeKeyPair.pubKey.toHexKey(), ignoreCase = true) }
            ?.hostKeySeed
            ?: activeKeyPair.privKey

    /**
     * When running with a NIP-46 remote signer (`activeKeyPair.privKey == null` and a [NostrSigner]
     * is active for this identity), unwraps and unseals a gift wrap BEFORE acquiring
     * [storeNostrEventMutex] or starting a Room `@Transaction`, so SQLite locks are never held
     * while waiting on remote signer relays or user approval.
     */
    private suspend fun preOpenIfRemote(
        nostrEvent: NostrEvent,
        activeKeyPair: KeyPair,
        alreadyOpened: DeviceGroupGiftWrapRouteResult? = null,
    ): PreOpenedGiftWrap? {
        if (nostrEvent.kind != GiftWrapEvent.KIND || activeKeyPair.privKey != null) return null
        val signer = signerOf(activeKeyPair) ?: return null
        val wrap = nostrEvent.toGiftWrapMessageWithReceiverPTag() ?: return null
        if (!wrap.isAddressedTo(activeKeyPair)) return null
        if (database.disappearingDao().isTombstoned(nostrEvent.id)) return null
        // An existing wrap without a seal is exactly the retry case after Amber was offline or
        // denied an earlier attempt. The seal check, repeated after this mutex waits, is also
        // what prevents a concurrent live/backfill pair from issuing the same two RPC calls.
        if (database.giftWrapSealDao().countForMessage(wrap.id) > 0) return null

        // Reuse an ordinary wrap already decrypted by single-pass device-group inspection so a
        // NIP-46 remote signer is never prompted twice for the same kind:1059 event.
        val cachedSeal = alreadyOpened?.ordinarySeal
        val cachedRumor = alreadyOpened?.ordinaryRumor
        if (cachedSeal != null && cachedRumor != null) {
            val seal = GiftWrapSeal(
                id = cachedSeal.id,
                publicKey = cachedSeal.pubKey,
                content = cachedSeal.content,
                tags = cachedSeal.tags,
                createdAt = Instant.fromEpochSeconds(cachedSeal.createdAt),
                signature = cachedSeal.sig,
                giftWrapMessageId = wrap.id,
            )
            val basePayload = GiftWrapPayload(
                id = seal.id,
                giftWrapSealId = seal.id,
                publicKey = cachedRumor.pubKey,
                kind = cachedRumor.kind,
                tags = cachedRumor.tags,
                content = cachedRumor.content,
                createdAt = Instant.fromEpochSeconds(cachedRumor.createdAt),
                chatRoomId = "",
            )
            val payload = basePayload.aggregatedParticipantsPublicKey()?.let {
                basePayload.copy(chatRoomId = it)
            } ?: return null
            return PreOpenedGiftWrap(
                giftWrapMessageId = wrap.id,
                seal = seal,
                payload = payload,
            )
        }

        return try {
            val seal = wrap.decryptGiftWrapSeal(signer) ?: return null
            val payload = seal.decryptGiftWrapPayload(signer) ?: return null
            PreOpenedGiftWrap(
                giftWrapMessageId = wrap.id,
                seal = seal,
                payload = payload,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w("Remote signer could not pre-open gift wrap ${nostrEvent.id}: ${e.message}")
            null
        }
    }

    override suspend fun reopenInbox(activeKeyPair: KeyPair): Int {
        if (activeKeyPair.privKey != null) {
            val hostKeySeed = hostKeySeedOf(activeKeyPair)
            val signer = signerOf(activeKeyPair)
            // Under the same lock as every other write through indexNostrEvent.
            val opened = storeNostrEventMutex.withLock {
                val count = database.nostrDao().reopenInbox(
                    activeKeyPair = activeKeyPair,
                    hostKeySeed = hostKeySeed,
                    signer = signer,
                )
                database.flushPendingStateEpochCommit()
                count
            }
            // A remote profile converted to local signing keeps the same deferred MLS work.
            signer?.let { activeSigner ->
                database.nostrDao().deferredRemoteDirectMessages().forEach { pending ->
                    completeDirectMessageIfRemote(pending, activeKeyPair, activeSigner)
                }
            }
            replayUnresolvedRoomsForIdentity(activeKeyPair, hostKeySeed, signer)
            return opened
        }
        val signer = signerOf(activeKeyPair) ?: return 0
        val hostKeySeed = hostKeySeedOf(activeKeyPair)
        val me = activeKeyPair.pubKey.toHex()
        val unopened = database.giftWrapMessageDao().getUnopenedAddressedTo(me)
        // An empty personal inbox does not mean there is no deferred MLS work to reopen.
        logger.i("Reopening ${unopened.size} gift wrap(s) addressed to $me via remote signer")

        var opened = 0
        for (wrap in unopened) {
            val nostrEvent = database.nostrEventDao().getNostrEventById(wrap.nostrEventId) ?: continue
            val relayURL = database.nostrEventRelayDao().getRelayUrls(nostrEvent.id).firstOrNull()
                ?: Relays.DefaultDMRelayList.first().url
            remotePreOpenMutex.withLock {
                val preOpened = preOpenIfRemote(nostrEvent, activeKeyPair)
                if (preOpened != null) {
                    storeNostrEventMutex.withLock {
                        var wrapFailedBestEffort = false
                        try {
                            try {
                                database.nostrDao().reopenGiftWrap(
                                    nostrEvent = nostrEvent,
                                    relayURL = relayURL,
                                    activeKeyPair = activeKeyPair,
                                    preOpened = preOpened,
                                    hostKeySeed = hostKeySeed,
                                    signer = signer,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                throw e
                            } catch (e: Throwable) {
                                wrapFailedBestEffort = true
                                logger.w("Gift wrap ${wrap.id} could not be reopened via remote signer", e)
                            }
                        } finally {
                            // Finalize outside best-effort catch (and even on cancellation) so any
                            // transient epoch-finalization failure aborts processing instead of
                            // allowing a subsequent wrap to reuse the same epoch (H3).
                            withContext(NonCancellable) {
                                database.flushPendingStateEpochCommit()
                            }
                        }
                        if (!wrapFailedBestEffort && database.giftWrapSealDao().countForMessage(wrap.id) > 0) opened++
                    }
                }
            }
        }
        database.nostrDao().deferredRemoteDirectMessages().forEach { pending ->
            completeDirectMessageIfRemote(pending, activeKeyPair, signer)
        }
        replayUnresolvedRoomsForIdentity(activeKeyPair, hostKeySeed, signer)
        logger.i("Reopened $opened of ${unopened.size} gift wrap(s) for $me via remote signer")
        return opened
    }

    private suspend fun replayUnresolvedRoomsForIdentity(
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ) {
        if (activeKeyPair.privKey == null && signer == null) return
        val userPublicKey = activeKeyPair.pubKey.toHex()
        val roomIds = database.chatMessageDao().getChatRoomIdsWithUnresolvedOuterMarmotEvents(
            userPublicKey = userPublicKey,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
        )
        if (roomIds.isEmpty()) return

        for (chatRoomId in roomIds) {
            runAutoReplayUnderStoreLock(
                chatRoomId = chatRoomId,
                activeKeyPair = activeKeyPair,
                hostKeySeed = hostKeySeed,
                signer = signer,
            )
        }
    }

    override suspend fun resumeRunningCeremonies(activeKeyPair: KeyPair): Int {
        val privateKey = hostKeySeedOf(activeKeyPair) ?: return 0

        // Under the same lock as the inbound path that otherwise drives a ritual, so
        // a message arriving mid-sweep is not acted on twice at once.
        return storeNostrEventMutex.withLock {
            val userPublicKey = activeKeyPair.pubKey.toHexKey()
            FrostSigningManager.resumeCompleted(database, userPublicKey)
            InboxFollowThrough.resumeCompleted(database, userPublicKey)
            ChillDkgRitualManager.resumeRunning(
                database = database,
                userPublicKey = userPublicKey,
                nostrPrivateKey = privateKey
            ) + ShareRefreshManager.resumeRunning(
                database = database,
                userPublicKey = userPublicKey,
                nostrPrivateKey = privateKey
            ) + FrostSigningManager.resumeVouched(
                database = database,
                userPublicKey = userPublicKey,
            ) + StoredSecretManager.resume(
                database = database,
                userPublicKey = userPublicKey,
                nostrPrivateKey = privateKey
            ) + InboxKeyRitualManager.resumeRunning(
                database = database,
                userPublicKey = userPublicKey,
                nostrPrivateKey = privateKey
            ) + InboxRotation.pass(
                database = database,
                userPublicKey = userPublicKey,
                nostrPrivateKey = privateKey
            )
        }
    }

    override suspend fun createNewProfile(
        publicKey: HexKey,
        name: String?,
        biography: String?,
        onCompletion: suspend () -> Unit
    ) {
        logger.d("createNewProfile: $publicKey")

        saveUnsignedNostrEvents(bootstrapUnsignedEvents(publicKey, name, biography))

        onCompletion.invoke()
    }

    override suspend fun setUpProfileForExistingKey(
        publicKey: HexKey,
        placeholderUnsignedNostrEventId: Long,
        name: String?,
        biography: String?,
    ) {
        logger.d("setUpProfileForExistingKey: $publicKey")

        val events = bootstrapUnsignedEvents(publicKey, name, biography)
        val profile = events.first { it.kind == MetadataEvent.KIND }

        // The placeholder row is *replaced*, under its own id, rather than joined by a
        // second kind 0: `getLocalAccounts` is every kind-0 row, and two for one pubkey
        // would be two accounts disagreeing about which is this one. Its `signedAt` goes
        // back to null so the notary signs it, and the sync requests that hang off the id
        // stay where they are as the record of the search that found nothing.
        database.unsignedNostrEventDao().upsert(
            profile.copy(
                id = placeholderUnsignedNostrEventId,
                signedAt = null,
            )
        )
        saveUnsignedNostrEvents(events.filterNot { it.kind == MetadataEvent.KIND })
    }

    override suspend fun prepareForgetLocalAccount(publicKey: HexKey) {
        lifecycleHooks.prepareForgetOwner(publicKey)
    }

    override suspend fun forgetLocalAccount(publicKey: HexKey) {
        logger.d("forgetLocalAccount: $publicKey")
        lifecycleHooks.prepareForgetOwner(publicKey)
        database.unsignedNostrEventDao().deleteAllForPublicKey(publicKey)
        lifecycleHooks.forgetOwner(publicKey)
    }

    /**
     * What a key gets when it first becomes a profile here: the kind 0, a contact list
     * that follows itself, and the relay lists the app reads, all pointed at the defaults.
     * The kind 0 is first.
     */
    private fun bootstrapUnsignedEvents(
        publicKey: HexKey,
        name: String?,
        biography: String?,
    ): List<UnsignedNostrEvent> {
        val profileEventTemplate = MetadataEvent.createNew(
            name = name,
            about = biography,
        )

        val unsignedNostrEvents = mutableListOf(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = profileEventTemplate.kind,
                createdAt = Instant.fromEpochSeconds(profileEventTemplate.createdAt),
                tags = profileEventTemplate.tags,
                content = profileEventTemplate.content,
                signedAt = null
            )
        )

        val followUsers = listOf(ContactTag(publicKey, null, null))
        val contactListTagList = followUsers.map { it.toTagArray() }

        unsignedNostrEvents.add(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = ContactListEvent.KIND,
                tags = contactListTagList.toTypedArray(),
                content = RelaySet.assemble(
                    emptyMap()
                )
            )
        )

        unsignedNostrEvents.add(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = DmRelayListEvent.KIND,
                tags = DmRelayListEvent.createTagArray(
                    Relays.DefaultDMRelayList
                ),
                content = ""
            )
        )

        unsignedNostrEvents.add(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = KeyPackageRelayListEvent.KIND,
                tags = Relays.DefaultDMRelayList.map { arrayOf("relay", it.url) }
//                    .plusElement(AltTag.assemble(KeyPackageRelayListEvent.ALT_DESCRIPTION))
                    .toTypedArray(),
                content = ""
            )
        )



        unsignedNostrEvents.add(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = SearchRelayListEvent.KIND,
                tags = Relays.DefaultSearchRelayList.map {
                    RelayTag.assemble(
                        it
                    )
                }.toTypedArray(),
                content = ""
            )
        )

        unsignedNostrEvents.add(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = FavoriteRelayListEvent.KIND,
                tags = arrayOf(
//                    AltTag.assemble(FavoriteRelayListEvent.ALT)
                ),
                privateTags = Relays.DefaultDMRelayList.map {
                    RelayTag.assemble(
                        it
                    )
                }.toTypedArray(),
                content = ""
            )
        )

        return unsignedNostrEvents
    }

    override suspend fun signInToProfile(
        publicKey: HexKey
    ) {
        // Idempotent by pubkey. Until the read-only kind, nothing called this twice for
        // one key -- the writers refused a second sign-in before it got here. Pasting the
        // nsec of a key held read-only is the first path that signs in a pubkey whose
        // account already exists, and a second placeholder would be two kind-0 rows for
        // one pubkey: two accounts disagreeing about which is this one, the failure
        // `setUpProfileForExistingKey`'s own comment describes.
        if (database.unsignedNostrEventDao().getLocalAccounts().any { it.unsignedNostrEvent?.pubKey == publicKey }) {
            logger.d("signInToProfile: $publicKey already has an account here, nothing to plant")
            return
        }

        val profileEventTemplate = MetadataEvent.createNew()

        saveUnsignedNostrEvent(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = profileEventTemplate.kind,
                createdAt = Instant.fromEpochSeconds(profileEventTemplate.createdAt),
                tags = profileEventTemplate.tags,
                content = profileEventTemplate.content,
                signedAt = GENESIS_AT // This will keep us from trying to sign this event... but we should automatically sync the npub profile
            )
        )
    }
    override suspend fun createNewTextNote(
        publicKey: HexKey,
        mentionedPublicKeys: List<HexKey>,
        textInput: String,
        inReplyToNostrEvent: mobi.giza.compose.database.model.intermdiate.LocalNostrEvent?,
        quotedNostrEvent: mobi.giza.compose.database.model.intermdiate.LocalNostrEvent?,
        onError: () -> Unit,
        onSuccess: () -> Unit
    ) {
        val quotedNostrURI = quotedNostrEvent?.let {
            // TODO: Convert qoutedNostrEvent to nostrURI
            val quotedTextNoteEvent = it.nostrEvent.toTextNoteEvent()

            val relayHint = null // TODO: get relyhint from where ever the nostrEvent was synced from...

            "\n${quotedTextNoteEvent.toNostrUri(relayHint)}"
        } ?: ""
        val text: String = textInput + quotedNostrURI

        // TODO: Handle mentioned profile tags...
        val textNote = TextNoteEvent.build(
            note = text,
        ) {
            inReplyToNostrEvent?.let {
                val replyToTextNoteEvent = it.nostrEvent.toTextNoteEvent()

                val replyingTo = EventHintBundle(
                    replyToTextNoteEvent
                )

                val tags = prepareETagsAsReplyTo(replyingTo)

                markedETags(
                    tags
                )

                it.profile?.let { profile ->
                    val publicKeys = mutableSetOf<HexKey>()
                    publicKeys.addAll(
                        mentionedPublicKeys.toSet()
                    )

                    publicKeys.add(profile.publicKey)

                    val ptags = publicKeys.map { publicKey ->
                        PTag(
                            publicKey,
                            // TODO: Add relayHints...
                        )
                    }

                    notify(ptags)
                }
            }

            if (inReplyToNostrEvent == null || inReplyToNostrEvent.profile == null) {
                val pTags = mentionedPublicKeys.toSet().map {
                    PTag(
                        pubKey = it
                    )
                }

                notify(pTags)
            }

            quotedNostrEvent?.let {
                it.profile?.let { profile ->
                    val ptags = listOf(
                        PTag(
                            profile.publicKey,
                            // TODO: Add relayHints...
                        ),
                        // Other profiles tagged in the event...
                    )

                    add(
                        QEventTag.assemble(
                            eventId = quotedNostrEvent.nostrEvent.id,
                            relay = null, // TODO: Add relayHints...
                            author = profile.publicKey
                        )
                    )
                    notify(ptags)

                    // TODO: ZapForwarding support...
                }
            }

            hashtags(findHashtags(text))
            references(findURLs(text))
            quotes(findNostrUris(text))
        }


        val unsignedNostrEvent = saveUnsignedNostrEvent(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = textNote.kind,
                createdAt = Instant.fromEpochSeconds(textNote.createdAt),
                tags = textNote.tags,
                content = textNote.content
            )
        )

        if (unsignedNostrEvent == null) {
           onError.invoke()
        } else {
            if (inReplyToNostrEvent != null) {
                // TODO: Schedule inReplyToNostrEvent broadcast
            }

            if (quotedNostrEvent != null) {
                // TODO: Schedule quotedNostrEvent broadcast
            }

            onSuccess.invoke()
        }
    }

    override suspend fun saveUnsignedNostrEvent(unsignedNostrEvent: UnsignedNostrEvent): UnsignedNostrEvent? = try {
        logger.d("Save unsigned: ${unsignedNostrEvent.kind}")
        // TODO: We can actually check the unsignedNostrEvent.pubKey for support... if it's writeable
        unsignedNostrEvent.copy(
            id = database.unsignedNostrEventDao().upsert(unsignedNostrEvent)
        )
    } catch (e: Throwable) {
        logger.e("Failed to saveUnsignedNostrEvent", e)
        null
    }

    override suspend fun saveUnsignedNostrEvents(unsignedNostrEvents: List<UnsignedNostrEvent>) {
        logger.d("saveUnsignedNostrEvents: $unsignedNostrEvents")

        database.unsignedNostrEventDao().insert(
            unsignedNostrEvents
        )
    }

    override suspend fun wipeDatabase() {
        lifecycleHooks.prepareWipeData()
        database.wipeData()
        lifecycleHooks.wipeData()
    }

    override suspend fun publishNostrEvent(
        unsignedNostrEvent: UnsignedNostrEvent,
        nostrEvent: NostrEvent,
        relayURLs: List<String>,
        activeKeyPair: KeyPair
    ) {
        database.nostrDao().publishNostrEvent(
            unsignedNostrEvent,
            nostrEvent,
            relayURLs,
            activeKeyPair = activeKeyPair
        )
    }

    override suspend fun requeueStaleBroadcastNostrEventRequests(): Int {
        val now = Clock.System.now()
        val requeued = database.broadcastNostrEventRequestDao().requeueStaleBroadcastNostrEventRequests(
            staleBefore = now,
            failedSince = now - STARTUP_FAILED_REQUEUE_WINDOW,
        )
        if (requeued > 0) {
            logger.i("Requeued $requeued stale broadcast request(s) left over from a previous run")
        }
        return requeued
    }

    override suspend fun getFailedBroadcastNostrEventRequests(): List<BroadcastNostrEventRequest> =
        database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByStatus(BroadcastStatus.FAILED)

    override suspend fun getInFlightBroadcastNostrEventRequestIds(): Set<Long> =
        database.broadcastNostrEventRequestDao()
            .getBroadcastNostrEventRequestIdsByStatuses(
                listOf(BroadcastStatus.PENDING, BroadcastStatus.PROCESSING),
            )
            .toSet()

    override suspend fun requeueFailedBroadcastNostrEventRequests(ids: List<Long>): Int =
        requeueFailedBroadcastNostrEventRequestsReturningIds(ids).size

    override suspend fun requeueFailedBroadcastNostrEventRequestsReturningIds(ids: List<Long>): List<Long> =
        broadcastStatusMutex.withLock {
            if (ids.isEmpty()) return@withLock emptyList()
            val now = Clock.System.now()
            val actuallyRequeued = mutableListOf<Long>()
            ids.distinct().chunked(500).forEach { chunk ->
                val stillFailed = database.broadcastNostrEventRequestDao()
                    .getFailedBroadcastNostrEventRequestIdsIn(chunk)
                if (stillFailed.isNotEmpty()) {
                    database.broadcastNostrEventRequestDao().requeueFailedBroadcastNostrEventRequestsByIds(
                        ids = stillFailed,
                        updatedAt = now,
                    )
                    actuallyRequeued.addAll(stillFailed)
                }
            }
            if (actuallyRequeued.isNotEmpty()) {
                logger.i("Requeued ${actuallyRequeued.size} failed broadcast request(s) for in-session retry")
            }
            actuallyRequeued
        }

    private enum class CommitInstallState {
        NON_COMMIT,
        INSTALLED,
        SUPERSEDED,
    }

    override suspend fun isDeliveryReceiptBroadcastEnabled(nostrEventId: HexKey): Boolean {
        val sender = database.marmotInnerEventDao().getPublicKeyByGroupEventIdAndKind(
            groupEventId = nostrEventId,
            kind = DeliveryReceipt.KIND,
        ) ?: return true
        return DeliveryReceiptSettingsStore(database).isEnabled(sender)
    }

    override suspend fun registerDeliveryReceiptPublish(nostrEventId: HexKey, job: Job): Boolean {
        val sender = database.marmotInnerEventDao().getPublicKeyByGroupEventIdAndKind(
            groupEventId = nostrEventId,
            kind = DeliveryReceipt.KIND,
        ) ?: return true
        return database.deliveryReceiptDispatchRegistry.register(nostrEventId, sender, job) {
            DeliveryReceiptSettingsStore(database).isEnabled(sender)
        }
    }

    override suspend fun unregisterDeliveryReceiptPublish(nostrEventId: HexKey, job: Job) {
        database.deliveryReceiptDispatchRegistry.unregister(nostrEventId, job)
    }

    private suspend fun previewSenderForBroadcastEvent(nostrEventId: HexKey): HexKey? {
        database.marmotInnerEventDao().getByMarmotGroupEventId(nostrEventId)
            .firstOrNull { LinkPreviewSettingsStore.hasPreviewTag(it.tags) }
            ?.let { return it.publicKey }
        database.giftWrapPayloadDao().getByWrapNostrEventId(nostrEventId)
            .firstOrNull { LinkPreviewSettingsStore.hasPreviewTag(it.tags) }
            ?.let { return it.publicKey }
        return null
    }

    private suspend fun isLinkPreviewBroadcastAuthorized(
        sender: HexKey,
        nostrEventId: HexKey,
        requestId: Long,
    ): Boolean {
        val settingsStore = LinkPreviewSettingsStore(database)
        if (settingsStore.isBroadcastEventRevoked(nostrEventId)) {
            return false
        }
        if (!settingsStore.get(sender).generateLinkPreviews) {
            return false
        }
        if (requestId != 0L) {
            val current = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(requestId)
            if (current == null ||
                current.status != BroadcastStatus.PROCESSING ||
                !current.nostrEventId.equals(nostrEventId, ignoreCase = true)
            ) {
                return false
            }
        }
        return true
    }

    override suspend fun markLinkPreviewBroadcastRevoked(nostrEventId: HexKey) {
        LinkPreviewSettingsStore(database).recordRevokedBroadcastEventInTx(nostrEventId)
    }

    /**
     * Whether an event may leave over the Bluetooth mesh (docs/bluetooth-mesh.md, D6): the same
     * link-preview gate a relay publish passes, so a preview sealed before its author opted out does
     * not go by Bluetooth either. Delivery receipts never get handoffs, so their gate has nothing to do.
     */
    suspend fun isMeshSendAuthorized(nostrEventId: HexKey): Boolean {
        if (LinkPreviewSettingsStore(database).isBroadcastEventRevoked(nostrEventId)) return false
        val sender = previewSenderForBroadcastEvent(nostrEventId) ?: return true
        return isLinkPreviewBroadcastAuthorized(sender, nostrEventId, requestId = 0L)
    }

    /**
     * Runs [send], the handing of [nostrEventId] to the mesh, under the guard a relay socket send
     * takes, and says whether it ran. A check before the send is not enough: an opt-out could commit
     * between the two. Here the opt-out waits for a send under way and no send starts once it has
     * begun. [send] runs in a child, which is what the opt-out cancels, never the caller's loop.
     */
    suspend fun guardMeshSend(nostrEventId: HexKey, send: suspend () -> Unit): Boolean {
        if (LinkPreviewSettingsStore(database).isBroadcastEventRevoked(nostrEventId)) return false
        val sender = previewSenderForBroadcastEvent(nostrEventId)
        if (sender == null) {
            send()
            return true
        }
        return try {
            coroutineScope {
                async {
                    database.linkPreviewDispatchRegistry.guardSocketSend(
                        eventId = nostrEventId,
                        sender = sender,
                        job = currentCoroutineContext().job,
                        isEnabled = { isLinkPreviewBroadcastAuthorized(sender, nostrEventId, requestId = 0L) },
                        send = send,
                    )
                }.await()
            }
            true
        } catch (_: LinkPreviewRevokedException) {
            false
        } catch (c: CancellationException) {
            currentCoroutineContext().ensureActive() // the caller's own cancellation goes on up
            false
        }
    }

    /**
     * Saves an event carried over the mesh from [peerId] through the live path, as a relay's would be
     * (D7). Level 1, so it starts no follow-up relay syncs. True when the event is now held here, or
     * was held and deleted, which is what lets the caller answer with a stored-ack (D6).
     */
    suspend fun saveMeshNostrEvent(
        nostrEvent: NostrEvent,
        peerId: mobi.giza.compose.mesh.wire.MeshId,
        activeKeyPair: KeyPair,
    ): Boolean {
        saveNostrEvent(
            nostrEvent = nostrEvent,
            relayURL = mobi.giza.compose.mesh.carrier.MeshSource.relayUrlFor(peerId),
            synchronizationRelayURLs = emptyList(),
            level = 1,
            activeKeyPair = activeKeyPair,
        )
        return database.nostrEventDao().getNostrEventById(nostrEvent.id) != null ||
            database.disappearingDao().isTombstoned(nostrEvent.id)
    }

    override suspend fun registerLinkPreviewPublish(nostrEventId: HexKey, job: Job, requestId: Long): Boolean {
        if (LinkPreviewSettingsStore(database).isBroadcastEventRevoked(nostrEventId)) return false
        val sender = previewSenderForBroadcastEvent(nostrEventId) ?: return true
        return database.linkPreviewDispatchRegistry.register(nostrEventId, sender, job) {
            isLinkPreviewBroadcastAuthorized(sender, nostrEventId, requestId)
        }
    }

    override suspend fun unregisterLinkPreviewPublish(nostrEventId: HexKey, job: Job) {
        database.linkPreviewDispatchRegistry.unregister(nostrEventId, job)
    }

    override suspend fun guardLinkPreviewSocketSend(nostrEventId: HexKey, requestId: Long, send: suspend () -> Unit) {
        if (LinkPreviewSettingsStore(database).isBroadcastEventRevoked(nostrEventId)) {
            throw LinkPreviewRevokedException(nostrEventId)
        }
        val sender = previewSenderForBroadcastEvent(nostrEventId)
        if (sender == null) {
            send()
            return
        }
        database.linkPreviewDispatchRegistry.guardSocketSend(
            eventId = nostrEventId,
            sender = sender,
            job = currentCoroutineContext().job,
            isEnabled = { isLinkPreviewBroadcastAuthorized(sender, nostrEventId, requestId) },
            send = send,
        )
    }

    override suspend fun broadcastProcessed(
        broadcastNostrEventRequest: BroadcastNostrEventRequest,
        status: String,
        reason: String?,
    ) = broadcastProcessedInternal(
        broadcastNostrEventRequest = broadcastNostrEventRequest,
        status = status,
        reason = reason,
        allowRecoveryFromRejected = false,
    )

    internal suspend fun broadcastProcessedInternal(
        broadcastNostrEventRequest: BroadcastNostrEventRequest,
        status: String,
        reason: String?,
        allowRecoveryFromRejected: Boolean,
        beforePersist: suspend () -> Unit = {},
    ) {
        var postUnlockReplayChatRoomId: String? = null
        broadcastStatusMutex.withLock {
            val current = if (broadcastNostrEventRequest.id != 0L) {
                database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(broadcastNostrEventRequest.id)
            } else {
                null
            }
            // A persisted request row that is no longer present was intentionally deleted (for instance
            // by delivery-receipt opt-out revocation or FK cascade). Never resurrect it on late status signals.
            if (broadcastNostrEventRequest.id != 0L && current == null) {
                return@withLock
            }
            // Never regress an already-published row (e.g. a 30s publish timeout racing a live echo)
            // and never duplicate receipts / Welcome delivery on a second PUBLISHED signal.
            if (current?.status == BroadcastStatus.PUBLISHED) {
                postUnlockReplayChatRoomId = database.marmotCommitResultDao()
                    .getMarmotCommitRequestById(current.nostrEventId)
                    ?.chatRoomId
                return@withLock
            }
            // Terminal rejections remain terminal for retries and late timeouts; only a verified exact
            // relay echo (allowRecoveryFromRejected == true, status == PUBLISHED) may recover them (M9).
            if (current?.status == BroadcastStatus.REJECTED && !(allowRecoveryFromRejected && status == BroadcastStatus.PUBLISHED)) {
                return@withLock
            }
            // Cancellation cleanup only reverts an existing in-flight PROCESSING claim back to
            // PENDING. A row deleted by opt-out must stay deleted, and a terminal row must not move.
            if (
                status == BroadcastStatus.PENDING &&
                (current == null || current.status != BroadcastStatus.PROCESSING)
            ) {
                return@withLock
            }

            val target = (current ?: broadcastNostrEventRequest).copy(
                status = status,
                updatedAt = Clock.System.now(),
            )
            beforePersist()

            if (status == BroadcastStatus.REJECTED) {
                // Run rejection follow-through before persisting terminal REJECTED so a crash or throw
                // leaves the row non-terminal and safely resumable instead of stranded.
                discardCommitRejectedEverywhere(
                    nostrEventId = target.nostrEventId,
                    reason = reason,
                    excludingRequestId = target.id,
                )
                val persisted = persistBroadcastStatusLocked(target)
                if (persisted && target.id != 0L) _terminalBroadcastRequestIds.tryEmit(target.id)
                return@withLock
            }

            if (status == BroadcastStatus.PUBLISHED) {
                // Step 1: For MLS commits, verify/install the commit BEFORE recording any receipt or
                // marking PUBLISHED so a superseded replacement commit (P1 #7) can never be falsely
                // marked PUBLISHED or deliver its Welcome.
                val (installState, commitResult) = ensureMarmotCommitInstalledLocked(target.nostrEventId)
                if (installState == CommitInstallState.SUPERSEDED) {
                    if (target.id != 0L) {
                        val persisted = persistBroadcastStatusLocked(
                            target.copy(status = BroadcastStatus.REJECTED, updatedAt = Clock.System.now())
                        )
                        if (persisted) _terminalBroadcastRequestIds.tryEmit(target.id)
                    }
                    return@withLock
                }

                // For non-commit persisted rows (including delivery receipts), check row survival and
                // record the accepted receipt atomically in one write transaction so a concurrent opt-out
                // delete can neither resurrect the row nor write an orphaned BroadcastNostrEventReceipt.
                if (commitResult == null && target.id != 0L) {
                    val persisted = database.withWriteTransaction {
                        val updated = database.broadcastNostrEventRequestDao().updateStatusById(
                            id = target.id,
                            status = target.status,
                            updatedAt = target.updatedAt,
                        )
                        if (updated == 0) {
                            false
                        } else {
                            recordAcceptedReceiptAndChatRelationLocked(target)
                            true
                        }
                    }
                    if (persisted) _terminalBroadcastRequestIds.tryEmit(target.id)
                    return@withLock
                }

                // Step 2: Complete idempotent receipt and relation writes BEFORE Welcome follow-through
                // and BEFORE marking the broadcast row PUBLISHED.
                recordAcceptedReceiptAndChatRelationLocked(target)

                // Step 3: Deliver Welcome (if applicable) and ONLY afterward scrub retained rejected
                // obligation snapshots so crashes mid-follow-through remain fully resumable (M9/M10).
                if (commitResult != null) {
                    completeMarmotCommitFollowThroughLocked(commitResult)
                    if (installState == CommitInstallState.INSTALLED) {
                        postUnlockReplayChatRoomId = commitResult.chatRoomId
                    }
                }

                // Step 4: Persist terminal PUBLISHED only after commit/receipt/Welcome follow-through
                // succeed. Best-effort out-of-order replay runs after releasing broadcastStatusMutex,
                // and unresolved items also drain via duplicate PUBLISHED signals, relay echoes, and reopenInbox.
                val persisted = persistBroadcastStatusLocked(target)
                if (persisted && target.id != 0L) _terminalBroadcastRequestIds.tryEmit(target.id)
                return@withLock
            }

            persistBroadcastStatusLocked(target)
        }
        postUnlockReplayChatRoomId?.let { autoReplayUnresolvedAfterCommitInstalled(it) }
    }

    private suspend fun persistBroadcastStatusLocked(target: BroadcastNostrEventRequest): Boolean {
        return if (target.id != 0L) {
            database.broadcastNostrEventRequestDao().updateStatusById(
                id = target.id,
                status = target.status,
                updatedAt = target.updatedAt,
            ) > 0
        } else {
            database.broadcastNostrEventRequestDao().upsert(target)
            true
        }
    }

    private suspend fun recordAcceptedReceiptAndChatRelationLocked(target: BroadcastNostrEventRequest) {
        val existingReceipt = database.broadcastNostrEventReceiptDao()
            .getAcceptedReceiptByEventAndRelay(
                nostrEventId = target.nostrEventId,
                relayURL = target.relayURL,
            )
        val broadcastNostrEventReceiptId = existingReceipt?.id
            ?: database.broadcastNostrEventReceiptDao().upsert(
                mobi.giza.compose.database.model.BroadcastNostrEventReceipt(
                    nostrEventId = target.nostrEventId,
                    unsignedNostrEventId = target.unsignedNostrEventId,
                    isAccepted = true,
                    relayURL = target.relayURL,
                )
            )

        database.chatMessageBroadcastNostrEventRequestRelationDao()
            .getChatMessageBroadcastNostrEventRequestRelationByBroadcastRequest(
                broadcastNostrEventRequestId = target.id
            )
            ?.let { chatMessageBroadcastNostrEventRequestRelation ->
                // This is actually a chatMessage related broadcast event...
                val existingRelation = database.chatMessageBroadcastNostrEventReceiptRelationDao()
                    .getByChatMessageAndReceipt(
                        chatMessageId = chatMessageBroadcastNostrEventRequestRelation.chatMessageId,
                        broadcastNostrEventReceiptId = broadcastNostrEventReceiptId,
                    )
                if (existingRelation == null) {
                    database.chatMessageBroadcastNostrEventReceiptRelationDao().upsert(
                        mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation(
                            chatMessageId = chatMessageBroadcastNostrEventRequestRelation.chatMessageId,
                            broadcastNostrEventReceiptId = broadcastNostrEventReceiptId,
                        )
                    )
                }
            }
    }

    /**
     * Ensures any MLS commit associated with [nostrEventId] is genuinely installed before any
     * receipt, Welcome, or `PUBLISHED` status is recorded.
     *
     * Must be called while holding [broadcastStatusMutex].
     */
    private suspend fun ensureMarmotCommitInstalledLocked(
        nostrEventId: HexKey,
    ): Pair<CommitInstallState, MarmotCommitResult?> {
        val marmotCommitResult = database.marmotCommitResultDao().getMarmotCommitRequestById(
            nostrEventId = nostrEventId
        ) ?: return CommitInstallState.NON_COMMIT to null
        logger.d("marmotCommitResult: $marmotCommitResult")

        // 1. Only `confirmedAt` (stamped atomically in the same transaction as MLS state
        //    installation) unconditionally short-circuits installation. If a recovery snapshot
        //    is still attached (crash before side-effects/Welcome), always replay idempotent
        //    confirmed side effects before caller scrubs the snapshot (M9/M10).
        if (marmotCommitResult.confirmedAt != null) {
            if (marmotCommitResult.rejectedObligationBytes != null) {
                database.marmotEngine.replayConfirmedSideEffects(
                    obligationBytes = marmotCommitResult.rejectedObligationBytes,
                    commitEventId = marmotCommitResult.id,
                )
            }
            return CommitInstallState.INSTALLED to marmotCommitResult
        }

        // 2. Permanent supersession (`deletedAt != null`) MUST be checked BEFORE any legacy
        //    receipt fallback so a schema-58 crash that left an accepted receipt without
        //    installation can never resurrect an already-superseded commit on a later echo.
        if (marmotCommitResult.deletedAt != null) {
            markCommitSupersededLocked(marmotCommitResult, announceIfNewlySuperseded = false)
            return CommitInstallState.SUPERSEDED to marmotCommitResult
        }

        // 3. Always check and resolve a still-pending gate obligation BEFORE consulting
        //    retained-snapshot recovery or legacy receipt evidence.
        val obligationId = marmotCommitResult.obligationId
        if (obligationId != null) {
            val pendingBytes = database.marmotEngine.pendingObligationBytes(
                obligationId = obligationId,
                commitEventId = marmotCommitResult.id,
            )
            if (pendingBytes != null) {
                if (marmotCommitResult.rejectedObligationBytes == null) {
                    database.withMonotonicStateAdvance {
                        database.marmotCommitResultDao().upsert(
                            marmotCommitResult.copy(
                                rejectedObligationBytes = pendingBytes,
                                updatedAt = Clock.System.now(),
                            )
                        )
                    }
                }
                val outcome = database.marmotEngine.confirmPublished(
                    obligationId = obligationId,
                    commitEventId = marmotCommitResult.id,
                )
                if (outcome == mobi.giza.compose.managers.MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE) {
                    val refreshed = database.marmotCommitResultDao().getMarmotCommitRequestById(nostrEventId)
                        ?: marmotCommitResult
                    markCommitSupersededLocked(refreshed, announceIfNewlySuperseded = true)
                    return CommitInstallState.SUPERSEDED to refreshed
                }
                val refreshed = database.marmotCommitResultDao().getMarmotCommitRequestById(nostrEventId)
                    ?: marmotCommitResult
                return CommitInstallState.INSTALLED to refreshed
            }

            // 4. Retained-snapshot recovery (`rejectedObligationBytes != null` with
            //    `confirmedAt == null`) MUST run BEFORE receipt-only legacy evidence so a
            //    superseded or rejected commit with a stale legacy receipt still checks live
            //    GroupContext instead of bypassing installation.
            if (marmotCommitResult.rejectedObligationBytes != null) {
                val outcome = database.marmotEngine.recoverRejectedCommit(
                    obligationBytes = marmotCommitResult.rejectedObligationBytes,
                    commitEventId = marmotCommitResult.id,
                )
                if (outcome == mobi.giza.compose.managers.MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE) {
                    val refreshed = database.marmotCommitResultDao().getMarmotCommitRequestById(nostrEventId)
                        ?: marmotCommitResult
                    markCommitSupersededLocked(refreshed, announceIfNewlySuperseded = true)
                    return CommitInstallState.SUPERSEDED to refreshed
                }
                val refreshed = database.marmotCommitResultDao().getMarmotCommitRequestById(nostrEventId)
                    ?: marmotCommitResult
                return CommitInstallState.INSTALLED to refreshed
            }
        }

        // 5. Legacy completed follow-through (`viewedAt != null`) proves prior installation +
        //    Welcome delivery. For obligation-bearing rows lacking `confirmedAt`, `viewedAt`, a
        //    pending gate obligation, and a retained recovery snapshot, fail closed (do NOT trust
        //    a bare accepted receipt alone, because schema 58 persisted receipts before
        //    confirmPublished and a subsequent rejection could clear the obligation at priorState).
        if (marmotCommitResult.viewedAt != null) {
            return CommitInstallState.INSTALLED to marmotCommitResult
        }

        // 6. No confirmation marker, no completed Welcome marker, no pending obligation, and no
        //    recovery snapshot: fail closed as superseded for obligation-bearing commits.
        if (obligationId != null) {
            markCommitSupersededLocked(marmotCommitResult, announceIfNewlySuperseded = true)
            return CommitInstallState.SUPERSEDED to marmotCommitResult
        }
        return CommitInstallState.INSTALLED to marmotCommitResult
    }

    /**
     * Permanently marks a commit as superseded (its pending state could not be installed because
     * the live group moved onto another branch/epoch), scrubs its retained snapshot, marks all
     * non-`PUBLISHED` broadcast rows `REJECTED`, and announces the failure in the room once.
     */
    private suspend fun markCommitSupersededLocked(
        marmotCommitResult: MarmotCommitResult,
        announceIfNewlySuperseded: Boolean,
    ) {
        val now = Clock.System.now()
        val hadSnapshot = marmotCommitResult.rejectedObligationBytes != null
        if (hadSnapshot) {
            database.withMonotonicStateAdvance {
                database.marmotCommitResultDao().markSuperseded(
                    nostrEventId = marmotCommitResult.id,
                    supersededAt = now,
                )
            }
            database.scrubFreedPages()
        } else if (marmotCommitResult.deletedAt == null) {
            database.marmotCommitResultDao().markSuperseded(
                nostrEventId = marmotCommitResult.id,
                supersededAt = now,
            )
        }

        val requests = database.broadcastNostrEventRequestDao()
            .getBroadcastNostrEventRequestsByNostrEventId(marmotCommitResult.id)
        for (req in requests) {
            if (req.status != BroadcastStatus.PUBLISHED && req.status != BroadcastStatus.REJECTED) {
                database.broadcastNostrEventRequestDao().upsert(
                    req.copy(status = BroadcastStatus.REJECTED, updatedAt = now)
                )
                if (req.id != 0L) _terminalBroadcastRequestIds.tryEmit(req.id)
            }
        }

        if (!announceIfNewlySuperseded) return
        val reason = "superseded by another commit at the same epoch"
        if (marmotCommitResult.peerKeyPackageEventId != MarmotCommitResult.NO_INVITEE) {
            database.marmotOutboundDao().announceInviteFailed(
                chatRoomId = marmotCommitResult.chatRoomId,
                userPublicKey = marmotCommitResult.userPublicKey,
                peerPublicKey = database.marmotKeyPackageDao()
                    .getMarmotKeyPackageById(marmotCommitResult.peerKeyPackageEventId)
                    ?.publicKey,
                reason = reason,
            )
        } else {
            database.marmotOutboundDao().announceChangeRejected(
                chatRoomId = marmotCommitResult.chatRoomId,
                userPublicKey = marmotCommitResult.userPublicKey,
                reason = reason,
            )
        }
    }

    /**
     * Completes Welcome follow-through (leaving `viewedAt` unset and throwing on transient Welcome
     * delivery failure so retries or another relay's OK can finish delivery, M10) and only AFTER
     * all follow-through succeeds scrubs any retained rejected-obligation snapshots for the room.
     *
     * Must be called while holding [broadcastStatusMutex].
     */
    private suspend fun completeMarmotCommitFollowThroughLocked(marmotCommitResult: MarmotCommitResult) {
        val nostrEventId = marmotCommitResult.id

        // Deliver Welcome if this commit invited a peer into an established room and follow-through
        // has not already completed durably.
        if (
            marmotCommitResult.peerKeyPackageEventId != MarmotCommitResult.NO_INVITEE &&
            marmotCommitResult.viewedAt == null &&
            marmotCommitResult.isOneMemberInitialGroupCreation.not()
        ) {
            logger.d("Deliver Welcome")
            database.chatRoomDao().findChatRoomById(marmotCommitResult.chatRoomId)?.let { localChatRoom ->
                // TODO: Update status of participant Invitation.PENDING -> Invitation.SENT
                logger.d("localChatRoom: id=${localChatRoom.chatRoom.id.take(8)}…")
                val welcomeBytes = marmotCommitResult.welcomeBytes
                if (welcomeBytes == null) {
                    // The commit was acknowledged and there is nothing to let
                    // the invitee in with, so this invite is over. Nobody is
                    // waiting on the answer by now -- the screen that asked
                    // closed when the commit was made -- which is why it goes
                    // in the room rather than to a caller.
                    database.marmotOutboundDao().announceInviteFailed(
                        chatRoomId = marmotCommitResult.chatRoomId,
                        userPublicKey = marmotCommitResult.userPublicKey,
                        peerPublicKey = database.marmotKeyPackageDao()
                            .getMarmotKeyPackageById(marmotCommitResult.peerKeyPackageEventId)
                            ?.publicKey,
                        reason = "the commit carried no invitation",
                    )
                    database.marmotCommitResultDao().markPublishFollowThroughCompleted(
                        nostrEventId = nostrEventId,
                        completedAt = Clock.System.now(),
                    )
                    return@let
                }

                logger.d("welcomeBytes: ${welcomeBytes.size}B")
                when (
                    database.marmotOutboundDao().deliveryWelcome(
                        chatRoomId = marmotCommitResult.chatRoomId,
                        userPublicKey = marmotCommitResult.userPublicKey,
                        welcomeBytes = welcomeBytes,
                        peerKeyPackageEventId = marmotCommitResult.peerKeyPackageEventId,
                        createdAt = marmotCommitResult.createdAt,
                        relays = Relays.DefaultDMRelayList.map { it.url } // TODO: Get localChatRoom relays...
                    )
                ) {
                    MarmotOutboundDao.WelcomeDeliveryOutcome.QUEUED -> {
                        // This is the deferred delivery site, and the only one where
                        // the Welcome goes out later than the invite that made it --
                        // so it is the only one that owes the room a second line.
                        database.marmotOutboundDao().announceInviteSent(
                            chatRoomId = marmotCommitResult.chatRoomId,
                            userPublicKey = marmotCommitResult.userPublicKey,
                            peerKeyPackageEventId = marmotCommitResult.peerKeyPackageEventId,
                        )
                        database.marmotCommitResultDao().markPublishFollowThroughCompleted(
                            nostrEventId = nostrEventId,
                            completedAt = Clock.System.now(),
                        )
                    }

                    MarmotOutboundDao.WelcomeDeliveryOutcome.ALREADY_QUEUED -> {
                        database.marmotCommitResultDao().markPublishFollowThroughCompleted(
                            nostrEventId = nostrEventId,
                            completedAt = Clock.System.now(),
                        )
                    }

                    MarmotOutboundDao.WelcomeDeliveryOutcome.FAILED -> {
                        // Do NOT stamp viewedAt, scrub snapshots, or mark the broadcast row
                        // PUBLISHED so another relay's OK or a retry/echo can re-attempt Welcome
                        // delivery (M10).
                        throw IllegalStateException("Welcome delivery failed for commit $nostrEventId")
                    }
                }
            }
        }

        // Only scrub retained rejected-obligation snapshots AFTER commit installation AND Welcome
        // follow-through have succeeded, and only bump the monotonic rollback epoch when at least
        // one snapshot actually exists to scrub.
        if (marmotCommitResult.rejectedObligationBytes != null) {
            val cleared = database.withMonotonicStateAdvance {
                database.marmotCommitResultDao().clearRejectedObligationBytes(
                    nostrEventId = nostrEventId,
                    updatedAt = Clock.System.now(),
                )
            }
            if (cleared > 0) database.scrubFreedPages()
        }
    }

    /**
     * Publish before apply, the other half: a commit every relay in its scope has
     * refused is discarded, and the room is free to make another.
     *
     * One relay's refusal decides nothing -- another may still accept, and a
     * timeout on another is retried on the next launch with the same bytes -- so
     * the obligation goes only when every request row for the event is
     * "rejected". Then the gate drops the pending state, the live group having
     * never advanced, and `canPrepareLocalCommit` is true again; the invite or
     * the removal that was asked for is simply not done, and the room says so in
     * the relay's words, because the screen that asked closed when the commit
     * was made and the line is the only account the user gets. See
     * docs/marmot-v2.md, Phase 6.
     *
     * Before dropping the active obligation, we retain an encrypted snapshot on
     * [MarmotCommitResult.rejectedObligationBytes] so that if a relay later echoes
     * the exact signed commit (lying relay / out-of-scope propagation), the committer
     * can still recover its pending MLS state instead of suffering a permanent epoch
     * desync (M9).
     */
    private suspend fun discardCommitRejectedEverywhere(
        nostrEventId: HexKey,
        reason: String?,
        excludingRequestId: Long? = null,
    ) {
        val marmotCommitResult = database.marmotCommitResultDao().getMarmotCommitRequestById(nostrEventId) ?: return
        val obligationId = marmotCommitResult.obligationId ?: return
        val requests = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(nostrEventId)
        if (requests.any { it.id != excludingRequestId && it.status != BroadcastStatus.REJECTED }) return

        val snapshotBytes = database.marmotEngine.pendingObligationBytes(
            obligationId = obligationId,
            commitEventId = marmotCommitResult.id,
        ) ?: return
        database.withMonotonicStateAdvance {
            database.marmotCommitResultDao().upsert(
                marmotCommitResult.copy(
                    rejectedObligationBytes = snapshotBytes,
                    updatedAt = Clock.System.now(),
                )
            )
        }
        if (!database.marmotEngine.discardRejected(obligationId, commitEventId = marmotCommitResult.id)) return
        logger.w("Commit $nostrEventId rejected by every relay in scope; its obligation is discarded (retained for exact-echo recovery): $reason")

        database.governanceProposalDao()
            .getForRoom(marmotCommitResult.chatRoomId)
            .filter { it.commitEventId == marmotCommitResult.id }
            .forEach { proposal ->
                runCatching {
                    FrostSigningManager.broadcastCompletedSignaturesIfMissing(
                        database = database,
                        sessionId = proposal.frostSigningSessionId,
                    )
                }.onFailure {
                    if (it is CancellationException) throw it
                    logger.w("Couldn't backfill signature after rejected governance commit ${marmotCommitResult.id.take(8)}…: ${it.message}")
                }
            }

        if (marmotCommitResult.peerKeyPackageEventId != MarmotCommitResult.NO_INVITEE) {
            database.marmotOutboundDao().announceInviteFailed(
                chatRoomId = marmotCommitResult.chatRoomId,
                userPublicKey = marmotCommitResult.userPublicKey,
                peerPublicKey = database.marmotKeyPackageDao()
                    .getMarmotKeyPackageById(marmotCommitResult.peerKeyPackageEventId)
                    ?.publicKey,
                reason = reason?.let { "the relays refused it ($it)" } ?: "the relays refused it",
            )
        } else {
            database.marmotOutboundDao().announceChangeRejected(
                chatRoomId = marmotCommitResult.chatRoomId,
                userPublicKey = marmotCommitResult.userPublicKey,
                reason = reason,
            )
        }
    }

    override suspend fun synchronizeNostrEventRequestProcessed(synchronizeNostrEventRequest: mobi.giza.compose.database.model.SynchronizeNostrEventRequest) {
        database.synchronizeNostrEventRequestDao().upsert(
            synchronizeNostrEventRequest.copy(
                status = "sent",
                updatedAt = Clock.System.now()
            )
        )
    }

    private fun hasUnresolvedInMemoryDeferredForRequestLocked(
        requestId: String,
        excludingEventId: HexKey? = null,
    ): Boolean {
        val hasLiveEvent = inMemoryDeferredDeviceGroupEvents.values.any {
            requestId in it.sourceRequestIds && (excludingEventId == null || it.nostrEvent.id != excludingEventId)
        }
        return hasLiveEvent || (excludingEventId == null && requestId in unpersistedDeferredRequestIds)
    }

    private fun schedulePendingResetRetryLocked(
        requestId: String,
        minAttempt: Int = maxOf(1, parseDeviceGroupRetryAttempt(requestId)),
    ) {
        val existingAttempt = unpersistedResetRequests[requestId] ?: 1
        unpersistedResetRequests[requestId] = maxOf(minAttempt, existingAttempt)
        ensureDeferredRetryFlusherLocked()
    }

    private fun scheduleFailedMarkRetryLocked(
        requestId: String,
        minAttempt: Int = maxOf(1, parseDeviceGroupRetryAttempt(requestId)),
    ) {
        val existingAttempt = unpersistedFailedRequests[requestId] ?: 1
        unpersistedFailedRequests[requestId] = maxOf(minAttempt, existingAttempt)
        ensureDeferredRetryFlusherLocked()
    }

    private suspend fun hasActivePendingDeviceGroupLink(ownerPublicKey: HexKey?): Boolean {
        val owner = ownerPublicKey?.takeIf { it.isNotBlank() } ?: return true
        return try {
            val pending = DeviceGroupStores(database, owner).trust.load()?.pendingLink
            pending != null && TimeUtils.now() < pending.waitUntil
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (_: Throwable) {
            true
        }
    }

    override suspend fun beginSynchronizeRequestTracking(
        synchronizeNostrEventRequest: mobi.giza.compose.database.model.SynchronizeNostrEventRequest,
    ) {
        deviceGroupRetryMutex.withLock {
            activeSynchronizeRequestIds.add(synchronizeNostrEventRequest.id)
            receivedDurableEventByRequestId.remove(synchronizeNostrEventRequest.id)
            unpersistedResetRequests.remove(synchronizeNostrEventRequest.id)
            unpersistedFailedRequests.remove(synchronizeNostrEventRequest.id)
        }
    }

    override suspend fun resetSentSynchronizeNostrEventRequestToPending(
        synchronizeNostrEventRequest: mobi.giza.compose.database.model.SynchronizeNostrEventRequest,
    ) {
        deviceGroupRetryMutex.withLock {
            activeSynchronizeRequestIds.remove(synchronizeNostrEventRequest.id)
            receivedDurableEventByRequestId.remove(synchronizeNostrEventRequest.id)
        }
        try {
            beforeDeferredSyncResetHookForTest?.invoke()
            database.synchronizeNostrEventRequestDao().resetSentToPending(
                id = synchronizeNostrEventRequest.id,
                updatedAt = Clock.System.now(),
            )
            deviceGroupRetryMutex.withLock {
                unpersistedResetRequests.remove(synchronizeNostrEventRequest.id)
                unpersistedFailedRequests.remove(synchronizeNostrEventRequest.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w(
                "Failed to reset interrupted sync request ${synchronizeNostrEventRequest.id.take(16)}… to pending; scheduling in-memory recovery: ${t.message}",
                t,
            )
            deviceGroupRetryMutex.withLock {
                unpersistedFailedRequests.remove(synchronizeNostrEventRequest.id)
                schedulePendingResetRetryLocked(synchronizeNostrEventRequest.id)
            }
        }
    }

    override suspend fun synchronizeNostrEventRequestFailed(
        synchronizeNostrEventRequest: mobi.giza.compose.database.model.SynchronizeNostrEventRequest,
    ) {
        try {
            beforeSyncCompletionWriteHookForTest?.invoke(synchronizeNostrEventRequest.id)
            database.synchronizeNostrEventRequestDao().markCompleteIfSent(
                id = synchronizeNostrEventRequest.id,
                status = "failed",
                updatedAt = Clock.System.now(),
            )
            deviceGroupRetryMutex.withLock {
                activeSynchronizeRequestIds.remove(synchronizeNostrEventRequest.id)
                receivedDurableEventByRequestId.remove(synchronizeNostrEventRequest.id)
                unpersistedResetRequests.remove(synchronizeNostrEventRequest.id)
                unpersistedFailedRequests.remove(synchronizeNostrEventRequest.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w(
                "Failed to mark sync request ${synchronizeNostrEventRequest.id.take(16)}… as failed; scheduling in-memory recovery: ${t.message}",
                t,
            )
            deviceGroupRetryMutex.withLock {
                unpersistedResetRequests.remove(synchronizeNostrEventRequest.id)
                scheduleFailedMarkRetryLocked(synchronizeNostrEventRequest.id)
            }
        }
    }

    override suspend fun synchronizeNostrEventRequestCompleted(synchronizeNostrEventRequest: mobi.giza.compose.database.model.SynchronizeNostrEventRequest) {
        var wasUnpersisted = false
        var hadDurableEvent = false
        var durableEventId: HexKey? = null
        deviceGroupRetryMutex.withLock {
            activeSynchronizeRequestIds.remove(synchronizeNostrEventRequest.id)
            hadDurableEvent = receivedDurableEventByRequestId.containsKey(synchronizeNostrEventRequest.id)
            durableEventId = receivedDurableEventByRequestId.remove(synchronizeNostrEventRequest.id)
            wasUnpersisted = hasUnresolvedInMemoryDeferredForRequestLocked(synchronizeNostrEventRequest.id)
        }
        if (wasUnpersisted) {
            try {
                beforeDeferredSyncResetHookForTest?.invoke()
                database.synchronizeNostrEventRequestDao().resetSentToPending(
                    id = synchronizeNostrEventRequest.id,
                    updatedAt = Clock.System.now(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w(
                    "Failed to reset unpersisted deferred sync request ${synchronizeNostrEventRequest.id.take(16)}… to pending; scheduling in-memory recovery: ${t.message}",
                    t,
                )
                deviceGroupRetryMutex.withLock {
                    schedulePendingResetRetryLocked(synchronizeNostrEventRequest.id)
                }
            }
            return
        }
        try {
            if (hadDurableEvent) {
                beforeSyncCompletionWriteHookForTest?.invoke(synchronizeNostrEventRequest.id)
                database.synchronizeNostrEventRequestDao().markProcessedIfUnsettled(
                    id = synchronizeNostrEventRequest.id,
                    updatedAt = Clock.System.now(),
                    nostrEventId = durableEventId,
                )
                return
            }
            if (synchronizeNostrEventRequest.id.startsWith(DEVICE_GROUP_RETRY_ID_PREFIX)) {
                var scheduleResetForDualFailureAttempt: Int? = null
                deviceGroupRetryMutex.withLock {
                    val dao = database.synchronizeNostrEventRequestDao()
                    val current = dao.getById(synchronizeNostrEventRequest.id)
                    if (current?.status != "sent") return
                    val eventId = parseDeviceGroupRetryEventId(synchronizeNostrEventRequest.id)
                        ?: synchronizeNostrEventRequest.synchronizationFilters.firstOrNull()?.ids?.firstOrNull()
                    val existingActive = if (eventId != null) {
                        dao.countActiveDeviceGroupRetries(
                            idPattern = "$DEVICE_GROUP_RETRY_ID_PREFIX%:$eventId:%",
                            relayURL = synchronizeNostrEventRequest.relayURL,
                            excludeId = synchronizeNostrEventRequest.id,
                        )
                    } else {
                        0
                    }
                    if (existingActive == 0 &&
                        eventId != null &&
                        hasActivePendingDeviceGroupLink(synchronizeNostrEventRequest.ownerPublicKey)
                    ) {
                        val now = Clock.System.now()
                        val nextAttempt = parseDeviceGroupRetryAttempt(synchronizeNostrEventRequest.id) + 1
                        val retryId = "$DEVICE_GROUP_RETRY_ID_PREFIX$nextAttempt:$eventId:${RandomInstance.bytes(6).toHexKey()}"
                        val inserted = try {
                            beforeDeferredSyncInsertHookForTest?.invoke()
                            dao.insert(
                                listOf(
                                    mobi.giza.compose.database.model.SynchronizeNostrEventRequest(
                                        id = retryId,
                                        purpose = synchronizeNostrEventRequest.purpose,
                                        status = "pending",
                                        relayURL = synchronizeNostrEventRequest.relayURL,
                                        level = synchronizeNostrEventRequest.level,
                                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(eventId))),
                                        unsignedNostrEventId = synchronizeNostrEventRequest.unsignedNostrEventId,
                                        ownerPublicKey = synchronizeNostrEventRequest.ownerPublicKey,
                                        createdAt = now,
                                        updatedAt = now,
                                    ),
                                ),
                            )
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w(
                                "Failed to advance empty device-group retry ${synchronizeNostrEventRequest.id.take(16)}…: ${t.message}",
                                t,
                            )
                            false
                        }
                        if (inserted) {
                            beforeSyncCompletionWriteHookForTest?.invoke(synchronizeNostrEventRequest.id)
                            dao.markCompleteIfSent(
                                id = synchronizeNostrEventRequest.id,
                                status = mobi.giza.compose.nostr.SignInSync.STATUS_COMPLETE,
                                updatedAt = now,
                            )
                        } else {
                            try {
                                beforeDeferredSyncResetHookForTest?.invoke()
                                dao.resetSentToPending(
                                    id = synchronizeNostrEventRequest.id,
                                    updatedAt = now,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                throw e
                            } catch (t: Throwable) {
                                logger.w(
                                    "Failed to reset unresolved device-group retry ${synchronizeNostrEventRequest.id.take(16)}… to pending; scheduling in-memory recovery: ${t.message}",
                                    t,
                                )
                                scheduleResetForDualFailureAttempt = nextAttempt
                            }
                        }
                        scheduleResetForDualFailureAttempt?.let { attempt ->
                            schedulePendingResetRetryLocked(synchronizeNostrEventRequest.id, attempt)
                        }
                        return
                    }
                }
            }
            beforeSyncCompletionWriteHookForTest?.invoke(synchronizeNostrEventRequest.id)
            database.synchronizeNostrEventRequestDao().markCompleteIfSent(
                id = synchronizeNostrEventRequest.id,
                status = mobi.giza.compose.nostr.SignInSync.STATUS_COMPLETE,
                updatedAt = Clock.System.now(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w(
                "Terminal sync completion write failed for ${synchronizeNostrEventRequest.id.take(16)}…; falling back to pending reset: ${t.message}",
                t,
            )
            resetSentSynchronizeNostrEventRequestToPending(synchronizeNostrEventRequest)
        }
    }

    override suspend fun requeueStaleSentSynchronizeNostrEventRequests(): Int {
        beforeStaleSyncRequeueHookForTest?.invoke()
        return database.synchronizeNostrEventRequestDao().requeueStaleSentSyncRequests(
            updatedAt = Clock.System.now(),
        )
    }

    override suspend fun negentropySynchronizeRequestProcessed(negentropySynchronizeRequest: mobi.giza.compose.database.model.NegentropySynchronizeRequest) {
        database.negentropySynchronizeRequestDao().upsert(
            negentropySynchronizeRequest.copy(
                status = "sent",
                updatedAt = Clock.System.now()
            )
        )
    }

    override suspend fun requeueStaleNegentropySynchronizeRequests(
        purpose: String,
        olderThan: kotlin.time.Instant,
        excluding: Set<String>,
    ): Int = database.negentropySynchronizeRequestDao().requeueStale(
        purpose = purpose,
        cutoff = olderThan,
        now = Clock.System.now(),
        excluding = excluding.toList(),
    )

    override suspend fun negentropySynchronizeRequestSettled(
        negentropySynchronizeRequest: mobi.giza.compose.database.model.NegentropySynchronizeRequest,
        status: String,
    ) {
        database.negentropySynchronizeRequestDao().setStatus(
            id = negentropySynchronizeRequest.id,
            uuid = negentropySynchronizeRequest.uuid,
            status = status,
            updatedAt = Clock.System.now(),
        )
    }

    override suspend fun saveBroadcastReceipt(broadcastNostrEventReceipt: mobi.giza.compose.database.model.BroadcastNostrEventReceipt) {
        database.broadcastNostrEventReceiptDao().upsert(
            broadcastNostrEventReceipt
        )
    }

    /** Runs deferred NIP-46 work outside both the store mutex and Room, then files atomically. */
    internal suspend fun completeDirectMessageIfRemote(
        pending: PendingMarmotDirectMessage?,
        activeKeyPair: KeyPair,
        signer: NostrSigner?,
        groupEventId: HexKey? = null,
    ) = deferredRemoteDirectMessageMutex.withLock {
        if (signer == null) return@withLock
        val work = pending ?: groupEventId?.let { id ->
            database.nostrDao().deferredRemoteDirectMessages().firstOrNull { it.groupEventId == id }
        } ?: return@withLock
        if (!database.nostrDao().isDeferredRemoteDirectMessage(work)) return@withLock
        val delivery = try {
            MarmotDirectMessage.classify(work.wrap, signer, work.senderIdentity)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // No final chat row is written, so signer-aware reindexing can retry this event.
            logger.w("Could not open MLS direct message ${work.wrap.id} with the remote signer: ${e.message}")
            return@withLock
        }
        storeNostrEventMutex.withLock {
            try {
                try {
                    database.nostrDao().persistRemoteDirectMessage(work, activeKeyPair, delivery)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (e: Throwable) {
                    // No final chat row is written, so signer-aware reindexing can retry this event.
                    logger.w("Could not persist MLS direct message ${work.wrap.id} with the remote signer: ${e.message}")
                }
            } finally {
                // Finalize outside best-effort catch (and even on cancellation) so a transient
                // epoch-finalization failure propagates and never allows epoch reuse (H3).
                withContext(NonCancellable) {
                    database.flushPendingStateEpochCommit()
                }
            }
        }
    }

    /**
     * For remote-signer identities (`activeKeyPair.privKey == null`), `NostrDao.storeNostrEvent`
     * records carried confederation messages inside its `@Transaction` without making any NIP-46
     * calls. This drains and advances any heard confederation ceremony or signing rounds AFTER
     * both the Room transaction and [storeNostrEventMutex] have been released.
     */
    private suspend fun drainConfederationIfRemote(
        nostrEvent: NostrEvent,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ) {
        if (activeKeyPair.privKey != null || nostrEvent.kind != GroupEvent.KIND) return
        if (hostKeySeed == null || signer == null) return
        val userPublicKey = activeKeyPair.pubKey.toHex()
        val actor = ConfederationActor(hostKeySeed, signer)
        try {
            ConfederationRitualManager.drainHeard(database, userPublicKey, actor)
            ConfederationSigningManager.drainHeard(database, userPublicKey, actor)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w("Could not drain confederation messages for remote signer: ${e.message}")
        }
    }

    /**
     * Returns true when [existing] is a locally stored outbound event (one with queued broadcast
     * requests) and [incoming] carries the same ID with mismatched signed fields. Refusing to
     * upsert in this case prevents a relay from using a later `createdAt` to overwrite our local
     * outbound row before reconciliation runs (`NostrDao.storeNostrEvent` upserts when
     * `incoming.createdAt > stored.createdAt`).
     */
    private suspend fun isMismatchedOutboundOverwrite(
        existing: NostrEvent?,
        incoming: NostrEvent,
    ): Boolean {
        if (existing == null || matchesStoredEvent(existing, incoming)) return false
        return database.broadcastNostrEventRequestDao()
            .getBroadcastNostrEventRequestsByNostrEventId(incoming.id)
            .isNotEmpty()
    }

    /**
     * When a relay serves back an event that exactly matches a pre-existing locally stored
     * outbound event (captured before `storeNostrEvent`), reconcile any broadcast request for that
     * relay (`pending` / `processing` / `failed` / `rejected`) to [BroadcastStatus.PUBLISHED].
     *
     * This recovers receipts after a publish timeout AND recovers commits that relays in scope
     * previously rejected (`REJECTED`) if any relay actually persisted and later served the exact
     * signed event (M9).
     */
    private suspend fun reconcileBroadcastRequestsFromRelay(
        nostrEvent: NostrEvent,
        preExistingEvent: NostrEvent?,
        relayURL: String,
    ) {
        if (preExistingEvent == null) return
        // A copy over the Bluetooth mesh is not a relay accepting anything: reconciling on it could
        // confirm a commit, and run its follow-through, that no relay ever took (bluetooth-mesh.md, D1).
        if (mobi.giza.compose.mesh.carrier.MeshSource.isMesh(relayURL)) return
        try {
            if (!matchesStoredEvent(preExistingEvent, nostrEvent)) {
                logger.w("Ignoring mismatched relay echo during broadcast reconciliation: id=${nostrEvent.id.take(8)}… relay=$relayURL")
                return
            }

            val requests = database.broadcastNostrEventRequestDao()
                .getBroadcastNostrEventRequestsByNostrEventId(nostrEvent.id)
            val normalizedRelay = normalizedRelayComparisonKey(relayURL)
            val matching = requests.filter { req ->
                (req.status == BroadcastStatus.PENDING ||
                    req.status == BroadcastStatus.PROCESSING ||
                    req.status == BroadcastStatus.FAILED ||
                    req.status == BroadcastStatus.REJECTED) &&
                    normalizedRelayComparisonKey(req.relayURL) == normalizedRelay
            }
            if (matching.isNotEmpty()) {
                matching.forEach { request ->
                    broadcastProcessedInternal(
                        broadcastNostrEventRequest = request,
                        status = BroadcastStatus.PUBLISHED,
                        reason = null,
                        allowRecoveryFromRejected = request.status == BroadcastStatus.REJECTED,
                    )
                }
                return
            }

            // Out-of-scope relay echo of a local commit (including one whose in-scope relays all
            // rejected or whose Welcome follow-through failed on a prior attempt, M9/M10): verify
            // installation BEFORE recording an accepted receipt so superseded commits never write
            // receipts or deliver Welcomes.
            val commitResult = database.marmotCommitResultDao().getMarmotCommitRequestById(nostrEvent.id)
            val needsOutOfScopeCommitFollowThrough = commitResult != null &&
                commitResult.deletedAt == null && (
                    commitResult.rejectedObligationBytes != null ||
                        (commitResult.obligationId != null &&
                            database.marmotEngine.pendingObligationBytes(
                                obligationId = commitResult.obligationId,
                                commitEventId = commitResult.id,
                            ) != null) ||
                        (commitResult.peerKeyPackageEventId != MarmotCommitResult.NO_INVITEE &&
                            commitResult.viewedAt == null &&
                            !commitResult.isOneMemberInitialGroupCreation)
                )
            if (needsOutOfScopeCommitFollowThrough) {
                var installedCommitChatRoomId: String? = null
                broadcastStatusMutex.withLock {
                    val (installState, loadedCommit) = ensureMarmotCommitInstalledLocked(nostrEvent.id)
                    if (installState == CommitInstallState.SUPERSEDED) return@withLock
                    val existingReceipt = database.broadcastNostrEventReceiptDao()
                        .getAcceptedReceiptByEventAndRelay(
                            nostrEventId = nostrEvent.id,
                            relayURL = relayURL,
                        )
                    if (existingReceipt == null) {
                        database.broadcastNostrEventReceiptDao().upsert(
                            mobi.giza.compose.database.model.BroadcastNostrEventReceipt(
                                nostrEventId = nostrEvent.id,
                                unsignedNostrEventId = nostrEvent.unsignedNostrEventId,
                                isAccepted = true,
                                relayURL = relayURL,
                            )
                        )
                    }
                    if (loadedCommit != null) {
                        completeMarmotCommitFollowThroughLocked(loadedCommit)
                        if (installState == CommitInstallState.INSTALLED) {
                            installedCommitChatRoomId = loadedCommit.chatRoomId
                        }
                    }
                }
                installedCommitChatRoomId?.let { autoReplayUnresolvedAfterCommitInstalled(it) }
            } else if (commitResult != null && commitResult.deletedAt == null) {
                autoReplayUnresolvedAfterCommitInstalled(commitResult.chatRoomId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w("Could not reconcile broadcast requests from relay $relayURL for ${nostrEvent.id.take(8)}…: ${e.message}")
        }
    }

    private fun matchesStoredEvent(stored: NostrEvent, incoming: NostrEvent): Boolean =
        stored.id.equals(incoming.id, ignoreCase = true) &&
            stored.pubKey.equals(incoming.pubKey, ignoreCase = true) &&
            stored.kind == incoming.kind &&
            stored.createdAt.epochSeconds == incoming.createdAt.epochSeconds &&
            stored.content == incoming.content &&
            stored.sig.equals(incoming.sig, ignoreCase = true) &&
            stored.tags.contentDeepEquals(incoming.tags)

    private suspend fun completeStoreOutcomeAfterUnlock(
        storeOutcome: StoreNostrEventOutcome,
        nostrEvent: NostrEvent,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ) {
        completeDirectMessageIfRemote(storeOutcome.pendingDirectMessage, activeKeyPair, signer, nostrEvent.id)
        val primaryGroupEventId = storeOutcome.pendingDirectMessage?.groupEventId
        storeOutcome.recoveredDirectMessages
            .distinctBy { it.groupEventId }
            .filterNot { it.groupEventId == primaryGroupEventId }
            .forEach { recovered ->
                completeDirectMessageIfRemote(recovered, activeKeyPair, signer)
            }
        drainConfederationIfRemote(nostrEvent, activeKeyPair, hostKeySeed, signer)
    }

    private suspend fun autoReplayUnresolvedAfterCommitInstalled(chatRoomId: String) {
        val chatRoom = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom ?: return
        val identity = activeIdentity.value?.takeIf {
            it.nostrPublicKey.equals(chatRoom.userPublicKey, ignoreCase = true)
        } ?: return
        val activeKeyPair = identity.toKeyPair()
        val hostKeySeed = identity.hostKeySeed ?: activeKeyPair.privKey
        val signer = identity.signer
        if (activeKeyPair.privKey == null && signer == null) return
        runAutoReplayUnderStoreLock(
            chatRoomId = chatRoomId,
            activeKeyPair = activeKeyPair,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )
    }

    private suspend fun runAutoReplayUnderStoreLock(
        chatRoomId: String,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ) {
        val recoveredDirectMessages = storeNostrEventMutex.withLock {
            try {
                database.nostrDao().autoReplayUnresolvedMarmotGroupEvents(
                    chatRoomId = chatRoomId,
                    activeKeyPair = activeKeyPair,
                    hostKeySeed = hostKeySeed,
                    signer = signer,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (e: Throwable) {
                logger.w("Could not auto-replay unresolved group events for $chatRoomId: ${e.message}")
                emptyList()
            } finally {
                withContext(NonCancellable) {
                    database.flushPendingStateEpochCommit()
                }
            }
        }
        database.flushPendingWalScrubIfNeeded()
        recoveredDirectMessages
            .distinctBy { it.groupEventId }
            .forEach { pending ->
                completeDirectMessageIfRemote(pending, activeKeyPair, signer)
            }
        if (activeKeyPair.privKey == null &&
            hostKeySeed != null &&
            signer != null
        ) {
            val userPublicKey = activeKeyPair.pubKey.toHex()
            val actor = ConfederationActor(hostKeySeed, signer)
            try {
                ConfederationRitualManager.drainHeard(database, userPublicKey, actor)
                ConfederationSigningManager.drainHeard(database, userPublicKey, actor)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w("Could not drain confederation messages for remote signer: ${e.message}")
            }
        }
    }

    /** Hidden pairing and device-group traffic never enters generic Nostr or chat indexing. */
    private suspend fun routeDeviceGroupEvent(
        nostrEvent: NostrEvent,
        activeKeyPair: KeyPair,
    ): DeviceGroupGiftWrapRouteResult {
        onBeforeRouteDeviceGroupEventForTest?.invoke(nostrEvent)
        if (nostrEvent.kind != GroupEvent.KIND && nostrEvent.kind != GiftWrapEvent.KIND) {
            return DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.NOT_HIDDEN)
        }
        val owner = activeKeyPair.pubKey.toHexKey()
        val groupEvent = if (nostrEvent.kind == GroupEvent.KIND) nostrEvent.toGroupEvent(owner) else null
        val wrap = if (nostrEvent.kind == GiftWrapEvent.KIND) {
            GiftWrapEvent(
                id = nostrEvent.id,
                pubKey = nostrEvent.pubKey,
                createdAt = nostrEvent.createdAt.epochSeconds,
                tags = nostrEvent.tags,
                content = nostrEvent.content,
                sig = nostrEvent.sig,
            )
        } else {
            null
        }
        val groupId = groupEvent?.groupId()
        if (database.deviceGroupOwner != owner) {
            if (!DeviceGroupRoutingGuard.hasHiddenState(database, owner)) {
                return DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.NOT_HIDDEN)
            }
            return when {
                groupId != null -> DeviceGroupGiftWrapRouteResult(
                    if (DeviceGroupRoutingGuard.isHiddenGroup(database, owner, groupId)) {
                        DeviceGroupRouteOutcome.CONSUMED
                    } else {
                        DeviceGroupRouteOutcome.NOT_HIDDEN
                    },
                )
                wrap != null -> {
                    val wrapSigner = signerOf(activeKeyPair) ?: activeKeyPair.privKey?.let { NostrSignerInternal(activeKeyPair) }
                    if (wrapSigner == null) {
                        DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.NOT_HIDDEN)
                    } else {
                        when (val inspection = DeviceGroupRoutingGuard.inspectHiddenWrap(database, owner, wrap, wrapSigner)) {
                            is DeviceGroupRoutingGuard.HiddenWrapInspectionResult.DeferSignerFailure -> {
                                logger.w(
                                    "Deferring gift wrap ${wrap.id.take(8)}… while engine absent after remote signer ${inspection.kind}: ${inspection.cause.message}",
                                )
                                DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.DEFER_RETRY)
                            }
                            is DeviceGroupRoutingGuard.HiddenWrapInspectionResult.Classified -> {
                                when (val classification = inspection.classification) {
                                    DeviceGroupRoutingGuard.HiddenWrapClassification.NotHidden ->
                                        DeviceGroupGiftWrapRouteResult(
                                            outcome = DeviceGroupRouteOutcome.NOT_HIDDEN,
                                            ordinarySeal = inspection.ordinarySeal,
                                            ordinaryRumor = inspection.ordinaryRumor,
                                        )
                                    DeviceGroupRoutingGuard.HiddenWrapClassification.Hidden ->
                                        DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.CONSUMED)
                                    is DeviceGroupRoutingGuard.HiddenWrapClassification.PendingInboundLinkWelcome -> try {
                                        DeviceGroupStores(database, owner).savePendingInboundLinkWelcome(
                                            PendingInboundLinkWelcome(
                                                eventId = wrap.id,
                                                keyPackageRef = classification.keyPackageRef,
                                                expiresAt = classification.expiresAt,
                                                eventJson = wrap.toJson(),
                                            ),
                                        )
                                        DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.CONSUMED)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                        throw e
                                    } catch (t: Throwable) {
                                        logger.w("Failed to defer inbound link Welcome while engine absent: ${t.message}", t)
                                        DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.DEFER_RETRY)
                                    }
                                }
                            }
                        }
                    }
                }
                else -> DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.NOT_HIDDEN)
            }
        }
        val router = database.marmotEngine.deviceGroupRouter
            ?: return DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.NOT_HIDDEN)
        return when {
            groupEvent != null -> DeviceGroupGiftWrapRouteResult(router.onGroupEventOutcome(groupEvent))
            wrap != null -> router.onGiftWrapRoute(wrap)
            else -> DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.NOT_HIDDEN)
        }
    }

    private suspend fun requeueDeferredDeviceGroupEvent(
        nostrEvent: NostrEvent,
        relayURL: String,
        ownerPublicKey: HexKey,
        purpose: String,
        level: Int,
        sourceRequestId: String? = null,
        activeKeyPair: KeyPair,
        minNextAttempt: Int = 1,
    ): Boolean = deviceGroupRetryMutex.withLock {
        val currentAttempt = sourceRequestId?.let(::parseDeviceGroupRetryAttempt) ?: 0
        val nextAttempt = maxOf(currentAttempt + 1, minNextAttempt)
        val now = Clock.System.now()
        val retryId = "$DEVICE_GROUP_RETRY_ID_PREFIX$nextAttempt:${nostrEvent.id}:${RandomInstance.bytes(6).toHexKey()}"
        try {
            val existingActive = database.synchronizeNostrEventRequestDao().countActiveDeviceGroupRetries(
                idPattern = "$DEVICE_GROUP_RETRY_ID_PREFIX%:${nostrEvent.id}:%",
                relayURL = relayURL,
                excludeId = sourceRequestId ?: "",
            )
            if (existingActive > 0) return@withLock true
            beforeDeferredSyncInsertHookForTest?.invoke()
            database.synchronizeNostrEventRequestDao().insert(
                listOf(
                    mobi.giza.compose.database.model.SynchronizeNostrEventRequest(
                        id = retryId,
                        purpose = purpose,
                        status = "pending",
                        relayURL = relayURL,
                        level = level,
                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(nostrEvent.id))),
                        unsignedNostrEventId = null,
                        ownerPublicKey = ownerPublicKey,
                        createdAt = now,
                        updatedAt = now,
                    ),
                ),
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed to requeue deferred device-group event ${nostrEvent.id.take(8)}…: ${t.message}", t)
            if (sourceRequestId != null) {
                unpersistedDeferredRequestIds.add(sourceRequestId)
            }
            val existing = inMemoryDeferredDeviceGroupEvents[nostrEvent.id]
            val mergedSources = LinkedHashSet<String>().apply {
                existing?.sourceRequestIds?.let(::addAll)
                sourceRequestId?.let(::add)
            }
            inMemoryDeferredDeviceGroupEvents[nostrEvent.id] = DeferredDeviceGroupEvent(
                nostrEvent = nostrEvent,
                relayURL = relayURL,
                ownerPublicKey = ownerPublicKey,
                purpose = purpose,
                level = level,
                nextAttempt = maxOf(nextAttempt, existing?.nextAttempt ?: 1),
                sourceRequestIds = mergedSources,
                activeKeyPair = activeKeyPair,
            )
            ensureDeferredRetryFlusherLocked()
            false
        }
    }

    private fun ensureDeferredRetryFlusherLocked() {
        if (deferredRetryFlusherJob?.isActive == true) return
        // The retries write to `database`, but run on `scope`, which can outlive it -- a test's
        // never-cancelled scope, say. Left running, a retry would query the closed database every
        // pass for as long as that scope lived, racing the close itself on the pass it was in.
        val databaseLifetime = database.lifetime
        // A closed database has nowhere to write the retry to. The request row stays `sent`,
        // which the next open's startup requeue picks up, as it does after a crash.
        if (!databaseLifetime.isActive) return
        val flusher = scope.launch(Dispatchers.IO) {
            val selfJob = currentCoroutineContext()[Job]
            try {
                while (isActive && databaseLifetime.isActive) {
                    val (eventSnapshot, resetSnapshot, failedSnapshot) = deviceGroupRetryMutex.withLock {
                        if (
                            inMemoryDeferredDeviceGroupEvents.isEmpty() &&
                            unpersistedResetRequests.isEmpty() &&
                            unpersistedFailedRequests.isEmpty()
                        ) {
                            if (deferredRetryFlusherJob === selfJob) {
                                deferredRetryFlusherJob = null
                            }
                            return@launch
                        }
                        Triple(
                            inMemoryDeferredDeviceGroupEvents.values.map {
                                it.copy(sourceRequestIds = it.sourceRequestIds.toMutableSet())
                            },
                            unpersistedResetRequests.entries.map { it.key to it.value },
                            unpersistedFailedRequests.entries.map { it.key to it.value },
                        )
                    }
                    val minAttempt = (
                        eventSnapshot.map { it.nextAttempt } +
                            resetSnapshot.map { it.second } +
                            failedSnapshot.map { it.second }
                        ).min()
                    val backoff = deferredInMemoryRetryDelayForTest?.invoke(minAttempt)
                        ?: defaultDeviceGroupRetryDelay(minAttempt)
                    if (backoff.isPositive()) delay(backoff)
                    for (entry in eventSnapshot) {
                        try {
                            when (routeDeviceGroupEvent(entry.nostrEvent, entry.activeKeyPair).outcome) {
                                DeviceGroupRouteOutcome.CONSUMED -> {
                                    val sourcesToAck = mutableListOf<String>()
                                    deviceGroupRetryMutex.withLock {
                                        val removed = inMemoryDeferredDeviceGroupEvents.remove(entry.nostrEvent.id)
                                        val settledSources = LinkedHashSet<String>().apply {
                                            addAll(entry.sourceRequestIds)
                                            removed?.sourceRequestIds?.let(::addAll)
                                        }
                                        for (sourceId in settledSources) {
                                            val stillUnresolved =
                                                inMemoryDeferredDeviceGroupEvents.values.any { sourceId in it.sourceRequestIds }
                                            if (!stillUnresolved) {
                                                unpersistedDeferredRequestIds.remove(sourceId)
                                                if (sourceId in activeSynchronizeRequestIds) {
                                                    receivedDurableEventByRequestId[sourceId] = null
                                                } else {
                                                    sourcesToAck += sourceId
                                                }
                                            }
                                        }
                                    }
                                    for (sourceId in sourcesToAck) {
                                        try {
                                            beforeSyncCompletionWriteHookForTest?.invoke(sourceId)
                                            database.synchronizeNostrEventRequestDao().markProcessedIfUnsettled(
                                                id = sourceId,
                                                updatedAt = Clock.System.now(),
                                            )
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                            throw e
                                        } catch (t: Throwable) {
                                            logger.w(
                                                "Failed to settle consumed deferred source request ${sourceId.take(16)}…; scheduling reset retry: ${t.message}",
                                                t,
                                            )
                                            deviceGroupRetryMutex.withLock {
                                                schedulePendingResetRetryLocked(sourceId)
                                            }
                                        }
                                    }
                                }
                                DeviceGroupRouteOutcome.NOT_HIDDEN -> {
                                    deviceGroupRetryMutex.withLock {
                                        val removed = inMemoryDeferredDeviceGroupEvents.remove(entry.nostrEvent.id)
                                        val settledSources = LinkedHashSet<String>().apply {
                                            addAll(entry.sourceRequestIds)
                                            removed?.sourceRequestIds?.let(::addAll)
                                        }
                                        for (sourceId in settledSources) {
                                            if (inMemoryDeferredDeviceGroupEvents.values.none { sourceId in it.sourceRequestIds }) {
                                                unpersistedDeferredRequestIds.remove(sourceId)
                                            }
                                        }
                                    }
                                }
                                DeviceGroupRouteOutcome.DEFER_RETRY -> {
                                    val persisted = requeueDeferredDeviceGroupEvent(
                                        nostrEvent = entry.nostrEvent,
                                        relayURL = entry.relayURL,
                                        ownerPublicKey = entry.ownerPublicKey,
                                        purpose = entry.purpose,
                                        level = entry.level,
                                        sourceRequestId = entry.sourceRequestIds.firstOrNull(),
                                        activeKeyPair = entry.activeKeyPair,
                                        minNextAttempt = entry.nextAttempt,
                                    )
                                    if (persisted) {
                                        val sourcesToFinalize = mutableListOf<Triple<String, Boolean, HexKey?>>()
                                        deviceGroupRetryMutex.withLock {
                                            val removed = inMemoryDeferredDeviceGroupEvents.remove(entry.nostrEvent.id)
                                            val settledSources = LinkedHashSet<String>().apply {
                                                addAll(entry.sourceRequestIds)
                                                removed?.sourceRequestIds?.let(::addAll)
                                            }
                                            for (sourceId in settledSources) {
                                                val stillUnresolved =
                                                    inMemoryDeferredDeviceGroupEvents.values.any { sourceId in it.sourceRequestIds }
                                                if (!stillUnresolved) {
                                                    unpersistedDeferredRequestIds.remove(sourceId)
                                                    if (sourceId !in activeSynchronizeRequestIds) {
                                                        val hadDurableEvent = receivedDurableEventByRequestId.containsKey(sourceId)
                                                        val durableEventId = receivedDurableEventByRequestId.remove(sourceId)
                                                        sourcesToFinalize += Triple(sourceId, hadDurableEvent, durableEventId)
                                                    }
                                                }
                                            }
                                        }
                                        for ((sourceId, hadDurableEvent, durableEventId) in sourcesToFinalize) {
                                            try {
                                                beforeSyncCompletionWriteHookForTest?.invoke(sourceId)
                                                val dao = database.synchronizeNostrEventRequestDao()
                                                if (hadDurableEvent) {
                                                    dao.markProcessedIfUnsettled(
                                                        id = sourceId,
                                                        updatedAt = Clock.System.now(),
                                                        nostrEventId = durableEventId,
                                                    )
                                                } else {
                                                    dao.markCompleteIfSent(
                                                        id = sourceId,
                                                        status = mobi.giza.compose.nostr.SignInSync.STATUS_COMPLETE,
                                                        updatedAt = Clock.System.now(),
                                                    )
                                                }
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                                throw e
                                            } catch (t: Throwable) {
                                                logger.w(
                                                    "Failed to finalize persisted deferred source request ${sourceId.take(16)}…; scheduling reset retry: ${t.message}",
                                                    t,
                                                )
                                                deviceGroupRetryMutex.withLock {
                                                    schedulePendingResetRetryLocked(sourceId)
                                                }
                                            }
                                        }
                                    } else {
                                        deviceGroupRetryMutex.withLock {
                                            inMemoryDeferredDeviceGroupEvents[entry.nostrEvent.id]?.let { live ->
                                                live.nextAttempt = maxOf(live.nextAttempt, entry.nextAttempt + 1)
                                                live.sourceRequestIds.addAll(entry.sourceRequestIds)
                                            }
                                            unpersistedDeferredRequestIds.addAll(entry.sourceRequestIds)
                                        }
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w(
                                "Deferred device-group retry pass failed for ${entry.nostrEvent.id.take(8)}…: ${t.message}",
                                t,
                            )
                            deviceGroupRetryMutex.withLock {
                                inMemoryDeferredDeviceGroupEvents[entry.nostrEvent.id]?.let { live ->
                                    live.nextAttempt = maxOf(live.nextAttempt, entry.nextAttempt + 1)
                                    live.sourceRequestIds.addAll(entry.sourceRequestIds)
                                }
                                unpersistedDeferredRequestIds.addAll(entry.sourceRequestIds)
                            }
                        }
                    }
                    for ((reqId, attempt) in resetSnapshot) {
                        try {
                            val dao = database.synchronizeNostrEventRequestDao()
                            val current = dao.getById(reqId)
                            if (current == null || current.status != "sent") {
                                deviceGroupRetryMutex.withLock {
                                    unpersistedResetRequests.remove(reqId)
                                }
                            } else {
                                beforeDeferredSyncResetHookForTest?.invoke()
                                dao.resetSentToPending(
                                    id = reqId,
                                    updatedAt = Clock.System.now(),
                                )
                                deviceGroupRetryMutex.withLock {
                                    unpersistedResetRequests.remove(reqId)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w(
                                "Deferred reset-to-pending retry failed for ${reqId.take(16)}…: ${t.message}",
                                t,
                            )
                            deviceGroupRetryMutex.withLock {
                                unpersistedResetRequests[reqId]?.let { liveAttempt ->
                                    unpersistedResetRequests[reqId] = maxOf(liveAttempt, attempt + 1)
                                }
                            }
                        }
                    }
                    for ((reqId, attempt) in failedSnapshot) {
                        try {
                            val dao = database.synchronizeNostrEventRequestDao()
                            val current = dao.getById(reqId)
                            if (current == null || current.status != "sent") {
                                deviceGroupRetryMutex.withLock {
                                    activeSynchronizeRequestIds.remove(reqId)
                                    receivedDurableEventByRequestId.remove(reqId)
                                    unpersistedFailedRequests.remove(reqId)
                                }
                            } else {
                                beforeSyncCompletionWriteHookForTest?.invoke(reqId)
                                dao.markCompleteIfSent(
                                    id = reqId,
                                    status = "failed",
                                    updatedAt = Clock.System.now(),
                                )
                                deviceGroupRetryMutex.withLock {
                                    activeSynchronizeRequestIds.remove(reqId)
                                    receivedDurableEventByRequestId.remove(reqId)
                                    unpersistedResetRequests.remove(reqId)
                                    unpersistedFailedRequests.remove(reqId)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w(
                                "Deferred mark-failed retry failed for ${reqId.take(16)}…: ${t.message}",
                                t,
                            )
                            deviceGroupRetryMutex.withLock {
                                unpersistedFailedRequests[reqId]?.let { liveAttempt ->
                                    unpersistedFailedRequests[reqId] = maxOf(liveAttempt, attempt + 1)
                                }
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    deviceGroupRetryMutex.withLock {
                        if (deferredRetryFlusherJob === selfJob) {
                            deferredRetryFlusherJob = null
                        }
                    }
                }
            }
        }
        deferredRetryFlusherJob = flusher
        // Closing the database stops the flusher where it waits -- mid-backoff, or queued behind
        // the mutex -- rather than at the top of its next pass.
        val stopOnClose = databaseLifetime.invokeOnCompletion { flusher.cancel() }
        flusher.invokeOnCompletion { stopOnClose.dispose() }
    }

    override suspend fun saveNostrEvent(
        nostrEvent: NostrEvent,
        synchronizeNostrEventRequest: mobi.giza.compose.database.model.SynchronizeNostrEventRequest,
        synchronizationRelayURLs: List<String>,
        activeKeyPair: KeyPair,
    ) {
        val routeResult = routeDeviceGroupEvent(nostrEvent, activeKeyPair)
        when (routeResult.outcome) {
            DeviceGroupRouteOutcome.CONSUMED -> {
                val markProcessedNow = deviceGroupRetryMutex.withLock {
                    val hasUnresolved = hasUnresolvedInMemoryDeferredForRequestLocked(synchronizeNostrEventRequest.id)
                    val isStreaming = synchronizeNostrEventRequest.id in activeSynchronizeRequestIds
                    if (!hasUnresolved && isStreaming) {
                        receivedDurableEventByRequestId[synchronizeNostrEventRequest.id] = null
                    }
                    !hasUnresolved && !isStreaming
                }
                if (markProcessedNow) {
                    database.synchronizeNostrEventRequestDao().upsert(
                        synchronizeNostrEventRequest.copy(status = "processed"),
                    )
                }
                return
            }
            DeviceGroupRouteOutcome.DEFER_RETRY -> {
                requeueDeferredDeviceGroupEvent(
                    nostrEvent = nostrEvent,
                    relayURL = synchronizeNostrEventRequest.relayURL,
                    ownerPublicKey = synchronizeNostrEventRequest.ownerPublicKey ?: activeKeyPair.pubKey.toHexKey(),
                    purpose = synchronizeNostrEventRequest.purpose,
                    level = synchronizeNostrEventRequest.level,
                    sourceRequestId = synchronizeNostrEventRequest.id,
                    activeKeyPair = activeKeyPair,
                )
                return
            }
            DeviceGroupRouteOutcome.NOT_HIDDEN -> Unit
        }
        val hostKeySeed = hostKeySeedOf(activeKeyPair)
        val signer = signerOf(activeKeyPair)
        var storeOutcome = StoreNostrEventOutcome()
        var preExistingEvent: NostrEvent? = null
        var stored = false
        var handledWithoutException = false
        var storeFailure: Throwable? = null
        remotePreOpenMutex.withLock {
            val preOpened = preOpenIfRemote(nostrEvent, activeKeyPair, alreadyOpened = routeResult)
        storeNostrEventMutex.withLock {
            logger.d("saveNostrEvent: id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind}")
            try {
                beforeStoreNostrEventHookForTest?.invoke(nostrEvent)
                val existing = database.nostrEventDao().getNostrEventById(nostrEvent.id)
                preExistingEvent = existing
                if (isMismatchedOutboundOverwrite(existing, nostrEvent)) {
                    logger.w("Ignoring mismatched relay event for locally stored outbound event: id=${nostrEvent.id.take(8)}… relay=${synchronizeNostrEventRequest.relayURL}")
                } else {
                    storeOutcome = database.nostrDao().storeNostrEventWithOutcome(
                        nostrEvent.copy(
                            broadcastedAt = nostrEvent.createdAt,
                        ),
                        synchronizationRelayURLs = synchronizationRelayURLs,
                        relayURL = synchronizeNostrEventRequest.relayURL,
                        level = synchronizeNostrEventRequest.level,
                        activeKeyPair = activeKeyPair,
                        preOpened = preOpened,
                        hostKeySeed = hostKeySeed,
                        signer = signer,
                    )
                    stored = true
                }
                handledWithoutException = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (e: Throwable) {
                storeFailure = e
                logger.e("Failed to save nostrEvent ${nostrEvent.id}", e)
            } finally {
                withContext(NonCancellable) {
                    database.flushPendingStateEpochCommit()
                }
            }
        }
        }
        storeFailure?.let { failure ->
            if (!mobi.giza.compose.managers.SynchronizationEngine.isPermanentPerEventSyncFailure(failure)) {
                deviceGroupRetryMutex.withLock {
                    receivedDurableEventByRequestId.remove(synchronizeNostrEventRequest.id)
                }
            }
            throw failure
        }
        if (handledWithoutException) {
            val markProcessedNow = deviceGroupRetryMutex.withLock {
                val hasUnresolved = hasUnresolvedInMemoryDeferredForRequestLocked(synchronizeNostrEventRequest.id)
                val isStreaming = synchronizeNostrEventRequest.id in activeSynchronizeRequestIds
                if (!hasUnresolved && isStreaming) {
                    receivedDurableEventByRequestId[synchronizeNostrEventRequest.id] = nostrEvent.id
                }
                !hasUnresolved && !isStreaming
            }
            if (markProcessedNow) {
                database.synchronizeNostrEventRequestDao().upsert(
                    synchronizeNostrEventRequest.copy(
                        nostrEventId = nostrEvent.id,
                        status = "processed",
                    ),
                )
            }
        }
        if (stored) {
            database.flushPendingWalScrubIfNeeded()
            reconcileBroadcastRequestsFromRelay(nostrEvent, preExistingEvent, synchronizeNostrEventRequest.relayURL)
        }
        completeStoreOutcomeAfterUnlock(storeOutcome, nostrEvent, activeKeyPair, hostKeySeed, signer)
    }

    /**
     * Marks the request an event came in on as processed -- except a crowded second's, which its
     * settling owns (NegentropySettlement). Written back whole, with the timestamps it had before it
     * was claimed, it hid the request from the recovery that finds one cut off part-way.
     */
    private suspend fun markNegentropyRequestProcessed(
        negentropySynchronizeRequest: mobi.giza.compose.database.model.NegentropySynchronizeRequest,
    ) {
        if (negentropySynchronizeRequest.purpose == mobi.giza.compose.nostr.GroupBackfill.SAME_SECOND_PURPOSE) return
        database.negentropySynchronizeRequestDao().upsert(negentropySynchronizeRequest.copy(status = "processed"))
    }

    override suspend fun saveNostrEvent(
        nostrEvent: NostrEvent,
        negentropySynchronizeRequest: mobi.giza.compose.database.model.NegentropySynchronizeRequest,
        synchronizationRelayURLs: List<String>,
        activeKeyPair: KeyPair
    ) {
        val routeResult = routeDeviceGroupEvent(nostrEvent, activeKeyPair)
        when (routeResult.outcome) {
            DeviceGroupRouteOutcome.CONSUMED -> {
                markNegentropyRequestProcessed(negentropySynchronizeRequest)
                return
            }
            DeviceGroupRouteOutcome.DEFER_RETRY -> {
                requeueDeferredDeviceGroupEvent(
                    nostrEvent = nostrEvent,
                    relayURL = negentropySynchronizeRequest.relayURL,
                    ownerPublicKey = negentropySynchronizeRequest.ownerPublicKey ?: activeKeyPair.pubKey.toHexKey(),
                    purpose = negentropySynchronizeRequest.purpose,
                    level = negentropySynchronizeRequest.level,
                    activeKeyPair = activeKeyPair,
                )
                return
            }
            DeviceGroupRouteOutcome.NOT_HIDDEN -> Unit
        }
        val hostKeySeed = hostKeySeedOf(activeKeyPair)
        val signer = signerOf(activeKeyPair)
        // Under the same lock as the other overloads. storeNostrEvent reads the event, then
        // writes it and its indexes; two of those interleaving is a lost update. This path
        // used to skip the lock, which was survivable only while a single queue was the one
        // thing writing — a live subscription writing alongside a backfill is not that.
        var storeOutcome = StoreNostrEventOutcome()
        var preExistingEvent: NostrEvent? = null
        var stored = false
        remotePreOpenMutex.withLock {
            val preOpened = preOpenIfRemote(nostrEvent, activeKeyPair, alreadyOpened = routeResult)
        storeNostrEventMutex.withLock {
            logger.d("saveNostrEvent: id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind}")

            try {
                val existing = database.nostrEventDao().getNostrEventById(nostrEvent.id)
                preExistingEvent = existing
                if (isMismatchedOutboundOverwrite(existing, nostrEvent)) {
                    logger.w("Ignoring mismatched relay event for locally stored outbound event: id=${nostrEvent.id.take(8)}… relay=${negentropySynchronizeRequest.relayURL}")
                } else {
                    storeOutcome = database.nostrDao().storeNostrEventWithOutcome(
                        nostrEvent,
                        relayURL = negentropySynchronizeRequest.relayURL,
                        synchronizationRelayURLs = synchronizationRelayURLs,
                        level = negentropySynchronizeRequest.level,
                        activeKeyPair = activeKeyPair,
                        preOpened = preOpened,
                        hostKeySeed = hostKeySeed,
                        signer = signer,
                    )
                    stored = true
                }

                markNegentropyRequestProcessed(negentropySynchronizeRequest)
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Failed to save nostr event ${nostrEvent.id}", e)
            } finally {
                withContext(NonCancellable) {
                    database.flushPendingStateEpochCommit()
                }
            }
        }
        }
        if (stored) {
            database.flushPendingWalScrubIfNeeded()
            reconcileBroadcastRequestsFromRelay(nostrEvent, preExistingEvent, negentropySynchronizeRequest.relayURL)
        }
        completeStoreOutcomeAfterUnlock(storeOutcome, nostrEvent, activeKeyPair, hostKeySeed, signer)
    }

    override suspend fun saveNostrEvent(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair
    ) {
        val routeResult = routeDeviceGroupEvent(nostrEvent, activeKeyPair)
        when (routeResult.outcome) {
            DeviceGroupRouteOutcome.CONSUMED -> return
            DeviceGroupRouteOutcome.DEFER_RETRY -> {
                requeueDeferredDeviceGroupEvent(
                    nostrEvent = nostrEvent,
                    relayURL = relayURL,
                    ownerPublicKey = activeKeyPair.pubKey.toHexKey(),
                    purpose = "deviceGroupLinkWelcomeRetry",
                    level = level,
                    activeKeyPair = activeKeyPair,
                )
                return
            }
            DeviceGroupRouteOutcome.NOT_HIDDEN -> Unit
        }
        val hostKeySeed = hostKeySeedOf(activeKeyPair)
        val signer = signerOf(activeKeyPair)
        var storeOutcome = StoreNostrEventOutcome()
        var preExistingEvent: NostrEvent? = null
        var stored = false
        remotePreOpenMutex.withLock {
            val preOpened = preOpenIfRemote(nostrEvent, activeKeyPair, alreadyOpened = routeResult)
        storeNostrEventMutex.withLock {
            logger.d("saveNostrEvent (live): id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind}")

            try {
                val existing = database.nostrEventDao().getNostrEventById(nostrEvent.id)
                preExistingEvent = existing
                if (isMismatchedOutboundOverwrite(existing, nostrEvent)) {
                    logger.w("Ignoring mismatched relay event for locally stored outbound event: id=${nostrEvent.id.take(8)}… relay=$relayURL")
                } else {
                    storeOutcome = database.nostrDao().storeNostrEventWithOutcome(
                        nostrEvent,
                        relayURL = relayURL,
                        synchronizationRelayURLs = synchronizationRelayURLs,
                        level = level,
                        activeKeyPair = activeKeyPair,
                        preOpened = preOpened,
                        hostKeySeed = hostKeySeed,
                        signer = signer,
                    )
                    stored = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Failed to save nostr event ${nostrEvent.id}", e)
            } finally {
                withContext(NonCancellable) {
                    database.flushPendingStateEpochCommit()
                }
            }
        }
        }
        if (stored) {
            database.flushPendingWalScrubIfNeeded()
            reconcileBroadcastRequestsFromRelay(nostrEvent, preExistingEvent, relayURL)
        }
        completeStoreOutcomeAfterUnlock(storeOutcome, nostrEvent, activeKeyPair, hostKeySeed, signer)
    }

    /**
     * Stamped with the active identity where the caller stamped nothing. A request
     * queued while nothing is active stays nobody's, which any identity may drain.
     */
    override suspend fun queueSynchronizeNostrEvent(
        synchronizeNostrEventRequests: List<mobi.giza.compose.database.model.SynchronizeNostrEventRequest>,
    ) {
        val owner = activeIdentity.value?.nostrPublicKey
        database.synchronizeNostrEventRequestDao().insert(
            synchronizeNostrEventRequests.map { it.copy(ownerPublicKey = it.ownerPublicKey ?: owner) }
        )
    }

    override suspend fun ensureOwnListsAnnounced(publicKey: HexKey): Int =
        mobi.giza.compose.nostr.InboxPublishing.ensureAnnounced(database, publicKey)

    override suspend fun queueSynchronizeNostrEventIfAbsent(
        synchronizeNostrEventRequests: List<mobi.giza.compose.database.model.SynchronizeNostrEventRequest>,
    ) {
        val owner = activeIdentity.value?.nostrPublicKey
        database.synchronizeNostrEventRequestDao().insertIfAbsent(
            synchronizeNostrEventRequests.map { it.copy(ownerPublicKey = it.ownerPublicKey ?: owner) }
        )
    }

    override suspend fun newestGroupEventCreatedAt(groupId: HexKey, savedBefore: kotlin.time.Instant): kotlin.time.Instant? =
        database.nostrEventDao().newestGroupEventCreatedAt(groupId, savedBefore)

    override fun observeUnsentSyncCount(purpose: String): Flow<Int> = kotlinx.coroutines.flow.combine(
        database.negentropySynchronizeRequestDao()
            .observeNegentropySynchronizeRequestByPurposeAndStatusCount(purpose, listOf("pending")),
        database.synchronizeNostrEventRequestDao()
            .observeSynchronizeNostrEventRequestByPurposeAndStatusCount(purpose, listOf("pending", "sent")),
    ) { reconciliations, fetches -> reconciliations + fetches }

    override fun observeGroupEventCount(groupIds: List<HexKey>): Flow<Int> =
        if (groupIds.isEmpty()) {
            kotlinx.coroutines.flow.flowOf(0)
        } else {
            kotlinx.coroutines.flow.combine(
                groupIds.distinct().map { database.nostrEventDao().observeGroupEventCount(it) }
            ) { counts -> counts.sum() }
        }

    override suspend fun queueNegentropySynchronizeRequest(negentropySynchronizeRequests: List<mobi.giza.compose.database.model.NegentropySynchronizeRequest>) {
        val owner = activeIdentity.value?.nostrPublicKey
        database.negentropySynchronizeRequestDao().insert(
            negentropySynchronizeRequests.map { it.copy(ownerPublicKey = it.ownerPublicKey ?: owner) }
        )
    }

    override suspend fun observeSynchronizeNostrEventRequestByPurposeAndStatusCount(purpose: String): Flow<Int> {
        return database.synchronizeNostrEventRequestDao().observeSynchronizeNostrEventRequestByPurposeAndStatusCount(
            purpose,
            listOf("pending", "processing")
        )
    }

    override suspend fun getNostrEvent(publicKey: HexKey, kind: Kind): NostrEvent? {
        return database.nostrEventDao().getNostrEventByPublicKeyAndKind(
            publicKey = publicKey,
            kind = kind
        )
    }

    override suspend fun observeNostrFeed(): Flow<List<mobi.giza.compose.database.model.intermdiate.LocalNostrEvent>> {
        return database.nostrEventDao().observeNostrEvents(
            kinds = arrayOf(
                TextNoteEvent.KIND,
                RepostEvent.KIND,
                ReactionEvent.KIND,
                ZapReceiptEvent.KIND
            )
        )
    }

    override suspend fun observeNostrFeed(synchronizationFilter: SynchronizationFilter): Flow<List<mobi.giza.compose.database.model.intermdiate.LocalNostrEvent>> {
        return when {
            synchronizationFilter.kinds != null && synchronizationFilter.search != null -> {
                logger.d("observeFilteredNostrEvents: $synchronizationFilter")
                database.nostrEventDao().observeFilteredNostrEvents(
                    kinds = synchronizationFilter.kinds,
                    search = synchronizationFilter.search
                )
            }
            synchronizationFilter.kinds != null && synchronizationFilter.ids != null -> {
                logger.d("observeFilteredNostrEvents: $synchronizationFilter")
                database.nostrEventDao().observeFilteredNostrEvents(
                    kinds = synchronizationFilter.kinds,
                    ids = synchronizationFilter.ids
                )
            }
            synchronizationFilter.kinds != null && synchronizationFilter.authors != null -> {
                logger.d("observeAuthoredNostrEvents: $synchronizationFilter")
                database.nostrEventDao().observeAuthoredNostrEvents(
                    kinds = synchronizationFilter.kinds,
                    authors = synchronizationFilter.authors
                )
            }
            synchronizationFilter.kinds != null && synchronizationFilter.since != null &&  synchronizationFilter.tags?.contains("e") == true && synchronizationFilter.tags["e"]?.first()?.isNotEmpty() == true -> {
                logger.d("observePublicKeyMentionedNostrEvents: $synchronizationFilter")
                database.nostrEventDao().observeNostrEventReplies(
                    kinds = synchronizationFilter.kinds,
                    eventId = synchronizationFilter.tags["e"]?.first()!!,
                    since = synchronizationFilter.since
                )
            }
            synchronizationFilter.kinds != null && synchronizationFilter.tags?.contains("p") == true && synchronizationFilter.tags["p"]?.first()?.isNotEmpty() == true -> {
                logger.d("observePublicKeyMentionedNostrEvents: $synchronizationFilter")
                database.nostrEventDao().observePublicKeyMentionedNostrEvents(
                    kinds = synchronizationFilter.kinds,
                    publicKey = synchronizationFilter.tags["p"]?.first()!!
                )
            }
            else -> {
                logger.d("observeNostrEvents: $synchronizationFilter")
                database.nostrEventDao().observeNostrEvents(
                    kinds = arrayOf(
                        TextNoteEvent.KIND,
                    )
                )
            }
        }
    }

    override suspend fun observeNostrEventsMatching(synchronizationFilter: SynchronizationFilter): Flow<List<mobi.giza.compose.database.model.intermdiate.LocalNostrEvent>> {
        return database.nostrEventDao().observeNostrEventsMatchingFilter(
            NostrEventFilterQuery.build(synchronizationFilter)
        )
    }

    override suspend fun getNegentropicNostrFeedIds(
        synchronizationFilters: Array<SynchronizationFilter>,
        applyLimits: Boolean
    ): List<NostrEvent> {
        logger.d("getNegentropicNostrFeedIds: ${synchronizationFilters.contentToString()}")

        // A negentropy session reconciles against the union of its filters. Returning nothing
        // for anything other than a single filter (as this used to) is the worst possible
        // answer: an empty local set tells the relay we have none of these events, so it
        // hands back its entire set as ids to download.
        return synchronizationFilters
            .flatMap { synchronizationFilter ->
                matchNegentropicNostrEvents(synchronizationFilter, applyLimits)
            }
            .distinctBy { it.id }
    }

    private suspend fun matchNegentropicNostrEvents(
        synchronizationFilter: SynchronizationFilter,
        applyLimits: Boolean,
    ): List<NostrEvent> {
        val limit = if (applyLimits) {
            synchronizationFilter.limit ?: DEFAULT_NEGENTROPY_LIMIT
        } else {
            NostrEventFilterQuery.NO_LIMIT
        }

        val routingIds = synchronizationFilter.marmotGroupChatRoomIds()
        if (routingIds != null) {
            // Group messages live in their own table, which carries the NIP-40 expiry a relay
            // uses to decide whether it still serves the event, and an indexed chatRoomId
            // rather than a scan of the tags JSON. The filter names routing addresses, as a
            // relay indexes them; the table is keyed by room, so each is resolved first.
            logger.d("getMarmotGroupEvents($applyLimits): $synchronizationFilter")
            val chatRoomIds = routingIds.map { database.marmotRoutingDao().chatRoomIdFor(it) }.distinct().toTypedArray()
            return database.nostrEventDao().getMarmotGroupEvents(
                chatRoomIds = chatRoomIds,
                since = synchronizationFilter.since ?: GENESIS_AT,
                until = synchronizationFilter.until ?: Instant.DISTANT_FUTURE,
                limit = limit,
            ).map { marmotGroupEvent ->
                // Only the id and createdAt reach the negentropy vector; the rest is filled in
                // so callers keep a NostrEvent-shaped result.
                NostrEvent(
                    id = marmotGroupEvent.id,
                    content = marmotGroupEvent.encryptedContent,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", marmotGroupEvent.chatRoomId)),
                    createdAt = marmotGroupEvent.createdAt,
                    sig = marmotGroupEvent.signature,
                    pubKey = marmotGroupEvent.publicKey
                )
            }
        }

        logger.d("getNostrEventsMatchingFilter($applyLimits): $synchronizationFilter")
        return database.nostrEventDao().getNostrEventsMatchingFilter(
            NostrEventFilterQuery.build(
                filter = synchronizationFilter,
                limit = limit,
            )
        )
    }

    /**
     * The chat room ids of a filter that asks for nothing but Marmot group messages, or null if
     * the filter says anything the [NostrEventDao.getMarmotGroupEvents] lookup cannot express.
     * Kept deliberately narrow: the branch it guards answers from a different table, so a filter
     * it only partly understands would silently drop the rest of the constraints — which is
     * exactly what the shape-guessing chain this replaced did.
     */
    private fun SynchronizationFilter.marmotGroupChatRoomIds(): Array<HexKey>? {
        val tags = tags ?: return null
        val rooms = tags["h"] ?: return null

        val onlyGroupEvents = kinds != null && kinds.size == 1 && kinds.first() == GroupEvent.KIND
        val nothingElseAsked = ids == null &&
            authors == null &&
            search == null &&
            tagsAll.isNullOrEmpty() &&
            tags.keys == setOf("h")

        return if (onlyGroupEvents && nothingElseAsked) rooms.toTypedArray() else null
    }

    override suspend fun observeLocalNostrEventById(nostrEventId: String): Flow<mobi.giza.compose.database.model.intermdiate.LocalNostrEvent?> {
        return database.nostrEventDao().observeNostrEventById(nostrEventId)
    }

    override suspend fun searchableProfiles(excludingPublicKeys: Array<HexKey>): List<mobi.giza.compose.database.model.Profile> {
        return database.profileDao().getAllProfilesExcludingOnesWithThesePublicKeys(
            excludedPublicKeys = excludingPublicKeys
        )
    }

    override suspend fun filterProfiles(searchTerm: String): List<mobi.giza.compose.database.model.intermdiate.LocalProfile> {
        return database.profileDao().filterProfiles(searchTerm = searchTerm)
    }


    override suspend fun observeProfileWithFollowers(publicKey: String): Flow<mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowers?> {
        return database.profileDao().observeProfileWithFollowersByPublicKey(publicKey)
    }

    override suspend fun observeProfileWithFollowing(publicKey: String): Flow<mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowing?> {
        return database.profileDao().observeProfileWithFollowingByPublicKey(publicKey)
    }

    override suspend fun getRecentSearches(): List<mobi.giza.compose.database.model.RecentSearch> {
        return database.recentSearchDao().getAllRecentSearches()
    }

    override suspend fun removeRecentSearch(recentSearch: mobi.giza.compose.database.model.RecentSearch) {
        database.recentSearchDao().deleteRecentSearch(recentSearch)
    }

    override suspend fun saveSearchQuery(
        query: String,
        synchronizationFilterArray: mobi.giza.compose.database.model.typealiases.SynchronizationFilterArray?
    ) {
        database.recentSearchDao().upsert(
            mobi.giza.compose.database.model.RecentSearch(
                query = query,
                synchronizationFilters = synchronizationFilterArray
            )
        )
    }

    override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<mobi.giza.compose.database.model.Relay>> {
        return database.relayDao().observePublicKeyRelays(publicKey)
    }

    override suspend fun rescheduleBroadcastNostrEventRequests(broadcastNostrEventRequests: List<BroadcastNostrEventRequest>) {
        database.nostrDao().rescheduleBroadcastNostrEventRequests(
            broadcastNostrEventRequests
        )
    }
}
