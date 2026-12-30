package mobi.giza.compose.mesh.wire

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Both reference clients' own codec output (resources/bitchat-vectors, see its README), replayed
 * against `mesh/wire`. This is the interop guarantee D9 promises: a byte that moves here is a wire
 * change.
 *
 * Kinds for codecs that belong to later phases (bitchat private messages, file packets) are counted
 * but not replayed yet; [DEFERRED] names them so a new kind cannot slip through unnoticed.
 */
class MeshWireVectorsJvmTest {

    @Test
    fun `bitchat iOS vectors`() = run("bitchat-ios.json")

    @Test
    fun `bitchat-android vectors`() = run("bitchat-android.json")

    private fun run(file: String) {
        val text = javaClass.getResource("/bitchat-vectors/$file")?.readText() ?: fail("$file is not on the test classpath")
        val cases = Json.parseToJsonElement(text).jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
        val counts = sortedMapOf<String, Int>()
        for (case in cases) {
            val kind = case.str("kind")
            val name = case.str("name")
            val input = case.obj("input")
            val exp = case.obj("expected")
            val ctx = "$file / $kind / $name"
            counts[kind] = (counts[kind] ?: 0) + 1
            when (kind) {
                "padding" -> assertContentEquals(
                    hex(exp["padded"]), MeshPadding.pad(hex(input["data"]), input.long("target").toInt()), ctx,
                )
                "optimal_block_size" -> assertEquals(
                    exp.long("block").toInt(), MeshPadding.optimalBlockSize(input.long("size").toInt()), ctx,
                )
                "unpad" -> assertContentEquals(hex(exp["unpadded"]), MeshPadding.unpad(hex(input["data"])), ctx)
                "should_compress" -> assertEquals(
                    exp.getValue("result").jsonPrimitive.boolean, MeshCompression.shouldCompress(hex(input["payload"])), ctx,
                )
                "compress" -> checkCompress(file, input, exp, ctx)
                "packet_encode" -> checkPacketEncode(file, input, exp, ctx)
                "packet_reencode_preserves_wire" -> {
                    val d = MeshPacket.decode(hex(input["padded"]))
                    val w = assertNotNull(d.wirePayload, ctx)
                    assertEquals(exp.getValue("decoded_wire_compressed").jsonPrimitive.boolean, w.compressed, ctx)
                    assertContentEquals(hex(exp["decoded_wire_bytes"]), w.bytes, ctx)
                    assertContentEquals(hex(exp["reencoded"]), d.encodeUnpadded(), ctx)
                    assertContentEquals(hex(exp["reencoded_padded"]), d.encode(), ctx)
                }
                "packet_decode_reject" -> assertFailsWith<MeshWireException>(ctx) { MeshPacket.decode(hex(input["bytes"])) }
                "packet_decode_accept" -> {
                    val d = MeshPacket.decode(hex(input["bytes"]))
                    assertContentEquals(hex(exp["payload"]), d.payload, ctx)
                    if ("route" in exp) assertNull(d.route, ctx)
                }
                "peer_id" -> {
                    val key = input["noise_public_key"] ?: input.getValue("noise_static_pubkey")
                    if (exp["peer_id"] is JsonNull) continue
                    assertEquals(exp.str("peer_id"), MeshId.ofNoiseKey(hex(key)).hex, ctx)
                }
                "capabilities" -> {
                    val raw = input["raw"]
                    if (raw != null) {
                        assertContentEquals(hex(exp["encoded"]), PeerCapabilities(raw.u64()).encoded(), ctx)
                    } else {
                        val c = PeerCapabilities.decode(hex(input["encoded"]))
                        assertEquals(exp.getValue("raw").u64(), c.raw, ctx)
                        assertContentEquals(hex(exp["reencoded"]), c.encoded(), ctx)
                    }
                }
                "announce_tlv" -> checkAnnounceTlv(input, exp, ctx)
                "announce_decode" -> checkAnnounceDecode(input, exp, ctx)
                "peer_state_tlv" -> checkPeerState(input, exp, ctx)
                "noise_payload" -> checkNoisePayload(input, exp, name, ctx)
                "fragment_payload" -> checkFragments(input, exp, ctx)
                "private_message_tlv" -> checkPrivateMessage(input, exp, name, ctx)
                in DEFERRED -> Unit
                else -> fail("$ctx: unknown vector kind")
            }
        }
        assertTrue(counts.values.sum() >= 80, "$file: suspiciously few cases: $counts")
    }

