package mobi.giza.compose.bunker

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.relay.client.INostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.reqs.SubscriptionListener
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import kotlin.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.exceptions.SigningRejectedException

internal data class GroupBunkerResponseCorrelation(
    val requestId: String,
    val clientPubKey: HexKey,
    val authorizationGeneration: Long,
)

/** Exact RPC -> encrypted response admission, with lifecycle waits for revoke/stop. */
internal class GroupBunkerResponseGate(
    val transportPublicKey: HexKey,
    private val currentGeneration: (HexKey) -> Long?,
    private val isKeyAlive: () -> Boolean = { true },
    private val onDenied: () -> Unit = {},
    private val maxPendingResponses: Int = 64,
    private val maxUnpairedRequestsPerAuthor: Int = 10,
    private val maxUnpairedRequestsTotal: Int = 100,
    private val unpairedWindowSeconds: Long = 60L,
    private val maxTrackedUnpairedAuthors: Int = 512,
    private val seenUnpairedCap: Int = 1024,
    private val nowSeconds: () -> Long = { Clock.System.now().epochSeconds },
) {
    private data class RequestKey(val requestId: String, val client: HexKey)
    private sealed interface Admission {
        data class Unsigned(val client: HexKey?) : Admission
        data class Deny(val client: HexKey) : Admission
        data class Signed(val client: HexKey, val generation: Long) : Admission
    }
    private data class State(
        val released: Map<RequestKey, Long> = emptyMap(),
        val admissions: Map<String, Admission> = emptyMap(),
        val activePublications: Int = 0,
        val revoking: Boolean = false,
        val closed: Boolean = false,
    )
    private data class RateWindow(var startedAtSeconds: Long, var count: Int)

    private val state = MutableStateFlow(State())
    private val intakeMutex = Mutex()
    private val totalUnpairedWindow = RateWindow(0L, 0)
    private val authorUnpairedWindows = LinkedHashMap<HexKey, RateWindow>()
    private val seenUnpairedEventIds = LinkedHashSet<String>()

    internal var beforePublishCasForTest: (() -> Unit)? = null

    fun authorizeReturn(correlation: GroupBunkerResponseCorrelation) {
        if (!isKeyAlive()) {
            throw SigningRejectedException("Group bunker key was retired or revoked before signed response release")
        }
        val client = correlation.clientPubKey.lowercase()
        if (currentGeneration(client) != correlation.authorizationGeneration) {
            throw SigningRejectedException("The requester's authorization generation changed before signed response release")
        }
        val key = RequestKey(correlation.requestId, client)
        state.update { current ->
            if (!isKeyAlive() || current.closed || current.revoking || current.released.containsKey(key)) {
                throw SigningRejectedException("Signed response authorization was closed, revoked, or already used")
            }
            current.copy(released = current.released + (key to correlation.authorizationGeneration))
        }
    }

    /** Called by the transport signer after the response event ID exists. */
    suspend fun onResponseSigned(
        eventId: String,
        correlation: GroupBunkerResponseCorrelation?,
        completeRequest: suspend (GroupBunkerResponseCorrelation) -> Unit,
    ) {
        state.update { current ->
            if (correlation == null) {
                return@update if (current.closed || !isKeyAlive() || current.admissions.size >= maxPendingResponses) {
                    current
                } else {
                    current.copy(admissions = current.admissions + (eventId to Admission.Unsigned(null)))
                }
            }
            val client = correlation.clientPubKey.lowercase()
            val key = RequestKey(correlation.requestId, client)
            val generation = current.released[key]
            val admission = if (generation == null || !isKeyAlive()) {
                Admission.Deny(client)
            } else {
                Admission.Signed(client, generation)
            }
            val withoutRelease = current.copy(released = current.released - key)
            if (current.closed || current.admissions.size >= maxPendingResponses) {
                withoutRelease
            } else {
                withoutRelease.copy(admissions = current.admissions + (eventId to admission))
            }
        }
        if (correlation != null) completeRequest(correlation)
    }

    suspend fun admitIncomingRequest(eventId: String, authorPubKey: HexKey): Boolean {
        if (state.value.closed) return false
        val author = authorPubKey.lowercase()
        if (currentGeneration(author) != null) return true

        return intakeMutex.withLock {
            if (state.value.closed) return@withLock false
            if (currentGeneration(author) != null) return@withLock true
            if (eventId in seenUnpairedEventIds) return@withLock false

            val now = nowSeconds()
            if (totalUnpairedWindow.count == 0 || now - totalUnpairedWindow.startedAtSeconds >= unpairedWindowSeconds) {
                totalUnpairedWindow.startedAtSeconds = now
                totalUnpairedWindow.count = 0
            }

            var authorWindow = authorUnpairedWindows[author]
            if (authorWindow != null && now - authorWindow.startedAtSeconds >= unpairedWindowSeconds) {
                authorWindow.startedAtSeconds = now
                authorWindow.count = 0
            }

            val currentAuthorCount = authorWindow?.count ?: 0
            if (currentAuthorCount >= maxUnpairedRequestsPerAuthor || totalUnpairedWindow.count >= maxUnpairedRequestsTotal) {
                return@withLock false
            }

            if (authorWindow == null) {
                if (authorUnpairedWindows.size >= maxTrackedUnpairedAuthors) {
                    val iter = authorUnpairedWindows.entries.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next()
                        if (now - entry.value.startedAtSeconds >= unpairedWindowSeconds) {
                            iter.remove()
                        }
                    }
                    if (authorUnpairedWindows.size >= maxTrackedUnpairedAuthors) {
                        val eldest = authorUnpairedWindows.entries.iterator()
                        if (eldest.hasNext()) {
                            eldest.next()
                            eldest.remove()
                        }
                    }
                }
                authorWindow = RateWindow(now, 0)
                authorUnpairedWindows[author] = authorWindow
            }

            authorWindow.count++
            totalUnpairedWindow.count++
            seenUnpairedEventIds.add(eventId)
            while (seenUnpairedEventIds.size > seenUnpairedCap) {
                val eldest = seenUnpairedEventIds.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                }
            }
            true
        }
    }

    internal fun isClosedOrRevoking(): Boolean = state.value.let { it.closed || it.revoking } || !isKeyAlive()

    internal fun isKeyAliveNow(): Boolean = !state.value.closed && !state.value.revoking && isKeyAlive()

    suspend fun revoke() {
        state.update { it.copy(revoking = true) }
        try {
            state.first { it.activePublications == 0 }
        } finally {
            state.update { it.copy(revoking = false) }
        }
    }

    suspend fun close() {
        state.update { it.copy(closed = true, revoking = true) }
        state.first { it.activePublications == 0 }
        state.update { State(closed = true) }
    }

    fun publish(eventId: String, clientPubKey: HexKey, publish: () -> Unit): Boolean {
        val client = clientPubKey.lowercase()
        var admitted: Admission? = null
        while (true) {
            val current = state.value
            val candidate = current.admissions[eventId]
            val canAdmit = !current.closed && !current.revoking && candidate != null
            val next = when {
                canAdmit -> current.copy(
                    admissions = current.admissions - eventId,
                    activePublications = current.activePublications + 1,
                )
                candidate != null -> current.copy(admissions = current.admissions - eventId)
                else -> break
            }
            beforePublishCasForTest?.invoke()
            if (state.compareAndSet(current, next)) {
                if (canAdmit) admitted = candidate
                break
            }
        }
        val activeAdmission = admitted
        if (activeAdmission == null) {
            onDenied()
            return false
        }
        val allowed = when (activeAdmission) {
            is Admission.Unsigned -> (activeAdmission.client == null || activeAdmission.client == client) && isKeyAlive()
            is Admission.Signed -> activeAdmission.client == client &&
                currentGeneration(client) == activeAdmission.generation &&
                isKeyAlive()
            is Admission.Deny -> false
        }
        try {
            if (allowed) publish()
        } finally {
            state.update { it.copy(activePublications = it.activePublications - 1) }
        }
        if (!allowed) onDenied()
        return allowed
    }
}

