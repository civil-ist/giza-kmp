package mobi.giza.compose.calls

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.nostr.call.CallPresence
import mobi.giza.compose.nostr.call.CallSignal
import mobi.giza.compose.nostr.call.CallSignalInbox
import mobi.giza.compose.nostr.call.CallSignalReceiver
import mobi.giza.compose.nostr.media.MembershipChange
import mobi.giza.compose.nostr.media.MembershipFence
import mobi.giza.compose.nostr.media.WrapPublisher

/** What the screens ask of calls. docs/p2p-voice-calls.md, D8. */
interface Calls {
    /** Whether this build and identity can call at all: a platform engine, and a signer. */
    val available: StateFlow<Boolean>
    val state: StateFlow<CallState>
    val muted: StateFlow<Boolean>
    val held: StateFlow<Boolean>

    suspend fun startCall(peer: HexKey): Boolean

    /** Calls one person or a group's invitees (docs/p2p-group-calls.md, G2). */
    suspend fun startCall(target: CallTarget): Boolean

    /** Rings a member of the room into the group call under way (G1, inviting). */
    suspend fun invite(peer: HexKey): Boolean

    /**
     * Joins the group call going on in a room, that [ongoing]'s people said they are in
     * (docs/p2p-group-calls.md, Phase 7). [roomMembers] is everyone in the room.
     */
    suspend fun joinCall(ongoing: CallPresenceStore.Ongoing, roomMembers: Set<HexKey>): Boolean

    /** How loud each connected person is now, from 0 to 1, for the speaking ring (G7). */
    suspend fun audioLevels(): Map<HexKey, Double>
    suspend fun accept()
    suspend fun reject()
    suspend fun hangup()
    fun setMuted(muted: Boolean)
    fun setAudioRoute(route: AudioRoute)
    suspend fun setHeld(held: Boolean)

    /** Whether this device has a call in its history: the network-address notice comes before the first (D4). */
    suspend fun hasCalledBefore(): Boolean

    /** Whether the person was told everyone in a group call sees their address (docs/p2p-group-calls.md, G9). */
    suspend fun hasSeenGroupNotice(): Boolean

    /** Records that they were. */
    suspend fun seeGroupNotice()
}

/**
 * Voice calls, for the identity running. docs/p2p-voice-calls.md, Phase 4.
 *
 * [run] follows the active identity, as `MediaRuntime` does for files: for one that can sign, on a
 * platform with an engine, it starts a [CallManager] whose signalling goes to each peer's DM
 * relays, and drains [CallSignalInbox] into it. An offer for a new call rings only in the room
 * [roomOf] finds for it -- the one-to-one conversation with the caller, or a group whose people the
 * offer names, unless the user's settings say nobody (D1; docs/p2p-group-calls.md, G4-G6) -- and
 * each call takes its ICE servers from [iceServers] as it starts, so a changed setting applies to
 * the next call (D4). Someone removed from a group leaves its call as the commit lands, through
 * [membership] (G5). A change of identity hangs up and starts again, so one profile never answers
 * a call to another.
 */
