package mobi.giza.compose.database.dao

import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import mobi.giza.compose.nostr.InboxDiscovery
import mobi.giza.compose.nostr.InboxRedelivery
import mobi.giza.compose.managers.DisappearingMessageSweeper
import mobi.giza.compose.managers.applicationSenderIdentity
import mobi.giza.compose.managers.ConfederationFormation
import androidx.room3.Dao
import androidx.room3.Transaction
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import mobi.giza.compose.managers.GIZA_ORDINARY_SUPPORTED_COMPONENTS
import mobi.giza.compose.managers.GovernanceGate
import mobi.giza.compose.managers.MarmotGroupName
import mobi.giza.compose.nostr.frost.GovernanceEvents
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.OwnCommitEvent
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.groups.currentMarmotData
import com.vitorpamplona.marmot.groups.currentNostrGroupId
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageRelayListEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.firstTagValue
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import mobi.giza.compose.managers.ConfederationActor
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.tags.events.taggedEvents
import com.vitorpamplona.quartz.nip01Core.tags.people.taggedUsers
import com.vitorpamplona.quartz.nip02FollowList.ContactListEvent
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip40Expiration.expiration
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import mobi.giza.compose.nostr.MessageTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatMessageNostrEventRelation
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Connection
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.PreOpenedGiftWrap
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.Mention
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.NostrEventRelay
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.PendingMarmotDirectMessage
import mobi.giza.compose.database.model.Post
import mobi.giza.compose.database.model.deferredRemoteDirectMessageMutex
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.MarmotReindexReport
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.exceptions.GiftWrapImpersonationException
import mobi.giza.compose.exceptions.GiftWrapSealDecryptionException
import mobi.giza.compose.exceptions.GiftWrapUnsealException
import mobi.giza.compose.exceptions.MarmotMissingChatGroupException
import mobi.giza.compose.exceptions.MarmotMissingNostrGroupDataExtension
import mobi.giza.compose.exceptions.MarmotNotMemberOfChatGroupException
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.managers.AdminFlags
import mobi.giza.compose.managers.ChillDkgRitualManager
import mobi.giza.compose.managers.ShareRefreshManager
import mobi.giza.compose.managers.ShareRepairManager
import mobi.giza.compose.managers.CommitOrdering
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.GroupKeyStateManager
import mobi.giza.compose.managers.MarmotEngine.Companion.inRoom
import mobi.giza.compose.managers.MarmotInboundManager
import mobi.giza.compose.managers.MarmotReindexSweep
import mobi.giza.compose.managers.MlsGroupCache
import mobi.giza.compose.managers.PromotionManager
import mobi.giza.compose.managers.WelcomeBundleMatch
import mobi.giza.compose.managers.roomDescription
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.roomName
import mobi.giza.compose.managers.routingId
import mobi.giza.compose.nostr.DmRelayRouting
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.RelayUrlSecurity
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.managers.ConfederationRitualManager
import mobi.giza.compose.managers.ConfederationSigningManager
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.managers.InboxKeyRitualManager
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents
import mobi.giza.compose.nostr.frost.ShareRefreshEvents
import mobi.giza.compose.nostr.frost.ShareRepairEvents
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents
import mobi.giza.compose.managers.GroupEcdhManager
import mobi.giza.compose.managers.GroupDmReceiver
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.NotesToSelf
import mobi.giza.compose.managers.NotesToSelfDeletion

data class StoreNostrEventOutcome(
    val pendingDirectMessage: PendingMarmotDirectMessage? = null,
    val recoveredDirectMessages: List<PendingMarmotDirectMessage> = emptyList(),
)

private data class IndexGroupEventOutcome(
    val pendingDirectMessage: PendingMarmotDirectMessage? = null,
    val epochAdvanced: Boolean = false,
)

