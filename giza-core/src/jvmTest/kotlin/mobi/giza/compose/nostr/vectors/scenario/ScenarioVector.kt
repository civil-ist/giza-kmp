package mobi.giza.compose.nostr.vectors.scenario

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * One of MDK's portable scenario vectors (`crates/cgka-conformance-simulator/vectors`, Scenario
 * IR v2 and v3): a linear list of steps, and what the run must show -- either an exact trace or a
 * list of semantic outcomes. Read loosely, as JSON, because the adapter refuses what it does not
 * know by name rather than by a schema it would have to keep in step.
 */
internal class ScenarioVector(val file: String, root: JsonObject) {
    val name: String = root.string("scenario_name")
    val scenario: JsonObject = root.obj("scenario")
    val specVersion: String = scenario.string("spec_version")
    val clients: List<String> = scenario.strings("clients")
    val steps: List<JsonObject> = scenario.getValue("steps").jsonArray.map { it.jsonObject }
    val topology: JsonObject? = scenario["topology"] as? JsonObject

    /**
     * Each client's account: the topology's device entries (`client` to `account`), and every
     * other client its own. Devices of one account share its credential and key.
     */
    val accountOf: Map<String, String> = run {
        val devices = (topology?.get("devices") as? JsonArray).orEmpty().map { it.jsonObject }
        val mapped = devices.associate { it.string("client") to it.string("account") }
        clients.associateWith { mapped[it] ?: it }
    }
    val expectedOutcomes: List<JsonObject> = (root["expected_outcomes"] as? JsonArray).orEmpty().map { it.jsonObject }
    val expectedTrace: JsonObject? = root["expected_trace"] as? JsonObject

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(file: String, text: String) = ScenarioVector(file, json.parseToJsonElement(text).jsonObject)

        /** Every vector [generate.py][docs/tools/marmot-vectors] vendored, by file name. */
        fun all(): List<ScenarioVector> {
            val sums = resource("SHA256SUMS").lines().filter { it.isNotBlank() && !it.startsWith("#") }
            return sums.map { line ->
                val (digest, file) = line.split("  ", limit = 2)
                val bytes = resource(file).encodeToByteArray()
                check(sha256Hex(bytes) == digest) { "$file no longer hashes to its SHA256SUMS entry: regenerate it, never edit it" }
                parse(file, bytes.decodeToString())
            }
        }

        private fun resource(name: String): String =
            ScenarioVector::class.java.getResource("/marmot-vectors/scenarios/$name")?.readText()
                ?: error("$name is not on the jvmTest classpath")

