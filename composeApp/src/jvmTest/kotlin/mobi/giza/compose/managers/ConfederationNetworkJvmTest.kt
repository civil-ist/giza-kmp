package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent.Invitee
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import mobi.giza.compose.nostr.confederation.ConfederationSeal
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import kotlin.time.Clock

/**
 * Three groups agreeing, or not, to form a confederation, end to end (docs/confederation.md,
 * Phase 7): real FROST signatures by each group's quorum, every device's own refusals, and the
 * relays stood in for by copying each signed event to every device. Afterwards every device on
 * every group computes the same state, and the coordinator opens each acceptance to the admins
 * that group has.
 */
class ConfederationNetworkJvmTest {
    private fun key(group: Int, member: Int) = PrivateKey(ByteArray(32).also { it[0] = 0x41; it[30] = group.toByte(); it[31] = member.toByte() })

    private inner class Group(val index: Int, val name: String) {
        val secrets = (1..3).map { key(index, it) }
        val members = secrets.map { it.publicKey().xOnly().value.toHex() }
        val material: KeyMaterial = Frost.trustedDealerKeygen(
            thresholdSecretKey = PrivateKey(ByteVector32(("c0" + index.toString().padStart(2, '0')).padEnd(62, '0') + "a1")),
            nParticipants = 3,
            threshold = 2,
        )
        val thresholdPublicKey = material.thresholdPublicKey.value.toHex()
        val roomId = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
        val ceremonyId = "ceremony$index".padEnd(64, '0')
        val hostKeys = (0..2).map { "2${('a' + it)}$index".padEnd(66, '0') }
        lateinit var devices: List<Device>
    }

    private inner class Device(val group: Group, val signerIndex: Int, val db: GizaDatabase, val room: LocalChatRoom) {
        val publicKey get() = group.members[signerIndex]
        val received = mutableSetOf<String>()
    }

    private val groups = listOf(Group(1, "Agora"), Group(2, "Polis"), Group(3, "Ekklesia"))
    private val agora = groups[0]
    private val polis = groups[1]
    private val ekklesia = groups[2]
    private val everyDevice get() = groups.flatMap { it.devices }

    @BeforeTest
    fun network() = runBlocking {
        RoomAdmins.override = { id -> groups.firstOrNull { it.roomId == id }?.let { RoomAdmins(it.members.toSet(), governed = false) } }
        groups.forEach { group -> group.devices = (0..2).map { device(group, it) } }
    }

    @AfterTest
    fun close() {
        RoomAdmins.override = null
        groups.forEach { g -> if (g.isInitialised()) g.devices.forEach { it.db.close() } }
    }

    private fun Group.isInitialised() = runCatching { devices }.isSuccess