@Dao
abstract class NostrDao(
    private val database: mobi.giza.compose.database.GizaDatabase,
) {
    val logger = Logger.withTag("NostrDao")
    internal var beforeProtocolDispatchForTest: ((Event) -> Unit)? = null
    internal var afterProtocolDispatchForTest: ((Event) -> Unit)? = null
    internal var beforeAutoReplaySweepForTest: ((String) -> Unit)? = null
    internal var autoReplayCandidatesForTest: ((List<HexKey>) -> Unit)? = null
    /** Runs inside a legacy room's cache lock, before the event is read. */
    internal var insideLegacyGroupLockForTest: (suspend (String) -> Unit)? = null
    /** Runs before a legacy room's event takes the writer connection, holding neither it nor the lock. */
    internal var beforeLegacyWriterForTest: (suspend (String) -> Unit)? = null

    val profileEventKinds = arrayOf(
        MetadataEvent.KIND,
//        ContactListEvent.KIND, // TODO: Might want to get contacts for the social graph...
        DmRelayListEvent.KIND,
        KeyPackageEvent.KIND,
        KeyPackageRelayListEvent.KIND,
//        AdvertisedRelayListEvent.KIND,
//        SearchRelayListEvent.KIND,
//        IndexerRelayListEvent.KIND,
//        PublicChatListEvent.KIND,
//        FavoriteRelayListEvent.KIND
    )

    open suspend fun publishNostrEvent(
        unsignedNostrEvent: mobi.giza.compose.database.model.UnsignedNostrEvent,
        nostrEvent: NostrEvent,
        relayURLs: List<String>,
        activeKeyPair: KeyPair
    ) {
        logger.i("Publish Nostr Event: id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind} (${relayURLs.size} relays)")

        commitPublishedNostrEvent(unsignedNostrEvent, nostrEvent, relayURLs)

        // Indexing is best-effort enrichment and runs in its OWN transaction. It used to share
        // the transaction above, so any throw in it rolled back `signedAt` too — and because the
        // notary drains one unsigned row at a time, that row would be re-selected forever and
        // every later event (including the MLS key package, which is enqueued last) would never
        // be signed at all.
        try {
            indexNostrEvent(
                nostrEvent = nostrEvent,
                relayURL = relayURLs.first(),
                synchronizationRelayURLs = relayURLs,
                level = 0,
                activeKeyPair = activeKeyPair
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.e("Failed to index published event ${nostrEvent.id} (kind ${nostrEvent.kind})", e)
        }
    }

    /**
     * The durable half of publishing: mark the unsigned row signed, store the signed event and
     * queue it for every target relay. All-or-nothing, and independent of indexing.
     */
    @Transaction
    protected open suspend fun commitPublishedNostrEvent(
        unsignedNostrEvent: mobi.giza.compose.database.model.UnsignedNostrEvent,
        nostrEvent: NostrEvent,
        relayURLs: List<String>
    ) {
        // Update unsignedEvent with signedTime time...
        database.unsignedNostrEventDao().upsert(
            unsignedNostrEvent.copy(
                signedAt = Clock.System.now()
            )
        )

        database.nostrEventDao().upsert(nostrEvent)

        relayURLs.forEach { relayURL ->
            database.broadcastNostrEventRequestDao().upsert(
                BroadcastNostrEventRequest(
                    nostrEventId = nostrEvent.id,
                    unsignedNostrEventId = nostrEvent.unsignedNostrEventId,
                    relayURL = relayURL
                )
            )
        }
    }

    /**
     * Ensures [nostrEventId] has a `BroadcastNostrEventRequest` row for every valid, normalized
     * relay in [targetRelays] that is not already tracked for this event (in any status).
     * Returns the number of newly inserted pending requests.
     */
    @Transaction
    open suspend fun enqueueMissingBroadcastRequests(
        nostrEventId: String,
        unsignedNostrEventId: Long?,
        targetRelays: List<String>,
    ): Int {
        val normalizedTargets = targetRelays
            .mapNotNull { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it)?.url }
            .distinct()
        if (normalizedTargets.isEmpty()) return 0

        val existingRelays = database.broadcastNostrEventRequestDao()
            .getBroadcastNostrEventRequestsByNostrEventId(nostrEventId)
            .map { RelayUrlNormalizer.normalizeOrNull(it.relayURL)?.url ?: it.relayURL.trim() }
            .toSet()

        val missing = normalizedTargets.filterNot { it in existingRelays }
        if (missing.isEmpty()) return 0

        database.broadcastNostrEventRequestDao().insert(
            missing.map { relayUrl ->
                BroadcastNostrEventRequest(
                    nostrEventId = nostrEventId,
                    unsignedNostrEventId = unsignedNostrEventId,
                    relayURL = relayUrl,
                )
            }
        )
        return missing.size
    }

    /**
     * Opens every gift wrap addressed to [activeKeyPair] that the device stored and could
     * not open at the time -- because another identity fetched it, or because this one
     * held no key yet. Phase 6 of docs/multiple-profiles.md.
     *
     * [storeNostrEvent] never indexes an event it already holds, so a wrap that arrived
     * under the wrong key would otherwise stay closed for good: the live subscription
     * re-receives it, the DAO sees a known id, and returns. This runs the wrap through
     * [indexNostrEvent] again, under the right key, one transaction per wrap so that a
     * wrap that cannot be opened rolls back its own changes and the next is still tried.
     * One pass: wraps do not depend on one another, so a wrap that cannot be opened now
     * will not be helped by opening its neighbours.
     *
     * @return how many were opened.
     */
    open suspend fun reopenInbox(
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): Int {
        if (activeKeyPair.privKey == null) return 0
        val me = activeKeyPair.pubKey.toHex()
        val unopened = database.giftWrapMessageDao().getUnopenedAddressedTo(me)
        if (unopened.isEmpty()) return 0
        logger.i("Reopening ${unopened.size} gift wrap(s) addressed to $me")

        var opened = 0
        for (wrap in unopened) {
            val nostrEvent = database.nostrEventDao().getNostrEventById(wrap.nostrEventId) ?: continue
            val relayURL = database.nostrEventRelayDao().getRelayUrls(nostrEvent.id).firstOrNull()
                ?: Relays.DefaultDMRelayList.first().url
            var wrapSucceeded = false
            try {
                try {
                    reopenGiftWrap(
                        nostrEvent = nostrEvent,
                        relayURL = relayURL,
                        activeKeyPair = activeKeyPair,
                        preOpened = null,
                        hostKeySeed = hostKeySeed,
                        signer = signer,
                    )
                    wrapSucceeded = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (e: Throwable) {
                    logger.w("Gift wrap ${wrap.id} could not be opened on the second try", e)
                }
            } finally {
                // Finalize this wrap's monotonic state-epoch commit/rollback BEFORE the next wrap's
                // independent transaction begins (and even on CancellationException) so consecutive
                // wraps never reuse one epoch and cancellation never strands [C, C+1] (H3).
                withContext(NonCancellable) {
                    database.flushPendingStateEpochCommit()
                }
            }
            if (wrapSucceeded && database.giftWrapSealDao().countForMessage(wrap.id) > 0) opened++
        }
        logger.i("Reopened $opened of ${unopened.size} gift wrap(s) for $me")
        return opened
    }

    private suspend inline fun <T> runWithMarmotStateTransition(
        eventKind: Int,
        crossinline block: suspend () -> T,
    ): T {
        val engine = database.marmotEngine
        if (!engine.isActive) return block()
        val touchesMarmot = eventKind == GroupEvent.KIND ||
            eventKind == GiftWrapEvent.KIND ||
            eventKind == WelcomeEvent.KIND
        if (!touchesMarmot) return block()
        engine.ensureRestored()
        return engine.withStateTransition { block() }
    }

    /** One wrap, indexed again, in a transaction of its own; see [reopenInbox]. */
    suspend fun reopenGiftWrap(nostrEvent: NostrEvent, relayURL: String, activeKeyPair: KeyPair) {
        reopenGiftWrap(
            nostrEvent = nostrEvent,
            relayURL = relayURL,
            activeKeyPair = activeKeyPair,
            preOpened = null,
            hostKeySeed = null,
            signer = null,
        )
    }

    /** Remote-signer-safe overload of [reopenGiftWrap] accepting a wrap decrypted outside the transaction. */
    suspend fun reopenGiftWrap(
        nostrEvent: NostrEvent,
        relayURL: String,
        activeKeyPair: KeyPair,
        preOpened: PreOpenedGiftWrap?,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ) = runWithMarmotStateTransition(GiftWrapEvent.KIND) {
        reopenGiftWrapTx(
            nostrEvent = nostrEvent,
            relayURL = relayURL,
            activeKeyPair = activeKeyPair,
            preOpened = preOpened,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )
    }

    @Transaction
    open suspend fun reopenGiftWrapTx(
        nostrEvent: NostrEvent,
        relayURL: String,
        activeKeyPair: KeyPair,
        preOpened: PreOpenedGiftWrap?,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ) {
        indexNostrEvent(
            nostrEvent = nostrEvent,
            relayURL = relayURL,
            synchronizationRelayURLs = listOf(relayURL),
            level = 0,
            activeKeyPair = activeKeyPair,
            preOpened = preOpened,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )
    }

    suspend fun storeNostrEvent(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair
    ) {
        storeNostrEvent(
            nostrEvent = nostrEvent,
            relayURL = relayURL,
            synchronizationRelayURLs = synchronizationRelayURLs,
            level = level,
            activeKeyPair = activeKeyPair,
            preOpened = null,
            hostKeySeed = null,
            signer = null,
        )
    }

    /**
     * Remote-signer-safe overload of [storeNostrEvent]. When [preOpened] is supplied, the
     * gift wrap was already unsealed outside the SQLite transaction via NIP-46, so no network
     * or user-approval wait happens while holding the DB write lock.
     */
    suspend fun storeNostrEvent(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair,
        preOpened: PreOpenedGiftWrap?,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ): PendingMarmotDirectMessage? = runWithMarmotStateTransition(nostrEvent.kind) {
        storeNostrEventTx(
            nostrEvent = nostrEvent,
            relayURL = relayURL,
            synchronizationRelayURLs = synchronizationRelayURLs,
            level = level,
            activeKeyPair = activeKeyPair,
            preOpened = preOpened,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )
    }

    @Transaction
    open suspend fun storeNostrEventTx(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair,
        preOpened: PreOpenedGiftWrap?,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ): PendingMarmotDirectMessage? = storeNostrEventInternal(
        nostrEvent = nostrEvent,
        relayURL = relayURL,
        synchronizationRelayURLs = synchronizationRelayURLs,
        level = level,
        activeKeyPair = activeKeyPair,
        preOpened = preOpened,
        hostKeySeed = hostKeySeed,
        signer = signer,
    ).pendingDirectMessage

    /**
     * Same transactional store as [storeNostrEvent], also returning any deferred remote
     * direct messages unlocked by auto-replaying out-of-order events after an epoch advance.
     */
    suspend fun storeNostrEventWithOutcome(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair,
        preOpened: PreOpenedGiftWrap?,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ): StoreNostrEventOutcome = runWithMarmotStateTransition(nostrEvent.kind) {
        storeNostrEventWithOutcomeTx(
            nostrEvent = nostrEvent,
            relayURL = relayURL,
            synchronizationRelayURLs = synchronizationRelayURLs,
            level = level,
            activeKeyPair = activeKeyPair,
            preOpened = preOpened,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )
    }

    @Transaction
    open suspend fun storeNostrEventWithOutcomeTx(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair,
        preOpened: PreOpenedGiftWrap?,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ): StoreNostrEventOutcome = storeNostrEventInternal(
        nostrEvent = nostrEvent,
        relayURL = relayURL,
        synchronizationRelayURLs = synchronizationRelayURLs,
        level = level,
        activeKeyPair = activeKeyPair,
        preOpened = preOpened,
        hostKeySeed = hostKeySeed,
        signer = signer,
    )

    private suspend fun recordMeshArrival(nostrEventId: String, peerId: String) {
        database.nostrEventArrivalDao().insert(
            mobi.giza.compose.database.model.NostrEventArrival(
                nostrEventId = nostrEventId,
                transport = mobi.giza.compose.database.model.NostrEventArrival.MESH,
                peerId = peerId,
                arrivedAt = kotlin.time.Clock.System.now(),
            )
        )
    }

    private suspend fun storeNostrEventInternal(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair,
        preOpened: PreOpenedGiftWrap?,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ): StoreNostrEventOutcome {
        // A wrap to a group whose mail this device reads goes to the group's own pipeline,
        // and leaves no NostrEvent or GiftWrapMessage row: the personal inbox is built around
        // one identity (docs/group-threshold-ecdh.md, D9).
        if (nostrEvent.kind == GiftWrapEvent.KIND) {
            val secret = hostKeySeed ?: activeKeyPair.privKey
            if (secret != null && GroupDmReceiver.receive(database, nostrEvent.toEvent(), activeKeyPair.pubKey.toHex(), secret)) {
                return StoreNostrEventOutcome()
            }
        }

        // A wrap this device already opened, found expired and deleted: the relay may serve it for
        // up to two days more, and opening it again would only find it expired again
        // (docs/disappearing-messages.md, D6).
        if (nostrEvent.kind == GiftWrapEvent.KIND && database.disappearingDao().isTombstoned(nostrEvent.id)) {
            return StoreNostrEventOutcome()
        }

        val storedNostrEvent = database.nostrEventDao().getNostrEventById(nostrEvent.id)
        val meshPeer = mobi.giza.compose.mesh.carrier.MeshSource.peerOf(relayURL)

        if (storedNostrEvent == null) {
            // Add new nostr event
            logger.i("Store Nostr Event: id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind}")
            database.nostrEventDao().insert(nostrEvent)


        } else if (nostrEvent.createdAt > storedNostrEvent.createdAt) {
            // Update nostr event`
            logger.i("Update Nostr Event: id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind}")
            database.nostrEventDao().upsert(nostrEvent)
        } else if (preOpened != null) {
            // A previously unopened wrap was decrypted again after a signer recovered. The
            // stored event must be allowed through so the new seal and payload are persisted.
            logger.d("Reopening stored gift wrap ${nostrEvent.id} with newly decrypted content")
        } else {
            // Nothing else needs to be done
            val profile = database.profileDao().getProfileByPublicKey(nostrEvent.pubKey)
            if (profile?.createdAt == GENESIS_AT && nostrEvent.kind == MetadataEvent.KIND) {
                logger.i("This is a placeholder profile might need to get synced...: ${profile.publicKey}")
                // Setup the sync here...
            } else {
                // TODO: Check if event got indexed...
                // Already here from a relay: the mesh copy is still worth recording, so the line can
                // say it came over Bluetooth too (docs/bluetooth-mesh.md, D7).
                meshPeer?.let { recordMeshArrival(nostrEvent.id, it) }
                // Every relay that delivers a gift wrap, not only the first: whether a peer's
                // inbox carried it is what routing is judged by (docs/nip17-inbox-routing.md).
                if (meshPeer == null && nostrEvent.kind == GiftWrapEvent.KIND) {
                    database.nostrEventRelayDao().insertIfAbsent(NostrEventRelay(relayURL = relayURL, nostrEventId = nostrEvent.id))
                }
                return StoreNostrEventOutcome()
            }
        }

        if (meshPeer != null) {
            // Not a relay row: sync reads those as the relays an event is on, and the mesh is none.
            recordMeshArrival(nostrEvent.id, meshPeer)
        } else {
            database.nostrEventRelayDao().upsert(
                NostrEventRelay(
                    relayURL = relayURL,
                    nostrEventId = nostrEvent.id
                )
            )
        }

        followOutboxForInbox(nostrEvent, level, activeKeyPair)
        // Anyone's inbox, found or moved: their hint in every room is it now (Phase 4).
        if (nostrEvent.kind == DmRelayListEvent.KIND) {
            DmRelayRouting.inboxHintFor(database, nostrEvent.pubKey)?.let { hint ->
                database.participantDao().updateRelayHint(nostrEvent.pubKey, hint)
            }
        }
        // A peer's inbox, found or moved: what we sent them while it was unknown is owed there
        // (docs/nip17-inbox-routing.md, Phase 2).
        if (nostrEvent.kind == DmRelayListEvent.KIND && !nostrEvent.pubKey.equals(activeKeyPair.pubKey.toHex(), ignoreCase = true)) {
            val queued = InboxRedelivery.redeliver(database, nostrEvent.pubKey)
            if (queued > 0) logger.i("Queued $queued broadcast(s) to the inbox ${nostrEvent.pubKey.take(8)}… announced")
        }

        // Index nostrEvent
        logger.i("Index Nostr Event: ${nostrEvent.id}")
        return indexNostrEvent(
            nostrEvent = nostrEvent,
            relayURL = relayURL,
            synchronizationRelayURLs = synchronizationRelayURLs,
            level = level,
            activeKeyPair = activeKeyPair,
            preOpened = preOpened,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )
    }

    /**
     * A peer's outbox list (kind 10002), found at level 0, for a peer whose inbox we still lack:
     * ask the relays it says they write to for that inbox. One hop -- the requests are level 1 --
     * and never for ourselves, whose own lists the sign-in sync follows
     * (docs/nip17-inbox-routing.md, Phase 1).
     */
    private suspend fun followOutboxForInbox(nostrEvent: NostrEvent, level: Int, activeKeyPair: KeyPair) {
        if (nostrEvent.kind != AdvertisedRelayListEvent.KIND || level != 0) return
        val self = activeKeyPair.pubKey.toHex()
        if (nostrEvent.pubKey.equals(self, ignoreCase = true)) return
        val candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
            publicKey = nostrEvent.pubKey.lowercase(),
            kind = DmRelayListEvent.KIND,
        )
        if (!InboxDiscovery.needsLookup(candidates, nostrEvent.pubKey)) return
        val requests = InboxDiscovery.outboxRequests(nostrEvent.pubKey, nostrEvent.tags, ownerPublicKey = self)
        if (requests.isNotEmpty()) database.synchronizeNostrEventRequestDao().insertIfAbsent(requests)
    }

    private suspend fun queueMissingDmRelayListSync(
        participants: List<Participant>,
        userPublicKey: HexKey,
        relayURL: String,
        profilePublicKeysToSync: MutableMap<String, MutableSet<String>>,
    ) {
        participants
            .filter { !it.participantPublicKey.equals(userPublicKey, ignoreCase = true) }
            .forEach { participant ->
                val publicKey = participant.participantPublicKey
                val candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
                    publicKey = publicKey.lowercase(),
                    kind = DmRelayListEvent.KIND,
                )
                if (DmRelayRouting.extractVerifiedEvent(candidates, publicKey) == null) {
                    logger.w("We don't have a chatMessageRelayListEvent for the pubkey $publicKey")
                    profilePublicKeysToSync.getOrPut(relayURL) { mutableSetOf() }.add(publicKey)
                }
                // And wherever else they may have announced it, or announced a newer one: the
                // relay a wrap came in on holds a member's inbox only by chance
                // (docs/nip17-inbox-routing.md, Phase 1). One row a day per peer per relay.
                if (InboxDiscovery.needsLookup(candidates, publicKey)) {
                    database.synchronizeNostrEventRequestDao().insertIfAbsent(
                        InboxDiscovery.requests(
                            peers = listOf(publicKey),
                            hints = listOfNotNull(relayURL, participant.relayHint),
                            ownerPublicKey = userPublicKey,
                        )
                    )
                }
            }
    }

    private suspend fun indexNostrEvent(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair,
        preOpened: PreOpenedGiftWrap? = null,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): StoreNostrEventOutcome {
        var pendingDirectMessage: PendingMarmotDirectMessage? = null
        val recoveredDirectMessages = mutableListOf<PendingMarmotDirectMessage>()
        val profilePublicKeysToSync = mutableMapOf<String, MutableSet<String>>()
        val eventIdsToSync = mutableMapOf<String, MutableSet<String>>()

        // Gift wraps (kind:1059) and Marmot group events (kind:445) are signed by one-time random
        // ephemeral pubkeys, never by real user identities — skip placeholder Profile rows and
        // author profile/keypackage sync requests for them.
        if (nostrEvent.unsignedNostrEventId == null && nostrEvent.kind != GiftWrapEvent.KIND && nostrEvent.kind != GroupEvent.KIND) {
            // Find or create profile with the pubKey... if not found submit a sync request...
            val profile = database.profileDao().getProfileByPublicKey(nostrEvent.pubKey)

            if (profile == null) {
                val placeHolderProfile = Profile(
                    displayName = "LOADING...",
                    publicKey = nostrEvent.pubKey,
                    createdAt = GENESIS_AT,
                    nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                )
                database.profileDao().insertPlaceholderProfile(placeHolderProfile)
                if (profilePublicKeysToSync[relayURL] == null) {
                    profilePublicKeysToSync[relayURL] = mutableSetOf()
                }
                profilePublicKeysToSync[relayURL]?.add(nostrEvent.pubKey)
            } else if (profile.createdAt == GENESIS_AT && level == 0) {
                logger.i("This is a placeholder profile... that might need to get synced...: $profile")
                if (profilePublicKeysToSync[relayURL] == null) {
                    profilePublicKeysToSync[relayURL] = mutableSetOf()
                }
                profilePublicKeysToSync[relayURL]?.add(nostrEvent.pubKey)
            }
        } else if (nostrEvent.kind != GiftWrapEvent.KIND && nostrEvent.kind != GroupEvent.KIND) {
            logger.w("We somehow have an unsignedNostrEvent: id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind}")
        }

        // Index reposts first because they have the contained posts...
        nostrEvent.toRepostedRelationWithContainedPost()?.let { (repostedRelation, containedPost) ->
            // Find or create placeHolder note that is being reposted
            val repostedNostrEvent = database.nostrEventDao().getNostrEventById(repostedRelation.repostedNostrEventId)

            val repostedProfilePublicKey = if (repostedNostrEvent == null) {
                // Sync event...
                if (eventIdsToSync[relayURL] == null) {
                    eventIdsToSync[relayURL] = mutableSetOf()
                }
                eventIdsToSync[relayURL]?.add(repostedRelation.repostedNostrEventId)

                database.nostrEventDao().insert(
                    if (containedPost != null) {
                        NostrEvent(
                            id = containedPost.id,
                            content = containedPost.content,
                            createdAt = Instant.fromEpochSeconds(containedPost.createdAt),
                            pubKey = containedPost.pubKey,
                            sig = containedPost.sig,
                            kind = containedPost.kind,
                            tags = containedPost.tags
                        )
                    } else {
                        NostrEvent(
                            id = repostedRelation.repostedNostrEventId,
                            content = "Pending Sync",
                            createdAt = GENESIS_AT,
                            pubKey = nostrEvent.pubKey,
                            sig = "",
                            kind = nostrEvent.kind,
                            tags = emptyArray()
                        )
                    }
                )

                repostedRelation.repostedProfilePublicKey
            } else {
                repostedRelation.repostedProfilePublicKey ?: repostedNostrEvent.pubKey
            }

            val repostedProfile = repostedProfilePublicKey?.let { database.profileDao().getProfileByPublicKey(it) }

            if (repostedProfilePublicKey != null && repostedProfile == null) {
                database.profileDao().insertPlaceholderProfile(
                    Profile(
                        displayName = "LOADING...",
                        publicKey = repostedProfilePublicKey,
                        createdAt = GENESIS_AT,
                        nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                    )
                )
            }
            database.repostedRelationDao().upsert(
                repostedRelation.copy(
                    repostedProfilePublicKey = repostedProfilePublicKey
                )
            )
        }


        // Sync tagged events and authors...
        nostrEvent.tags.taggedEvents().take(4).forEach { taggedEvent -> // We only look at the first 3 tagged events...
            val taggedNostrEvent = database.nostrEventDao().getNostrEventById(taggedEvent.eventId)
            if (taggedNostrEvent == null) {
                database.nostrEventDao().insert(
                    NostrEvent(
                        id = taggedEvent.eventId,
                        content = "Pending Sync... ",
                        createdAt = GENESIS_AT,
                        pubKey = nostrEvent.pubKey,
                        sig = "",
                        kind = nostrEvent.kind,
                        tags = emptyArray()
                    )
                )

                val recommendRelayUrl = taggedEvent.relay?.url

                if (recommendRelayUrl != null) {
                    if (eventIdsToSync[recommendRelayUrl] == null) {
                        eventIdsToSync[recommendRelayUrl] = mutableSetOf()
                    }
                    eventIdsToSync[recommendRelayUrl]?.add(taggedEvent.eventId)
                } else {
                    if (eventIdsToSync[relayURL] == null) {
                        eventIdsToSync[relayURL] = mutableSetOf()
                    }
                    eventIdsToSync[relayURL]?.add(taggedEvent.eventId)

                }
            }

        }
        nostrEvent.tags.taggedUsers().take(5).forEach { taggedUser -> // 5 tagged users...
            val recommendedRelay = taggedUser.relayHint?.url

            val taggedProfile = database.profileDao().getProfileByPublicKey(taggedUser.pubKey)

            if (taggedProfile == null) {
                // Save a placeholder
                database.profileDao().insertPlaceholderProfile(
                    Profile(
                        displayName = "LOADING...",
                        publicKey = taggedUser.pubKey,
                        createdAt = GENESIS_AT,
                        nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                    )
                )
            }

            database.mentionDao().insert(
                Mention(
                    mentionedPublicKey = taggedUser.pubKey,
                    mentioningNostrEventId = nostrEvent.id,
                    relayUrl = taggedUser.relayHint?.url
                )
            )
            if (recommendedRelay != null) {
                if (profilePublicKeysToSync[recommendedRelay] == null) {
                    profilePublicKeysToSync[recommendedRelay] = mutableSetOf()
                }
                profilePublicKeysToSync[recommendedRelay]?.add(taggedUser.pubKey)
            } else {
                if (profilePublicKeysToSync[relayURL] == null) {
                    profilePublicKeysToSync[relayURL] = mutableSetOf()
                }
                profilePublicKeysToSync[relayURL]?.add(
                    taggedUser.pubKey
                )
            }
        }

        nostrEvent.toProfile()?.let { profile ->
            logger.d("Profile: $profile")
            database.profileDao().upsert(profile)
        }

        // MLSGroupEvent handling...
        nostrEvent.toKeyPackageEvent()?.let { keyPackageEvent ->
            logger.d("KeyPackageEvent: id=${keyPackageEvent.id.take(8)}… pubKey=${keyPackageEvent.pubKey.take(8)}…")

            // Checked before it is stored, because nothing downstream checks it:
            // the invite decodes the bytes and adds the leaf, and until this line
            // a package with the wrong tags, a signature that does not verify, a
            // lifetime already over or -- on the current profile -- an identity
            // proof that does not bind the leaf to its account was stored like any
            // other and failed at addMember, or worse, did not. The validator is
            // the one a conformant peer runs on ours, so what it refuses here is
            // what they would refuse there.
            if (!KeyPackageUtils.isCryptographicallyValid(keyPackageEvent)) {
                logger.w("KeyPackage ${keyPackageEvent.id} from ${keyPackageEvent.pubKey} failed validation, not stored")
                return@let
            }

            // Stored bare, whichever way it was published. A current-profile
            // kind:30443 frames its KeyPackage in an MLSMessage; a legacy one does
            // not; MlsGroup.proposeAdd reads only the bare form. Unframing once
            // here is what lets every consumer of this row stay as it is.
            val keyPackageBytes = KeyPackageUtils.decodeKeyPackage(
                Base64.decode(source = keyPackageEvent.keyPackageBase64())
            ).toTlsBytes()

            if (database.profileDao().getProfileByPublicKey(keyPackageEvent.pubKey) == null) {
                logger.d("Skipping KeyPackage index for ${keyPackageEvent.pubKey.take(8)}…: Profile not yet created")
                return@let
            }

            database.marmotKeyPackageDao().upsert(
                MarmotKeyPackage(
                    id = keyPackageEvent.id,
                    publicKey = keyPackageEvent.pubKey,
                    tlsEncodedMarmotKeyPackage = keyPackageBytes,
                    profile = if (keyPackageEvent.isCurrentProfile()) MarmotProfile.CURRENT.wireName else MarmotProfile.LEGACY.wireName,
                    createdAt = Instant.fromEpochSeconds(keyPackageEvent.createdAt)
                )
            )
        }
        nostrEvent.toGroupEvent(
            userPublicKey = activeKeyPair.pubKey.toHex()
        )?.let { groupEvent ->
            logger.d("groupEvent: id=${groupEvent.id.take(8)}… group=${groupEvent.groupId()?.take(8)}…")

            // The `h` tag is the room's address, which on the current profile is not
            // its id; the routing table says which room, and a room with no row is
            // addressed by its own id. See MarmotRouting.
            groupEvent.groupId()?.let { routingId ->
                val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(routingId)
                val outcome = indexMarmotGroupEvent(
                    groupEvent = groupEvent,
                    chatRoomId = chatRoomId,
                    activeKeyPair = activeKeyPair,
                    hostKeySeed = hostKeySeed,
                    signer = signer,
                )
                pendingDirectMessage = outcome.pendingDirectMessage
                if (outcome.epochAdvanced) {
                    recoveredDirectMessages.addAll(
                        autoReplayUnresolvedMarmotGroupEventsInternal(
                            chatRoomId = chatRoomId,
                            activeKeyPair = activeKeyPair,
                            hostKeySeed = hostKeySeed,
                            signer = signer,
                        )
                    )
                }
            }
        }

        nostrEvent.toGiftWrapMessageWithReceiverPTag()?.let { giftWrapMessage ->
            logger.d("giftWrapMessage: id=${giftWrapMessage.id.take(8)}…")
            val giftWrapReceiverProfile = database.profileDao().getProfileByPublicKey(giftWrapMessage.receiverPublicKey)

            if (giftWrapReceiverProfile == null) {
                // Save a placeholder
                database.profileDao().insertPlaceholderProfile(
                    Profile(
                        displayName = "LOADING...",
                        publicKey = giftWrapMessage.receiverPublicKey,
                        createdAt = GENESIS_AT,
                        nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                    )
                )

                val recommendRelayUrl = giftWrapMessage.receiverRelayHit

                if (recommendRelayUrl != null) {
                    if (profilePublicKeysToSync[recommendRelayUrl] == null) {
                        profilePublicKeysToSync[recommendRelayUrl] = mutableSetOf()
                    }
                    profilePublicKeysToSync[recommendRelayUrl]?.add(giftWrapMessage.receiverPublicKey)
                } else {
                    if (profilePublicKeysToSync[relayURL] == null) {
                        profilePublicKeysToSync[relayURL] = mutableSetOf()
                    }
                    profilePublicKeysToSync[relayURL]?.add(
                        giftWrapMessage.receiverPublicKey
                    )
                }
            }


            database.giftWrapMessageDao().upsert(
                giftWrapMessage
            )

            if (!giftWrapMessage.isAddressedTo(activeKeyPair)) {
                // Undecryptable by design rather than by failure, so keep the event and
                // the wrap we just stored and stop here. Throwing would roll the whole
                // transaction back and lose both.
                logger.d("GiftWrap ${nostrEvent.id} is addressed to ${giftWrapMessage.receiverPublicKey}, nothing to index")

                return@let
            }

            val preOpenedForThisWrap = preOpened?.takeIf { it.giftWrapMessageId == giftWrapMessage.id }

            if (activeKeyPair.privKey == null && preOpenedForThisWrap == null) {
                // Addressed to us, and we cannot open it now (either a read-only identity, or
                // a remote signer that was offline / rejected). Keep the event and the wrap;
                // `reopenInbox` can open it later.
                logger.d("GiftWrap ${nostrEvent.id} is addressed to us, but cannot be opened right now")

                return@let
            }

            val giftWrapSeal = preOpenedForThisWrap?.seal ?: giftWrapMessage.decryptGiftWrapSeal(activeKeyPair)
            giftWrapSeal.let { giftWrapSeal ->
                if (giftWrapSeal == null) {
                    throw GiftWrapUnsealException("Failed to unseal ${nostrEvent.id} from the giftWrap")
                } else {
                    database.giftWrapSealDao().upsert(
                        giftWrapSeal
                    )

                    val decryptedGiftWrapPayload = preOpenedForThisWrap?.payload
                        ?: giftWrapSeal.decryptGiftWrapPayload(activeKeyPair.privKey!!)
                    decryptedGiftWrapPayload.let { decryptedGiftWrapPayload ->
                        if (decryptedGiftWrapPayload == null) {
                            throw GiftWrapSealDecryptionException(
                                "Failed to decrypt sealed ${giftWrapSeal.id} payload"
                            )
                        } else {
                            if (giftWrapSeal.publicKey.lowercase() != decryptedGiftWrapPayload.publicKey.lowercase()) {
                                val giftWrapImpersonation =
                                    GiftWrapImpersonationException(
                                        "Seal pubkey (${giftWrapSeal.publicKey}) and payload pubkey (${decryptedGiftWrapPayload.publicKey}) needs to be the same for the giftWrap ${nostrEvent.id}"
                                    )
                                logger.e("Impersonation", giftWrapImpersonation)
                                throw giftWrapImpersonation // Once this is thrown the database transaction fails and nothing gets saved to the DB...
                            }

                            // NIP-40: a message already past its expiry is ignored -- not filed,
                            // not notified, not handed to a ceremony. It can arrive because its
                            // wrap outlives it on the relay by design, and because re-syncs happen
                            // (docs/disappearing-messages.md, D6).
                            val rumorExpiry = decryptedGiftWrapPayload.expiresAt
                            if (rumorExpiry != null && rumorExpiry <= Clock.System.now()) {
                                DisappearingMessageSweeper.dropOnArrival(
                                    database, nostrEvent.id, nostrEvent.tags, nostrEvent.createdAt.epochSeconds, rumorExpiry,
                                )
                                return@let
                            }

                            // A WebRTC offer or answer for a file's torrent, in the stored fallback
                            // wrap: never filed as a message. The seal check above makes
                            // `publicKey` its author; the transfer engine answers it outside this
                            // transaction, and the wrap is dropped as an expired one is, so a
                            // re-sync does not open it again (docs/p2p-media-webtorrent.md, D4).
                            if (decryptedGiftWrapPayload.kind == mobi.giza.compose.nostr.media.PeerSignals.KIND) {
                                mobi.giza.compose.nostr.media.PeerSignals.decode(decryptedGiftWrapPayload.content)?.let { signal ->
                                    mobi.giza.compose.nostr.media.PeerSignalInbox.offerOpened(
                                        recipient = activeKeyPair.pubKey.toHexKey(),
                                        signal = mobi.giza.compose.nostr.media.PeerSignalWraps.Opened(
                                            decryptedGiftWrapPayload.publicKey.lowercase(), signal, decryptedGiftWrapPayload.createdAt.epochSeconds,
                                        ),
                                    )
                                }
                                DisappearingMessageSweeper.dropOnArrival(
                                    database, nostrEvent.id, nostrEvent.tags, nostrEvent.createdAt.epochSeconds,
                                    rumorExpiry ?: (Clock.System.now() + mobi.giza.compose.nostr.media.PeerSignals.LIFETIME_SECONDS.seconds),
                                )
                                return@let
                            }

                            // A note to self whose deletion reached this device first, as a restore
                            // or a slow relay can arrange: never filed, and its wrap remembered so
                            // no later sync opens it either (docs/notes-to-self.md, D8).
                            if (isDeletedNoteToSelf(decryptedGiftWrapPayload, activeKeyPair)) {
                                database.disappearingDao().dropOnArrival(
                                    nostrEvent.id,
                                    dropAfter = NotesToSelfDeletion.REMEMBERED_UNTIL,
                                    tombstoneUntil = NotesToSelfDeletion.REMEMBERED_UNTIL,
                                )
                                return@let
                            }

                            database.giftWrapPayloadDao().upsert(
                                decryptedGiftWrapPayload
                            )
                            // The wrap is deleted with what it carried, and not before (Phase 4).
                            database.disappearingDao().linkWrap(giftWrapMessage.id, decryptedGiftWrapPayload.id, rumorExpiry)

                            // A message from the seal's author that cites one of ours shows they
                            // have it (docs/delivery-receipts.md, D4). The seal check above is what
                            // makes `publicKey` theirs.
                            mobi.giza.compose.managers.DeliveryEvidence.record(
                                database = database,
                                chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                                senderPublicKey = decryptedGiftWrapPayload.publicKey,
                                tags = decryptedGiftWrapPayload.tags,
                                evidenceEventId = decryptedGiftWrapPayload.id,
                                kind = decryptedGiftWrapPayload.kind,
                            )

                            // A file message (kind 15) is filed as a written one is, room and all: it
                            // can be the first thing a conversation carries (docs/p2p-media-webtorrent.md, Phase 8).
                            if (decryptedGiftWrapPayload.kind == ChatMessageEvent.KIND || decryptedGiftWrapPayload.kind == FILE_MESSAGE_KIND) {
                                logger.d("chatMessageEvent: id=${decryptedGiftWrapPayload.id.take(8)}… kind=${decryptedGiftWrapPayload.kind}")
                                // Handle normal nip-17 messages...
                                val localChatRoom = database.chatRoomDao().findChatRoomById(
                                    decryptedGiftWrapPayload.chatRoomId
                                )

                                if (localChatRoom == null) {
                                    val userPublicKey = activeKeyPair.pubKey.toHex()
                                    database.chatRoomDao().upsert(
                                        ChatRoom(
                                            id = decryptedGiftWrapPayload.chatRoomId,
                                            userPublicKey = userPublicKey,
                                            subject = decryptedGiftWrapPayload.parseSubject(),
                                            description = null,
                                            createdAt = decryptedGiftWrapPayload.createdAt,
                                            initialGiftWrapPayloadId = decryptedGiftWrapPayload.id,
                                            mlsGroupState = null
                                        )
                                    )

                                    // Add participants...
                                    val participants = decryptedGiftWrapPayload.participantPTags().map {
                                        // Their inbox, else the sender's hint; never the relay this
                                        // wrap came in on (docs/nip17-inbox-routing.md, Phase 4).
                                        Participant(
                                            participantPublicKey = it.pubKey,
                                            chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                                            relayHint = DmRelayRouting.inboxHintFor(database, it.pubKey) ?: it.relayHint?.url
                                        )
                                    }

                                    // Sync missing participant profiles...
                                    participants.forEach { participant ->
                                        val giftWrapParticipantProfile =
                                            database.profileDao()
                                                .getProfileByPublicKey(participant.participantPublicKey)

                                        if (giftWrapParticipantProfile == null) {
                                            // Save a placeholder
                                            database.profileDao().insertPlaceholderProfile(
                                                Profile(
                                                    displayName = "LOADING...",
                                                    publicKey = participant.participantPublicKey,
                                                    createdAt = GENESIS_AT,
                                                    nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                                                )
                                            )

                                            val recommendRelayUrl =
                                                giftWrapMessage.receiverRelayHit

                                            if (recommendRelayUrl != null) {
                                                if (profilePublicKeysToSync[recommendRelayUrl] == null) {
                                                    profilePublicKeysToSync[recommendRelayUrl] =
                                                        mutableSetOf()
                                                }
                                                profilePublicKeysToSync[recommendRelayUrl]?.add(
                                                    participant.participantPublicKey
                                                )
                                            } else {
                                                if (profilePublicKeysToSync[relayURL] == null) {
                                                    profilePublicKeysToSync[relayURL] =
                                                        mutableSetOf()
                                                }
                                                profilePublicKeysToSync[relayURL]?.add(
                                                    participant.participantPublicKey
                                                )
                                            }
                                        }
                                    }

                                    database.participantDao().upsert(
                                        participants
                                    )

                                    queueMissingDmRelayListSync(
                                        participants = participants,
                                        userPublicKey = userPublicKey,
                                        relayURL = relayURL,
                                        profilePublicKeysToSync = profilePublicKeysToSync,
                                    )
                                    mobi.giza.compose.managers.ChatReactionManager.replayStoredNip17Reactions(
                                        database = database,
                                        chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                                    )
                                } else {
                                    decryptedGiftWrapPayload.parseSubject()?.let { subject ->
                                        logger.d("Updated room subject (len=${subject.length})")
                                        database.chatRoomDao().upsert(
                                            localChatRoom.chatRoom.copy(
                                                subject = subject,
                                                updatedAt = decryptedGiftWrapPayload.createdAt
                                            )
                                        )
                                    }
                                }

                                // The room exists either way by here, so file the
                                // message itself. Without this the whole branch only
                                // ever built rooms: the payload was decrypted, stored
                                // and dropped, and the feed reads ChatMessage.
                                database.withWriteTransaction {
                                    recordFileMessageAttachment(decryptedGiftWrapPayload)
                                    persistInboundChatMessage(
                                        decryptedGiftWrapPayload = decryptedGiftWrapPayload,
                                        activeKeyPair = activeKeyPair,
                                        wrapEventId = nostrEvent.id,
                                    )
                                }

                            } else if (decryptedGiftWrapPayload.kind == WelcomeEvent.KIND) {

                                val welcomeEvent = WelcomeEvent(
                                    id = decryptedGiftWrapPayload.id, // TODO: Need the ID as string in decryptedGiftWrapPayload...
                                    pubKey = decryptedGiftWrapPayload.publicKey,
                                    content = decryptedGiftWrapPayload.content,
                                    createdAt = decryptedGiftWrapPayload.createdAt.epochSeconds,
                                    tags = decryptedGiftWrapPayload.tags,
                                    sig = ""
                                )
                                logger.d("welcomeEvent: id=${welcomeEvent.id.take(8)}…")
                                if (database.marmotEngine.manager?.deviceGroups?.isReservedForLink(welcomeEvent.keyPackageEventId()) == true) {
                                    logger.w("Refusing to index a reserved device-link Welcome as an ordinary room")
                                    return StoreNostrEventOutcome()
                                }

                                val welcomeBytes = Base64.decode(
                                    welcomeEvent.welcomeBase64()
                                )

                                // The Welcome names the KeyPackage it was encrypted to;
                                // the `e` tag names the one the inviter thinks it used.
                                // The first is the authority and the second a hint that
                                // an inviter working from a cached copy gets wrong, so
                                // the refs are tried first and the tag only when they
                                // name nothing of ours -- see WelcomeBundleMatch.
                                val userPublicKeyHex = activeKeyPair.pubKey.toHex()
                                val keyPackageEventId = welcomeEvent.keyPackageEventId()
                                val marmotKeyPackageBundle = WelcomeBundleMatch.select(
                                    welcomeBytes = welcomeBytes,
                                    candidates = database.marmotKeyPackageBundleDao()
                                        .getAllMarmotKeyPackageBundles(userPublicKeyHex),
                                    keyPackageBytesOf = { it.tlsEncodedMarmotKeyPackage },
                                ) ?: keyPackageEventId?.let { eventId ->
                                    logger.d("keyPackageEventId: $eventId")
                                    database.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(eventId)
                                        ?.takeIf { it.publicKey.equals(userPublicKeyHex, ignoreCase = true) }
                                }
                                if (marmotKeyPackageBundle == null) {
                                    // A Welcome encrypted to another device's KeyPackage (or to a
                                    // wiped install) is legitimately unreadable here; return cleanly
                                    // so the wrap/seal commit stays intact and reconnect never loops.
                                    logger.w("Ignoring Welcome ${welcomeEvent.id.take(8)}…: no local MarmotKeyPackageBundle matches (likely addressed to another device)")
                                } else {
                                    logger.d("marmotKeyPackageBundle: id=${marmotKeyPackageBundle.id.take(8)}… profile=${marmotKeyPackageBundle.profileOrLegacy.wireName}")

                                    val initPrivateKey = marmotKeyPackageBundle.ncryptsecInitPrivateKey.hexToByteArray()
                                    val signaturePrivateKey = marmotKeyPackageBundle.ncryptsecSignaturePrivateKey.hexToByteArray()
                                    val encryptionPrivateKey = marmotKeyPackageBundle.ncryptsecEncryptionPrivateKey.hexToByteArray()

                                    val group = MlsGroup.processWelcome(
                                        welcomeBytes,
                                        bundle = KeyPackageBundle(
                                            keyPackage = KeyPackageUtils.decodeKeyPackage(
                                                marmotKeyPackageBundle.tlsEncodedMarmotKeyPackage
                                            ),
                                            initPrivateKey = initPrivateKey,
                                            signaturePrivateKey = signaturePrivateKey,
                                            encryptionPrivateKey = encryptionPrivateKey
                                        ),
                                        policy = MarmotGroupPolicy,
                                    )
                                    logger.d("Group: epoch=${group.epoch}")

                                    // The room's address, from whichever profile the group
                                    // is on: the routing component for a current-profile
                                    // group, the 0xF2EE extension for a legacy one. A group
                                    // with neither is not a Marmot group and there is no
                                    // room to make of it. The room's *id* is what the group
                                    // says it is -- the address, unless its description names
                                    // the room, as a current-profile room this app created
                                    // does. See MarmotRoomIdentity and MarmotRouting.
                                    val routingId = group.routingId().takeIf { group.currentNostrGroupId() != null }
                                        ?: throw MarmotMissingNostrGroupDataExtension("Didn't find group data for epoch ${group.epoch}")
                                    val nostrGroupId = group.roomId()

                                    logger.d("nostrGroupId: $nostrGroupId")

                                    val localChatRoom = database.chatRoomDao().findChatRoomById(
                                        nostrGroupId
                                    )

                                    // A confederation has no room of its own (docs/confederation-room-removal.md,
                                    // D11): a welcome under its id, from a build that still makes one, is
                                    // refused and never joined. Runs with the flag off, as every refusal does.
                                    val confederationsId = ConfederationFormation.isConfederation(database, nostrGroupId)
                                    if (confederationsId) {
                                        logger.w("Refusing a welcome to ${nostrGroupId.take(12)}: it is a confederation's id, and a confederation has no room")
                                    }

                                    // A room another of this device's profiles holds, deleted or not:
                                    // `ChatRoom` is keyed by the group id, so letting a second local
                                    // member in would overwrite the holder's row and MLS state with the
                                    // joiner's. Refused out loud, in the holder's room, until the
                                    // membership row (docs/two-profiles-in-one-group.md, slice 0). A
                                    // deleted room is still the holder's row, and the upsert below
                                    // would take it over, history and all.
                                    val heldByAnother = (localChatRoom?.chatRoom
                                        ?: database.chatRoomDao().getChatRoomByIdIncludingDeleted(nostrGroupId))
                                        ?.takeIf { !it.userPublicKey.equals(activeKeyPair.pubKey.toHex(), ignoreCase = true) }

                                    if (heldByAnother != null && !confederationsId) {
                                        refuseWelcomeForOtherProfile(
                                            chatRoomId = nostrGroupId,
                                            holderPublicKey = heldByAnother.userPublicKey,
                                            inviteePublicKey = activeKeyPair.pubKey.toHex(),
                                            inviterPublicKey = decryptedGiftWrapPayload.publicKey,
                                        )
                                    // A room this device holds already ignores a welcome.
                                    } else if (localChatRoom == null && !confederationsId) {
                                        logger.d("processWelcome: welcomeBytes=${welcomeBytes.size}B profile=${if (group.currentGroupState() != null) "current" else "legacy"} epoch=${group.epoch}")


                                        // TODO: Save the chat room We can now s
                                        val userPublicKey = activeKeyPair.pubKey.toHex()
                                        database.chatRoomDao().upsert(
                                            ChatRoom(
                                                id = nostrGroupId,
                                                userPublicKey = userPublicKey,
                                                // Bare, as a room this device makes is, whoever
                                                // made this one: an older Giza wrote `&name`, a
                                                // Bennu peer `#name`, another client a bare name.
                                                // The braces are drawn, never stored, and the
                                                // group's own state keeps what its creator wrote.
                                                // docs/group-name-braces.md, D4.
                                                subject = group.roomName()?.let(MarmotGroupName::bare),
                                                description = group.roomDescription(),
                                                initialGiftWrapPayloadId = decryptedGiftWrapPayload.id,
                                                createdAt = decryptedGiftWrapPayload.createdAt,
                                                // The Welcome's own `created_at`, which the
                                                // inviter stamps as it mints the Welcome out of
                                                // the Add commit that made us a member. That
                                                // commit is what created the epoch we are joining
                                                // at, so it is the group's clock on when this
                                                // room's history stops being ours to read. See
                                                // ChatRoom.predatesMembership.
                                                joinedGroupAt = decryptedGiftWrapPayload.createdAt,
                                                mlsGroupState = group.saveState().encodeTls().toHex(),
                                            )
                                        )

                                        database.marmotRoutingDao().upsert(
                                            MarmotRouting(routingId = routingId, chatRoomId = nostrGroupId)
                                        )

                                        database.marmotKeyPackageBundleDao().upsert(
                                            marmotKeyPackageBundle.copy(
                                                consumed = true
                                            )
                                        )

                                        val normalizedRelayUrl = NormalizedRelayUrl(relayURL)

                                        val participants = Participant.fromMlsGroup(
                                            mlsGroup = group,
                                            nostrGroupId = nostrGroupId,
                                            relayHint = normalizedRelayUrl.url
                                        )

                                        logger.d("Participants: $participants")
                                        // Sync missing participant profiles...
                                        participants.forEach { participant ->
                                            val giftWrapParticipantProfile = database.profileDao().getProfileByPublicKey(participant.participantPublicKey)

                                            // A placeholder row is not a profile -- it is the
                                            // "LOADING..." name waiting on a kind:0 -- so a member we
                                            // already have one for (seen in another room, say) needs
                                            // asking about just as much as one we have never seen.
                                            // Only a resolved profile takes this member off the list.
                                            if (giftWrapParticipantProfile == null || giftWrapParticipantProfile.createdAt == GENESIS_AT) {
                                                if (giftWrapParticipantProfile == null) {
                                                    // Save a placeholder
                                                    database.profileDao().insertPlaceholderProfile(
                                                        Profile(
                                                            displayName = "LOADING...",
                                                            publicKey = participant.participantPublicKey,
                                                            createdAt = GENESIS_AT,
                                                            nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                                                        )
                                                    )
                                                }

                                                val recommendRelayUrl = giftWrapMessage.receiverRelayHit

                                                if (recommendRelayUrl != null) {
                                                    if (profilePublicKeysToSync[recommendRelayUrl] == null) {
                                                        profilePublicKeysToSync[recommendRelayUrl] = mutableSetOf()
                                                    }
                                                    profilePublicKeysToSync[recommendRelayUrl]?.add(participant.participantPublicKey)
                                                } else {
                                                    if (profilePublicKeysToSync[relayURL] == null) {
                                                        profilePublicKeysToSync[relayURL] = mutableSetOf()
                                                    }
                                                    profilePublicKeysToSync[relayURL]?.add(
                                                        participant.participantPublicKey
                                                    )
                                                }
                                            }
                                        }

                                        database.participantDao().upsert(
                                            participants
                                        )

                                        // The admins, from the group context this device
                                        // was welcomed into. Without it a joiner's rows
                                        // flagged nobody until some later commit arrived,
                                        // which in a robust group's admin room may be
                                        // never -- docs/robust-group-admins.md, Phase 2.
                                        AdminFlags.reconcile(
                                            database = database,
                                            chatRoomId = nostrGroupId,
                                            mlsGroup = group,
                                        )

                                        // Save ChatRoom Relays...
                                        queueMissingDmRelayListSync(
                                            participants = participants,
                                            userPublicKey = userPublicKey,
                                            relayURL = relayURL,
                                            profilePublicKeysToSync = profilePublicKeysToSync,
                                        )

                                        // The room arrives already knowing what it
                                        // signs with, if this device was in the
                                        // ceremony. The state was signed in the NIP-17
                                        // room the ceremony ran in, before this room
                                        // existed to hold it, so joining is the first
                                        // moment there is a row to file it against --
                                        // see `GroupKeyStateManager.adopt`.
                                        //
                                        // Nothing for a member who was not in the
                                        // ceremony: they hold no signed state and no
                                        // share either, so there is nothing for them to
                                        // pick the wrong one of.
                                        GroupKeyStateManager.adopt(
                                            database = database,
                                            chatRoomId = nostrGroupId
                                        )

                                        val joinedState = group.currentGroupState()
                                        val ownLeaf = group.members().firstOrNull { it.first == group.leafIndex }?.second
                                        if (joinedState != null &&
                                            joinedState.isCurrentProfile &&
                                            !joinedState.isDisbanded &&
                                            ownLeaf != null &&
                                            !AccountDevicesV1.advertised(ownLeaf.extensions).containsAll(GIZA_ORDINARY_SUPPORTED_COMPONENTS)
                                        ) {
                                            database.marmotEngine.rearmLeafCapabilityRefreshOnRoomJoin(userPublicKey)
                                        }

                                        // Where is the decoded welcome message...
                                        // TODO: Sync GroupEvents/Messages...
//                                    database.chatMessageDao().upsert(
//                                        ChatMessage(
//                                            giftWrapPayloadId = decryptedGiftWrapPayload.id,
//                                            senderPublicKey = decryptedGiftWrapPayload.publicKey,
//                                            isUserMessage = activeKeyPair.pubKey.toHex() == decryptedGiftWrapPayload.publicKey,
//                                            chatRoomId = nostrGroupId,
//                                            createdAt = decryptedGiftWrapPayload.createdAt,
//                                            content = "Coming soon.", // TODO: Figure out what to do here...
//                                        )
//                                    )
                                    } else {
                                        logger.w("Chat Room already exists for $nostrGroupId")
                                    }
                                }
                                // TODO: Check encoding...
                            } else if (DkgRitualEvents.isDkgRitualKind(decryptedGiftWrapPayload.kind)) {
                                // A ChillDKG ritual message for one of our NIP-17 groups.
                                // The manager is idempotent, so a redelivered message
                                // simply re-runs a step it has already taken.
                                //
                                // The room is created on demand for the same reason a
                                // chat message creates one: standing up a NIP-17 group
                                // sends nothing to anybody, so the ritual's proposal is
                                // routinely the first this group is heard of. Membership
                                // is the payload's p-tags either way.
                                val localChatRoom = getOrCreateNip17ChatRoom(
                                    decryptedGiftWrapPayload = decryptedGiftWrapPayload,
                                    activeKeyPair = activeKeyPair,
                                    nostrEventId = nostrEvent.id,
                                    relayURL = relayURL,
                                    profilePublicKeysToSync = profilePublicKeysToSync,
                                )

                                if (localChatRoom == null) {
                                    logger.w("DKG payload for unknown chat room ${decryptedGiftWrapPayload.chatRoomId}")
                                } else {
                                    val effectiveHostSeed = hostKeySeed ?: activeKeyPair.privKey
                                    if (effectiveHostSeed != null) {
                                        ChillDkgRitualManager.processRitualPayload(
                                            database = database,
                                            localChatRoom = localChatRoom,
                                            innerEvent = Event(
                                                id = decryptedGiftWrapPayload.id,
                                                pubKey = decryptedGiftWrapPayload.publicKey,
                                                createdAt = decryptedGiftWrapPayload.createdAt.epochSeconds,
                                                kind = decryptedGiftWrapPayload.kind,
                                                tags = decryptedGiftWrapPayload.tags,
                                                content = decryptedGiftWrapPayload.content,
                                                sig = ""
                                            ),
                                            userPublicKey = activeKeyPair.pubKey.toHex(),
                                            nostrPrivateKey = effectiveHostSeed
                                        )
                                    }
                                }
                            } else if (ConfederationRitualEvents.isRitualKind(decryptedGiftWrapPayload.kind)) {
                                // A confederation's key ceremony runs in no NIP-17 room any more: its
                                // rounds travel through the groups' own rooms and inboxes
                                // (docs/confederation-dkg-inboxes.md, Phase 5). Nothing that speaks
                                // for anyone sends one as a gift wrap, so no room is made for it.
                                logger.w("A key ceremony message came as a gift wrap; ceremonies run in the groups' rooms now, so it is dropped")
                            } else if (FrostSigningEvents.isFrostSigningKind(decryptedGiftWrapPayload.kind)) {
                                // A FROST signing message for one of our NIP-17
                                // groups, which is where a group makes its first
                                // signature: the statement of what its admin room
                                // signs with, agreed before that room is created.
                                // See `GroupKeyStateManager.propose`.
                                //
                                // The room is created on demand for the same reason
                                // a ritual message creates one, and the manager is
                                // idempotent, so a redelivered message re-runs a step
                                // it has already taken.
                                val localChatRoom = getOrCreateNip17ChatRoom(
                                    decryptedGiftWrapPayload = decryptedGiftWrapPayload,
                                    activeKeyPair = activeKeyPair,
                                    nostrEventId = nostrEvent.id,
                                    relayURL = relayURL,
                                    profilePublicKeysToSync = profilePublicKeysToSync,
                                )

                                if (localChatRoom == null) {
                                    logger.w("FROST payload for unknown chat room ${decryptedGiftWrapPayload.chatRoomId}")
                                } else {
                                    FrostSigningManager.processSigningPayload(
                                        database = database,
                                        localChatRoom = localChatRoom,
                                        // The rumor as its sender wrote it. `sig` is
                                        // empty because a gift-wrapped rumor carries
                                        // none -- the seal is what vouches for the
                                        // author -- and nothing in a signing session
                                        // reads it: what a session puts a signature
                                        // to is the event inside the proposal, not
                                        // the message carrying it.
                                        innerEvent = Event(
                                            id = decryptedGiftWrapPayload.id,
                                            pubKey = decryptedGiftWrapPayload.publicKey,
                                            createdAt = decryptedGiftWrapPayload.createdAt.epochSeconds,
                                            kind = decryptedGiftWrapPayload.kind,
                                            tags = decryptedGiftWrapPayload.tags,
                                            content = decryptedGiftWrapPayload.content,
                                            sig = ""
                                        ),
                                        userPublicKey = activeKeyPair.pubKey.toHex(),
                                        nostrPrivateKey = hostKeySeed ?: activeKeyPair.privKey,
                                    )
                                }
                            } else if (decryptedGiftWrapPayload.kind == com.vitorpamplona.quartz.nip25Reactions.ReactionEvent.KIND) {
                                mobi.giza.compose.managers.ChatReactionManager.recordInboundReaction(
                                    database = database,
                                    chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                                    eventId = decryptedGiftWrapPayload.rumorEventId(),
                                    reactorPublicKey = decryptedGiftWrapPayload.publicKey,
                                    tags = decryptedGiftWrapPayload.tags,
                                    content = decryptedGiftWrapPayload.content,
                                    createdAt = decryptedGiftWrapPayload.createdAt,
                                    expiresAt = decryptedGiftWrapPayload.expiresAt,
                                )
                                logger.d("Reaction: id=${decryptedGiftWrapPayload.id.take(8)}… recorded")
                            } else if (decryptedGiftWrapPayload.kind == com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent.KIND) {
                                mobi.giza.compose.managers.ChatReactionManager.applyInboundDeletion(
                                    database = database,
                                    chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                                    senderPublicKey = decryptedGiftWrapPayload.publicKey,
                                    tags = decryptedGiftWrapPayload.tags,
                                )
                                // The user deleting a note to self on another device (D8). Only
                                // the owner's own kind 5, in their own notes room, deletes a note.
                                val me = activeKeyPair.pubKey.toHex()
                                if (decryptedGiftWrapPayload.publicKey.equals(me, ignoreCase = true) &&
                                    NotesToSelf.isNotesRoomOf(decryptedGiftWrapPayload.chatRoomId, me)
                                ) {
                                    NotesToSelfDeletion.forget(
                                        database = database,
                                        chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                                        rumorIds = NotesToSelf.deletedIds(decryptedGiftWrapPayload.tags),
                                    )
                                }
                                logger.d("Deletion: id=${decryptedGiftWrapPayload.id.take(8)}… applied")
                            } else {
                                logger.w("Unsupported event: id=${decryptedGiftWrapPayload.id.take(8)}… kind=${decryptedGiftWrapPayload.kind}")
                            }
                        }
                    }
                }
            }
        }

        nostrEvent.toPost()?.let { post ->
            if (post.replyToId != null) {
                // Find or create placeHolder note that is replyTo
                val replyingToPost = database.postDao().getPostById(post.replyToId)

                if (replyingToPost == null) {
                    // Persist PlaceHolder and sync
                    // TODO: Get replyingToAuthorPublicKey
                    database.postDao().insert(
                        Post(
                            id = post.replyToId,
                            createdAt = GENESIS_AT,
                            nostrEventId = nostrEvent.id, // Will get overwriting by sync handled by tagged events...
                            content = post.replyToId,
                            profilePublicKey = nostrEvent.pubKey // Will get overwriting by sync handled by tagged events...
                        )
                    )
                }
            }

            database.postDao().upsert(post)
        }

        nostrEvent.toReaction()?.let { reaction ->
            val replyingToPost = database.postDao().getPostById(reaction.replyToId)

            if (replyingToPost == null) {
                // Persist PlaceHolder and sync
                database.postDao().insert(
                    Post(
                        id = reaction.replyToId,
                        createdAt = GENESIS_AT,
                        nostrEventId = nostrEvent.id, // Will get overwriting by sync handled by tagged events...
                        content = reaction.replyToId,
                        profilePublicKey = nostrEvent.pubKey // Will get overwriting by sync handled by tagged events...
                    )
                )
            }
            database.reactionDao().upsert(reaction)
        }

        nostrEvent.toQuotedRelation()?.let { quotedRelation ->
            val quotedNostrEvent = database.nostrEventDao().getNostrEventById(quotedRelation.quotedNostrEventId)

            val quotedProfilePublicKey = if (quotedNostrEvent == null) {
                if (eventIdsToSync[relayURL] == null) {
                    eventIdsToSync[relayURL] = mutableSetOf()
                }
                eventIdsToSync[relayURL]?.add(quotedRelation.quotedNostrEventId)

                database.nostrEventDao().insert(
                    NostrEvent(
                        id = quotedRelation.quotedNostrEventId,
                        content = "Pending Sync",
                        createdAt = GENESIS_AT,
                        pubKey = nostrEvent.pubKey,
                        sig = "",
                        kind = nostrEvent.kind,
                        tags = emptyArray()
                    )
                )

                quotedRelation.quotedProfilePublicKey
            } else {
                quotedNostrEvent.pubKey
            }

            val quotedProfile = quotedProfilePublicKey?.let { database.profileDao().getProfileByPublicKey(it) }

            if (quotedProfilePublicKey != null && quotedProfile == null) {
                database.profileDao().insertPlaceholderProfile(
                    Profile(
                        displayName = "LOADING...",
                        publicKey = quotedProfilePublicKey,
                        createdAt = GENESIS_AT,
                        nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                    )
                )
            }

            // TODO: Might need to store placeholders
            database.quotedRelationDao().upsert(
                quotedRelation.copy(
                    quotedProfilePublicKey = quotedProfilePublicKey
                )
            )
        }

        nostrEvent.toInReplyToRelation()?.let { inReplyToRelation ->

            val inReplyToNostrEvent = database.nostrEventDao().getNostrEventById(inReplyToRelation.inReplyToNostrEventId)

            val inReplyToProfilePublicKey = if (inReplyToNostrEvent == null) {
                if (eventIdsToSync[relayURL] == null) {
                    eventIdsToSync[relayURL] = mutableSetOf()
                }
                eventIdsToSync[relayURL]?.add(inReplyToRelation.inReplyToNostrEventId)

                database.nostrEventDao().insert(
                    NostrEvent(
                        id = inReplyToRelation.inReplyToNostrEventId,
                        content = "Pending Sync",
                        createdAt = GENESIS_AT,
                        pubKey = nostrEvent.pubKey,
                        sig = "",
                        kind = nostrEvent.kind,
                        tags = emptyArray()
                    )
                )

                inReplyToRelation.inReplyToProfilePublicKey
            } else {
                inReplyToNostrEvent.pubKey
            }

            val inReplyToRootNostrEvent = inReplyToRelation.inReplyToRootNostrEventId?.let { database.nostrEventDao().getNostrEventById(it) }

            val inReplyToRootProfilePublicKey = if (inReplyToRootNostrEvent == null) {
                if (eventIdsToSync[relayURL] == null) {
                    eventIdsToSync[relayURL] = mutableSetOf()
                }
                eventIdsToSync[relayURL]?.add(inReplyToRelation.inReplyToNostrEventId)

                inReplyToRelation.inReplyToRootProfilePublicKey
                // Might need to save place holder...
            } else {
                inReplyToRootNostrEvent.pubKey
            }

            val inReplyToProfile = inReplyToRootProfilePublicKey?.let { database.profileDao().getProfileByPublicKey(it) }

            if (inReplyToRootProfilePublicKey != null && inReplyToProfile == null) {
                database.profileDao().insertPlaceholderProfile(
                    Profile(
                        displayName = "LOADING...",
                        publicKey = inReplyToRootProfilePublicKey,
                        createdAt = GENESIS_AT,
                        nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                    )
                )
            }

            database.inReplyToRelationDao().upsert(
                inReplyToRelation.copy(
                    inReplyToRootProfilePublicKey = inReplyToRootProfilePublicKey,
                    inReplyToProfilePublicKey = inReplyToProfilePublicKey
                )
            )
        }

        nostrEvent.toZap()?.let { zap ->
            // Find or create placeHolder note that is being reposted
            val zappedPost = database.postDao().getPostById(zap.postId)

            if (zappedPost == null) {
                // Persist PlaceHolder and sync
                database.postDao().insert(
                    Post(
                        id = zap.postId,
                        createdAt = GENESIS_AT,
                        nostrEventId = nostrEvent.id, // Will get overwriting by sync,
                        content = zap.postId,
                        profilePublicKey = nostrEvent.pubKey // Will get overwriting by sync,
                    )
                )

                // Request a sync for the post being replied to
                if (eventIdsToSync[relayURL] == null) {
                    eventIdsToSync[relayURL] = mutableSetOf()
                }
                eventIdsToSync[relayURL]?.add(zap.postId)
            }

            database.zapDao().upsert(zap)
        }

        if (nostrEvent.kind == ContactListEvent.KIND) {
            val contactListEvent = ContactListEvent(
                id = nostrEvent.id,
                tags = nostrEvent.tags,
                pubKey = nostrEvent.pubKey,
                createdAt = nostrEvent.createdAt.epochSeconds,
                content = nostrEvent.content,
                sig = nostrEvent.sig
            )
            logger.i("Store contact list: $contactListEvent")

            contactListEvent.verifiedFollowKeySet().forEach { followedHexKEys ->

                // Find or create profile with the pubKey... if not found submit a sync request...
                val profile = database.profileDao().getProfileByPublicKey(followedHexKEys)

                if (profile == null) {
                    val placeHolderProfile =
                        Profile(
                            displayName = "LOADING...",
                            publicKey = followedHexKEys,
                            createdAt = GENESIS_AT,
                            nostrEventId = nostrEvent.id,  // Will get overwriting by sync,
                        )
                    database.profileDao().insertPlaceholderProfile(placeHolderProfile)
                    if (profilePublicKeysToSync[relayURL] == null) {
                        profilePublicKeysToSync[relayURL] = mutableSetOf()
                    }
                    profilePublicKeysToSync[relayURL]?.add(followedHexKEys)
                } else if (profile.createdAt == GENESIS_AT && level == 0) {
                    logger.i("${level} This is a placeholder profile... that might need to get synced...: $profile")

                    if (profilePublicKeysToSync[relayURL] == null) {
                        profilePublicKeysToSync[relayURL] = mutableSetOf()
                    }
                    profilePublicKeysToSync[relayURL]?.add(followedHexKEys)
                }

                // Save profile connections...
                database.connectionDao().upsert(
                    Connection(
                        sourcePublicKey = nostrEvent.pubKey,
                        destinationPublicKey = followedHexKEys,
                        nostrEventId = nostrEvent.id
                    )
                )
            }
            // TODO: Delete connections where sourcePublicKey == nostr.pubKey but destinationPublickKey !in verifiedFollowKeySet
        }

        if (level == 0) {
            val negentropySynchronizeRequests = mutableListOf<NegentropySynchronizeRequest>()
            profilePublicKeysToSync.forEach { relayUrlProfilePublicKey ->
                val synchronizationFilter =
                    SynchronizationFilter(
                        authors = relayUrlProfilePublicKey.value.toTypedArray(),
                        kinds = profileEventKinds
                    )
                negentropySynchronizeRequests.add(
                    NegentropySynchronizeRequest(
                        id = NegentropySynchronizeRequest.computeId(
                            relayUrlProfilePublicKey.key,
                            synchronizationFilter
                        ),
                        purpose = "synchronization",
                        synchronizationFilter = synchronizationFilter,
                        relayURL = relayUrlProfilePublicKey.key,
                        level = level + 1
                    )
                )
            }

            eventIdsToSync.forEach { relayUrlEventIds ->
                // TODO: Hash relayUrl + synchronicationFilter + ephocMinutes
                val synchronizationFilter =
                    SynchronizationFilter(
                        ids = relayUrlEventIds.value.toTypedArray(),
                    )
                Clock.System.now().toEpochMilliseconds()
                negentropySynchronizeRequests.add(
                    NegentropySynchronizeRequest(
                        id = NegentropySynchronizeRequest.computeId(
                            relayUrlEventIds.key,
                            synchronizationFilter
                        ),
                        purpose = "synchronization",
                        synchronizationFilter = synchronizationFilter,
                        relayURL = relayUrlEventIds.key,
                        level = level + 1
                    )
                )
            }

            if (negentropySynchronizeRequests.isNotEmpty()) {
                database.negentropySynchronizeRequestDao().insert(
                    negentropySynchronizeRequests
                )
            }
        }
        return StoreNostrEventOutcome(
            pendingDirectMessage = pendingDirectMessage,
            recoveredDirectMessages = recoveredDirectMessages,
        )
    }

    /**
     * Reads one kind:445 against the room's MLS group and files whatever it turns
     * out to be: a message, a commit that advances the group, an entity for the
     * library, or a placeholder saying it could not be read yet.
     *
     * Its own function so a replay can run exactly what a first delivery ran --
     * see [reindexMarmotGroupEvents]. Throws for a room this device cannot process
     * the event against at all, which the caller decides what to do about: a first
     * delivery lets it roll back its transaction, a replay logs it and moves on.
     *
     * An event from before this device joined is not read and not filed -- see
     * [ChatRoom.predatesMembership]. Nothing about it is this device's: not the
     * epoch key it was encrypted under, and so not the message either. Reading it
     * anyway is how a room a member was invited to yesterday opened on a screenful
     * of "Undecryptable Message" above the conversation, one line for every
     * message the group had sent before they arrived.
     */
    private suspend fun indexMarmotGroupEvent(
        groupEvent: GroupEvent,
        chatRoomId: String,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): IndexGroupEventOutcome {
        val localChatRoom = database.chatRoomDao().findChatRoomById(chatRoomId)
            ?: throw MarmotMissingChatGroupException("Couldn't find chatRoom for ${groupEvent.id}")

        if (localChatRoom.chatRoom.predatesMembership(Instant.fromEpochSeconds(groupEvent.createdAt))) {
            logger.d("${groupEvent.id} predates this device joining $chatRoomId, nothing to index")
            return IndexGroupEventOutcome()
        }

        // The room's profile picks its pipeline -- see MarmotEngine. A legacy room
        // is read by the app's own manager over the cache, as it always was; a
        // current-profile room by the library's processor over its manager, which
        // is where convergence and message-id dedup live.
        return when (localChatRoom.chatRoom.marmotProfile()) {
            MarmotProfile.LEGACY -> indexLegacyMarmotGroupEvent(groupEvent, localChatRoom, activeKeyPair, hostKeySeed, signer)
            MarmotProfile.CURRENT -> indexCurrentProfileGroupEvent(groupEvent, localChatRoom, activeKeyPair, authorized = false, hostKeySeed = hostKeySeed, signer = signer)
        }
    }

    /**
     * @param authorized true for a commit [GovernanceGate.admit] has let through out
     *   of its envelope, which the bare-commit check below must not then drop.
     */
    private suspend fun indexCurrentProfileGroupEvent(
        groupEvent: GroupEvent,
        localChatRoom: LocalChatRoom,
        activeKeyPair: KeyPair,
        authorized: Boolean = false,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): IndexGroupEventOutcome {
        val chatRoomId = localChatRoom.chatRoom.id
        val routingId = groupEvent.groupId()
            ?: throw MarmotMissingNostrGroupDataExtension("${groupEvent.id} carries no h tag")
        val engine = database.marmotEngine
        val mlsGroup = engine.groupFor(routingId)
            ?: throw MarmotMissingNostrGroupDataExtension("Couldn't restore the group for ${groupEvent.id}")

        if (!mlsGroup.currentMemberIdentities().contains(activeKeyPair.pubKey.toHex())) {
            throw MarmotNotMemberOfChatGroupException("We are not a member of the chat room $chatRoomId")
        }

        val epochBefore = mlsGroup.epoch

        // In a room whose state says its changes need the group's signature, a
        // commit sent bare is dropped before the engine sees it: only one that came
        // out of a checked envelope is applied. docs/member-admin-promotion.md, R2.
        if (!authorized && GovernanceGate.isGoverned(mlsGroup)) {
            val outerKeys = listOf(mlsGroup.exporterSecret()) + engine.groupManager.retainedExporterSecrets(routingId)
            if (GovernanceGate.isBareCommit(groupEvent, outerKeys)) {
                logger.w("Dropped an unsigned commit ${groupEvent.id.take(8)}… into governed room ${chatRoomId.take(8)}…")
                // Filed, so its line is replaced rather than repeated when a relay
                // hands it over again.
                upsertMarmotGroupEvent(groupEvent, chatRoomId, activeKeyPair)
                announceChangeNotApplied(
                    chatRoomId, activeKeyPair, groupEvent.id, "A change arrived without the group's signature, so it was not applied",
                    MessageTime.claimed(groupEvent.createdAt),
                )
                return IndexGroupEventOutcome()
            }
        }

        upsertMarmotGroupEvent(groupEvent, chatRoomId, activeKeyPair)

        // Who administered the room before this event, for the captions a commit's
        // change to it earns. A copy, taken before the engine moves the group.
        val priorAdmins = mlsGroup.currentAdminIdentities()
        val priorIncarnations = PromotionManager.allMemberIncarnations(mlsGroup)
        val priorState = mlsGroup.saveState()
        val priorOuterKeys = listOf(mlsGroup.exporterSecret()) + engine.groupManager.retainedExporterSecrets(routingId)

        val bareCommit = GovernanceGate.isBareCommit(groupEvent, priorOuterKeys)
        val accountInternalDeviceChange = bareCommit &&
            GovernanceGate.inspect(mlsGroup, groupEvent)?.let(GovernanceGate::isAccountInternalDeviceChange) == true

        // Through the engine, not the processor: an application message is the one
        // result that moves state the library writes nothing for, and the engine is
        // where that write is. The processor names the group by its address; every
        // row below is keyed by the room, so the result is re-addressed once.
        //
        // A commit's members are withdrawn from peer signalling before the engine moves the
        // group, and the room's members read back from the group once it has: no signal goes to,
        // or comes from, someone in the moment between the engine removing them and this
        // device's rows saying so (docs/p2p-media-webtorrent.md, D4).
        val leaving = if (bareCommit) {
            GovernanceGate.commitMembershipDeltaOrNull(priorState, groupEvent, priorOuterKeys)
                ?: MarmotInboundManager.memberKeysOf(mlsGroup, chatRoomId)
        } else {
            emptySet()
        }
        val groupEventResult = mobi.giza.compose.nostr.media.MembershipFence.shared.changing(
            chatRoomId = chatRoomId,
            leaving = leaving,
            settled = { engine.groupManager.getGroup(routingId)?.let { MarmotInboundManager.memberKeysOf(it, chatRoomId) } },
        ) {
            engine.processGroupEvent(groupEvent)
        }.inRoom(chatRoomId)
        logger.d("groupEventResult: ${summarizeGroupEventResult(groupEventResult)}")

        // A commit that forked or disbanded the group opened a convergence pass, and a quiet
        // group has nothing else to drive it to its cutoff. Arm settleLater() before filing
        // membership/protocol effects so a throw downstream cannot strand an open pass.
        if (engine.inbound.openConvergencePasses().isNotEmpty()) {
            engine.settleLater()
        }

        val commitMembershipDelta = if (groupEventResult is GroupEventResult.CommitProcessed) {
            GovernanceGate.commitMembershipDelta(priorState, groupEvent, priorOuterKeys)
        } else {
            emptySet()
        }

        val postEventGroup = engine.groupManager.getGroup(routingId) ?: mlsGroup
        val pending = fileGroupEventResult(
            localChatRoom = localChatRoom,
            groupEvent = groupEvent,
            groupEventResult = groupEventResult,
            activeKeyPair = activeKeyPair,
            // The live group the manager holds, which the commit just moved.
            mlsGroup = postEventGroup,
            priorAdmins = priorAdmins,
            priorIncarnations = priorIncarnations,
            commitMembershipDelta = commitMembershipDelta,
            accountInternalDeviceChange = accountInternalDeviceChange,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )

        val liveGroupAfter = engine.groupManager.getGroup(routingId) ?: postEventGroup
        val epochAdvanced = liveGroupAfter.epoch > epochBefore

        return IndexGroupEventOutcome(
            pendingDirectMessage = pending,
            epochAdvanced = epochAdvanced,
        )
    }

    private suspend fun indexLegacyMarmotGroupEvent(
        groupEvent: GroupEvent,
        roomAsRead: LocalChatRoom,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): IndexGroupEventOutcome {
        val chatRoomId = roomAsRead.chatRoom.id
        var pending: PendingMarmotDirectMessage? = null
        var epochAdvanced = false

        // Through the cache rather than rebuilt here, so the secret
        // tree's skipped-generation keys survive from one message to
        // the next. Two events published in the same instant arrive in
        // whatever order the relay feels like, and rebuilding between
        // them loses the earlier one for good -- see MlsGroupCache.
        //
        // The writer connection is taken before the cache's lock, on
        // every path in. A send takes them in that order (its transaction,
        // then the lock, in MarmotOutboundDao), and so does an inbound
        // event, whose store is a transaction; a reindex or a publish is
        // not, and used to take the lock first and the writer at its
        // first write -- so a reindex beside a send each held what the
        // other was waiting for, and with the writer pinned every write in
        // the app stopped. A connection rather than a transaction, so what
        // commits and what rolls back is what it was: inside a store's
        // transaction this is the connection it already holds.
        beforeLegacyWriterForTest?.invoke(chatRoomId)
        val handled = database.useWriterConnection {
            // The room is read again now the writer is held. A reindex or a
            // publish read it before, and a send can commit between the two:
            // carried in, that earlier state is not what the cache last wrote, so
            // the cache rebuilt from it and saved it over the send's -- winding
            // the sender's ratchet back to a generation it had already used.
            val localChatRoom = database.chatRoomDao().findChatRoomById(chatRoomId)
                ?: throw MarmotMissingChatGroupException("Couldn't find chatRoom for ${groupEvent.id}")
            MlsGroupCache.withGroup(
                chatRoomId = chatRoomId,
                storedStateHex = localChatRoom.chatRoom.mlsGroupState,
                build = { localChatRoom.chatRoom.toMlsGroup() },
                save = { stateHex ->
                    database.chatRoomDao().upsert(
                        localChatRoom.chatRoom.copy(mlsGroupState = stateHex)
                    )
                }
            ) { mlsGroup ->
                insideLegacyGroupLockForTest?.invoke(chatRoomId)
                val memberPubkeys = mlsGroup.members().mapNotNull { (leafIndex, leafNode) ->

                    val pubkey = when (val cred = leafNode.credential) {
                        is Credential.Basic -> cred.identity.toHexKey()
                        else -> null
                    }

                    logger.d("leafIndex=$leafIndex pubKey=$pubkey")
                    pubkey
                }

                if (memberPubkeys.contains(activeKeyPair.pubKey.toHex())) {
                    val epochBefore = mlsGroup.epoch
                    upsertMarmotGroupEvent(groupEvent, chatRoomId, activeKeyPair)
                    // Before processing moves this very instance.
                    val priorAdmins = mlsGroup.currentAdminIdentities()
                    val priorState = mlsGroup.saveState()
                    val priorOuterKeys = listOf(mlsGroup.exporterSecret()) +
                        MarmotInboundManager.retainedExporterSecrets(mlsGroup.roomId())
                    val bareCommit = GovernanceGate.isBareCommit(groupEvent, priorOuterKeys)
                    val leaving = if (bareCommit) {
                        GovernanceGate.commitMembershipDeltaOrNull(priorState, groupEvent, priorOuterKeys)
                            ?: MarmotInboundManager.memberKeysOf(mlsGroup, chatRoomId)
                    } else {
                        emptySet()
                    }
                    mobi.giza.compose.nostr.media.MembershipFence.shared.changing(
                        chatRoomId = chatRoomId,
                        leaving = leaving,
                        settled = { MarmotInboundManager.memberKeysOf(mlsGroup, chatRoomId) },
                    ) {
                        MarmotInboundManager.processGroupEvent(
                            database = database,
                            activeKeyPair = activeKeyPair,
                            localChatRoom = localChatRoom,
                            mlsGroup = mlsGroup,
                            groupEvent = groupEvent
                        )
                    }?.let { groupEventResult ->
                        logger.d("groupEventResult: ${summarizeGroupEventResult(groupEventResult)}")

                        pending = fileGroupEventResult(
                            localChatRoom = localChatRoom,
                            groupEvent = groupEvent,
                            groupEventResult = groupEventResult,
                            activeKeyPair = activeKeyPair,
                            mlsGroup = mlsGroup,
                            priorAdmins = priorAdmins,
                            hostKeySeed = hostKeySeed,
                            signer = signer,
                        )
                    }
                    epochAdvanced = mlsGroup.epoch > epochBefore
                } else {
                    throw MarmotNotMemberOfChatGroupException("We are not a member of the chat room ${localChatRoom.chatRoom.id}")
                }
            }
        }

        // Null means the room has no usable group state, which is what
        // a failed toMlsGroup() meant before the cache existed.
        if (handled == null) {
            throw MarmotMissingNostrGroupDataExtension("Couldn't find chatRoom for ${groupEvent.id}")
        }
        return IndexGroupEventOutcome(
            pendingDirectMessage = pending,
            epochAdvanced = epochAdvanced,
        )
    }

    private suspend fun upsertMarmotGroupEvent(
        groupEvent: GroupEvent,
        chatRoomId: String,
        activeKeyPair: KeyPair,
    ) {
        database.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = groupEvent.id,
                userPublicKey = activeKeyPair.pubKey.toHex(),
                publicKey = groupEvent.pubKey,
                encryptedContent = groupEvent.encryptedContent(),
                chatRoomId = chatRoomId,
                createdAt = Instant.fromEpochSeconds(groupEvent.createdAt),
                expiresAt = groupEvent.expiration()?.let { Instant.fromEpochSeconds(it) },
                signature = groupEvent.sig
            )
        )
    }

    /**
     * Turns what a kind:445 turned out to be into rows: the membership changes a
     * commit made, the chat line, and the signing or ceremony step a payload drives.
     * The same for either pipeline, which is why it is one function.
     *
     * [mlsGroup] is the room's live group after the event was applied: the tree
     * the sender's leaf index is resolved against, and the membership a commit is
     * diffed against.
     */
    private suspend fun fileGroupEventResult(
        localChatRoom: LocalChatRoom,
        groupEvent: GroupEvent,
        groupEventResult: GroupEventResult,
        activeKeyPair: KeyPair,
        mlsGroup: MlsGroup,
        priorAdmins: Set<HexKey>? = null,
        priorIncarnations: Map<HexKey, String>? = null,
        commitMembershipDelta: Set<HexKey> = emptySet(),
        accountInternalDeviceChange: Boolean = false,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): PendingMarmotDirectMessage? {
        val effectiveHostSeed = hostKeySeed ?: activeKeyPair.privKey
        when(groupEventResult) {
            is GroupEventResult.CommitProcessed -> {
                MarmotInboundManager.processGroupMembershipChanges(
                    database = database,
                    mlsGroup = mlsGroup,
                    localChatRoom = localChatRoom,
                    priorAdmins = priorAdmins,
                    priorIncarnations = priorIncarnations,
                    commitMembershipDelta = commitMembershipDelta,
                    accountInternalDeviceChange = accountInternalDeviceChange,
                    // A commit carries no inner event: the kind:445's time is the only one it has.
                    commitCreatedAt = Instant.fromEpochSeconds(groupEvent.createdAt),
                )
            }
            // A member's standalone proposal -- their SelfRemove -- sits in the
            // pool until an admin commits it. An admin's device does so on
            // receipt; on any other device this does nothing.
            is GroupEventResult.ProposalStaged -> {
                database.marmotOutboundDao().commitStagedProposals(localChatRoom)
            }
            // Every application message lands here -- chat, documents, and the
            // ceremony and signing messages handled just below. Debug, because at
            // info it read like a failure on each of them and sent at least one
            // investigation the wrong way.
            else -> {
                logger.d("No membership change to file for: ${summarizeGroupEventResult(groupEventResult)}")
            }
        }

        // Who sent it comes from the MLS frame, not the payload. A former epoch's leaf is
        // resolved against that epoch's tree because a current leaf may hold someone else.
        val senderIdentity = (groupEventResult as? GroupEventResult.ApplicationMessage)
            ?.let { mlsGroup.applicationSenderIdentity(it) }
        val pendingDirectMessage = pendingRemoteDirectMessage(
            groupEvent = groupEvent,
            groupEventResult = groupEventResult,
            activeKeyPair = activeKeyPair,
            signer = signer,
            senderIdentity = senderIdentity,
        )

        val applicationInnerEvent = (groupEventResult as? GroupEventResult.ApplicationMessage)
            ?.let { mobi.giza.compose.extensions.parseEventQuietlyOrNull(it.innerEventJson) }
        val applicationEpoch = (groupEventResult as? GroupEventResult.ApplicationMessage)?.epoch

        // Record attachments, MarmotInnerEvent, ChatMessage, receipt obligation, and history_meta
        // atomically with attachments written first so neither auto-replay (whose sweep catches per-event
        // exceptions) nor non-transactional manual reindex can commit a resolved message missing
        // some or all of its attachment rows or history metadata.
        val deviceStores = database.marmotEngine.deviceStores
        val chatMessage = database.withWriteTransaction {
            if (applicationInnerEvent != null && applicationEpoch != null) {
                recordGroupAttachments(
                    localChatRoom.chatRoom.id,
                    applicationInnerEvent,
                    applicationEpoch,
                    groupEvent.expiration()?.let { kotlin.time.Instant.fromEpochSeconds(it) },
                )
            }
            val chatMessage = ChatMessage.fromGroupEventResult(
                database = database,
                activeKeyPair = activeKeyPair,
                groupEvent = groupEvent,
                groupEventResult = groupEventResult,
                senderIdentity = senderIdentity,
                signer = signer,
                deferDirectMessage = pendingDirectMessage != null,
            )?.also { msg ->
                logger.d("chatMessage: id=${msg.id} type=${msg.messageType}")
                persistMarmotChatMessage(msg)
                oweMarmotReceipt(msg, activeKeyPair)
            }
            if (
                applicationInnerEvent != null &&
                applicationEpoch != null &&
                senderIdentity != null &&
                pendingDirectMessage == null &&
                deviceStores != null &&
                deviceStores.ownerPublicKey.equals(localChatRoom.chatRoom.userPublicKey, ignoreCase = true) &&
                mobi.giza.compose.managers.DeviceGroupHistoryPolicy.isExportableEventContent(
                    kind = applicationInnerEvent.kind,
                    tags = applicationInnerEvent.tags,
                    content = applicationInnerEvent.content,
                )
            ) {
                deviceStores.recordHistoryEventMetaInTx(
                    nostrGroupId = localChatRoom.routingId,
                    eventId = applicationInnerEvent.id,
                    epoch = applicationEpoch,
                    expiresAt = groupEvent.expiration(),
                )
            }
            chatMessage
        }

        // A member's message citing one of ours shows they have it (docs/delivery-receipts.md,
        // D4). Who sent it is the MLS leaf, never the key the payload names.
        if (groupEventResult is GroupEventResult.ApplicationMessage && senderIdentity != null) {
            mobi.giza.compose.extensions.parseEventQuietlyOrNull(groupEventResult.innerEventJson)?.let { innerEvent ->
                mobi.giza.compose.managers.DeliveryEvidence.record(
                    database = database,
                    chatRoomId = localChatRoom.chatRoom.id,
                    senderPublicKey = senderIdentity,
                    tags = innerEvent.tags,
                    evidenceEventId = innerEvent.id,
                    kind = innerEvent.kind,
                )
            }
        }

        // A signing or ceremony message for this group. Driven
        // from here rather than from ChatMessage because each
        // manager needs the room to publish its own replies
        // into, and because both write their transcript lines
        // themselves. Both are idempotent, so a redelivered
        // message re-runs a step already taken.
        //
        // A ceremony arrives here when the group is standing up
        // a subgroup: the child's ChillDKG runs in this room,
        // over the admins the proposal p-tags, because the
        // child has no room of its own until the ceremony has
        // produced the key its id is derived from. A member of
        // this room who was not picked drops the proposal in
        // `acceptProposal` and never opens a session.
        //
        // A GroupKeyStateEvent is deliberately not dispatched
        // here. It is no longer something a member says --
        // it is what a session like this one produces -- and
        // `ChatMessage.applyInnerEvent` files it alongside
        // every other event the group has signed.
        if (groupEventResult is GroupEventResult.ApplicationMessage) {
            var dispatchFailed = false
            applicationInnerEvent
                ?.let { innerEvent ->
                    try {
                        beforeProtocolDispatchForTest?.invoke(innerEvent)
                        dispatchProtocolInnerEvent(
                            localChatRoom = localChatRoom,
                            innerEvent = innerEvent,
                            activeKeyPair = activeKeyPair,
                            effectiveHostSeed = effectiveHostSeed,
                            hostKeySeed = hostKeySeed,
                            signer = signer,
                        )
                        afterProtocolDispatchForTest?.invoke(innerEvent)
                    } catch (t: Throwable) {
                        if (t is CancellationException ||
                            t is mobi.giza.compose.security.DatabaseStateRollbackException
                        ) {
                            throw t
                        }
                        dispatchFailed = true
                        logger.w(
                            "Protocol dispatch failed for ${groupEvent.id.take(8)}… (kind=${innerEvent.kind}): ${t.message}",
                            t,
                        )
                        if (chatMessage == null) {
                            val existing = database.chatMessageDao().getChatMessagesByMarmotGroupEventId(groupEvent.id)
                            if (existing == null || existing.messageType in ChatMessage.UNRESOLVED_MARMOT_TYPES) {
                                persistMarmotChatMessage(
                                    ChatMessage(
                                        content = "Undecryptable Message",
                                        messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                                        chatRoomId = groupEventResult.groupId,
                                        senderPublicKey = senderIdentity ?: groupEvent.pubKey,
                                        isUserMessage = senderIdentity == activeKeyPair.pubKey.toHex(),
                                        giftWrapPayloadId = null,
                                        marmotGroupEventId = groupEvent.id,
                                        marmotInnerEventId = innerEvent.id,
                                        createdAt = MessageTime.claimed(groupEvent.createdAt),
                                    )
                                )
                            }
                        }
                    }
                }
            if (!dispatchFailed &&
                chatMessage == null &&
                database.marmotInnerEventDao().existsForMarmotGroupEventId(groupEvent.id)
            ) {
                // Silent decrypted application message (FROST/DKG/governance/chronicle/own DM echo):
                // remove any stale UNRESOLVED outer-layer placeholder only after handler dispatch completes.
                database.chatMessageDao().deleteUnresolvedByMarmotGroupEventId(
                    marmotGroupEventId = groupEvent.id,
                    unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
                )
            }
        }
        return pendingDirectMessage
    }

    private suspend fun dispatchProtocolInnerEvent(
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        activeKeyPair: KeyPair,
        effectiveHostSeed: ByteArray?,
        hostKeySeed: ByteArray?,
        signer: NostrSigner?,
    ) {
        when {
            // The confederation signing as itself, in its own room.
            // docs/confederation.md, Phase 14.
            ConfederationSigningEvents.isSigningKind(innerEvent.kind) -> {
                val localSecret = activeKeyPair.privKey
                if (localSecret != null && effectiveHostSeed != null) {
                    // Converted remote→local profiles keep their preserved
                    // device-local hostKeySeed while signing locally in-process.
                    val localActor = ConfederationActor(
                        hostKeySeed = effectiveHostSeed,
                        signer = NostrSignerInternal(KeyPair(privKey = localSecret)),
                    )
                    ConfederationSigningManager.process(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                        actor = localActor,
                    )
                } else if (signer != null && effectiveHostSeed != null) {
                    // Remote signer: record inside the transaction without any
                    // NIP-46 network calls; DatabaseNostrRepository drains heard
                    // confederation signing messages after the lock releases.
                    ConfederationSigningManager.recordFromRoomOnly(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                    )
                }
            }

            // A confederation's key ceremony, written into a seat group's room or
            // carried in by its admin. docs/confederation-dkg-inboxes.md, Phase 4.
            ConfederationRitualEvents.isRitualKind(innerEvent.kind) -> {
                val localSecret = activeKeyPair.privKey
                if (localSecret != null && effectiveHostSeed != null) {
                    val localActor = ConfederationActor(
                        hostKeySeed = effectiveHostSeed,
                        signer = NostrSignerInternal(KeyPair(privKey = localSecret)),
                    )
                    ConfederationRitualManager.processFromRoom(
                        database = database,
                        groupRoom = localChatRoom,
                        envelope = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                        actor = localActor,
                    )
                } else if (signer != null && effectiveHostSeed != null) {
                    ConfederationRitualManager.recordFromRoomOnly(
                        database = database,
                        groupRoom = localChatRoom,
                        envelope = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                    )
                }
            }

            FrostSigningEvents.isFrostSigningKind(innerEvent.kind) ->
                FrostSigningManager.processSigningPayload(
                    database = database,
                    localChatRoom = localChatRoom,
                    innerEvent = innerEvent,
                    userPublicKey = activeKeyPair.pubKey.toHex(),
                    nostrPrivateKey = effectiveHostSeed,
                )

            DkgRitualEvents.isDkgRitualKind(innerEvent.kind) ->
                effectiveHostSeed?.let { seed ->
                    ChillDkgRitualManager.processRitualPayload(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                        nostrPrivateKey = seed
                    )
                }

            // A share refresh runs in the room its key derives, and
            // nowhere else (docs/frost-share-refresh.md, D7).
            ShareRefreshEvents.isShareRefreshKind(innerEvent.kind) ->
                effectiveHostSeed?.let { seed ->
                    ShareRefreshManager.processRefreshPayload(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                        nostrPrivateKey = seed
                    )
                }

            // The group's inbox key, made by its admins in the group's own
            // room (docs/group-inbox.md, D3).
            InboxKeyRitualEvents.isInboxKeyKind(innerEvent.kind) -> {
                if (effectiveHostSeed != null) {
                    InboxKeyRitualManager.process(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                        nostrPrivateKey = effectiveHostSeed
                    )
                }
            }

            // And a repair, in the same room (Phase 10).
            ShareRepairEvents.isShareRepairKind(innerEvent.kind) ->
                effectiveHostSeed?.let { seed ->
                    ShareRepairManager.processRepairPayload(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                        nostrPrivateKey = seed
                    )
                }

            // A secret stored with the group: its deal, the holders' answers and
            // its recoveries (docs/group-stored-secrets.md). Not gated here: a
            // holder on a build without the feature declines out loud (D14).
            mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.isMessageKind(innerEvent.kind) ->
                effectiveHostSeed?.let { seed ->
                    mobi.giza.compose.managers.StoredSecretManager.process(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                        nostrPrivateKey = seed
                    )
                }

            // The admins opening the group's direct messages together, in the
            // room the key derives (docs/group-threshold-ecdh.md, Phase 5).
            innerEvent.kind in GroupEcdhEvents.ALL ->
                effectiveHostSeed?.let { seed ->
                    GroupEcdhManager.process(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = innerEvent,
                        userPublicKey = activeKeyPair.pubKey.toHex(),
                        nostrPrivateKey = seed
                    )
                }

            // A change to a governed room, inside the group's signature or,
            // for a member's own leave, its committer's. Checked, and its
            // commit applied, only here (docs/member-admin-promotion.md).
            innerEvent.kind == OwnCommitEvent.KIND ->
                admitEnvelopedCommit(localChatRoom, innerEvent, activeKeyPair, hostKeySeed = hostKeySeed, signer = signer)
            innerEvent.kind == GovernanceCarrierEvent.KIND ->
                GovernanceCarrierEvent.statementOf(innerEvent)
                    ?.let { admitEnvelopedCommit(localChatRoom, it, activeKeyPair, hostKeySeed = hostKeySeed, signer = signer) }

            // Nothing for the group Lightning wallet's kinds: Giza takes no
            // part in it, so a Bennu member's ceremony, co-signing and node
            // traffic are filed and ignored. docs/giza-wallet-removal.md.
        }
    }

    /** Returns only work that would actually make a NIP-46 call inside this transaction. */
    private fun pendingRemoteDirectMessage(
        groupEvent: GroupEvent,
        groupEventResult: GroupEventResult,
        activeKeyPair: KeyPair,
        signer: NostrSigner?,
        senderIdentity: HexKey?,
    ): PendingMarmotDirectMessage? {
        if (activeKeyPair.privKey != null || signer == null) return null
        if (senderIdentity == activeKeyPair.pubKey.toHexKey()) return null
        val application = groupEventResult as? GroupEventResult.ApplicationMessage ?: return null
        val inner = mobi.giza.compose.extensions.parseEventQuietlyOrNull(application.innerEventJson) ?: return null
        val (wrap, filedAs) = when (inner.kind) {
            GiftWrapEvent.KIND -> inner to inner.id
            MarmotDirectMessage.ENVELOPE_KIND -> {
                val wrapped = MarmotDirectMessage.wrapInside(inner) ?: return null
                wrapped to inner.id
            }
            else -> return null
        }
        val recipient = wrap.tags.firstTagValue("p")
        if (recipient != null && !recipient.equals(signer.pubKey, ignoreCase = true)) return null
        return PendingMarmotDirectMessage(
            groupEventId = groupEvent.id,
            wrap = wrap,
            filedAs = filedAs,
            chatRoomId = application.groupId,
            senderIdentity = senderIdentity,
        )
    }

    /**
     * Applies the commit [envelope] carries, if [GovernanceGate.admit] says the room
     * may; otherwise says in the room why not. The commit is handed to the engine as
     * the event it is -- the proposer's own kind:445, byte for byte -- so every device
     * applies the same event with the same id.
     *
     * Nothing for an envelope around this device's own commit: the proposer installs
     * its staged state when a relay accepts the envelope, and cannot process its own
     * commit in any case.
     */
    private suspend fun admitEnvelopedCommit(
        localChatRoom: LocalChatRoom,
        envelope: Event,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ) {
        if (localChatRoom.chatRoom.marmotProfile() != MarmotProfile.CURRENT) return
        val engine = database.marmotEngine
        val group = engine.groupFor(localChatRoom.routingId) ?: return
        if (!GovernanceGate.isGoverned(group)) return
        val inner = GovernanceEvents.innerCommitOf(envelope)
        // This device's own commit, or one already applied: the same envelope can
        // arrive twice -- carried by two members, or repeated by a relay -- and the
        // second is not news, nor a refusal.
        //
        // A bare copy of the same commit may have arrived earlier and been dropped
        // with `TYPE_CHANGE_NOT_APPLIED` (or left in `UNRESOLVED_MARMOT_TYPES`),
        // which still writes a `MarmotGroupEvent` row to prevent duplicate warnings.
        // That refused/unresolved row must not block the real signed envelope from
        // landing when it arrives or during reindex.
        if (inner != null && database.marmotCommitResultDao().getMarmotCommitRequestById(inner.id) != null) return
        if (inner != null && database.marmotGroupEventDao().getMarmotGroupEventById(inner.id) != null) {
            val existingType = database.chatMessageDao().getChatMessagesByMarmotGroupEventId(inner.id)?.messageType
            val wasUnapplied = existingType == ChatMessage.TYPE_CHANGE_NOT_APPLIED ||
                existingType in ChatMessage.UNRESOLVED_MARMOT_TYPES
            if (!wasUnapplied) return
        }

        val liveResult = GovernanceGate.admit(group, localChatRoom.chatRoom.id, envelope)
        val admittedResult = if (liveResult.isSuccess) {
            liveResult
        } else {
            val targetEpoch = GovernanceEvents.epochOf(envelope)
            val retainedResult = if (targetEpoch != null && targetEpoch < group.epoch) {
                val windowBytes = engine.groupManager.loadConvergenceWindow(localChatRoom.routingId)
                val matchingStates = windowBytes?.let { bytes ->
                    runCatching {
                        val reader = TlsReader(bytes)
                        val version = reader.readUint8()
                        if (version !in 1..4) return@runCatching emptyList<MlsGroupState>()
                        val stateCount = reader.readUint16()
                        List(stateCount) { MlsGroupState.decodeTls(reader.readOpaqueVarInt()) }
                    }.getOrDefault(emptyList())
                }.orEmpty().filter { it.groupContext.epoch == targetEpoch }
                matchingStates.firstNotNullOfOrNull { state ->
                    val parentGroup = runCatching { MlsGroup.restore(state, MarmotGroupPolicy) }.getOrNull()
                        ?: return@firstNotNullOfOrNull null
                    if (!GovernanceGate.isGoverned(parentGroup)) return@firstNotNullOfOrNull null
                    GovernanceGate.admit(parentGroup, localChatRoom.chatRoom.id, envelope)
                        .takeIf { it.isSuccess }
                }
            } else {
                null
            }
            retainedResult ?: liveResult
        }

        admittedResult.fold(
            onSuccess = { commit ->
                val fresh = database.chatRoomDao().findChatRoomById(localChatRoom.chatRoom.id) ?: return
                // Stored as the event it is, as if a relay had handed it over: the
                // room's group events are kept against their nostr rows.
                database.nostrEventDao().upsert(
                    NostrEvent(
                        id = commit.id,
                        createdAt = Instant.fromEpochSeconds(commit.createdAt),
                        content = commit.content,
                        sig = commit.sig,
                        tags = commit.tags,
                        kind = commit.kind,
                        pubKey = commit.pubKey,
                    )
                )
                indexCurrentProfileGroupEvent(
                    commit,
                    fresh,
                    activeKeyPair,
                    authorized = true,
                    hostKeySeed = hostKeySeed,
                    signer = signer,
                )
            },
            onFailure = { refusal ->
                logger.w("Refused envelope ${envelope.id.take(8)}…: ${refusal.message}")
                announceChangeNotApplied(
                    localChatRoom.chatRoom.id, activeKeyPair, null, "A change was not applied: ${refusal.message}",
                    MessageTime.claimed(envelope.createdAt),
                )
            },
        )
    }

    /**
     * A line saying a change to the room was refused -- once per group event, when
     * [eventId] names the one that carried it.
     */
    private suspend fun announceChangeNotApplied(
        chatRoomId: String,
        activeKeyPair: KeyPair,
        eventId: HexKey?,
        content: String,
        // The refused change's own time (docs/message-timestamps.md, F3).
        at: Instant,
    ) {
        persistMarmotChatMessage(
            ChatMessage(
                content = content,
                messageType = ChatMessage.TYPE_CHANGE_NOT_APPLIED,
                chatRoomId = chatRoomId,
                senderPublicKey = activeKeyPair.pubKey.toHex(),
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = eventId,
                marmotInnerEventId = null,
                createdAt = at,
            )
        )
    }

    /** Whether this exact deferred row is still unresolved, rechecked inside the completion lock. */
    open suspend fun isDeferredRemoteDirectMessage(pending: PendingMarmotDirectMessage): Boolean {
        val row = database.chatMessageDao().getChatMessagesByMarmotGroupEventId(pending.groupEventId)
        return row?.marmotInnerEventId == pending.filedAs && row.messageType in ChatMessage.UNRESOLVED_MARMOT_TYPES
    }

    /** Opens and files deferred remote direct messages without holding Room over NIP-46. */
    open suspend fun completeRemoteDirectMessage(
        pending: PendingMarmotDirectMessage,
        activeKeyPair: KeyPair,
        signer: NostrSigner,
    ): Boolean = deferredRemoteDirectMessageMutex.withLock {
        if (!isDeferredRemoteDirectMessage(pending)) return@withLock false
        val delivery = MarmotDirectMessage.classify(pending.wrap, signer, pending.senderIdentity)
        try {
            persistRemoteDirectMessage(pending, activeKeyPair, delivery)
        } finally {
            withContext(NonCancellable) {
                database.flushPendingStateEpochCommit()
            }
        }
        true
    }

    @Transaction
    open suspend fun persistRemoteDirectMessage(
        pending: PendingMarmotDirectMessage,
        activeKeyPair: KeyPair,
        delivery: MarmotDirectMessage.Delivery,
    ) {
        ChatMessage.fromDirectMessageDelivery(
            database = database,
            activeKeyPair = activeKeyPair,
            pending = pending,
            delivery = delivery,
        )?.let { persistMarmotChatMessage(it) }
    }

    /**
     * Notes whether a member asked for receipts, and owes one for their message if it asked
     * (docs/delivery-receipts.md, R2, R4 and R6): a chat message, or a direct message to us that
     * opened. Only an application message on the selected branch is filed, so only that is
     * acknowledged. The ask is on the inner event, or on the rumor for a direct message, and either
     * is the row's `MarmotInnerEvent`.
     */
    private suspend fun oweMarmotReceipt(chatMessage: ChatMessage, activeKeyPair: KeyPair) {
        val innerEventId = chatMessage.marmotInnerEventId ?: return
        val filed = database.chatMessageDao().getChatMessagesByMarmotInnerEventId(innerEventId) ?: return
        val innerEvent = database.marmotInnerEventDao().getById(innerEventId) ?: return
        // An unreadable direct message still points at its wrap or envelope. Those transport tags
        // say nothing about the sender's latest ask; only a successfully opened rumor may update it.
        if (
            filed.messageType == ChatMessage.TYPE_DIRECT_MESSAGE &&
            (innerEvent.kind == GiftWrapEvent.KIND || innerEvent.kind == MarmotDirectMessage.ENVELOPE_KIND)
        ) return
        mobi.giza.compose.managers.DeliveryReceipts.noteAsk(database, filed, innerEvent.tags)
        mobi.giza.compose.managers.DeliveryReceipts.owe(
            database = database,
            userPublicKey = activeKeyPair.pubKey.toHex(),
            chatMessage = filed,
            tags = innerEvent.tags,
        )
    }

    private suspend fun persistMarmotChatMessage(chatMessage: ChatMessage) {
        val existing = chatMessage.marmotGroupEventId?.let {
            database.chatMessageDao().getChatMessagesByMarmotGroupEventId(it)
        }

        val row = ChatMessage.reconcileMarmotLine(fresh = chatMessage, existing = existing)

        if (row == null) {
            logger.d("Keeping ${existing?.messageType} line for ${chatMessage.marmotGroupEventId}")
            return
        }

        database.chatMessageDao().upsert(row)
    }

    /** Rebuilds deferred work persisted by [pendingRemoteDirectMessage], including after a restart. */
    open suspend fun deferredRemoteDirectMessages(chatRoomId: String? = null): List<PendingMarmotDirectMessage> =
        database.chatMessageDao().getUnresolvedDirectMessages(ChatMessage.UNRESOLVED_MARMOT_TYPES)
            .filter { chatRoomId == null || it.chatRoomId == chatRoomId }
            .mapNotNull { row ->
                val inner = database.marmotInnerEventDao().getById(row.marmotInnerEventId ?: return@mapNotNull null)
                    ?: return@mapNotNull null
                val event = Event(
                    id = inner.id,
                    pubKey = inner.publicKey,
                    createdAt = inner.createdAt.epochSeconds,
                    kind = inner.kind,
                    tags = inner.tags,
                    content = inner.content,
                    sig = "",
                )
                val wrap = when (inner.kind) {
                    GiftWrapEvent.KIND -> event
                    MarmotDirectMessage.ENVELOPE_KIND -> MarmotDirectMessage.wrapInside(event)
                    else -> null
                } ?: return@mapNotNull null
                PendingMarmotDirectMessage(
                    groupEventId = row.marmotGroupEventId ?: return@mapNotNull null,
                    wrap = wrap,
                    filedAs = inner.id,
                    chatRoomId = row.chatRoomId,
                    senderIdentity = row.senderPublicKey,
                )
            }

    /**
     * Automatically replays unresolved outer-layer Marmot events for [chatRoomId] after an epoch
     * advance, returning any deferred remote direct messages unlocked by the sweep so callers
     * complete NIP-46 decryption outside SQLite transactions and locks.
     */
    suspend fun autoReplayUnresolvedMarmotGroupEvents(
        chatRoomId: String,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): List<PendingMarmotDirectMessage> = runWithMarmotStateTransition(GroupEvent.KIND) {
        autoReplayUnresolvedMarmotGroupEventsTx(
            chatRoomId = chatRoomId,
            activeKeyPair = activeKeyPair,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )
    }

    @Transaction
    open suspend fun autoReplayUnresolvedMarmotGroupEventsTx(
        chatRoomId: String,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): List<PendingMarmotDirectMessage> = autoReplayUnresolvedMarmotGroupEventsInternal(
        chatRoomId = chatRoomId,
        activeKeyPair = activeKeyPair,
        hostKeySeed = hostKeySeed,
        signer = signer,
    )

    private suspend fun autoReplayUnresolvedMarmotGroupEventsInternal(
        chatRoomId: String,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): List<PendingMarmotDirectMessage> {
        val userPublicKey = activeKeyPair.pubKey.toHex()
        val hasAnyUnresolved = database.chatMessageDao().getUntriedUnresolvedOuterMarmotGroupEvents(
            chatRoomId = chatRoomId,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
            limit = 1,
        ).isNotEmpty() || database.chatMessageDao().getTriedUnresolvedOuterMarmotGroupEvents(
            chatRoomId = chatRoomId,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
            limit = 1,
        ).isNotEmpty()
        if (!hasAnyUnresolved) return emptyList()
        beforeAutoReplaySweepForTest?.invoke(chatRoomId)

        val chatRoom = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom ?: return emptyList()
        val routingIds = database.marmotRoutingDao().findByChatRoomId(chatRoomId).map { it.routingId }.ifEmpty { listOf(chatRoomId) }

        when (chatRoom.marmotProfile()) {
            MarmotProfile.CURRENT -> {
                val engine = database.marmotEngine
                routingIds.forEach { engine.groupFor(it) }
                if (routingIds.any { !engine.inbound.convergenceStatus(it).allowsOutboundWork }) {
                    return emptyList()
                }
                // Reconcile historical governance failure markers (including Remove-local / Disband commits)
                // before gating ordinary event replay on active local membership.
                replayStoredGovernanceEnvelopes(
                    chatRoomId = chatRoomId,
                    activeKeyPair = activeKeyPair,
                )
                val liveGroups = routingIds.mapNotNull { engine.groupManager.getGroup(it) }
                if (liveGroups.isNotEmpty() &&
                    liveGroups.none { userPublicKey in it.currentMemberIdentities() && !it.currentGroupState().isDisbanded }
                ) {
                    return emptyList()
                }
            }
            else -> MarmotInboundManager.forgetPendingCommits(chatRoomId)
        }

        val untriedNewest = database.chatMessageDao().getUntriedUnresolvedOuterMarmotGroupEvents(
            chatRoomId = chatRoomId,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
            limit = MAX_AUTO_REPLAY_EVENTS,
        )
        val untriedOldest = database.chatMessageDao().getOldestUntriedUnresolvedOuterMarmotGroupEvents(
            chatRoomId = chatRoomId,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
            limit = MAX_AUTO_REPLAY_EVENTS,
        )
        val tried = database.chatMessageDao().getTriedUnresolvedOuterMarmotGroupEvents(
            chatRoomId = chatRoomId,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
            limit = MAX_AUTO_REPLAY_EVENTS,
        )
        val selected = LinkedHashMap<HexKey, UnresolvedOuterMarmotEvent>(MAX_AUTO_REPLAY_EVENTS)
        fun addUpTo(rows: List<UnresolvedOuterMarmotEvent>, count: Int) {
            var added = 0
            for (row in rows) {
                if (selected.size >= MAX_AUTO_REPLAY_EVENTS || added >= count) break
                if (row.marmotGroupEventId !in selected) {
                    selected[row.marmotGroupEventId] = row
                    added += 1
                }
            }
        }
        addUpTo(untriedNewest, MAX_AUTO_REPLAY_EVENTS / 4)
        addUpTo(untriedOldest, MAX_AUTO_REPLAY_EVENTS / 4)
        addUpTo(tried, MAX_AUTO_REPLAY_EVENTS / 2)
        addUpTo(untriedNewest, MAX_AUTO_REPLAY_EVENTS)
        addUpTo(untriedOldest, MAX_AUTO_REPLAY_EVENTS)
        addUpTo(tried, MAX_AUTO_REPLAY_EVENTS)
        val selectedRows = selected.values.toList()
        if (selectedRows.isEmpty()) return emptyList()

        val candidates = selectedRows
            .map { it.marmotGroupEventId }
            .distinct()
            .chunked(500)
            .flatMap { chunk -> database.nostrEventDao().getNostrEventsByIds(chunk) }
            .distinctBy { it.id }
            .mapNotNull { storedNostrEvent ->
                storedNostrEvent
                    .toGroupEvent(userPublicKey = userPublicKey)
                    ?.takeIf { it.groupId() in routingIds }
            }
            .filterNot { groupEvent ->
                chatRoom.predatesMembership(Instant.fromEpochSeconds(groupEvent.createdAt))
            }
            .sortedWith(CommitOrdering.comparator)

        val candidateIds = candidates.map { it.id }.toSet()
        val unindexableIds = selectedRows.map { it.marmotGroupEventId }.filterNot { it in candidateIds }

        suspend fun rotateAttempted(ids: Collection<HexKey>) {
            if (ids.isEmpty()) return
            val maxUpdated = database.chatMessageDao().getMaxUnresolvedOuterMarmotUpdatedAt(
                chatRoomId = chatRoomId,
                unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
            )
            val nextStamp = Instant.fromEpochSeconds(
                maxOf(Clock.System.now().epochSeconds, (maxUpdated?.epochSeconds ?: 0L) + 1L)
            )
            ids.toList().distinct().chunked(500).forEach { chunk ->
                database.chatMessageDao().markUnresolvedOuterMarmotEventsAttempted(
                    chatRoomId = chatRoomId,
                    marmotGroupEventIds = chunk,
                    unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
                    attemptedAt = nextStamp,
                )
            }
        }

        autoReplayCandidatesForTest?.invoke(candidates.map { it.id })
        if (candidates.isEmpty()) {
            rotateAttempted(unindexableIds)
            return emptyList()
        }

        val deferredDirectMessages = mutableListOf<PendingMarmotDirectMessage>()
        val deferredEventIds = mutableSetOf<HexKey>()
        val attemptedIds = mutableSetOf<HexKey>()

        MarmotReindexSweep.run(
            stored = candidates.size,
            predatingMembership = 0,
            unresolved = candidates,
            replay = replay@{ groupEvent ->
                if (chatRoom.marmotProfile() == MarmotProfile.CURRENT) {
                    val engine = database.marmotEngine
                    if (routingIds.any { !engine.inbound.convergenceStatus(it).allowsOutboundWork }) {
                        return@replay
                    }
                    val liveGroups = routingIds.mapNotNull { engine.groupManager.getGroup(it) }
                    if (liveGroups.isNotEmpty() && liveGroups.none { userPublicKey in it.currentMemberIdentities() }) {
                        return@replay
                    }
                }
                attemptedIds.add(groupEvent.id)
                if (replayStoredProtocolMarkerIfPresent(groupEvent.id, chatRoomId, activeKeyPair, hostKeySeed, signer)) {
                    return@replay
                }
                val replayed = indexMarmotGroupEvent(
                    groupEvent = groupEvent,
                    chatRoomId = chatRoomId,
                    activeKeyPair = activeKeyPair,
                    hostKeySeed = hostKeySeed,
                    signer = signer,
                )
                replayed.pendingDirectMessage?.let { pending ->
                    deferredDirectMessages.add(pending)
                    deferredEventIds.add(groupEvent.id)
                }
            },
            isUnresolved = { groupEvent ->
                groupEvent.id !in deferredEventIds && isUnresolvedMarmotGroupEvent(groupEvent.id)
            },
        )
        rotateAttempted(attemptedIds + unindexableIds)
        return deferredDirectMessages
    }

    /**
     * Reads a room's stored kind:445 events again, oldest first.
     *
     * Relays impose no ordering, so a group event can arrive before the group is
     * able to read it: an application message encrypted under an epoch whose commit
     * has not landed yet, or a commit for an epoch ahead of the local one. Both are
     * stored and then dropped -- `MarmotInboundManager` refuses to apply an
     * out-of-epoch commit precisely so it does not half-mutate the group -- and
     * nothing revisits them once the missing event fills the gap. This is the
     * revisit, driven from the group's detail screen.
     *
     * Only events with nothing to show for them are replayed: no chat line at all,
     * or one of [ChatMessage.UNRESOLVED_MARMOT_TYPES]. Everything already read is
     * left untouched, which is what keeps the replay from disturbing a room where
     * there was nothing wrong. Within that set a replay is safe to repeat: the ids
     * of every row it writes are derived from the events themselves, commits that
     * are behind the current epoch are rejected as duplicates before they can touch
     * the group, and the one row with a generated id is reconciled by
     * [persistMarmotChatMessage].
     *
     * Passes repeat while a pass recovers something -- see [MarmotReindexSweep] --
     * because created_at order is not necessarily epoch order, and a commit
     * recovered by one pass can be what lets the next read the messages that were
     * waiting on it.
     *
     * Events from before this device joined are left out of the sweep entirely --
     * see [ChatRoom.predatesMembership]. They are the one part of the backlog a
     * replay can say something about in advance: no pass will ever read them, so
     * replaying them only spends a refused decrypt each time and reports every one
     * of them as a failure, on a room where nothing is wrong.
     *
     * What this cannot do is recover a message whose key is gone: an application
     * message the ratchet has already advanced past. Those stay unreadable however
     * often they are replayed.
     */
    open suspend fun reindexMarmotGroupEvents(
        chatRoomId: String,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): MarmotReindexReport {
        val userPublicKey = activeKeyPair.pubKey.toHex()
        val chatRoom = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom

        // The query's LIKE only narrows; the h tag is what decides the room, and the
        // h tag is one of the room's routing addresses -- its own id, or the ones the
        // routing table records. Sorted by CommitOrdering's own comparator rather
        // than left in createdAt order, so that where two commits compete for an
        // epoch the first one replayed is the one every other member also picked.
        val routingIds = database.marmotRoutingDao().findByChatRoomId(chatRoomId).map { it.routingId }.ifEmpty { listOf(chatRoomId) }
        val groupEvents = routingIds
            .flatMap { database.nostrEventDao().getMarmotGroupNostrEventsByChatRoomId(it) }
            .distinctBy { it.id }
            .mapNotNull { storedNostrEvent ->
                storedNostrEvent
                    .toGroupEvent(userPublicKey = userPublicKey)
                    ?.takeIf { it.groupId() in routingIds }
            }
            .sortedWith(CommitOrdering.comparator)

        // Held back rather than dropped from the report: they are counted in
        // `stored` and again on their own, so the screen can say a room is mostly
        // older than the member reading it instead of calling those events read.
        //
        // A room with no row to ask keeps every event, so a replay against one
        // does what it always did rather than quietly finding nothing to do.
        val (readable, predatingMembership) = groupEvents.partition { groupEvent ->
            chatRoom?.predatesMembership(Instant.fromEpochSeconds(groupEvent.createdAt)) != true
        }

        logger.i(
            "Reindex $chatRoomId: ${groupEvents.size} stored group event(s), " +
                "${predatingMembership.size} from before this device joined"
        )

        // Held commits are what a replay is most often for, and they are only ever
        // cleared by one applying -- see MarmotInboundManager.forgetPendingCommits.
        // A current-profile room holds nothing of the kind: its competing commits
        // are candidates in a convergence pass, which is closed here so the replay
        // runs against settled state rather than a branch a pass is about to drop.
        when (chatRoom?.marmotProfile()) {
            MarmotProfile.CURRENT -> {
                val engine = database.marmotEngine
                routingIds.forEach { routingId ->
                    engine.resolveConvergenceNow(routingId)
                }
                // Replay any already-decrypted governance envelopes stored in
                // MarmotInnerEvent whose commit was previously blocked (e.g. a bare
                // arrival wrote a refused MarmotGroupEvent row before the signed
                // carrier arrived). Because MLS consumes an application message's
                // sender ratchet on first decrypt, the outer kind:445 cannot be
                // decrypted a second time, so the stored inner envelope is what
                // unblocks the epoch before the main sweep runs.
                replayStoredGovernanceEnvelopes(
                    chatRoomId = chatRoomId,
                    activeKeyPair = activeKeyPair,
                )
            }
            else -> MarmotInboundManager.forgetPendingCommits(chatRoomId)
        }

        var recoveredDirectMessages = 0
        if (signer != null) {
            deferredRemoteDirectMessages(chatRoomId).forEach { pending ->
                runCatching {
                    if (completeRemoteDirectMessage(pending, activeKeyPair, signer) &&
                        !isUnresolvedMarmotGroupEvent(pending.groupEventId)
                    ) {
                        recoveredDirectMessages++
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    logger.w("Could not reopen deferred direct message ${pending.wrap.id}", it)
                }
            }
        }

        val resolvedByMessage = database.chatMessageDao().getResolvedMarmotGroupEventIds(
            chatRoomId = chatRoomId,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
        ).toSet()
        val unresolvedByMessage = database.chatMessageDao().getUnresolvedMarmotGroupEventIds(
            chatRoomId = chatRoomId,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
        ).toSet()
        val resolvedByInnerEvent = database.marmotInnerEventDao()
            .getMarmotGroupEventIdsByChatRoomId(chatRoomId)
            .filterNot { it in unresolvedByMessage }
        val resolved = resolvedByMessage + resolvedByInnerEvent

        val report = MarmotReindexSweep.run(
            stored = groupEvents.size,
            predatingMembership = predatingMembership.size,
            unresolved = readable.filterNot { it.id in resolved },
            replay = { groupEvent ->
                if (!replayStoredProtocolMarkerIfPresent(groupEvent.id, chatRoomId, activeKeyPair, hostKeySeed, signer)) {
                    val replayed = indexMarmotGroupEvent(
                        groupEvent = groupEvent,
                        chatRoomId = chatRoomId,
                        activeKeyPair = activeKeyPair,
                        hostKeySeed = hostKeySeed,
                        signer = signer,
                    )
                    if (replayed.pendingDirectMessage != null && signer != null) {
                        completeRemoteDirectMessage(replayed.pendingDirectMessage, activeKeyPair, signer)
                    }
                }
            },
            isUnresolved = { groupEvent -> isUnresolvedMarmotGroupEvent(groupEvent.id) },
        )
        return report.copy(
            unresolved = readable.count { it.id !in resolved } + recoveredDirectMessages,
            recovered = report.recovered + recoveredDirectMessages,
        ).also {
            logger.i("Reindex $chatRoomId: $it")
        }
    }

    /**
     * Replays stored [GovernanceCarrierEvent] / [OwnCommitEvent] inner events whose
     * target epoch matches the room's live MLS epoch, looping while the epoch advances.
     * Envelopes for other epochs are skipped so reindex never emits spurious refusals
     * for historical or future changes.
     */
    private suspend fun replayStoredGovernanceEnvelopes(
        chatRoomId: String,
        activeKeyPair: KeyPair,
    ) {
        val storedEnvelopes = database.marmotInnerEventDao()
            .getByChatRoomAndKinds(chatRoomId, listOf(GovernanceCarrierEvent.KIND, OwnCommitEvent.KIND))
        if (storedEnvelopes.isEmpty()) return

        var pass = 0
        while (pass < storedEnvelopes.size) {
            pass++
            val localChatRoom = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return
            val group = database.marmotEngine.groupFor(localChatRoom.routingId) ?: return
            if (!GovernanceGate.isGoverned(group)) return
            val epochBefore = group.epoch

            for (innerRow in storedEnvelopes) {
                val liveRoom = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return
                val liveGroup = database.marmotEngine.groupFor(liveRoom.routingId) ?: return
                val innerEvent = Event(
                    id = innerRow.id,
                    pubKey = innerRow.publicKey,
                    createdAt = innerRow.createdAt.epochSeconds,
                    kind = innerRow.kind,
                    tags = innerRow.tags,
                    content = innerRow.content,
                    sig = "",
                )
                val envelope = when (innerRow.kind) {
                    GovernanceCarrierEvent.KIND -> GovernanceCarrierEvent.statementOf(innerEvent)
                    OwnCommitEvent.KIND -> innerEvent
                    else -> null
                } ?: continue
                val envelopeEpoch = GovernanceEvents.epochOf(envelope)
                val isHistoricalOrTerminalCommit = envelopeEpoch != null && (
                    envelopeEpoch < liveGroup.epoch ||
                        (envelopeEpoch == liveGroup.epoch &&
                            (!liveGroup.isLocalMember() || liveGroup.currentGroupState().isDisbanded))
                    )
                if (isHistoricalOrTerminalCommit) {
                    val innerGroupEventId = innerRow.marmotGroupEventId
                    val innerCommit = GovernanceEvents.innerCommitOf(envelope)
                    if (innerGroupEventId != null && innerCommit != null) {
                        val marker = database.chatMessageDao().getChatMessagesByMarmotGroupEventId(innerGroupEventId)
                        val hasProtocolFailureMarker = marker != null &&
                            marker.messageType in ChatMessage.UNRESOLVED_MARMOT_TYPES &&
                            marker.marmotInnerEventId == innerRow.id &&
                            marker.directMessageRecipientPublicKey == null
                        if (hasProtocolFailureMarker) {
                            val innerCommitStoredAndApplied = (
                                database.marmotGroupEventDao().getMarmotGroupEventById(innerCommit.id) != null &&
                                    database.chatMessageDao().getChatMessagesByMarmotGroupEventId(innerCommit.id)?.messageType.let { type ->
                                        type != ChatMessage.TYPE_CHANGE_NOT_APPLIED &&
                                            type !in ChatMessage.UNRESOLVED_MARMOT_TYPES
                                    }
                                ) ||
                                database.marmotCommitResultDao().getMarmotCommitRequestById(innerCommit.id)?.confirmedAt != null
                            if (innerCommitStoredAndApplied) {
                                try {
                                    if ((!liveGroup.currentGroupState().isDisbanded && liveGroup.isLocalMember()) ||
                                        liveRoom.chatRoom.leftGroupAt == null
                                    ) {
                                        val priorAdmins = liveRoom.localParticipants
                                            .mapNotNull { lp ->
                                                lp.participant.participantPublicKey.takeIf {
                                                    lp.participant.deletedAt == null && lp.participant.adminAt != null
                                                }
                                            }
                                            .toSet()
                                        val commitMembershipDelta = when (innerRow.kind) {
                                            GovernanceCarrierEvent.KIND ->
                                                GovernanceStatementEvent.parse(envelope)?.change?.let { change ->
                                                    change.adds.map { it.account.lowercase() }.toSet() +
                                                        change.removes.map { it.lowercase() }.toSet()
                                                }.orEmpty()
                                            OwnCommitEvent.KIND -> {
                                                val liveMembersLower = liveGroup.currentMemberIdentities().map { it.lowercase() }.toSet()
                                                if (envelope.pubKey.lowercase() !in liveMembersLower) {
                                                    setOf(envelope.pubKey.lowercase())
                                                } else {
                                                    emptySet()
                                                }
                                            }
                                            else -> emptySet()
                                        }
                                        MarmotInboundManager.processGroupMembershipChanges(
                                            database = database,
                                            mlsGroup = liveGroup,
                                            localChatRoom = liveRoom,
                                            announceAdditions = true,
                                            priorAdmins = priorAdmins,
                                            commitMembershipDelta = commitMembershipDelta,
                                            commitCreatedAt = Instant.fromEpochSeconds(innerCommit.createdAt),
                                        )
                                    }
                                    if (database.marmotGroupEventDao().getMarmotGroupEventById(innerCommit.id) != null &&
                                        database.chatMessageDao().getChatMessagesByMarmotGroupEventId(innerCommit.id) == null
                                    ) {
                                        persistMarmotChatMessage(
                                            ChatMessage(
                                                giftWrapPayloadId = null,
                                                marmotGroupEventId = innerCommit.id,
                                                marmotInnerEventId = null,
                                                messageType = "processedCommit",
                                                senderPublicKey = innerCommit.pubKey,
                                                isUserMessage = false,
                                                chatRoomId = chatRoomId,
                                                createdAt = MessageTime.claimed(innerCommit.createdAt),
                                                content = "Processed Commit in epoch ${liveGroup.epoch}",
                                            )
                                        )
                                    }
                                    database.chatMessageDao().deleteProtocolFailureMarkerByMarmotGroupEventId(
                                        marmotGroupEventId = innerGroupEventId,
                                        marmotInnerEventId = innerRow.id,
                                        unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
                                    )
                                    database.chatMessageDao().deleteUnresolvedByMarmotGroupEventId(
                                        marmotGroupEventId = innerGroupEventId,
                                        unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
                                    )
                                } catch (t: Throwable) {
                                    if (t is CancellationException ||
                                        t is mobi.giza.compose.security.DatabaseStateRollbackException
                                    ) {
                                        throw t
                                    }
                                    logger.w("Governance recovery failed for ${innerRow.id.take(8)}…: ${t.message}", t)
                                }
                            }
                        }
                    }
                    continue
                }
                if (envelopeEpoch != liveGroup.epoch) continue
                if (activeKeyPair.pubKey.toHex() !in liveGroup.currentMemberIdentities() ||
                    liveGroup.currentGroupState().isDisbanded
                ) {
                    continue
                }

                val epochBeforeEnvelope = liveGroup.epoch
                try {
                    admitEnvelopedCommit(
                        localChatRoom = liveRoom,
                        envelope = envelope,
                        activeKeyPair = activeKeyPair,
                    )
                    val afterGroup = database.marmotEngine.groupFor(liveRoom.routingId)
                    val commitLanded = afterGroup != null && (
                        afterGroup.epoch > epochBeforeEnvelope ||
                            !afterGroup.isLocalMember() ||
                            afterGroup.currentGroupState().isDisbanded
                        )
                    if (commitLanded) {
                        innerRow.marmotGroupEventId?.let { gid ->
                            database.chatMessageDao().deleteProtocolFailureMarkerByMarmotGroupEventId(
                                marmotGroupEventId = gid,
                                marmotInnerEventId = innerRow.id,
                                unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
                            )
                            database.chatMessageDao().deleteUnresolvedByMarmotGroupEventId(
                                marmotGroupEventId = gid,
                                unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
                            )
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException ||
                        t is mobi.giza.compose.security.DatabaseStateRollbackException
                    ) {
                        throw t
                    }
                    logger.w("Governance replay failed for ${innerRow.id.take(8)}…: ${t.message}", t)
                    innerRow.marmotGroupEventId?.let { gid ->
                        val groupEventRow = database.marmotGroupEventDao().getMarmotGroupEventById(gid)
                        val existing = database.chatMessageDao().getChatMessagesByMarmotGroupEventId(gid)
                        if (groupEventRow != null &&
                            (existing == null || existing.messageType in ChatMessage.UNRESOLVED_MARMOT_TYPES)
                        ) {
                            persistMarmotChatMessage(
                                ChatMessage(
                                    content = "Undecryptable Message",
                                    messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                                    chatRoomId = chatRoomId,
                                    senderPublicKey = innerRow.publicKey,
                                    isUserMessage = innerRow.publicKey == activeKeyPair.pubKey.toHex(),
                                    giftWrapPayloadId = null,
                                    marmotGroupEventId = gid,
                                    marmotInnerEventId = innerRow.id,
                                    createdAt = MessageTime.claimed(groupEventRow.createdAt),
                                )
                            )
                        }
                    }
                }
            }

            val epochAfter = database.marmotEngine.groupFor(localChatRoom.routingId)?.epoch ?: return
            if (epochAfter == epochBefore) break
        }
    }

    /**
     * Whether one group event still has nothing to show for it, asked again after
     * a replay to see whether that replay achieved anything.
     *
     * Some events can never leave this state and will be swept every time: a commit
     * rejected as a duplicate writes no line, and neither does a commit this device
     * sent, whose line was written against the send rather than the event. Both cost
     * one refused decrypt per sweep, which is cheaper than a bookkeeping column that
     * would have to be migrated in.
     */
    private suspend fun isUnresolvedMarmotGroupEvent(groupEventId: String): Boolean {
        val chatMessage = database.chatMessageDao().getChatMessagesByMarmotGroupEventId(groupEventId)
        if (chatMessage != null) {
            return chatMessage.messageType in ChatMessage.UNRESOLVED_MARMOT_TYPES
        }
        return !database.marmotInnerEventDao().existsForMarmotGroupEventId(groupEventId)
    }

    private fun canReplayProtocolKind(
        kind: Int,
        activeKeyPair: KeyPair,
        effectiveHostSeed: ByteArray?,
        signer: NostrSigner?,
    ): Boolean = when {
        ConfederationSigningEvents.isSigningKind(kind) || ConfederationRitualEvents.isRitualKind(kind) ->
            effectiveHostSeed != null && (activeKeyPair.privKey != null || signer != null)
        DkgRitualEvents.isDkgRitualKind(kind) ||
            ShareRefreshEvents.isShareRefreshKind(kind) ||
            ShareRepairEvents.isShareRepairKind(kind) ||
            mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.isMessageKind(kind) ||
            InboxKeyRitualEvents.isInboxKeyKind(kind) ||
            kind in GroupEcdhEvents.ALL ->
            effectiveHostSeed != null
        else -> true
    }

    /**
     * Retries a silent protocol event whose outer MLS layer was already decrypted into
     * `MarmotInnerEvent` but whose handler threw on an earlier attempt (marked with an
     * unresolved [ChatMessage] carrying `marmotInnerEventId` and `directMessageRecipientPublicKey == null`).
     */
    private suspend fun replayStoredProtocolMarkerIfPresent(
        groupEventId: HexKey,
        chatRoomId: String,
        activeKeyPair: KeyPair,
        hostKeySeed: ByteArray? = null,
        signer: NostrSigner? = null,
    ): Boolean {
        val row = database.chatMessageDao().getChatMessagesByMarmotGroupEventId(groupEventId) ?: return false
        if (row.messageType !in ChatMessage.UNRESOLVED_MARMOT_TYPES) return false
        val innerId = row.marmotInnerEventId ?: return false
        if (row.directMessageRecipientPublicKey != null) return false
        val innerRow = database.marmotInnerEventDao().getById(innerId) ?: return false
        if (innerRow.marmotGroupEventId != groupEventId || innerRow.chatRoomId != chatRoomId) return false
        if (row.senderPublicKey.isNotEmpty() && !innerRow.publicKey.equals(row.senderPublicKey, ignoreCase = true)) {
            return false
        }
        if (innerRow.kind == GiftWrapEvent.KIND ||
            innerRow.kind == OwnCommitEvent.KIND ||
            innerRow.kind == GovernanceCarrierEvent.KIND
        ) {
            return false
        }
        val innerEvent = Event(
            id = innerRow.id,
            pubKey = innerRow.publicKey,
            createdAt = innerRow.createdAt.epochSeconds,
            kind = innerRow.kind,
            tags = innerRow.tags,
            content = innerRow.content,
            sig = "",
        )
        val canonicalId = EventHasher.hashId(
            pubKey = innerEvent.pubKey,
            createdAt = innerEvent.createdAt,
            kind = innerEvent.kind,
            tags = innerEvent.tags,
            content = innerEvent.content,
        )
        if (!innerRow.id.equals(canonicalId, ignoreCase = true)) return false
        if (MarmotDirectMessage.wrapInside(innerEvent) != null) return false
        val effectiveHostSeed = hostKeySeed ?: activeKeyPair.privKey
        if (!canReplayProtocolKind(innerRow.kind, activeKeyPair, effectiveHostSeed, signer)) return false
        val localChatRoom = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return false
        beforeProtocolDispatchForTest?.invoke(innerEvent)
        dispatchProtocolInnerEvent(
            localChatRoom = localChatRoom,
            innerEvent = innerEvent,
            activeKeyPair = activeKeyPair,
            effectiveHostSeed = effectiveHostSeed,
            hostKeySeed = hostKeySeed,
            signer = signer,
        )
        afterProtocolDispatchForTest?.invoke(innerEvent)
        database.chatMessageDao().deleteProtocolFailureMarkerByMarmotGroupEventId(
            marmotGroupEventId = groupEventId,
            marmotInnerEventId = innerId,
            unresolvedTypes = ChatMessage.UNRESOLVED_MARMOT_TYPES,
        )
        return true
    }

    /**
     * Files an arriving NIP-17 chat message so it shows up in the room's feed.
     *
     * Two arrivals are deliberately not filed:
     *
     * - A message already filed under this payload id (`giftWrapPayloadId == payload.id`), or
     * - A duplicate copy (own-account or peer-authored) whose canonical `rumorEventId()` was
     *   already stored on send or via another gift wrap / seal for the same rumor.
     *
     * Own-account arrivals imported from another device of the same identity are filed with
     * `isUserMessage = true` so sent history reconciles cleanly without unread noise. A note to
     * self -- whose every message is the user's own -- depends on exactly this
     * (docs/notes-to-self.md, D3). Such a line is linked to [wrapEventId], the wrap it arrived
     * in, when that is known: it is how the line's tick knows a relay holds it, with no send
     * attempt on this device (D6).
     */
    internal suspend fun persistInboundChatMessage(
        decryptedGiftWrapPayload: GiftWrapPayload,
        activeKeyPair: KeyPair,
        wrapEventId: HexKey? = null,
    ) {
        if (database.chatMessageDao().getChatMessageByRoomAndGiftWrapPayloadId(
                decryptedGiftWrapPayload.chatRoomId,
                decryptedGiftWrapPayload.id,
            ) != null
        ) {
            logger.d("Chat message for payload ${decryptedGiftWrapPayload.id} is already filed")
            return
        }

        val isOwnAccount = decryptedGiftWrapPayload.publicKey.equals(activeKeyPair.pubKey.toHex(), ignoreCase = true)
        val canonicalRumorId = decryptedGiftWrapPayload.rumorEventId()
        if (!canonicalRumorId.equals(decryptedGiftWrapPayload.id, ignoreCase = true) &&
            database.chatMessageDao().getChatMessageByRoomAndGiftWrapPayloadId(
                decryptedGiftWrapPayload.chatRoomId,
                canonicalRumorId,
            ) != null
        ) {
            logger.d("Chat message for canonical rumor $canonicalRumorId is already filed")
            return
        }

        val duplicateFiled = database.giftWrapPayloadDao()
            .getFiledSameRumorCandidates(
                chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                kind = decryptedGiftWrapPayload.kind,
                publicKey = decryptedGiftWrapPayload.publicKey,
                createdAt = decryptedGiftWrapPayload.createdAt,
                content = decryptedGiftWrapPayload.content,
                excludeId = decryptedGiftWrapPayload.id,
            )
            .any { existing -> existing.rumorEventId().equals(canonicalRumorId, ignoreCase = true) }
        if (duplicateFiled) {
            logger.d("Chat message for duplicate gift wrap rumor $canonicalRumorId is already filed")
            return
        }

        val replyToEvent = mobi.giza.compose.nostr.ChatReplies
            .extractReplyTargetEventId(decryptedGiftWrapPayload.tags, allowUnmarked = true)
            ?.takeUnless { it.equals(canonicalRumorId, ignoreCase = true) }

        val chatMessageId = database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = decryptedGiftWrapPayload.publicKey,
                isUserMessage = isOwnAccount,
                giftWrapPayloadId = decryptedGiftWrapPayload.id,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                replyToEventId = replyToEvent,
                // A file message's content is its URL, which the attachment shows; the line has no words.
                content = if (decryptedGiftWrapPayload.kind == FILE_MESSAGE_KIND) "" else decryptedGiftWrapPayload.content,
                // The rumor's own timestamp, not the wrap's -- NIP-17 fuzzes the
                // wrap and the seal by up to two days to frustrate correlation, and
                // ordering the feed by that would shuffle the conversation. Held
                // back from the future (docs/message-timestamps.md, F5).
                createdAt = MessageTime.claimed(decryptedGiftWrapPayload.createdAt),
                expiresAt = decryptedGiftWrapPayload.expiresAt,
            )
        )

        if (isOwnAccount && wrapEventId != null && database.nostrEventDao().getNostrEventById(wrapEventId) != null) {
            database.chatMessageNostrEventRelationDao().upsert(
                ChatMessageNostrEventRelation(chatMessageId = chatMessageId, nostrEventId = wrapEventId)
            )
        }
    }

    /** Whether [payload] is a note to self of the active user's that they have since deleted (D8). */
    private suspend fun isDeletedNoteToSelf(payload: GiftWrapPayload, activeKeyPair: KeyPair): Boolean {
        if (payload.kind != ChatMessageEvent.KIND) return false
        val me = activeKeyPair.pubKey.toHex()
        if (!payload.publicKey.equals(me, ignoreCase = true)) return false
        if (!NotesToSelf.isNotesRoomOf(payload.chatRoomId, me)) return false
        return payload.rumorEventId().lowercase() in NotesToSelfDeletion.deletedRumorIds(database, payload.chatRoomId, me)
    }

    /**
     * The NIP-17 room a decrypted payload belongs to, standing it up if this is the
     * first the device has heard of the group.
     *
     * Membership under NIP-17 *is* the p-tag set on the message, and the room id is
     * the aggregate of it, so any payload that routes here carries everything the
     * room needs. Creating a group locally sends nothing to anyone, which is why the
     * first arrival for a group is just as likely to be a key ceremony as a message.
     */
    /**
     * A Welcome for a group this device holds under another of its profiles, refused, with a line in
     * the holder's room (docs/two-profiles-in-one-group.md, slice 0; Mantra's 679d5249).
     *
     * The line goes in the room that exists, because it is the only place on this device the group
     * has, and its holder is the one who can act: leave, or tell the inviter which profile to invite.
     * The inviter's device sees nothing of this and believes the invite landed, so the line names all
     * three. The invitee's key package is left unconsumed, as the branch always left it; another
     * Welcome for it arrives here again and writes another line.
     */
    private suspend fun refuseWelcomeForOtherProfile(
        chatRoomId: String,
        holderPublicKey: HexKey,
        inviteePublicKey: HexKey,
        inviterPublicKey: HexKey,
    ) {
        logger.w(
            "Refusing a welcome to ${chatRoomId.take(12)} for ${inviteePublicKey.take(8)}: this device holds " +
                "the group as ${holderPublicKey.take(8)}, another of its profiles"
        )

        suspend fun nameOf(publicKey: HexKey): String =
            database.profileDao().getProfileByPublicKey(publicKey)?.humanReadableNameOrPubkey()
                ?: publicKey.shortened()

        database.chatMessageDao().upsert(
            ChatMessage(
                content = "${nameOf(inviterPublicKey)} invited ${nameOf(inviteePublicKey)}, another profile on this " +
                    "device, to this group. The invitation was not taken up: this device already holds the group " +
                    "as ${nameOf(holderPublicKey)}, and holds a group once.",
                messageType = ChatMessage.TYPE_WELCOME_REFUSED_OTHER_PROFILE,
                chatRoomId = chatRoomId,
                senderPublicKey = holderPublicKey,
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                createdAt = Clock.System.now(),
            )
        )
    }

    private suspend fun getOrCreateNip17ChatRoom(
        decryptedGiftWrapPayload: GiftWrapPayload,
        activeKeyPair: KeyPair,
        nostrEventId: String,
        relayURL: String,
        profilePublicKeysToSync: MutableMap<String, MutableSet<String>>,
    ): LocalChatRoom? {
        database.chatRoomDao().findChatRoomById(decryptedGiftWrapPayload.chatRoomId)?.let { existing ->
            // Only the ritual's proposal carries the group's name, and a member catching up reads the
            // backlog newest first -- so the room is usually made from somebody's round message and
            // starts out nameless (Curare's fix: three of its desktop run's seven stayed so). Named
            // by whichever message carries one, and only while it has none.
            val subject = decryptedGiftWrapPayload.parseSubject()
            if (existing.chatRoom.subject != null || subject == null) return existing

            database.chatRoomDao().nameIfUnnamed(existing.chatRoom.id, subject)
            return database.chatRoomDao().findChatRoomById(existing.chatRoom.id)
        }

        val participants = decryptedGiftWrapPayload.participantPTags().map {
            // Their inbox, else the sender's hint; never the relay this wrap came in on
            // (docs/nip17-inbox-routing.md, Phase 4).
            Participant(
                participantPublicKey = it.pubKey,
                chatRoomId = decryptedGiftWrapPayload.chatRoomId,
                relayHint = DmRelayRouting.inboxHintFor(database, it.pubKey) ?: it.relayHint?.url
            )
        }

        if (participants.none { it.participantPublicKey == activeKeyPair.pubKey.toHex() }) {
            logger.w("Payload ${decryptedGiftWrapPayload.id} builds a room this device isn't in")
            return null
        }

        // Both ChatRoom.userPublicKey and Participant.participantPublicKey are
        // foreign keys onto Profile, so every member needs a row before either.
        participants.forEach { participant ->
            if (database.profileDao().getProfileByPublicKey(participant.participantPublicKey) == null) {
                database.profileDao().insertPlaceholderProfile(
                    Profile(
                        displayName = "LOADING...",
                        publicKey = participant.participantPublicKey,
                        createdAt = GENESIS_AT,
                        nostrEventId = nostrEventId, // Will get overwritten by sync
                    )
                )
                profilePublicKeysToSync.getOrPut(relayURL) { mutableSetOf() }
                    .add(participant.participantPublicKey)
            }
        }

        database.chatRoomDao().upsert(
            ChatRoom(
                id = decryptedGiftWrapPayload.chatRoomId,
                userPublicKey = activeKeyPair.pubKey.toHex(),
                subject = decryptedGiftWrapPayload.parseSubject(),
                description = null,
                createdAt = decryptedGiftWrapPayload.createdAt,
                initialGiftWrapPayloadId = decryptedGiftWrapPayload.id,
                mlsGroupState = null
            )
        )

        database.participantDao().upsert(participants)
        mobi.giza.compose.managers.ChatReactionManager.replayStoredNip17Reactions(
            database = database,
            chatRoomId = decryptedGiftWrapPayload.chatRoomId,
        )

        return database.chatRoomDao().findChatRoomById(decryptedGiftWrapPayload.chatRoomId)
    }

    /**
     * Persist the rescheduling using a transaction so that we are assured of the existence of the
     * [ChatMessageBroadcastNostrEventRequestRelation] when we produce the [mobi.giza.compose.database.model.BroadcastNostrEventReceipt]
     */
    @Transaction
    open suspend fun rescheduleBroadcastNostrEventRequests(broadcastNostrEventRequests: List<BroadcastNostrEventRequest>) {
        val linkPreviewSettingsStore = mobi.giza.compose.database.repository.LinkPreviewSettingsStore(database)
        // Check if any previous chatMessageBroadcastNostrEventRequestRelationDao exists for this nostrEventId...
        broadcastNostrEventRequests.forEach { broadcastNostrEventRequest ->
            if (linkPreviewSettingsStore.isBroadcastEventRevoked(broadcastNostrEventRequest.nostrEventId)) {
                return@forEach
            }
            val broadcastNostrEventRequestId = database.broadcastNostrEventRequestDao().upsert(
                broadcastNostrEventRequest
            )

            database.chatMessageDao().getChatMessagesByMarmotGroupEventId(
                marmotGroupEventId = broadcastNostrEventRequest.nostrEventId
            )?.let { chatMessage ->
                database.chatMessageBroadcastNostrEventRequestRelationDao().upsert(
                    ChatMessageBroadcastNostrEventRequestRelation(
                        broadcastNostrEventRequestId = broadcastNostrEventRequestId,
                        chatMessageId = chatMessage.id
                    )
                )
            }
        }
    }

    private fun summarizeGroupEventResult(result: GroupEventResult): String = when (result) {
        is GroupEventResult.ApplicationMessage ->
            "ApplicationMessage(group=${result.groupId.take(8)}…, epoch=${result.epoch}, leaf=${result.senderLeafIndex}, len=${result.innerEventJson.length})"
        is GroupEventResult.CommitProcessed ->
            "CommitProcessed(group=${result.groupId.take(8)}…, epoch=${result.newEpoch})"
        is GroupEventResult.Error ->
            "Error(group=${result.groupId?.take(8)}…, message=${result.message})"
        else -> result::class.simpleName ?: "GroupEventResult"
    }

    companion object {
        private const val MAX_AUTO_REPLAY_EVENTS = 100

        /** NIP-17's file message (quartz's `ChatMessageEncryptedFileHeaderEvent`). */
        private const val FILE_MESSAGE_KIND = com.vitorpamplona.quartz.nip17Dm.files.ChatMessageEncryptedFileHeaderEvent.KIND
    }


    /**
     * The files a Marmot message carries, recorded to be fetched (docs/p2p-media-webtorrent.md,
     * Phase 6). Only rows: the fetching is the transfer engine's, outside this transaction. A
     * message the sender's own device sent keeps the row it wrote. Malformed metadata never fails
     * the message, while database persistence failures propagate so the enclosing transaction
     * rolls back cleanly instead of committing a message without its attachment rows.
     */
    internal suspend fun recordGroupAttachments(
        chatRoomId: String,
        innerEvent: com.vitorpamplona.quartz.nip01Core.core.Event,
        epoch: Long,
        messageExpiresAt: kotlin.time.Instant? = null,
    ) {
        if (innerEvent.kind != com.vitorpamplona.quartz.nipC7Chats.ChatEvent.KIND) return
        if (innerEvent.tags.none { it.isNotEmpty() && it[0] == "imeta" }) return
        val records = try {
            mobi.giza.compose.nostr.media.AttachmentRecords.fromGroupMessage(
                messageEventId = innerEvent.id.lowercase(),
                chatRoomId = chatRoomId,
                tags = innerEvent.tags,
                epoch = epoch,
                sentAt = kotlin.time.Instant.fromEpochSeconds(innerEvent.createdAt),
                messageExpiresAt = messageExpiresAt,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w("Could not parse the attachments of ${innerEvent.id.take(8)}…: ${e.message}")
            return
        }
        records.forEach { database.chatAttachmentDao().insertIfAbsent(it) }
    }

    /**
     * The file a NIP-17 kind-15 message carries, recorded to be fetched (Phase 6), once its room
     * has been filed with the message. A row for a room that does not exist would fail the
     * transaction, so one that is somehow missing is skipped. Malformed metadata is skipped, while
     * database persistence failures propagate so the enclosing transaction rolls back cleanly.
     */
    internal suspend fun recordFileMessageAttachment(payload: mobi.giza.compose.database.model.GiftWrapPayload) {
        if (payload.kind != com.vitorpamplona.quartz.nip17Dm.files.ChatMessageEncryptedFileHeaderEvent.KIND) return
        if (database.chatRoomDao().findChatRoomById(payload.chatRoomId) == null) return
        val record = try {
            mobi.giza.compose.nostr.media.AttachmentRecords.fromFileMessage(
                messageEventId = payload.id,
                chatRoomId = payload.chatRoomId,
                content = payload.content,
                tags = payload.tags,
                sentAt = payload.createdAt,
                messageExpiresAt = payload.expiresAt,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w("Could not parse the attachment of ${payload.id.take(8)}…: ${e.message}")
            return
        }
        record?.let { database.chatAttachmentDao().insertIfAbsent(it) }
    }
}