package mobi.giza.compose.database.model

import kotlin.test.Test
import kotlin.test.assertEquals
import mobi.giza.compose.exceptions.NostrPublishException

class BroadcastStatusTest {

    @Test
    fun `maps relay OK prefixes and exceptions to terminal vs retryable statuses`() {
        assertEquals(BroadcastStatus.PUBLISHED, BroadcastStatus.of(null))
        assertEquals(
            BroadcastStatus.PUBLISHED,
            BroadcastStatus.of(NostrPublishException(message = "duplicate: already have this event")),
        )

        assertEquals(
            BroadcastStatus.REJECTED,
            BroadcastStatus.of(NostrPublishException(message = "replaced: have newer event")),
        )
        assertEquals(
            BroadcastStatus.REJECTED,
            BroadcastStatus.of(NostrPublishException(message = "  replaced: have newer event  ")),
        )
        assertEquals(
            BroadcastStatus.REJECTED,
            BroadcastStatus.of(NostrPublishException(message = "blocked: not permitted")),
        )
        assertEquals(
            BroadcastStatus.REJECTED,
            BroadcastStatus.of(NostrPublishException(message = "invalid: bad sig")),
        )
        assertEquals(
            BroadcastStatus.REJECTED,
            BroadcastStatus.of(NostrPublishException(message = "pow: insufficient difficulty")),
        )
        assertEquals(
            BroadcastStatus.REJECTED,
            BroadcastStatus.of(NostrPublishException(message = "restricted: allowlist only")),
        )

        assertEquals(
            BroadcastStatus.FAILED,
            BroadcastStatus.of(NostrPublishException(message = "rate-limited: EVENT budget exhausted")),
        )
        assertEquals(
            BroadcastStatus.FAILED,
            BroadcastStatus.of(NostrPublishException(message = "error: internal")),
        )
        assertEquals(
            BroadcastStatus.FAILED,
            BroadcastStatus.of(RuntimeException("socket timeout")),
        )
    }
}
