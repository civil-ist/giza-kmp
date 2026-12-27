package mobi.giza.android.calls

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * docs/p2p-voice-calls.md, D5: a call's notification actions are that call's own. Android tells
 * PendingIntents apart by their data and not their extras, so two calls' actions must differ in
 * their data, and an action reads its call from nothing else.
 */
class CallIntentsTest {

    @Test
    fun `two calls' actions have different data, so neither's PendingIntent can become the other's`() {
        val a = "550e8400-e29b-41d4-a716-446655440000"
        val b = "11111111-2222-3333-4444-555555555555"
        assertNotEquals(CallIntents.dataFor(a), CallIntents.dataFor(b))
        assertEquals(a, CallIntents.callIdOf(CallIntents.dataFor(a)))
        assertEquals(b, CallIntents.callIdOf(CallIntents.dataFor(b)))
    }

    @Test
    fun `a call id the peer chose with odd characters comes back as it was`() {
        listOf("a:b", "x/y#z?q=1", "id with spaces", "%41", "ünï").forEach { id ->
            assertEquals(id, CallIntents.callIdOf(CallIntents.dataFor(id)))
        }
    }

    @Test
    fun `an action with no call, or not made for one, names no call`() {
        assertNull(CallIntents.callIdOf(null as String?))
        assertNull(CallIntents.callIdOf(""))
        assertNull(CallIntents.callIdOf("giza-call:"))
        assertNull(CallIntents.callIdOf("https://example.com/550e8400"))
        assertNull(CallIntents.callIdOf("550e8400-e29b-41d4-a716-446655440000"))
    }
}
