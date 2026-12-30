package mobi.giza.compose.mesh.engine

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * How a platform radio hands [RadioEvent]s to the engine (docs/bluetooth-mesh.md, review of #223).
 * Two kinds, one order:
 *
 * - **control** (links up and down, failed dials) is never dropped: losing a `LinkDown` would leave
 *   the engine writing to a link that is gone while its sends report success;
 * - **data** (frames received, devices discovered) is admitted only while fewer than [maxPendingData]
 *   wait, counted from the moment a frame is first seen. A peer that floods costs dropped frames, not
 *   memory. [admit] before copying or posting a frame anywhere, then [offer] it, or [release] it if it
 *   turns out to be stale.
 *
 * Every event carries the generation it was made in. [newGeneration], on each stop, makes anything
 * still queued from the session before invisible to the next one, so an old link's frames can never
 * reach a new engine that happens to reuse the handle.
 */
@OptIn(ExperimentalAtomicApi::class)
class RadioEventQueue(private val maxPendingData: Int = DEFAULT_MAX_PENDING_DATA) {
    private class Tagged(val generation: Int, val event: RadioEvent)

    private val queue = Channel<Tagged>(Channel.UNLIMITED)
    private val pending = AtomicInt(0)
    private val generationCounter = AtomicInt(0)

    val generation: Int get() = generationCounter.load()

    /** The events of the current generation, in the order they were offered. One collector at a time. */
    val events: Flow<RadioEvent> = flow {
        for (tagged in queue) {
            if (tagged.event.isData) pending.addAndFetch(-1)
            if (tagged.generation == generationCounter.load()) emit(tagged.event)
        }
    }

    /** Frames waiting, admitted but not yet taken. */
    val pendingData: Int get() = pending.load()

    fun control(event: RadioEvent) {
        require(!event.isData) { "data goes through admit and offer" }
        queue.trySend(Tagged(generation, event))
    }

    /** Reserves room for one data event; false, and nothing reserved, when [maxPendingData] already wait. */
    fun admit(): Boolean {
        if (pending.addAndFetch(1) <= maxPendingData) return true
        pending.addAndFetch(-1)
        return false
    }

    /** Gives back a reservation from [admit] for a frame that will not be offered after all. */
    fun release() {
        pending.addAndFetch(-1)
    }

    /** A data event, after [admit] said yes. */
    fun offer(event: RadioEvent) {
        require(event.isData) { "control events go through control" }
        queue.trySend(Tagged(generation, event))
    }

    /** [admit] and [offer] together, for a frame that is already where it can be handed over. */
    fun offerIfRoom(event: RadioEvent): Boolean = admit().also { if (it) offer(event) }

    fun newGeneration() {
        generationCounter.addAndFetch(1)
    }

    private val RadioEvent.isData: Boolean get() = this is RadioEvent.Received || this is RadioEvent.Discovered

    companion object {
        /** About 128 KB of 256-byte frames: seconds of a busy mesh, far short of trouble. */
        const val DEFAULT_MAX_PENDING_DATA: Int = 512
    }
}
