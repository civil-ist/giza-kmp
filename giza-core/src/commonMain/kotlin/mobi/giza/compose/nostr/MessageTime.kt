package mobi.giza.compose.nostr

import kotlin.math.abs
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

    /** How much later than its sent time a line may reach this device before that is worth saying. */
    const val LATE_ARRIVAL_SECONDS: Long = 60L

    /**
     * Whether a line dated [createdAt] that this device stored at [savedAt] arrived late enough to
     * say so beside its sent time (docs/message-timestamps.md, Phase 4).
     */
    fun arrivedLate(createdAt: Instant, savedAt: Instant): Boolean =
        savedAt.epochSeconds - createdAt.epochSeconds > LATE_ARRIVAL_SECONDS

    /**
     * The time for a line read off a gift wrap that this device cannot open, inside a group event
     * published at [publishedAtSeconds] (docs/message-timestamps.md, F4).
     *
     * Giza dates an in-group wrap with its rumor's time, but NIP-59's default fuzzes it up to two
     * days into the past, and a client that keeps the default would put the line days out of place.
     * The wrap's time is believed only within [MAX_FUTURE_SKEW_SECONDS] of publication; past that it
     * is taken for fuzz, and the line is dated when it was published.
     */
    fun fromWrap(wrapCreatedAtSeconds: Long, publishedAtSeconds: Long?, receivedAt: Instant = Clock.System.now()): Instant {
        val chosen = when {
            publishedAtSeconds == null -> wrapCreatedAtSeconds
            abs(wrapCreatedAtSeconds - publishedAtSeconds) <= MAX_FUTURE_SKEW_SECONDS -> wrapCreatedAtSeconds
            else -> publishedAtSeconds
        }
        return claimed(chosen, receivedAt)
    }
}
