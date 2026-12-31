package mobi.giza.compose.nostr.vectors.scenario

import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.isLocalAdmin
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.serialization.json.JsonObject
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.managers.MarmotGroupFactory
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays

/**
 * Runs one vector against Giza: a [GizaScenarioClient] per scenario client, a
 * [ScenarioRelayBus] between them, and the steps in order. What happens is recorded in a
 * [ScenarioTrace] for [ScenarioExpectations] to compare.
 *
 * Where Scenario IR asks for something the app does in more than one way, the mapping is
 * written at the step, with the reason: these choices are the adapter's whole claim.
 */
internal class GizaScenarioRunner(private val vector: ScenarioVector) {
    private val bus = ScenarioRelayBus { clients.keys }
    private val clients = linkedMapOf<String, GizaScenarioClient>()
    private val byKey = mutableMapOf<HexKey, String>()
    val trace = ScenarioTrace(vector.name)

    /** Scenario group label to the room id every member keys it on. One group unless `in_group` names others. */
    private val rooms = mutableMapOf<String, String>()
    private var group = DEFAULT_GROUP

    /** The step that failed, and why, when the run stopped early. */
    var failure: String? = null
        private set

    private fun client(label: String) = clients[label] ?: throw ScenarioStepFailure("no client $label")

    private fun roomOrNull() = rooms[group]
    private fun room() = rooms[group] ?: throw ScenarioStepFailure("group $group has not been created")

    suspend fun run(): ScenarioTrace {
        try {
            vector.clients.forEach { label ->
                clients[label] = GizaScenarioClient(label, bus) { key -> byKey[key] ?: key.take(8) }
            }
            clients.values.forEach { byKey[it.hex] = it.label }
            clients.values.forEach { it.start(clients.values.toList()) }
            vector.steps.forEachIndexed { index, step ->
                group = DEFAULT_GROUP
                try {
                    execute(index, step)
                } catch (e: ScenarioStepFailure) {
                    failure = "step $index (${describe(step)}): ${e.message}${refusalNote()}"
                    return trace
                } catch (e: Throwable) {
                    failure = "step $index (${describe(step)}): ${e::class.simpleName}: ${e.message}${refusalNote()}"
                    return trace
                }
            }
            return trace
        } finally {
            clients.values.forEach { runCatching { it.close() } }
        }
    }

    private fun refusalNote(): String {
        val refused = clients.values.flatMap { c -> c.refusals.map { "${c.label} refused $it" } }
        return if (refused.isEmpty()) "" else "; inbound refusals: $refused"
    }

    private fun describe(step: JsonObject): String =
        step.string("type") + (step["action"] as? JsonObject)?.let { "/" + it.string("type") }.orEmpty()

