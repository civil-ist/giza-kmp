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
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder

/**
 * A confederation's key ceremony across devices, one person to a device (docs/confederation.md,
 * Phase 11): gift wraps ferried between devices, every round run by `ConfederationDkg` on the
 * device of the role it belongs to, and at the end the same key on every device -- a key that
 * signs as the confederation's room, once each device's recovery package is opened back into its
 * share.
 */
class ConfederationCeremonyJvmTest {
    private fun secret(n: Int) = PrivateKey(ByteArray(32).also { it[0] = 0x61; it[31] = n.toByte() })
    private fun npub(key: PrivateKey): HexKey = key.publicKey().xOnly().value.toHex()

    private val groupKeys = (1..3).map { secret(it) }
    private val groups = groupKeys.map(::npub)

    private inner class Device(val secret: PrivateKey, val db: GizaDatabase) {
        val person = npub(secret)
        lateinit var room: LocalChatRoom
        val received = mutableSetOf<String>()
    }

    private val devices = mutableMapOf<HexKey, Device>()

    @AfterTest
    fun close() {
        RoomAdmins.override = null
        devices.values.forEach { it.db.close() }
    }

    /** Sets up the three groups' admins, a device each, and the signed proposal with every acceptance. */
    private fun network(adminsByGroup: List<List<Int>>, coordinatorIndex: Int = adminsByGroup[0][0]): Pair<Device, HexKey> = runBlocking {
        val people = adminsByGroup.flatten().distinct().map(::secret)
        val coordinator = npub(secret(coordinatorIndex))
        val now = Clock.System.now().epochSeconds
        val proposal = ConfederationTestGroups.proposal(groupKeys[0], groups, coordinator, createdAt = now - 10, expiresAt = now + 1000)
        val acceptances = groupKeys.mapIndexed { i, key ->
            ConfederationTestGroups.acceptance(key, proposal, adminsByGroup[i].map { npub(secret(it)) }, threshold = 2)
        }

        people.forEach { key ->
            val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
            (people.map(::npub) + groups).forEach { member ->
                val eventId = Crypto.sha256(member.encodeToByteArray()).toHex()
                db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = member, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
                // Every profile resolved: D2's check at the coordinator is Part A's, not this test's.
                db.profileDao().upsert(Profile(publicKey = member, nostrEventId = eventId, displayName = member.take(6), createdAt = Instant.fromEpochSeconds(1_790_000_000)))
            }
            devices[npub(key)] = Device(key, db)
        }

        val host = devices.getValue(coordinator)
        (listOf(proposal) + acceptances).forEach { ConfederationManager.record(host.db, it) }
        host to proposal.id
    }

    /** The coordinator opens; every other device gets the room the opening's p-tags name. */
    private fun open(host: Device, proposalId: HexKey): ConfederationCeremony = runBlocking {
        val ceremony = ConfederationRitualManager.open(host.db, proposalId, host.secret)
        host.room = host.db.chatRoomDao().findChatRoomById(ceremony.chatRoomId)!!
        devices.values.filter { it !== host }.forEach { device ->
            device.room = device.db.nostrNip17Dao().createNip17ChatRoom(
                userPublicKey = device.person,
                participantPublicKeys = devices.keys.filter { it != device.person },
                subject = "Atlas",
            )!!
            assertEquals(ceremony.chatRoomId, device.room.chatRoom.id, "every device lands in the same room")
        }
        ceremony
    }

    /** Ferries every queued ceremony message to every device it is addressed to, until nothing moves. */
    private fun pump(tamper: (GiftWrapPayload) -> GiftWrapPayload = { it }) = runBlocking {
        var moved = true
        while (moved) {
            moved = false
            for (from in devices.values) for (to in devices.values) {
                if (from === to) continue
                from.db.giftWrapPayloadDao().getByChatRoomAndKinds(from.room.chatRoom.id, ConfederationRitualEvents.ALL.toList())
                    .filter { it.publicKey == from.person }
                    .sortedBy { it.createdAt }
                    .forEach { original ->
                        if (!to.received.add(original.id)) return@forEach
                        moved = true
                        val queued = tamper(original)
                        to.db.giftWrapPayloadDao().upsert(queued.copy(chatRoomId = to.room.chatRoom.id))
                        ConfederationRitualManager.process(
                            to.db, to.room,
                            Event(queued.id, queued.publicKey, queued.createdAt.epochSeconds, queued.kind, queued.tags, queued.content, ""),
                            to.person, to.secret.value.toByteArray(),
                        )
                    }
            }
        }
    }

