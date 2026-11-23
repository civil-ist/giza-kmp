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

    // ---- docs/confederation-dkg-inboxes.md, Phase 1: today, pinned to be flipped -----------------

    /** Flipped by Phase 5: a message leaves as an envelope in each seat group's room, p-tagged to nobody. */
    @Test
    fun `today a ceremony message leaves as one gift wrap p-tagged to every other person, in the room of the people`() {
        setUp()
        val first = network.device(11)
        runBlocking { network.join(first) }
        runBlocking {
            val sent = first.db.giftWrapPayloadDao().getByChatRoomAndKinds(first.room.chatRoom.id, listOf(ConfederationRitualEvents.HOST_KEYS))
            val hostKeys = sent.single { it.publicKey == first.person }
            val tagged = hostKeys.tags.filter { it[0] == "p" }.map { it[1] }.toSet()
            assertEquals(devices.keys - first.person, tagged, "every other person in the roster")
            assertEquals(mobi.giza.compose.database.model.ChatRoom.deriveChatRoomId(devices.keys.toSet()), first.room.chatRoom.id)
            assertEquals(first.room.chatRoom.id, ceremonies().getValue(first.person)!!.chatRoomId)
        }
    }

    /** Flipped by Phase 3: a bare rumor of a ritual kind is dropped, and only signed events in an envelope are read. */
    @Test
    fun `today an unsigned ritual rumor from someone in the roster is recorded`() {
        setUp()
        joinAll(except = setOf(npub(12)))
        runBlocking {
            val late = network.device(12)
            network.join(late)
            val from = network.device(21)
            val bare = from.db.giftWrapPayloadDao().getByChatRoomAndKinds(from.room.chatRoom.id, listOf(ConfederationRitualEvents.HOST_KEYS))
                .single { it.publicKey == from.person }
            assertEquals(null, mobi.giza.compose.nostr.confederation.ConfederationSigningEvents.decodeCarried(bare.content), "a bare value, not an envelope")
            ConfederationRitualManager.process(
                late.db, late.room, Event(bare.id, bare.publicKey, bare.createdAt.epochSeconds, bare.kind, bare.tags, bare.content, ""), late.person, late.nsec,
            )
            val ceremony = ceremonies().getValue(late.person)!!
            assertNotNull(late.db.confederationCeremonyDao().getMessage(ceremony.id, from.person, ConfederationRitualEvents.HOST_KEYS), "recorded with no signature")
        }
    }

    /** Flipped by Phase 4: the bridge carries a running ceremony's messages, by its proposal. */
    @Test
    fun `today the bridge carries nothing for a proposal that is not yet a confederation`() {
        setUp()
        runBlocking {
            network.withGroupRooms()
            val admin = network.device(11)
            val signed = NostrSignerSync(KeyPair(admin.nsec)).sign<Event>(
                Clock.System.now().epochSeconds, ConfederationRitualEvents.HOST_KEYS,
                arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)), "{}",
            )
            ConfederationBridge.heardInRoom(admin.db, groups[0], network.proposalId, listOf(signed), admin.person)
            assertEquals(0, ConfederationBridge.sweep(admin.db, admin.person, admin.nsec, Clock.System.now() + 10.minutes))
            assertEquals(emptyList(), admin.db.groupInboxDao().observeUnpublished().first())
        }
    }

    /** Flipped by Phase 4: an envelope is filled to a byte budget, and a large round is several. */
    @Test
    fun `today the bridge puts every due event into one envelope a group, whatever its bytes`() {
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
            ConfederationBridge.heardInRoom(admin.db, groups[0], confederation.id, events, admin.person)
            assertEquals(1, ConfederationBridge.sweep(admin.db, admin.person, admin.nsec, Clock.System.now() + 10.minutes), "one envelope")
            assertEquals(groups.size, admin.db.groupInboxDao().observeUnpublished().first().size, "one wrap for each member group, holding all forty")
        }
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
