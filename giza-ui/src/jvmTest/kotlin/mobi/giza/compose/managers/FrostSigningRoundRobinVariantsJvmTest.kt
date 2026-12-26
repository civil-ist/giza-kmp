package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.managers.OneOnlineGroup.Device
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.ui.view.state.ProposalState

/**
 * The round-robin regression with one thing changed at a time -- the variants
 * in docs/frost-round-robin-regression.md. Each runs over [OneOnlineGroup], so
 * the one-online rule holds in every one of them without being restated.
 *
 * Where `FrostSigningRoundRobinJvmTest` holds every visit to a table, these
 * assert what the change is about and that the group still finishes. A full
 * oracle per variant would be the same table again with the change threaded
 * through it, and the place a variant fails is the thing it changed.
 */
class FrostSigningRoundRobinVariantsJvmTest {
    private var group = OneOnlineGroup()

    @AfterTest
    fun closeDatabases() = group.close()

    private val proposal = FrostSigningEvents.PROPOSAL
    private val nonce = FrostSigningEvents.NONCE
    private val signerSet = FrostSigningEvents.SIGNER_SET
    private val partial = FrostSigningEvents.PARTIAL_SIGNATURE
    private val signature = FrostSigningEvents.SIGNATURE
    private val decline = FrostSigningEvents.DECLINE

    private val alice get() = group[0]
    private val bob get() = group[1]
    private val carol get() = group[2]
    private val dave get() = group[3]
    private val erin get() = group[4]
    private val frank get() = group[5]
    private val grace get() = group[6]

    private val members get() = group.devices.drop(1)

    /** A member's visit as the main schedule makes it: "Ready to sign" on the first twenty. */
    private suspend fun turn(device: Device) = group.visit(device) { group.readyToSign(device) }

    /** The proposer's visit: catch up, let everything run, tap nothing. */
    private suspend fun check() = group.visit(alice)

    private suspend fun signedOn(device: Device) =
        group.sessions(device).count { it.stage == FrostSigningStage.COMPLETE }

    /** Every device holds the same [count] signed events, each verifying against the room. */
    private suspend fun assertConverged(count: Int) {
        val reference = alice.db.groupSignedEventDao().getByChatRoomId(group.roomId)
        assertEquals(count, reference.size, "Alice's signed events")

        reference.forEach { event ->
            assertTrue(
                Nip01Crypto.verify(
                    signature = event.signature.hexToByteArray(),
                    hash = event.id.hexToByteArray(),
                    pubKey = group.roomId.hexToByteArray()
                ),
                "${event.id} must verify against the room it was signed in"
            )
        }

        group.devices.forEach { device ->
            assertEquals(
                reference.map { it.id to it.signature }.toSet(),
                device.db.groupSignedEventDao().getByChatRoomId(group.roomId).map { it.id to it.signature }.toSet(),
                "${device.name} holds a different signed set"
            )
        }
    }

    /** Every partial signature on the wire is its sender's part over its own proposal. */
    private suspend fun assertEveryPartVerifies() {
        group.relay.log.filter { it.kind == partial }.forEach { queued ->
            assertTrue(
                group.isPartFor(alice, queued),
                "${queued.publicKey.take(4)}'s part for ${queued.sessionId} does not verify"
            )
        }
    }

    private fun idsOf(vararg who: Device) = who.map { it.signerId }

    private fun wireByKind() = group.relay.log.groupingBy { it.kind }.eachCount()

    // ---- Variant B: the proposer checks late ----------------------------