    private fun joinAll(sessionId: String, except: Set<HexKey> = emptySet()) = runBlocking {
        devices.values.filter { it.person !in except }.forEach { ConfederationRitualManager.join(it.db, sessionId, it.secret.value.toByteArray()) }
    }

    private fun ceremonies(sessionId: String) = runBlocking {
        devices.values.associate { it.person to it.db.confederationCeremonyDao().getCeremony(sessionId) }
    }

    /** Every role's share, opened from the recovery package its device kept. */
    private fun shares(sessionId: String): Pair<ConfederationKeyState, Map<ConfederationRoleId, Pair<ConfederationShare, PrivateKey>>> = runBlocking {
        val any = devices.values.first().db.confederationCeremonyDao().getCeremony(sessionId)!!
        val plan = (ConfederationRitualManager.planFrom(ConfederationRitualEvents.Opening.decode(any.openingJson)!!) as fr.acinq.bitcoin.utils.Either.Right).value
        val hostKeys = plan.seats.associate { seat ->
            seat.roleId to ConfederationRosterBuilder.hostPublicKey(devices.getValue(seat.admin).secret.value.toByteArray(), seat.group, plan.proposal.id)
        }
        val roster: ConfederationRoster = plan.roster(hostKeys).right!!
        val keyState = ConfederationKeyState.fromData(ByteVector(any.keyState!!), roster).right!!
        keyState to plan.seats.associate { seat ->
            val device = devices.getValue(seat.admin)
            val ceremony = device.db.confederationCeremonyDao().getCeremony(sessionId)!!
            val hex = ConfederationRitualEvents.decodeByGroup(ceremony.recoveryPackages!!)!!.getValue(seat.group)
            val host = ConfederationRosterBuilder.hostSecretKey(device.secret.value.toByteArray(), seat.group, plan.proposal.id)
            val recovery = ConfederationRecoveryPackage.fromData(ByteVector(hex), host).right!!
            seat.roleId to (recovery.open(host, keyState).right!! to host)
        }
    }

    @Test
    fun `three groups of three make one key, the same on every device, that signs as the room`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        val agoraAdmin = devices.getValue(npub(secret(12)))
        runBlocking {
            agoraAdmin.db.chatRoomDao().upsert(
                mobi.giza.compose.database.model.ChatRoom(id = groups[0], userPublicKey = agoraAdmin.person, subject = "#Agora", description = null, mlsGroupState = "00")
            )
        }
        val opened = open(host, proposalId)
        pump()
        joinAll(opened.id)
        pump()

        val all = ceremonies(opened.id)
        all.forEach { (person, ceremony) -> assertEquals(ConfederationCeremonyStage.COMPLETE, ceremony?.stage, "${person.take(6)}: ${ceremony?.failureReason}") }
        assertEquals(1, all.values.map { it!!.confederationPublicKey }.toSet().size, "one key, everywhere")
        assertEquals(1, all.values.map { it!!.genesis }.toSet().size, "one certified genesis, assembled on each device")
        all.values.forEach { assertNull(it!!.dealerSeeds, "dealer seeds erased once dealt") }