    private suspend fun execute(index: Int, step: JsonObject) {
        when (val type = step.string("type")) {
            "in_group" -> {
                group = step.string("group")
                execute(index, step.obj("action"))
            }
            "barrier" -> Unit
            "create_group" -> createGroup(step)
            "acknowledge_outbound" -> acknowledge(index, step)
            "deliver_all" -> bus.deliverAll()
            "tick" -> step.strings("clients").forEach { tick(it) }
            "clear_events" -> step.strings("clients").forEach { label ->
                val c = client(label)
                c.window.capture(); c.window.clear()
            }
            "send_app_message" -> {
                val sender = client(step.string("sender"))
                sender.publishingUntagged {
                    sender.chat.sendChatMessage(step.string("payload"), sender.requireRoom(room()))
                }
            }
            "invite_members" -> invite(step.string("inviter"), step.strings("invitees"), step.string("pending"))
            "expect_invite_members_error" -> expectError(index, step.string("inviter"), "invite_members", step.string("error")) {
                invite(step.string("inviter"), step.strings("invitees"), null)
            }
            "remove_members" -> removeMembers(step.string("remover"), step.strings("members"), step.string("pending"))
            "leave" -> {
                // A current-profile room is left by a SelfRemove proposal the admins commit,
                // which needs no acknowledgement of its own (MarmotOutboundDao.leave).
                val leaver = client(step.string("client"))
                leaver.publishingUntagged { leaver.chat.leaveChatRoom(leaver.requireRoom(room())) {} }
            }
            "update_admin_policy" -> updateAdmins(step.string("client"), step.strings("admins"), step.string("pending"))
            "expect_update_admin_policy_error" -> expectError(index, step.string("client"), "update_admin_policy", step.string("error")) {
                updateAdmins(step.string("client"), step.strings("admins"), null)
            }
            "observe_admin_policy" -> step.strings("clients").forEach { label ->
                val c = client(label)
                trace.adminPolicies += AdminPolicyObservation(label, c.adminPolicy(roomOrNull()?.let { c.liveGroup(it) }))
            }
            "observe" -> step.strings("clients").forEach { trace.observations += client(it).observe(roomOrNull(), exact = false) }
            "observe_exact" -> step.strings("clients").forEach { trace.observations += client(it).observe(roomOrNull(), exact = true) }
            "withhold_message" -> bus.withhold(step.obj("selector"), step.string("label"))
            "release_withheld" -> bus.release(step.string("label"))
            "omit_message" -> bus.omit(step.obj("selector"))
            "duplicate_message" -> bus.duplicate(step.obj("selector"))
            "reorder_messages" -> bus.reorder(step.getValue("order").let { it as kotlinx.serialization.json.JsonArray }.map { it as JsonObject })
            "set_partition" -> bus.setPartition(step.strings("allow").toSet())
            "clear_partition" -> bus.setPartition(null)
            "assert" -> assertion(step.obj("assertion"))
            "probe_bidirectional_decryptability" -> probe(index, step.strings("clients"))
            // The capability table let it through only when every field matches this build
            // (ScenarioCapabilities.configureRefusal), so what is left is the founding suite.
            "configure_client_capabilities" -> step.intOrNull("ciphersuite")?.let { id ->
                client(step.string("client")).foundingSuite = MlsCiphersuite.fromId(id) ?: throw ScenarioStepFailure("unknown ciphersuite $id")
            }
            "observe_group_ciphersuite" -> step.strings("clients").forEach { label ->
                val group = client(label).liveGroup(room()) ?: throw ScenarioStepFailure("$label holds no group to observe")
                trace.ciphersuites += ciphersuiteOf(label, group)
            }
            "self_update" -> {
                val c = client(step.string("client"))
                val roomId = room()
                c.publishing(step.stringOrNull("pending"), roomId) {
                    val staged = c.db.marmotOutboundDao().refreshOwnLeafCapabilities(c.requireRoom(roomId), Relays.DefaultDMRelayList.map { it.url }, force = true)
                    if (!staged) throw ScenarioStepFailure("${c.label} could not stage a self-update")
                }
            }
            else -> throw ScenarioStepFailure("$type passed the capability check but has no execution")
        }
    }

    // --- Steps ---------------------------------------------------------------------------

    /**
     * MDK's `create_group`: the creator founds a current-profile group and adds the invitees in
     * the same step. Giza mints it as `MarmotGroupFactory` mints every room and files it as the
     * app files a group another client made -- an ordinary room, governed by its admins' commits,
     * with no threshold key behind it -- then adds the invitees in one founding Add.
     *
     * Admins are the listed ones or, when the vector lists none, the creator and every invitee
     * that later takes an admin-gated step: scenario.rs's `scenario_initial_admins`.
     */
    private suspend fun createGroup(step: JsonObject) {
        val creator = client(step.string("creator"))
        val invitees = step.strings("invitees").map(::client)
        val admins = (step.stringsOrNull("initial_admins") ?: inferredAdmins(step)).map { client(it).hex }
        val roomId = KeyPair().pubKey.toHexKey()
        rooms[group] = roomId

        val suite = creator.foundingSuite
        val created = MarmotGroupFactory.create(
            creator = creator.keyPair,
            roomId = roomId,
            name = step.string("name"),
            description = null,
            adminPublicKeys = admins,
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
            pqKeyPair = creator.db.marmotEngine.pqProofs::keyPairFor,
            ciphersuite = suite,
        )
        checkNotNull(
            creator.chat.getOrCreateChatRoom(
                chatRoomId = roomId, activeUserPublicKey = creator.hex, relayHint = null, defaultSubject = step.string("name"),
                description = null, mlsGroupState = created.group.saveState().encodeTls().toHexKey(),
            )
        )
        creator.chat.recordMarmotRouting(chatRoomId = roomId, routingId = created.routingId)
        creator.chat.reconcileAdmins(roomId)
        clients.values.forEach { it.window.track(roomId); it.window.capture() }

        val packages = invitees.map { it.hex to creator.fetchKeyPackage(it, suite) }
        creator.publishing(step.string("pending"), roomId) {
            if (packages.isNotEmpty()) {
                val notAdded = creator.chat.addMembers(creator.requireRoom(roomId), packages)
                if (notAdded.isNotEmpty()) throw ScenarioStepFailure("the founding Add left out ${notAdded.map { byKey[it] }}")
            }
        }
        creator.window.rebase(roomId)
    }