    private suspend fun device(group: Group, signerIndex: Int): Device {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val owner = group.members[signerIndex]
        group.members.forEach { member ->
            val eventId = "e$member".take(64)
            db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = member, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = eventId))
        }
        val chatRoom = ChatRoom(
            id = group.roomId, userPublicKey = owner, subject = "#${group.name}",
            description = SharedKeyDerivation.describe("Admins of the group."), mlsGroupState = "00",
        )
        db.chatRoomDao().upsert(chatRoom)
        db.dkgSessionDao().upsert(
            DkgSession(
                id = group.ceremonyId, chatRoomId = group.roomId, coordinatorPublicKey = group.members[0], userPublicKey = owner,
                threshold = 2, participantCount = 3, stage = DkgRitualStage.COMPLETE, hostPublicKey = group.hostKeys[signerIndex],
                round1Random = "1".repeat(64), round2AuxRandom = "2".repeat(64), thresholdPublicKey = group.thresholdPublicKey,
                secretShare = group.material.secretShares[signerIndex].value.toHex(),
                publicShares = group.material.publicShares.joinToString(",") { it.value.toHex() },
            )
        )
        group.members.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(DkgParticipantMessage(sessionId = group.ceremonyId, participantPublicKey = member, kind = DkgRitualEvents.HOST_KEY, payload = group.hostKeys[i]))
        }
        return Device(group, signerIndex, db, LocalChatRoom(chatRoom = chatRoom))
    }

    /** Ferries a group's signing messages between its devices until nothing moves. */
    private suspend fun pump(group: Group) {
        var moved = true
        while (moved) {
            moved = false
            for (from in group.devices) for (to in group.devices) {
                if (from === to) continue
                from.db.marmotInnerEventDao().getByChatRoomAndKinds(group.roomId, FrostSigningEvents.ALL.toList())
                    .filter { it.publicKey == from.publicKey }
                    .sortedWith(compareBy({ it.createdAt }, { it.kind }))
                    .forEach { queued ->
                        if (!to.received.add(queued.id)) return@forEach
                        moved = true
                        to.db.marmotInnerEventDao().upsert(
                            MarmotInnerEvent(
                                id = queued.id, publicKey = queued.publicKey, kind = queued.kind, createdAt = queued.createdAt,
                                tags = queued.tags, content = queued.content, chatRoomId = group.roomId,
                            )
                        )
                        FrostSigningManager.processSigningPayload(
                            database = to.db, localChatRoom = to.room,
                            innerEvent = Event(queued.id, queued.publicKey, queued.createdAt.epochSeconds, queued.kind, queued.tags, queued.content, ""),
                            userPublicKey = to.publicKey,
                        )
                    }
            }
        }
    }

    /** The relays: every event a coordinating device owes goes to every device, and is marked sent. */
    private suspend fun relay() {
        everyDevice.forEach { from ->
            from.db.confederationDao().observeUnpublished().first().forEach { owed ->
                everyDevice.forEach { to -> ConfederationManager.record(to.db, owed.toEvent()) }
                from.db.confederationDao().markPublished(owed.id, Clock.System.now())
            }
        }
    }

    /** [group]'s first member proposes with [propose]; its second approves; the quorum signs; the relays carry it. */
    private suspend fun signed(group: Group, propose: suspend (Device) -> String) {
        val sessionId = propose(group.devices[0])
        pump(group)
        val second = group.devices[1]
        FrostSigningManager.approve(second.db, second.room, sessionId)
        pump(group)
        group.devices.forEach { device ->
            assertEquals(FrostSigningStage.COMPLETE, device.db.frostSigningSessionDao().getSessionById(sessionId)?.stage, "${group.name} signed on device ${device.signerIndex}")
        }
        relay()
    }

    private suspend fun proposeAtlas(): HexKey {
        signed(agora) { device ->
            ConfederationManager.proposeConfederation(
                device.db, device.room, device.publicKey,
                invitees = listOf(Invitee(polis.roomId), Invitee(ekklesia.roomId)),
                threshold = 2, name = "Atlas",
                expiresAt = Clock.System.now().epochSeconds + ConfederationKinds.DEFAULT_EXPIRY_SECONDS,
            ).id
        }
        return everyDevice.first().db.confederationDao().getProposals().single().id
    }

    private suspend fun states(proposalId: HexKey) = everyDevice.map { ConfederationManager.status(it.db, proposalId)?.state }.toSet()

    @Test
    fun `one group declining ends it for every device on every group`() = runBlocking {
        val proposalId = proposeAtlas()
        assertEquals(setOf(ConfederationProposalState.OPEN), states(proposalId))

        signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room, it.publicKey, proposalId).id }
        signed(ekklesia) { ConfederationManager.proposeRejection(it.db, it.room, it.publicKey, proposalId, "Not this year").id }

        assertEquals(setOf(ConfederationProposalState.REJECTED), states(proposalId))
    }

    @Test
    fun `every group accepting is seen by every device, and the coordinator opens each group's admins`() = runBlocking {
        val proposalId = proposeAtlas()
        signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room, it.publicKey, proposalId).id }
        signed(ekklesia) { ConfederationManager.proposeAcceptance(it.db, it.room, it.publicKey, proposalId).id }

        assertEquals(setOf(ConfederationProposalState.ACCEPTED), states(proposalId))

        val coordinator = agora.devices[0]
        val status = assertNotNull(ConfederationManager.status(coordinator.db, proposalId))
        groups.forEach { group ->
            val acceptance = assertNotNull(status.acceptances[group.roomId], "${group.name} accepted")
            val conversationKey = ConfederationSeal.conversationKey(agora.secrets[0].value.toByteArray(), acceptance.ephemeralPublicKey)
            val list = assertNotNull(ConfederationSeal.open(conversationKey, acceptance.content), "the coordinator opens ${group.name}'s")
            assertEquals(group.members.sorted(), list.admins)
            assertEquals(2, list.threshold)
            assertEquals(group.roomId, list.group)
        }
    }

    @Test
    fun `each group's room has a line for the proposal and for every answer`() = runBlocking {
        val proposalId = proposeAtlas()
        signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room, it.publicKey, proposalId).id }

        val lines = ekklesia.devices[2].db.chatMessageDao().getChatMessagesByChatRoomId(ekklesia.roomId)
            .map { it.chatMessage.messageType }
            .filter { it in ChatMessage.CONFEDERATION_TYPES }
        // Agora's proposal, Agora's own acceptance signed with it, and Polis's acceptance.
        assertEquals(
            listOf(ChatMessage.TYPE_CONFEDERATION_PROPOSED, ChatMessage.TYPE_CONFEDERATION_ACCEPTED, ChatMessage.TYPE_CONFEDERATION_ACCEPTED).sorted(),
            lines.sorted(),
        )
    }

    @Test
    fun `the coordinator's device says what forming it would take, and nobody else's says anything`() = runBlocking {
        val proposalId = proposeAtlas()
        signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room, it.publicKey, proposalId).id }
        signed(ekklesia) { ConfederationManager.proposeAcceptance(it.db, it.room, it.publicKey, proposalId).id }

        val coordinator = agora.devices[0]
        // D2 at the coordinator: each group's profile has come back from the relays.
        groups.forEach { group ->
            val eventId = "f${group.index}".padEnd(64, '0')
            coordinator.db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = group.roomId, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            coordinator.db.profileDao().upsert(Profile(publicKey = group.roomId, nostrEventId = eventId, displayName = group.name, createdAt = kotlin.time.Instant.fromEpochSeconds(1_790_000_000)))
        }

        val outcome = assertNotNull(ConfederationManager.outcome(coordinator.db, proposalId, agora.secrets[0]))
        assertTrue(outcome.ready, "${outcome.problems}")
        assertEquals(9, outcome.roleCount)
        assertEquals(emptyMap(), outcome.overlaps)

        assertEquals(null, ConfederationManager.outcome(polis.devices[0].db, proposalId, polis.secrets[0]), "only the coordinator's key opens them")
    }

    @Test
    fun `a group without a public profile at the coordinator is named as what stands in the way`() = runBlocking {
        val proposalId = proposeAtlas()
        signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room, it.publicKey, proposalId).id }
        signed(ekklesia) { ConfederationManager.proposeAcceptance(it.db, it.room, it.publicKey, proposalId).id }

        val outcome = assertNotNull(ConfederationManager.outcome(agora.devices[0].db, proposalId, agora.secrets[0]))
        assertEquals(false, outcome.ready)
        assertEquals(3, outcome.problems.count { it.startsWith("No public profile found") })
    }
}
