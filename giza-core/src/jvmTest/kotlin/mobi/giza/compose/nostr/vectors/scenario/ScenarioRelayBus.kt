package mobi.giza.compose.nostr.vectors.scenario

import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlinx.serialization.json.JsonObject

/** What a published event is, in the selector vocabulary of Scenario IR. */
internal enum class TransportClass(val wire: String) {
    COMMIT("commit"),
    PROPOSAL("proposal"),
    APPLICATION("application"),
    WELCOME("welcome"),
    ;

    fun matches(selector: String): Boolean = selector == wire || (selector == "group_message" && this != WELCOME)
}

internal class InFlight(
    val event: Event,
    val sender: String,
    val transportClass: TransportClass,
    /** The scenario's label for the publication this event belongs to, when it has one. */
    val publication: String?,
    /**
     * A Welcome is addressed to the clients that can open it -- the device whose KeyPackage it
     * consumed, or every device of the account; group traffic goes to everyone but the sender.
     */
    val recipients: Set<String>?,
)

/**
 * MDK's packet bus (`src/bus.rs`) for Nostr events: one queue, in emission order, that
 * `deliver_all` empties into every client's inbox but the sender's. A Welcome goes only to the
 * client it is addressed to. A partition is an allowlist: what is delivered while it stands
 * reaches only the clients on it, and is gone for the rest -- delivery consumes the queue, as a
 * relay a client is cut off from never replays.
 *
 * The fault actions resolve a selector against the queue as it stands, as bus.rs's
 * `semantic_queue_index` does: by sender, publication, class and occurrence among the matches.
 */
internal class ScenarioRelayBus(private val clients: () -> Collection<String>) {
    private val queue = mutableListOf<InFlight>()
    private val withheld = mutableMapOf<String, MutableList<InFlight>>()
    private val inboxes = mutableMapOf<String, ArrayDeque<InFlight>>()
    private var partition: Set<String>? = null

    fun publish(item: InFlight) { queue += item }

    fun inbox(client: String): ArrayDeque<InFlight> = inboxes.getOrPut(client) { ArrayDeque() }

    fun deliverAll() {
        val batch = queue.toList()
        queue.clear()
        for (item in batch) for (client in clients()) {
            if (client == item.sender) continue
            if (partition?.contains(client) == false) continue
            if (item.recipients != null && client !in item.recipients) continue
            inbox(client).addLast(item)
        }
    }

    fun setPartition(allow: Set<String>?) { partition = allow }

    private fun index(selector: JsonObject): Int {
        val sender = selector.stringOrNull("sender")
        val publication = selector.stringOrNull("publication")
        val transportClass = selector.stringOrNull("class")
        val actionId = selector.stringOrNull("action_id")
        require(actionId == null) { "selecting by action id is not supported" }
        require(sender != null || publication != null || transportClass != null) { "a selector names nothing" }
        val occurrence = selector.intOrNull("occurrence") ?: 0
        return queue.withIndex()
            .filter { (_, item) ->
                (sender == null || item.sender == sender) &&
                    (publication == null || item.publication == publication) &&
                    (transportClass == null || item.transportClass.matches(transportClass))
            }
            .elementAtOrNull(occurrence)?.index
            ?: throw ScenarioStepFailure("no queued message matches $selector")
    }

    fun omit(selector: JsonObject) { queue.removeAt(index(selector)) }

    fun duplicate(selector: JsonObject) {
        val at = index(selector)
        queue.add(at + 1, queue[at])
    }

    fun withhold(selector: JsonObject, label: String) {
        withheld.getOrPut(label) { mutableListOf() } += queue.removeAt(index(selector))
    }

    fun release(label: String) {
        queue += withheld.remove(label) ?: throw ScenarioStepFailure("nothing is withheld under $label")
    }

    /**
     * Scenario IR names the new order by selectors; bus.rs takes a permutation of the whole queue.
     * The selected messages move, in the order given, into the slots they held between them, and
     * everything else stays where it was.
     */
    fun reorder(order: List<JsonObject>) {
        val picked = order.map { index(it) }
        require(picked.toSet().size == picked.size) { "a reorder names one message twice" }
        val items = picked.map { queue[it] }
        picked.sorted().zip(items).forEach { (slot, item) -> queue[slot] = item }
    }
}

/** A step the subject could not carry out: the scenario fails at it. */
internal class ScenarioStepFailure(message: String, cause: Throwable? = null) : Exception(message, cause)
