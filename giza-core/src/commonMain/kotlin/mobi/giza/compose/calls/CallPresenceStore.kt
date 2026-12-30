package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import mobi.giza.compose.nostr.call.CallPresence
import mobi.giza.compose.nostr.call.CallSignals

/**
 * Who each Marmot group's calls have in them, as the group's [CallPresence] notices say
 * (docs/p2p-group-calls.md, Phase 7). Kept in memory: a notice is worth hours at most, and the
 * group's history brings recent ones back after a restart.
 *
 * Each member's latest word about each call stands, by its time; a word older than
 * [CallPresence.MAX_AGE_SECONDS], or dated ahead of the clock by more than its slack, is no word.
 * Any member can send notices, so what is kept is bounded: words past their age are dropped as
 * others arrive, and a room keeps the [MAX_CALLS_PER_ROOM] calls with the newest words.
 */
class CallPresenceStore(private val now: () -> Long = { Clock.System.now().epochSeconds }) {

    /** A call going on in a room: who has said they are in it, newest first. */
    data class Ongoing(val roomId: String, val callId: String, val present: List<HexKey>)

    private class Word(val joined: Boolean, val at: Long)

    /** Room to call to member to their latest word. */
    private val rooms = MutableStateFlow<Map<String, Map<String, Map<HexKey, Word>>>>(emptyMap())

    /** Records [sender]'s [notice] about a call in [roomId], said at [at] (epoch seconds). */
    fun record(roomId: String, sender: HexKey, notice: CallPresence.Notice, at: Long) {
        val clock = now()
        // A word dated ahead would outrank every later one, a left among them, until it aged out.
        if (!fresh(at, clock)) return
        val key = sender.lowercase()
        rooms.update { all ->
            val calls = all[roomId].orEmpty()
            val words = calls[notice.callId].orEmpty()
            val previous = words[key]
            if (previous != null && previous.at > at) return@update all
            val recorded = all + (roomId to (calls + (notice.callId to (words + (key to Word(notice.joined, at))))))
            prune(recorded, clock)
        }
    }

    private fun fresh(at: Long, clock: Long) = clock - at <= CallPresence.MAX_AGE_SECONDS && at - clock <= CallSignals.CLOCK_SLACK_SECONDS

    /** [all] without words past their age, the calls and rooms left empty, or a room's oldest calls past the cap. */
    private fun prune(all: Map<String, Map<String, Map<HexKey, Word>>>, clock: Long) = all.mapValues { (_, calls) ->
        calls.mapValues { (_, words) -> words.filterValues { fresh(it.at, clock) } }
            .filterValues { it.isNotEmpty() }
            .entries.sortedByDescending { (_, words) -> words.values.maxOf { it.at } }
            .take(MAX_CALLS_PER_ROOM)
            .associate { it.key to it.value }
    }.filterValues { it.isNotEmpty() }

    /**
     * The call going on in [roomId] that [me] could join, or null: the one with the most people
     * present, other than [me], by fresh words. [me]'s own word is left out, so a call this
     * person's other device is in still shows.
     */
    fun ongoing(roomId: String, me: HexKey): Flow<Ongoing?> = rooms.map { all -> ongoingIn(all[roomId].orEmpty(), roomId, me) }

    /** [ongoing], now. */
    fun ongoingNow(roomId: String, me: HexKey): Ongoing? = ongoingIn(rooms.value[roomId].orEmpty(), roomId, me)

    private fun ongoingIn(calls: Map<String, Map<HexKey, Word>>, roomId: String, me: HexKey): Ongoing? {
        val at = now()
        val self = me.lowercase()
        return calls.mapNotNull { (callId, words) ->
            val present = words.entries
                .filter { (key, word) -> key != self && word.joined && fresh(word.at, at) }
                .sortedByDescending { it.value.at }
                .map { it.key }
            if (present.isEmpty()) null else Ongoing(roomId, callId, present)
        }.maxByOrNull { it.present.size }
    }

    companion object {
        /** The most calls one room's words are kept for: a room has one call at a time, give or take glare. */
        const val MAX_CALLS_PER_ROOM = 8

        /** The process's store: notices arrive through the group pipeline, whichever identity runs. */
        val shared = CallPresenceStore()
    }
}
