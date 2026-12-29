package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.managers.OneOnlineGroup.Device
import mobi.giza.compose.managers.OneOnlineGroup.Visit
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.ui.view.state.ProposalState

/**
 * Fifty proposals in a 4-of-7 group, signed with never more than one member
 * online -- the regression docs/frost-round-robin-regression.md plans, and the
 * oracle tables there are the ones asserted here.
 *
 * Alice proposes fifty while everybody else is offline, and goes offline. Then
 * Bob, Carol and Dave open the app in turn and each agrees to the first twenty
 * proposals their *Needs you* list offers; then Alice opens it and lets every
 * session go as far as it can; then Erin, Frank and Grace; then Alice; and round
 * again until the group has signed all fifty and every device knows it.
 *
 * The group, the relay and the one-online rule are [OneOnlineGroup]'s; this file
 * is the schedule and what each visit of it must show. The variants of the same
 * schedule are `FrostSigningRoundRobinVariantsJvmTest`.
 */
class FrostSigningRoundRobinJvmTest {
    private val group = OneOnlineGroup()

    private val threshold get() = group.threshold
    private val roomId get() = group.roomId
    private val relay get() = group.relay
    private val ledger get() = group.ledger

    private val alice get() = group[0]
    private val bob get() = group[1]
    private val carol get() = group[2]
    private val dave get() = group[3]
    private val erin get() = group[4]
    private val frank get() = group[5]
    private val grace get() = group[6]

    @AfterTest
    fun closeDatabases() = group.close()

    // ---- The three ranges the whole run is told in -------------------------

    /** The first twenty anybody is offered, since the list is newest first. */
    private val high = 31..50
    private val middle = 11..30
    private val low = 1..10
    private val everything = 1..50

    // ---- The oracle --------------------------------------------------------

    /**
     * One row of the doc's tables: what a visit publishes, and what the visiting
     * device's list shows afterwards. [board] maps a state to the proposals in
     * it, each range with the `have` its progress reads -- null where a row has
     * none, which is a signed one.
     */
    private data class Expect(
        val approves: IntRange? = null,
        val publishes: Map<Kind, Int> = emptyMap(),
        val onArrival: Map<Kind, Int> = emptyMap(),
        val board: Map<ProposalState, Map<IntRange, Int?>>,
    )

    private val proposal = FrostSigningEvents.PROPOSAL
    private val nonce = FrostSigningEvents.NONCE
    private val signerSet = FrostSigningEvents.SIGNER_SET
    private val partial = FrostSigningEvents.PARTIAL_SIGNATURE
    private val signature = FrostSigningEvents.SIGNATURE

    private val needsYou = ProposalState.NEEDS_YOU
    private val waiting = ProposalState.WAITING_ON_MEMBERS
    private val beingSigned = ProposalState.BEING_SIGNED
    private val signed = ProposalState.SIGNED

