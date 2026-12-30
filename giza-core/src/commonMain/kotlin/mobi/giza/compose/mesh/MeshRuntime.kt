package mobi.giza.compose.mesh

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.MeshPreferences
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.identity.Identity
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import mobi.giza.compose.mesh.bitchat.BitchatChat
import mobi.giza.compose.mesh.bitchat.BitchatConversations
import mobi.giza.compose.mesh.bitchat.BitchatMeshLink
import mobi.giza.compose.mesh.bitchat.BitchatNostr
import mobi.giza.compose.mesh.bitchat.BitchatNostrLink
import mobi.giza.compose.mesh.bitchat.BitchatPeerKeys
import mobi.giza.compose.mesh.carrier.GizaPayload
import mobi.giza.compose.mesh.carrier.MeshCarrier
import mobi.giza.compose.mesh.engine.EngineOutput
import mobi.giza.compose.mesh.engine.MeshConfig
import mobi.giza.compose.mesh.engine.MeshEngine
import mobi.giza.compose.mesh.engine.MeshEvent
import mobi.giza.compose.mesh.engine.MeshIdentity
import mobi.giza.compose.mesh.engine.MeshRadio
import mobi.giza.compose.mesh.identity.ContactCandidate
import mobi.giza.compose.mesh.identity.GroupCandidate
import mobi.giza.compose.mesh.identity.MeshBinding
import mobi.giza.compose.mesh.identity.MeshKeyRotation
import mobi.giza.compose.mesh.identity.MeshKeyState
import mobi.giza.compose.mesh.identity.MeshPeerDirectory
import mobi.giza.compose.mesh.identity.MeshPresence
import mobi.giza.compose.mesh.identity.PresenceTagger
import mobi.giza.compose.mesh.identity.PresenceTags
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.NoisePayloadType
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Where the mesh keeps each profile's keys: `mesh-identity.dat` in the app, memory in a test. Never
 * shared between profiles: one Noise key or binding under two profiles would link them (D4).
 */
interface MeshKeyStateStore {
    /** [profile]'s state, by npub; null when it has none. May throw when the store cannot be read. */
    fun load(profile: String): MeshKeyState?

    fun save(profile: String, state: MeshKeyState)
}

/** Someone in range who is not a bound Giza contact: a row of the Nearby people list (D14). */
data class NearbyPeer(
    val fingerprint: String,
    val peerId: MeshId,
    val nickname: String,
    /** A Sonar `0x53` npub claim (D13): shown, never trusted, never folded into a Giza contact. */
    val claimedNpub: HexKey?,
    /** Their announce carried Giza's marker: a Giza user who is not a contact. */
    val giza: Boolean,
    val connected: Boolean,
    /** Their Noise static key and announce key, hex: what opening a conversation with them needs. */
    val noisePublicKey: String,
    val signingPublicKey: String,
) {
    fun keys(): BitchatPeerKeys = BitchatPeerKeys.fromHex(noisePublicKey, signingPublicKey, nickname)
}

/** The relays the nearby key talks through (D14): its NIP-17 inbox and its publishing. */
interface BitchatRelays {
    suspend fun publish(event: Event, relays: List<String>): Boolean

    /** Kind 1059 to [recipient] on [relays] since [sinceSeconds], live; never completes. */
    fun inbox(recipient: HexKey, relays: List<String>, sinceSeconds: Long): kotlinx.coroutines.flow.Flow<Event>
}

/** What the mesh is doing, for the screens (Phase 7). */
sealed interface MeshStatus {
    /** This platform has no radio: the settings section is absent. */
    data object Unavailable : MeshStatus

    /** The person has not turned it on, or no identity is active. */
    data object Off : MeshStatus

    data class Running(val peerId: MeshId, val peersInRange: Int, val contactsNearby: Int) : MeshStatus
}

/**
 * The Bluetooth mesh, assembled (docs/bluetooth-mesh.md, Phase 4): the platform radio, [MeshEngine],
 * [MeshPresence] and [MeshCarrier], with one lock around the engine and a tick loop. It runs only
 * while the active identity's [MeshPreferences.enabled] is on and the platform has a radio, and only
 * for the active identity: tags for two profiles from one radio would show anyone who knows both
 * that they are one device (D4).
 *
 * Touching `GizaRuntime.mesh` starts it, as the runtime's other engines start.
 */