        // Phase 12: every device files the same confederation, certified, under the room its key derives.
        runBlocking {
            val formed = devices.values.map { assertNotNull(it.db.confederationCeremonyDao().getConfederationForProposal(proposalId)) }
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

        val (keyState, held) = shares(opened.id)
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
    fun `a person who is an admin of two groups takes part once, with two roles`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(11, 22, 23), listOf(31, 32, 33)))
        val opened = open(host, proposalId)
        assertEquals(8, devices.size)
        pump()
        joinAll(opened.id)
        pump()

        ceremonies(opened.id).values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
        val packages = ConfederationRitualEvents.decodeByGroup(ceremonies(opened.id).getValue(npub(secret(11)))!!.recoveryPackages!!)!!
        assertEquals(setOf(groups[0], groups[1]), packages.keys)
    }

    @Test
    fun `nobody moves until they join, and an admin who never joins stalls it until somebody abandons`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        val opened = open(host, proposalId)
        pump()
        val holdout = npub(secret(33))
        ceremonies(opened.id).filterKeys { it != host.person }.values.forEach { assertTrue(ConfederationRitualManager.isAwaitingJoin(it!!)) }

        joinAll(opened.id, except = setOf(holdout))
        pump()
        ceremonies(opened.id).filterKeys { it != holdout }.values.forEach {
            assertEquals(ConfederationCeremonyStage.COLLECTING_HOST_KEYS, it?.stage)
        }

        runBlocking { ConfederationRitualManager.abandon(devices.getValue(npub(secret(21))).db, opened.id) }
        pump()
        ceremonies(opened.id).values.forEach { assertEquals(ConfederationCeremonyStage.FAILED, it?.stage) }
    }

    @Test
    fun `a key that does not open an acceptance is refused before anybody joins`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        val opened = open(host, proposalId)
        pump { payload ->
            if (payload.kind != ConfederationRitualEvents.OPENING) return@pump payload
            val opening = ConfederationRitualEvents.Opening.decode(payload.content)!!
            val wrongKeys = opening.conversationKeys.mapValues { "11".repeat(32) }
            payload.copy(content = opening.copy(conversationKeys = wrongKeys).encode())
        }
        ceremonies(opened.id).filterKeys { it != host.person }.values.forEach {
            assertNotNull(it)
            assertEquals(ConfederationCeremonyStage.FAILED, it.stage)
            assertTrue(it.failureReason!!.contains("does not open"), it.failureReason)
            assertNull(it.approvedAt, "nobody was asked")
        }
        assertEquals(ConfederationCeremonyStage.FAILED, ceremonies(opened.id).getValue(host.person)?.stage, "the coordinator hears why")
    }

    @Test
    fun `a coordinator's roster that is not the one every device built ends it`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        val opened = open(host, proposalId)
        pump()
        joinAll(opened.id)
        pump { payload ->
            if (payload.kind != ConfederationRitualEvents.BROADCAST) return@pump payload
            val sent = ConfederationRitualEvents.Broadcast.decode(payload.content)!!
            payload.copy(content = sent.copy(roster = sent.roster.dropLast(2) + "00").encode())
        }
        ceremonies(opened.id).filterKeys { it != host.person }.values.forEach {
            assertEquals(ConfederationCeremonyStage.FAILED, it?.stage)
        }
    }

    @Test
    fun `a device whose group's admins changed since it accepted refuses to join`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        // Device 22 holds Polis's room, and sees a fourth admin there now.
        val polisMember = devices.getValue(npub(secret(22)))
        runBlocking {
            polisMember.db.chatRoomDao().upsert(
                mobi.giza.compose.database.model.ChatRoom(id = groups[1], userPublicKey = polisMember.person, subject = "#Polis", description = null, mlsGroupState = "00")
            )
            polisMember.db.dkgSessionDao().upsert(
                mobi.giza.compose.database.model.DkgSession(
                    id = "k".repeat(64), chatRoomId = groups[1], coordinatorPublicKey = polisMember.person, userPublicKey = polisMember.person,
                    threshold = 2, participantCount = 4, stage = mobi.giza.compose.database.model.types.DkgRitualStage.COMPLETE,
                    hostPublicKey = "02".padEnd(66, '0'), round1Random = "1".repeat(64), round2AuxRandom = "2".repeat(64),
                )
            )
        }
        RoomAdmins.override = { id ->
            if (id == groups[1]) RoomAdmins(setOf(21, 22, 23, 24).map { npub(secret(it)) }.toSet(), governed = false) else null
        }
        val opened = open(host, proposalId)
        pump()
        val refused = ceremonies(opened.id).getValue(polisMember.person)
        assertEquals(ConfederationCeremonyStage.FAILED, refused?.stage, "refused")
        assertTrue(refused!!.failureReason!!.contains("have changed since it accepted"), refused.failureReason)
    }

    @Test
    fun `messages that arrive before the opening are replayed when it comes`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        val opened = open(host, proposalId)
        val late = devices.getValue(npub(secret(32)))
        // Everybody else hears the opening and joins; the late device hears nothing yet.
        val others = devices.values.filter { it !== late }
        runBlocking {
            others.filter { it !== host }.forEach { to ->
                host.db.giftWrapPayloadDao().getByChatRoomAndKinds(host.room.chatRoom.id, listOf(ConfederationRitualEvents.OPENING)).forEach { q ->
                    to.received += q.id
                    ConfederationRitualManager.process(to.db, to.room, Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, ""), to.person, to.secret.value.toByteArray())
                }
            }
        }
        joinAll(opened.id, except = setOf(late.person))
        // Then everything, the opening last of all for the late device.
        pump { it }
        runBlocking { ConfederationRitualManager.join(late.db, opened.id, late.secret.value.toByteArray()) }
        pump()
        ceremonies(opened.id).values.forEach { assertEquals(ConfederationCeremonyStage.COMPLETE, it?.stage, it?.failureReason) }
    }

    // ---- pinned before the coordinator goes (docs/confederation-without-coordinator.md, Phase 1)

    @Test
    fun `today an opening sent by anyone but the coordinator is refused`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        val opened = open(host, proposalId)
        val impostor = npub(secret(21))
        pump { payload -> if (payload.kind == ConfederationRitualEvents.OPENING) payload.copy(publicKey = impostor) else payload }
        ceremonies(opened.id).filterKeys { it != host.person && it != impostor }.values.forEach {
            assertEquals(ConfederationCeremonyStage.FAILED, it?.stage)
            assertTrue(it!!.failureReason!!.contains("someone other than the proposal's coordinator"), it.failureReason)
        }
    }

    @Test
    fun `today every device waits on the coordinator's broadcast`() {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        val opened = open(host, proposalId)
        pump()
        joinAll(opened.id)
        // The broadcast never arrives: it is turned into a kind nobody reads.
        pump { payload -> if (payload.kind == ConfederationRitualEvents.BROADCAST) payload.copy(kind = 30386) else payload }
        ceremonies(opened.id).filterKeys { it != host.person }.values.forEach {
            assertEquals(ConfederationCeremonyStage.DEALING, it?.stage, "every dealing is in, and still nobody moves")
        }
    }

    // ---- Phase 13: the confederation's room ----------------------------------------------

    private fun formed(): Pair<Device, mobi.giza.compose.database.model.Confederation> {
        val (host, proposalId) = network(listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)))
        val opened = open(host, proposalId)
        pump()
        joinAll(opened.id)
        pump()
        return host to runBlocking { assertNotNull(host.db.confederationCeremonyDao().getConfederationForProposal(proposalId)) }
    }

    /** Every member's key package on [device], as it would have synced them, but for [except]. */
    private fun keyPackagesOn(device: Device, except: Set<HexKey> = emptySet()) = runBlocking {
        devices.values.filter { it !== device && it.person !in except }.forEach { peer ->
            val bundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair(privKey = peer.secret.value.toByteArray())))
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

    private fun repository(device: Device) = DatabaseChatRepository(device.db, CoroutineScope(Dispatchers.IO))

    @Test
    fun `the coordinator's device makes the room the key derives, with every role holder its admin`() {
        val (host, confederation) = formed()
        keyPackagesOn(host)

        val outcome = runBlocking {
            ConfederationFollowThrough.takeNextStep(host.db, repository(host), confederation, KeyPair(privKey = host.secret.value.toByteArray()), keyPackageLookupTimeout = 2_000L)
        }
        val created = assertIs<MarmotGroupCreation.Outcome.Created>(outcome)
        assertEquals(confederation.id, created.room.chatRoom.id, "the room is the one the confederation's key derives")
        assertEquals("#Atlas", created.room.chatRoom.subject)
        val group = assertNotNull(created.room.chatRoom.toMlsGroup())
        assertEquals(devices.keys, group.currentAdminIdentities())
        assertEquals(Quorum.minimumAdmins(2), GovernanceGate.minimumAdmins(group), "born governed: fixed until the confederation can sign")
        assertEquals(emptyList(), created.notAdded)
        assertEquals("Atlas", runBlocking { repository(host).confederationOfRoom(confederation.id) })
    }

    @Test
    fun `a member's key package missing holds the room back, and nobody else's device makes it`() {
        val (host, confederation) = formed()
        val missing = npub(secret(23))
        keyPackagesOn(host, except = setOf(missing))
        val hostKeys = KeyPair(privKey = host.secret.value.toByteArray())

        val blocked = runBlocking { ConfederationFollowThrough.takeNextStep(host.db, repository(host), confederation, hostKeys, keyPackageLookupTimeout = 500L) }
        assertEquals(listOf(missing), assertIs<MarmotGroupCreation.Outcome.BlockedOn>(blocked).missing)

        val member = devices.getValue(npub(secret(22)))
        val memberCopy = runBlocking { assertNotNull(member.db.confederationCeremonyDao().getConfederation(confederation.id)) }
        assertNull(runBlocking { ConfederationFollowThrough.takeNextStep(member.db, repository(member), memberCopy, KeyPair(privKey = member.secret.value.toByteArray())) })

        val outsider = runBlocking { ConfederationFollowThrough.createRoom(host.db, repository(host), confederation, KeyPair(), keyPackageLookupTimeout = 500L) }
        assertIs<MarmotGroupCreation.Outcome.Failed>(outsider)
    }
}