    /** V1 to V27, in the doc's order. V0 is the proposing, checked on its own. */
    private val schedule: List<Pair<() -> Device, Expect>> = listOf(
        // ---- Lap 1: the first three take H; Alice settles it ----
        { bob } to Expect(
            approves = high, publishes = mapOf(nonce to 20),
            board = mapOf(needsYou to mapOf(middle to 1, low to 1), waiting to mapOf(high to 2))
        ),
        { carol } to Expect(
            approves = high, publishes = mapOf(nonce to 20),
            board = mapOf(needsYou to mapOf(middle to 1, low to 1), waiting to mapOf(high to 3))
        ),
        { dave } to Expect(
            approves = high, publishes = mapOf(nonce to 20),
            // Four of four and still waiting: only the coordinator settles a
            // signer set, and the coordinator is offline.
            board = mapOf(needsYou to mapOf(middle to 1, low to 1), waiting to mapOf(high to 4))
        ),
        { alice } to Expect(
            publishes = mapOf(signerSet to 20, partial to 20),
            onArrival = mapOf(signerSet to 20, partial to 20),
            board = mapOf(waiting to mapOf(middle to 1, low to 1), beingSigned to mapOf(high to 1))
        ),

        // ---- Lap 2: the second three take M, not H; Alice settles M ----
        { erin } to Expect(
            approves = middle, publishes = mapOf(nonce to 20),
            board = mapOf(
                needsYou to mapOf(low to 1),
                waiting to mapOf(middle to 2),
                beingSigned to mapOf(high to 1)
            )
        ),
        { frank } to Expect(
            approves = middle, publishes = mapOf(nonce to 20),
            board = mapOf(
                needsYou to mapOf(low to 1),
                waiting to mapOf(middle to 3),
                beingSigned to mapOf(high to 1)
            )
        ),
        { grace } to Expect(
            approves = middle, publishes = mapOf(nonce to 20),
            board = mapOf(
                needsYou to mapOf(low to 1),
                waiting to mapOf(middle to 4),
                beingSigned to mapOf(high to 1)
            )
        ),
        { alice } to Expect(
            publishes = mapOf(signerSet to 20, partial to 20),
            onArrival = mapOf(signerSet to 20, partial to 20),
            board = mapOf(waiting to mapOf(low to 1), beingSigned to mapOf(high to 1, middle to 1))
        ),

        // ---- Lap 3: H's signers sign on arrival, then take L ----
        { bob } to Expect(
            approves = low, publishes = mapOf(partial to 20, nonce to 10), onArrival = mapOf(partial to 20),
            board = mapOf(waiting to mapOf(low to 2), beingSigned to mapOf(high to 2, middle to 1))
        ),
        { carol } to Expect(
            approves = low, publishes = mapOf(partial to 20, nonce to 10), onArrival = mapOf(partial to 20),
            board = mapOf(waiting to mapOf(low to 3), beingSigned to mapOf(high to 3, middle to 1))
        ),
        { dave } to Expect(
            approves = low, publishes = mapOf(partial to 20, nonce to 10), onArrival = mapOf(partial to 20),
            board = mapOf(waiting to mapOf(low to 4), beingSigned to mapOf(high to 4, middle to 1))
        ),
        { alice } to Expect(
            publishes = mapOf(signature to 20, signerSet to 10, partial to 10),
            onArrival = mapOf(signature to 20, signerSet to 10, partial to 10),
            board = mapOf(beingSigned to mapOf(middle to 1, low to 1), signed to mapOf(high to null))
        ),

        // ---- Lap 4: M's signers sign; nobody is asked anything ----
        { erin } to Expect(
            publishes = mapOf(partial to 20), onArrival = mapOf(partial to 20),
            board = mapOf(beingSigned to mapOf(middle to 2, low to 1), signed to mapOf(high to null))
        ),
        { frank } to Expect(
            publishes = mapOf(partial to 20), onArrival = mapOf(partial to 20),
            board = mapOf(beingSigned to mapOf(middle to 3, low to 1), signed to mapOf(high to null))
        ),
        { grace } to Expect(
            publishes = mapOf(partial to 20), onArrival = mapOf(partial to 20),
            board = mapOf(beingSigned to mapOf(middle to 4, low to 1), signed to mapOf(high to null))
        ),
        { alice } to Expect(
            publishes = mapOf(signature to 20), onArrival = mapOf(signature to 20),
            board = mapOf(beingSigned to mapOf(low to 1), signed to mapOf(high to null, middle to null))
        ),

        // ---- Lap 5: L's signers sign; Alice finishes ----
        { bob } to Expect(
            publishes = mapOf(partial to 10), onArrival = mapOf(partial to 10),
            board = mapOf(beingSigned to mapOf(low to 2), signed to mapOf(high to null, middle to null))
        ),
        { carol } to Expect(
            publishes = mapOf(partial to 10), onArrival = mapOf(partial to 10),
            board = mapOf(beingSigned to mapOf(low to 3), signed to mapOf(high to null, middle to null))
        ),
        { dave } to Expect(
            publishes = mapOf(partial to 10), onArrival = mapOf(partial to 10),
            board = mapOf(beingSigned to mapOf(low to 4), signed to mapOf(high to null, middle to null))
        ),
        { alice } to Expect(
            publishes = mapOf(signature to 10), onArrival = mapOf(signature to 10),
            board = mapOf(signed to mapOf(everything to null))
        ),

        // ---- The closing lap: nothing left to do but hear about it ----
        { erin } to Expect(board = mapOf(signed to mapOf(everything to null))),
        { frank } to Expect(board = mapOf(signed to mapOf(everything to null))),
        { grace } to Expect(board = mapOf(signed to mapOf(everything to null))),
        { alice } to Expect(board = mapOf(signed to mapOf(everything to null))),
        { bob } to Expect(board = mapOf(signed to mapOf(everything to null))),
        { carol } to Expect(board = mapOf(signed to mapOf(everything to null))),
        { dave } to Expect(board = mapOf(signed to mapOf(everything to null))),
    )

