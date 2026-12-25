package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatMessage

/**
 * Pure domain logic for NIP-25 (`kind:7`) emoji reactions and NIP-09 (`kind:5`) reaction retractions
 * in both Marmot MLS group rooms and NIP-17 direct-message rooms.
 */
object ChatReactions {
    const val MAX_REACTION_LENGTH = 32
    const val MAX_VISIBLE_PILLS = 4
    const val MAX_RECENT_EMOJIS = 24

    val DEFAULT_QUICK_REACTIONS: List<String> = listOf("❤️", "👍", "👎", "😂", "😮", "😢")

    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")

    /** Validates and normalizes a 64-character hex event ID or pubkey, or returns null. */
    fun normalizeHexIdOrNull(id: HexKey?): HexKey? =
        id?.trim()?.takeIf { HEX_64_REGEX.matches(it) }?.lowercase()

    /**
     * Normalizes raw reaction content:
     * - Trims outer whitespace.
     * - Maps NIP-25 `"+"` -> `"❤️"` and `"-"` -> `"👎"`.
     * - Rejects blank strings, ISO control/newline characters, or strings exceeding [MAX_REACTION_LENGTH].
     */
    fun normalizeContentOrNull(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val mapped = when (trimmed) {
            "+" -> "❤️"
            "-" -> "👎"
            else -> trimmed
        }
        if (mapped.length > MAX_REACTION_LENGTH) return null
        if (mapped.any { it.isISOControl() }) return null
        return mapped
    }

    /** Strips Unicode variation selectors (`U+FE0F`, `U+FE0E`) so presentation variants collapse to one key. */
    fun emojiKey(emoji: String): String =
        emoji.filterNot { it == '\uFE0F' || it == '\uFE0E' }

    /**
     * NIP-25 target extraction: returns the **last** valid 64-hex `e` tag value (lowercased),
     * matching White Noise / MDK (`["e", <targetInnerId>]` without requiring `p` or `k` tags).
     */
    fun extractTargetEventId(tags: Array<Array<String>>): HexKey? {
        var lastValid: HexKey? = null
        for (tag in tags) {
            if (tag.size >= 2 && tag[0] == "e") {
                val normalized = normalizeHexIdOrNull(tag[1])
                if (normalized != null) {
                    lastValid = normalized
                }
            }
        }
        return lastValid
    }

    /** Extracts all valid 64-hex `e` tag values (lowercased) cited by a `kind:5` deletion event. */
    fun extractDeletedEventIds(tags: Array<Array<String>>): Set<HexKey> {
        val ids = LinkedHashSet<HexKey>()
        for (tag in tags) {
            if (tag.size >= 2 && tag[0] == "e") {
                normalizeHexIdOrNull(tag[1])?.let(ids::add)
            }
        }
        return ids
    }

    /** Assembles NIP-25 tags for a Marmot inner `kind:7` reaction rumor. */
    fun assembleMarmotReactionTags(
        targetEventId: HexKey,
        targetAuthorPubKey: HexKey?,
        targetKind: Int?,
    ): Array<Array<String>> {
        val normalizedTarget = requireNotNull(normalizeHexIdOrNull(targetEventId)) {
            "Invalid targetEventId: $targetEventId"
        }
        val result = mutableListOf(arrayOf("e", normalizedTarget))
        normalizeHexIdOrNull(targetAuthorPubKey)?.let { author ->
            result.add(arrayOf("p", author))
        }
        targetKind?.let { kind ->
            result.add(arrayOf("k", kind.toString()))
        }
        return result.toTypedArray()
    }

    /**
     * Assembles NIP-25 tags for a NIP-17 gift-wrapped `kind:7` reaction rumor.
     * Preserves all [receiverTags] (`p` tags) so `GiftWrapPayload.aggregatedParticipantsPublicKey()`
     * derives the exact room ID in both 2-person and multi-person NIP-17 rooms.
     */
    fun assembleNip17ReactionTags(
        receiverTags: List<Array<String>>,
        targetEventId: HexKey,
        targetKind: Int?,
    ): Array<Array<String>> {
        val normalizedTarget = requireNotNull(normalizeHexIdOrNull(targetEventId)) {
            "Invalid targetEventId: $targetEventId"
        }
        val result = ArrayList<Array<String>>(receiverTags.size + 2)
        result.addAll(receiverTags)
        result.add(arrayOf("e", normalizedTarget))
        targetKind?.let { kind ->
            result.add(arrayOf("k", kind.toString()))
        }
        return result.toTypedArray()
    }

    /** Assembles NIP-09 `kind:5` deletion tags for retracting Marmot reactions. */
    fun assembleMarmotDeletionTags(reactionEventIds: Collection<HexKey>): Array<Array<String>> {
        val normalizedIds = reactionEventIds.mapNotNull(::normalizeHexIdOrNull).distinct()
        require(normalizedIds.isNotEmpty()) { "Deletion requires at least one valid reaction event id" }
        val result = ArrayList<Array<String>>(normalizedIds.size + 1)
        normalizedIds.forEach { id -> result.add(arrayOf("e", id)) }
        result.add(arrayOf("k", "7"))
        return result.toTypedArray()
    }

    /**
     * Assembles NIP-09 `kind:5` deletion tags for retracting NIP-17 gift-wrapped reactions.
     * Preserves all [receiverTags] so the room ID matches across all participants.
     */
    fun assembleNip17DeletionTags(
        receiverTags: List<Array<String>>,
        reactionEventIds: Collection<HexKey>,
    ): Array<Array<String>> {
        val normalizedIds = reactionEventIds.mapNotNull(::normalizeHexIdOrNull).distinct()
        require(normalizedIds.isNotEmpty()) { "Deletion requires at least one valid reaction event id" }
        val result = ArrayList<Array<String>>(receiverTags.size + normalizedIds.size + 1)
        result.addAll(receiverTags)
        normalizedIds.forEach { id -> result.add(arrayOf("e", id)) }
        result.add(arrayOf("k", "7"))
        return result.toTypedArray()
    }

