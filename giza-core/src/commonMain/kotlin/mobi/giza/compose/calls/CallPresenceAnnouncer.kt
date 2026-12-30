package mobi.giza.compose.calls

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.nostr.call.CallPresence

/**
 * Says to a group when this device joins its call and when it leaves (docs/p2p-group-calls.md,
 * Phase 7): joined as soon as it is in the call -- placing it, or past answering -- and left when
 * the call ends here. A call that only rang here says nothing. [announce] sends the notice into
 * the room; it decides whether the room is one notices go to (a Marmot group).
 */
class CallPresenceAnnouncer(private val announce: suspend (roomId: String, notice: CallPresence.Notice) -> Unit) {
    /** Calls this device said it joined: call id to room. */
    private val joined = mutableMapOf<String, String>()

    suspend fun follow(states: Flow<CallState>) = states.collect { onState(it) }

    suspend fun onState(state: CallState) {
        // A state flow keeps only the latest state: a call's end can be overtaken by the next call,
        // or by idle, before it is seen. Any call said joined that is no longer the call has ended.
        val current = (state as? CallState.Active)?.callId
        joined.keys.filter { it != current }.forEach { ended ->
            val room = joined.remove(ended) ?: return@forEach
            say(room, CallPresence.Notice(ended, joined = false))
        }
        when (state) {
            is CallState.Offering, is CallState.Connecting, is CallState.Connected -> {
                val active = state as CallState.Active
                val room = active.roomId ?: return
                if (!active.group || active.callId in joined) return
                joined[active.callId] = room
                say(room, CallPresence.Notice(active.callId, joined = true))
            }
            else -> Unit
        }
    }

    /**
     * Sends [notice], logging a failure: this runs beside the call itself, and a notice that could
     * not be queued must not take calls down for the identity. One missed is outlived by the
     * notice's age (CallPresence.MAX_AGE_SECONDS).
     */
    private suspend fun say(room: String, notice: CallPresence.Notice) {
        try {
            announce(room, notice)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "presence for ${notice.callId.take(8)} not sent" }
        }
    }

    private companion object {
        val logger = Logger.withTag("CallPresence")
    }
}
