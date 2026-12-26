package mobi.giza.compose.nostr.media

import okio.Buffer

/**
 * Bencoding (BEP 3), as much of it as a single-file torrent needs. docs/p2p-media-webtorrent.md, D3.
 *
 * Values are [Long] (and [Int], encoded as a long), [ByteArray] and [String] (a byte string; a
 * [String] is its UTF-8 bytes), [List] and [Map] with [String] keys. A dictionary is written with
 * its keys sorted as raw bytes, which BEP 3 requires and an infohash depends on: two encoders that
 * order keys differently compute different infohashes for the same torrent.
 *
 * [decode] reads strings back as [ByteArray], because a torrent's `pieces` is binary.
 */
object Bencode {

    fun encode(value: Any): ByteArray = Buffer().also { write(it, value) }.readByteArray()

    private fun write(out: Buffer, value: Any) {
        when (value) {
            is Int -> write(out, value.toLong())
            is Long -> out.writeUtf8("i").writeUtf8(value.toString()).writeUtf8("e")
            is String -> write(out, value.encodeToByteArray())
            is ByteArray -> out.writeUtf8(value.size.toString()).writeUtf8(":").write(value)
            is List<*> -> {
                out.writeUtf8("l")
                value.forEach { write(out, requireNotNull(it) { "a bencoded list holds no null" }) }
                out.writeUtf8("e")
            }
            is Map<*, *> -> {
                out.writeUtf8("d")
                val entries = value.entries.map { (key, item) ->
                    require(key is String) { "a bencoded dictionary's keys are strings, was ${key?.let { it::class }}" }
                    key.encodeToByteArray() to requireNotNull(item) { "a bencoded dictionary holds no null" }
                }
                entries.sortedWith { a, b -> compareBytes(a.first, b.first) }.forEach { (key, item) ->
                    write(out, key)
                    write(out, item)
                }
                out.writeUtf8("e")
            }
            else -> throw IllegalArgumentException("not bencodable: ${value::class}")
        }
    }

    /** Raw-byte order, unsigned, as BEP 3 sorts dictionary keys. */
    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val diff = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    /** The one value [bytes] holds; trailing bytes are an error. */
    fun decode(bytes: ByteArray): Any {
        val reader = Reader(bytes)
        val value = reader.value()
        require(reader.position == bytes.size) { "trailing bytes after the bencoded value" }
        return value
    }

    private class Reader(private val bytes: ByteArray) {
        var position = 0

        fun value(): Any {
            require(position < bytes.size) { "bencoded value ends early" }
            return when (val c = bytes[position].toInt().toChar()) {
                'i' -> {
                    position++
                    integerUntil('e')
                }
                'l' -> {
                    position++
                    buildList {
                        while (peek() != 'e') add(value())
                        position++
                    }
                }
                'd' -> {
                    position++
                    buildMap {
                        while (peek() != 'e') {
                            val key = (value() as? ByteArray)?.decodeToString()
                                ?: throw IllegalArgumentException("a dictionary key is not a string")
                            put(key, value())
                        }
                        position++
                    }
                }
                in '0'..'9' -> {
                    val length = integerUntil(':')
                    require(length in 0..(bytes.size - position).toLong()) { "byte string runs past the end" }
                    bytes.copyOfRange(position, position + length.toInt()).also { position += length.toInt() }
                }
                else -> throw IllegalArgumentException("unexpected '$c' at $position")
            }
        }

        private fun peek(): Char {
            require(position < bytes.size) { "bencoded value ends early" }
            return bytes[position].toInt().toChar()
        }

        private fun integerUntil(end: Char): Long {
            val start = position
            while (peek() != end) position++
            val text = bytes.copyOfRange(start, position).decodeToString()
            position++
            return text.toLongOrNull() ?: throw IllegalArgumentException("not an integer: '$text'")
        }
    }
}
