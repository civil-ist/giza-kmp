package mobi.giza.compose.managers

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import androidx.room3.Room
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.model.MarmotKeyPackage
import kotlinx.coroutines.IO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlin.test.assertIs
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.confederation.Confederation
import fr.acinq.bitcoin.crypto.confederation.ConfederationKeyState
import fr.acinq.bitcoin.crypto.confederation.ConfederationRecoveryPackage
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoleId
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoster
import fr.acinq.bitcoin.crypto.confederation.ConfederationShare
import fr.acinq.bitcoin.crypto.confederation.ConfederationSignerSelection
import fr.acinq.bitcoin.crypto.confederation.ConfederationTweak
import kotlin.time.Duration.Companion.minutes
import kotlin.test.assertFalse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import mobi.giza.compose.ConfederationFixture
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ConfederationCarry
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyStage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.database.model.ChatRoom

/**
 * A confederation's key ceremony across devices, one person to a device, with nobody coordinating
 * it (docs/confederation.md, Phase 11, and docs/confederation-without-coordinator.md, Phase 7) and no
 * room of its own (docs/confederation-dkg-inboxes.md): every admin joins on their own once their
 * device holds every group's statement, each person's signed messages go into their groups' own
 * rooms, each group's admins carry them to every group's inbox, every round is run by
 * `ConfederationDkg` on the device of the role it belongs to -- the broadcast included -- and at the
 * end the same key on every device, a key that signs as the confederation once each device's
 * recovery package is opened into its share.
 */
class ConfederationCeremonyJvmTest {
    private var people: ConfederationPeople? = null
    private val network get() = people!!

    @AfterTest
    fun close() {
        ConfederationRitualManager.beforeCompleteCommitForTest = null
        ConfederationRitualManager.afterCompletionCommitForTest = null
        ConfederationRitualManager.afterFailurePersistForTest = null
        ConfederationRitualManager.beforeMessageCommitForTest = null
        ConfederationFormation.afterConfederationWriteForTest = null
        people?.close()
    }

    private fun secret(n: Int) = network.secret(n)
    private fun npub(n: Int) = network.npub(n)
    private val groups get() = network.groups
    private val devices get() = network.devices

