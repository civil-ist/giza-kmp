package mobi.giza.bridge.e2e

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import mobi.giza.bridge.BridgeNostrTransport
import mobi.giza.bridge.BridgePublishOutcome
import mobi.giza.bridge.BridgeSubscriptionFilter

/**
 * Deterministic in-memory relay shared by every client in a scenario.
 *
 * Each [BridgeProfileEngine] gets its own [ClientTransport] view. The bus owns routing
 * (a published event reaches every subscription whose filters match), and the fault knobs
 * are the interesting part: [duplicateCopies], [dropWhen] and [partition]/[heal] let a
 * scenario reproduce the delivery anomalies a real relay produces without a network.
 *
 * Delivery into a client is asynchronous and ordered through a per-client channel, so a
 * handler can never re-enter the publishing engine while it still holds its own mutex.
 */
class RelayBus {
    class FaultPolicy {
        /** Every matching delivery is enqueued this many times. 1 = normal. */
        @Volatile var duplicateCopies: Int = 1

        /** Return true to silently drop one delivery to [owner]. */
        @Volatile var dropWhen: (owner: String, event: Event) -> Boolean = { _, _ -> false }

        /** Return true to make [owner]'s transport pretend the relay refused a publish. */
        @Volatile var rejectPublishesWhen: (owner: String, event: Event) -> Boolean = { _, _ -> false }
    }

    internal data class Delivery(val event: Event, val onEvent: suspend (Event) -> Unit)

    private data class Subscription(
        val id: String,
        val filters: List<BridgeSubscriptionFilter>,
        val onEvent: suspend (Event) -> Unit,
    )

    private val lock = Any()
    private val subscriptionsByOwner = LinkedHashMap<String, MutableMap<String, Subscription>>()
    private val transports = ConcurrentHashMap<String, ClientTransport>()
    private val partitioned = HashSet<String>()
    private val buffered = LinkedHashMap<String, MutableList<Delivery>>()

    val fault = FaultPolicy()

    /** Everything ever published into the fabric, in order -- the relay's stored log. */
    val publishedEvents: CopyOnWriteArrayList<Event> = CopyOnWriteArrayList()

    internal fun register(transport: ClientTransport) {
        transports[transport.owner] = transport
    }

    internal fun unregister(owner: String) {
        transports.remove(owner)
    }

    internal fun subscribe(owner: String, id: String, filters: List<BridgeSubscriptionFilter>, onEvent: suspend (Event) -> Unit) {
        synchronized(lock) {
            subscriptionsByOwner.getOrPut(owner) { LinkedHashMap() }[id] = Subscription(id, filters, onEvent)
        }
    }

    internal fun unsubscribe(owner: String, id: String) {
        synchronized(lock) {
            subscriptionsByOwner[owner]?.remove(id)
        }
    }

    /** Publishes into the fabric. Returns the number of clients that had a matching subscription. */
    suspend fun inject(event: Event): Int {
        publishedEvents += event
        return dispatch(event)
    }

    private suspend fun dispatch(event: Event): Int {
        val targets = synchronized(lock) {
            subscriptionsByOwner.entries.flatMap { (owner, subs) ->
                subs.values.filter { sub -> sub.filters.any { it.matches(event) } }.map { owner to it }
            }
        }
        targets.forEach { (owner, sub) -> deliver(owner, Delivery(event, sub.onEvent)) }
        return targets.size
    }

    private fun deliver(owner: String, delivery: Delivery) {
        if (fault.dropWhen(owner, delivery.event)) return
        synchronized(lock) {
            if (owner in partitioned) {
                buffered.getOrPut(owner) { ArrayList() } += delivery
                return
            }
        }
        transports[owner]?.enqueue(delivery, copies = fault.duplicateCopies)
    }

    /** Cuts [owner] off from the relay: deliveries are queued instead of applied. */
    fun partition(owner: String) {
        synchronized(lock) { partitioned += owner }
    }

    /** Restores [owner] and replays everything queued while partitioned, in arrival order. */
    fun heal(owner: String) {
        val replay = synchronized(lock) {
            partitioned -= owner
            buffered.remove(owner).orEmpty()
        }
        val transport = transports[owner]
        replay.forEach { transport?.enqueue(it, copies = fault.duplicateCopies) }
    }

    fun bufferedCount(owner: String): Int = synchronized(lock) { buffered[owner]?.size ?: 0 }
}

/**
 * One client's connection to a [RelayBus]. Ordering is preserved per client, which is what
 * an MLS participant requires: a commit and the message that follows it must arrive in the
 * order the relay stored them.
 */
class ClientTransport(
    val owner: String,
    private val bus: RelayBus,
    scope: CoroutineScope,
    private val relayUrl: String = DEFAULT_RELAY,
) : BridgeNostrTransport {
    private val queue = Channel<RelayBus.Delivery>(capacity = Channel.UNLIMITED)
    private val consumer: Job = scope.launch {
        for (delivery in queue) {
            runCatching { delivery.onEvent(delivery.event) }
        }
    }

    init {
        bus.register(this)
    }

    internal fun enqueue(delivery: RelayBus.Delivery, copies: Int) {
        repeat(copies.coerceAtLeast(1)) { queue.trySend(delivery) }
    }

    override fun connectedRelayCount(): Int = 1

    override suspend fun ensureRelays(relays: Collection<String>) = Unit

    override suspend fun publish(event: Event, relays: Collection<String>, signer: NostrSigner?): Int {
        if (bus.fault.rejectPublishesWhen(owner, event)) return 0
        return bus.inject(event)
    }

    override suspend fun publishWithOutcome(
        event: Event,
        relays: Collection<String>,
        signer: NostrSigner?,
    ): BridgePublishOutcome {
        if (bus.fault.rejectPublishesWhen(owner, event)) return BridgePublishOutcome(acceptedCount = 0)
        return BridgePublishOutcome(acceptedCount = bus.inject(event))
    }

    override suspend fun updateSubscription(
        subscriptionId: String,
        relays: Collection<String>,
        filters: List<BridgeSubscriptionFilter>,
        signer: NostrSigner?,
        onReconnect: (suspend () -> Unit)?,
        onEvent: suspend (Event) -> Unit,
    ) {
        bus.subscribe(owner, subscriptionId, filters, onEvent)
    }

    override suspend fun removeSubscription(subscriptionId: String) {
        bus.unsubscribe(owner, subscriptionId)
    }

    override suspend fun close() {
        bus.unregister(owner)
        queue.close()
        consumer.cancel()
    }

    companion object {
        const val DEFAULT_RELAY: String = "wss://relay.e2e.test"
    }
}