    /** The visit after which Alice checks, by number -- the doc's V4, V8 and so on. */
    private val checks = listOf(4, 8, 12, 16, 20)

    /**
     * V0, then the schedule as far as visit [through], asserting each visit
     * against its row as it goes. Every test below is this run stopped at a
     * different place, so a failure lands on a lap rather than on the whole run.
     */
    private suspend fun runSchedule(through: Int) {
        group.open()

        proposeFifty()

        schedule.take(through).forEachIndexed { index, (who, expect) ->
            val device = who()
            val number = index + 1

            val visit = group.visit(device) {
                if (device !== alice) group.readyToSign(device) else emptyList()
            }

            try {
                assertVisit(number, device, visit, expect)
            } catch (e: AssertionError) {
                throw AssertionError("${e.message}\n\nLedger:\n${group.ledgerText()}", e)
            }
        }
    }

    /** V0: Alice proposes fifty while nobody else is listening, and goes offline. */
    private suspend fun proposeFifty() {
        val visit = group.visit(alice) {
            group.proposeEach(alice, everything)
            emptyList()
        }

        assertEquals(mapOf(proposal to 50, nonce to 50), visit.published, "V0 publishes a proposal and a nonce each")

        val sessions = group.sessions(alice)
        assertEquals(50, sessions.size)
        assertTrue(sessions.all { it.stage == FrostSigningStage.COLLECTING_NONCES && it.signApprovedAt != null })

        // Fifty sessions made back to back is exactly where a shared seed would
        // show up, and a shared seed is the one mistake here that leaks a share.
        val seeds = sessions.flatMap { alice.db.frostSigningSessionDao().getItems(it.id, alice.publicKey) }.map { it.nonceRandom }
        assertEquals(50, seeds.toSet().size, "every proposal has its own nonce seed")
        val nonces = relay.log.filter { it.kind == nonce }.map { it.content }
        assertEquals(50, nonces.toSet().size, "every proposal has its own nonce")

        group.devices.drop(1).forEach { assertEquals(emptyList(), group.sessions(it), "nothing reached ${it.name}") }

        assertBoard(0, alice, mapOf(waiting to mapOf(everything to 1)))
    }

    private suspend fun assertVisit(number: Int, device: Device, visit: Visit, expect: Expect) {
        val where = "V$number ${device.name}"

        assertEquals(expect.approves?.toList()?.reversed() ?: emptyList(), visit.approved, "$where approved")
        assertEquals(expect.publishes, visit.published, "$where published")

        // Nothing of a member's own goes out before they say so: catching up on a
        // backlog publishes only what follows an approval already given.
        assertEquals(expect.onArrival, visit.onArrival, "$where published before any tap")

        assertBoard(number, device, expect.board)

        if (number in checks) assertSignerSets(number)
    }

    private suspend fun assertBoard(number: Int, device: Device, expected: Map<ProposalState, Map<IntRange, Int?>>) {
        val where = "V$number ${device.name}"
        val rows = group.board(device)

        ProposalState.entries.forEach { state ->
            val want = expected[state].orEmpty()
            val inState = rows.filterValues { it.state == state }

            assertEquals(
                want.keys.flatMap { it.toList() }.toSortedSet(),
                inState.keys.toSortedSet(),
                "$where: proposals under ${state.name}"
            )

            want.forEach { (range, have) ->
                range.forEach { label ->
                    assertEquals(
                        have,
                        inState.getValue(label).progress?.have,
                        "$where: progress of #$label under ${state.name}"
                    )
                }
            }
        }
    }

