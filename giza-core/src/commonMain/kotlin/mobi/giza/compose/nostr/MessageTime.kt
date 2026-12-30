package mobi.giza.compose.nostr

import kotlin.time.Clock
import kotlin.time.Instant

/**
 * When a line in a transcript happened: its author's claim, held back from the future
 * (docs/message-timestamps.md).
 *
 * A line is dated by the `created_at` its author signed or hashed -- never the wrap's, the
 * seal's or the outer kind:445's, and never by when this device got round to it. The claim is
 * believed in the past: a phone held offline really did write its message then. It is not
 * believed more than [MAX_FUTURE_SKEW_SECONDS] ahead of arrival, because a sender whose clock
 * runs fast would otherwise pin their line to the bottom of the transcript, and their room to
 * the top of the chat list, until real time caught up.
 *
 * Only the `ChatMessage` is held back. The rumor or inner event keeps its claim exactly, since
 * its `created_at` is part of its id.
 */
object MessageTime {
    /** As far ahead of arrival as a line may be dated: the bound imported history already uses. */
    const val MAX_FUTURE_SKEW_SECONDS: Long = 15 * 60L

    /** The time to date a line whose author claimed [createdAtSeconds], arriving at [receivedAt]. */
    fun claimed(createdAtSeconds: Long, receivedAt: Instant = Clock.System.now()): Instant =
        claimed(Instant.fromEpochSeconds(createdAtSeconds), receivedAt)

    /** [claimed] for a time already read into an [Instant]. */
    fun claimed(createdAt: Instant, receivedAt: Instant = Clock.System.now()): Instant {
        val latest = Instant.fromEpochSeconds(receivedAt.epochSeconds + MAX_FUTURE_SKEW_SECONDS)
        return if (createdAt > latest) latest else createdAt
    }
}
