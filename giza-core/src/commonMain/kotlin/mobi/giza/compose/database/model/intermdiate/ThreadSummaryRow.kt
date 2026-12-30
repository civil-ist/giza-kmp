package mobi.giza.compose.database.model.intermdiate

import kotlin.time.Instant

/**
 * One thread of a room as the transcript's channel shows it, counted in SQL rather than by
 * loading its replies (docs/android-performance.md, Phase 2.2): [replyCount] conversational
 * replies, [total] replies of every attachable kind, the newest at [lastReplyAt].
 */
data class ThreadSummaryRow(
    val rootId: String,
    val replyCount: Int,
    val total: Int,
    val lastReplyAt: Instant,
)