    /** Who signs what -- the doc's first table -- as far as Alice has settled it. */
    private suspend fun assertSignerSets(number: Int) {
        val firstThree = "0,1,2,3"
        val secondThree = "0,4,5,6"
        val expected = buildMap {
            if (number >= 4) high.forEach { put(it, firstThree) }
            if (number >= 8) middle.forEach { put(it, secondThree) }
            if (number >= 12) low.forEach { put(it, firstThree) }
        }

        val actual = group.sessions(alice)
            .filter { it.signerIds != null }
            .associate { group.labelOf(alice, it) to it.signerIds }

        assertEquals(expected, actual, "V$number: signer sets on Alice's device")
    }

    // ---- The tests: one schedule, stopped at each check --------------------

    @Test
    fun `fifty proposals reach nobody while their proposer is the only one online`() = runBlocking {
        runSchedule(through = 0)
    }

    @Test
    fun `three members agreeing is what the proposer can take to signers`() = runBlocking {
        runSchedule(through = 4)
    }

    @Test
    fun `the second three are offered what still needs members, not what is being signed`() = runBlocking {
        runSchedule(through = 8)

        // The finding this run was written around. Every nonce Alice holds is
        // from a member her signer set then chose; none went to a set already
        // settled without its sender.
        assertEquals(0, group.unusedNonces(alice), "a member was asked for a nonce nobody would read")
    }

    @Test
    fun `signers sign on arrival, and the proposer's third check signs the first twenty`() = runBlocking {
        runSchedule(through = 12)
    }

    @Test
    fun `all fifty are signed by the proposer's fifth check with one member online at a time`() = runBlocking {
        runSchedule(through = schedule.size)

        // ---- Every device agrees ----
        val reference = alice.db.groupSignedEventDao().getByChatRoomId(roomId)
            .map { it.id to it.signature }
            .toSet()
        assertEquals(50, reference.size)

        group.devices.forEach { device ->
            assertTrue(
                group.sessions(device).all { it.stage == FrostSigningStage.COMPLETE },
                "${device.name} has a session that did not complete"
            )
            assertEquals(
                reference,
                device.db.groupSignedEventDao().getByChatRoomId(roomId).map { it.id to it.signature }.toSet(),
                "${device.name} holds a different signed set"
            )
        }

        // ---- Every signature is the room's ----
        alice.db.groupSignedEventDao().getByChatRoomId(roomId).forEach { event ->
            assertTrue(
                Nip01Crypto.verify(
                    signature = event.signature.hexToByteArray(),
                    hash = event.id.hexToByteArray(),
                    pubKey = roomId.hexToByteArray()
                ),
                "${event.id} must verify against the room it was signed in"
            )
        }

        // ---- Eleven events a proposal, and not one more ----
        val byKind = relay.log.groupingBy { it.kind }.eachCount()
        assertEquals(
            mapOf(proposal to 50, nonce to 200, signerSet to 50, partial to 200, signature to 50),
            byKind,
            "the wire, by kind"
        )
        assertEquals(550, relay.log.size)
        assertEquals(0, group.unusedNonces(alice))

        relay.log.filter { it.kind == nonce }.groupBy { it.sessionId }.forEach { (sessionId, offers) ->
            assertEquals(threshold, offers.size, "$sessionId: one nonce from each signer and no one else")
        }
        assertEquals(200, relay.log.filter { it.kind == nonce }.map { it.content }.toSet().size, "no nonce is reused")

        // ---- Every partial signature is for its own proposal ----
        relay.log.filter { it.kind == partial }.forEach { queued ->
            assertTrue(
                group.isPartFor(alice, queued),
                "${queued.publicKey.take(4)}'s part for ${queued.sessionId} does not verify"
            )
        }

        // ---- And the visit with nothing to do did nothing ----
        assertEquals(emptyMap(), ledger.single { it.number == 24 }.published, "V24 Alice")
    }
}