    /** The upstream stream must inflate; ours must be the same bytes wherever the reference encoder is zlib at level 5. */
    private fun checkCompress(file: String, input: JsonObject, exp: JsonObject, ctx: String) {
        val payload = hex(input["payload"])
        val stream = opt(exp["compressed"])
        if (stream == null) {
            assertNull(MeshCompression.compress(payload), "$ctx: upstream declined to compress, we did")
            return
        }
        assertContentEquals(payload, MeshCompression.decompress(stream, payload.size), "$ctx: inflate upstream stream")
        val ours = assertNotNull(MeshCompression.compress(payload), "$ctx: upstream compressed, we did not")
        if (deflateByteExact(file, payload)) assertContentEquals(stream, ours, "$ctx: our stream is the reference encoder's")
    }

    private fun checkPacketEncode(file: String, input: JsonObject, exp: JsonObject, ctx: String) {
        val p = packetFrom(input)
        val expectedUnpadded = opt(exp["unpadded"])
        if (expectedUnpadded == null) {
            assertFailsWith<MeshWireException>("$ctx: upstream refused to encode") { p.encode() }
            return
        }
        val expectedPadded = hex(exp["padded"])
        val expectedPreimage = hex(exp["signing_preimage"])
        val flags = expectedUnpadded[11].toInt() and 0xFF
        val compressed = flags and PacketFlags.IS_COMPRESSED != 0
        val ours = p.encodeUnpadded()
        if (compressed && !deflateByteExact(file, p.payload)) {
            // A JDK level-6 stream that level 5 does not reproduce: structure and round trip, not bytes.
            assertContentEquals(expectedUnpadded.copyOfRange(0, 12), ours.copyOfRange(0, 12), "$ctx: header")
            assertContentEquals(p.payload, MeshPacket.decode(ours).payload, "$ctx: our stream round-trips")
        } else {
            assertContentEquals(expectedUnpadded, ours, "$ctx: unpadded")
            assertContentEquals(expectedPadded, p.encode(), "$ctx: padded")
            assertContentEquals(expectedPreimage, PacketSigning.preimage(p), "$ctx: signing preimage")
        }
        for ((label, bytes) in listOf("padded" to expectedPadded, "unpadded" to expectedUnpadded)) {
            val d = MeshPacket.decode(bytes)
            assertContentEquals(hex(exp["decoded_payload"]), d.payload, "$ctx: payload from $label")
            assertEquals(exp.long("decoded_ttl").toInt(), d.ttl, ctx)
            assertEquals(optId(exp["decoded_recipient_id"]), d.recipientId, ctx)
            assertContentEquals(opt(exp["decoded_signature"]), d.signature, ctx)
            assertEquals(optRoute(exp["decoded_route"]), d.route, "$ctx: route")
            exp["decoded_is_rsr"]?.jsonPrimitive?.booleanOrNull?.let { assertEquals(it, d.isRsr, ctx) }
            assertEquals(compressed, d.wirePayload?.compressed, ctx)
            assertContentEquals(expectedUnpadded, d.encodeUnpadded(), "$ctx: re-encode from $label reproduces upstream bytes")
            assertContentEquals(expectedPadded, d.encode(), "$ctx: padded re-encode from $label")
            assertContentEquals(expectedPreimage, PacketSigning.preimage(d), "$ctx: preimage from received bytes")
        }
    }