    private fun setUp(
        adminsByGroup: List<List<Int>> = listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)),
        statementsFor: ((ConfederationPeople.Device) -> List<Pair<PrivateKey, Event>>)? = null,
        withoutInbox: Set<Int> = emptySet(),
    ) = runBlocking {
        people = ConfederationPeople(adminsByGroup)
        if (statementsFor == null) network.setUp(withoutInbox = withoutInbox) else network.setUp(statementsFor, withoutInbox)
    }

    /** The groups' rooms, the admins' turns at carrying at [at], and the inboxes, until nothing moves. */
    private fun pump(at: Instant? = null, hold: ((Event) -> Boolean)? = null, noCarry: Set<ConfederationPeople.Device> = emptySet()) =
        runBlocking { network.pumpGroups(at = at, hold = hold, noCarry = noCarry) }

    private fun joinAll(except: Set<HexKey> = emptySet()) = runBlocking { network.joinAll(except) }

    private fun ceremonies() = runBlocking { network.ceremonies() }

    /** [event] with [content], signed again by [by]: what its author could send, and no one else. */
    private fun resigned(event: Event, by: ConfederationPeople.Device, content: String): Event =
        NostrSignerSync(KeyPair(by.nsec)).sign(event.createdAt, event.kind, event.tags, content)

    /** An envelope of [events] naming the proposal, as a carrier would send it. */
    private fun envelope(events: List<Event>): Event = Event(
        "ab".repeat(32), events.first().pubKey, events.first().createdAt, ConfederationRitualEvents.CARRIED,
        arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)), ConfederationRitualEvents.encodeCarried(events), "",
    )

    /** [events] reaching [device] alone, through the inbox of one of its groups. */
    private fun deliverTo(device: ConfederationPeople.Device, events: List<Event>) = runBlocking {
        ConfederationRitualManager.receiveFromInbox(device.db, groups[network.groupsOf(device).first()], envelope(events), device.person, device.nsec)
    }

    /** [device]'s own signed message of [kind], as it filed it when it sent it. */
    private fun own(device: ConfederationPeople.Device, kind: Int): Event = runBlocking {
        Event.fromJson(
            device.db.confederationCeremonyDao().getCeremonyHeardForProposal(network.proposalId)
                .first { it.pubKey == device.person && it.kind == kind }.eventJson
        )
    }

    /** The admins of group [i], in the order they take turns at carrying. */
    private fun carriers(i: Int): List<ConfederationPeople.Device> = network.admins(i).map(network::device).sortedBy { it.person }

    /**
     * An admin of group [i] who is not its first: their messages cross only when another admin carries
     * them, so a hold on them in the room, and no turns of their own, keeps them back.
     */
    private fun notFirstAdmin(i: Int): ConfederationPeople.Device = carriers(i)[1]

    private fun from(device: ConfederationPeople.Device, kind: Int): (Event) -> Boolean = { it.pubKey == device.person && it.kind == kind }

    /** Every role's share, opened from the recovery package its device kept. */
    private fun shares(): Pair<ConfederationKeyState, Map<ConfederationRoleId, Pair<ConfederationShare, PrivateKey>>> = runBlocking {
        val any = ceremonies().values.first()!!
        val plan = assertNotNull(ConfederationRitualManager.planOf(any))
        val hostKeys = plan.seats.associate { seat ->
            seat.roleId to ConfederationRosterBuilder.hostPublicKey(devices.getValue(seat.admin).nsec, seat.group, plan.proposal.id)
        }
        val roster: ConfederationRoster = plan.roster(hostKeys).right!!
        val keyState = ConfederationKeyState.fromData(ByteVector(any.keyState!!), roster).right!!
        keyState to plan.seats.associate { seat ->
            val device = devices.getValue(seat.admin)
            val ceremony = device.db.confederationCeremonyDao().getLatestForProposal(plan.proposal.id)!!
            val hex = ConfederationRitualEvents.decodeByGroup(ceremony.recoveryPackages!!)!!.getValue(seat.group)
            val host = ConfederationRosterBuilder.hostSecretKey(device.nsec, seat.group, plan.proposal.id)
            val recovery = ConfederationRecoveryPackage.fromData(ByteVector(hex), host).right!!
            seat.roleId to (recovery.open(host, keyState).right!! to host)
        }
    }

    /** No device holds a NIP-17 room over the roster's people. */
    private fun assertNoCeremonyRoom() = runBlocking {
        val id = ChatRoom.deriveChatRoomId(devices.keys.toSet())
        devices.values.forEach { device ->
            assertNull(device.db.chatRoomDao().findChatRoomById(id), "${device.person.take(6)} holds no NIP-17 room over the roster")
            assertEquals(emptyList(), device.db.giftWrapPayloadDao().getByKinds(ConfederationRitualEvents.ALL.toList()), "nothing goes as a gift wrap")
        }
    }

    @Test
    fun `three groups of three make one key, the same on every device, that signs as the confederation`() {
        setUp()
        val agoraAdmin = network.device(12)
        joinAll()
        pump()

        val all = ceremonies()
        all.forEach { (person, ceremony) -> assertEquals(ConfederationCeremonyStage.COMPLETE, ceremony?.stage, "${person.take(6)}: ${ceremony?.failureReason}") }
        assertEquals(1, all.values.map { it!!.id }.toSet().size, "one ceremony id, derived on every device")
        assertEquals(1, all.values.map { it!!.confederationPublicKey }.toSet().size, "one key, everywhere")
        assertEquals(1, all.values.map { it!!.genesis }.toSet().size, "one certified genesis, assembled on each device")
        all.values.forEach { assertNull(it!!.dealerSeeds, "dealer seeds erased once dealt") }
        assertNoCeremonyRoom()

        // Phase 12: every device files the same confederation, certified, under the id its key derives.
        runBlocking {
            val formed = devices.values.map { assertNotNull(it.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId)) }
            assertEquals(1, formed.map { it.id }.toSet().size)
            formed.forEach { assertTrue(ConfederationFormation.verifies(it)) }
            assertEquals(ConfederationFormation.idOf(all.values.first()!!.confederationPublicKey!!), formed.first().id)
            assertEquals(
                1,
                agoraAdmin.db.chatMessageDao().getChatMessagesByChatRoomId(groups[0])
                    .count { it.chatMessage.messageType == mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_FORMED },
                "one line in the admin's own group room",
            )
        }

        val (keyState, held) = shares()
        val threshold = "02" + keyState.publicKey.value.toHex()
        val derived = SharedKeyDerivation.derive(threshold)
        val selection = ConfederationSignerSelection(mapOf(0u to setOf(0u, 1u), 1u to setOf(0u, 2u)))
        val message = ByteVector32(Crypto.sha256("the first words of a group of groups".encodeToByteArray()))
        val signature = Confederation.signLocal(
            keyState, held.mapValues { it.value.first }, held.mapValues { it.value.second }, selection,
            derived.tweaks.map { ConfederationTweak(it, isXonly = true) },
            ByteVector32(Crypto.sha256("attempt".encodeToByteArray())), message, ConfederationFixture.nonces(3, selection),
        ).right!!
        assertTrue(Crypto.verifySignatureSchnorr(message, signature, derived.publicKey))
        assertEquals(SharedKeyDerivation.marmotGroupId(threshold), derived.hex)
    }

    @Test
    fun `nobody opens it and nobody relays a broadcast, so no 30380 or 30383 is ever sent`() {
        setUp()
        joinAll()
        pump()
        runBlocking {
            devices.values.forEach { device ->
                val kinds = device.db.confederationCeremonyDao().getCeremonyHeardForProposal(network.proposalId).map { it.kind }.toSet()
                assertTrue(30380 !in kinds && 30383 !in kinds, "on ${device.person.take(6)}: $kinds")
            }
        }
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    @Test
    fun `a person who is an admin of two groups takes part once, with two roles`() {
        setUp(listOf(listOf(11, 12, 13), listOf(11, 22, 23), listOf(31, 32, 33)))
        assertEquals(8, devices.size)
        joinAll()
        pump()

        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
        val packages = ConfederationRitualEvents.decodeByGroup(ceremonies().getValue(npub(11))!!.recoveryPackages!!)!!
        assertEquals(setOf(groups[0], groups[1]), packages.keys)
        runBlocking {
            val shared = network.device(11)
            listOf(groups[0], groups[1]).forEach { group ->
                assertTrue(
                    shared.db.marmotInnerEventDao().getByChatRoomAndKinds(group, listOf(ConfederationRitualEvents.CARRIED))
                        .any { e -> network.carriedIn(e.content).any { it.pubKey == shared.person && it.kind == ConfederationRitualEvents.HOST_KEYS } },
                    "written into both of their groups' rooms",
                )
            }
        }
    }

    @Test
    fun `an admin who never joins stalls it until somebody abandons, and joining late ends it there too`() {
        setUp()
        val holdout = npub(33)
        joinAll(except = setOf(holdout))
        pump()
        ceremonies().filterKeys { it != holdout }.values.forEach {
            assertEquals(ConfederationCeremonyStage.COLLECTING_HOST_KEYS, it?.stage)
        }
        assertNull(ceremonies()[holdout], "nothing is made on a device until its owner joins")

        runBlocking { ConfederationRitualManager.abandon(network.device(21).db, ceremonies().getValue(npub(21))!!.id, network.device(21).nsec) }
        pump()
        ceremonies().filterKeys { it != holdout }.values.forEach { assertEquals(ConfederationCeremonyStage.FAILED, it?.stage) }

        runBlocking { network.join(network.device(33)) }
        assertEquals(ConfederationCeremonyStage.FAILED, ceremonies()[holdout]?.stage, "the abandonment it missed is replayed")
    }

    @Test
    fun `a member who has not joined is offered it from the proposal, and joining replays what their groups heard`() {
        setUp()
        val late = network.device(32)
        joinAll(except = setOf(late.person))
        pump()
        runBlocking {
            assertNull(ceremonies()[late.person], "nothing is made on a device until its owner joins")
            val plan = assertIs<fr.acinq.bitcoin.utils.Either.Right<ConfederationRosterBuilder.Plan>>(
                ConfederationRitualManager.joinable(late.db, network.proposalId, late.person)
            ).value
            assertTrue(late.person in plan.people)
            assertIs<fr.acinq.bitcoin.utils.Either.Left<String>>(
                ConfederationRitualManager.joinable(late.db, network.proposalId, ConfederationStatementFixture.npub(99)),
                "someone who holds no role is not offered the join",
            )
            assertTrue(late.db.confederationCeremonyDao().getCeremonyHeardForProposal(network.proposalId).isNotEmpty(), "heard before joining")
            network.join(late)
        }
        pump()
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    @Test
    fun `an abandoned attempt is tried again as the next, with a new seed, and forms`() {
        setUp()
        joinAll()
        runBlocking { ConfederationRitualManager.abandon(network.device(11).db, ceremonies().getValue(npub(11))!!.id, network.device(11).nsec) }
        pump()
        val first = ceremonies().values.map { it!! }
        first.forEach { assertEquals(ConfederationCeremonyStage.FAILED, it.stage) }

        joinAll()
        pump()
        val second = ceremonies().values.map { it!! }
        second.forEach {
            assertEquals(2, it.attempt)
            assertEquals(ConfederationCeremonyStage.COMPLETE, it.stage, it.failureReason)
        }
        assertTrue(second.first().id != first.first().id, "another ceremony id for another attempt")
    }

    @Test
    fun `a group that told two groups different things is named at the first message`() {
        // Ekklesia's quorum signs two acceptances; Polis's admins hold one, everybody else the other.
        val polisAdmins = setOf(21, 22, 23)
        setUp(statementsFor = { device ->
            val sees = network.everyStatement()
            if (device.person in polisAdmins.map(network::npub)) {
                val other = ConfederationStatementFixture.acceptance(
                    network.groupKeys[2], network.proposal, listOf(31, 32, 33).map(network::npub), createdAt = network.acceptances[1].createdAt + 1,
                )
                sees.filter { it.second.id != network.acceptances[1].id } + (network.groupKeys[2] to other)
            } else {
                sees
            }
        })
        joinAll()
        pump()
        val ended = ceremonies().values.filterNotNull()
        assertTrue(ended.isNotEmpty())
        ended.forEach { assertEquals(ConfederationCeremonyStage.FAILED, it.stage) }
        assertTrue(ended.any { it.failureReason!!.contains("different statement from Ekklesia") }, ended.map { it.failureReason }.toString())
        ended.forEach { assertNull(it.recoveryPackages) }
    }

    @Test
    fun `two devices that were dealt different things are named at the authorizations`() {
        setUp()
        val liar = notFirstAdmin(1)
        joinAll()
        // The liar's own authorization never crosses; everybody else gets one, signed by the liar,
        // naming a broadcast nobody computed.
        pump(hold = from(liar, ConfederationRitualEvents.AUTHORIZATIONS), noCarry = setOf(liar))
        val honest = own(liar, ConfederationRitualEvents.AUTHORIZATIONS)
        val sent = ConfederationRitualEvents.Authorizations.decode(honest.content)!!
        val lie = resigned(honest, liar, sent.copy(broadcast = "00".repeat(32)).encode())
        devices.values.filter { it !== liar }.forEach { deliverTo(it, listOf(lie)) }

        val others = ceremonies().filterKeys { it != liar.person }.values.map { it!! }
        others.forEach { assertEquals(ConfederationCeremonyStage.FAILED, it.stage, it.failureReason) }
        assertTrue(others.any { it.failureReason!!.contains("received different dealings than this device did") }, others.map { it.failureReason }.toString())
    }

    @Test
    fun `a device whose group's admins changed since it accepted cannot join`() {
        setUp()
        val polisMember = network.device(22)
        RoomAdmins.override = { id ->
            if (id == groups[1]) RoomAdmins(setOf(21, 22, 23, 24).map { npub(it) }.toSet(), governed = false) else null
        }
        val refused = kotlin.test.assertFailsWith<IllegalStateException> { runBlocking { network.join(polisMember) } }
        assertTrue(refused.message!!.contains("have changed since it accepted"), refused.message)
    }

    @Test
    fun `demotion during the ceremony fails it explicitly instead of forming a key`() {
        setUp()
        joinAll()
        pump(hold = { it.kind == ConfederationRitualEvents.DEALINGS })
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.DEALING, it?.stage, it?.failureReason) }

        network.demoted[0] = setOf(12)
        runBlocking {
            network.withGroupRooms()
            ConfederationRitualManager.resumeRunning(network.device(12).db, network.device(12).person, network.device(12).nsec)
        }
        pump()

        ceremonies().forEach { (person, ceremony) ->
            val ended = assertNotNull(ceremony, person)
            assertEquals(ConfederationCeremonyStage.FAILED, ended.stage, person)
            assertTrue(ended.failureReason?.contains("admins of Agora have changed") == true, ended.failureReason)
            assertNull(ended.dealerSeeds)
            assertNull(ended.recoveryNonces)
        }
        devices.values.forEach { device ->
            assertNull(runBlocking { device.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId) })
        }
    }

    @Test
    fun `a device that does not hold every acceptance yet cannot join`() {
        val late = 32
        setUp(statementsFor = { device -> if (device.person == network.npub(late)) network.everyStatement().take(2) else network.everyStatement() })
        val refused = kotlin.test.assertFailsWith<IllegalStateException> { runBlocking { network.join(network.device(late)) } }
        assertTrue(refused.message!!.contains("Not every group has accepted"), refused.message)
    }

    @Test
    fun `messages that arrive before a member joins are replayed when they do`() {
        setUp()
        val late = npub(32)
        joinAll(except = setOf(late))
        pump()
        runBlocking { network.join(network.device(32)) }
        pump()
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    @Test
    fun `a message from someone outside the roster is not read`() {
        setUp()
        joinAll()
        // An outsider's own signed failure, in an envelope that names the proposal, reaches one device.
        val target = network.device(12)
        val ceremony = ceremonies().getValue(target.person)!!
        val outsider = ConfederationStatementFixture.key(99)
        val failure = NostrSignerSync(KeyPair(outsider.value.toByteArray())).sign<Event>(
            Clock.System.now().epochSeconds, ConfederationRitualEvents.FAILURE,
            arrayOf(
                ConfederationRitualEvents.sessionTag(ceremony.id),
                arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId),
                arrayOf(ConfederationRitualEvents.ATTEMPT_TAG, "1"),
            ),
            "Ended by a stranger",
        )
        deliverTo(target, listOf(failure))
        pump()
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    // ---- docs/confederation-dkg-inboxes.md, Phase 3: every message signed --------------------------

    @Test
    fun `a message whose content was changed after it was signed is dropped, and the ceremony waits on its author`() {
        setUp()
        val author = notFirstAdmin(1)
        val target = network.device(12)
        joinAll()
        pump(hold = from(author, ConfederationRitualEvents.HOST_KEYS), noCarry = setOf(author))
        val signed = own(author, ConfederationRitualEvents.HOST_KEYS)
        val changed = Event(signed.id, signed.pubKey, signed.createdAt, signed.kind, signed.tags, signed.content.replace("\"seed\"", "\"seed\" "), signed.sig)
        deliverTo(target, listOf(changed))
        runBlocking {
            val ceremony = ceremonies().getValue(target.person)!!
            assertEquals(ConfederationCeremonyStage.COLLECTING_HOST_KEYS, ceremony.stage, ceremony.failureReason)
            assertNull(target.db.confederationCeremonyDao().getMessage(ceremony.id, author.person, ConfederationRitualEvents.HOST_KEYS), "nothing of the author's is read")
        }
        ceremonies().values.forEach { assertTrue(it!!.isRunning, "nobody fails it; it waits") }
    }

    @Test
    fun `a bare unsigned ritual rumor is dropped, and only signed events in an envelope are read`() {
        setUp()
        val late = network.device(12)
        val from = network.device(21)
        joinAll()
        runBlocking {
            val ceremony = ceremonies().getValue(late.person)!!
            val signed = own(from, ConfederationRitualEvents.HOST_KEYS)
            val room = assertNotNull(late.db.chatRoomDao().findChatRoomById(groups[0]))
            ConfederationRitualManager.processFromRoom(
                late.db, room, Event(signed.id, signed.pubKey, signed.createdAt, signed.kind, signed.tags, signed.content, ""), late.person, late.nsec,
            )
            assertNull(late.db.confederationCeremonyDao().getMessage(ceremony.id, from.person, ConfederationRitualEvents.HOST_KEYS), "a bare rumor is not read")
            deliverTo(late, listOf(signed))
            assertNotNull(late.db.confederationCeremonyDao().getMessage(ceremony.id, from.person, ConfederationRitualEvents.HOST_KEYS), "the signed one in its envelope is")
        }
    }

    @Test
    fun `one person's two different signed dealings are named, with both events`() {
        setUp()
        val liar = notFirstAdmin(1)
        val target = network.device(11)
        joinAll()
        pump(hold = from(liar, ConfederationRitualEvents.DEALINGS), noCarry = setOf(liar))
        val dealing = own(liar, ConfederationRitualEvents.DEALINGS)
        val dealings = ConfederationRitualEvents.decodeDealings(dealing.content)!!
        val other = dealings.mapValues { (_, d) -> d.copy(ciphertexts = d.ciphertexts.dropLast(1) + if (d.ciphertexts.last() == '0') "1" else "0") }
        val second = resigned(dealing, liar, ConfederationRitualEvents.encodeDealings(other))
        // The honest one first: the second, a different dealing from the same author, arrives while the
        // ceremony runs. Altered first, the dealer's own record signature would fail it before anything
        // could compare the two.
        deliverTo(target, listOf(dealing))
        deliverTo(target, listOf(second))
        val ceremony = ceremonies().getValue(target.person)!!
        assertEquals(ConfederationCeremonyStage.FAILED, ceremony.stage)
        assertEquals(liar.person, ceremony.culprit)
        assertTrue(ceremony.failureReason!!.contains("sent two different dealings, both signed"), ceremony.failureReason)
        assertTrue(ceremony.failureReason!!.contains(second.id.take(12)) && ceremony.failureReason!!.contains(dealing.id.take(12)), ceremony.failureReason)
    }

    @Test
    fun `concurrent conflicting dealings always prove equivocation`() {
        setUp()
        val liar = notFirstAdmin(1)
        val target = network.device(11)
        joinAll()
        pump(hold = from(liar, ConfederationRitualEvents.DEALINGS), noCarry = setOf(liar))
        val dealing = own(liar, ConfederationRitualEvents.DEALINGS)
        val dealings = ConfederationRitualEvents.decodeDealings(dealing.content)!!
        val changed = dealings.mapValues { (_, d) ->
            d.copy(ciphertexts = d.ciphertexts.dropLast(1) + if (d.ciphertexts.last() == '0') "1" else "0")
        }
        val second = resigned(dealing, liar, ConfederationRitualEvents.encodeDealings(changed))
        val arrived = CountDownLatch(2)
        ConfederationRitualManager.beforeMessageCommitForTest = {
            arrived.countDown()
            check(arrived.await(30, TimeUnit.SECONDS))
        }
        try {
            runBlocking {
                listOf(dealing, second).map { event ->
                    async(Dispatchers.IO) {
                        ConfederationRitualManager.receiveFromInbox(
                            target.db,
                            groups[network.groupsOf(target).first()],
                            envelope(listOf(event)),
                            target.person,
                            target.nsec,
                        )
                    }
                }.awaitAll()
            }
        } finally {
            ConfederationRitualManager.beforeMessageCommitForTest = null
        }
        val ceremony = ceremonies().getValue(target.person)!!
        assertEquals(ConfederationCeremonyStage.FAILED, ceremony.stage, ceremony.failureReason)
        assertEquals(liar.person, ceremony.culprit)
        assertTrue(ceremony.failureReason!!.contains(dealing.id.take(12)), ceremony.failureReason)
        assertTrue(ceremony.failureReason!!.contains(second.id.take(12)), ceremony.failureReason)
        runBlocking {
            val heard = target.db.confederationCeremonyDao().getCeremonyHeardForSession(ceremony.id)
                .filter { it.pubKey == liar.person && it.kind == ConfederationRitualEvents.DEALINGS }
                .map { it.id }
                .toSet()
            assertEquals(setOf(dealing.id, second.id), heard)
        }
    }

    private fun assertMalformedRound(kind: Int, malformedContent: (Event) -> String) {
        setUp()
        val author = notFirstAdmin(1)
        val target = network.device(12)
        joinAll()
        pump(hold = from(author, kind), noCarry = setOf(author))
        val signed = own(author, kind)
        val malformed = resigned(signed, author, malformedContent(signed))
        deliverTo(target, listOf(malformed))
        val failed = ceremonies().getValue(target.person)!!
        assertEquals(ConfederationCeremonyStage.FAILED, failed.stage, failed.failureReason)
        assertEquals(author.person, failed.culprit)
        assertTrue(failed.failureReason!!.contains("malformed"), failed.failureReason)
        runBlocking {
            assertNull(target.db.confederationCeremonyDao().getMessage(failed.id, author.person, kind))
        }
        deliverTo(target, listOf(malformed))
        assertEquals(failed.failureReason, ceremonies().getValue(target.person)!!.failureReason)
        runBlocking {
            assertEquals(
                1,
                target.db.confederationCeremonyDao().getCeremonyHeardForSession(failed.id).count { it.id == malformed.id },
            )
        }
    }

    @Test
    fun `a short signed host key fails once without protocol persistence`() =
        assertMalformedRound(ConfederationRitualEvents.HOST_KEYS) { event ->
            val decoded = ConfederationRitualEvents.HostKeys.decode(event.content)!!
            val group = decoded.keys.keys.first()
            decoded.copy(keys = decoded.keys + (group to "02")).encode()
        }

    @Test
    fun `a wrong-length signed dealing fails once without protocol persistence`() =
        assertMalformedRound(ConfederationRitualEvents.DEALINGS) { event ->
            val decoded = ConfederationRitualEvents.decodeDealings(event.content)!!
            val group = decoded.keys.first()
            ConfederationRitualEvents.encodeDealings(
                decoded + (group to decoded.getValue(group).copy(record = decoded.getValue(group).record.dropLast(2)))
            )
        }

    @Test
    fun `a wrong-length signed authorization fails once without protocol persistence`() =
        assertMalformedRound(ConfederationRitualEvents.AUTHORIZATIONS) { event ->
            val decoded = ConfederationRitualEvents.Authorizations.decode(event.content)!!
            val group = decoded.values.keys.first()
            decoded.copy(values = decoded.values + (group to "00".repeat(63))).encode()
        }

    @Test
    fun `a non-hex signed acknowledgment fails once without protocol persistence`() =
        assertMalformedRound(ConfederationRitualEvents.ACKNOWLEDGMENTS) { event ->
            val decoded = ConfederationRitualEvents.decodeByGroup(event.content)!!
            val group = decoded.keys.first()
            ConfederationRitualEvents.encodeByGroup(decoded + (group to "not hex"))
        }

    // ---- docs/confederation-dkg-inboxes.md, Phases 1 and 5: no room, pinned and flipped -----------

    /** Phase 1 pinned the opposite: one gift wrap p-tagged to every other person, in the room of the people. */
    @Test
    fun `a ceremony message leaves as an envelope in each seat group's room, p-tagged to nobody, and no NIP-17 room is made`() {
        setUp()
        val first = network.device(11)
        runBlocking { network.join(first) }
        runBlocking {
            val written = first.db.marmotInnerEventDao().getByChatRoomAndKinds(groups[0], listOf(ConfederationRitualEvents.CARRIED))
                .flatMap { network.carriedIn(it.content) }
            val hostKeys = written.single { it.pubKey == first.person && it.kind == ConfederationRitualEvents.HOST_KEYS }
            assertTrue(hostKeys.tags.none { it[0] == "p" }, "addressed to nobody: it goes to the groups")
        }
        assertNoCeremonyRoom()
    }

    /** Phase 1 pinned the opposite: a ceremony row could not exist without its room. */
    @Test
    fun `a ceremony is stored with no room at all`() {
        setUp()
        runBlocking {
            val device = network.device(11)
            val stray = ConfederationCeremony(id = "ce".repeat(32), proposalId = network.proposalId, userPublicKey = device.person, basisJson = "{}")
            device.db.confederationCeremonyDao().upsert(stray)
            assertNotNull(device.db.confederationCeremonyDao().getCeremony(stray.id))
        }
    }

    // ---- docs/confederation-dkg-inboxes.md, Phases 4 and 5: the groups' rooms and inboxes -----------

    /** Phase 1 pinned the opposite: the bridge carried nothing for a proposal. */
    @Test
    fun `the bridge carries a running ceremony's messages, by its proposal, before anyone joins`() {
        setUp()
        runBlocking {
            val admin = network.device(11)
            val signed = NostrSignerSync(KeyPair(admin.nsec)).sign<Event>(
                Clock.System.now().epochSeconds, ConfederationRitualEvents.HOST_KEYS,
                arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)), "{}",
            )
            ConfederationBridge.heardInRoom(admin.db, groups[0], ConfederationBridge.CarryScope.Ceremony(network.proposalId), listOf(signed), admin.person)
            assertEquals(1, ConfederationBridge.sweep(admin.db, admin.person, admin.nsec, Clock.System.now() + 10.minutes))
            val wraps = admin.db.groupInboxDao().observeUnpublished().first()
            assertEquals(groups.size, wraps.size, "a wrap to each member group's inbox")
            assertEquals(groups.toSet(), wraps.map { it.recipientPublicKey }.toSet())
            assertTrue(wraps.all { network.carriedIn(Event.fromJson(it.eventJson)).single().id == signed.id })
            assertNull(ceremonies().getValue(admin.person), "nobody joined: the carrier needs only the statements")
        }
    }

    @Test
    fun `a pre-basis room message is heard and carried after the last acceptance, but an early outsider is not`() {
        setUp(statementsFor = { device ->
            if (device.person == network.npub(12)) network.everyStatement().dropLast(1) else network.everyStatement()
        })
        val carrier = network.device(12)
        val author = network.device(11)
        runBlocking { network.join(author) }
        val early = own(author, ConfederationRitualEvents.HOST_KEYS)
        val outsiderKey = ConfederationStatementFixture.key(99)
        val outsider = NostrSignerSync(KeyPair(outsiderKey.value.toByteArray())).sign<Event>(
            early.createdAt, ConfederationRitualEvents.FAILURE, early.tags, "an early stranger",
        )
        runBlocking {
            val room = assertNotNull(carrier.db.chatRoomDao().findChatRoomById(groups[0]))
            ConfederationRitualManager.processFromRoom(carrier.db, room, envelope(listOf(early, outsider)), carrier.person, carrier.nsec)
            val dao = carrier.db.confederationCeremonyDao()
            assertTrue(dao.getCeremonyHeardForProposal(network.proposalId).map { it.id }.containsAll(listOf(early.id, outsider.id)))
            listOf(early, outsider).forEach { event ->
                val pending = assertNotNull(dao.getCarry(event.id, groups[0], ConfederationCarry.OUT))
                assertNull(pending.doneAt)
                assertEquals(ConfederationCarry.CEREMONY, pending.scope)
                assertEquals(network.proposalId, pending.confederationId)
            }
            assertEquals(0, ConfederationBridge.sweep(carrier.db, carrier.person, carrier.nsec, Clock.System.now() + 10.minutes))
            assertEquals(emptyList(), carrier.db.groupInboxDao().getPublicationsForRoom(groups[0]))

            ConfederationStatementFixture.file(carrier.db, network.groupKeys[2], network.acceptances[1])
            network.join(carrier)
            assertNull(dao.getCeremonyHeard(outsider.id), "replaying with a roster forgets the early outsider")
            assertNotNull(dao.getCeremonyHeard(early.id))
            assertEquals(1, ConfederationBridge.sweep(carrier.db, carrier.person, carrier.nsec, Clock.System.now() + 10.minutes))
            val publications = carrier.db.groupInboxDao().getPublicationsForRoom(groups[0])
            assertEquals(groups.size, publications.size)
            val crossed = publications.flatMap { network.carriedIn(Event.fromJson(it.eventJson)) }
            assertTrue(crossed.any { it.id == early.id })
            assertTrue(crossed.none { it.id == outsider.id })
            assertNull(dao.getCarry(outsider.id, groups[0], ConfederationCarry.OUT))
            assertNotNull(dao.getCarry(early.id, groups[0], ConfederationCarry.OUT)?.doneAt)
        }
        joinAll()
        pump()
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    @Test
    fun `a missing recipient defers the whole carry and retry queues every inbox once`() {
        setUp(withoutInbox = setOf(1))
        val admin = network.device(11)
        val signed = NostrSignerSync(KeyPair(admin.nsec)).sign<Event>(
            Clock.System.now().epochSeconds, ConfederationRitualEvents.HOST_KEYS,
            arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)), "{}",
        )
        runBlocking {
            ConfederationBridge.heardInRoom(admin.db, groups[0], ConfederationBridge.CarryScope.Ceremony(network.proposalId), listOf(signed), admin.person)
            val later = Clock.System.now() + 10.minutes
            assertEquals(0, ConfederationBridge.sweep(admin.db, admin.person, admin.nsec, later))
            assertEquals(emptyList(), admin.db.groupInboxDao().getPublicationsForRoom(groups[0]))
            assertNull(admin.db.confederationCeremonyDao().getCarry(signed.id, groups[0], ConfederationCarry.OUT)?.doneAt)

            network.withGroupRooms()
            assertEquals(1, ConfederationBridge.sweep(admin.db, admin.person, admin.nsec, later))
            val publications = admin.db.groupInboxDao().getPublicationsForRoom(groups[0])
            assertEquals(groups.toSet(), publications.map { it.recipientPublicKey }.toSet())
            assertEquals(groups.size, publications.size)
            assertNotNull(admin.db.confederationCeremonyDao().getCarry(signed.id, groups[0], ConfederationCarry.OUT)?.doneAt)
            assertEquals(0, ConfederationBridge.sweep(admin.db, admin.person, admin.nsec, later))
            assertEquals(publications.map { it.eventId }.toSet(), admin.db.groupInboxDao().getPublicationsForRoom(groups[0]).map { it.eventId }.toSet())
        }
    }

    /** Phase 1 pinned the opposite: one envelope a group, whatever its bytes. */
    @Test
    fun `the bridge fills envelopes to the byte budget, and a large round goes in several`() {
        val confederation = formedFromSnapshot()
        runBlocking {
            val admin = network.device(11)
            val events = (0 until 40).map { n ->
                NostrSignerSync(KeyPair(admin.nsec)).sign<Event>(
                    Clock.System.now().epochSeconds + n, mobi.giza.compose.nostr.confederation.ConfederationSigningEvents.NONCES,
                    arrayOf(mobi.giza.compose.nostr.confederation.ConfederationSigningEvents.confederationTag(confederation.id)), "x".repeat(2_000),
                )
            }
            ConfederationBridge.heardInRoom(admin.db, groups[0], ConfederationBridge.CarryScope.Signing(confederation.id), events, admin.person)
            val envelopes = ConfederationBridge.sweep(admin.db, admin.person, admin.nsec, Clock.System.now() + 10.minutes)
            assertEquals(4, envelopes, "forty events of 2.4 KB in envelopes of at most 26,000 bytes")
            val wraps = admin.db.groupInboxDao().observeUnpublished().first().map { Event.fromJson(it.eventJson) }
            assertEquals(envelopes * groups.size, wraps.size)
            wraps.forEach { assertTrue(it.toJson().length <= 65_536, "every wrap under a relay's 64 KiB: ${it.toJson().length}") }
            val crossed = wraps.filter { it.tags.any { t -> t[0] == "p" && t[1] == groups[1] } }.flatMap { network.carriedIn(it) }
            assertEquals(events.map { it.id }, crossed.map { it.id }, "every event once, in order")
        }
    }

    @Test
    fun `each group's part is carried by its first admin, and nobody else`() {
        setUp()
        joinAll()
        pump()
        val all = ceremonies()
        all.forEach { (person, ceremony) -> assertEquals(ConfederationCeremonyStage.COMPLETE, ceremony?.stage, "${person.take(6)}: ${ceremony?.failureReason}") }
        runBlocking {
            groups.forEachIndexed { i, group ->
                carriers(i).forEachIndexed { place, device ->
                    val carried = device.db.groupInboxDao().getPublicationsForRoom(group)
                    if (place == 0) assertTrue(carried.isNotEmpty(), "${network.names[i]}'s first admin carried its part")
                    else assertEquals(emptyList(), carried, "${network.names[i]}'s other admins carried nothing")
                }
            }
        }
    }

    @Test
    fun `with a group's first admin not carrying, nothing of that group crosses until the next admin's turn`() {
        setUp()
        val away = carriers(0)[0]
        joinAll()
        pump(noCarry = setOf(away))
        val agora = network.admins(0).map(network::npub).toSet()
        ceremonies().filterKeys { it !in agora }.values.forEach {
            assertEquals(ConfederationCeremonyStage.COLLECTING_HOST_KEYS, it?.stage, "Agora's host keys have not crossed: ${it?.failureReason}")
        }
        ceremonies().values.forEach { assertTrue(it!!.isRunning) }

        pump(at = Clock.System.now() + 10.minutes, noCarry = setOf(away))
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
        runBlocking {
            assertEquals(emptyList(), away.db.groupInboxDao().getPublicationsForRoom(groups[0]), "the first admin carried nothing")
            assertTrue(carriers(0).drop(1).any { it.db.groupInboxDao().getPublicationsForRoom(groups[0]).isNotEmpty() }, "the others did, at their turns")
        }
    }

    @Test
    fun `with two of a group's admins never carrying, the last carries everyone's at its turn`() {
        setUp()
        val (first, second, third) = carriers(0)
        joinAll()
        pump(at = Clock.System.now() + 10.minutes, noCarry = setOf(first, second))
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
        runBlocking {
            assertTrue(third.db.groupInboxDao().getPublicationsForRoom(groups[0]).isNotEmpty())
            listOf(first, second).forEach { assertEquals(emptyList(), it.db.groupInboxDao().getPublicationsForRoom(groups[0])) }
        }
    }

    @Test
    fun `a seat whose device holds no inbox key for its group cannot join, and is told why`() {
        setUp()
        val device = network.device(12)
        runBlocking { device.db.inboxKeyDao().wipeKeys(groups[0], device.person, Clock.System.now()) }
        val refused = kotlin.test.assertFailsWith<IllegalStateException> { runBlocking { network.join(device) } }
        assertTrue(refused.message!!.contains("Set up Agora's inbox first"), refused.message)
    }

    @Test
    fun `a group's dealings round larger than an envelope is split, and the key forms`() {
        setUp(listOf((10..20).toList(), listOf(21, 22, 23), listOf(31, 32, 33)))
        assertEquals(17, devices.size)
        joinAll()
        pump()
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
        runBlocking {
            // Four rounds, a wrap to each of three inboxes for each envelope: more than twelve is a split.
            val first = carriers(0)[0]
            val wraps = first.db.groupInboxDao().getPublicationsForRoom(groups[0])
            assertTrue(wraps.size > 4 * groups.size, "${wraps.size} wraps for Agora's four rounds")
            val dealingsWrapsToSelf = wraps
                .map { Event.fromJson(it.eventJson) }
                .filter { it.tags.any { t -> t[0] == "p" && t[1] == groups[0] } }
                .count { wrap -> network.carriedIn(wrap).any { it.kind == ConfederationRitualEvents.DEALINGS } }
            assertTrue(dealingsWrapsToSelf > 1, "Agora's dealings round should split across multiple envelopes: $dealingsWrapsToSelf")
            wraps.forEach { assertTrue(it.eventJson.length <= 65_536, "every wrap under 64 KiB: ${it.eventJson.length}") }
        }
    }

    @Test
    fun `a roster whose largest message cannot fit an envelope is refused before anyone deals`() = runBlocking<Unit> {
        // Twelve groups of ten, a person seated in three of them: three dealings at 120 roles.
        val db = mobi.giza.compose.database.builder.getRoomDatabase(androidx.room3.Room.inMemoryDatabaseBuilder<mobi.giza.compose.database.GizaDatabase>())
        try {
            val keys = (1..12).map { ConfederationStatementFixture.key(it) }
            val npubs = keys.map(ConfederationStatementFixture::npub)
            fun admin(n: Int) = PrivateKey(ByteArray(32).also { it[0] = 0x7a; it[30] = (n shr 8).toByte(); it[31] = n.toByte() }).publicKey().xOnly().value.toHex()
            val shared = admin(999)
            val lists = (0 until 12).map { g -> (0 until 10).map { admin(g * 10 + it + 1) }.let { if (g < 3) it.drop(1) + shared else it } }
            val now = Clock.System.now().epochSeconds
            val proposal = ConfederationStatementFixture.proposal(keys[0], npubs, lists[0], threshold = 7, innerThreshold = 6, createdAt = now - 10, expiresAt = now + 1000)
            ConfederationStatementFixture.file(db, keys[0], proposal)
            keys.drop(1).forEachIndexed { i, key ->
                ConfederationStatementFixture.file(db, key, ConfederationStatementFixture.acceptance(key, proposal, lists[i + 1], threshold = 6, createdAt = now - 5))
            }
            val refused = assertIs<fr.acinq.bitcoin.utils.Either.Left<String>>(ConfederationRitualManager.joinable(db, proposal.id, admin(5)))
            assertTrue(refused.value.contains("too many admins"), refused.value)
            assertTrue(refused.value.contains("sits in 3 of its groups"), refused.value)
        } finally {
            db.close()
        }
    }

    // ---- docs/confederation-dkg-inboxes.md, Phase 6: where a person sees it -----------------------

    @Test
    fun `the ceremony's lines are in each of a person's groups' rooms, each naming the proposal it opens`() {
        setUp(listOf(listOf(11, 12, 13), listOf(11, 22, 23), listOf(31, 32, 33)))
        joinAll()
        pump()
        runBlocking {
            val shared = network.device(11)
            listOf(groups[0], groups[1]).forEach { group ->
                val lines = shared.db.chatMessageDao().getChatMessagesByChatRoomId(group).map { it.chatMessage }
                    .filter { it.messageType in mobi.giza.compose.database.model.ChatMessage.CONFEDERATION_CEREMONY_TYPES }
                assertEquals(
                    setOf(mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_CEREMONY_STARTED, mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE),
                    lines.map { it.messageType }.toSet(),
                    "started and finished, in ${group.take(6)}",
                )
                lines.forEach { assertEquals(network.proposalId, it.frostSigningSessionId, "the line opens the ceremony by its proposal") }
            }
            assertEquals(
                emptyList(),
                shared.db.chatMessageDao().getChatMessagesByChatRoomId(groups[2]).filter { it.chatMessage.messageType in mobi.giza.compose.database.model.ChatMessage.CONFEDERATION_CEREMONY_TYPES },
                "nothing in a room this device does not hold a seat for",
            )
        }
    }

    // ---- docs/confederation-room-removal.md, Phase 7: no room of its own -------------------------

    private fun formed(): mobi.giza.compose.database.model.Confederation {
        setUp()
        joinAll()
        pump()
        return runBlocking { assertNotNull(network.device(11).db.confederationCeremonyDao().getConfederationForProposal(network.proposalId)) }
    }

    private fun formedFromSnapshot(): mobi.giza.compose.database.model.Confederation = runBlocking {
        people = ConfederationPeople(DEFAULT_ADMINS)
        network.restoreFormed(formedSnapshot)
        formedSnapshot.confederations.getValue(network.device(11).person)
    }

    /** Every member's key package on [device], as it would have synced them. */
    private fun keyPackagesOn(device: ConfederationPeople.Device) = runBlocking {
        devices.values.filter { it !== device }.forEach { peer ->
            val bundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair(privKey = peer.nsec)))
            device.db.marmotKeyPackageDao().upsert(
                MarmotKeyPackage(
                    id = peer.person.take(60) + "0000",
                    publicKey = peer.person,
                    tlsEncodedMarmotKeyPackage = bundle.keyPackage.toTlsBytes(),
                    profile = MarmotProfile.CURRENT.wireName,
                )
            )
        }
    }

    private fun repository(device: ConfederationPeople.Device) = DatabaseChatRepository(device.db, CoroutineScope(Dispatchers.IO))

    @Test
    fun `a formed confederation has no room on any device`() {
        val confederation = formed()
        devices.values.forEach { device ->
            assertNull(runBlocking { device.db.chatRoomDao().findChatRoomById(confederation.id) }, "${device.person.take(6)} holds no room under its id")
        }
    }

    @Test
    fun `nothing makes a group under a confederation's id, and its id is known as a confederation's`() {
        val confederation = formedFromSnapshot()
        val host = devices.values.first()
        keyPackagesOn(host)
        val outcome = runBlocking {
            MarmotGroupCreation.create(
                host.db, repository(host), confederation.id, "Atlas", "A confederation's room", devices.keys, null,
                host.person, KeyPair(privKey = host.nsec), keyPackageLookupTimeout = 500L,
            )
        }
        assertIs<MarmotGroupCreation.Outcome.Failed>(outcome, "a confederation has no room of its own")
        assertNull(runBlocking { host.db.chatRoomDao().findChatRoomById(confederation.id) })
        assertTrue(runBlocking { ConfederationFormation.isConfederation(host.db, confederation.id) }, "by its record: what a welcome to it is refused on")
        assertFalse(runBlocking { ConfederationFormation.isConfederation(host.db, groups[0]) }, "a member group is no confederation")
    }
    // ---- joining on its own (docs/confederation-auto-join.md) ------------------------------

    /** What [ConfederationRitualManager.observeAndJoin] does on each pass, on [device]: the proposals it joined. */
    private fun joinOnItsOwn(device: ConfederationPeople.Device): List<HexKey> = runBlocking {
        ConfederationRitualManager.joinOnItsOwn(device.db, device.person, device.nsec).map { it.proposalId }
    }

    @Test
    fun `every admin's device joins on its own once every group has accepted, and the key forms`() {
        setUp()
        devices.values.forEach { assertEquals(listOf(network.proposalId), joinOnItsOwn(it), "on ${it.person.take(6)}") }
        pump()
        ceremonies().values.forEach {
            assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason)
            assertEquals(1, it?.attempt)
        }
        devices.values.forEach { assertEquals(emptyList(), joinOnItsOwn(it), "a finished ceremony is not joined again") }
    }

    @Test
    fun `a device joins on its own only once it holds every acceptance`() {
        val late = 32
        setUp(statementsFor = { device -> if (device.person == network.npub(late)) network.everyStatement().take(2) else network.everyStatement() })
        assertEquals(emptyList(), joinOnItsOwn(network.device(late)))
        assertNull(ceremonies()[npub(late)], "nothing is made")
    }

    @Test
    fun `a device does not join on its own where it cannot join at all`() {
        setUp()
        val polisMember = network.device(22)
        RoomAdmins.override = { id ->
            if (id == groups[1]) RoomAdmins(setOf(21, 22, 23, 24).map { npub(it) }.toSet(), governed = false) else null
        }
        assertEquals(emptyList(), joinOnItsOwn(polisMember))
        assertNull(ceremonies()[polisMember.person])
    }

    @Test
    fun `a failed attempt is never tried again on its own, but a retry somebody starts is followed`() {
        setUp()
        devices.values.forEach { joinOnItsOwn(it) }
        runBlocking { ConfederationRitualManager.abandon(network.device(11).db, ceremonies().getValue(npub(11))!!.id, network.device(11).nsec) }
        pump()
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.FAILED, it?.stage) }

        devices.values.forEach { assertEquals(emptyList(), joinOnItsOwn(it), "nobody pressed Try again, so nothing starts on ${it.person.take(6)}") }

        // One person presses Try again; everybody else's device follows once their 30381 arrives.
        val retrier = network.device(21)
        runBlocking { network.join(retrier) }
        pump()
        devices.values.filter { it != retrier }.forEach { assertEquals(listOf(network.proposalId), joinOnItsOwn(it), "on ${it.person.take(6)}") }
        pump()
        ceremonies().values.forEach {
            assertEquals(2, it?.attempt)
            assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason)
        }
    }

    @Test
    fun `a tap and the device's own join at the same moment send one host-key message, and the key forms`() {
        setUp()
        val both = network.device(11)
        runBlocking {
            listOf(
                async(Dispatchers.Default) { network.join(both) },
                async(Dispatchers.Default) { ConfederationRitualManager.joinOnItsOwn(both.db, both.person, both.nsec) },
            ).awaitAll()
        }
        assertEquals(
            1,
            runBlocking { both.db.confederationCeremonyDao().getCeremonyHeardForProposal(network.proposalId) }
                .count { it.pubKey == both.person && it.kind == ConfederationRitualEvents.HOST_KEYS },
        )
        devices.values.filter { it != both }.forEach { joinOnItsOwn(it) }
        pump()
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    @Test
    fun `a crash after COMPLETE recovers formation and its lines once`() {
        setUp()
        val target = network.device(11)
        var crashed = false
        ConfederationRitualManager.afterCompletionCommitForTest = { ceremony ->
            if (!crashed && ceremony.userPublicKey == target.person) {
                crashed = true
                throw IllegalStateException("death after COMPLETE")
            }
        }
        joinAll()
        runCatching { pump() }
        assertTrue(crashed)
        val completed = runBlocking { target.db.confederationCeremonyDao().getLatestForProposal(network.proposalId) }!!
        assertEquals(ConfederationCeremonyStage.COMPLETE, completed.stage)
        assertNotNull(completed.recoveryPackages)
        assertNull(runBlocking { target.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId) })
        val envelopesBefore = runBlocking { groups.sumOf { group -> target.db.marmotInnerEventDao().getByChatRoomAndKinds(group, listOf(ConfederationRitualEvents.CARRIED)).size } }

        repeat(2) { runBlocking { ConfederationRitualManager.resumeCompleted(target.db, target.person) } }

        val formed = runBlocking { assertNotNull(target.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId)) }
        assertTrue(ConfederationFormation.verifies(formed))
        groups.forEach { group ->
            assertTrue(runBlocking { target.db.confederationCeremonyDao().getConfederationIdsOfGroup(group).contains(formed.id) })
        }
        network.groupsOf(target).map { groups[it] }.forEach { group ->
            val lines = runBlocking { target.db.chatMessageDao().getChatMessagesByChatRoomId(group).map { it.chatMessage } }
            assertEquals(1, lines.count { it.messageType == ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE })
            assertEquals(1, lines.count { it.messageType == ChatMessage.TYPE_CONFEDERATION_FORMED })
        }
        assertEquals(envelopesBefore, runBlocking { groups.sumOf { group -> target.db.marmotInnerEventDao().getByChatRoomAndKinds(group, listOf(ConfederationRitualEvents.CARRIED)).size } })
    }

    @Test
    fun `a failure during formation rolls its writes back and COMPLETE remains retryable`() {
        setUp()
        val target = network.device(11)
        ConfederationFormation.afterConfederationWriteForTest = { ceremony ->
            if (ceremony.userPublicKey == target.person) throw IllegalStateException("formation write failed")
        }
        joinAll()
        runCatching { pump() }
        val completed = runBlocking { target.db.confederationCeremonyDao().getLatestForProposal(network.proposalId) }!!
        assertEquals(ConfederationCeremonyStage.COMPLETE, completed.stage)
        assertNull(runBlocking { target.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId) })
        assertTrue(runBlocking { target.db.chatMessageDao().getChatMessagesByChatRoomId(groups[0]).none { it.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE } })

        ConfederationFormation.afterConfederationWriteForTest = null
        repeat(2) { runBlocking { ConfederationRitualManager.resumeCompleted(target.db, target.person) } }

        assertNotNull(runBlocking { target.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId) })
        assertEquals(1, runBlocking { target.db.chatMessageDao().getChatMessagesByChatRoomId(groups[0]).count { it.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE } })
    }

    @Test
    fun `a failure write rolls back as one transaction and abandon retries once`() {
        setUp()
        val target = network.device(11)
        runBlocking { network.join(target) }
        val running = runBlocking { target.db.confederationCeremonyDao().getLatestForProposal(network.proposalId) }!!
        assertNotNull(running.dealerSeeds)
        ConfederationRitualManager.afterFailurePersistForTest = { throw IllegalStateException("death after failure queue") }
        kotlin.test.assertFailsWith<IllegalStateException> {
            runBlocking { ConfederationRitualManager.abandon(target.db, running.id, target.nsec) }
        }
        assertTrue(runBlocking { target.db.confederationCeremonyDao().getCeremony(running.id)!!.isRunning })
        assertNotNull(runBlocking { target.db.confederationCeremonyDao().getCeremony(running.id)!!.dealerSeeds })
        assertTrue(runBlocking { target.db.confederationCeremonyDao().getCeremonyHeardForSession(running.id).none { it.kind == ConfederationRitualEvents.FAILURE } })
        assertTrue(runBlocking { target.db.chatMessageDao().getChatMessagesByChatRoomId(groups[0]).none { it.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_CEREMONY_FAILED } })

        ConfederationRitualManager.afterFailurePersistForTest = null
        repeat(2) { runBlocking { ConfederationRitualManager.abandon(target.db, running.id, target.nsec) } }
        val failed = runBlocking { target.db.confederationCeremonyDao().getCeremony(running.id) }!!
        assertEquals(ConfederationCeremonyStage.FAILED, failed.stage)
        assertNull(failed.dealerSeeds)
        assertNull(failed.recoveryNonces)
        assertEquals(1, runBlocking { target.db.confederationCeremonyDao().getCeremonyHeardForSession(running.id).count { it.kind == ConfederationRitualEvents.FAILURE } })
        assertEquals(1, runBlocking { target.db.chatMessageDao().getChatMessagesByChatRoomId(groups[0]).count { it.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_CEREMONY_FAILED } })
        assertEquals(1, runBlocking {
            target.db.marmotInnerEventDao().getByChatRoomAndKinds(groups[0], listOf(ConfederationRitualEvents.CARRIED))
                .flatMap { network.carriedIn(it.content) }.count { it.kind == ConfederationRitualEvents.FAILURE }
        })
    }

    @Test
    fun `an abandon committed at the completion boundary wins without completion effects`() {
        setUp()
        val target = network.device(11)
        ConfederationRitualManager.beforeCompleteCommitForTest = { ceremony ->
            if (ceremony.userPublicKey == target.person) {
                ConfederationRitualManager.abandon(target.db, ceremony.id, target.nsec)
            }
        }
        joinAll()
        pump()
        val failed = runBlocking { target.db.confederationCeremonyDao().getLatestForProposal(network.proposalId) }!!
        assertEquals(ConfederationCeremonyStage.FAILED, failed.stage)
        assertNull(runBlocking { target.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId) })
        assertTrue(runBlocking { target.db.chatMessageDao().getChatMessagesByChatRoomId(groups[0]).none { it.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE } })
        assertEquals(1, runBlocking { target.db.confederationCeremonyDao().getCeremonyHeardForSession(failed.id).count { it.kind == ConfederationRitualEvents.FAILURE } })
    }

    private companion object {
        val DEFAULT_ADMINS = listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33))

        val formedSnapshot: ConfederationPeople.FormedSnapshot by lazy {
            runBlocking {
                val seed = ConfederationPeople(DEFAULT_ADMINS)
                try {
                    seed.setUp()
                    seed.joinAll()
                    seed.pumpGroups()
                    seed.captureFormedSnapshot()
                } finally {
                    seed.close()
                }
            }
        }
    }
}
