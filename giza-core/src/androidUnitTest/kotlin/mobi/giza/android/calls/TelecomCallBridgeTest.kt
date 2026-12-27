package mobi.giza.android.calls

import android.telecom.DisconnectCause
import kotlin.test.Test
import kotlin.test.assertEquals
import mobi.giza.compose.calls.EndReason

/** docs/p2p-voice-calls.md, D5: how a call's end reads to Telecom, and its call log. */
class TelecomCallBridgeTest {

    @Test
    fun `every end reason maps to a cause Telecom accepts from a self-managed call`() {
        val accepted = setOf(DisconnectCause.LOCAL, DisconnectCause.REMOTE, DisconnectCause.REJECTED, DisconnectCause.MISSED, DisconnectCause.ERROR)
        EndReason.entries.forEach { reason ->
            listOf(true, false).forEach { incoming ->
                listOf(true, false).forEach { answered ->
                    val cause = TelecomCallBridge.causeOf(reason, incoming, answered)
                    assert(cause in accepted) { "$reason incoming=$incoming answered=$answered gave $cause" }
                }
            }
        }
    }

    @Test
    fun `a call to this device that rang out or was given up on is missed, one that was talked on is not`() {
        assertEquals(DisconnectCause.MISSED, TelecomCallBridge.causeOf(EndReason.TIMEOUT, incoming = true, answered = false))
        assertEquals(DisconnectCause.MISSED, TelecomCallBridge.causeOf(EndReason.PEER_HANGUP, incoming = true, answered = false))
        assertEquals(DisconnectCause.REMOTE, TelecomCallBridge.causeOf(EndReason.PEER_HANGUP, incoming = true, answered = true))
        assertEquals(DisconnectCause.REJECTED, TelecomCallBridge.causeOf(EndReason.REJECTED, incoming = true, answered = false))
        assertEquals(DisconnectCause.REMOTE, TelecomCallBridge.causeOf(EndReason.TIMEOUT, incoming = false, answered = false))
    }
}
