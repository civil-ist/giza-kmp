package mobi.giza.compose.mesh.identity

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.mesh.noise.hmacSha256
import mobi.giza.compose.mesh.wire.toLowerHex
import kotlin.random.Random

/**
 * Presence tags (D4 step 2): how a phone tells the people it already talks with that it is here,
 * without telling anyone else. Each tag is eight bytes of
 *
 * ```
 * contact: HMAC-SHA256(K(a, C),                          "giza-mesh-contact/v1" ‖ day ‖ senderNoiseStatic)
 * group:   HMAC-SHA256(MLS-Exporter("giza-mesh-presence", groupId, 32), "giza-mesh-group/v1" ‖ day ‖ senderNoiseStatic)
 * ```
 *
 * where `K` is the NIP-44 v2 conversation key, symmetric between the two npubs, and `day` is the UTC
 * day as a big-endian u64. The sender's Noise static key is in the input and the session has
 * authenticated it, so a tag copied into anyone else's session matches nothing. The list is padded
 * with random tags to a bucket, so its length says little.
 */
object PresenceTags {
    const val TAG_BYTES: Int = 8
    const val MAX_TAGS: Int = 256
    const val EXPORTER_LABEL: String = "giza-mesh-presence"
    private val BUCKETS = intArrayOf(16, 32, 64, 128, 256)
    private val CONTACT_CONTEXT = "giza-mesh-contact/v1".encodeToByteArray()
    private val GROUP_CONTEXT = "giza-mesh-group/v1".encodeToByteArray()
    private const val SECONDS_PER_DAY = 86_400L

    fun utcDay(epochSeconds: Long): Long = epochSeconds.floorDiv(SECONDS_PER_DAY)

    fun contactTag(conversationKey: ByteArray, day: Long, senderNoiseStatic: ByteArray): ByteArray =
        tag(conversationKey, CONTACT_CONTEXT, day, senderNoiseStatic)

    fun groupTag(exporterSecret: ByteArray, day: Long, senderNoiseStatic: ByteArray): ByteArray =
        tag(exporterSecret, GROUP_CONTEXT, day, senderNoiseStatic)

    private fun tag(key: ByteArray, context: ByteArray, day: Long, noise: ByteArray): ByteArray {
        require(noise.size == 32) { "a Noise static key is 32 bytes" }
        val dayBytes = ByteArray(8) { i -> (day ushr (56 - 8 * i)).toByte() }
        return hmacSha256(key, context + dayBytes + noise).copyOf(TAG_BYTES)
    }

    /** [tags], most important first, capped at [MAX_TAGS] and padded with random tags to a bucket, then shuffled. */
    fun padded(tags: List<ByteArray>, random: Random = Random.Default): List<ByteArray> {
        val kept = tags.take(MAX_TAGS)
        val bucket = BUCKETS.first { it >= kept.size }
        val filler = List(bucket - kept.size) { random.nextBytes(TAG_BYTES) }
        return (kept + filler).shuffled(random)
    }

    fun encode(tags: List<ByteArray>): ByteArray = tags.fold(ByteArray(0)) { acc, t ->
        require(t.size == TAG_BYTES) { "a presence tag is $TAG_BYTES bytes" }
        acc + t
    }

    /** Null when the list is not a whole number of tags, or longer than [MAX_TAGS]. */
    fun decode(bytes: ByteArray): List<ByteArray>? {
        if (bytes.size % TAG_BYTES != 0 || bytes.size / TAG_BYTES > MAX_TAGS) return null
        return (bytes.indices step TAG_BYTES).map { bytes.copyOfRange(it, it + TAG_BYTES) }
    }
}

/** Someone this identity talks with one to one, and the NIP-44 key between them. */
class ContactCandidate(val pubKey: HexKey, conversationKey: ByteArray) {
    val conversationKey: ByteArray = conversationKey.copyOf()
}

/**
 * A Marmot group this identity is in: the exporter secrets of its current epoch and its retained
 * ones (check 4), so a member one commit behind still matches, and the members a binding may name.
 */
class GroupCandidate(val groupId: String, val exporterSecrets: List<ByteArray>, val members: Set<HexKey>)

/** What a peer's tags matched: the contacts and groups it could be, before a binding says which. */
data class PresenceMatch(val contacts: Set<HexKey>, val groups: Set<String>) {
    val isEmpty: Boolean get() = contacts.isEmpty() && groups.isEmpty()

    /** Every npub a binding from this peer may name. */
    fun acceptable(groups: List<GroupCandidate>): Set<HexKey> =
        contacts + groups.filter { it.groupId in this.groups }.flatMap { it.members }
}

/**
 * Builds this phone's tags and matches a peer's. Pure: candidates come from the layer above, which
 * reads them from the database, and time comes in as `nowSeconds`.
 */
class PresenceTagger(private val contacts: List<ContactCandidate>, private val groups: List<GroupCandidate>) {

    /** Our tags for today, for a session whose local static key is [ourNoiseStatic]. */
    fun ours(ourNoiseStatic: ByteArray, nowSeconds: Long, random: Random = Random.Default): List<ByteArray> {
        val day = PresenceTags.utcDay(nowSeconds)
        val tags = contacts.map { PresenceTags.contactTag(it.conversationKey, day, ourNoiseStatic) } +
            groups.mapNotNull { g -> g.exporterSecrets.firstOrNull()?.let { PresenceTags.groupTag(it, day, ourNoiseStatic) } }
        return PresenceTags.padded(tags, random)
    }

    /**
     * Which contacts and groups [theirTags] name, given the peer's authenticated static key. Today,
     * yesterday and tomorrow are all tried, so two clocks either side of midnight still meet.
     */
    fun match(theirTags: List<ByteArray>, theirNoiseStatic: ByteArray, nowSeconds: Long): PresenceMatch {
        val wanted = theirTags.map { it.toKey() }.toHashSet()
        val today = PresenceTags.utcDay(nowSeconds)
        val days = listOf(today, today - 1, today + 1)
        val matchedContacts = contacts.filter { c ->
            days.any { d -> PresenceTags.contactTag(c.conversationKey, d, theirNoiseStatic).toKey() in wanted }
        }.map { it.pubKey }.toSet()
        val matchedGroups = groups.filter { g ->
            g.exporterSecrets.any { secret -> days.any { d -> PresenceTags.groupTag(secret, d, theirNoiseStatic).toKey() in wanted } }
        }.map { it.groupId }.toSet()
        return PresenceMatch(matchedContacts, matchedGroups)
    }

    private fun ByteArray.toKey(): String = toLowerHex()
}