/** Captures the exact response event ID while preserving the transport signer's other operations. */
internal class GroupBunkerTransportSigner(
    private val delegate: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner,
    private val gate: GroupBunkerResponseGate,
    private val responseCorrelation: suspend () -> GroupBunkerResponseCorrelation?,
    private val completeCorrelation: suspend (GroupBunkerResponseCorrelation) -> Unit,
    private val beforeSignCheck: (suspend () -> Boolean)? = null,
) : com.vitorpamplona.quartz.nip01Core.signers.NostrSigner(delegate.pubKey) {
    override fun isWriteable(): Boolean = delegate.isWriteable()

    override fun hasForegroundSupport(): Boolean = delegate.hasForegroundSupport()

    override suspend fun <T : Event> sign(
        createdAt: Long,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ): T {
        if (!gate.isKeyAliveNow() || (beforeSignCheck != null && !beforeSignCheck.invoke())) {
            gate.revoke()
            responseCorrelation()?.let { completeCorrelation(it) }
            throw SigningRejectedException("Group bunker key was retired or revoked before response signing")
        }
        val signed = delegate.sign<T>(createdAt, kind, tags, content)
        val correlation = responseCorrelation()
        if (!gate.isKeyAliveNow() || (beforeSignCheck != null && !beforeSignCheck.invoke())) {
            gate.revoke()
            correlation?.let { completeCorrelation(it) }
            throw SigningRejectedException("Group bunker key was retired or revoked before response admission")
        }
        gate.onResponseSigned(signed.id, correlation, completeCorrelation)
        return signed
    }

    override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String =
        delegate.nip04Encrypt(plaintext, toPublicKey)

    override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String =
        delegate.nip04Decrypt(ciphertext, fromPublicKey)

    override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String =
        delegate.nip44Encrypt(plaintext, toPublicKey)

    override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String =
        delegate.nip44Decrypt(ciphertext, fromPublicKey)

    override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent = delegate.decryptZapEvent(event)

    override suspend fun deriveKey(nonce: HexKey): HexKey = delegate.deriveKey(nonce)

    override suspend fun signPsbt(psbtHex: String): String = delegate.signPsbt(psbtHex)
}