    /** What `observe_group_ciphersuite` reports: the suite, its required components, and the components every leaf advertises. */
    private fun ciphersuiteOf(label: String, group: MlsGroup): CiphersuiteObservation {
        val suite = group.cipherSuite
        val required = ComponentsList.supportedOrRequired(AppDataDictionary.fromExtensionsOrEmpty(group.extensions)).sorted()
        val advertised = group.members().map { AccountDevicesV1.advertised(it.second.extensions).toSet() }
            .reduceOrNull { a, b -> a intersect b }.orEmpty().sorted()
        return CiphersuiteObservation(label, suite.id, suite.isPostQuantum, required, advertised)
    }

    private fun inferredAdmins(create: JsonObject): List<String> {
        val creator = create.string("creator")
        val invitees = create.strings("invitees")
        val createIndex = vector.steps.indexOfFirst { it === create || (it["action"] as? JsonObject) === create }
        val later = vector.steps.drop(createIndex + 1).map { (it["action"] as? JsonObject) ?: it }
        val actors = later.mapNotNull { step ->
            when (step.string("type")) {
                "invite_members" -> step.string("inviter")
                "update_group_data", "update_group_profile", "update_admin_policy",
                "require_account_devices", "expect_require_account_devices_error" -> step.string("client")
                else -> null
            }
        }.toSet()
        return listOf(creator) + invitees.filter { it in actors }
    }

    private suspend fun acknowledge(index: Int, step: JsonObject) {
        val c = client(step.string("client"))
        val publication = step.stringOrNull("publication")
        val accepted = when (val outcome = step.string("outcome")) {
            "accepted" -> true
            "reached_no_endpoint" -> false
            else -> throw ScenarioStepFailure("unknown outcome $outcome")
        }
        // `welcome` picks the publications that carry Welcomes: a founding's, whose Welcomes this
        // adapter holds until acknowledged (GizaScenarioClient.publishing).
        val selection = step.stringOrNull("selection") ?: "all"
        if (selection != "all" && selection != "welcome") throw ScenarioStepFailure("selection $selection is not supported")
        val matching = c.publications.filter { (publication == null || it.label == publication) && (selection == "all" || it.welcomePayloadIds.isNotEmpty()) }
        if (publication != null && matching.isEmpty()) throw ScenarioStepFailure("publication_not_found: $publication")
        matching.forEach { c.acknowledge(it, accepted) }
        clients.values.forEach { it.captureAll() }
        if (publication != null) {
            trace.pendingResolutions += PendingResolution(index, c.label, publication, if (accepted) "confirmed" else "rolled_back")
        }
    }

    private suspend fun tick(label: String) {
        val c = client(label)
        c.tick(rooms.values)
        c.captureAll()
    }

    /**
     * After the founding, Giza adds one member per commit (`addMembersToChatRoomTx`), and the
     * publish gate refuses a second commit before the first is acknowledged. A step inviting
     * several members after the founding is therefore one Giza cannot take as one commit.
     */
    private suspend fun invite(inviterLabel: String, inviteeLabels: List<String>, publication: String?) {
        val inviter = client(inviterLabel)
        val roomId = room()
        val room = inviter.requireRoom(roomId)
        val group = inviter.liveGroup(roomId) ?: throw ScenarioStepFailure("$inviterLabel holds no group")
        if (!group.isLocalAdmin()) throw ExpectedRefusal("not_group_admin")
        if (inviteeLabels.size > 1) throw ScenarioStepFailure("Giza adds one member per commit after the founding; the step invites $inviteeLabels")
        val invitee = client(inviteeLabels.single())
        val groupSuite = inviter.liveGroup(roomId)?.cipherSuite?.id?.let { MlsCiphersuite.fromId(it) } ?: MlsCiphersuite.DEFAULT
        val keyPackage: MarmotKeyPackage = inviter.fetchKeyPackage(invitee, groupSuite)
        inviter.publishing(publication, roomId) { inviter.chat.inviteMember(room, invitee.hex, keyPackage) }
    }

