package mobi.giza.compose.nostr.vectors.scenario

import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.isLocalAdmin
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.serialization.json.JsonObject
import mobi.giza.compose.exceptions.AccountDeviceLimitException
import mobi.giza.compose.exceptions.AccountDevicesActivationRefusedException
import mobi.giza.compose.exceptions.NotGroupAdminException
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

    /** The scenario's time, in milliseconds: moved only by `advance_time`. */
    private var nowMs = 0L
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
                clients[label] = GizaScenarioClient(
                    label = label,
                    bus = bus,
                    labelOf = { key -> byKey[key] ?: key.take(8) },
                    account = vector.accountOf.getValue(label),
                    welcomeRecipients = ::welcomeRecipients,
                    convergenceClock = { nowMs },
                )
            }
            // A member is named by its account: what MDK's observations report, and for a vector
            // without a topology the account is the client.
            clients.values.forEach { byKey[it.hex] = it.account }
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

    /**
     * The client that published the KeyPackage a Welcome consumed, as a relay query for it would
     * find; failing that, every device of the recipient account, of which only the one holding the
     * package can open it (`NostrDao`, "no local MarmotKeyPackageBundle matches").
     */
    private fun welcomeRecipients(keyPackageEventId: String?, recipient: HexKey?): Set<String>? {
        keyPackageEventId?.let { id -> clients.values.firstOrNull { id in it.publishedKeyPackageIds }?.let { return setOf(it.label) } }
        return recipient?.let { hex -> clients.values.filter { it.hex == hex }.map { it.label }.toSet().ifEmpty { null } }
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
            "update_group_data", "update_group_profile" ->
                rename(step.string("client"), step.stringOrNull("name"), step.stringOrNull("description"), step.string("pending"))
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
            "restart_client" -> client(step.string("client")).restart()
            "assert" -> assertion(step.obj("assertion"))
            "probe_bidirectional_decryptability" -> probe(index, step.strings("clients"))
            // Time passes for every client at once. A pass whose cutoff it crosses closes then and is
            // resolved at the client's next tick, as MDK's convergence clock does.
            "advance_time" -> nowMs += step.long("delta_ms")
            "set_account_devices_support" -> {
                val c = client(step.string("client"))
                c.setAccountDevicesSupport(step.bool("supported"))
                c.captureAll()
            }
            "self_update" -> client(step.string("client")).let { c ->
                c.selfUpdate(step.stringOrNull("pending"), room())
                c.captureAll()
            }
            "require_account_devices" -> requireAccountDevices(step.string("client"), step.stringOrNull("pending"))
            "expect_require_account_devices_error" ->
                expectError(index, step.string("client"), "require_account_devices", step.string("error")) {
                    requireAccountDevices(step.string("client"), null)
                }
            "remove_own_account_devices" -> removeOwnDevices(step.string("client"), step.strings("devices"), step.stringOrNull("pending"))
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

        val created = MarmotGroupFactory.create(
            creator = creator.keyPair,
            roomId = roomId,
            name = step.string("name"),
            description = null,
            adminPublicKeys = admins,
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
            // The creator's leaf advertises what its build does, as MarmotGroupCreation mints it.
            supportedComponents = creator.db.marmotEngine.ordinarySupportedComponents,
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

        val packages = invitees.map { it.hex to creator.fetchKeyPackage(it) }
        creator.publishing(step.string("pending"), roomId) {
            if (packages.isNotEmpty()) {
                val notAdded = creator.chat.addMembers(creator.requireRoom(roomId), packages)
                if (notAdded.isNotEmpty()) throw ScenarioStepFailure("the founding Add left out ${notAdded.map { byKey[it] }}")
            }
        }
        creator.window.rebase(roomId)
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
        // MDK's `welcome` selection acknowledges Welcome artifacts only. A Giza publication that is
        // nothing but Welcomes is a founding's, whose Welcomes go out with no commit to wait on.
        val selection = step.stringOrNull("selection") ?: "all"
        if (selection != "all" && selection != "welcome") throw ScenarioStepFailure("selection $selection is not supported")
        val matching = c.publications.filter { publication == null || it.label == publication }
            .filter { selection == "all" || (it.commitEventId == null && it.welcomePayloadIds.isNotEmpty()) }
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
        val keyPackage: MarmotKeyPackage = inviter.fetchKeyPackage(invitee)
        try {
            inviter.publishing(publication, roomId) { inviter.chat.inviteMember(room, invitee.hex, keyPackage) }
        } catch (e: AccountDeviceLimitException) {
            throw ExpectedRefusal("account_devices_leaf_limit_exceeded")
        }
    }

    /**
     * MDK's `require_account_devices`: an admin's activation commit (`activateAccountDevices`). Its
     * refusals are the app's own, typed: a blocker is `account_devices_activation_refused`, as MDK
     * calls every blocker but a non-admin, which is `not_group_admin`.
     */
    private suspend fun requireAccountDevices(label: String, publication: String?) {
        val c = client(label)
        val roomId = room()
        val room = c.requireRoom(roomId)
        try {
            c.publishing(publication, roomId) { c.chat.activateAccountDevices(room) }
        } catch (e: AccountDevicesActivationRefusedException) {
            throw ExpectedRefusal("account_devices_activation_refused")
        } catch (e: NotGroupAdminException) {
            throw ExpectedRefusal("not_group_admin")
        }
    }

    /**
     * MDK's `remove_own_account_devices`: one same-account commit removing the named devices of the
     * client's own account. MDK names a device by its leaf's signature key (client.rs,
     * `own_leaf_signature_key`); so does this, reading each named device's own leaf.
     */
    private suspend fun removeOwnDevices(label: String, deviceLabels: List<String>, publication: String?) {
        val c = client(label)
        val roomId = room()
        val room = c.requireRoom(roomId)
        val signatureKeys = deviceLabels.map { device ->
            val group = client(device).liveGroup(roomId) ?: throw ScenarioStepFailure("$device holds no group")
            group.members().single { it.first == group.leafIndex }.second.signatureKey.toHexKey()
        }
        val leaves = c.chat.ownAccountLeaves(room)
        val targets = signatureKeys.map { key ->
            leaves.firstOrNull { it.signatureKey == key }?.leafIndex
                ?: throw ScenarioStepFailure("$label sees no leaf of its account with ${key.take(8)}")
        }
        c.publishing(publication, roomId) { c.chat.removeOwnAccountDevices(room, targets) }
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

    /**
     * MDK's `update_group_data` and `update_group_profile` are one change to Giza: a commit of
     * the group profile (`renameGroup`), gated as every admin change is. A field the step leaves
     * out is kept, as MDK keeps it. The `Room id:` line Giza keeps in the description is the
     * engine's to carry over, and is left out of what an observation reports.
     */
    private suspend fun rename(label: String, name: String?, description: String?, publication: String) {
        val c = client(label)
        val roomId = room()
        val group = c.liveGroup(roomId) ?: throw ScenarioStepFailure("$label holds no group")
        if (!group.isLocalAdmin()) throw ExpectedRefusal("not_group_admin")
        c.publishing(publication, roomId) { c.chat.renameGroup(c.requireRoom(roomId), name, description) }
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
