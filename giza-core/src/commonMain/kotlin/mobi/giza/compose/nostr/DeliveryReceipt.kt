package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind

/**
 * A delivery receipt between Giza devices in a Marmot group (docs/delivery-receipts.md, Phase 7).
 *
 * The receipt is a Marmot app event sent into the group, like a reaction: one per batch, citing
 * every message the device received in that group, whoever wrote it (R1, R4). Being an application
 * message, it counts as a witness when a fork is resolved, on purpose (R1).
 *
 * A member asks for receipts with [REQUEST_TAG] on each message they send. A device sends a receipt
 * into a group only while every other member's latest message asked, so no client that does not
 * know the kind is ever shown one (R2).
 */
object DeliveryReceipt {
    /** The first free kind after the stored-secret block; in neither Marmot's registry nor the retired list (R5). */
    const val KIND: Kind = 30430

    /** The tag a message carries when its sender wants receipts for it (R2). Its value is the receipt's version. */
    const val REQUEST_TAG_NAME = "receipts"
    const val VERSION = "1"
    val REQUEST_TAG: Array<String> = arrayOf(REQUEST_TAG_NAME, VERSION)

    /** How many messages one receipt cites at most; more go in the next one (R4). */
    const val MAX_CITED = 100

    /** The batching window, from the oldest receipt owed: random within it, so timing says less (R4). */
    const val MIN_DELAY_SECONDS = 2L
    const val MAX_DELAY_SECONDS = 10L

    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

    /** Whether a message with [tags] asks for a receipt this version understands. */
    fun asks(tags: Array<Array<String>>): Boolean =
        tags.any { it.size >= 2 && it[0] == REQUEST_TAG_NAME && it[1] == VERSION }

    /** [tags] with the request added, once. */
    fun withRequest(tags: Array<Array<String>>): Array<Array<String>> =
        if (asks(tags)) tags else tags + arrayOf(REQUEST_TAG)

    /** The tags of a receipt citing [citedIds]: one `e` each, in order. */
    fun tagsFor(citedIds: List<HexKey>): Array<Array<String>> {
        require(citedIds.isNotEmpty()) { "A receipt cites at least one message" }
        require(citedIds.size <= MAX_CITED) { "A receipt cites at most $MAX_CITED messages, not ${citedIds.size}" }
        return citedIds.map { arrayOf("e", it.lowercase()) }.toTypedArray()
    }

    /** The ids a receipt cites: its `e` tags that are 64 hex characters, lowercased, at most [MAX_CITED]. */
    fun citedIds(tags: Array<Array<String>>): List<HexKey> =
        tags.asSequence()
            .filter { it.size >= 2 && it[0] == "e" }
            .map { it[1].trim() }
            .filter { HEX_64.matches(it) }
            .map { it.lowercase() }
            .distinct()
            .take(MAX_CITED)
            .toList()
}