    private fun checkAnnounceTlv(input: JsonObject, exp: JsonObject, ctx: String) {
        val encodedInput = input["encoded"]
        if (encodedInput != null) {
            if (exp["decodes"]?.jsonPrimitive?.booleanOrNull == false) {
                assertFailsWith<MeshWireException>(ctx) { Announce.decode(hex(encodedInput)) }
                return
            }
            val d = Announce.decode(hex(encodedInput))
            assertEquals(exp.str("nickname"), d.nickname, ctx)
            assertEquals(exp["capabilities_raw"]?.takeUnless { it is JsonNull }?.u64(), d.capabilities?.raw, ctx)
            val unknown = exp.getValue("unknown_tlvs").jsonArray.map {
                UnknownTlv(it.jsonObject.long("type").toInt(), hex(it.jsonObject["value"]))
            }
            assertEquals(unknown, d.unknownTlvs, ctx)
            assertContentEquals(hex(exp["reencoded"]), d.encode(), "$ctx: re-encode keeps unknown TLVs last")
            return
        }
        val neighbours = input["direct_neighbors"] as? JsonArray
        if (neighbours != null && neighbours.any { hex(it).size != MeshId.SIZE }) {
            // A hop that is not 8 bytes cannot be a MeshId; upstream drops the whole TLV for it.
            return
        }
        val noise = hex(input["noise_public_key"] ?: input["noise_key"])
        val signing = hex(input["signing_public_key"] ?: input["signing_key"])
        val announce = Announce(
            nickname = input.str("nickname"),
            noisePublicKey = noise,
            signingPublicKey = signing,
            directNeighbors = optRoute(input["direct_neighbors"]),
            capabilities = input["capabilities"]?.takeUnless { it is JsonNull }?.u64()?.let(::PeerCapabilities),
            bridgeGeohash = input["bridge_geohash"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
        )
        val expected = opt(exp["encoded"])
        if (expected == null) {
            assertFailsWith<MeshWireException>(ctx) { announce.encode() }
            return
        }
        assertContentEquals(expected, announce.encode(), ctx)
        val d = Announce.decode(expected)
        assertEquals(announce.nickname, d.nickname, ctx)
        assertContentEquals(noise, d.noisePublicKey, ctx)
        assertContentEquals(signing, d.signingPublicKey, ctx)
    }

    private fun checkAnnounceDecode(input: JsonObject, exp: JsonObject, ctx: String) {
        val bytes = hex(input["bytes"])
        if (exp["decodes"]?.jsonPrimitive?.booleanOrNull == false) {
            assertFailsWith<MeshWireException>(ctx) { Announce.decode(bytes) }
            return
        }
        val d = Announce.decode(bytes)
        assertEquals(exp.str("nickname"), d.nickname, ctx)
        assertContentEquals(hex(exp["noise_public_key"]), d.noisePublicKey, ctx)
        assertContentEquals(hex(exp["signing_public_key"]), d.signingPublicKey, ctx)
        assertEquals(exp["capabilities"]?.takeUnless { it is JsonNull }?.u64(), d.capabilities?.raw, ctx)
        assertEquals(optRoute(exp["direct_neighbors"]), d.directNeighbors, ctx)
        assertEquals(exp["bridge_geohash"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content, d.bridgeGeohash, ctx)
    }

    private fun checkPrivateMessage(input: JsonObject, exp: JsonObject, name: String, ctx: String) {
        val bytes = input["bytes"] ?: input["encoded"]
        if (bytes != null) {
            val decodes = exp.getValue("decodes").jsonPrimitive.boolean
            if (name.contains("unknown_tlv")) {
                // Deliberate, as Sonar: both stock decoders reject an unknown TLV; this one skips it,
                // so a Sonar that takes Giza for Sonar can still be read (D14).
                assertTrue(!decodes, ctx)
                assertEquals("m1", mobi.giza.compose.mesh.bitchat.BitchatPrivateMessage.decode(hex(bytes)).messageId, ctx)
                return
            }
            if (!decodes) {
                assertFailsWith<MeshWireException>(ctx) { mobi.giza.compose.mesh.bitchat.BitchatPrivateMessage.decode(hex(bytes)) }
                return
            }
            val d = mobi.giza.compose.mesh.bitchat.BitchatPrivateMessage.decode(hex(bytes))
            assertEquals(exp.str("message_id"), d.messageId, ctx)
            assertEquals(exp.str("content"), d.content, ctx)
            return
        }
        val message = mobi.giza.compose.mesh.bitchat.BitchatPrivateMessage(input.str("message_id"), input.str("content"))
        val expected = opt(exp["encoded"])
        if (expected == null) {
            assertFailsWith<MeshWireException>("$ctx: upstream refused") { message.encode() }
            return
        }
        assertContentEquals(expected, message.encode(), ctx)
        assertEquals(message, mobi.giza.compose.mesh.bitchat.BitchatPrivateMessage.decode(expected), ctx)
    }

    private fun checkNoisePayload(input: JsonObject, exp: JsonObject, name: String, ctx: String) {
        val type = input["type"]
        if (type != null) {
            assertContentEquals(hex(exp["encoded"]), NoisePayloadType.frame(type.jsonPrimitive.long.toInt(), hex(input["data"])), ctx)
            return
        }
        val decoded = NoisePayloadType.split(hex(input["bytes"] ?: input["encoded"]))
        val upstreamDecodes = exp.getValue("decodes").jsonPrimitive.boolean
        if (name.contains("type_0x07")) {
            // Deliberate: bitchat-android rejects 0x07, iOS sends it, so the union registry knows it.
            assertTrue(!upstreamDecodes && decoded?.first == NoisePayloadType.GROUP_KEY_UPDATE, ctx)
            return
        }
        assertEquals(upstreamDecodes, decoded != null, ctx)
        if (decoded == null) return
        val expectedType = (exp["type"] ?: exp.getValue("type_value")).jsonPrimitive.long.toInt()
        assertEquals(expectedType, decoded.first, ctx)
        opt(exp["data"])?.let { assertContentEquals(it, decoded.second, ctx) }
        opt(exp["reencoded"])?.let { assertContentEquals(it, NoisePayloadType.frame(decoded.first, decoded.second), ctx) }
    }

    private fun checkPeerState(input: JsonObject, exp: JsonObject, ctx: String) {
        val encodedInput = input["bytes"]
        if (encodedInput != null) {
            val decodes = exp["decodes"]?.jsonPrimitive?.booleanOrNull ?: true
            if (!decodes) {
                assertFailsWith<MeshWireException>(ctx) { AuthenticatedPeerState.decode(hex(encodedInput)) }
                return
            }
            val d = AuthenticatedPeerState.decode(hex(encodedInput))
            exp["capabilities"]?.takeUnless { it is JsonNull }?.u64()?.let { assertEquals(it, d.capabilities.raw, ctx) }
            exp["signing_public_key"]?.let { assertContentEquals(hex(it), d.signingPublicKey, ctx) }
            return
        }
        val key = hex(input["signing_public_key"])
        val caps = PeerCapabilities(input.getValue("capabilities").u64())
        val expected = opt(exp["encoded"])
        if (expected == null) {
            assertFailsWith<IllegalArgumentException>("$ctx: upstream refused to encode") { AuthenticatedPeerState(caps, key) }
            return
        }
        val state = AuthenticatedPeerState(caps, key)
        assertContentEquals(expected, state.encode(), ctx)
        val d = AuthenticatedPeerState.decode(expected)
        assertEquals(state.capabilities, d.capabilities, ctx)
    }

    private fun checkFragments(input: JsonObject, exp: JsonObject, ctx: String) {
        val data = input["data"]
        if (data != null) {
            val f = Fragment(
                MeshId(hex(input["fragment_id"])), input.long("index").toInt(), input.long("total").toInt(),
                input.long("original_type").toInt(), hex(data),
            )
            assertContentEquals(hex(exp["encoded"]), f.encodePayload(), ctx)
            assertEquals(f, Fragment.decodePayload(hex(exp["encoded"])), ctx)
            return
        }
        // iOS's planner output: fragments of the original frame, each a 0x20 packet inheriting its header.
        val original = packetFrom(input.obj("packet"))
        val full = hex(exp["full_data"])
        val padded = input["pad"]?.jsonPrimitive?.booleanOrNull ?: false
        assertContentEquals(full, if (padded) original.encode() else original.encodeUnpadded(), "$ctx: original frame")
        val chunk = exp.long("chunk_size").toInt()
        val frags = assertNotNull(Fragment.split(full, MeshId(hex(input["fragment_id"])), original.type, chunk))
        val expected = exp.getValue("fragments").jsonArray.map { it.jsonObject }
        assertEquals(exp.long("total_fragments").toInt(), frags.size, ctx)
        assertEquals(expected.size, frags.size, ctx)
        val reassembler = FragmentReassembler()
        var rebuilt: ByteArray? = null
        for ((f, e) in frags.zip(expected)) {
            assertContentEquals(hex(e["payload"]), f.encodePayload(), "$ctx: fragment ${f.index} payload")
            val fp = MeshPacket(
                version = e.long("version").toInt(),
                type = MessageType.FRAGMENT,
                ttl = e.long("ttl").toInt(),
                timestamp = e.long("timestamp"),
                senderId = original.senderId,
                recipientId = optId(e["recipient_id"]),
                route = optRoute(e["route"]),
                payload = f.encodePayload(),
            )
            assertContentEquals(hex(e["encoded_unpadded"]), fp.encodeUnpadded(), "$ctx: fragment ${f.index} frame")
            assertContentEquals(hex(e["encoded_padded"]), fp.encode(), "$ctx: fragment ${f.index} padded frame")
            val d = MeshPacket.decode(hex(e["encoded_padded"]))
            val df = assertNotNull(Fragment.decodePayload(d.payload))
            reassembler.add(d.senderId, df, 1_000)?.let { rebuilt = it }
        }
        assertContentEquals(full, rebuilt, "$ctx: reassembly returns the original frame")
        assertEquals(original, MeshPacket.decode(full), ctx)
    }

    /**
     * Is the reference encoder's stream one we must reproduce byte for byte? iOS's always is (Apple is
     * zlib level 5). bitchat-android's is the JDK at level 6, reproduced wherever levels 5 and 6 agree.
     */
    private fun deflateByteExact(file: String, payload: ByteArray): Boolean {
        if (file.contains("ios")) return true
        val level6 = Deflater(6, true)
        level6.setInput(payload)
        level6.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!level6.finished()) out.write(buf, 0, level6.deflate(buf))
        level6.end()
        return out.toByteArray().contentEquals(MeshCompression.compress(payload))
    }

    private fun packetFrom(input: JsonObject) = MeshPacket(
        version = input.long("version").toInt(),
        type = input.long("type").toInt(),
        ttl = input.long("ttl").toInt(),
        timestamp = input.long("timestamp"),
        senderId = MeshId.fit(hex(input["sender_id"])),
        recipientId = opt(input["recipient_id"])?.let(MeshId::fit),
        route = optRoute(input["route"]),
        payload = hex(input["payload"]),
        signature = opt(input["signature"])?.let { s -> ByteArray(64) { i -> if (i < s.size) s[i] else 0 } },
        isRsr = input["is_rsr"]?.jsonPrimitive?.booleanOrNull ?: false,
    )

    /** An unsigned 64-bit field, held in a Long's bits. */
    private fun JsonElement.u64(): Long =
        jsonPrimitive.content.let { if (it.startsWith("-")) it.toLong() else it.toULong().toLong() }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.obj(key: String) = getValue(key).jsonObject
    private fun JsonObject.long(key: String) = getValue(key).jsonPrimitive.long

    private fun opt(e: JsonElement?): ByteArray? = if (e == null || e is JsonNull) null else hex(e)
    private fun optId(e: JsonElement?): MeshId? = opt(e)?.let(MeshId::fit)
    private fun optRoute(e: JsonElement?): List<MeshId>? =
        (e as? JsonArray)?.map { MeshId.fit(hex(it)) }

    /** Hex, with the trimmed form `repeat:xx*N` expanded. */
    private fun hex(e: JsonElement?): ByteArray {
        val s = e?.jsonPrimitive?.content ?: fail("expected a hex string, got $e")
        if (s.startsWith("repeat:")) {
            val (b, n) = s.removePrefix("repeat:").split('*')
            return ByteArray(n.toInt()) { b.toInt(16).toByte() }
        }
        return s.hexToBytesOrNull() ?: fail("not hex: $s")
    }

    private companion object {
        /** Files over the mesh are listed under "Later" in docs/bluetooth-mesh.md. */
        val DEFERRED = setOf("file_packet_tlv")
    }
}
