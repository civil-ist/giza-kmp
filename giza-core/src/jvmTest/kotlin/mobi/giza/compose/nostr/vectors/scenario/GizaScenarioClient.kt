package mobi.giza.compose.nostr.vectors.scenario

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.managers.GIZA_ORDINARY_SUPPORTED_COMPONENTS
import mobi.giza.compose.managers.MarmotEngine
import mobi.giza.compose.managers.MarmotRoomIdentity
import mobi.giza.compose.managers.NotaryEngine
import mobi.giza.compose.managers.MarmotStandIn
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays

/**
 * One scenario client: a whole Giza app over its own in-memory database, driven by hand.
 *
 * Nothing runs in the background. Every step the app's workers would take is taken here,
 * through the same calls they make: a queued message is encrypted by
 * `encryptAndSendMarmotInnerEvent`, a Welcome is sealed by `sealGiftWrapPayload`, a commit is
 * installed by the relay OK `broadcastProcessed` plays, and everything inbound arrives through
 * `storeNostrEvent`, the sync funnel. The adapter decides only *when*, which is what a vector is.
 */
internal class GizaScenarioClient(
    val label: String,
    private val bus: ScenarioRelayBus,
    private val labelOf: (HexKey) -> String,
    /**
     * The account this client is a device of: the scenario's topology names it, and a client of a
     * vector without one is its own account. Devices of one account share its key, as MDK's harness
     * seeds the key from the account label (subject.rs, `new_with_topology_and_witness_mode`).
     */
    val account: String = label,
    /**
     * Who a Welcome sealed here goes to: the client that published the KeyPackage it consumed, or
     * failing that every device of the recipient account. Null leaves it to [labelOf].
     */
    private val welcomeRecipients: (keyPackageEventId: String?, recipient: HexKey?) -> Set<String>? = { _, _ -> null },
    /**
     * The scenario's clock, shared by every client as MDK's harness shares one convergence clock:
     * a pass closes when `advance_time` moves it past the pass's cutoff, or at a tick. Null is the
     * engine's own clock.
     */
    private val convergenceClock: (() -> Long)? = null,
) {
    val keyPair = mdkIdentity(account)
    val hex: HexKey = keyPair.pubKey.toHexKey()
    private val signer = NostrSignerInternal(keyPair)

    val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    /**
     * Whether this client's build advertises `0x800d`. MDK's harness clients do not until
     * `set_account_devices_support` turns it on and restarts them (client.rs,
     * `harness_supported_app_components`), so neither do these.
     */
    var supportsAccountDevices: Boolean = false
        private set

    private val supportedComponents: List<Int>
        get() = if (supportsAccountDevices) {
            GIZA_ORDINARY_SUPPORTED_COMPONENTS
        } else {
            GIZA_ORDINARY_SUPPORTED_COMPONENTS - AccountDevicesV1.COMPONENT_ID
        }

    init {
        // Every engine this database makes, the first and each relaunch, advertises what the
        // client's build supports at that moment (MarmotEngine.ordinarySupportedComponents).
        db.prepareMarmotEngineForIdentity(identityToken = this) { database ->
            MarmotEngine(database, ordinarySupportedComponents = supportedComponents, convergenceClock = convergenceClock)
        }
    }

    /** Every KeyPackage event this client has published, for routing the Welcomes that consume them. */
    val publishedKeyPackageIds = mutableSetOf<String>()

    /** What one run of the process holds: [restart] ends it and starts the next over [db]. */
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    var chat = DatabaseChatRepository(db, scope)
        private set
    private var nostr = DatabaseNostrRepository(db, scope)
    private var marmot = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

    /** This client's newest signed KeyPackage, as a relay would hand it to an inviter. */
    lateinit var keyPackage: Event
        private set

    /** A commit, or a founding's Welcomes, waiting for `acknowledge_outbound`. */
    class Publication(val label: String?, val roomId: String, val commitEventId: String?, val welcomePayloadIds: List<String>)

    val publications = mutableListOf<Publication>()

    /** Outbound events already put on the bus or held as a publication: the outbox is read by difference. */
    private val handled = mutableSetOf<String>()

    /** Welcomes of a founding no relay took: never sealed. */
    private val abandonedWelcomes = mutableSetOf<String>()

    /** Inbound events the app refused, for a failure message to name. */
    val refusals = mutableListOf<String>()

    suspend fun start(everyone: List<GizaScenarioClient>) {
        holdSettlerForTicks()
        everyone.distinctBy { it.hex }.forEach { MarmotStandIn.seedProfile(db, it.hex, it.account) }
        publishKeyPackage()
    }

    /**
     * The background settler would close passes on the wall clock; the adapter closes them at
     * tick boundaries instead, through the app's own forced settle. A setting of the engine's,
     * so every engine a relaunch makes needs it again.
     */
    private fun holdSettlerForTicks() {
        db.marmotEngine.convergenceSettleTickMsForTest = Long.MAX_VALUE / 4
        // Likewise the own-leaf refresh: `self_update` takes it, never the wall clock.
        db.marmotEngine.leafCapabilityRefreshBaseDelayMsForTest = Long.MAX_VALUE / 4
    }

    /**
     * `set_account_devices_support`: the client switches to a build that does or does not
     * advertise `0x800d`, which takes effect when it restarts, as MDK's harness does it
     * (subject.rs, `set_account_devices_support`). On the way up its notary would find its
     * KeyPackage no longer says what the build supports and publish one that does
     * (`NotaryEngine.hasRequiredOrdinaryComponents`); that is done here, as the notary does not run.
     */
    suspend fun setAccountDevicesSupport(supported: Boolean) {
        supportsAccountDevices = supported
        restart()
        val active = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(hex).filter { !it.consumed && !it.rotated }
        if (active.none { NotaryEngine.hasRequiredOrdinaryComponents(it.tlsEncodedMarmotKeyPackage, supportedComponents) }) {
            publishKeyPackage()
        }
    }

    /**
     * `self_update`, in the one shape Giza makes: the refresh that adds what the build supports
     * and the leaf does not advertise (`MarmotOutboundDao.refreshOwnLeafCapabilities`).
     */
    suspend fun selfUpdate(publication: String?, roomId: String) {
        val room = requireRoom(roomId)
        publishing(publication, roomId) {
            val staged = db.marmotOutboundDao().refreshOwnLeafCapabilities(room, Relays.DefaultDMRelayList.map { it.url })
            if (!staged) throw ScenarioStepFailure("$label's leaf already advertises what its build supports: Giza makes no other self-update")
        }
    }

    /**
     * `restart_client`: the process ends and the app launches again over the same storage.
     *
     * Ending it cancels every coroutine this run started -- the repositories' deferred retries
     * -- and retires the Marmot engine with all it held in memory ([GizaDatabase.relaunchMarmotEngine]).
     * The launch makes new repositories over the same database, and the engine's first use
     * restores it from the rows, as the app's first Marmot call after a cold start does.
     *
     * What survives is what MDK's restart keeps (client.rs, `HarnessClient::restart`): storage,
     * and the bus. What this client had published already is on the bus, and what was addressed
     * to it waits in its inbox. What it drops is its undrained event window, `pending_events`:
     * whatever happened before the restart that no `observe` read is not reported after it.
     *
     * A commit no relay has acknowledged is durable here -- its obligation and its broadcast row
     * -- and the restored gate holds it again, so it stays a publication: its acknowledgement is a
     * relay's OK, which reaches a relaunched app as it would have reached the old one. MDK's
     * harness instead retires a pre-restart pending ref and confirms nothing on an accepted
     * acknowledgement of it; no vector at this pin acknowledges across a restart.
     */
    suspend fun restart() {
        window.capture()
        window.clear()
        scope.cancel()
        db.relaunchMarmotEngine()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        chat = DatabaseChatRepository(db, scope)
        nostr = DatabaseNostrRepository(db, scope)
        marmot = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
        holdSettlerForTicks()
        db.marmotEngine.ensureRestored()
    }

    fun close() {
        scope.cancel()
        db.close()
    }

    // --- KeyPackages ---------------------------------------------------------------------

    private suspend fun publishKeyPackage() {
        marmot.publishMarmotKeyPackageBundle(keyPair, setOf(MarmotProfile.CURRENT))
        val unsigned = db.unsignedNostrEventDao().observeUnsignedNostrEvents(hex).first().single { it.kind == KeyPackageEvent.KIND }
        val signed = NostrSignerSync(keyPair).signNormal<KeyPackageEvent>(
            createdAt = unsigned.createdAt.epochSeconds, kind = unsigned.kind, tags = unsigned.tags, content = unsigned.content,
        )
        db.nostrDao().publishNostrEvent(unsigned, signed.toRow(), Relays.DefaultDMRelayList.map { it.url }, keyPair)
        handled += signed.id
        keyPackage = signed
        publishedKeyPackageIds += signed.id
    }

    /** A Welcome consumes the package it was made for; the notary would publish the next one. */
    private suspend fun republishConsumedKeyPackage() {
        val bundles = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(hex)
        if (bundles.none { !it.consumed && !it.rotated }) publishKeyPackage()
    }

    /** [invitee]'s current package, ingested here as a relay query would deliver it. */
    suspend fun fetchKeyPackage(invitee: GizaScenarioClient) =
        storeInbound(invitee.keyPackage).let {
            checkNotNull(db.marmotKeyPackageDao().getMarmotKeyPackageById(invitee.keyPackage.id)) { "$label did not index ${invitee.label}'s KeyPackage" }
        }

    // --- Rooms ---------------------------------------------------------------------------

    suspend fun room(roomId: String): LocalChatRoom? =
        db.chatRoomDao().findChatRoomById(roomId)?.takeIf { it.chatRoom.leftGroupAt == null }

    suspend fun requireRoom(roomId: String): LocalChatRoom =
        room(roomId) ?: throw ScenarioStepFailure("$label is not in room ${roomId.take(8)}")

    suspend fun liveGroup(roomId: String): MlsGroup? {
        val room = room(roomId) ?: return null
        return runCatching { db.marmotEngine.groupFor(room.routingId) }.getOrNull()
    }

    // --- Outbound ------------------------------------------------------------------------

    private suspend fun pendingOutbound(): List<NostrEvent> =
        db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByStatus(BroadcastStatus.PENDING)
            .map { it.nostrEventId }.distinct()
            .filter { it !in handled }
            .mapNotNull { db.nostrEventDao().getNostrEventById(it) }

    private suspend fun isCommit(eventId: String) = db.marmotCommitResultDao().getMarmotCommitRequestById(eventId) != null

    private suspend fun unsealedWelcomes() =
        db.giftWrapPayloadDao().getUnsealedByPublicKey(hex).filter { it.kind == 444 && it.id !in abandonedWelcomes }.map { it.id }

    /**
     * Runs [operation] and holds what it put on the wire under [publication]: the commit, still
     * unapplied behind its obligation, or for a founding the Welcomes it queued at once.
     */
    suspend fun publishing(publication: String?, roomId: String, operation: suspend () -> Unit) {
        val welcomesBefore = unsealedWelcomes().toSet()
        operation()
        sendQueuedInnerEvents()
        val commits = pendingOutbound().filter { it.kind == GroupEvent.KIND && isCommit(it.id) }
        if (commits.size > 1) throw ScenarioStepFailure("one step made ${commits.size} commits")
        commits.forEach { handled += it.id }
        val welcomes = unsealedWelcomes().filter { it !in welcomesBefore }
        publications += Publication(publication, roomId, commits.singleOrNull()?.id, welcomes)
        // A founding Add installs at once and queues its Welcomes with no commit to wait on
        // (MarmotOutboundDao, "the founding Add"): the notary seals them straight away, and MDK
        // likewise publishes a founding's Welcomes before any acknowledgement.
        if (commits.isEmpty() && welcomes.isNotEmpty()) sealWelcomes(publication)
        flushUntagged()
    }

    /**
     * `acknowledge_outbound`: a relay took [publication] (`accepted`) or none did. Accepted, a
     * commit is installed by the OK and goes on the bus, then the Welcomes the OK released are
     * sealed and follow it. Refused by every relay, the commit is dropped as the app drops it.
     */
    suspend fun acknowledge(publication: Publication, accepted: Boolean) {
        publications -= publication
        publication.commitEventId?.let { id ->
            val requests = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(id)
            if (accepted) {
                nostr.broadcastProcessed(requests.first(), BroadcastStatus.PUBLISHED)
                requests.drop(1).forEach { nostr.broadcastProcessed(it, BroadcastStatus.PUBLISHED) }
                val event = checkNotNull(db.nostrEventDao().getNostrEventById(id)).toEvent()
                bus.publish(InFlight(event, label, TransportClass.COMMIT, publication.label, null))
                db.nostrDao().autoReplayUnresolvedMarmotGroupEvents(publication.roomId, keyPair)
            } else {
                requests.forEach { nostr.broadcastProcessed(it, BroadcastStatus.REJECTED, reason = "reached no endpoint") }
            }
        }
        if (accepted) {
            sealWelcomes(publication.label)
        } else {
            abandonedWelcomes += publication.welcomePayloadIds
        }
        flushUntagged()
    }

    private suspend fun sealWelcomes(publication: String?) {
        for (id in unsealedWelcomes()) {
            val payload = checkNotNull(db.giftWrapPayloadDao().getById(id))
            check(chat.sealGiftWrapPayload(payload, signer)) { "$label sealed no Welcome for payload ${id.take(8)}" }
            db.giftWrapPayloadDao().getWrapNostrEventIdsByPayloadIds(listOf(id)).forEach { wrapId ->
                handled += wrapId
                val wrap = checkNotNull(db.nostrEventDao().getNostrEventById(wrapId)).toEvent()
                val recipient = (wrap as? GiftWrapEvent ?: GiftWrapEvent(wrap.id, wrap.pubKey, wrap.createdAt, wrap.tags, wrap.content, wrap.sig)).recipientPubKey()
                val consumed = payload.tags.firstOrNull { it.size > 1 && it[0] == "e" }?.get(1)
                val recipients = welcomeRecipients(consumed, recipient) ?: recipient?.let { setOf(labelOf(it)) }
                bus.publish(InFlight(wrap, label, TransportClass.WELCOME, publication, recipients))
            }
        }
    }

    /** What the notary would encrypt: every queued inner event, in order. */
    private suspend fun sendQueuedInnerEvents() {
        while (true) {
            val queued = db.marmotInnerEventDao().observeUnprocessedMarmotInnerEvents(hex).first()
            if (queued.isEmpty()) return
            queued.forEach { marmot.encryptAndSendMarmotInnerEvent(it, signer) }
        }
    }

    /**
     * Puts on the bus what needs no acknowledgement -- application messages, proposals -- and
     * holds any commit the app made on its own (committing a member's SelfRemove) as an
     * unlabelled publication, for an `acknowledge_outbound` without a name.
     */
    suspend fun flushUntagged() {
        sendQueuedInnerEvents()
        for (event in pendingOutbound()) {
            handled += event.id
            if (event.kind != GroupEvent.KIND) continue
            if (isCommit(event.id)) {
                val roomId = event.tags.firstOrNull { it.size > 1 && it[0] == "h" }?.get(1)
                    ?.let { db.marmotRoutingDao().chatRoomIdFor(it) } ?: continue
                publications += Publication(null, roomId, event.id, emptyList())
                continue
            }
            val application = db.marmotInnerEventDao().existsForMarmotGroupEventId(event.id)
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(event.id)
                .forEach { nostr.broadcastProcessed(it, BroadcastStatus.PUBLISHED) }
            bus.publish(InFlight(event.toEvent(), label, if (application) TransportClass.APPLICATION else TransportClass.PROPOSAL, null, null))
        }
    }

    // --- Inbound -------------------------------------------------------------------------

    private suspend fun storeInbound(event: Event) {
        runCatching { MarmotStandIn.storeInApp(db, keyPair, event, relay = "wss://bus.example") }
            .onFailure { refusals += "${event.kind}/${event.id.take(8)}: ${it::class.simpleName}: ${it.message}" }
    }

    /**
     * `tick`: everything delivered, through the sync funnel, in delivery order. Then any
     * convergence pass is closed -- `resolveConvergenceNow`, the app's own early settle, which
     * changes when a frozen batch resolves and never what it resolves to -- and whatever the app
     * did in answer goes out.
     */
    suspend fun tick(rooms: Collection<String>) {
        val inbox = bus.inbox(label)
        while (inbox.isNotEmpty()) storeInbound(inbox.removeFirst().event)
        settle(rooms)
        republishConsumedKeyPackage()
        flushUntagged()
    }

    suspend fun settle(rooms: Collection<String>) {
        val open = db.marmotEngine.inbound.openConvergencePasses().keys
        rooms.mapNotNull { room(it)?.routingId }.filter { it in open }.forEach { db.marmotEngine.resolveConvergenceNow(it) }
    }

    // --- Observation ---------------------------------------------------------------------

    /**
     * The event window `observe` drains: vector.rs's `drain_events`, which is the client's, not a
     * group's -- a client in two groups reads both groups' messages in one window, in the order
     * it processed them. Membership is tracked per room, and joining or leaving one sets its
     * baseline, as MDK reports neither as members coming and going.
     */
    inner class Window {
        private inner class RoomBaseline(var inGroup: Boolean = false, var members: Set<HexKey> = emptySet(), var epoch: Long = 0)

        private val rooms = linkedMapOf<String, RoomBaseline>()
        private val seen = mutableSetOf<Long>()
        val payloads = mutableListOf<String>()
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val epochChanges = mutableListOf<Pair<Long, Long>>()
        /** Every payload ever received, for `payload_count`, which samples without draining. */
        val history = mutableListOf<String>()

        fun track(roomId: String) { rooms.getOrPut(roomId) { RoomBaseline() } }

        suspend fun capture() {
            rooms.keys.flatMap { roomId -> db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage } }
                .filter { it.messageType == ChatMessage.TYPE_MESSAGE && !it.isUserMessage && seen.add(it.id) }
                .sortedBy { it.id }
                .forEach { payloads += it.content; history += it.content }
            for ((roomId, baseline) in rooms) {
                val group = liveGroup(roomId)
                val nowMembers = group?.currentMemberIdentities().orEmpty()
                val nowEpoch = group?.epoch ?: 0L
                if (baseline.inGroup && group != null) {
                    added += (nowMembers - baseline.members - hex).map(labelOf)
                    removed += (baseline.members - nowMembers - hex).map(labelOf)
                    if (nowEpoch != baseline.epoch) epochChanges += baseline.epoch to nowEpoch
                }
                baseline.inGroup = group != null
                baseline.members = nowMembers
                baseline.epoch = nowEpoch
            }
        }

        /** Takes [roomId] as it stands as the baseline, reporting nothing: a founding is not members joining. */
        suspend fun rebase(roomId: String) {
            val group = liveGroup(roomId)
            rooms.getValue(roomId).apply {
                inGroup = group != null
                members = group?.currentMemberIdentities().orEmpty()
                epoch = group?.epoch ?: 0
            }
        }

        fun clear() {
            payloads.clear(); added.clear(); removed.clear(); epochChanges.clear()
        }
    }

    val window = Window()

    suspend fun captureAll() = window.capture()

    suspend fun observe(roomId: String?, exact: Boolean): Observation {
        window.capture()
        val group = roomId?.let { liveGroup(it) }
        val state = group?.currentGroupState()
        val decision = roomId?.let { room(it) }?.let { db.marmotEngine.inbound.lastContestedResolution(it.routingId) }
        val observation = Observation(
            client = label,
            epoch = group?.epoch ?: 0,
            // Leaves, not accounts: MDK counts an account's devices one by one.
            memberCount = group?.members()?.size ?: 0,
            groupName = state?.profile?.name.orEmpty(),
            groupDescription = publicDescription(state?.profile?.description),
            receivedPayloads = window.payloads.toList(),
            addedMembers = window.added.toList(),
            removedMembers = window.removed.toList(),
            epochChanges = window.epochChanges.toList(),
            canonical = if (exact) group?.let(::canonical) else null,
            pendingWork = if (exact) pendingWork() else null,
            convergence = decision?.let { ConvergenceObservation(it.decisiveRule?.wireName, it.canonicalEpoch) },
        )
        window.clear()
        return observation
    }

    fun adminPolicy(group: MlsGroup?): List<String> = group?.currentAdminIdentities().orEmpty().map(labelOf)

    private fun canonical(group: MlsGroup): CanonicalState {
        val context = group.saveState().groupContext.toTlsBytes()
        val exporter = group.exporterSecret("marmot", "convergence-conformance-v1".encodeToByteArray(), 32)
        val leaves = group.members().map { (_, leaf) ->
            val identity = (leaf.credential as? Credential.Basic)?.identity?.toHexKey() ?: "?"
            "$identity ext=${leaf.capabilities.extensions.sorted()} prop=${leaf.capabilities.proposals.sorted()} " +
                "components=${AccountDevicesV1.advertised(leaf.extensions).sorted()}"
        }.sorted()
        val required = ComponentsList.supportedOrRequired(AppDataDictionary.fromExtensionsOrEmpty(group.extensions)).sorted()
        val accountDevices = AccountDevicesV1.isRequired(group.extensions)
        val violations = buildList {
            if (accountDevices) {
                group.members().forEach { (index, leaf) -> if (!AccountDevicesV1.isAdvertisedBy(leaf)) add("leaf $index does not advertise 0x800d") }
                if (AppDataDictionary.fromExtensionsOrEmpty(group.extensions).contains(AccountDevicesV1.COMPONENT_ID)) add("GroupContext carries 0x800d data")
                group.members().mapNotNull { AccountDevicesV1.accountOf(it.second) }.groupingBy { it }.eachCount()
                    .filter { it.value > AccountDevicesV1.MAX_LEAVES_PER_ACCOUNT }.forEach { add("account ${it.key.take(8)} holds ${it.value} leaves") }
            }
        }
        return CanonicalState(sha256(context), exporter.toHexKey(), leaves, required, accountDevices, violations)
    }

    private suspend fun pendingWork() = PendingWork(
        unacknowledgedPublications = publications.size,
        undeliveredInbox = bus.inbox(label).size,
        deferredInbound = db.marmotPublishObligationDao().getAll().size + db.marmotEngine.inbound.openConvergencePasses().size,
    )

    companion object {
        private const val SECP256K1_ORDER = "fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141"

        /**
         * The account key MDK's engine harness gives the client [label] (`deterministic_nostr_keys`
         * over `pad32(label)` in client.rs and subject.rs): SHA-256 of a fixed domain, the label
         * zero-padded or cut to 32 bytes, and a big-endian counter, the first in range.
         *
         * Not a nicety. Two same-depth branches are told apart by `tip_committer`, the smaller
         * account key, so a vector whose outcome names the surviving branch -- a rename race's
         * `winner-branch` -- was recorded against these keys and holds only on them. With random
         * keys it passed about half the time.
         */
        fun mdkIdentity(label: String): KeyPair {
            val seed = label.encodeToByteArray().copyOf(32)
            val order = java.math.BigInteger(SECP256K1_ORDER, 16)
            var counter = 0L
            while (true) {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                digest.update("marmot-cgka-conformance-nostr-key-v1".encodeToByteArray())
                digest.update(seed)
                digest.update(java.nio.ByteBuffer.allocate(8).putLong(counter).array())
                val secret = digest.digest()
                val scalar = java.math.BigInteger(1, secret)
                if (scalar.signum() > 0 && scalar < order) return KeyPair(privKey = secret)
                counter++
            }
        }

        /**
         * The description a person reads. A current-profile Giza room carries its room id as a
         * last line (`MarmotRoomIdentity`) so a joiner keys the room as its creator does; it is
         * Giza's addressing, not the group's description, and is left out here.
         */
        fun publicDescription(description: String?): String =
            description.orEmpty().lines()
                .filterNot { it.trimStart().startsWith("Room id: ") && MarmotRoomIdentity.parse(it) != null }
                .joinToString("\n").trimEnd()

        private fun sha256(bytes: ByteArray) =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexKey()

        private fun Event.toRow() = NostrEvent(
            id = id, pubKey = pubKey, kind = kind, tags = tags, content = content, sig = sig, createdAt = Instant.fromEpochSeconds(createdAt),
        )
    }
}
