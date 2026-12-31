package mobi.giza.compose.nostr.vectors.scenario

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * MDK's `pq-native-founding-and-messaging` with the two capabilities this build lacks turned off:
 * no ReInit (`0x8010`) and no kind 442 wrap key (`0x8014`), and the leaf expectation narrowed to
 * the `0x8011` that is left. The vendored vector stays refused, and pinned so, until those ship
 * (docs/post-quantum-ciphersuites.md, Phase 4); this runs the rest of it now: three clients found
 * a `0x0020` group that requires `{0x8011}`, message, self-update and stay exactly equivalent.
 */
class PqNativeScenarioJvmTest {

    private val file = "pq-native-founding-and-messaging.v1.json"

    private fun narrowed(): ScenarioVector {
        val text = javaClass.getResource("/marmot-vectors/scenarios/$file")!!.readText()
        val root = Json.parseToJsonElement(text).jsonObject
        val scenario = root.getValue("scenario").jsonObject
        val steps = (scenario.getValue("steps") as JsonArray).map { element ->
            val step = element.jsonObject
            if (step["type"] == JsonPrimitive("configure_client_capabilities")) {
                JsonObject(step + mapOf("reinit_supported" to JsonPrimitive(false), "welcome_wrap_key_supported" to JsonPrimitive(false)))
            } else {
                step
            }
        }
        val outcomes = (root.getValue("expected_outcomes") as JsonArray).map { element ->
            val outcome = element.jsonObject
            if (outcome["type"] == JsonPrimitive("group_ciphersuite")) {
                JsonObject(outcome + ("leaf_advertised_app_components" to JsonArray(listOf(JsonPrimitive(0x8011)))))
            } else {
                outcome
            }
        }
        val edited = JsonObject(root + mapOf(
            "scenario" to JsonObject(scenario + ("steps" to JsonArray(steps))),
            "expected_outcomes" to JsonArray(outcomes),
        ))
        return ScenarioVector(file, edited)
    }

    @Test
    fun `the vendored vector is refused only for ReInit and the wrap key`() {
        val reasons = ScenarioCapabilities.refusals(ScenarioVector.all().single { it.file == file })
        assertTrue(reasons.isNotEmpty())
        assertTrue(reasons.all { "reinit_supported=true" in it && "welcome_wrap_key_supported=true" in it }, "$reasons")
    }

    @Test
    fun `three clients found a 0x0020 group requiring 0x8011 and stay equivalent`() = runBlocking {
        val vector = narrowed()
        assertEquals(emptyList(), ScenarioCapabilities.refusals(vector))
        val runner = GizaScenarioRunner(vector)
        val trace = runner.run()
        assertEquals(null, runner.failure)
        assertEquals(emptyList(), ScenarioExpectations.check(vector, trace).map { "${it.kind}: ${it.message}" })
        assertTrue(trace.ciphersuites.isNotEmpty() && trace.ciphersuites.all { it.ciphersuite == 0x0020 && it.isPostQuantum })
    }
}