    /**
     * Alice checks only after all six have approved, with the ids reversed so
     * that the members who answer first hold the highest ones. The plan expected
     * seven offers on file at the check and `orderedNonces` taking the lowest
     * four, which would have left Alice -- id 6 -- out of her own set.
     *
     * It cannot happen. Alice files the backlog one message at a time and the
     * session advances after each, so it settles the moment a fourth nonce is
     * filed: her own, which went out with the proposal, and the first three to
     * arrive. The lowest-ids rule only ever chooses among offers filed before a
     * pass, and the coordinator's own offer is always among them. So the
     * proposer is always in its own set, and the set is decided by arrival, not
     * by id -- which is what this asserts.
     */
    @Test
    fun `a late check settles on the proposer and the first three to answer, not the lowest ids`() = runBlocking {
        group = OneOnlineGroup(signerIdOf = listOf(6, 5, 4, 3, 2, 1, 0))
        group.open()

        group.visit(alice) { group.proposeEach(alice, 1..20); emptyList() }

        // Nobody has settled anything, so every one of the six is offered all twenty.
        members.forEach { member ->
            assertEquals((20 downTo 1).toList(), turn(member).approved, "${member.name}'s batch")
        }

        val settled = check()
        assertEquals(mapOf(signerSet to 20, partial to 20), settled.published, "Alice settles twenty and signs them")

        val firstToArrive = listOf(alice, bob, carol, dave).map { it.signerId }.sorted()
        group.sessions(alice).forEach { session ->
            assertEquals(firstToArrive, session.signerIdList(), "Alice and the first three, ids ${firstToArrive}")
            assertTrue(session.isSigner(), "the proposer is in its own set")
        }

        // Erin, Frank and Grace hold the three lowest ids and offered before the
        // check, and none of it counted.
        assertEquals(60, group.unusedNonces(alice), "Erin's, Frank's and Grace's offers")

        listOf(bob, carol, dave).forEach { signer ->
            assertEquals(mapOf(partial to 20), turn(signer).published, "${signer.name} signs on arrival")
        }
        listOf(erin, frank, grace).forEach { spare ->
            assertEquals(emptyMap(), turn(spare).published, "${spare.name} was not chosen")
            assertTrue(
                group.board(spare).values.all { it.state == ProposalState.BEING_SIGNED },
                "${spare.name} sees all twenty being signed"
            )
        }

        assertEquals(mapOf(signature to 20), check().published)
        assertEquals(20, signedOn(alice))

        members.forEach { group.visit(it) }

        assertConverged(20)
        assertEveryPartVerifies()
        assertEquals(
            mapOf(proposal to 20, nonce to 140, signerSet to 20, partial to 80, signature to 20),
            wireByKind()
        )
    }

    // ---- Variant C: a signer set filed and never dispatched --------------

    /**
     * Bob's app is killed after it has filed H's signer sets on arrival and
     * before it has dispatched them. A filed message is never processed again
     * by the inbound path: it has stored it, so a redelivery is a duplicate, and
     * `replayStoredMessages` used to run only when a *proposal* arrived.
     *
     * Opening the room is what recovers it. `resumeAnswered` files each answered
     * session's stored messages again before advancing it, so the signer sets
     * reach the rows and Bob's parts for H go out on the same visit -- before he
     * taps anything, as they would have without the kill. The rest of the run is
     * the main schedule's, to the message. Before, it needed the proposer's *Ask
     * again* and cost sixty messages (finding F4).
     */
    @Test
    fun `a signer set filed but never dispatched goes out when the room is opened again`() = runBlocking {
        group.open()
        val high = 31..50
        val low = 1..10

        group.visit(alice) { group.proposeEach(alice, 1..50); emptyList() }
        listOf(bob, carol, dave).forEach { turn(it) }
        check()
        listOf(erin, frank, grace).forEach { turn(it) }
        check()

        val highSessions = group.sessions(alice).filter { group.labelOf(alice, it) in high }.map { it.id }.toSet()

        // V9: killed between filing and dispatching -- H's signer sets only --
        // and reopened.
        val killed = group.visit(bob, storeOnly = { it.kind == signerSet && it.sessionId in highSessions }) {
            group.readyToSign(bob)
        }
        assertEquals(mapOf(partial to 20), killed.onArrival, "reopening the room publishes Bob's parts for H")
        assertEquals(low.reversed().toList(), killed.approved)
        assertEquals(
            (11..50).toSet(),
            group.board(bob).filterValues { it.state == ProposalState.BEING_SIGNED }.keys,
            "Bob's device knows H is being signed, as M is, beside the L he has just agreed to"
        )

        listOf(carol, dave).forEach { turn(it) }
        assertEquals(mapOf(signerSet to 10, partial to 10, signature to 20), check().published, "V12: H signed")

        listOf(erin, frank, grace).forEach { turn(it) }
        assertEquals(mapOf(signature to 20), check().published, "V16: M signed")

        listOf(bob, carol, dave).forEach { turn(it) }
        assertEquals(mapOf(signature to 10), check().published, "V20: L signed")
        assertEquals(50, signedOn(alice))

        members.forEach { group.visit(it) }

        assertConverged(50)
        assertEveryPartVerifies()
        assertEquals(
            mapOf(proposal to 50, nonce to 200, signerSet to 50, partial to 200, signature to 50),
            wireByKind(),
            "the main run's 550, and nothing for the recovery"
        )
    }

