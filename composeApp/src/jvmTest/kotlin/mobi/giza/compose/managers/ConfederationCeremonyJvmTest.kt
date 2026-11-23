package mobi.giza.compose.managers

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
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyStage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder

/**
 * A confederation's key ceremony across devices, one person to a device, with nobody coordinating
 * it (docs/confederation.md, Phase 11, and docs/confederation-without-coordinator.md, Phase 7):
 * every admin joins on their own once their device holds every group's statement, gift wraps are
 * ferried between devices, every round is run by `ConfederationDkg` on the device of the role it
 * belongs to -- the broadcast included -- and at the end the same key on every device, a key that
 * signs as the confederation's room once each device's recovery package is opened into its share.
 */
class ConfederationCeremonyJvmTest {
    private var people: ConfederationPeople? = null
    private val network get() = people!!

    @AfterTest
    fun close() {
        people?.close()
    }

    private fun secret(n: Int) = network.secret(n)
    private fun npub(n: Int) = network.npub(n)
    private val groups get() = network.groups
    private val devices get() = network.devices

    private fun setUp(
        adminsByGroup: List<List<Int>> = listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)),
        statementsFor: ((ConfederationPeople.Device) -> List<Pair<PrivateKey, Event>>)? = null,
    ) = runBlocking {
        people = ConfederationPeople(adminsByGroup)
        if (statementsFor == null) network.setUp() else network.setUp(statementsFor)
    }

    private fun pump(tamper: (ConfederationPeople.Device, ConfederationPeople.Device, mobi.giza.compose.database.model.GiftWrapPayload) -> mobi.giza.compose.database.model.GiftWrapPayload? = { _, _, it -> it }) =
        runBlocking { network.pump(tamper) }

    private fun joinAll(except: Set<HexKey> = emptySet()) = runBlocking { network.joinAll(except) }

    /** The signed events an envelope carries. */
    private fun carried(payload: mobi.giza.compose.database.model.GiftWrapPayload): List<Event> =
        ConfederationRitualEvents.decodeCarried(payload.content).orEmpty()

    /** [payload] carrying [events] instead. */
    private fun carrying(payload: mobi.giza.compose.database.model.GiftWrapPayload, events: List<Event>) =
        payload.copy(content = ConfederationRitualEvents.encodeCarried(events))

    /** [event] with [content], signed again by [by]: what its author could send, and no one else. */
    private fun resigned(event: Event, by: ConfederationPeople.Device, content: String): Event =
        NostrSignerSync(KeyPair(by.nsec)).sign(event.createdAt, event.kind, event.tags, content)

    /** [payload] as the inbound path hands it over. */
    private fun asEvent(payload: mobi.giza.compose.database.model.GiftWrapPayload) =
        Event(payload.id, payload.publicKey, payload.createdAt.epochSeconds, payload.kind, payload.tags, payload.content, "")

    private fun ceremonies() = runBlocking { network.ceremonies() }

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

    @Test
    fun `three groups of three make one key, the same on every device, that signs as the room`() {
        setUp()
        val agoraAdmin = network.device(12)
        runBlocking {
            agoraAdmin.db.chatRoomDao().upsert(
                mobi.giza.compose.database.model.ChatRoom(id = groups[0], userPublicKey = agoraAdmin.person, subject = "&Agora", description = null, mlsGroupState = "00")
            )
        }
        joinAll()
        pump()

        val all = ceremonies()
        all.forEach { (person, ceremony) -> assertEquals(ConfederationCeremonyStage.COMPLETE, ceremony?.stage, "${person.take(6)}: ${ceremony?.failureReason}") }
        assertEquals(1, all.values.map { it!!.id }.toSet().size, "one ceremony id, derived on every device")
        assertEquals(1, all.values.map { it!!.chatRoomId }.toSet().size, "one room, whoever made it")
        assertEquals(1, all.values.map { it!!.confederationPublicKey }.toSet().size, "one key, everywhere")
        assertEquals(1, all.values.map { it!!.genesis }.toSet().size, "one certified genesis, assembled on each device")
        all.values.forEach { assertNull(it!!.dealerSeeds, "dealer seeds erased once dealt") }

        // Phase 12: every device files the same confederation, certified, under the room its key derives.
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
                val kinds = device.db.giftWrapPayloadDao().getByChatRoomAndKinds(device.room.chatRoom.id, listOf(30380, 30383))
                assertEquals(emptyList(), kinds.map { it.kind }, "on ${device.person.take(6)}")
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
    fun `a member who has not joined finds the ceremony from the room the others' messages made, and can join from it`() {
        setUp()
        val late = network.device(32)
        joinAll(except = setOf(late.person))
        pump()
        runBlocking {
            assertNull(ceremonies()[late.person], "nothing is made on a device until its owner joins")
            val link = assertNotNull(repository(late).keyCeremonyOfRoom(late.room.chatRoom.id), "the room says what it is for")
            assertEquals(network.proposalId, link.proposalId)
            assertFalse(link.joined)
            assertNull(repository(late).keyCeremonyOfRoom(groups[0]), "a room with no ceremony messages carries none")

            val plan = assertIs<fr.acinq.bitcoin.utils.Either.Right<ConfederationRosterBuilder.Plan>>(
                ConfederationRitualManager.joinable(late.db, network.proposalId, late.person)
            ).value
            assertTrue(late.person in plan.people)
            assertIs<fr.acinq.bitcoin.utils.Either.Left<String>>(
                ConfederationRitualManager.joinable(late.db, network.proposalId, ConfederationStatementFixture.npub(99)),
                "someone who holds no role is not offered the join",
            )

            network.join(late)
            assertTrue(repository(late).keyCeremonyOfRoom(late.room.chatRoom.id)!!.joined)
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
        joinAll()
        val liar = npub(22)
        // The liar signs, for everybody else, an authorization naming a broadcast nobody computed.
        pump { from, _, payload ->
            val event = carried(payload).singleOrNull()
            if (from.person != liar || event?.kind != ConfederationRitualEvents.AUTHORIZATIONS) return@pump payload
            val sent = ConfederationRitualEvents.Authorizations.decode(event.content)!!
            carrying(payload, listOf(resigned(event, from, sent.copy(broadcast = "00".repeat(32)).encode())))
        }
        val others = ceremonies().filterKeys { it != liar }.values.map { it!! }
        others.forEach { assertEquals(ConfederationCeremonyStage.FAILED, it.stage) }
        assertTrue(others.any { it.failureReason!!.contains("received different dealings than this device did") }, others.map { it.failureReason }.toString())
    }

    @Test
    fun `a device whose group's admins changed since it accepted cannot join`() {
        setUp()
        val polisMember = network.device(22)
        runBlocking {
            polisMember.db.chatRoomDao().upsert(
                mobi.giza.compose.database.model.ChatRoom(id = groups[1], userPublicKey = polisMember.person, subject = "&Polis", description = null, mlsGroupState = "00")
            )
        }
        RoomAdmins.override = { id ->
            if (id == groups[1]) RoomAdmins(setOf(21, 22, 23, 24).map { npub(it) }.toSet(), governed = false) else null
        }
        val refused = kotlin.test.assertFailsWith<IllegalStateException> { runBlocking { network.join(polisMember) } }
        assertTrue(refused.message!!.contains("have changed since it accepted"), refused.message)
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
        runBlocking {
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
            val envelope = Event(
                "ab".repeat(32), ConfederationStatementFixture.npub(99), failure.createdAt, ConfederationRitualEvents.CARRIED,
                arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)), ConfederationRitualEvents.encodeCarried(listOf(failure)), "",
            )
            ConfederationRitualManager.process(target.db, target.room, envelope, target.person, target.nsec)
        }
        pump()
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    // ---- docs/confederation-dkg-inboxes.md, Phase 3: every message signed --------------------------

    @Test
    fun `a message whose content was changed after it was signed is dropped, and the ceremony waits on its author`() {
        setUp()
        joinAll()
        val target = network.device(12)
        val author = network.device(21)
        pump { from, to, payload ->
            val event = carried(payload).singleOrNull()
            if (from !== author || to !== target || event?.kind != ConfederationRitualEvents.HOST_KEYS) return@pump payload
            val changed = Event(event.id, event.pubKey, event.createdAt, event.kind, event.tags, event.content.replace("\"seed\"", "\"seed\" "), event.sig)
            carrying(payload, listOf(changed))
        }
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
        joinAll(except = setOf(npub(12)))
        runBlocking {
            val late = network.device(12)
            network.join(late)
            val from = network.device(21)
            val envelope = from.db.giftWrapPayloadDao().getByChatRoomAndKinds(from.room.chatRoom.id, listOf(ConfederationRitualEvents.CARRIED))
                .first { it.publicKey == from.person && carried(it).single().kind == ConfederationRitualEvents.HOST_KEYS }
            val inside = carried(envelope).single()
            ConfederationRitualManager.process(
                late.db, late.room, Event(inside.id, inside.pubKey, inside.createdAt, inside.kind, inside.tags, inside.content, ""), late.person, late.nsec,
            )
            val ceremony = ceremonies().getValue(late.person)!!
            assertNull(late.db.confederationCeremonyDao().getMessage(ceremony.id, from.person, ConfederationRitualEvents.HOST_KEYS), "a bare rumor is not read")

            ConfederationRitualManager.process(late.db, late.room, asEvent(envelope), late.person, late.nsec)
            assertNotNull(late.db.confederationCeremonyDao().getMessage(ceremony.id, from.person, ConfederationRitualEvents.HOST_KEYS), "the signed one in its envelope is")
        }
    }

    @Test
    fun `one person's two different signed dealings are named, with both events`() {
        setUp()
        joinAll()
        val liar = network.device(22)
        val target = network.device(11)
        var held: mobi.giza.compose.database.model.GiftWrapPayload? = null
        pump { from, to, payload ->
            if (from !== liar || to !== target || carried(payload).singleOrNull()?.kind != ConfederationRitualEvents.DEALINGS) return@pump payload
            held = payload
            null
        }
        runBlocking {
            val original = assertNotNull(held)
            val dealing = carried(original).single()
            val dealings = ConfederationRitualEvents.decodeDealings(dealing.content)!!
            val other = dealings.mapValues { (_, d) -> d.copy(ciphertexts = d.ciphertexts.dropLast(1) + if (d.ciphertexts.last() == '0') "1" else "0") }
            val second = resigned(dealing, liar, ConfederationRitualEvents.encodeDealings(other))
            // The honest one first: the second, a different dealing under the same signature's author,
            // arrives while the ceremony runs. Altered first, the dealer's own record signature would
            // fail it before anything could compare the two.
            ConfederationRitualManager.process(target.db, target.room, asEvent(original), target.person, target.nsec)
            ConfederationRitualManager.process(target.db, target.room, asEvent(carrying(original, listOf(second))), target.person, target.nsec)
            val ceremony = ceremonies().getValue(target.person)!!
            assertEquals(ConfederationCeremonyStage.FAILED, ceremony.stage)
            assertEquals(liar.person, ceremony.culprit)
            assertTrue(ceremony.failureReason!!.contains("sent two different dealings, both signed"), ceremony.failureReason)
            assertTrue(ceremony.failureReason!!.contains(second.id.take(12)) && ceremony.failureReason!!.contains(dealing.id.take(12)), ceremony.failureReason)
        }
    }

    // ---- docs/confederation-dkg-inboxes.md, Phase 1: today, pinned to be flipped -----------------

    /** Flipped by Phase 5: a message leaves as an envelope in each seat group's room, p-tagged to nobody. */
    @Test
    fun `today a ceremony message leaves as one gift wrap p-tagged to every other person, in the room of the people`() {
        setUp()
        val first = network.device(11)
        runBlocking { network.join(first) }
        runBlocking {
            val sent = first.db.giftWrapPayloadDao().getByChatRoomAndKinds(first.room.chatRoom.id, listOf(ConfederationRitualEvents.CARRIED))
            val hostKeys = sent.single { it.publicKey == first.person && carried(it).single().kind == ConfederationRitualEvents.HOST_KEYS }
            val tagged = hostKeys.tags.filter { it[0] == "p" }.map { it[1] }.toSet()
            assertEquals(devices.keys - first.person, tagged, "every other person in the roster")
            assertEquals(mobi.giza.compose.database.model.ChatRoom.deriveChatRoomId(devices.keys.toSet()), first.room.chatRoom.id)
            assertEquals(first.room.chatRoom.id, ceremonies().getValue(first.person)!!.chatRoomId)
        }
    }

    // ---- docs/confederation-dkg-inboxes.md, Phase 4: the groups' rooms and inboxes -----------------

    /** Phase 1 pinned the opposite: the bridge carried nothing for a proposal. */
    @Test
    fun `the bridge carries a running ceremony's messages, by its proposal, before anyone joins`() {
        setUp()
        runBlocking {
            network.withGroupRooms()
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

    /** Phase 1 pinned the opposite: one envelope a group, whatever its bytes. */
    @Test
    fun `the bridge fills envelopes to the byte budget, and a large round goes in several`() {
        val confederation = formed()
        runBlocking {
            network.withGroupRooms()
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
    fun `the groups' rooms and inboxes alone form the key, each group's part carried by its first admin`() {
        setUp()
        runBlocking {
            network.withGroupRooms()
            network.joinAll()
            // Each person's message is in their own group's room, on their device.
            val first = network.device(11)
            assertTrue(
                first.db.marmotInnerEventDao().getByChatRoomAndKinds(groups[0], listOf(ConfederationRitualEvents.CARRIED))
                    .any { e -> network.carriedIn(e.content).any { it.kind == ConfederationRitualEvents.HOST_KEYS && it.pubKey == first.person } },
            )
            // No NIP-17 pump: only the groups' rooms, the admins' turns and the inboxes.
            network.pumpGroups()
        }
        val all = ceremonies()
        all.forEach { (person, ceremony) -> assertEquals(ConfederationCeremonyStage.COMPLETE, ceremony?.stage, "${person.take(6)}: ${ceremony?.failureReason}") }
        assertEquals(1, all.values.map { it!!.confederationPublicKey }.toSet().size, "one key, everywhere")
        runBlocking {
            groups.forEachIndexed { i, group ->
                val firstAdmin = network.admins(i).map(network::npub).minOf { it }
                network.admins(i).map(network::device).forEach { device ->
                    val carried = device.db.groupInboxDao().getPublicationsForRoom(group)
                    if (device.person == firstAdmin) assertTrue(carried.isNotEmpty(), "${network.names[i]}'s first admin carried its part")
                    else assertEquals(emptyList(), carried, "${network.names[i]}'s other admins carried nothing")
                }
            }
        }
    }

    @Test
    fun `a ceremony's messages come twice, by NIP-17 and by the inboxes, and form one key`() {
        setUp()
        runBlocking {
            network.withGroupRooms()
            network.joinAll()
            network.pump()
            network.pumpGroups()
        }
        val all = ceremonies()
        all.forEach { (person, ceremony) -> assertEquals(ConfederationCeremonyStage.COMPLETE, ceremony?.stage, "${person.take(6)}: ${ceremony?.failureReason}") }
        assertEquals(1, all.values.map { it!!.genesis }.toSet().size)
    }

    /** Flipped by Phase 5: the column, and its key onto a room, go. */
    @Test
    fun `today a ceremony cannot be stored without the room it runs in`() {
        setUp()
        runBlocking {
            val device = network.device(11)
            val stray = ConfederationCeremony(
                id = "ce".repeat(32), chatRoomId = "no-such-room", proposalId = network.proposalId, userPublicKey = device.person, basisJson = "{}",
            )
            kotlin.test.assertFails { device.db.confederationCeremonyDao().upsert(stray) }
        }
    }

    // ---- docs/confederation-room-removal.md, Phase 7: no room of its own -------------------------

    private fun formed(): mobi.giza.compose.database.model.Confederation {
        setUp()
        joinAll()
        pump()
        return runBlocking { assertNotNull(network.device(11).db.confederationCeremonyDao().getConfederationForProposal(network.proposalId)) }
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
        val confederation = formed()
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
}
