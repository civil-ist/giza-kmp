package mobi.giza.compose.mesh.wire

/**
 * One fragment (spec §8.4), the payload of a `0x20` packet:
 * `fragmentID(8) | index(u16) | total(u16) | originalType(1) | chunk`. Fragments carry slices of the
 * encoded original frame and inherit its sender, recipient, ttl and timestamp; they are unsigned.
 */
class Fragment(
    val fragmentId: MeshId,
    val index: Int,
    val total: Int,
    val originalType: Int,
    chunk: ByteArray,
) {
    val chunk: ByteArray = chunk.copyOf()

    fun encodePayload(): ByteArray =
        ByteWriter().bytes(fragmentId.toByteArray()).u16(index).u16(total).u8(originalType).bytes(chunk).toByteArray()

    override fun equals(other: Any?): Boolean = other is Fragment && other.fragmentId == fragmentId &&
        other.index == index && other.total == total && other.originalType == originalType && other.chunk.contentEquals(chunk)

    override fun hashCode(): Int = 31 * fragmentId.hashCode() + index

    companion object {
        const val HEADER_SIZE: Int = 13
        const val MAX_FRAGMENTS: Int = 8192

        fun decodePayload(p: ByteArray): Fragment? {
            if (p.size < HEADER_SIZE) return null
            val r = ByteReader(p)
            return Fragment(MeshId(r.bytes(8)), r.u16(), r.u16(), r.u8(), r.bytes(r.remaining))
        }

        /** Splits [data] into fragments of at most [chunkSize]; null when it would take more than [MAX_FRAGMENTS]. */
        fun split(data: ByteArray, fragmentId: MeshId, originalType: Int, chunkSize: Int): List<Fragment>? {
            if (chunkSize <= 0) return null
            val count = maxOf(1, (data.size + chunkSize - 1) / chunkSize)
            if (count > MAX_FRAGMENTS) return null
            return List(count) { i ->
                val from = i * chunkSize
                Fragment(fragmentId, i, count, originalType, data.copyOfRange(from, minOf(data.size, from + chunkSize)))
            }
        }
    }
}

/**
 * Reassembles fragments from untrusted peers, keyed by `(sender, fragmentID)`. Hardened as Sonar's
 * is: sparse storage, per-stream and global byte budgets, idle and absolute lifetimes, and a protect
 * window so a live stream is never evicted by a flood of fresh ones. Time is always passed in.
 */
class FragmentReassembler {
    private class Bucket(val total: Int, val createdMs: Long) {
        val chunks = HashMap<Int, ByteArray>()
        var bytes = 0
        var lastTouchMs = createdMs
    }

    private data class Key(val sender: MeshId, val fragmentId: MeshId)

    private val buckets = LinkedHashMap<Key, Bucket>()

    val bufferedBytes: Int get() = buckets.values.sumOf { it.bytes }
    val streams: Int get() = buckets.size

    /** Drops streams idle past [STREAM_IDLE_TIMEOUT_MS] or older than [STREAM_MAX_LIFETIME_MS]. */
    fun sweep(nowMs: Long) {
        buckets.entries.removeAll { (_, b) ->
            nowMs - b.lastTouchMs >= STREAM_IDLE_TIMEOUT_MS || nowMs - b.createdMs >= STREAM_MAX_LIFETIME_MS
        }
    }

    /** Adds [fragment]; returns the whole original frame once the last piece arrives. */
    fun add(sender: MeshId, fragment: Fragment, nowMs: Long): ByteArray? {
        if (fragment.total == 0 || fragment.index >= fragment.total || fragment.total > Fragment.MAX_FRAGMENTS) return null
        val key = Key(sender, fragment.fragmentId)
        if (key !in buckets && buckets.size >= MAX_STREAMS) {
            sweep(nowMs)
            if (buckets.size >= MAX_STREAMS) {
                val stalest = buckets.entries.minByOrNull { it.value.lastTouchMs } ?: return null
                if (nowMs - stalest.value.lastTouchMs < STREAM_EVICT_PROTECT_MS) return null
                buckets.remove(stalest.key)
            }
        }
        val replacedNow = buckets[key]?.chunks?.get(fragment.index)?.size ?: 0
        val projected = bufferedBytes - replacedNow + fragment.chunk.size
        if (projected > MAX_TOTAL_STREAM_BYTES && !reclaim(key, projected - MAX_TOTAL_STREAM_BYTES, nowMs)) return null

        val bucket = buckets.getOrPut(key) { Bucket(fragment.total, nowMs) }
        if (bucket.total != fragment.total) return null
        val replaced = bucket.chunks[fragment.index]?.size ?: 0
        if (bucket.bytes - replaced + fragment.chunk.size > MAX_STREAM_BYTES) {
            buckets.remove(key)
            return null
        }
        bucket.lastTouchMs = nowMs
        bucket.bytes = bucket.bytes - replaced + fragment.chunk.size
        bucket.chunks[fragment.index] = fragment.chunk
        if (bucket.chunks.size < bucket.total) return null
        buckets.remove(key)
        val out = ByteWriter()
        for (i in 0 until bucket.total) out.bytes(bucket.chunks.getValue(i))
        return out.toByteArray()
    }

    private fun reclaim(keep: Key, needed: Int, nowMs: Long): Boolean {
        var freed = 0
        while (freed < needed) {
            val victim = buckets.entries
                .filter { it.key != keep && nowMs - it.value.lastTouchMs >= STREAM_EVICT_PROTECT_MS }
                .maxByOrNull { it.value.bytes } ?: return false
            buckets.remove(victim.key)
            freed += victim.value.bytes
        }
        return true
    }

    companion object {
        const val MAX_STREAMS: Int = 256
        const val STREAM_IDLE_TIMEOUT_MS: Long = 30_000
        const val STREAM_MAX_LIFETIME_MS: Long = 5 * 60 * 1_000
        const val MAX_STREAM_BYTES: Int = PayloadLimits.MAX_FRAMED_FILE_BYTES
        const val MAX_TOTAL_STREAM_BYTES: Int = 8 * MAX_STREAM_BYTES
        const val STREAM_EVICT_PROTECT_MS: Long = 2_000
    }
}
