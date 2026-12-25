package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.frost.PromotionEvents

/**
 * Which promotion offers are waiting on whom. docs/member-admin-promotion.md,
 * Phase 8: an offer waits on the member until they accept it, and an accepted
 * offer waits on the device that made it until it is proposed -- once.
 */
class PromotionOffersJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val aliceStandIn = MarmotStandIn()
    private val erinStandIn = MarmotStandIn()
    private val alice = aliceStandIn.hex
    private val erin = erinStandIn.hex
    private lateinit var roomId: String
    private lateinit var group: MlsGroup
    private lateinit var erinIncarnation: String
    private var erinParticipantRowId: Long = 0L

    private suspend fun room(withMlsState: Boolean = true, erinJoinedEpoch: Long? = 1L) {
        MarmotStandIn.seedProfile(db, alice, "Alice")
        MarmotStandIn.seedProfile(db, erin, "Erin")
        val routingId = aliceStandIn.createGroup("keyed")
        val erinBundle = erinStandIn.makeBundle()
        aliceStandIn.commitLocally(routingId) {
            aliceStandIn.manager.addMember(routingId, erinBundle.keyPackage.toTlsBytes())
        }
        roomId = routingId
        group = assertNotNull(aliceStandIn.manager.getGroup(routingId))
        val stateBytes = group.saveState().encodeTls()
        erinIncarnation = assertNotNull(PromotionManager.memberIncarnation(group, erin, erinJoinedEpoch ?: 1L))
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = erin,
                subject = "keyed",
                description = null,
                mlsGroupState = if (withMlsState) stateBytes.toHex() else null,
            ),
        )
        db.participantDao().upsert(
            listOf(
                Participant(
                    chatRoomId = roomId,
                    participantPublicKey = alice,
                    relayHint = null,
                    joinedEpoch = 0L,
                ),
                Participant(
                    chatRoomId = roomId,
                    participantPublicKey = erin,
                    relayHint = null,
                    joinedEpoch = erinJoinedEpoch,
                ),
            ),
        )
        erinParticipantRowId = db.participantDao().findParticipantsByChatRoomId(roomId)
            .single { it.participantPublicKey == erin }.id
    }

    private suspend fun updateErinJoinedEpoch(joinedEpoch: Long?) {
        val current = db.participantDao().findParticipantsByChatRoomId(roomId)
            .single { it.id == erinParticipantRowId }
        db.participantDao().upsert(listOf(current.copy(joinedEpoch = joinedEpoch)))
    }

    private fun validOfferTags(incarnation: String? = erinIncarnation, offerEpoch: Long? = group.epoch): Array<Array<String>> =
        PromotionEvents.offerTags(
            chatRoomId = roomId,
            target = erin,
            memberIncarnation = incarnation,
            offerEpoch = offerEpoch,
        )

    private fun validAcceptTags(
        offerId: String = "a".repeat(64),
        hostKey: String = "02" + "c".repeat(64),
        incarnation: String? = erinIncarnation,
        offerEpoch: Long? = group.epoch,
    ): Array<Array<String>> =
        PromotionEvents.acceptTags(
            chatRoomId = roomId,
            offerId = offerId,
            hostPublicKey = hostKey,
            memberIncarnation = incarnation,
            offerEpoch = offerEpoch,
        )

    private suspend fun said(id: Char, by: String, kind: Int, tags: Array<Array<String>>, at: Long) =
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = id.toString().repeat(64),
                publicKey = by,
                kind = kind,
                tags = tags,
                content = "",
                chatRoomId = roomId,
                createdAt = Instant.fromEpochSeconds(at),
            ),
        )

    @Test
    fun `an offer waits on the member until they accept it`() = runBlocking {
        room()
        said('a', alice, PromotionEvents.OFFER, validOfferTags(), 1)

        assertEquals(PromotionManager.Offer("a".repeat(64), alice), PromotionManager.pendingOffer(db, roomId, erin))
        assertNull(PromotionManager.pendingOffer(db, roomId, alice), "an offer to Erin was shown to Alice")

        said('b', erin, PromotionEvents.ACCEPT, validAcceptTags(), 2)
        assertNull(PromotionManager.pendingOffer(db, roomId, erin), "an accepted offer still asked")
    }

    /** Who the member rows say has already been asked. docs/member-row-actions.md, Phase 5. */
    @Test
    fun `whoever was offered admin and has not answered has already been asked`() = runBlocking {
        room()
        assertEquals(emptySet(), PromotionManager.unansweredOfferTargets(db, roomId))

        said('a', alice, PromotionEvents.OFFER, validOfferTags(), 1)
        assertEquals(setOf(erin), PromotionManager.unansweredOfferTargets(db, roomId))

        // An acceptance by somebody else answers nothing.
        said('c', alice, PromotionEvents.ACCEPT, validAcceptTags(hostKey = "02" + "d".repeat(64)), 2)
        assertEquals(setOf(erin), PromotionManager.unansweredOfferTargets(db, roomId), "Alice answered Erin's offer")

        said('b', erin, PromotionEvents.ACCEPT, validAcceptTags(), 3)
        assertEquals(emptySet(), PromotionManager.unansweredOfferTargets(db, roomId), "an accepted offer still waited")
    }

    @Test
    fun `an accepted offer is the offerer's to propose, once`() = runBlocking {
        room()
        said('a', alice, PromotionEvents.OFFER, validOfferTags(), 1)
        assertTrue(PromotionManager.acceptedOffers(db, alice).isEmpty(), "proposed before it was accepted")

        // Accepted by somebody else first: not an acceptance.
        said('c', alice, PromotionEvents.ACCEPT, validAcceptTags(), 2)
        assertTrue(PromotionManager.acceptedOffers(db, alice).isEmpty(), "the offerer accepted on the member's behalf")

        said('b', erin, PromotionEvents.ACCEPT, validAcceptTags(), 3)
        assertEquals(listOf("a".repeat(64)), PromotionManager.acceptedOffers(db, alice).map { it.first.id })
        assertTrue(PromotionManager.acceptedOffers(db, erin).isEmpty(), "the member was asked to propose their own promotion")

        db.governanceProposalDao().upsert(
            GovernanceProposal(
                id = "d".repeat(64), chatRoomId = roomId, routingId = roomId, epoch = 1, frostSigningSessionId = "s",
                commitEventId = "e".repeat(64), commitEventJson = "{}", priorStateHex = "", pendingStateHex = "",
                promotionOfferId = "a".repeat(64),
            ),
        )
        assertTrue(PromotionManager.acceptedOffers(db, alice).isEmpty(), "proposed twice")

        // A proposal the group moved past frees the offer to be proposed again.
        db.governanceProposalDao().upsert(db.governanceProposalDao().getById("d".repeat(64))!!.copy(stage = GovernanceProposalStage.STALE))
        assertEquals(1, PromotionManager.acceptedOffers(db, alice).size)
    }

    @Test
    fun `M2 residual - missing group or missing joinedEpoch or missing offerEpoch fails closed and v3 incarnations bind joinedEpoch`() = runBlocking {
        room()

        // 1. v3 memberIncarnation binds joinedEpoch alongside leafIndex + signatureKey + identity,
        //    so a same-leaf / same-signatureKey remove+re-add at a higher joinedEpoch never collides.
        val incEpoch1 = assertNotNull(PromotionManager.memberIncarnation(group, erin, joinedEpoch = 1L))
        val incEpoch3 = assertNotNull(PromotionManager.memberIncarnation(group, erin, joinedEpoch = 3L))
        assertTrue(incEpoch1.startsWith("v3:1:"))
        assertTrue(incEpoch3.startsWith("v3:3:"))
        assertNotEquals(incEpoch1, incEpoch3)

        // 2. Missing offer_epoch tag fails closed even with valid incarnation & live group.
        said('m', alice, PromotionEvents.OFFER, validOfferTags(offerEpoch = null), 10)
        assertNull(PromotionManager.pendingOffer(db, roomId, erin))
        assertEquals(emptySet(), PromotionManager.unansweredOfferTargets(db, roomId))

        // 3. Seed a valid offer at joinedEpoch = 1.
        said('a', alice, PromotionEvents.OFFER, validOfferTags(), 20)
        assertEquals("a".repeat(64), PromotionManager.pendingOffer(db, roomId, erin)?.id)

        // 4. Null out Participant.joinedEpoch -> all guards & accept() fail closed.
        updateErinJoinedEpoch(null)
        assertNull(PromotionManager.pendingOffer(db, roomId, erin), "Missing joinedEpoch must fail closed")
        assertEquals(emptySet(), PromotionManager.unansweredOfferTargets(db, roomId))
        val localWithoutJoinedEpoch = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        assertFailsWith<IllegalArgumentException> {
            PromotionManager.accept(db, localWithoutJoinedEpoch, erin, ByteArray(32) { 1 }, "a".repeat(64))
        }

        // Restore joinedEpoch = 1 and add valid acceptance.
        updateErinJoinedEpoch(1L)
        said('b', erin, PromotionEvents.ACCEPT, validAcceptTags(), 21)
        assertEquals(listOf("a".repeat(64)), PromotionManager.acceptedOffers(db, alice).map { it.first.id })

        // 5. Advance joinedEpoch (simulating remove + re-add at epoch 3 with same leaf/key) -> stale offer rejected.
        updateErinJoinedEpoch(3L)
        assertTrue(
            PromotionManager.acceptedOffers(db, alice).isEmpty(),
            "Re-added member with higher joinedEpoch must invalidate pre-removal offer",
        )

        // 6. Restore joinedEpoch = 1, then clear mlsGroupState (and MlsGroupCache) -> acceptedOffers fails closed.
        updateErinJoinedEpoch(1L)
        val savedHex = assertNotNull(db.chatRoomDao().getMlsGroupState(roomId))
        db.chatRoomDao().updateMlsGroupState(roomId, null)
        MlsGroupCache.clear()
        assertTrue(
            PromotionManager.acceptedOffers(db, alice).isEmpty(),
            "Missing live MLS group must fail closed rather than skipping incarnation/epoch checks",
        )

        // Restoring MLS state re-validates the offer cleanly.
        val restored = MlsGroup.restore(MlsGroupState.decodeTls(savedHex.hexToByteArray())).saveState().encodeTls().toHex()
        db.chatRoomDao().updateMlsGroupState(roomId, restored)
        assertEquals(listOf("a".repeat(64)), PromotionManager.acceptedOffers(db, alice).map { it.first.id })
    }

    @Test
    fun `propose validates offer and acceptance invariants and acceptedOffers rejects cross-room acceptance`() = runBlocking {
        room(withMlsState = true, erinJoinedEpoch = 1L)
        said('a', alice, PromotionEvents.OFFER, validOfferTags(), 20)
        said('b', erin, PromotionEvents.ACCEPT, validAcceptTags(), 21)

        val localRoom = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        val offer = assertNotNull(db.marmotInnerEventDao().getById("a".repeat(64)))
        val accept = assertNotNull(db.marmotInnerEventDao().getById("b".repeat(64)))

        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, localRoom, alice, offer.copy(kind = PromotionEvents.ACCEPT), accept)
        }
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, localRoom, alice, offer.copy(chatRoomId = "other-room"), accept)
        }
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, localRoom, alice, offer.copy(publicKey = erin), accept)
        }
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, localRoom, alice, offer, accept.copy(kind = PromotionEvents.OFFER))
        }
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, localRoom, alice, offer, accept.copy(chatRoomId = "other-room"))
        }
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, localRoom, alice, offer, accept.copy(publicKey = alice))
        }
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, localRoom, alice, offer, accept.copy(tags = validAcceptTags(offerId = "f".repeat(64))))
        }

        // Cross-room ACCEPT must also be excluded by acceptedOffers.
        db.marmotInnerEventDao().upsert(accept.copy(chatRoomId = "other-room"))
        assertTrue(
            PromotionManager.acceptedOffers(db, alice).isEmpty(),
            "acceptedOffers must ignore an ACCEPT recorded under a different chatRoomId",
        )
    }
}
