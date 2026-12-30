package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import mobi.giza.compose.nostr.MessageTime
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.identity.readingAs
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents

/**
 * What one member's refusal does to a signing session, against a real
 * database and the real manager.
 *
 * A t-of-n key needs t willing members, not n, so a refusal used to do far
 * more than it should: one member pressing "Don't sign" ended the session for
 * everybody, in a group whose whole reason for running a ceremony was that no
 * one member is needed. Now a refusal takes one member out of the n, and the
 * session is abandoned only once fewer than t are left -- in the 2-of-3 group
 * here, on the second refusal and not the first.
 *
 * Every device counts for itself, from the refusals it has received, and the
 * count is checked from both sides: refusals arriving from other members, and
 * this device's own, which is recorded as a decision and published the way an
 * approval publishes a nonce.
 */
class FrostSigningDeclineJvmTest {
    private val participants = 3
    private val threshold = 2

    /** Stands in for a completed ceremony; the test is about refusing, not the DKG. */
    private val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(
        thresholdSecretKey = PrivateKey(
            ByteVector32("1c0ffee0000000000000000000000000000000000000000000000000000000a1")
        ),
        nParticipants = participants,
        threshold = threshold
    )

    private val thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex()

    /** The admin room: the group's key walked to the admin path, which is its id. */
    private val roomId = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)

    private val ceremonyId = "ceremony".padEnd(64, '0')
    private val members = listOf("a", "b", "c").map { it.repeat(64) }
    private val hostKeys = listOf("2a", "2b", "2c").map { it.padEnd(66, '0') }

    private val alice = members[0]
    private val bob = members[1]
    private val carol = members[2]

    /** A member of the room who holds no share: never in the ceremony at all. */
    private val stranger = "d".repeat(64)

    private lateinit var db: GizaDatabase
    private lateinit var room: LocalChatRoom

    @AfterTest
    fun closeDatabase() {
        if (::db.isInitialized) db.close()
    }

    /**
     * One member's device: a room it can sign in, and their share to sign with.
     *
     * [owner] is whose device this is. The share and host key are theirs, and
     * the room is theirs; everything else -- the ceremony, the participant
     * order the signer ids come from -- is the same on every device.
     */
    private suspend fun openDevice(owner: HexKey = alice) {
        db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

        val index = members.indexOf(owner)

        // Profile hangs off a nostr event, and a room off a profile. Neither is
        // anything this test is about; they are the foreign keys in the way.
        val nostrEventId = "e$owner".take(64)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = nostrEventId,
                pubKey = owner,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128)
            )
        )
        db.profileDao().upsert(Profile(publicKey = owner, nostrEventId = nostrEventId))

        val chatRoom = ChatRoom(
            id = roomId,
            userPublicKey = owner,
            subject = "Ekklesia",
            description = SharedKeyDerivation.describe("Admins of the group."),
            mlsGroupState = null
        )
        db.chatRoomDao().upsert(chatRoom)

        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = roomId,
                coordinatorPublicKey = alice,
                userPublicKey = owner,
                threshold = threshold,
                participantCount = participants,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeys[index],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPublicKey,
                secretShare = keyMaterial.secretShares[index].value.toHex(),
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() }
            )
        )

        members.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = ceremonyId,
                    userPublicKey = owner,
                    participantPublicKey = member,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = hostKeys[i]
                )
            )
        }

        room = LocalChatRoom(chatRoom = chatRoom)
    }

    /** Alice proposes, which makes her device the coordinator and agrees on her behalf. */
    private suspend fun propose(): FrostSigningSession = FrostSigningManager.proposeSigning(
        database = db,
        localChatRoom = room,
        userPublicKey = alice,
        kind = 1,
        tags = arrayOf(),
        content = "Something for the group to say"
    )

    /**
     * A session as it sits on a member's device once Alice's proposal has
     * arrived: recorded, awaiting the owner's answer, and nothing published.
     * Written straight to the row so the test can put a device in that state
     * without standing up the inbound path.
     */
    private suspend fun proposalArrivedAt(owner: HexKey): FrostSigningSession {
        val session = FrostSigningSession(
            id = "s".repeat(64),
            chatRoomId = roomId,
            coordinatorPublicKey = alice,
            userPublicKey = owner,
            dkgSessionId = ceremonyId,
            threshold = threshold,
            participantCount = participants,
            signerId = members.indexOf(owner),
            derivationPath = SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH)
        )
        db.frostSigningSessionDao().upsert(session)
        db.frostSigningSessionDao().upsertItems(
            listOf(
                FrostSigningItem(
                    sessionId = session.id,
                    userPublicKey = session.userPublicKey,
                    itemIndex = 0,
                    unsignedEventJson = "{}",
                    eventId = "e".repeat(64),
                    nonceRandom = "f".repeat(64)
                )
            )
        )
        return session
    }

    /** One signing message from [member], as the inbound path would hand it over. */
    private suspend fun receive(
        sessionId: String,
        kind: Kind,
        member: HexKey,
        content: String = "",
        createdAt: Long = Clock.System.now().epochSeconds,
    ) {
        FrostSigningManager.processSigningPayload(
            database = db,
            localChatRoom = room,
            innerEvent = Event(
                // The id is not read by anything here; the inbound path stores the
                // event under it before dispatching, which this test does not do.
                id = "$kind$member".hashCode().toUInt().toString(16).padStart(64, '0'),
                pubKey = member,
                createdAt = createdAt,
                kind = kind,
                tags = FrostSigningEvents.assembleTags(sessionId),
                content = content,
                sig = ""
            ),
            userPublicKey = room.chatRoom.userPublicKey
        )
    }

    private suspend fun refusalFrom(sessionId: String, member: HexKey) =
        receive(sessionId, FrostSigningEvents.DECLINE, member, "Declined to sign")

    private suspend fun session(id: String) = db.frostSigningSessionDao().getSessionById(id, room.chatRoom.userPublicKey)!!

    private suspend fun transcript(type: String) = db.chatMessageDao()
        .getChatMessagesByChatRoomId(roomId)
        .map { it.chatMessage }
        .filter { it.messageType == type }

    /** What this device has queued for the group, of one kind. The room is NIP-17 here. */
    private suspend fun queued(kind: Kind) = db.giftWrapPayloadDao()
        .getByChatRoomAndKinds(roomId, listOf(kind))
        .filter { it.publicKey == room.chatRoom.userPublicKey }

    @Test
    fun `one refusal in a 2-of-3 group leaves the session open`() = runBlocking {
        openDevice()
        val session = propose()

        refusalFrom(session.id, bob)

        // The point of a threshold: Alice and Carol can still sign this without
        // Bob, so his no ends nothing.
        val after = session(session.id)
        assertEquals(FrostSigningStage.COLLECTING_NONCES, after.stage)
        assertNull(after.failureReason)

        // It is on file, counted, and said in the room -- with the arithmetic,
        // so the group can see how close to ending the session now is.
        assertNotNull(db.frostSigningSessionDao().getMessage(session.id, session.userPublicKey, FrostSigningEvents.DECLINE, bob))
        val declined = transcript(ChatMessage.TYPE_FROST_DECLINED)
        assertEquals(1, declined.size)
        assertEquals(bob, declined.single().senderPublicKey)
        assertTrue(declined.single().content.contains("2 could still sign"), declined.single().content)
        assertEquals(emptyList(), transcript(ChatMessage.TYPE_FROST_FAILED))
    }

    /**
     * A refusal heard late is dated when it was sent, not when this device got round to it
     * (docs/message-timestamps.md, Phase 2) -- and so is the end it brings about.
     */
    @Test
    fun `a refusal heard late is dated when it was sent, and so is the abandonment`() = runBlocking {
        openDevice()
        val session = propose()
        val anHourAgo = Clock.System.now().epochSeconds - 3_600
        val halfAnHourAgo = anHourAgo + 1_800

        receive(session.id, FrostSigningEvents.DECLINE, bob, "Declined to sign", createdAt = anHourAgo)
        receive(session.id, FrostSigningEvents.DECLINE, carol, "Declined to sign", createdAt = halfAnHourAgo)

        assertEquals(Instant.fromEpochSeconds(anHourAgo), transcript(ChatMessage.TYPE_FROST_DECLINED).single().createdAt)
        assertEquals(Instant.fromEpochSeconds(halfAnHourAgo), transcript(ChatMessage.TYPE_FROST_FAILED).single().createdAt)
    }

    @Test
    fun `a refusal dated in the future is held to arrival plus the skew`() = runBlocking {
        openDevice()
        val session = propose()
        val before = Clock.System.now()

        receive(session.id, FrostSigningEvents.DECLINE, bob, "Declined to sign", createdAt = before.epochSeconds + 86_400)

        val line = transcript(ChatMessage.TYPE_FROST_DECLINED).single()
        assertTrue(
            line.createdAt <= Clock.System.now().plus(MessageTime.MAX_FUTURE_SKEW_SECONDS.seconds),
            "a day-ahead claim was believed: ${line.createdAt}",
        )
        assertTrue(line.createdAt >= before, "held back too far: ${line.createdAt}")
    }

    @Test
    fun `the second refusal is the one that abandons it`() = runBlocking {
        openDevice()
        val session = propose()

        refusalFrom(session.id, bob)
        refusalFrom(session.id, carol)

        // Alice alone is fewer than the two it takes.
        val after = session(session.id)
        assertEquals(FrostSigningStage.FAILED, after.stage)
        assertEquals(
            "Abandoned: 2 of 3 members declined to sign, leaving fewer than the 2 it takes.",
            after.failureReason
        )

        // Bob's refusal was one the session survived and reads as one; Carol's
        // is the one that ended it, and says both things. Nothing is blamed on
        // a member for what was the group's arithmetic -- there is no FAILURE
        // on the wire, because every device reaches the same count on its own.
        val declined = transcript(ChatMessage.TYPE_FROST_DECLINED)
        assertEquals(listOf(bob), declined.map { it.senderPublicKey })

        val failed = transcript(ChatMessage.TYPE_FROST_FAILED)
        assertEquals(listOf(carol), failed.map { it.senderPublicKey })
        assertTrue(failed.single().content.startsWith("declined to sign."), failed.single().content)
        assertTrue(failed.single().content.contains("abandoned"), failed.single().content)
        assertEquals(emptyList(), queued(FrostSigningEvents.FAILURE))
    }

    @Test
    fun `a redelivered refusal is counted once`() = runBlocking {
        openDevice()
        val session = propose()

        // Relays redeliver, and a member catching up replays their backlog.
        // The same no twice is still one member out of the n.
        refusalFrom(session.id, bob)
        refusalFrom(session.id, bob)

        assertEquals(FrostSigningStage.COLLECTING_NONCES, session(session.id).stage)
        assertEquals(1, transcript(ChatMessage.TYPE_FROST_DECLINED).size)
    }

    @Test
    fun `a refusal from somebody who holds no share takes nobody out of the n`() = runBlocking {
        openDevice()
        val session = propose()

        // A subgroup's ceremony runs in the parent's room over a subset of it,
        // so a signing message can come from a member who was never in the
        // ceremony. They could not have signed, so their refusing to changes
        // what the key can do by nothing.
        refusalFrom(session.id, bob)
        refusalFrom(session.id, stranger)

        assertEquals(FrostSigningStage.COLLECTING_NONCES, session(session.id).stage)
        assertNull(db.frostSigningSessionDao().getMessage(session.id, session.userPublicKey, FrostSigningEvents.DECLINE, stranger))
        assertEquals(listOf(bob), transcript(ChatMessage.TYPE_FROST_DECLINED).map { it.senderPublicKey })
    }

    @Test
    fun `refusals arriving after the group has signed abandon nothing`() = runBlocking {
        openDevice()
        val session = propose()
        db.frostSigningSessionDao().upsert(session(session.id).copy(stage = FrostSigningStage.COMPLETE))

        // Bob and Carol each said no before their device had seen the
        // signature. What they refused no longer needed them, and a signature
        // that exists is not un-made by anything that arrives afterwards.
        refusalFrom(session.id, bob)
        refusalFrom(session.id, carol)

        assertEquals(FrostSigningStage.COMPLETE, session(session.id).stage)
        assertEquals(emptyList(), transcript(ChatMessage.TYPE_FROST_FAILED))
    }

    @Test
    fun `a failure arriving after the group has signed abandons nothing either`() = runBlocking {
        openDevice()
        val session = propose()
        db.frostSigningSessionDao().upsert(session(session.id).copy(stage = FrostSigningStage.COMPLETE))

        // The same guard, for the message a build predating the refusal kind
        // still sends when its owner declines: it used to flip a finished
        // session to failed, reporting a signature that exists as one that
        // does not.
        receive(session.id, FrostSigningEvents.FAILURE, bob, "Declined to sign")

        assertEquals(FrostSigningStage.COMPLETE, session(session.id).stage)
        assertEquals(emptyList(), transcript(ChatMessage.TYPE_FROST_FAILED))
    }

    @Test
    fun `an old build's refusal still ends the session, as it always did`() = runBlocking {
        openDevice()
        val session = propose()

        // A device that predates the refusal kind sends a FAILURE when its
        // owner declines, and there is no telling that apart from a fault.
        // It is honoured as the abandonment it always was rather than guessed
        // at; the cost of a mixed-version group is the old behaviour, not a
        // stall.
        receive(session.id, FrostSigningEvents.FAILURE, bob, "Declined to sign")

        assertEquals(FrostSigningStage.FAILED, session(session.id).stage)
    }

    @Test
    fun `declining on this device says so, and leaves the session open`() = runBlocking {
        openDevice(owner = bob)
        val session = proposalArrivedAt(bob)

        FrostSigningManager.decline(db, room, session.id, bob)

        // Bob's answer is on his row, published to the group, and counted on
        // his own device the way it will be on every other. The session is
        // still open around him: Alice and Carol can sign it.
        val after = session(session.id)
        assertNotNull(after.signDeclinedAt)
        assertNull(after.signApprovedAt)
        assertEquals(FrostSigningStage.COLLECTING_NONCES, after.stage)
        assertNotNull(db.frostSigningSessionDao().getMessage(session.id, session.userPublicKey, FrostSigningEvents.DECLINE, bob))
        assertEquals(1, queued(FrostSigningEvents.DECLINE).size)
        assertEquals(emptyList(), queued(FrostSigningEvents.NONCE))
        assertEquals(emptyList(), queued(FrostSigningEvents.FAILURE))

        // He is not asked again: the decision was his to make once.
        assertFalse(FrostSigningManager.isAwaitingApproval(after, db.frostSigningSessionDao().getItems(session.id, session.userPublicKey)))

        val declined = transcript(ChatMessage.TYPE_FROST_DECLINED).single()
        assertTrue(declined.isUserMessage)

        // Carol's refusal, arriving afterwards, is the second of two -- and the
        // one that ends it, on Bob's device as on everybody's.
        refusalFrom(session.id, carol)
        assertEquals(FrostSigningStage.FAILED, session(session.id).stage)
        assertEquals(listOf(carol), transcript(ChatMessage.TYPE_FROST_FAILED).map { it.senderPublicKey })
    }

    @Test
    fun `declining on this device as the last member who could is what abandons it`() = runBlocking {
        openDevice(owner = bob)
        val session = proposalArrivedAt(bob)

        refusalFrom(session.id, carol)
        assertEquals(FrostSigningStage.COLLECTING_NONCES, session(session.id).stage)

        FrostSigningManager.decline(db, room, session.id, bob)

        // The refusal still goes out -- the others count it the same way -- and
        // the ending is written in Bob's own name, since his was the answer that
        // settled it.
        assertEquals(FrostSigningStage.FAILED, session(session.id).stage)
        assertEquals(1, queued(FrostSigningEvents.DECLINE).size)
        assertEquals(emptyList(), queued(FrostSigningEvents.FAILURE))
        assertTrue(transcript(ChatMessage.TYPE_FROST_FAILED).single().isUserMessage)
    }

    @Test
    fun `a refusal decided but never sent goes out on the next message`() = runBlocking {
        openDevice(owner = bob)
        val session = proposalArrivedAt(bob)

        // The device died between writing the decision and publishing it: the
        // row says Bob refused and nothing of his is on file or on the wire.
        db.frostSigningSessionDao().upsert(session.copy(signDeclinedAt = Clock.System.now()))
        assertEquals(emptyList(), queued(FrostSigningEvents.DECLINE))

        // Any message advancing the session is enough -- the same way a nonce
        // an approval never got to publish goes out on the next pass.
        receive(session.id, FrostSigningEvents.NONCE, carol, "00".repeat(66))

        assertEquals(1, queued(FrostSigningEvents.DECLINE).size)
        assertNotNull(db.frostSigningSessionDao().getMessage(session.id, session.userPublicKey, FrostSigningEvents.DECLINE, bob))
        assertEquals(FrostSigningStage.COLLECTING_NONCES, session(session.id).stage)
    }

    @Test
    fun `who can answer is read off the ceremony, not off the room`() = runBlocking {
        openDevice()
        val session = propose()

        // A member invited to the room after the key was made holds no share:
        // the proposal is dropped before it becomes a session on their device,
        // and no refusal or nonce of theirs would count. What the screen lists
        // is who put a host key into the ceremony -- the same rows the manager
        // places signer ids over -- and the room's roster is never consulted.
        val shareHolders = DatabaseFrostSigningRepository(db, this, readingAs(room.chatRoom.userPublicKey))
            .observeShareHolders(session.dkgSessionId)
            .first()

        assertEquals(setOf(alice, bob, carol), shareHolders)
    }

    @Test
    fun `a refusal after an approval is ignored`() = runBlocking {
        openDevice(owner = bob)
        val session = proposalArrivedAt(bob)

        FrostSigningManager.approve(db, room, session.id, bob)
        FrostSigningManager.decline(db, room, session.id, bob)

        // A stale screen cannot take back a nonce that has gone out. The session
        // holds one answer from this device, and it is the first one.
        val after = session(session.id)
        assertNotNull(after.signApprovedAt)
        assertNull(after.signDeclinedAt)
        assertEquals(emptyList(), queued(FrostSigningEvents.DECLINE))
    }

    @Test
    fun `M3 - nonparticipant FAILURE, NONCE, and PARTIAL_SIGNATURE are ignored by FROST signing`() = runBlocking {
        openDevice()
        val session = propose()

        receive(session.id, FrostSigningEvents.NONCE, stranger, "00".repeat(66))
        receive(session.id, FrostSigningEvents.PARTIAL_SIGNATURE, stranger, "11".repeat(32))
        receive(session.id, FrostSigningEvents.FAILURE, stranger, "Spoofed abort")

        assertEquals(FrostSigningStage.COLLECTING_NONCES, session(session.id).stage)
        assertNull(session(session.id).failureReason)
        assertNull(db.frostSigningSessionDao().getMessage(session.id, session.userPublicKey, FrostSigningEvents.NONCE, stranger))
        assertNull(db.frostSigningSessionDao().getMessage(session.id, session.userPublicKey, FrostSigningEvents.PARTIAL_SIGNATURE, stranger))
        assertTrue(transcript(ChatMessage.TYPE_FROST_FAILED).isEmpty())
    }

    @Test
    fun `M3 - nonparticipant HOST_KEY, ROUND_1, and ROUND_2 are ignored by ChillDKG`() = runBlocking {
        openDevice()
        val dkgId = "dkg".padEnd(64, '0')
        val aliceSecret = ByteArray(32) { 7 }
        val activeSession = DkgSession(
            id = dkgId,
            chatRoomId = roomId,
            coordinatorPublicKey = alice,
            userPublicKey = alice,
            threshold = 2,
            participantCount = 3,
            participantPublicKeys = DkgSession.formatParticipants(setOf(alice, bob, carol)),
            stage = DkgRitualStage.COLLECTING_HOST_KEYS,
            hostPublicKey = hostKeys[0],
            round1Random = "1".repeat(64),
            round2AuxRandom = "2".repeat(64),
        )
        db.dkgSessionDao().upsert(activeSession)

        for (kind in listOf(DkgRitualEvents.HOST_KEY, DkgRitualEvents.ROUND_1, DkgRitualEvents.ROUND_2)) {
            ChillDkgRitualManager.processRitualPayload(
                database = db,
                localChatRoom = room,
                innerEvent = Event(
                    id = "s$kind".hashCode().toUInt().toString(16).padStart(64, '0'),
                    pubKey = stranger,
                    createdAt = Clock.System.now().epochSeconds,
                    kind = kind,
                    tags = DkgRitualEvents.assembleTags(dkgId),
                    content = "02" + "9".repeat(64),
                    sig = "",
                ),
                userPublicKey = alice,
                nostrPrivateKey = aliceSecret,
            )
            assertNull(
                db.dkgSessionDao().getMessage(dkgId, alice, kind, stranger),
                "nonparticipant DKG message kind $kind should not be stored",
            )
        }
        assertEquals(DkgRitualStage.COLLECTING_HOST_KEYS, db.dkgSessionDao().getSessionById(dkgId, alice)!!.stage)
    }

    @Test
    fun `M3 - late FAILURE or DECLINE cannot override an open FROST session with verified signatures`() = runBlocking {
        openDevice()
        val session = propose()
        val item = db.frostSigningSessionDao().getItems(session.id, session.userPublicKey).single()

        // Produce a valid Schnorr signature under the room's derived threshold key and store it
        // on the item while the session row is still in COLLECTING_NONCES (before advance/complete).
        val derived = SharedKeyDerivation.derive(thresholdPublicKey)
        val groupSecret = PrivateKey(ByteVector32("1c0ffee0000000000000000000000000000000000000000000000000000000a1"))
        val tweakedSecret = derived.tweaks.fold(groupSecret) { key, tweak ->
            val evenKey = if (key.publicKey().isEven()) key else -key
            evenKey + PrivateKey(tweak)
        }
        val validSig = com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(
            data = item.eventId.hexToByteArray(),
            privKey = tweakedSecret.value.toByteArray(),
        ).toHex()
        db.frostSigningSessionDao().upsertItems(listOf(item.copy(signature = validSig)))

        // A participant's late FAILURE or threshold-crossing DECLINE must NOT mark the session FAILED;
        // instead advance() completes it cleanly.
        receive(session.id, FrostSigningEvents.FAILURE, bob, "Late abort")
        assertEquals(FrostSigningStage.COMPLETE, session(session.id).stage)
        assertNull(session(session.id).failureReason)
        assertTrue(transcript(ChatMessage.TYPE_FROST_FAILED).isEmpty())
    }

    @Test
    fun `M3 - rotation failRotated completes instead of stranding an unanswered open session with verified signatures`() = runBlocking {
        // Simulate a crash on an unanswered non-coordinator device (bob) right between applySignatures()
        // and advance()/complete(): items hold a real unsigned event + valid Schnorr signature,
        // signApprovedAt/signDeclinedAt are both null, and stage is still open.
        openDevice(owner = bob)
        val session = proposalArrivedAt(bob)
        val derived = SharedKeyDerivation.derive(thresholdPublicKey)
        val createdAt = Clock.System.now().epochSeconds
        val unsignedId = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(
            derived.hex, createdAt, 1, emptyArray(), "Signed before rotation"
        )
        val unsignedEvent = Event(unsignedId, derived.hex, createdAt, 1, emptyArray(), "Signed before rotation", "")

        val groupSecret = PrivateKey(ByteVector32("1c0ffee0000000000000000000000000000000000000000000000000000000a1"))
        val tweakedSecret = derived.tweaks.fold(groupSecret) { key, tweak ->
            val evenKey = if (key.publicKey().isEven()) key else -key
            evenKey + PrivateKey(tweak)
        }
        val validSig = com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(
            data = unsignedId.hexToByteArray(),
            privKey = tweakedSecret.value.toByteArray(),
        ).toHex()
        val item = db.frostSigningSessionDao().getItems(session.id, session.userPublicKey).single()
        db.frostSigningSessionDao().upsertItems(
            listOf(
                item.copy(
                    unsignedEventJson = unsignedEvent.toJson(),
                    eventId = unsignedId,
                    signature = validSig,
                )
            )
        )

        assertNull(session(session.id).signApprovedAt)
        assertNull(session(session.id).signDeclinedAt)
        assertFalse(FrostSigningManager.isAwaitingApproval(session(session.id), db.frostSigningSessionDao().getItems(session.id, session.userPublicKey)))

        // Share rotation calls failRotated() for older-generation sessions before wiping shares.
        // Instead of failing or leaving the signed session stranded open, it must complete and apply it.
        FrostSigningManager.failRotated(db, session.dkgSessionId, session.userPublicKey, (session.generation ?: 0) + 1)

        val after = session(session.id)
        assertEquals(FrostSigningStage.COMPLETE, after.stage, "rotation must complete an already-signed session")
        assertNull(after.failureReason)
        assertTrue(transcript(ChatMessage.TYPE_FROST_FAILED).isEmpty())
        assertEquals(1, transcript(ChatMessage.TYPE_FROST_COMPLETE).size)
    }

    @Test
    fun `M3 - generation-0 ceremony with unauthorized legacy HOST_KEY row does not shift signerIds or authorize stranger FAILURE`() = runBlocking {
        openDevice(owner = alice)
        val key = db.dkgSessionDao().getSessionById(ceremonyId, alice)!!
        db.dkgSessionDao().upsert(
            key.copy(participantPublicKeys = DkgSession.formatParticipants(setOf(alice, bob, carol)))
        )
        // Inject a pre-upgrade unauthorized HOST_KEY row whose host key sorts BEFORE alice/bob/carol.
        db.dkgSessionDao().upsert(
            DkgParticipantMessage(
                sessionId = ceremonyId,
                userPublicKey = alice,
                participantPublicKey = stranger,
                kind = DkgRitualEvents.HOST_KEY,
                payload = "00".padEnd(66, '0'),
            )
        )

        val updatedKey = db.dkgSessionDao().getSessionById(ceremonyId, alice)!!
        val shares = assertNotNull(ShareGenerations.at(db, updatedKey, 0))
        assertEquals(mapOf(alice to 0, bob to 1, carol to 2), shares.signerIds)
        assertEquals(mapOf(alice to 0, bob to 1, carol to 2), shares.participantIds)
        assertFalse(stranger in shares.participantIds)

        val session = propose()
        receive(session.id, FrostSigningEvents.FAILURE, stranger, "Spoofed abort via legacy HOST_KEY")
        assertEquals(FrostSigningStage.COLLECTING_NONCES, session(session.id).stage)
        assertNull(session(session.id).failureReason)
        assertTrue(transcript(ChatMessage.TYPE_FROST_FAILED).isEmpty())
    }

    @Test
    fun `M3 - crash-then-resume completes unanswered open sessions holding verified signatures`() = runBlocking {
        // 1. Room resume sweep (`resumeAnswered`) completes an unanswered signed session.
        openDevice(owner = bob)
        val session1 = proposalArrivedAt(bob)
        val derived = SharedKeyDerivation.derive(thresholdPublicKey)
        val groupSecret = PrivateKey(ByteVector32("1c0ffee0000000000000000000000000000000000000000000000000000000a1"))
        val tweakedSecret = derived.tweaks.fold(groupSecret) { key, tweak ->
            val evenKey = if (key.publicKey().isEven()) key else -key
            evenKey + PrivateKey(tweak)
        }
        val createdAt1 = Clock.System.now().epochSeconds
        val id1 = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(
            derived.hex, createdAt1, 1, emptyArray(), "Signed before crash (room resume)"
        )
        val event1 = Event(id1, derived.hex, createdAt1, 1, emptyArray(), "Signed before crash (room resume)", "")
        val sig1 = com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(
            data = id1.hexToByteArray(),
            privKey = tweakedSecret.value.toByteArray(),
        ).toHex()
        val item1 = db.frostSigningSessionDao().getItems(session1.id, session1.userPublicKey).single()
        db.frostSigningSessionDao().upsertItems(
            listOf(item1.copy(unsignedEventJson = event1.toJson(), eventId = id1, signature = sig1))
        )

        assertNull(session(session1.id).signApprovedAt)
        assertNull(session(session1.id).signDeclinedAt)
        assertFalse(FrostSigningManager.isAwaitingApproval(session(session1.id), db.frostSigningSessionDao().getItems(session1.id, session1.userPublicKey)))

        FrostSigningManager.resumeAnswered(db, room, bob)
        assertEquals(FrostSigningStage.COMPLETE, session(session1.id).stage, "resumeAnswered must complete unanswered signed sessions")
        assertTrue(transcript(ChatMessage.TYPE_FROST_FAILED).isEmpty())
        assertEquals(1, transcript(ChatMessage.TYPE_FROST_COMPLETE).size)

        // 2. Global startup sweep (`resumeVouched`) also completes an unanswered signed session.
        val session2 = FrostSigningSession(
            id = "t".repeat(64),
            chatRoomId = roomId,
            coordinatorPublicKey = alice,
            userPublicKey = bob,
            dkgSessionId = ceremonyId,
            threshold = threshold,
            participantCount = participants,
            signerId = members.indexOf(bob),
            derivationPath = SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH),
        )
        val createdAt2 = createdAt1 + 1
        val id2 = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(
            derived.hex, createdAt2, 1, emptyArray(), "Signed before crash (global resume)"
        )
        val event2 = Event(id2, derived.hex, createdAt2, 1, emptyArray(), "Signed before crash (global resume)", "")
        val sig2 = com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(
            data = id2.hexToByteArray(),
            privKey = tweakedSecret.value.toByteArray(),
        ).toHex()
        db.frostSigningSessionDao().upsert(session2)
        db.frostSigningSessionDao().upsertItems(
            listOf(
                FrostSigningItem(
                    sessionId = session2.id,
                    userPublicKey = session2.userPublicKey,
                    itemIndex = 0,
                    unsignedEventJson = event2.toJson(),
                    eventId = id2,
                    nonceRandom = "f".repeat(64),
                    signature = sig2,
                )
            )
        )

        val resumed = FrostSigningManager.resumeVouched(db, bob)
        assertEquals(1, resumed)
        assertEquals(FrostSigningStage.COMPLETE, session(session2.id).stage, "resumeVouched must complete unanswered signed sessions")
    }
}
