package mobi.giza.compose.mesh

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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

/** Where the mesh keeps its keys: `mesh-identity.dat` in the app, memory in a test. */
interface MeshKeyStateStore {
    fun load(): MeshKeyState?

    fun save(state: MeshKeyState)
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
) {
    private val logger = Logger.withTag("MeshRuntime")
    private val _status = MutableStateFlow<MeshStatus>(MeshStatus.Off)
    val status: StateFlow<MeshStatus> = _status.asStateFlow()

    /** Who is reachable nearby, by npub. Empty while the mesh is off. */
    val directory = MeshPeerDirectory()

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
                    run(radio, identity, prefs)
                } finally {
                    radio.stop()
                    directory.clear()
                    _status.value = MeshStatus.Off
                }
            }
    }

    /** One session of the mesh, for one identity and one day's keys. Returns when the day turns. */
    private suspend fun run(radio: MeshRadio, identity: Identity, prefs: MeshPreferences) {
        while (true) {
            val nowSeconds = clock().epochSeconds
            val loaded = keyStore.load() ?: MeshKeyState(nickname = MeshKeyRotation.randomNickname())
            val withMode = MeshKeyRotation.withStable(loaded, prefs.bitchatChat, nowSeconds)
            val public = prefs.visibility == MeshPreferences.VISIBLE_TO_ANYONE
            // A key that was in a public 0x53 is never used again once that is turned off (D13).
            val unlinked = if (!public && withMode.announcedPublicly) MeshKeyRotation.rotateNow(withMode, nowSeconds) else withMode
            val (current, key) = MeshKeyRotation.current(unlinked, nowSeconds)
            val state = current.copy(announcedPublicly = current.announcedPublicly || public)
            val nickname = prefs.nearbyName?.takeIf { prefs.bitchatChat } ?: state.nickname
            val meshIdentity = key.toIdentity(nickname)
            val binding = ensureBinding(identity, state, key.day, meshIdentity.noise.publicKey, nowSeconds)
            keyStore.save(binding.first)
            runDay(radio, identity, meshIdentity, binding.second, nextDayStart(nowSeconds), public, prefs.gateway)
            if (prefs.bitchatChat) return // a stable identity has no day to turn; only a change restarts it
        }
    }

    private suspend fun ensureBinding(
        identity: Identity,
        state: MeshKeyState,
        day: Long,
        noiseStatic: ByteArray,
        nowSeconds: Long,
    ): Pair<MeshKeyState, Event?> {
        state.bindings[day]?.let { json -> runCatching { Event.fromJson(json) }.getOrNull()?.let { return state to it } }
        val signer = identity.signer ?: return state to null
        val expiresAt = minOf(nextDayStart(nowSeconds), nowSeconds + MeshBinding.MAX_LIFETIME_SECONDS)
        val event = runCatching { MeshBinding.sign(signer, noiseStatic, nowSeconds, expiresAt) }.getOrNull() ?: return state to null
        return state.copy(bindings = state.bindings + (day to event.toJson())) to event
    }

    private suspend fun runDay(
        radio: MeshRadio,
        identity: Identity,
        meshIdentity: MeshIdentity,
        binding: Event?,
        dayEndsAt: Long,
        announcePublicly: Boolean,
        gatewayOn: Boolean,
    ) {
        // Sonar's 0x53 with only version, npub and no capability Giza lacks: 40 bytes, never compressed (D13).
        val sonarAnnounce = if (announcePublicly) {
            mobi.giza.compose.mesh.wire.SonarAnnounce(identity.nostrPublicKey.hexToByteArray(), capabilities = 0).encode()
        } else {
            null
        }
        val lock = Mutex()
        val engine = MeshEngine(meshIdentity, config, wallClockMs = { clock().toEpochMilliseconds() })
        val carrierWork = Channel<suspend () -> Unit>(Channel.UNLIMITED)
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
        dispatch = { out ->
            out.commands.forEach(radio::execute)
            for (event in out.events) {
                presence.onEvent(event, engine, monotonicMs(), clock().epochSeconds).forEach { dispatch(it) }
                if (event is MeshEvent.PrivatePayload && event.type == NoisePayloadType.GIZA) {
                    val payload = GizaPayload.decode(event.body)
                    if (payload != null && payload !is GizaPayload.Tags && payload !is GizaPayload.Binding) {
                        carrierWork.trySend { carrier.onPayload(event.peerId, payload) }
                    }
                }
            }
        }

        val jobs = ArrayList<Job>()
        try {
            refreshCandidates(identity).let { (c, g) -> tagger = PresenceTagger(c, g); groups = g }
            radio.start()
            jobs += scope.launch { radio.events.collect { e -> lock.withLock { dispatch(engine.onRadioEvent(e, monotonicMs())) } } }
            jobs += scope.launch { for (work in carrierWork) runCatching { work() }.onFailure { logger.w(it) { "carrier work failed" } } }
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
                lock.withLock {
                    dispatch(engine.onTick(monotonicMs()))
                    sonarAnnounce?.let { dispatch(engine.broadcastSigned(mobi.giza.compose.mesh.wire.MessageType.SONAR_ANNOUNCE, it)) }
                }
                directory.expire(clock().epochSeconds)
                refreshCandidates(identity).let { (c, g) -> tagger = PresenceTagger(c, g); groups = g }
                carrierWork.trySend {
                    carrier.sweep()
                    carrier.deliverAllOwed()
                    carrier.uplinkStuck()
                }
                _status.value = MeshStatus.Running(
                    meshIdentity.peerId,
                    peersInRange = lock.withLock { engine.peers().size },
                    contactsNearby = directory.byNpub.value.size,
                )
            }
        } finally {
            jobs.forEach { it.cancel() }
            carrierWork.close()
            radio.stop()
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
    }
}