        private fun sha256Hex(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

// What a run produced, in the shape vector.rs compares against: the same names, so a failure
// reads the same on both sides.

internal data class PendingResolution(val stepIndex: Int, val client: String, val pending: String, val resolution: String)

internal data class StepError(val stepIndex: Int, val client: String, val operation: String, val error: String)

internal data class PendingWork(
    /** Commits prepared and not yet acknowledged by a relay. */
    val unacknowledgedPublications: Int,
    /** Inbound events delivered to the client and not yet ticked. */
    val undeliveredInbox: Int,
    /** Group events the engine is holding for later -- a future epoch, an open convergence pass. */
    val deferredInbound: Int,
) {
    val isEmpty get() = unacknowledgedPublications == 0 && undeliveredInbox == 0 && deferredInbound == 0
}

/**
 * What `observe_exact` records beside the ordinary observation: enough of the adopted group to
 * tell two clients' states apart byte for byte -- the GroupContext, the conformance exporter
 * commitment `foundation/conformance.md` defines, and every leaf with its capabilities.
 */
internal data class CanonicalState(
    val groupContextSha256: String,
    val exporterCommitment: String,
    val leaves: List<String>,
    val requiredComponents: List<Int>,
    val accountDevicesRequired: Boolean,
    val accountDevicesViolations: List<String>,
)

internal data class Observation(
    val client: String,
    val epoch: Long,
    val memberCount: Int,
    val groupName: String,
    val groupDescription: String,
    val receivedPayloads: List<String>,
    val addedMembers: List<String>,
    val removedMembers: List<String>,
    val epochChanges: List<Pair<Long, Long>>,
    val canonical: CanonicalState? = null,
    val pendingWork: PendingWork? = null,
    /** The client's settled convergence decision for the observed group: its last contested pass. */
    val convergence: ConvergenceObservation? = null,
)

internal data class ConvergenceObservation(val decisiveRule: String?, val selectedTipEpoch: Long)

internal data class AdminPolicyObservation(val client: String, val admins: List<String>)

internal data class CiphersuiteObservation(
    val client: String,
    val ciphersuite: Int,
    val isPostQuantum: Boolean,
    val requiredAppComponents: List<Int>,
    val leafAdvertisedAppComponents: List<Int>,
)

internal data class DecryptabilityProbe(val clients: List<String>, val failedEdges: List<String>)

internal class ScenarioTrace(val name: String) {
    val pendingResolutions = mutableListOf<PendingResolution>()
    val errors = mutableListOf<StepError>()
    val observations = mutableListOf<Observation>()
    val adminPolicies = mutableListOf<AdminPolicyObservation>()
    val ciphersuites = mutableListOf<CiphersuiteObservation>()
    val probes = mutableListOf<DecryptabilityProbe>()
}

/** One expectation a run did not meet, worded as vector.rs words it. */
internal data class ExpectationFailure(val kind: String, val message: String)

/**
 * vector.rs's `TraceExpectation::compare`, for the outcomes the adapter can observe. An outcome
 * type it cannot is refused before the run, by [ScenarioCapabilities], so reaching the `else`
 * here is a bug in that list.
 */
internal object ScenarioExpectations {
    fun check(vector: ScenarioVector, trace: ScenarioTrace): List<ExpectationFailure> {
        val failures = mutableListOf<ExpectationFailure>()
        vector.expectedTrace?.let { compareTrace(it, trace, failures) }
        vector.expectedOutcomes.forEach { compare(it, trace, failures) }
        return failures
    }

    private fun latest(trace: ScenarioTrace, client: String): Observation? =
        trace.observations.lastOrNull { it.client == client && it.canonical == null }
            ?: trace.observations.lastOrNull { it.client == client }

    private fun latestCanonical(trace: ScenarioTrace, client: String): Observation? =
        trace.observations.lastOrNull { it.client == client && it.canonical != null }

    private fun compare(outcome: JsonObject, trace: ScenarioTrace, failures: MutableList<ExpectationFailure>) {
        fun fail(kind: String, message: String) { failures += ExpectationFailure(kind, message) }
        when (val type = outcome.string("type")) {
            "pending_resolution" -> {
                val expected = PendingResolution(outcome.int("step_index"), outcome.string("client"), outcome.string("pending"), outcome.string("resolution"))
                if (expected !in trace.pendingResolutions) fail("missing_pending_resolution", "missing $expected; saw ${trace.pendingResolutions}")
            }
            "expected_error" -> {
                val expected = StepError(outcome.int("step_index"), outcome.string("client"), outcome.string("operation"), outcome.string("error"))
                if (expected !in trace.errors) fail("missing_expected_error", "missing $expected; saw ${trace.errors}")
            }
            "admin_policy" -> {
                val client = outcome.string("client")
                val seen = trace.adminPolicies.lastOrNull { it.client == client }
                when {
                    seen == null -> fail("missing_admin_policy_observation", "no admin policy observed for $client")
                    seen.admins.sorted() != outcome.strings("admins").sorted() ->
                        fail("admin_policy_mismatch", "$client admins were ${seen.admins}, expected ${outcome.strings("admins")}")
                }
            }
            "client_state" -> {
                val client = outcome.string("client")
                val seen = latest(trace, client) ?: return fail("missing_client_observation", "no observation of $client")
                val payloads = outcome.stringsOrNull("received_payloads")
                val added = outcome.stringsOrNull("added_members")
                val removed = outcome.stringsOrNull("removed_members")
                val matches = seen.epoch == outcome.long("epoch") &&
                    seen.memberCount == outcome.int("member_count") &&
                    (payloads == null || payloads == seen.receivedPayloads) &&
                    (added == null || added == seen.addedMembers) &&
                    (removed == null || removed == seen.removedMembers)
                if (!matches) {
                    fail(
                        "client_state_mismatch",
                        "$client was epoch ${seen.epoch}, members ${seen.memberCount}, payloads ${seen.receivedPayloads}, " +
                            "added ${seen.addedMembers}, removed ${seen.removedMembers}; expected epoch ${outcome.long("epoch")}, " +
                            "members ${outcome.int("member_count")}, payloads $payloads, added $added, removed $removed",
                    )
                }
            }
            "application_payload_multiset" -> {
                val client = outcome.string("client")
                val seen = latest(trace, client) ?: return fail("missing_client_observation", "no observation of $client")
                if (seen.receivedPayloads.sorted() != outcome.strings("payloads").sorted()) {
                    fail("application_payload_multiset_mismatch", "$client received ${seen.receivedPayloads}, expected ${outcome.strings("payloads")}")
                }
            }
            "group_profile" -> {
                val client = outcome.string("client")
                val seen = latest(trace, client) ?: return fail("missing_client_observation", "no observation of $client")
                if (seen.groupName != outcome.string("name") || seen.groupDescription != outcome.string("description")) {
                    fail(
                        "group_profile_mismatch",
                        "$client projected (${seen.groupName}, ${seen.groupDescription}), expected (${outcome.string("name")}, ${outcome.string("description")})",
                    )
                }
            }
            "clients_converged" -> {
                val clients = outcome.strings("clients")
                val seen = clients.map { latest(trace, it) ?: return fail("missing_client_observation", "no observation of $it") }
                val first = seen.first()
                val converged = seen.all {
                    it.epoch == first.epoch && it.memberCount == first.memberCount &&
                        it.groupName == first.groupName && it.groupDescription == first.groupDescription
                }
                val epochOk = outcome.longOrNull("epoch")?.let { it == first.epoch } ?: true
                val membersOk = outcome.intOrNull("member_count")?.let { it == first.memberCount } ?: true
                if (!(converged && epochOk && membersOk)) {
                    fail("clients_not_converged", "$clients were ${seen.map { "${it.client}@${it.epoch}/${it.memberCount}/${it.groupName}" }}, expected epoch ${outcome["epoch"]}, members ${outcome["member_count"]}")
                }
            }
            "clients_exactly_equivalent" -> {
                val clients = outcome.strings("clients")
                val states = clients.map { client ->
                    latestCanonical(trace, client)?.canonical ?: return fail("missing_canonical_state", "no exact observation of $client")
                }
                if (states.any { it != states.first() }) {
                    fail("clients_not_exactly_equivalent", "$clients have different canonical states: ${clients.zip(states).joinToString { (c, s) -> "$c=${s.groupContextSha256.take(12)}/${s.exporterCommitment.take(12)}" }}")
                }
            }
            "no_pending_work" -> outcome.strings("clients").forEach { client ->
                val work = trace.observations.lastOrNull { it.client == client && it.pendingWork != null }?.pendingWork
                when {
                    work == null -> fail("missing_pending_work_observation", "no exact observation of $client")
                    !work.isEmpty -> fail("pending_work_remaining", "$client still has $work")
                }
            }
            // MDK's joiner keeps the commit it joined at as pending work (SCENARIOS.md); Giza
            // files nothing for it. At most that one held commit is allowed, and nothing else.
            "no_pending_work_except_retained_join_commit" -> {
                val client = outcome.string("client")
                val work = trace.observations.lastOrNull { it.client == client && it.pendingWork != null }?.pendingWork
                when {
                    work == null -> fail("missing_pending_work_observation", "no exact observation of $client")
                    work.unacknowledgedPublications != 0 || work.undeliveredInbox != 0 || work.deferredInbound > 1 ->
                        fail("pending_work_remaining", "$client still has $work")
                }
            }
            "account_devices_state" -> {
                val client = outcome.string("client")
                val state = latestCanonical(trace, client)?.canonical ?: return fail("missing_canonical_state", "no exact observation of $client")
                if (state.accountDevicesRequired != outcome.bool("required") || state.accountDevicesViolations.isNotEmpty()) {
                    fail("account_devices_state_mismatch", "$client required=${state.accountDevicesRequired}, violations ${state.accountDevicesViolations}; expected required=${outcome.bool("required")}")
                }
            }
            "group_ciphersuite" -> {
                val client = outcome.string("client")
                val seen = trace.ciphersuites.lastOrNull { it.client == client }
                    ?: return fail("missing_group_ciphersuite_observation", "no ciphersuite observation of $client")
                val pq = outcome.boolOrNull("is_post_quantum")
                if (seen.ciphersuite != outcome.int("ciphersuite") ||
                    (pq != null && pq != seen.isPostQuantum) ||
                    !seen.requiredAppComponents.containsAll(outcome.intsOrEmpty("required_app_components")) ||
                    !seen.leafAdvertisedAppComponents.containsAll(outcome.intsOrEmpty("leaf_advertised_app_components"))
                ) {
                    fail("group_ciphersuite_mismatch", "$client saw $seen, expected $outcome")
                }
            }
            "clients_bidirectionally_decryptable" -> {
                val clients = outcome.strings("clients")
                val probe = trace.probes.lastOrNull { it.clients.sorted() == clients.sorted() }
                    ?: return fail("missing_bidirectional_decryptability_probe", "no probe was run for $clients")
                if (probe.failedEdges.isNotEmpty()) fail("bidirectional_decryptability_failed", "failed edges ${probe.failedEdges}")
            }
            "client_epoch_changes" -> {
                val client = outcome.string("client")
                val seen = trace.observations.lastOrNull { it.client == client } ?: return fail("missing_client_observation", "no observation of $client")
                val expected = outcome.getValue("changes").jsonArray.map { it.jsonObject.long("from") to it.jsonObject.long("to") }
                if (seen.epochChanges != expected) fail("client_epoch_changes_mismatch", "$client epoch changes were ${seen.epochChanges}, expected $expected")
            }
            "convergence_decision" -> {
                // vector.rs compares the settled decision -- the last contested pass -- of the
                // named client, or of any observed client when none is named.
                val client = outcome.stringOrNull("client")
                val rule = outcome.stringOrNull("decisive_rule")
                val epoch = outcome.longOrNull("selected_tip_epoch")
                val settled = trace.observations.map { it.client }.distinct()
                    .filter { client == null || it == client }
                    .mapNotNull { c -> trace.observations.lastOrNull { it.client == c && it.convergence != null }?.convergence?.let { c to it } }
                val matches = settled.any { (_, d) -> (rule == null || rule == d.decisiveRule) && (epoch == null || epoch == d.selectedTipEpoch) }
                if (!matches) {
                    fail("convergence_decision_mismatch", "${client ?: "no client"} settled ${settled.map { (c, d) -> "$c: rule ${d.decisiveRule} at epoch ${d.selectedTipEpoch}" }}; expected rule $rule at epoch $epoch")
                }
            }
            else -> error("outcome type $type passed the capability check but has no comparison")
        }
    }

    /**
     * An exact `expected_trace`: vector.rs compares it whole. The adapter compares what it
     * records -- pending resolutions and each observation's public fields -- and the trace's
     * event counts follow from the payload and member lists it already compares.
     */
    private fun compareTrace(expected: JsonObject, trace: ScenarioTrace, failures: MutableList<ExpectationFailure>) {
        val resolutions = (expected["pending_resolutions"] as? JsonArray).orEmpty().map {
            val o = it.jsonObject
            PendingResolution(o.int("step_index"), o.string("client"), o.string("pending"), o.string("resolution"))
        }
        if (resolutions != trace.pendingResolutions) {
            failures += ExpectationFailure("trace_mismatch", "pending resolutions were ${trace.pendingResolutions}, expected $resolutions")
        }
        val observations = (expected["observations"] as? JsonArray).orEmpty().map { it.jsonObject }
        val seen = trace.observations.filter { it.canonical == null }
        if (observations.size != seen.size) {
            failures += ExpectationFailure("trace_mismatch", "${seen.size} observations, expected ${observations.size}")
            return
        }
        observations.zip(seen).forEach { (o, s) ->
            val expectedView = listOf(
                o.string("client"), o.long("epoch"), o.int("member_count"), o.string("group_name"),
                o.strings("received_payloads"), o.stringsOrNull("added_members").orEmpty(), o.stringsOrNull("removed_members").orEmpty(),
            )
            val actualView = listOf(s.client, s.epoch, s.memberCount, s.groupName, s.receivedPayloads, s.addedMembers, s.removedMembers)
            if (expectedView != actualView) failures += ExpectationFailure("trace_mismatch", "observation was $actualView, expected $expectedView")
        }
    }
}

internal fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject
internal fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
internal fun JsonObject.stringOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.long(key: String): Long = getValue(key).jsonPrimitive.longOrNull ?: error("$key is not a number")
internal fun JsonObject.longOrNull(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
internal fun JsonObject.int(key: String): Int = getValue(key).jsonPrimitive.intOrNull ?: error("$key is not a number")
internal fun JsonObject.intOrNull(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.bool(key: String): Boolean = getValue(key).jsonPrimitive.booleanOrNull ?: error("$key is not a boolean")
internal fun JsonObject.boolOrNull(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.strings(key: String): List<String> = stringsOrNull(key) ?: error("$key is missing")
internal fun JsonObject.stringsOrNull(key: String): List<String>? = (this[key] as? JsonArray)?.map { it.jsonPrimitive.content }
internal fun JsonObject.intsOrEmpty(key: String): List<Int> = (this[key] as? JsonArray)?.map { it.jsonPrimitive.intOrNull!! }.orEmpty()