class MeshRuntime(
    private val database: GizaDatabase,
    private val repository: DatabaseNostrRepository,
    private val activeIdentity: StateFlow<Identity?>,
    private val radioFactory: () -> MeshRadio?,
    private val keyStore: MeshKeyStateStore,
    private val scope: CoroutineScope,
    private val config: MeshConfig = MeshConfig(),
    private val clock: () -> Instant = { Clock.System.now() },
    private val monotonicMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** Publishes for a nearby contact (D10); null where this runtime has no relays to publish to. */
    private val publish: (suspend (mobi.giza.compose.database.model.NostrEvent, Set<mobi.giza.compose.network.dto.RelayDTO>) -> Boolean)? = null,
    /** The nearby key's relays (D14); null where this runtime has none, which keeps favourites mesh-only. */
    private val bitchatRelays: BitchatRelays? = null,
    /** The default DM relays, which the nearby key's inbox also reads. */
    private val dmRelays: () -> List<String> = { emptyList() },
    /** The person's disappearing policy in seconds, `0` for off. */
    private val retentionSeconds: suspend (HexKey) -> Long = { 0 },
) {
    private val logger = Logger.withTag("MeshRuntime")
    private val _status = MutableStateFlow<MeshStatus>(MeshStatus.Off)
    val status: StateFlow<MeshStatus> = _status.asStateFlow()

    /** Who is reachable nearby, by npub. Empty while the mesh is off. */
    val directory = MeshPeerDirectory()

    /** The bitchat conversations and the public channel, whether or not the mesh is running (D14). */
    val conversations = BitchatConversations(database, clock, retentionSeconds)

    private val _bitchat = MutableStateFlow<BitchatChat?>(null)

    /** Talking with bitchat users, while the mesh runs with that setting on; null otherwise. */
    val bitchat: StateFlow<BitchatChat?> = _bitchat.asStateFlow()

    private val _nearbyPeers = MutableStateFlow<List<NearbyPeer>>(emptyList())

    /** Everyone in range who is not a bound Giza contact. Empty while the mesh is off. */
    val nearbyPeers: StateFlow<List<NearbyPeer>> = _nearbyPeers.asStateFlow()

    private var running: Job? = null

    init {
        scope.launch { supervise() }
    }

    private suspend fun supervise() {
        val radio = radioFactory()
        if (radio == null) {
            _status.value = MeshStatus.Unavailable
            return
        }
        activeIdentity
            .flatMapLatest { identity ->
                if (identity == null) flowOf(null to null)
                else database.meshPreferencesDao().observe(identity.nostrPublicKey).let { prefs ->
                    combine(flowOf(identity), prefs) { i, p -> i to p }
                }
            }
            .distinctUntilChanged { a, b -> a.first?.nostrPublicKey == b.first?.nostrPublicKey && a.second == b.second }
            .collectLatest { (identity, prefs) ->
                if (identity == null || prefs?.enabled != true) {
                    _status.value = MeshStatus.Off
                    directory.clear()
                    return@collectLatest
                }
                try {
                    // run() returns only by throwing. Anything but cancellation is logged and the
                    // mesh starts again after a backoff, rather than staying off until a restart.
                    var backoffMs = RESTART_MIN_MS
                    while (true) {
                        try {
                            run(radio, identity, prefs)
                        } catch (c: kotlin.coroutines.cancellation.CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            logger.w(t) { "the mesh stopped on an error; starting again in ${backoffMs / 1_000}s" }
                            radio.stop()
                            directory.clear()
                            _status.value = MeshStatus.Off
                            delay(backoffMs)
                            backoffMs = minOf(backoffMs * 2, RESTART_MAX_MS)
                        }
                    }
                } finally {
                    radio.stop()
                    directory.clear()
                    _status.value = MeshStatus.Off
                }
            }
    }

    /**
     * The mesh for one identity, a day at a time, until it is cancelled by a change of identity or
     * preferences. When the day turns a rotating identity takes the next day's key, and a stable one
     * keeps its key with a fresh binding: either way it carries on, since nothing else restarts it.
     */
    private suspend fun run(radio: MeshRadio, identity: Identity, prefs: MeshPreferences) {
        val profile = identity.nostrPublicKey.lowercase()
        // Keys held only in memory while the store cannot be read: used, never written over it.
        var unsaved: MeshKeyState? = null
        while (true) {
            val nowSeconds = clock().epochSeconds
            var readable = true
            val stored = try {
                keyStore.load(profile)
            } catch (c: kotlin.coroutines.cancellation.CancellationException) {
                throw c
            } catch (t: Throwable) {
                logger.w(t) { "could not read the mesh keys; using keys in memory until they can be read" }
                readable = false
                unsaved
            }
            val loaded = stored ?: MeshKeyState(nickname = MeshKeyRotation.randomNickname())
            val withMode = MeshKeyRotation.withStable(loaded, prefs.bitchatChat, nowSeconds)
            val public = prefs.visibility == MeshPreferences.VISIBLE_TO_ANYONE
            // A key that was in a public 0x53 is never used again once that is turned off (D13).
            val unlinked = if (!public && withMode.announcedPublicly) MeshKeyRotation.rotateNow(withMode, nowSeconds) else withMode
            val (current, key) = MeshKeyRotation.current(unlinked, nowSeconds)
            val state = current.copy(announcedPublicly = current.announcedPublicly || public)
                .let { if (prefs.bitchatChat) MeshKeyRotation.withNearbyKey(it) else it }
            val nickname = prefs.nearbyName?.takeIf { prefs.bitchatChat } ?: state.nickname
            val meshIdentity = key.toIdentity(nickname)
            val binding = ensureBinding(identity, state, meshIdentity.noise.publicKey, nowSeconds)
            if (readable) {
                unsaved = null
                runCatching { keyStore.save(profile, binding.first) }.onFailure { logger.w(it) { "could not save the mesh keys" } }
            } else {
                unsaved = binding.first
            }
            runDay(
                radio, identity, meshIdentity, binding.second, nextDayStart(nowSeconds), public, prefs.gateway,
                bitchatOn = prefs.bitchatChat, nearbySecret = binding.first.nearbySecret,
            )
        }
    }

    /**
     * Today's binding of [identity] to [noiseStatic], from the store when the one filed for today
     * still binds exactly that, or signed now. Filed by the UTC day, not by the key's day: a stable
     * key outlives many days and each needs its own binding. Past days' bindings go.
     */
    internal suspend fun ensureBinding(
        identity: Identity,
        state: MeshKeyState,
        noiseStatic: ByteArray,
        nowSeconds: Long,
    ): Pair<MeshKeyState, Event?> {
        val today = PresenceTags.utcDay(nowSeconds)
        val kept = state.bindings.filterKeys { it >= today }
        val me = identity.nostrPublicKey.lowercase()
        kept[today]
            ?.let { json -> runCatching { Event.fromJson(json) }.getOrNull() }
            ?.takeIf { MeshBinding.verify(it, noiseStatic, setOf(me), nowSeconds) != null }
            ?.let { return state.copy(bindings = kept) to it }
        val withoutStale = state.copy(bindings = kept - today)
        val signer = identity.signer ?: return withoutStale to null
        val expiresAt = minOf(nextDayStart(nowSeconds), nowSeconds + MeshBinding.MAX_LIFETIME_SECONDS)
        val event = runCatching { MeshBinding.sign(signer, noiseStatic, nowSeconds, expiresAt) }.getOrNull() ?: return withoutStale to null
        return withoutStale.copy(bindings = withoutStale.bindings + (today to event.toJson())) to event
    }

    private suspend fun runDay(
        radio: MeshRadio,
        identity: Identity,
        meshIdentity: MeshIdentity,
        binding: Event?,
        dayEndsAt: Long,
        announcePublicly: Boolean,
        gatewayOn: Boolean,
        bitchatOn: Boolean,
        nearbySecret: String?,
    ) {
        // Sonar's 0x53 with only version, npub and no capability Giza lacks: 40 bytes, never compressed (D13).
        val sonarAnnounce = if (announcePublicly) {
            mobi.giza.compose.mesh.wire.SonarAnnounce(identity.nostrPublicKey.hexToByteArray(), capabilities = 0).encode()
        } else {
            null
        }
        val lock = Mutex()
        val engine = MeshEngine(meshIdentity, config, wallClockMs = { clock().toEpochMilliseconds() })
        // Bounded: a flood of inbound events fills it and is dropped, rather than growing the heap.
        // Uplinks have their own, because each can hold a relay socket for its whole timeout.
        val carrierWork = Channel<suspend () -> Unit>(WORK_CAPACITY)
        val uplinkWork = Channel<suspend () -> Unit>(UPLINK_CAPACITY)
        // bitchat's own: its sends can wait on a relay for a publish timeout, under its delivery lock,
        // and must not hold up Giza's carrier work behind them.
        val bitchatWork = Channel<suspend () -> Unit>(BITCHAT_CAPACITY)
        val keyPair = identity.nostrPrivateKey?.let { KeyPair(privKey = it.value.toByteArray()) }
            ?: KeyPair(pubKey = identity.nostrPublicKey.hexToByteArray())
        var tagger = PresenceTagger(emptyList(), emptyList())
        var groups = emptyList<GroupCandidate>()

        lateinit var dispatch: (EngineOutput) -> Unit
        val carrier = MeshCarrier(
            database = database,
            repository = repository,
            directory = directory,
            sender = { peer, plaintext ->
                lock.withLock {
                    val (ok, out) = engine.sendPrivate(peer, plaintext, monotonicMs())
                    dispatch(out)
                    ok
                }
            },
            activeKeyPair = { keyPair },
            now = clock,
            gateway = publish?.let { p ->
                mobi.giza.compose.mesh.carrier.MeshGateway(enabled = { gatewayOn }, publish = p, nowSeconds = { clock().epochSeconds })
            },
        )
        val presence = MeshPresence(
            ourNoiseStatic = meshIdentity.noise.publicKey,
            directory = directory,
            tagger = { tagger },
            groups = { groups },
            binding = { binding },
        )
        val me = identity.nostrPublicKey
        val claims = HashMap<MeshId, HexKey>()
        val nearbyKeys = nearbySecret?.takeIf { bitchatOn }?.let(BitchatNostr::keyPairOf)
        val nearbyRelays = (BitchatNostr.BITCHAT_RELAYS + dmRelays()).distinct()
        val nostrLink = if (nearbyKeys != null && bitchatRelays != null) {
            BitchatNostrLink { recipient, content, expiresAt ->
                bitchatRelays.publish(BitchatNostr.wrap(nearbyKeys, recipient, content, clock().epochSeconds, expiresAt), nearbyRelays)
            }
        } else {
            null
        }
        val chat = if (!bitchatOn) null else BitchatChat(
            conversations = conversations,
            userPublicKey = me,
            ourPeerId = meshIdentity.peerId,
            ourNoisePublicKey = meshIdentity.noise.publicKey,
            ourSigningPublicKey = meshIdentity.signing.publicKey,
            nickname = meshIdentity.nickname,
            nearbySecret = nearbySecret?.hexToByteArray(),
            mesh = object : BitchatMeshLink {
                override suspend fun hasSession(peerId: MeshId) = lock.withLock { engine.hasSession(peerId) }

                override suspend fun inRange(peerId: MeshId) = lock.withLock { engine.peer(peerId) != null }

                override suspend fun openSession(peerId: MeshId) = lock.withLock { dispatch(engine.openSession(peerId, monotonicMs())) }

                override suspend fun send(peerId: MeshId, plaintext: ByteArray) = lock.withLock {
                    val (ok, out) = engine.sendPrivate(peerId, plaintext, monotonicMs())
                    dispatch(out)
                    ok
                }

                override suspend fun broadcast(payload: ByteArray) = lock.withLock {
                    val (ok, out) = engine.broadcast(payload)
                    dispatch(out)
                    ok
                }
            },
            nostr = nostrLink,
            nowMs = { clock().toEpochMilliseconds() },
            expiresAt = { retentionSeconds(me).takeIf { it > 0 }?.let { clock().epochSeconds + it } },
        )
        // Called with the lock held, from dispatch or the tick.
        fun refreshNearby() {
            val nowSeconds = clock().epochSeconds
            _nearbyPeers.value = engine.peers()
                .filter { directory.npubOf(it.peerId, nowSeconds) == null }
                .map { p ->
                    NearbyPeer(
                        BitchatPeerKeys.fingerprintOf(p.noisePublicKey), p.peerId, p.nickname, claims[p.peerId], p.giza,
                        connected = engine.hasSession(p.peerId),
                        noisePublicKey = p.noisePublicKey.toHexKey(),
                        signingPublicKey = p.signingPublicKey.toHexKey(),
                    )
                }
                .sortedBy { it.nickname.lowercase() }
        }
        dispatch = { out ->
            out.commands.forEach(radio::execute)
            for (event in out.events) {
                if (chat != null) bitchatEvent(event, engine, chat, claims, bitchatWork, me)
                if (event is MeshEvent.PeerLost) claims.remove(event.peerId)
                if (event is MeshEvent.PeerSeen || event is MeshEvent.PeerLost || event is MeshEvent.SessionEstablished) refreshNearby()
                presence.onEvent(event, engine, monotonicMs(), clock().epochSeconds).forEach { dispatch(it) }
                if (event is MeshEvent.PrivatePayload && event.type == NoisePayloadType.GIZA) {
                    val payload = GizaPayload.decode(event.body)
                    if (payload is GizaPayload.Uplink) {
                        uplinkWork.trySend { carrier.onPayload(event.peerId, payload) }
                    } else if (payload != null && payload !is GizaPayload.Tags && payload !is GizaPayload.Binding) {
                        carrierWork.trySend { carrier.onPayload(event.peerId, payload) }
                    }
                }
            }
        }

        val jobs = ArrayList<Job>()
        try {
            refreshCandidates(identity).let { (c, g) -> tagger = PresenceTagger(c, g); groups = g }
            radio.start()
            // One event that throws is logged and passed over: this is the only collector, and the
            // mesh would be deaf without it while the status still read Running.
            jobs += scope.launch {
                radio.events.collect { e -> guarded("radio event") { lock.withLock { dispatch(engine.onRadioEvent(e, monotonicMs())) } } }
            }
            jobs += scope.launch { for (work in carrierWork) guarded("carrier work") { work() } }
            jobs += scope.launch { for (work in uplinkWork) guarded("gateway uplink") { work() } }
            jobs += scope.launch { for (work in bitchatWork) guarded("bitchat work") { work() } }
            _bitchat.value = chat
            if (chat != null && nearbyKeys != null && bitchatRelays != null) {
                jobs += scope.launch { bitchatInbox(bitchatRelays, nearbyKeys, nearbyRelays, chat, bitchatWork) }
            }
            var lastSweepMs: Long? = null
            var known = emptySet<MeshId>()
            jobs += scope.launch {
                directory.byNpub.collect { byNpub ->
                    val nowSeconds = clock().epochSeconds
                    val bound = byNpub.values.flatten().map { it.peerId }.toSet()
                    for ((npub, peers) in byNpub) {
                        val fresh = peers.map { it.peerId }.filter { it !in known }.toSet()
                        if (fresh.isNotEmpty()) carrierWork.trySend { carrier.deliverOwed(npub, directory.peersOf(npub, nowSeconds)) }
                        // Offer to publish for each newly bound contact while the setting is on (D10).
                        if (gatewayOn && publish != null) for (peer in fresh) {
                            carrierWork.trySend {
                                lock.withLock { dispatch(engine.sendPrivate(peer, GizaPayload.GatewayOffer.toPlaintext(), monotonicMs()).second) }
                            }
                        }
                    }
                    known = bound
                }
            }
            while (clock().epochSeconds < dayEndsAt) {
                delay(config.tickMs)
                guarded("tick") {
                    lock.withLock {
                        dispatch(engine.onTick(monotonicMs()))
                        sonarAnnounce?.let { dispatch(engine.broadcastSigned(mobi.giza.compose.mesh.wire.MessageType.SONAR_ANNOUNCE, it)) }
                        // Under the lock, as bind() is: an expiry racing a bind could drop the fresh binding.
                        directory.expire(clock().epochSeconds)
                    }
                }
                refreshCandidates(identity).let { (c, g) -> tagger = PresenceTagger(c, g); groups = g }
                guarded("nearby list") { lock.withLock { refreshNearby() } }
                carrierWork.trySend {
                    // Each step on its own: one that fails does not skip the others.
                    guarded("handoff sweep") { carrier.sweep() }
                    guarded("handoff delivery") { carrier.deliverAllOwed() }
                    guarded("gateway handover") { carrier.uplinkStuck() }
                }
                bitchatWork.trySend {
                    guarded("bitchat outbox") { chat?.flushAll() }
                    val nowMs = monotonicMs()
                    if (lastSweepMs.let { it == null || nowMs - it >= SWEEP_EVERY_MS }) {
                        lastSweepMs = nowMs
                        guarded("bitchat sweep") { conversations.sweep() }
                    }
                }
                _status.value = MeshStatus.Running(
                    meshIdentity.peerId,
                    peersInRange = lock.withLock { engine.peers().size },
                    contactsNearby = directory.byNpub.value.size,
                )
            }
        } finally {
            _bitchat.value = null
            _nearbyPeers.value = emptyList()
            // Joined, not only cancelled: the next day's session must not overlap this one's inbox
            // subscription or work.
            withContext(NonCancellable) { jobs.forEach { it.cancelAndJoin() } }
            carrierWork.close()
            uplinkWork.close()
            bitchatWork.close()
            radio.stop()
        }
    }

    /** Runs [block], logging what it throws; cancellation goes on up. */
    private suspend fun guarded(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (c: kotlin.coroutines.cancellation.CancellationException) {
            throw c
        } catch (t: Throwable) {
            logger.w(t) { "$what failed" }
        }
    }

    /**
     * An engine event as talking with bitchat users sees it (D14, D15), with the lock held: anything
     * that touches the database goes to [work]. A bound Giza contact's private payloads are never a
     * bitchat conversation's: they talk through the carrier.
     */
    private fun bitchatEvent(
        event: MeshEvent,
        engine: MeshEngine,
        chat: BitchatChat,
        claims: MutableMap<MeshId, HexKey>,
        work: Channel<suspend () -> Unit>,
        me: HexKey,
    ) {
        val nowSeconds = clock().epochSeconds
        when (event) {
            is MeshEvent.PrivatePayload -> {
                if (event.type !in BITCHAT_PAYLOADS || directory.npubOf(event.peerId, nowSeconds) != null) return
                val peer = engine.peer(event.peerId) ?: return
                val keys = BitchatPeerKeys(peer.noisePublicKey, peer.signingPublicKey, peer.nickname)
                val type = event.type
                val body = event.body
                work.trySend { chat.onMeshPayload(keys, type, body, clock().toEpochMilliseconds()) }
            }
            is MeshEvent.PublicMessage -> {
                val noise = engine.peer(event.peerId)?.noisePublicKey
                val payload = event.payload
                work.trySend { chat.onPublicPost(event.peerId, noise, event.nickname, payload, event.timestampMs) }
            }
            is MeshEvent.SonarAnnounce -> {
                val npub = runCatching { mobi.giza.compose.mesh.wire.SonarAnnounce.decode(event.payload).npub.toHexKey() }.getOrNull() ?: return
                claims[event.peerId] = npub
                // Only for peers the engine still holds: it caps those, so this stays as small.
                if (claims.size > MAX_CLAIMS) claims.keys.retainAll { engine.peer(it) != null }
                val noise = engine.peer(event.peerId)?.noisePublicKey ?: return
                work.trySend { conversations.noteClaim(me, BitchatPeerKeys.fingerprintOf(noise), npub) }
            }
            is MeshEvent.SessionEstablished -> {
                val fingerprint = BitchatPeerKeys.fingerprintOf(event.remoteStatic)
                work.trySend { chat.flush(fingerprint) }
            }
            else -> Unit
        }
    }

    /** The nearby key's NIP-17 inbox, published as its kind 10050 and read until the mesh stops (D14). */
    private suspend fun bitchatInbox(
        relays: BitchatRelays,
        nearby: KeyPair,
        urls: List<String>,
        chat: BitchatChat,
        work: Channel<suspend () -> Unit>,
    ) {
        val nowSeconds = clock().epochSeconds
        runCatching { relays.publish(BitchatNostr.relayList(nearby, urls.take(MAX_NEARBY_RELAYS_ANNOUNCED), nowSeconds), urls) }
            .onFailure { logger.w(it) { "could not publish the nearby key's relay list" } }
        val seen = LinkedHashSet<String>()
        // NIP-59 puts a wrap's time up to two days back, so a day's message can look three days old.
        relays.inbox(nearby.pubKey.toHexKey(), urls, nowSeconds - INBOX_LOOKBACK_SECONDS).collect { wrap ->
            if (!seen.add(wrap.id)) return@collect
            if (seen.size > SEEN_WRAPS) seen.remove(seen.first())
            val opened = BitchatNostr.open(wrap, nearby) ?: return@collect
            work.trySend { chat.onNostrRumor(opened.senderPublicKey, opened.content, opened.createdAt) }
        }
    }

    /**
     * Who this identity talks with: its one-to-one NIP-17 rooms (contacts, which need a local secret
     * for the NIP-44 key, check 8) and its active Marmot groups, with their members.
     */
    private suspend fun refreshCandidates(identity: Identity): Pair<List<ContactCandidate>, List<GroupCandidate>> = runCatching {
        val me = identity.nostrPublicKey.lowercase()
        val rooms = database.chatRoomDao().getChatRoomListByUserPublicKey(identity.nostrPublicKey)
            .filter { it.chatRoom.deletedAt == null && !it.isNotesToSelf }
        val secret = identity.nostrPrivateKey?.value?.toByteArray()
        val contacts = if (secret == null) {
            emptyList()
        } else {
            rooms.filter { it.chatRoom.mlsGroupState == null }
                .mapNotNull { room -> room.accountParticipants.map { it.participant.participantPublicKey.lowercase() }.filter { it != me }.singleOrNull() }
                .distinct()
                .mapNotNull { other -> runCatching { ContactCandidate(other, NIP44.computeConversationKey(secret, other.hexToByteArray())) }.getOrNull() }
        }
        val groupCandidates = rooms.filter { it.chatRoom.mlsGroupState != null && it.chatRoom.leftGroupAt == null }
            .mapNotNull { room ->
                val routingId = room.routingId
                val group = runCatching { database.marmotEngine.groupFor(routingId) }.getOrNull() ?: return@mapNotNull null
                val secretForTags = runCatching {
                    group.exporterSecret(PresenceTags.EXPORTER_LABEL, routingId.hexToByteArray(), 32)
                }.getOrNull() ?: return@mapNotNull null
                GroupCandidate(routingId, listOf(secretForTags), room.accountParticipants.map { it.participant.participantPublicKey.lowercase() }.toSet())
            }
        contacts to groupCandidates
    }.getOrElse {
        logger.w(it) { "could not read who this identity talks with" }
        emptyList<ContactCandidate>() to emptyList()
    }

    private fun nextDayStart(nowSeconds: Long): Long = (PresenceTags.utcDay(nowSeconds) + 1) * 86_400

    private companion object {
        val NIP44 = Nip44v2()
        val BITCHAT_PAYLOADS = setOf(NoisePayloadType.PRIVATE_MESSAGE, NoisePayloadType.DELIVERED, NoisePayloadType.READ_RECEIPT)
        const val SWEEP_EVERY_MS = 60_000L
        const val MAX_NEARBY_RELAYS_ANNOUNCED = 6
        const val INBOX_LOOKBACK_SECONDS = 3 * 86_400L
        const val SEEN_WRAPS = 2_048
        const val WORK_CAPACITY = 1_024
        const val UPLINK_CAPACITY = 64
        const val MAX_CLAIMS = 1_024
        const val BITCHAT_CAPACITY = 256
        const val RESTART_MIN_MS = 5_000L
        const val RESTART_MAX_MS = 5 * 60_000L
    }
}