/** Applies the response gate only to this manager's NIP-46 envelopes; other client traffic delegates. */
internal class GroupBunkerResponseClient(
    private val delegate: INostrClient,
    private val gateFor: (transportPublicKey: HexKey) -> GroupBunkerResponseGate?,
) : INostrClient by delegate {
    private val logger = Logger.withTag("GroupBunkerResponseClient")

    override fun subscribe(
        subId: String,
        filters: Map<NormalizedRelayUrl, List<Filter>>,
        listener: SubscriptionListener?,
    ) {
        if (listener == null) {
            delegate.subscribe(subId, filters, null)
            return
        }
        val gatedListener = object : SubscriptionListener by listener {
            override suspend fun onEvent(
                event: Event,
                isLiveEvent: Boolean,
                relay: NormalizedRelayUrl,
                forFilters: List<Filter>?,
            ) {
                if (event is NostrConnectEvent) {
                    val gate = event.verifiedRecipientPubKey()?.let(gateFor)
                    if (gate != null && !gate.admitIncomingRequest(event.id, event.pubKey)) {
                        logger.w("Dropped rate-limited unpaired NIP-46 request from ${event.pubKey.take(12)}")
                        return
                    }
                }
                listener.onEvent(event, isLiveEvent, relay, forFilters)
            }
        }
        delegate.subscribe(subId, filters, gatedListener)
    }

    override fun publish(event: Event, relayList: Set<NormalizedRelayUrl>) {
        if (event !is NostrConnectEvent) {
            delegate.publish(event, relayList)
            return
        }
        val client = event.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)
        val gate = gateFor(event.pubKey)
        if (client == null || gate == null || !gate.publish(event.id, client) { delegate.publish(event, relayList) }) {
            logger.w("Dropped an unadmitted or revoked group bunker response")
        }
    }
}
