package mobi.giza.compose.nostr.vectors

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The embedded vectors are still the upstream files byte for byte. Every other test in this
 * package reads them, so this is the one that says whether those tests measured MDK's bytes
 * or somebody's edit of them.
 */
class MarmotVectorFixturesTest {
    @Test
    fun `each embedded fixture hashes to the upstream file it was generated from`() {
        MarmotVectorFixtures.ALL.forEach { fixture ->
            assertEquals(fixture.sha256, sha256(fixture.json.encodeToByteArray()).toHexKey(), fixture.source)
        }
    }

    @Test
    fun `the recorded tag hash covers the tags as embedded`() {
        val root = MarmotVectorFixtures.KEY_PACKAGE_TAGS.root()
        val compact = Json.encodeToString(JsonElement.serializer(), root.getValue("tags"))

        assertEquals(root.string("tags_sha256"), sha256(compact.encodeToByteArray()).toHexKey())
    }
}

internal fun MarmotVectorFixtures.Fixture.root(): JsonObject = Json.parseToJsonElement(json).jsonObject

internal fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

internal fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content

internal fun JsonObject.long(key: String): Long = getValue(key).jsonPrimitive.long

internal fun JsonObject.bool(key: String): Boolean = getValue(key).jsonPrimitive.content.toBooleanStrict()

internal fun JsonObject.strings(key: String): List<String> = getValue(key).jsonArray.map { it.jsonPrimitive.content }

internal fun JsonObject.ints(key: String): List<Int> = getValue(key).jsonArray.map { it.jsonPrimitive.long.toInt() }
