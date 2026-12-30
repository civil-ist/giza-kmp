package mobi.giza.compose.nostr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/** docs/message-timestamps.md, Phase 3: what a line is dated by, against a fixed arrival. */
class MessageTimeJvmTest {

    private val arrival = Instant.fromEpochSeconds(1_800_000_000)
    private val skew = MessageTime.MAX_FUTURE_SKEW_SECONDS

    @Test
    fun `a claim in the past is believed, however far back`() {
        val twoDaysAgo = arrival.epochSeconds - 2 * 86_400
        assertEquals(Instant.fromEpochSeconds(twoDaysAgo), MessageTime.claimed(twoDaysAgo, arrival))
    }

    @Test
    fun `a claim a little ahead is believed, and one further ahead is held to the skew`() {
        assertEquals(Instant.fromEpochSeconds(arrival.epochSeconds + skew), MessageTime.claimed(arrival.epochSeconds + skew, arrival))
        assertEquals(Instant.fromEpochSeconds(arrival.epochSeconds + skew), MessageTime.claimed(arrival.epochSeconds + 86_400, arrival))
    }

    @Test
    fun `a wrap's time is believed near its publication, and taken for fuzz past it`() {
        val published = arrival.epochSeconds - 60
        assertEquals(Instant.fromEpochSeconds(published - 30), MessageTime.fromWrap(published - 30, published, arrival))
        assertEquals(Instant.fromEpochSeconds(published), MessageTime.fromWrap(published - 2 * 86_400, published, arrival))
        assertEquals(Instant.fromEpochSeconds(published), MessageTime.fromWrap(published + 2 * skew, published, arrival))
    }

    @Test
    fun `a wrap with no publication to check against is still held back from the future`() {
        assertEquals(Instant.fromEpochSeconds(arrival.epochSeconds - 5), MessageTime.fromWrap(arrival.epochSeconds - 5, null, arrival))
        assertEquals(Instant.fromEpochSeconds(arrival.epochSeconds + skew), MessageTime.fromWrap(arrival.epochSeconds + 86_400, null, arrival))
    }

    @Test
    fun `a line is late once it reached this device more than a minute after it was sent`() {
        val sent = arrival
        assertEquals(false, MessageTime.arrivedLate(sent, Instant.fromEpochSeconds(sent.epochSeconds + 60)))
        assertEquals(true, MessageTime.arrivedLate(sent, Instant.fromEpochSeconds(sent.epochSeconds + 61)))
        assertEquals(false, MessageTime.arrivedLate(sent, Instant.fromEpochSeconds(sent.epochSeconds - 3_600)), "a line stored before its claim is not late")
    }
}