    private suspend fun removeMembers(removerLabel: String, memberLabels: List<String>, publication: String) {
        val remover = client(removerLabel)
        val roomId = room()
        if (memberLabels.size > 1) throw ScenarioStepFailure("Giza removes one member per commit; the step removes $memberLabels")
        remover.publishing(publication, roomId) {
            remover.chat.removeMember(remover.requireRoom(roomId), client(memberLabels.single()).hex)
        }
    }

    /**
     * The admin list as a target. Giza changes it a member at a time -- `promoteMember`,
     * `demoteMember`, each one gated commit -- so a target one promotion or one demotion away is
     * what it can reach in a step. The refusals are the app's preconditions, worded as MDK's
     * error kinds: a non-admin is `not_group_admin`, an empty list is `admin_policy`.
     */
    private suspend fun updateAdmins(label: String, target: List<String>, publication: String?) {
        val c = client(label)
        val roomId = room()
        val room = c.requireRoom(roomId)
        val group = c.liveGroup(roomId) ?: throw ScenarioStepFailure("$label holds no group")
        if (!group.isLocalAdmin()) throw ExpectedRefusal("not_group_admin")
        if (target.isEmpty()) throw ExpectedRefusal("admin_policy")
        val current = group.currentAdminIdentities()
        val wanted = target.map { client(it).hex }.toSet()
        val promote = wanted - current
        val demote = current - wanted
        if (promote.size + demote.size != 1) {
            throw ScenarioStepFailure("Giza changes one admin per commit; ${current.map { byKey[it] }} to $target is ${promote.size + demote.size}")
        }
        c.publishing(publication, roomId) {
            promote.forEach { c.chat.promoteMember(room, it) }
            demote.forEach { c.chat.demoteMember(room, it) }
        }
    }

    private suspend fun expectError(index: Int, label: String, operation: String, error: String, attempt: suspend () -> Unit) {
        val refused = try {
            attempt()
            null
        } catch (e: ExpectedRefusal) {
            e.kind
        }
        when (refused) {
            null -> throw ScenarioStepFailure("expected $operation to fail with $error, and it succeeded")
            error -> trace.errors += StepError(index, label, operation, error)
            else -> throw ScenarioStepFailure("expected $operation to fail with $error, and it failed with $refused")
        }
    }

    private suspend fun assertion(assertion: JsonObject) {
        val predicate = assertion.obj("predicate")
        when (predicate.string("type")) {
            "payload_count" -> {
                val c = client(predicate.string("client"))
                c.window.capture()
                val count = c.window.history.count { it == predicate.string("payload") }
                if (count != predicate.int("count")) {
                    throw ScenarioStepFailure("${c.label} holds ${predicate.string("payload")} $count times, expected ${predicate.int("count")}")
                }
            }
            else -> throw ScenarioStepFailure("predicate ${predicate.string("type")} is not implemented")
        }
    }

    /**
     * vector.rs's active decryptability probe: every named client sends one message, every
     * message is delivered, and every other named client must read it. Its messages are
     * drained from the event windows afterwards, as MDK's probe leaves none behind.
     */
    private suspend fun probe(index: Int, labels: List<String>) {
        val roomId = room()
        val sent = labels.associateWith { "probe:$index:$it" }
        labels.forEach { label ->
            val c = client(label)
            c.publishingUntagged { c.chat.sendChatMessage(sent.getValue(label), c.requireRoom(roomId)) }
        }
        bus.deliverAll()
        labels.forEach { tick(it) }
        val failed = mutableListOf<String>()
        for (recipient in labels) {
            val window = client(recipient).window
            for (sender in labels) {
                if (sender != recipient && sent.getValue(sender) !in window.history) failed += "$sender->$recipient"
            }
            window.payloads.removeAll { it in sent.values }
        }
        trace.probes += DecryptabilityProbe(labels, failed)
    }

    private suspend fun GizaScenarioClient.publishingUntagged(operation: suspend () -> Unit) {
        operation()
        flushUntagged()
        captureAll()
    }

    companion object {
        private const val DEFAULT_GROUP = "default"
    }
}

/** A refusal the scenario expected, already worded as MDK's error kind. */
internal class ExpectedRefusal(val kind: String) : Exception(kind)
