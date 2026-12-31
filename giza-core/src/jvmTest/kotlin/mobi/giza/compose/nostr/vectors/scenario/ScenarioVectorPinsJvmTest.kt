package mobi.giza.compose.nostr.vectors.scenario

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The adapter's own checks: every vendored vector is pinned, and a pass is not vacuous -- the
 * same run against a vector whose expectations were altered fails.
 */
class ScenarioVectorPinsJvmTest {

    @Test
    fun `every vendored vector has a pin and every pin a vector`() {
        assertEquals(ScenarioVector.all().map { it.file }.sorted(), MarmotScenarioVectorJvmTest.EXPECTED.keys.sorted())
    }

    private fun tampered(file: String, edit: (JsonObject) -> JsonObject): ScenarioVector {
        val original = ScenarioVector.all().single { it.file == file }
        val text = javaClass.getResource("/marmot-vectors/scenarios/$file")!!.readText()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
        val outcomes = (root["expected_outcomes"] as JsonArray).map { edit(it.jsonObject) }
        return ScenarioVector(original.file, JsonObject(root + ("expected_outcomes" to JsonArray(outcomes))))
    }

    private fun failuresOf(vector: ScenarioVector) = runBlocking {
        val runner = GizaScenarioRunner(vector)
        val trace = runner.run()
        assertEquals(null, runner.failure)
        ScenarioExpectations.check(vector, trace)
    }

    @Test
    fun `a payload Giza did not receive fails the run`() {
        val vector = tampered("conversation.v1.json") { outcome ->
            if (outcome["type"] == JsonPrimitive("client_state") && outcome["client"] == JsonPrimitive("bob")) {
                JsonObject(outcome + ("received_payloads" to JsonArray(listOf(JsonPrimitive("conversation:r1:mallory")))))
            } else {
                outcome
            }
        }
        assertTrue(failuresOf(vector).any { it.kind == "client_state_mismatch" })
    }

    @Test
    fun `an epoch the group did not reach fails the run`() {
        val vector = tampered("invite-member.v1.json") { outcome ->
            if (outcome["type"] == JsonPrimitive("client_state")) JsonObject(outcome + ("epoch" to JsonPrimitive(3))) else outcome
        }
        assertEquals(3, failuresOf(vector).count { it.kind == "client_state_mismatch" })
    }

    @Test
    fun `a decisive rule the pass did not apply fails the run`() {
        val vector = tampered("membership-fork-recovery-incident.v1.json") { outcome ->
            if (outcome["type"] == JsonPrimitive("convergence_decision")) JsonObject(outcome + ("selected_tip_epoch" to JsonPrimitive(9))) else outcome
        }
        assertTrue(failuresOf(vector).any { it.kind == "convergence_decision_mismatch" })
    }

    @Test
    fun `a witness quorum the selected branch did not meet fails the run`() {
        val vector = tampered("convergence-committer-selected.v1.json") { outcome ->
            if (outcome["type"] == JsonPrimitive("convergence_decision")) JsonObject(outcome + ("witness_quorum_met" to JsonPrimitive(true))) else outcome
        }
        assertTrue(failuresOf(vector).any { it.kind == "convergence_decision_mismatch" })
    }

    @Test
    fun `an app-witness score above the selected branch's fails the run`() {
        val vector = tampered("convergence-witness-selected.v1.json") { outcome ->
            if (outcome["type"] == JsonPrimitive("convergence_decision")) JsonObject(outcome + ("min_app_witness_score" to JsonPrimitive(3))) else outcome
        }
        assertTrue(failuresOf(vector).any { it.kind == "convergence_decision_mismatch" })
    }
}