    /**
     * Returns the protocol event ID that can be reacted to for [message], or null when the message
     * does not support reactions (system/ritual notices, unresolved placeholders, or private in-group DMs).
     */
    fun targetEventIdFor(message: ChatMessage): HexKey? {
        if (message.messageType != ChatMessage.TYPE_MESSAGE) return null
        return normalizeHexIdOrNull(message.marmotInnerEventId ?: message.giftWrapPayloadId)
    }

    data class ReactionEntry(
        val eventId: HexKey,
        val targetEventId: HexKey,
        val reactorPublicKey: HexKey,
        val emoji: String,
        val createdAt: Instant,
    )

    data class ReactionTally(
        val emoji: String,
        val count: Int,
        val mine: Boolean,
    )

    data class ReactionPill(
        val emoji: String?,
        val count: Int,
        val selected: Boolean,
        val omittedTypes: Int = 0,
    )

    /**
     * Aggregates [entries] into sorted reaction tallies.
     * Deduplicates per `(reactorPublicKey.lowercase(), emojiKey(emoji))` so duplicate reaction
     * events from the same sender count once; sorts by count DESC, mine DESC, emoji ASC.
     */
    fun tallyReactions(
        entries: List<ReactionEntry>,
        viewerPublicKey: HexKey,
    ): List<ReactionTally> {
        if (entries.isEmpty()) return emptyList()
        val viewerLower = viewerPublicKey.lowercase()
        val deduped = LinkedHashMap<Pair<String, String>, ReactionEntry>(entries.size)
        for (entry in entries) {
            val reactorLower = entry.reactorPublicKey.lowercase()
            val key = reactorLower to emojiKey(entry.emoji)
            if (key !in deduped) {
                deduped[key] = entry.copy(reactorPublicKey = reactorLower)
            }
        }
        data class Bucket(var displayEmoji: String, val reactors: MutableSet<String>)
        val buckets = LinkedHashMap<String, Bucket>()
        for (entry in deduped.values) {
            val eKey = emojiKey(entry.emoji)
            val bucket = buckets.getOrPut(eKey) { Bucket(entry.emoji, LinkedHashSet()) }
            bucket.reactors.add(entry.reactorPublicKey)
        }
        return buckets.values
            .map { bucket ->
                ReactionTally(
                    emoji = bucket.displayEmoji,
                    count = bucket.reactors.size,
                    mine = viewerLower in bucket.reactors,
                )
            }
            .sortedWith(
                compareByDescending<ReactionTally> { it.count }
                    .thenByDescending { it.mine }
                    .thenBy { it.emoji },
            )
    }

    /**
     * Converts [tallies] into up to [maxVisible] emoji pills plus one `"+N"` overflow pill when
     * more distinct reaction types exist.
     */
    fun buildPills(
        tallies: List<ReactionTally>,
        maxVisible: Int = MAX_VISIBLE_PILLS,
    ): List<ReactionPill> {
        if (tallies.isEmpty()) return emptyList()
        if (tallies.size <= maxVisible) {
            return tallies.map { ReactionPill(emoji = it.emoji, count = it.count, selected = it.mine) }
        }
        val visible = tallies.take(maxVisible).map {
            ReactionPill(emoji = it.emoji, count = it.count, selected = it.mine)
        }
        val omitted = tallies.drop(maxVisible)
        return visible + ReactionPill(
            emoji = null,
            count = omitted.sumOf { it.count },
            selected = omitted.any { it.mine },
            omittedTypes = omitted.size,
        )
    }

    /**
     * Deduplicates [entries] per `(reactorPublicKey.lowercase(), emojiKey(emoji))` and sorts
     * viewer's own reactions first, then chronological ascending, then reactor key, then emoji.
     */
    fun deduplicateParticipants(
        entries: List<ReactionEntry>,
        viewerPublicKey: HexKey,
    ): List<ReactionEntry> {
        if (entries.isEmpty()) return emptyList()
        val viewerLower = viewerPublicKey.lowercase()
        val deduped = LinkedHashMap<Pair<String, String>, ReactionEntry>(entries.size)
        for (entry in entries) {
            val reactorLower = entry.reactorPublicKey.lowercase()
            val key = reactorLower to emojiKey(entry.emoji)
            if (key !in deduped) {
                deduped[key] = entry.copy(reactorPublicKey = reactorLower)
            }
        }
        return deduped.values.sortedWith(
            compareBy<ReactionEntry> { it.reactorPublicKey != viewerLower }
                .thenBy { it.createdAt }
                .thenBy { it.reactorPublicKey }
                .thenBy { it.emoji },
        )
    }

    /** Prepends a trimmed non-blank [picked] emoji to [existing], deduplicating by [emojiKey] and capping at [limit]. */
    fun recordRecentEmoji(
        existing: List<String>,
        picked: String,
        limit: Int = MAX_RECENT_EMOJIS,
    ): List<String> {
        if (limit <= 0) return emptyList()
        val trimmed = picked.trim()
        val source = if (trimmed.isEmpty()) existing else listOf(trimmed) + existing
        return source
            .filter { it.isNotBlank() }
            .distinctBy { emojiKey(it) }
            .take(limit)
    }
}
