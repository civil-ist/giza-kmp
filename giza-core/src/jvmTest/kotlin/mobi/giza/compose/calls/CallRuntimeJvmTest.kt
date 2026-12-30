package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.nostr.call.CallSignal
import mobi.giza.compose.nostr.call.CallSignalInbox
import mobi.giza.compose.nostr.call.CallSignalWraps
import mobi.giza.compose.nostr.media.WrapPublisher

/** docs/p2p-voice-calls.md, Phase 4: the runtime between the live subscription and a call. */
class CallRuntimeJvmTest {

    private val me = NostrSignerInternal(KeyPair())
    private val friend = NostrSignerInternal(KeyPair())
    private val stranger = NostrSignerInternal(KeyPair())
    private val callId = "550e8400-e29b-41d4-a716-446655440000"

    private fun TestScope.runtime(engine: CallMediaEngine? = FakeCallMediaEngine()): CallRuntime {
        val now = { 1_800_000_000L + testScheduler.currentTime / 1000 }
        return CallRuntime(
            engineFactory = { engine },
            publisher = { WrapPublisher { _, _ -> true } },
            scope = backgroundScope,
            roomOf = { _, offer -> if (offer.sender == friend.pubKey) CallRoom("room-1", setOf(me.pubKey, friend.pubKey), group = false) else null },
            now = now,
        )
    }

    private suspend fun offerFrom(from: NostrSignerInternal, id: String = callId) = CallSignalWraps.wrap(
        CallSignalWraps.sign(from, CallSignal.Type.OFFER, listOf(me.pubKey), id, "v=0\r\n", 1_800_000_000L, CallType.VOICE),
        me.pubKey,
        1_800_000_000L,
    )

    @Test
    fun `an offer from a friend in the shared inbox rings, a stranger's does not`() = runTest {
        val calls = runtime()
        val job = backgroundScope.launch { calls.runAs(me.pubKey, me) }
        runCurrent()
        assertTrue(calls.available.value)

        CallSignalInbox.offerWrap(offerFrom(stranger, id = "99999999-0000-0000-0000-000000000000"))
        runCurrent()
        assertEquals(CallState.Idle, calls.state.value)

        CallSignalInbox.offerWrap(offerFrom(friend))
        runCurrent()
        assertIs<CallState.Incoming>(calls.state.value)

        job.cancel()
        runCurrent()
        assertFalse(calls.available.value, "a change of identity takes calls away")
        assertEquals(CallState.Idle, calls.state.value)
    }

    @Test
    fun `a platform with no engine offers no calls`() = runTest {
        val calls = runtime(engine = null)
        backgroundScope.launch { calls.runAs(me.pubKey, me) }
        runCurrent()
        assertFalse(calls.available.value)
        assertFalse(calls.startCall(friend.pubKey))
    }
}
