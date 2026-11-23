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
            assertEquals(ConfederationFormation.roomIdOf(all.values.first()!!.confederationPublicKey!!), formed.first().id)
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

        runBlocking { ConfederationRitualManager.abandon(network.device(21).db, ceremonies().getValue(npub(21))!!.id) }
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
        runBlocking { ConfederationRitualManager.abandon(network.device(11).db, ceremonies().getValue(npub(11))!!.id) }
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
        pump { from, _, payload ->
            if (from.person != liar || payload.kind != ConfederationRitualEvents.AUTHORIZATIONS) return@pump payload
            val sent = ConfederationRitualEvents.Authorizations.decode(payload.content)!!
            payload.copy(content = sent.copy(broadcast = "00".repeat(32)).encode())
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
        val outsider = ConfederationStatementFixture.npub(99)
        pump { _, to, payload ->
            if (to.person == npub(12) && payload.kind == ConfederationRitualEvents.FAILURE) payload.copy(publicKey = outsider) else payload
        }
        ceremonies().values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    // ---- Phase 13: the confederation's room ----------------------------------------------

    private fun formed(): mobi.giza.compose.database.model.Confederation {
        setUp()
        joinAll()
        pump()
        return runBlocking { assertNotNull(network.device(11).db.confederationCeremonyDao().getConfederationForProposal(network.proposalId)) }
    }

    /** Every member's key package on [device], as it would have synced them, but for [except]. */
    private fun keyPackagesOn(device: ConfederationPeople.Device, except: Set<HexKey> = emptySet()) = runBlocking {
        devices.values.filter { it !== device && it.person !in except }.forEach { peer ->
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

    /** The person whose device makes the room: the first of the roster's people, sorted (D11). */
    private fun creator(confederation: mobi.giza.compose.database.model.Confederation): ConfederationPeople.Device = runBlocking {
        val ceremony = network.device(11).db.confederationCeremonyDao().getCeremony(confederation.ceremonyId)!!
        devices.getValue(ConfederationFollowThrough.creatorOf(ConfederationRitualManager.planOf(ceremony)!!))
    }

    @Test
    fun `the first person's device makes the room the key derives, with every role holder its admin`() {
        val confederation = formed()
        val host = creator(confederation)
        val confederationHere = runBlocking { host.db.confederationCeremonyDao().getConfederation(confederation.id)!! }
        keyPackagesOn(host)

        val outcome = runBlocking {
            ConfederationFollowThrough.takeNextStep(host.db, repository(host), confederationHere, KeyPair(privKey = host.nsec), keyPackageLookupTimeout = 2_000L)
        }
        val created = assertIs<MarmotGroupCreation.Outcome.Created>(outcome)
        assertEquals(confederation.id, created.room.chatRoom.id, "the room is the one the confederation's key derives")
        assertEquals("&Atlas", created.room.chatRoom.subject)
        val group = assertNotNull(created.room.chatRoom.toMlsGroup())
        assertEquals(devices.keys, group.currentAdminIdentities())
        assertEquals(Quorum.minimumAdmins(2), GovernanceGate.minimumAdmins(group), "born governed: fixed until the confederation can sign")
        assertEquals(emptyList(), created.notAdded)
        assertEquals("Atlas", runBlocking { repository(host).confederationOfRoom(confederation.id) })
        assertEquals(host.person, runBlocking { host.db.confederationCeremonyDao().getConfederation(confederation.id)!!.roomCreator }, "it holds its own group")
    }

    // ---- docs/confederation-without-coordinator.md, Phase 8: who makes the room ----------------

    /** The people in the order that makes the room. */
    private fun order(confederation: mobi.giza.compose.database.model.Confederation): List<ConfederationPeople.Device> = runBlocking {
        val ceremony = network.device(11).db.confederationCeremonyDao().getCeremony(confederation.ceremonyId)!!
        ConfederationRitualManager.planOf(ceremony)!!.people.sorted().map { devices.getValue(it) }
    }

    @Test
    fun `with the first person away, the second makes the room after an hour, and not before`() {
        val confederation = formed()
        val second = order(confederation)[1]
        val here = runBlocking { second.db.confederationCeremonyDao().getConfederation(confederation.id)!! }
        keyPackagesOn(second)
        val keys = KeyPair(privKey = second.nsec)

        val tooSoon = runBlocking {
            ConfederationFollowThrough.takeNextStep(second.db, repository(second), here, keys, 2_000L, now = here.createdAt + 59.minutes)
        }
        assertNull(tooSoon, "the first in the order has the first hour")

        val stepsIn = runBlocking {
            ConfederationFollowThrough.takeNextStep(second.db, repository(second), here, keys, 2_000L, now = here.createdAt + 61.minutes)
        }
        assertIs<MarmotGroupCreation.Outcome.Created>(stepsIn)
        assertEquals(second.person, runBlocking { second.db.confederationCeremonyDao().getConfederation(confederation.id)!!.roomCreator })

        val third = order(confederation)[2]
        val thirdHere = runBlocking { third.db.confederationCeremonyDao().getConfederation(confederation.id)!! }
        assertNull(
            runBlocking { ConfederationFollowThrough.takeNextStep(third.db, repository(third), thirdHere, KeyPair(privKey = third.nsec), 500L, now = thirdHere.createdAt + 90.minutes) },
            "the third waits two hours",
        )
    }

    @Test
    fun `a welcome from someone earlier in the order replaces the room, and one from later does not`() {
        val confederation = formed()
        val (first, second, third) = order(confederation).take(3)
        val device = order(confederation).last()
        runBlocking {
            // This device joined the second person's group.
            ConfederationFollowThrough.heldUnder(device.db, confederation.id, second.person)
            assertTrue(ConfederationFollowThrough.welcomeReplaces(device.db, confederation.id, first.person), "the first's group wins")
            assertFalse(ConfederationFollowThrough.welcomeReplaces(device.db, confederation.id, third.person), "a later one's does not")
            assertFalse(ConfederationFollowThrough.welcomeReplaces(device.db, confederation.id, ConfederationStatementFixture.npub(98)), "nor an outsider's")
            assertFalse(ConfederationFollowThrough.welcomeReplaces(device.db, groups[0], first.person), "nor any room that is not a confederation's")
        }
    }

    @Test
    fun `a member's key package missing holds the room back, and nobody else's device makes it`() {
        val confederation = formed()
        val host = creator(confederation)
        val missing = devices.keys.first { it != host.person }
        keyPackagesOn(host, except = setOf(missing))

        val blocked = runBlocking { ConfederationFollowThrough.takeNextStep(host.db, repository(host), confederation, KeyPair(privKey = host.nsec), keyPackageLookupTimeout = 500L) }
        assertEquals(listOf(missing), assertIs<MarmotGroupCreation.Outcome.BlockedOn>(blocked).missing)

        val member = devices.values.first { it !== host }
        val memberCopy = runBlocking { assertNotNull(member.db.confederationCeremonyDao().getConfederation(confederation.id)) }
        assertNull(runBlocking { ConfederationFollowThrough.takeNextStep(member.db, repository(member), memberCopy, KeyPair(privKey = member.nsec)) })

        val outsider = runBlocking { ConfederationFollowThrough.createRoom(host.db, repository(host), confederation, KeyPair(), keyPackageLookupTimeout = 500L) }
        assertIs<MarmotGroupCreation.Outcome.Failed>(outsider)
    }
}