    // ---- Variant D: a refusal in the batch -------------------------------

    /**
     * Carol refuses #50 and agrees to the other nineteen. #50 then holds three
     * offers at Alice's first check and stays open, so it is still under Erin's
     * *Needs you* when the second three come round -- the newest row there, and
     * so the first of her twenty. A refusal costs the proposal a lap, and costs
     * the group nothing: the last signature still lands at V20.
     *
     * #50 settles at Alice's second check on the first nonce to arrive, Erin's,
     * so Frank's and Grace's offers for it go unused. Those were made before the
     * set existed, which is the price of three members answering one proposal
     * in the same lap and not F1.
     */
    @Test
    fun `a refusal holds its proposal for a lap and the group still finishes at the fifth check`() = runBlocking {
        group.open()

        group.visit(alice) { group.proposeEach(alice, 1..50); emptyList() }

        assertEquals((50 downTo 31).toList(), turn(bob).approved)
        val refused = group.visit(carol) {
            group.decline(carol, 50)
            group.readyToSign(carol, count = 19)
        }
        assertEquals((49 downTo 31).toList(), refused.approved)
        assertEquals(mapOf(decline to 1, nonce to 19), refused.published)
        assertEquals((50 downTo 31).toList(), turn(dave).approved)

        assertEquals(mapOf(signerSet to 19, partial to 19), check().published, "#50 is a member short")

        // #50 is the newest proposal still needing the second three.
        listOf(erin, frank, grace).forEach { member ->
            assertEquals(listOf(50) + (30 downTo 12), turn(member).approved, "${member.name}'s batch")
        }

        assertEquals(mapOf(signerSet to 20, partial to 20), check().published)
        assertEquals(idsOf(alice, bob, dave, erin), group.sessionFor(alice, 50).signerIdList(), "#50's set")
        assertEquals(idsOf(alice, erin, frank, grace), group.sessionFor(alice, 12).signerIdList())
        assertEquals(null, group.sessionFor(alice, 11).signerIdList(), "#11 is left for the next lap")

        // The first three are left #11 and L: eleven, not twenty. Carol is not
        // asked about #50 again -- the question was hers once.
        listOf(bob, carol, dave).forEach { member ->
            assertEquals((11 downTo 1).toList(), turn(member).approved, "${member.name}'s batch")
        }

        assertEquals(mapOf(signature to 19, signerSet to 11, partial to 11), check().published)
        listOf(erin, frank, grace).forEach { member -> assertEquals(emptyList(), turn(member).approved) }
        assertEquals(mapOf(signature to 20), check().published, "M and #50")
        listOf(bob, carol, dave).forEach { turn(it) }
        assertEquals(mapOf(signature to 11), check().published)
        assertEquals(50, signedOn(alice))

        members.forEach { group.visit(it) }

        assertConverged(50)
        assertEveryPartVerifies()
        assertEquals(
            mapOf(proposal to 50, nonce to 202, signerSet to 50, partial to 200, signature to 50, decline to 1),
            wireByKind()
        )
        assertEquals(2, group.unusedNonces(alice), "Frank's and Grace's offers for #50, made before its set existed")
    }

    // ---- Variant E: fifty events as three batch sessions ------------------

