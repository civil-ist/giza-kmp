package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import fr.acinq.bitcoin.Crypto
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeState
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents

/**
 * docs/confederation-profile.md, Phase 8: the plan end to end. Three groups of three admins, each
 * signing by FROST and holding an inbox, form a confederation through the real statements and the
 * real key ceremony on nine devices. Then Agora's admin changes its name from the confederation's
 * screen's calls: Agora's quorum signs the change to every group's inbox, Polis's quorum endorses it,
 * and the confederation signs it with nobody asked again. Every admin of every group reads it, every
 * group's room says so, and a member of Polis who is no admin hears it from a relay.
 */
class ConfederationProfileNetworkJvmTest {
    private val network = ConfederationTestGroups(keySeries = 4)
    private val agora = network.groups[0]
    private val polis = network.groups[1]
    private val ekklesia = network.groups[2]
    private val databases = mutableListOf<GizaDatabase>()

    private lateinit var confederation: Confederation
    private val ceremonyRooms = mutableMapOf<HexKey, LocalChatRoom>()
    private val received = mutableMapOf<HexKey, MutableSet<String>>()

    @BeforeTest
    fun formed() = runBlocking {
        network.setUp()
        val people = network.everyDevice.map { it.publicKey }
        network.everyDevice.forEach { device -> people.forEach { profile(device.db, it) } }

        // The statements, group to group: Agora proposes, Polis and Ekklesia accept.
        network.signed(agora) { device ->
            ConfederationManager.proposeConfederation(
                device.db, device.room(), device.publicKey, listOf(polis.roomId, ekklesia.roomId), threshold = 2, name = "Atlas",
                expiresAt = Clock.System.now().epochSeconds + ConfederationKinds.DEFAULT_EXPIRY_SECONDS,
            ).id
        }
        val proposalId = agora.devices[0].db.confederationDao().getProposals().single().id
        network.signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }
        network.signed(ekklesia) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }

        // The key ceremony, every admin joining, in the NIP-17 room every device derives.
        network.everyDevice.forEach { device ->
            ceremonyRooms[device.publicKey] = device.db.nostrNip17Dao().createNip17ChatRoom(device.publicKey, people - device.publicKey, "Atlas")!!
            received[device.publicKey] = mutableSetOf()
        }
        network.everyDevice.forEach { ConfederationRitualManager.join(it.db, proposalId, it.publicKey, it.secret) }
        pumpCeremony()
        confederation = assertNotNull(agora.devices[0].db.confederationCeremonyDao().getConfederationForProposal(proposalId), "formed")

        // No room of the confederation's: its signing goes through each group's own room and the
        // groups' inboxes (docs/confederation-room-removal.md, Phase 4).
    }

    @AfterTest
    fun close() {
        ConfederationSigningManager.forgetSignersForTest()
        databases.forEach { it.close() }
        network.close()
    }

    private suspend fun profile(db: GizaDatabase, key: HexKey) {
        if (db.profileDao().getProfileByPublicKey(key) != null) return
        val eventId = Crypto.sha256(("p" + key).encodeToByteArray()).toHex()
        db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = key, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = key, nostrEventId = eventId, displayName = key.take(6), createdAt = Instant.fromEpochSeconds(1_790_000_000)))
    }

    /** The ceremony's gift wraps, from every device to every other, until nothing moves. */
    private suspend fun pumpCeremony() {
        var moved = true
        while (moved) {
            moved = false
            for (from in network.everyDevice) for (to in network.everyDevice) {
                if (from === to) continue
                val fromRoom = ceremonyRooms.getValue(from.publicKey)
                val toRoom = ceremonyRooms.getValue(to.publicKey)
                from.db.giftWrapPayloadDao().getByChatRoomAndKinds(fromRoom.chatRoom.id, ConfederationRitualEvents.ALL.toList())
                    .filter { it.publicKey == from.publicKey }.sortedBy { it.createdAt }
                    .forEach { original ->
                        if (!received.getValue(to.publicKey).add(original.id)) return@forEach
                        moved = true
                        to.db.giftWrapPayloadDao().upsert(original.copy(chatRoomId = toRoom.chatRoom.id))
                        ConfederationRitualManager.process(
                            to.db, toRoom,
                            Event(original.id, original.publicKey, original.createdAt.epochSeconds, original.kind, original.tags, original.content, ""),
                            to.publicKey, to.secret,
                        )
                    }
            }
        }
    }

    /** The confederation's signing: each group's room, the admins carrying, and the inboxes. */
    private suspend fun pumpConfederationRoom() = network.pumpConfederation()

    private suspend fun sweepEverywhere() =
        network.everyDevice.flatMap { ConfederationProfileFollowThrough.sweep(it.db, it.publicKey, it.secret) }

    private suspend fun proposeName(name: String): HexKey {
        network.signed(agora) { device ->
            ConfederationProfileManager.proposeChange(device.db, device.room(), device.publicKey, confederation.id, emptyArray(), """{"name":"$name","display_name":"$name"}""").id
        }
        return agora.devices[0].db.confederationDao().getEventsForConfederation(confederation.id)
            .filter { it.kind == ConfederationKinds.PROFILE_CHANGE }.maxBy { it.eventCreatedAt }.id
    }

    private suspend fun states(changeId: HexKey) = network.everyDevice.map { ConfederationProfileManager.status(it.db, changeId)?.state }.toSet()

    @Test
    fun `a change proposed by one group, endorsed by another, is signed and read everywhere`() = runBlocking<Unit> {
        val changeId = proposeName("Atlas of the Coast")
        assertEquals(setOf(ConfederationProfileChangeState.OPEN), states(changeId), "every admin of every group holds it")
        pumpConfederationRoom()
        assertEquals(emptyList(), sweepEverywhere(), "one group's voucher is not enough to start anything")

        network.signed(polis) { ConfederationProfileManager.proposeEndorsement(it.db, it.room(), it.publicKey, changeId).id }
        assertEquals(setOf(ConfederationProfileChangeState.ENDORSED), states(changeId))
        pumpConfederationRoom()

        val started = sweepEverywhere()
        assertEquals(1, started.size, "the first in the order starts the signing, and only they do")
        pumpConfederationRoom()

        network.everyDevice.forEach { device ->
            val attempt = device.db.confederationCeremonyDao().getAttempts(confederation.id, device.publicKey).single()
            assertEquals(ConfederationSigningStage.COMPLETE, attempt.stage, "${device.name}: ${attempt.failureReason}")
            assertTrue(!ConfederationSigningManager.isAwaitingApproval(attempt), "${device.name} was not asked")
            assertEquals(ConfederationProfileChangeState.PUBLISHED, ConfederationProfileManager.status(device.db, changeId)?.state, device.name)
            assertEquals("Atlas of the Coast", ConfederationProfileManager.profiles(device.db, confederation.id).newestProfile?.name(), device.name)
        }

        // Each group's room said what happened, on every one of its admins' devices.
        ekklesia.devices.forEach { device ->
            val lines = device.db.chatMessageDao().getChatMessagesByChatRoomId(ekklesia.roomId).map { it.chatMessage.messageType }
            assertTrue(ChatMessage.TYPE_CONFEDERATION_PROFILE_PROPOSED in lines, "${device.name}: $lines")
            assertTrue(ChatMessage.TYPE_CONFEDERATION_PROFILE_ENDORSED in lines, "${device.name}: $lines")
            assertTrue(ChatMessage.TYPE_CONFEDERATION_PROFILE_PUBLISHED in lines, "${device.name}: $lines")
        }

        // A member of Polis who is no admin: no inbox key, no role, only Polis's room. The charter and
        // the profile reach them from a relay.
        val signed = Event.fromJson(started.single().let { attempt ->
            network.everyDevice.first { it.publicKey == attempt.userPublicKey }.db.confederationCeremonyDao().getAttempt(attempt.id)!!.signedEventJson!!
        })
        val charter = signCharter()
        val watcher = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        val watcherKey = "f".repeat(63) + "1"
        profile(watcher, watcherKey)
        watcher.chatRoomDao().upsert(ChatRoom(id = polis.roomId, userPublicKey = watcherKey, subject = "&Polis", description = null, mlsGroupState = "00"))
        assertTrue(ConfederationManager.record(watcher, charter))
        assertTrue(ConfederationManager.record(watcher, signed))
        assertEquals("Atlas of the Coast", ConfederationProfileManager.profiles(watcher, confederation.id).newestProfile?.name())
        assertEquals(1, watcher.chatMessageDao().getChatMessagesByChatRoomId(polis.roomId).count { it.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_PROFILE_PUBLISHED })
        assertEquals(MetadataEvent.KIND, signed.kind)
    }

    @Test
    fun `a change another group objects to and its proposer withdraws is never signed`() = runBlocking<Unit> {
        val changeId = proposeName("Not Atlas")
        network.signed(ekklesia) { ConfederationProfileManager.proposeObjection(it.db, it.room(), it.publicKey, changeId, "Keep the name").id }
        network.signed(agora) { ConfederationProfileManager.proposeObjection(it.db, it.room(), it.publicKey, changeId).id }
        assertEquals(setOf(ConfederationProfileChangeState.WITHDRAWN), states(changeId))
        pumpConfederationRoom()
        assertEquals(emptyList(), sweepEverywhere())
        network.everyDevice.forEach { assertEquals(null, ConfederationProfileManager.profiles(it.db, confederation.id).newestProfile) }
    }

    // ---- docs/confederation-room-removal.md, Phase 8: a post, end to end, with no room anywhere ----------

    @Test
    fun `a post proposed by one role holder is asked of the others in their groups' rooms, signed, and owed to relays`() = runBlocking<Unit> {
        val proposer = agora.devices[0]
        val attempt = ConfederationSigningManager.propose(
            proposer.db, confederation.id, proposer.publicKey, com.vitorpamplona.quartz.nip10Notes.TextNoteEvent.KIND, emptyArray(),
            "Three groups, one voice", proposer.secret,
        )
        pumpConfederationRoom()

        // Every other role holder is asked, in their own group's room, by a line that is theirs.
        network.groups.forEach { group ->
            group.devices.filter { it !== proposer }.forEach { device ->
                val asked = device.db.chatMessageDao().getChatMessagesByChatRoomId(group.roomId).map { it.chatMessage }
                    .filter { it.messageType == ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED && it.frostSigningSessionId == attempt.id }
                assertEquals(1, asked.size, "${device.name} is asked in ${group.name}'s room")
                ConfederationSigningManager.approve(device.db, attempt.id, device.secret)
            }
        }
        pumpConfederationRoom()

        network.everyDevice.forEach { device ->
            assertEquals(null, device.db.chatRoomDao().findChatRoomById(confederation.id), "${device.name} holds no room of the confederation's")
            val done = device.db.confederationCeremonyDao().getAttempt(attempt.id)
            assertEquals(ConfederationSigningStage.COMPLETE, done?.stage, "${device.name}: ${done?.failureReason}")
            val signed = Event.fromJson(done!!.signedEventJson!!)
            assertEquals("Three groups, one voice", device.db.confederationDao().getEvent(signed.id)?.toEvent()?.content, "filed as the confederation's post")
            assertTrue(device.db.confederationDao().observeUnpublished().first().any { it.id == signed.id }, "${device.name} owes it to relays")
        }
    }

    /** The confederation's charter, signed the direct way its charter still is: proposed by one role holder, approved by the rest. */
    private suspend fun signCharter(): Event {
        val proposer = agora.devices[0]
        val (kind, tags, content) = assertNotNull(ConfederationSigningManager.charterTemplate(proposer.db, confederation.id))
        val attempt = ConfederationSigningManager.propose(proposer.db, confederation.id, proposer.publicKey, kind, tags, content, proposer.secret)
        pumpConfederationRoom()
        network.everyDevice.filter { it !== proposer }.forEach { ConfederationSigningManager.approve(it.db, attempt.id, it.secret) }
        pumpConfederationRoom()
        return Event.fromJson(assertNotNull(proposer.db.confederationCeremonyDao().getAttempt(attempt.id)?.signedEventJson, "the charter is signed"))
    }
}
