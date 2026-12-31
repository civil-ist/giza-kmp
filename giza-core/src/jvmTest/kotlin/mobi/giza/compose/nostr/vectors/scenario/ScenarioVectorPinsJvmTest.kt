package mobi.giza.compose.nostr.vectors.scenario

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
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

    /**
     * The clients' keys are MDK's (`deterministic_nostr_keys(pad32(label))`), so a tie between
     * same-depth branches falls as it did when the vectors were recorded: bob's key sorts below
     * alice's, which is why bob's rename is `fork-recovery-incident`'s `winner-branch`. The
     * values were computed independently of this code, from the derivation in client.rs.
     */
    @Test
    fun `scenario clients carry MDK's harness identities`() {
        assertEquals("f5281447640d6e1de23eb59753086b94b29648c7d883e0479418c1aba4b3a008", GizaScenarioClient.mdkIdentity("alice").pubKey.toHexKey())
        assertEquals("793dc81a03aead8b1f82608c9b9ea4a3de318fb0f4409d2e8e45ee09e570f9d3", GizaScenarioClient.mdkIdentity("bob").pubKey.toHexKey())
    }

    @Test
    fun `a name or description the group was not given fails the run`() {
        for ((field, wrong) in listOf("name" to "before", "description" to "")) {
            val vector = tampered("group-profile-update.v1.json") { outcome ->
                if (outcome["type"] == JsonPrimitive("group_profile")) JsonObject(outcome + (field to JsonPrimitive(wrong))) else outcome
            }
            assertEquals(2, failuresOf(vector).count { it.kind == "group_profile_mismatch" }, "a wrong $field went unnoticed")
        }
    }

    @Test
    fun `a decisive rule the pass did not apply fails the run`() {
        val vector = tampered("membership-fork-recovery-incident.v1.json") { outcome ->
            if (outcome["type"] == JsonPrimitive("convergence_decision")) JsonObject(outcome + ("selected_tip_epoch" to JsonPrimitive(9))) else outcome
        }
        assertTrue(failuresOf(vector).any { it.kind == "convergence_decision_mismatch" })
    }
}
