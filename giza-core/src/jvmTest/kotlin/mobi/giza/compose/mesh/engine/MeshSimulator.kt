package mobi.giza.compose.mesh.engine

import mobi.giza.compose.mesh.wire.MeshId
import java.util.PriorityQueue
import kotlin.random.Random

/**
 * N engines joined by in-memory links on virtual time (Phase 2). Frames can be lost (a seeded
 * random) or delayed; nothing waits on a real clock. A link between `a` and `b` has the handle
 * `"a>b"` on a's side and `"b>a"` on b's.
 */
class MeshSimulator(seed: Int = 7, private val latencyMs: Long = 20) {
    private val random = Random(seed)
    var lossRate: Double = 0.0
    var nowMs: Long = 1_000_000
        private set

    inner class Node(val name: String, identity: MeshIdentity, config: MeshConfig) {
        val engine = MeshEngine(identity, config, wallClockMs = { nowMs }, random = Random(name.hashCode()))
        val events = ArrayList<MeshEvent>()
        val peerId: MeshId get() = engine.peerId
        var writes = 0

        inline fun <reified T : MeshEvent> received(): List<T> = events.filterIsInstance<T>()

        fun apply(out: EngineOutput) {
            events += out.events
            for (c in out.commands) command(this, c)
        }
    }

    private class Delivery(val atMs: Long, val order: Long, val action: () -> Unit)

    private val nodes = LinkedHashMap<String, Node>()
    private val links = HashSet<Pair<String, String>>()
    private val reachable = HashSet<Pair<String, String>>()
    private val queue = PriorityQueue<Delivery>(compareBy<Delivery>({ it.atMs }, { it.order }))
    private var order = 0L

    fun node(name: String, identity: MeshIdentity = MeshIdentity.generate(name), config: MeshConfig = MeshConfig()): Node =
        Node(name, identity, config).also { nodes[name] = it }

    operator fun get(name: String): Node = nodes.getValue(name)

    /** Brings up a link both ways, as a GATT connection does. */
    fun connect(a: String, b: String) {
        links += a to b
        links += b to a
        this[a].apply(this[a].engine.onRadioEvent(RadioEvent.LinkUp("$a>$b", device = b), nowMs))
        this[b].apply(this[b].engine.onRadioEvent(RadioEvent.LinkUp("$b>$a", device = null), nowMs))
    }

    /** Drops a link at the radio: both sides hear it go down. */
    fun disconnect(a: String, b: String) {
        if (!links.remove(a to b)) return
        links.remove(b to a)
        this[a].apply(this[a].engine.onRadioEvent(RadioEvent.LinkDown("$a>$b"), nowMs))
        this[b].apply(this[b].engine.onRadioEvent(RadioEvent.LinkDown("$b>$a"), nowMs))
    }

    /** Lets [a]'s dials to [b] succeed. */
    fun inRange(a: String, b: String) {
        reachable += a to b
    }

    private fun schedule(afterMs: Long, action: () -> Unit) {
        queue += Delivery(nowMs + afterMs, order++, action)
    }

    private fun command(from: Node, c: RadioCommand) {
        when (c) {
            is RadioCommand.Write -> {
                from.writes++
                val (a, b) = c.link.split('>')
                if (a to b !in links) return
                if (random.nextDouble() < lossRate) return
                val bytes = c.bytes
                schedule(c.afterMs + latencyMs) {
                    if (a to b in links) this[b].apply(this[b].engine.onRadioEvent(RadioEvent.Received("$b>$a", bytes), nowMs))
                }
            }
            is RadioCommand.Disconnect -> {
                val (a, b) = c.link.split('>')
                links.remove(a to b)
                links.remove(b to a)
                schedule(latencyMs) { this[b].apply(this[b].engine.onRadioEvent(RadioEvent.LinkDown("$b>$a"), nowMs)) }
            }
            is RadioCommand.Dial -> schedule(latencyMs) {
                if (from.name to c.device in reachable) {
                    connect(from.name, c.device)
                } else {
                    from.apply(from.engine.onRadioEvent(RadioEvent.DialFailed(c.device), nowMs))
                }
            }
        }
    }

    /** Runs deliveries until [forMs] of virtual time has passed, ticking every engine as it goes. */
    fun run(forMs: Long = 5_000, tickMs: Long? = null) {
        val end = nowMs + forMs
        var nextTick = tickMs?.let { nowMs + it }
        while (true) {
            val next = queue.peek()
            val tickDue = nextTick != null && (next == null || nextTick <= next.atMs) && nextTick <= end
            when {
                tickDue -> {
                    nowMs = nextTick!!
                    nodes.values.forEach { it.apply(it.engine.onTick(nowMs)) }
                    nextTick = nowMs + tickMs!!
                }
                next != null && next.atMs <= end -> {
                    queue.poll()
                    nowMs = next.atMs
                    next.action()
                }
                else -> break
            }
        }
        nowMs = end
    }

    fun advance(ms: Long) {
        nowMs += ms
    }

    fun sendPrivate(from: String, to: String, plaintext: ByteArray): Boolean {
        val (ok, out) = this[from].engine.sendPrivate(this[to].peerId, plaintext, nowMs)
        this[from].apply(out)
        return ok
    }
}