    /**
     * The same fifty events, proposed as three batch sessions of 20, 20 and 10
     * rather than fifty sessions of one. "Ready to sign a batch of twenty" is
     * then one approval, of one session, and the schedule keeps its shape: the
     * newest session (#41–#50) goes to the first three, the next to the second
     * three, the oldest back to the first.
     *
     * Every count in the publishes table divides by the batch size -- eleven
     * messages a session, so 33 rather than 550 -- and the number of signed
     * events does not.
     */
    @Test
    fun `three batch sessions sign the same fifty events in thirty-three messages`() = runBlocking {
        group.open()

        val proposed = group.visit(alice) {
            group.proposeBatches(alice, listOf(1..20, 21..40, 41..50))
            emptyList()
        }
        assertEquals(mapOf(proposal to 3, nonce to 3), proposed.published)

        suspend fun lap(first: List<Device>, approve: Int?) {
            first.forEach { member ->
                val visit = group.visit(member) { group.readyToSign(member, count = 1) }
                assertEquals(listOfNotNull(approve), visit.approved, "${member.name} approves one session")
            }
        }

        lap(listOf(bob, carol, dave), approve = 41)
        assertEquals(mapOf(signerSet to 1, partial to 1), check().published)
        lap(listOf(erin, frank, grace), approve = 21)
        assertEquals(mapOf(signerSet to 1, partial to 1), check().published)
        lap(listOf(bob, carol, dave), approve = 1)
        assertEquals(mapOf(signature to 1, signerSet to 1, partial to 1), check().published)
        lap(listOf(erin, frank, grace), approve = null)
        assertEquals(mapOf(signature to 1), check().published)
        lap(listOf(bob, carol, dave), approve = null)
        assertEquals(mapOf(signature to 1), check().published, "the last signature, at the same check as the main run")

        members.forEach { group.visit(it) }

        assertConverged(50)
        assertEveryPartVerifies()
        assertEquals(
            mapOf(proposal to 3, nonce to 12, signerSet to 3, partial to 12, signature to 3),
            wireByKind()
        )

        // One message carries a signer's whole contribution to a batch: a value
        // per event, never one shared across them.
        val sizes = group.sessions(alice).associate { it.id to group.labelsOf(alice, it).size }
        group.relay.log.filter { it.kind == nonce || it.kind == partial }.forEach { queued ->
            assertEquals(sizes.getValue(queued.sessionId!!), queued.content.split(",").size)
        }
        val nonces = group.relay.log.filter { it.kind == nonce }.flatMap { it.content.split(",") }
        assertEquals(200, nonces.toSet().size, "every event has its own nonce from every signer")
    }

    // ---- Variant F: past the initial query's limit ------------------------

