package mobi.giza.compose.nostr.vectors.scenario

import kotlinx.serialization.json.JsonObject

/**
 * What the Giza adapter can carry out, checked against a whole vector before its first step, as
 * Scenario IR's preflight is: a vector that needs anything outside these lists is refused with
 * the reasons, never run part of the way and passed on what it reached.
 *
 * A reason is a fact about the app, not about the adapter's patience. Each says what Giza does
 * not do -- docs/tools/marmot-vectors/README.md lists them -- so moving a step from here into
 * [GizaScenarioSubject] is the work of teaching the app, not this table.
 */
internal object ScenarioCapabilities {
    private val unsupportedSteps = mapOf(
        "update_group_data" to "Giza has no operation that renames a group",
        "update_group_profile" to "Giza has no operation that renames a group",
        "set_account_devices_support" to "Giza's supported components are fixed per build; a client cannot be restarted without 0x800d",
        "require_account_devices" to "account-devices activation is not driven per scenario client",
        "expect_require_account_devices_error" to "account-devices activation is not driven per scenario client",
        "remove_own_account_devices" to "Giza runs one device per account in these scenarios",
        "exchange_reinit_offers" to "Giza has no operation that starts a ReInit",
        "prepare_reinit_commit" to "Giza has no operation that starts a ReInit",
        "complete_reinit" to "Giza has no operation that starts a ReInit",
        "advance_time" to "virtual time: marmot-kmp's convergence passes run on a monotonic real clock",
        "await_quiescence" to "virtual time: marmot-kmp's convergence passes run on a monotonic real clock",
        "restart_client" to "an in-memory database's engine has no relaunch seam (GizaDatabase keeps one engine)",
        "interrupt_relay" to "a real-socket relay outage has no meaning on the in-memory bus",
        "race_group_profiles" to "Giza has no operation that renames a group",
        "race_invite_profile" to "Giza has no operation that renames a group",
        "sync_relay_history" to "the in-memory bus keeps no per-relay history",
        "set_client_offline" to "the in-memory bus keeps no per-relay history",
        "reconnect_client" to "the in-memory bus keeps no per-relay history",
    )

    private val unsupportedOutcomes = mapOf(
        "scenario_input_ledger" to "Giza keeps no per-input disposition ledger",
        "no_pending_work_except_retained_join_commit" to "names an MDK-specific retained-commit wart",
        "clients_not_equivalent" to "no vector at this pin uses it",
    )

    private val supportedSteps = setOf(
        "create_group", "acknowledge_outbound", "deliver_all", "tick", "clear_events",
        "send_app_message", "observe", "observe_exact", "invite_members", "expect_invite_members_error",
        "remove_members", "leave", "self_update", "update_admin_policy", "expect_update_admin_policy_error",
        "observe_admin_policy", "withhold_message", "release_withheld", "omit_message", "duplicate_message",
        "reorder_messages", "set_partition", "clear_partition", "in_group", "assert",
        "probe_bidirectional_decryptability", "barrier", "configure_client_capabilities", "observe_group_ciphersuite",
    )

    /**
     * What this build runs, which a scenario client cannot change: `configure_client_capabilities`
     * is carried out only where it asks for exactly this (docs/post-quantum-ciphersuites.md, D3).
     */
    internal val BUILD_CIPHERSUITES = listOf(0x0001, 0x0020)
    private const val BUILD_REINIT = false
    private const val BUILD_WELCOME_WRAP_KEY = false
    private const val BUILD_ACCOUNT_IDENTITY_PROOF_V3 = true

    /** Why [step] asks for capabilities this build does not have, or null. */
    private fun configureRefusal(step: JsonObject): String? {
        val wrong = buildList {
            step.intOrNull("ciphersuite")?.let { if (it !in BUILD_CIPHERSUITES) add("ciphersuite=$it") }
            if (step.containsKey("supported_ciphersuites") && step.intsOrEmpty("supported_ciphersuites").sorted() != BUILD_CIPHERSUITES) {
                add("supported_ciphersuites=${step.intsOrEmpty("supported_ciphersuites")}")
            }
            step.boolOrNull("reinit_supported")?.let { if (it != BUILD_REINIT) add("reinit_supported=$it: Giza has no operation that starts or follows a ReInit") }
            step.boolOrNull("welcome_wrap_key_supported")?.let { if (it != BUILD_WELCOME_WRAP_KEY) add("welcome_wrap_key_supported=$it: ordinary rooms take no kind 442 Welcome yet") }
            step.boolOrNull("account_identity_proof_v3_supported")?.let { if (it != BUILD_ACCOUNT_IDENTITY_PROOF_V3) add("account_identity_proof_v3_supported=$it") }
        }
        return if (wrong.isEmpty()) null else "configure_client_capabilities: this build's capabilities are fixed, and the step asks for ${wrong.joinToString("; ")}"
    }

    private val supportedOutcomes = setOf(
        "pending_resolution", "expected_error", "admin_policy", "client_state", "application_payload_multiset",
        "group_profile", "clients_converged", "clients_exactly_equivalent", "no_pending_work",
        "account_devices_state", "group_ciphersuite", "clients_bidirectionally_decryptable", "client_epoch_changes", "convergence_decision",
    )

    /** Why [vector] cannot run, or an empty list when it can. */
    fun refusals(vector: ScenarioVector): List<String> {
        val reasons = linkedSetOf<String>()
        if (vector.topology != null) reasons += "declares a topology: Giza runs one device per account and one relay"
        fun step(step: JsonObject) {
            val type = step.string("type")
            when {
                type == "in_group" -> step(step.obj("action"))
                type == "assert" -> assertion(step.obj("assertion"))?.let { reasons += it }
                type == "configure_client_capabilities" -> configureRefusal(step)?.let { reasons += it }
                type in unsupportedSteps -> reasons += "$type: ${unsupportedSteps.getValue(type)}"
                type !in supportedSteps -> reasons += "$type: not in Scenario IR v2/v3 as this adapter knows it"
            }
        }
        vector.steps.forEach(::step)
        vector.expectedOutcomes.forEach { outcome ->
            val type = outcome.string("type")
            if (type == "convergence_decision") convergenceDecision(outcome)?.let { reasons += it }
            when {
                type in unsupportedOutcomes -> reasons += "outcome $type: ${unsupportedOutcomes.getValue(type)}"
                type !in supportedOutcomes -> reasons += "outcome $type: unknown to this adapter"
            }
        }
        return reasons.toList()
    }

    /**
     * marmot-kmp's resolution names the decisive rule (`BranchSelector.DecisiveRule`, whose wire
     * names are MDK's) and the canonical epoch. It exposes no branch id and no witness score.
     */
    private fun convergenceDecision(outcome: JsonObject): String? {
        val unexposed = listOf("selected_branch_id", "witness_quorum_met", "min_app_witness_score").filter { it in outcome }
        return when {
            unexposed.isNotEmpty() -> "outcome convergence_decision on $unexposed: marmot-kmp's ConvergenceResolution does not expose it"
            else -> null
        }
    }

    /** `exactly` over a payload count is all the vectors at this pin assert. */
    private fun assertion(assertion: JsonObject): String? {
        val mode = assertion.string("mode")
        val predicate = assertion.obj("predicate").string("type")
        return when {
            mode != "exactly" -> "assert $mode: only `exactly` is implemented"
            predicate != "payload_count" -> "assert predicate $predicate: not implemented"
            else -> null
        }
    }
}