class CallRuntime(
    private val engineFactory: () -> CallMediaEngine?,
    private val publisher: () -> WrapPublisher,
    private val scope: CoroutineScope,
    private val roomOf: suspend (me: HexKey, offer: CallSignal) -> CallRoom?,
    private val iceServers: suspend (me: HexKey) -> List<IceServer> = { IceServer.DEFAULT_STUN },
    private val onFinished: suspend (me: HexKey, record: CallRecord) -> Unit = { _, _ -> },
    private val history: suspend () -> Boolean = { false },
    private val groupNoticeSeen: suspend (me: HexKey) -> Boolean = { false },
    private val markGroupNoticeSeen: suspend (me: HexKey) -> Unit = {},
    private val announce: suspend (me: HexKey, roomId: String, notice: CallPresence.Notice) -> Unit = { _, _, _ -> },
    private val now: () -> Long = { Clock.System.now().epochSeconds },
    private val membership: Flow<MembershipChange> = MembershipFence.shared.changes,
) : Calls {
    private val logger = Logger.withTag("CallRuntime")

    private val _available = MutableStateFlow(false)
    override val available: StateFlow<Boolean> = _available.asStateFlow()

    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    override val state: StateFlow<CallState> = _state.asStateFlow()

    private val _muted = MutableStateFlow(false)
    override val muted: StateFlow<Boolean> = _muted.asStateFlow()

    private val _held = MutableStateFlow(false)
    override val held: StateFlow<Boolean> = _held.asStateFlow()

    @kotlin.concurrent.Volatile
    private var manager: CallManager? = null

    @kotlin.concurrent.Volatile
    private var running: HexKey? = null

    /** Runs for as long as the process does, following [activeIdentity]. */
    suspend fun run(activeIdentity: StateFlow<Identity?>) {
        activeIdentity.collectLatest { identity ->
            val signer = identity?.signer
            if (identity == null || signer == null) {
                _available.value = false
                _state.value = CallState.Idle
                _muted.value = false
                _held.value = false
                return@collectLatest
            }
            runAs(identity.nostrPublicKey, signer)
        }
    }

    /** Calls for [me], signing with [signer], until cancelled. [run] calls it per identity. */
    internal suspend fun runAs(me: HexKey, signer: NostrSigner) {
        val engine = engineFactory()
        if (engine == null) {
            _available.value = false
            _state.value = CallState.Idle
            return
        }
        val started = CallManager(
            me = me,
            sender = NostrCallSignalSender(signer, publisher(), now),
            engine = engine,
            scope = scope,
            now = now,
            iceServers = { iceServers(me) },
            onFinished = { record -> onFinished(me, record) },
        )
        val receiver = CallSignalReceiver(
            signer = signer,
            now = now,
            roomOf = { offer -> roomOf(me, offer) },
            deliver = started::onSignal,
            isOngoing = started::isOngoing,
        )
        try {
            manager = started
            running = me
            _available.value = true
            coroutineScope {
                launch { CallSignalInbox.forwardTo(receiver) }
                // A Marmot group hears who is in its call, so a member not rung can join (Phase 7).
                launch { CallPresenceAnnouncer { roomId, notice -> announce(me, roomId, notice) }.follow(started.state) }
                launch {
                    membership.collect { change ->
                        when (change) {
                            is MembershipChange.Leaving -> started.onMembersLeft(change.chatRoomId, change.keys)
                            is MembershipChange.Members -> started.onMembersChanged(change.chatRoomId, change.keys)
                        }
                    }
                }
                launch { started.muted.collect { _muted.value = it } }
                launch { started.held.collect { _held.value = it } }
                started.state.collect { _state.value = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.e("Calls could not be started for this identity", e)
        } finally {
            withContext(NonCancellable) {
                manager = null
                running = null
                _available.value = false
                runCatching { started.hangup() }
                _state.value = CallState.Idle
                _muted.value = false
                _held.value = false
            }
        }
    }

    override suspend fun startCall(peer: HexKey): Boolean = manager?.startCall(peer, CallType.VOICE) ?: false

    override suspend fun startCall(target: CallTarget): Boolean = manager?.startCall(target, CallType.VOICE) ?: false

    override suspend fun invite(peer: HexKey): Boolean = manager?.invite(peer) ?: false

    override suspend fun joinCall(ongoing: CallPresenceStore.Ongoing, roomMembers: Set<HexKey>): Boolean =
        manager?.joinCall(ongoing.callId, ongoing.roomId, ongoing.present, roomMembers) ?: false

    override suspend fun audioLevels(): Map<HexKey, Double> = manager?.audioLevels() ?: emptyMap()

    override suspend fun accept() {
        manager?.accept()
    }

    override suspend fun reject() {
        manager?.reject()
    }

    override suspend fun hangup() {
        manager?.hangup()
    }

    override fun setMuted(muted: Boolean) {
        manager?.setMuted(muted)
    }

    override fun setAudioRoute(route: AudioRoute) {
        manager?.setAudioRoute(route)
    }

    override suspend fun setHeld(held: Boolean) {
        manager?.setHeld(held)
    }

    override suspend fun hasCalledBefore(): Boolean = history()

    override suspend fun hasSeenGroupNotice(): Boolean = running?.let { groupNoticeSeen(it) } ?: false

    override suspend fun seeGroupNotice() {
        running?.let { markGroupNoticeSeen(it) }
    }
}