    /**
     * The relay hands a device coming online the newest 500 events and nothing
     * older, as the long-running sync asks for a group chunk's backlog: a
     * `limit` with no `since` (docs/long-running-sync.md). Grace stays offline
     * from the proposing until everybody else is done, and whoever's *Needs you*
     * shows M next makes up its fourth offer.
     *
     * By then the room has said more than 500 things since she last looked, and
     * the oldest of them -- every proposal, all fifty -- are the ones the limit
     * drops. Her device never learns there was anything to sign, and the signed
     * events never reach it. The proposer's *Ask again* on a signed proposal
     * repeats the proposal and the signature as new messages, and that is what
     * brings her up to date.
     *
     * This is the live subscription alone, and on a relay that speaks NIP-77 the
     * app is not left with it: every launch also queues a negentropy
     * reconciliation over the room's group events with no `limit` and no `since`
     * (`LiveSubscriptionReconcileTest`), which fetches what the window left out.
     * What this variant stands for is a relay that refuses negentropy, where the
     * app deliberately makes no plain-REQ fallback for group events -- see F5 in
     * docs/frost-round-robin-fixes.md.
     */
    @Test
    fun `a member back after more than five hundred events misses every proposal until asked again`() = runBlocking {
        group = OneOnlineGroup(initialQueryLimit = 500)
        group.open()

        group.visit(alice) { group.proposeEach(alice, 1..50); emptyList() }

        // The usual cadence with Grace's turn left empty: three slots, then Alice.
        val slots = listOf(bob, carol, dave, erin, frank, null)
        var lap = 0
        while (signedOn(alice) < 50) {
            check(lap < 20) { "fifty were not signed in twenty laps\n${group.ledgerText()}" }
            slots.drop((lap % 2) * 3).take(3).filterNotNull().forEach { turn(it) }
            check()
            lap++
        }
        listOf(bob, carol, dave, erin, frank).forEach { group.visit(it) }

        val window = group.relay.log.takeLast(500)
        assertTrue(group.relay.log.size > 500, "the room said ${group.relay.log.size} things")
        assertEquals(0, window.count { it.kind == proposal }, "every proposal is older than the newest 500")

        val back = group.visit(grace)
        assertEquals(500, back.delivered, "the window, and nothing older")
        assertEquals(emptyList(), group.sessions(grace), "Grace's device knows of nothing to sign")
        assertEquals(0, grace.db.groupSignedEventDao().getByChatRoomId(group.roomId).size)

        val asked = group.visit(alice) {
            assertEquals(50, (1..50).count { group.askAgain(alice, it) }, "every signed proposal is asked again")
            emptyList()
        }
        assertEquals(mapOf(proposal to 50, signature to 50), asked.published)

        val caughtUp = group.visit(grace)
        assertEquals(emptyMap(), caughtUp.published, "Grace publishes nothing for proposals already signed")
        assertEquals(50, signedOn(grace))

        assertConverged(50)
        assertEveryPartVerifies()
    }

    // ---- Variant C, again: a proposal or a signature filed and never dispatched ----

    /**
     * Bob's app is killed after it has stored the proposals and before it has dispatched any of
     * them, so no session row exists. Opening the room used to look only at session rows, and
     * nothing else would ever accept them: a redelivered proposal is a duplicate. They now go
     * through the acceptance an arriving proposal gets, and wait under *Needs you* as they would
     * have.
     */
    @Test
    fun `a proposal stored but never dispatched is offered when the room is opened again`() = runBlocking {
        group.open()
        group.visit(alice) { group.proposeEach(alice, 1..20); emptyList() }

        val killed = group.visit(bob, storeOnly = { it.kind == proposal }) { group.readyToSign(bob) }

        assertEquals((20 downTo 1).toList(), killed.approved, "Bob is asked about the twenty")
        assertEquals(20, killed.published[nonce], "and offers for each once he agrees")
    }

    /**
     * Bob was asked and has not answered; meanwhile the group signed without him. His app is killed
     * after storing the signatures and before dispatching them. A resume left a session its owner
     * had not answered alone before filing anything, so the signatures never reached it and the
     * twenty stayed under *Needs you* on a device holding everything that settles them. Filing them
     * is no answer on Bob's behalf -- it publishes nothing -- so it now comes first.
     */
    @Test
    fun `a signature stored but never dispatched settles a session its owner never answered`() = runBlocking {
        group.open()
        group.visit(alice) { group.proposeEach(alice, 1..20); emptyList() }
        group.visit(bob)
        assertEquals((20 downTo 1).toList(), group.needsYou(bob), "Bob has been asked")

        listOf(carol, dave, erin).forEach { turn(it) }
        check()
        listOf(carol, dave, erin).forEach { turn(it) }
        assertEquals(20, check().published[signature], "the group signs without Bob")

        val killed = group.visit(bob, storeOnly = { it.kind == signature })

        assertEquals(emptyMap(), killed.published, "settling it publishes nothing")
        assertEquals(20, signedOn(bob), "every session is signed on Bob's device")
        assertEquals(emptyList(), group.needsYou(bob))
        assertEquals(
            alice.db.groupSignedEventDao().getByChatRoomId(group.roomId).map { it.id to it.signature }.toSet(),
            bob.db.groupSignedEventDao().getByChatRoomId(group.roomId).map { it.id to it.signature }.toSet(),
        )
    }
}
