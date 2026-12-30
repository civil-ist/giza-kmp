package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.ui.composable.formatStoredSecretNpub
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.tags.FrostKeyTag
import mobi.giza.compose.nostr.frost.tags.FrostSessionIdTag
import mobi.giza.compose.nostr.frost.tags.FrostSilentMembersTag
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretStatement
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/**
 * A secret belongs to the room that holds it. The same admins sit in more than one group, so
 * without the room bound to every check, a second group's key -- signed by the very same
 * people -- could retire, record, fail or open a secret the first group holds.
 */
class StoredSecretCrossRoomJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2)

    /** A second group with the same three admins, and its own key. */
    private val otherRoomId = "0ther".padEnd(64, 'b')
    private val otherKeyId = "other-ceremony".padEnd(64, '0')
    private val otherMaterial = Frost.trustedDealerKeygen(PrivateKey(ByteVector32("0".repeat(63) + "7")), 3, 2)

    @AfterTest
    fun close() {
        network.close()
    }

    private suspend fun held(type: StoredSecretType): StoredSecret {
        val alice = network.all().first()
        val secret = if (type == StoredSecretType.NSEC) KeyPair().privKey!!.toHex() else "the wifi password"
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, type, "Treasury", secret)
        network.pump()
        network.approveAllSigning()
        network.devices.forEach { assertEquals(StoredSecretState.HELD, it.secret(dealt.id)!!.state) }
        return dealt
    }

    /** The second group, on [device]: its room, and its completed key. */
    private suspend fun otherRoom(device: StoredSecretNetwork.Device): Pair<LocalChatRoom, DkgSession> {
        val room = ChatRoom(id = otherRoomId, userPublicKey = device.publicKey, subject = "Other", description = SharedKeyDerivation.describe("Admins."), mlsGroupState = "00")
        device.db.chatRoomDao().upsert(room)
        val key = DkgSession(
            id = otherKeyId,
            chatRoomId = otherRoomId,
            coordinatorPublicKey = network.members.first(),
            userPublicKey = device.publicKey,
            threshold = 2,
            participantCount = 3,
            stage = DkgRitualStage.COMPLETE,
            hostPublicKey = network.hostKeys[device.index],
            round1Random = "1".repeat(64),
            round2AuxRandom = "2".repeat(64),
            thresholdPublicKey = otherMaterial.thresholdPublicKey.value.toHex(),
            secretShare = otherMaterial.secretShares[network.idOf[device.index]].value.toHex(),
            publicShares = otherMaterial.publicShares.joinToString(",") { it.value.toHex() },
            participantPublicKeys = DkgSession.formatParticipants(network.holders.toSet()),
        )
        device.db.dkgSessionDao().upsert(key)
        network.holders.forEachIndexed { i, member ->
            device.db.dkgSessionDao().upsert(DkgParticipantMessage(sessionId = otherKeyId, userPublicKey = device.publicKey, participantPublicKey = member, kind = DkgRitualEvents.HOST_KEY, payload = network.hostKeys[i]))
        }
        return LocalChatRoom(chatRoom = room) to key
    }

    private fun event(kind: Int, author: String, content: String, tags: Array<Array<String>> = emptyArray()) =
        Event(KeyPair().pubKey.toHexKey(), author, 1_700_000_000, kind, tags, content, "")

    private suspend fun assertStillHeld(secret: StoredSecret) = network.devices.forEach { device ->
        assertEquals(StoredSecretState.HELD, device.secret(secret.id)!!.state, "device ${device.index}")
        assertNotNull(device.db.dkgSessionDao().getSessionById(secret.id, device.publicKey)!!.secretShare, "device ${device.index} kept its share")
    }

    @Test
    fun `another group's key is refused a retirement of this group's secret, and its signature retires nothing`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.NSEC)
        val (alice, bob) = network.devices
        val retire = StoredSecretStatement(secret = secret.id).encode()

        // Proposing it: refused on the proposer's own device, through either door.
        val (bobsOther, _) = otherRoom(bob)
        assertFailsWith<IllegalStateException> { StoredSecretManager.proposeRetire(bob.db, bobsOther, bob.publicKey, secret.id) }
        assertFailsWith<IllegalStateException> {
            FrostSigningManager.proposeSigning(bob.db, bobsOther, bob.publicKey, StoredSecretEvents.RETIRE, arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secret.id)), retire)
        }

        // Signing it: every signer declines what names a secret its room's key doesn't decide.
        network.devices.forEach { device ->
            val (_, key) = otherRoom(device)
            val unsigned = event(StoredSecretEvents.RETIRE, otherMaterial.thresholdPublicKey.xOnly().value.toHex(), retire)
            assertEquals("A retirement for a secret another group holds", StoredSecretRefusal.of(device.db, key, listOf(unsigned)))
        }

        // And a signature that got made anyway -- on a device that checked nothing -- retires nothing.
        network.devices.forEach { device ->
            val session = FrostSigningSession(
                id = "cross-room-${device.index}", chatRoomId = otherRoomId, coordinatorPublicKey = alice.publicKey,
                userPublicKey = device.publicKey, dkgSessionId = otherKeyId, threshold = 2, participantCount = 3, signerId = network.idOf[device.index],
            )
            StoredSecretManager.onSigned(device.db, session, listOf(event(StoredSecretEvents.RETIRE, otherMaterial.thresholdPublicKey.xOnly().value.toHex(), retire)))
        }
        assertStillHeld(secret)

        // The secret's own room can still retire it.
        StoredSecretManager.proposeRetire(bob.db, bob.room, bob.publicKey, secret.id)
        network.pump()
        network.approveAllSigning()
        network.devices.forEach { assertEquals(StoredSecretState.RETIRED, it.secret(secret.id)!!.state) }
    }

    @Test
    fun `another group's key is refused a record of this group's secret`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val record = StoredSecretStatement(secret = secret.id, deal = secret.dealHash).encode()
        network.devices.forEach { device ->
            val (_, key) = otherRoom(device)
            val unsigned = event(StoredSecretEvents.RECORD, otherMaterial.thresholdPublicKey.xOnly().value.toHex(), record)
            assertEquals("A record for a secret another group holds", StoredSecretRefusal.of(device.db, key, listOf(unsigned)))
        }
    }

    @Test
    fun `a decline or a recovery request in another group's room moves nothing here`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val (alice, bob) = network.devices
        val (alicesOther, _) = otherRoom(alice)

        // Bob holds a share of it, so his decline would count -- in its own room.
        val decline = event(StoredSecretEvents.DECLINE, bob.publicKey, "no", arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secret.id)))
        StoredSecretManager.process(alice.db, alicesOther, decline, alice.publicKey, alice.privateKey)
        assertEquals(StoredSecretState.HELD, alice.secret(secret.id)!!.state)

        val requestId = "fe".repeat(32)
        val request = event(
            StoredSecretEvents.RECOVERY_REQUEST, bob.publicKey, "",
            arrayOf(
                arrayOf(StoredSecretEvents.SECRET_TAG, secret.id),
                arrayOf(StoredSecretEvents.REQUEST_TAG, requestId),
                arrayOf(StoredSecretEvents.HOST_KEY_TAG, network.hostKeys[bob.index]),
            ),
        )
        StoredSecretManager.process(alice.db, alicesOther, request, alice.publicKey, alice.privateKey)
        assertNull(alice.db.storedSecretDao().getRecovery(requestId))

        // Nor can a holder ask through the wrong room.
        assertFailsWith<IllegalStateException> {
            StoredSecretRecoveryManager.request(bob.db, otherRoom(bob).first, bob.publicKey, bob.privateKey, secret.id, "")
        }
    }

    @Test
    fun `another group's proposal cannot sign as this group's stored nsec`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.NSEC)
        val (alice, bob) = network.devices
        val (bobsOther, _) = otherRoom(bob)
        val author = assertNotNull(secret.npub)
        val createdAt = 1_700_000_000L
        val postId = EventHasher.hashId(pubKey = author, createdAt = createdAt, kind = 1, tags = emptyArray(), content = "spoof")
        val post = Event(postId, author, createdAt, 1, emptyArray(), "spoof", "")

        val dealtKey = assertNotNull(bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey))
        assertEquals("A stored key belonging to another group", StoredSecretRefusal.of(bob.db, dealtKey, listOf(post), otherRoomId))

        val crossSessionId = "ff".repeat(32)
        val proposal = event(
            kind = FrostSigningEvents.PROPOSAL,
            author = alice.publicKey,
            content = FrostSigningEvents.encodeProposal(listOf(post)),
            tags = arrayOf(FrostKeyTag.assemble(secret.id), FrostSessionIdTag.assemble(crossSessionId)),
        )
        FrostSigningManager.processSigningPayload(bob.db, bobsOther, proposal, bob.publicKey, bob.privateKey)
        assertNull(bob.db.frostSigningSessionDao().getSessionById(crossSessionId, bob.publicKey))
    }

    @Test
    fun `pre-approved stale cross-room session for a dealt key fails locally on replay and resume without publishing`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.NSEC)
        val (alice, bob) = network.devices
        val (bobsOther, _) = otherRoom(bob)
        val author = assertNotNull(secret.npub)
        val createdAt = 1_700_000_000L
        val postId = EventHasher.hashId(pubKey = author, createdAt = createdAt, kind = 1, tags = emptyArray(), content = "stale-spoof")
        val post = Event(postId, author, createdAt, 1, emptyArray(), "stale-spoof", "")

        suspend fun seedStaleApprovedSession(sessionId: String) {
            bob.db.frostSigningSessionDao().upsert(
                FrostSigningSession(
                    id = sessionId,
                    chatRoomId = otherRoomId,
                    coordinatorPublicKey = alice.publicKey,
                    userPublicKey = bob.publicKey,
                    dkgSessionId = secret.id,
                    threshold = 2,
                    participantCount = 3,
                    signerId = network.idOf[bob.index],
                    stage = FrostSigningStage.COLLECTING_NONCES,
                    signApprovedAt = Clock.System.now(),
                )
            )
            bob.db.frostSigningSessionDao().upsertItems(
                listOf(
                    FrostSigningItem(
                        sessionId = sessionId,
                        userPublicKey = bob.publicKey,
                        itemIndex = 0,
                        unsignedEventJson = post.toJson(),
                        eventId = post.id,
                        nonceRandom = "f".repeat(64),
                    )
                )
            )
        }

        // 1. Replaying a proposal (even with silent tag naming Bob) or nonce must fail without publishing.
        val replaySessionId = "ee".repeat(32)
        seedStaleApprovedSession(replaySessionId)
        val resentProposal = event(
            kind = FrostSigningEvents.PROPOSAL,
            author = alice.publicKey,
            content = FrostSigningEvents.encodeProposal(listOf(post)),
            tags = arrayOf(
                FrostKeyTag.assemble(secret.id),
                FrostSessionIdTag.assemble(replaySessionId),
                FrostSilentMembersTag.assemble(listOf(bob.publicKey)),
            ),
        )
        FrostSigningManager.processSigningPayload(bob.db, bobsOther, resentProposal, bob.publicKey, bob.privateKey)
        assertEquals(FrostSigningStage.FAILED, bob.db.frostSigningSessionDao().getSessionById(replaySessionId, bob.publicKey)!!.stage)
        assertTrue(bob.db.frostSigningSessionDao().getMessagesForSession(replaySessionId, bob.publicKey).isEmpty())

        val lateNonce = event(
            kind = FrostSigningEvents.NONCE,
            author = alice.publicKey,
            content = "nonce",
            tags = arrayOf(FrostSessionIdTag.assemble(replaySessionId)),
        )
        FrostSigningManager.processSigningPayload(bob.db, bobsOther, lateNonce, bob.publicKey, bob.privateKey)
        assertEquals(FrostSigningStage.FAILED, bob.db.frostSigningSessionDao().getSessionById(replaySessionId, bob.publicKey)!!.stage)

        // 2. Startup resumeAnswered / resumeAt must fail stale sessions locally without publishing.
        val resumeAnsweredId = "dd".repeat(32)
        seedStaleApprovedSession(resumeAnsweredId)
        FrostSigningManager.resumeAnswered(bob.db, bobsOther, bob.publicKey)
        assertEquals(FrostSigningStage.FAILED, bob.db.frostSigningSessionDao().getSessionById(resumeAnsweredId, bob.publicKey)!!.stage)
        assertTrue(bob.db.frostSigningSessionDao().getMessagesForSession(resumeAnsweredId, bob.publicKey).isEmpty())

        val resumeAtId = "cc".repeat(32)
        seedStaleApprovedSession(resumeAtId)
        FrostSigningManager.resumeAt(bob.db, bobsOther, secret.id, bob.publicKey, 0)
        assertEquals(FrostSigningStage.FAILED, bob.db.frostSigningSessionDao().getSessionById(resumeAtId, bob.publicKey)!!.stage)
        assertTrue(bob.db.frostSigningSessionDao().getMessagesForSession(resumeAtId, bob.publicKey).isEmpty())

        assertTrue(
            bob.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(otherRoomId, FrostSigningEvents.ALL.toList())
                .isEmpty()
        )
    }

    @Test
    fun `wrong-room proposal or nonce carrying a valid dealt-key session id leaves the legitimate session intact`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.NSEC)
        val (alice, bob) = network.devices
        val (bobsOther, _) = otherRoom(bob)

        val bobDealtKey = assertNotNull(bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey))
        val legitSession = FrostSigningManager.proposeSigning(
            bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "Legit treasury post",
            key = bobDealtKey,
        )
        network.pump()
        FrostSigningManager.approve(bob.db, bob.room, legitSession.id, bob.publicKey)

        val beforeSession = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(legitSession.id, bob.publicKey))
        val beforeItems = bob.db.frostSigningSessionDao().getItems(legitSession.id, bob.publicKey)
        val beforeNonce = beforeItems.single().nonceRandom
        assertTrue(beforeSession.stage != FrostSigningStage.FAILED && beforeSession.stage != FrostSigningStage.COMPLETE)
        assertTrue(beforeNonce.isNotEmpty())

        // Room B receives a spoofed proposal (with silent tag) and nonce carrying Room A's valid sessionId.
        val author = assertNotNull(secret.npub)
        val spoofPostId = EventHasher.hashId(pubKey = author, createdAt = 1_700_000_001L, kind = 1, tags = emptyArray(), content = "spoof-same-id")
        val spoofPost = Event(spoofPostId, author, 1_700_000_001L, 1, emptyArray(), "spoof-same-id", "")
        val wrongRoomProposal = event(
            kind = FrostSigningEvents.PROPOSAL,
            author = alice.publicKey,
            content = FrostSigningEvents.encodeProposal(listOf(spoofPost)),
            tags = arrayOf(
                FrostKeyTag.assemble(secret.id),
                FrostSessionIdTag.assemble(legitSession.id),
                FrostSilentMembersTag.assemble(listOf(bob.publicKey)),
            ),
        )
        FrostSigningManager.processSigningPayload(bob.db, bobsOther, wrongRoomProposal, bob.publicKey, bob.privateKey)

        val wrongRoomNonce = event(
            kind = FrostSigningEvents.NONCE,
            author = alice.publicKey,
            content = "wrong-room-nonce",
            tags = arrayOf(FrostSessionIdTag.assemble(legitSession.id)),
        )
        FrostSigningManager.processSigningPayload(bob.db, bobsOther, wrongRoomNonce, bob.publicKey, bob.privateKey)

        // Legitimate Room A session and its live nonce remain completely untouched.
        val afterSession = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(legitSession.id, bob.publicKey))
        assertEquals(beforeSession.stage, afterSession.stage)
        assertEquals(beforeSession.signApprovedAt, afterSession.signApprovedAt)
        assertEquals(beforeNonce, bob.db.frostSigningSessionDao().getItems(legitSession.id, bob.publicKey).single().nonceRandom)
        assertTrue(
            bob.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(otherRoomId, FrostSigningEvents.ALL.toList())
                .isEmpty()
        )

        // Room A can still finish signing normally.
        network.pump()
        network.approveAllSigning()
        assertEquals(FrostSigningStage.COMPLETE, bob.db.frostSigningSessionDao().getSessionById(legitSession.id, bob.publicKey)!!.stage)
    }

    @Test
    fun `resend and resendAll drop wrong-room sessions without mutation and fail stale cross-room dealt sessions`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.NSEC)
        val (alice, bob) = network.devices
        val (bobsOther, _) = otherRoom(bob)

        val bobDealtKey = assertNotNull(bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey))
        val legitSession = FrostSigningManager.proposeSigning(
            bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "Legit resend test",
            key = bobDealtKey,
        )
        network.pump()
        FrostSigningManager.approve(bob.db, bob.room, legitSession.id, bob.publicKey)

        val beforeSession = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(legitSession.id, bob.publicKey))
        val beforeNonce = bob.db.frostSigningSessionDao().getItems(legitSession.id, bob.publicKey).single().nonceRandom
        assertTrue(beforeNonce.isNotEmpty())

        // 1. Passing Room A's session with Room B's LocalChatRoom must return false / 0 without mutation or publishing.
        assertEquals(false, FrostSigningManager.resend(bob.db, bobsOther, legitSession.id, bob.publicKey))
        assertEquals(0, FrostSigningManager.resendAll(bob.db, bobsOther, listOf(legitSession.id), bob.publicKey))
        val afterWrongRoom = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(legitSession.id, bob.publicKey))
        assertEquals(beforeSession.stage, afterWrongRoom.stage)
        assertNull(afterWrongRoom.resentAt)
        assertEquals(beforeNonce, bob.db.frostSigningSessionDao().getItems(legitSession.id, bob.publicKey).single().nonceRandom)

        // 2. Stale cross-room dealt session persisted in otherRoomId with Bob as coordinator fails locally before broadcast.
        val staleSessionId = "ba".repeat(32)
        val author = assertNotNull(secret.npub)
        val postId = EventHasher.hashId(pubKey = author, createdAt = 1_700_000_002L, kind = 1, tags = emptyArray(), content = "stale-resend")
        val post = Event(postId, author, 1_700_000_002L, 1, emptyArray(), "stale-resend", "")
        val staleSession = FrostSigningSession(
            id = staleSessionId,
            chatRoomId = otherRoomId,
            coordinatorPublicKey = bob.publicKey,
            userPublicKey = bob.publicKey,
            dkgSessionId = secret.id,
            threshold = 2,
            participantCount = 3,
            signerId = network.idOf[bob.index],
            stage = FrostSigningStage.COLLECTING_NONCES,
            signApprovedAt = Clock.System.now(),
        )
        bob.db.frostSigningSessionDao().upsert(staleSession)
        bob.db.frostSigningSessionDao().upsertItems(
            listOf(
                FrostSigningItem(
                    sessionId = staleSessionId,
                    userPublicKey = bob.publicKey,
                    itemIndex = 0,
                    unsignedEventJson = post.toJson(),
                    eventId = post.id,
                    nonceRandom = "f".repeat(64),
                )
            )
        )
        assertTrue(FrostSigningManager.membersOwing(bob.db, staleSession).isEmpty())
        assertEquals(false, FrostSigningManager.resend(bob.db, bobsOther, staleSessionId, bob.publicKey))
        val failedStale = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(staleSessionId, bob.publicKey))
        assertEquals(FrostSigningStage.FAILED, failedStale.stage)
        assertNull(failedStale.resentAt)
        assertEquals(0, FrostSigningManager.resendAll(bob.db, bobsOther, listOf(staleSessionId), bob.publicKey))

        assertTrue(
            bob.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(otherRoomId, FrostSigningEvents.ALL.toList())
                .isEmpty()
        )
    }

    @Test
    fun `governed Marmot group whose ceremony room id differs from its group id records, signs, and retires a stored nsec`() = runBlocking<Unit> {
        val preCeremonyRoomId = "ceremony-room".padEnd(64, 'a')
        val governed = StoredSecretNetwork(n = 3, t = 2, ceremonyRoomId = preCeremonyRoomId)
        try {
            val (alice, bob) = governed.all()
            val aliceCeremonyKey = assertNotNull(alice.db.dkgSessionDao().getSessionById(governed.ceremonyId, alice.publicKey))
            assertEquals(preCeremonyRoomId, aliceCeremonyKey.chatRoomId)

            val nsecKey = KeyPair()
            val expectedNpubHex = nsecKey.pubKey.toHexKey()
            val dealt = StoredSecretManager.deal(
                alice.db, alice.room, alice.publicKey, alice.privateKey,
                StoredSecretType.NSEC, "Governed Treasury", nsecKey.privKey!!.toHex(),
            )
            // Deal + ACK -> dealer proposes RECORD using room's ceremony key even though ceremonyRoomId != roomId.
            governed.pump()
            val afterAck = assertNotNull(alice.secret(dealt.id))
            assertEquals(StoredSecretState.AWAITING_RECORD, afterAck.state)
            assertNotNull(afterAck.recordSessionId, "dealer must propose RECORD in governed room")

            governed.approveAllSigning()
            governed.devices.forEach { device ->
                assertEquals(StoredSecretState.HELD, device.secret(dealt.id)!!.state)
            }

            // Sign as the stored NSEC.
            val dealtKey = assertNotNull(bob.db.dkgSessionDao().getSessionById(dealt.id, bob.publicKey))
            val signSession = FrostSigningManager.proposeSigning(
                bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "Hello from governed stored nsec",
                key = dealtKey,
            )
            assertEquals(dealt.id, signSession.dkgSessionId)
            governed.pump()
            governed.approveAllSigning()
            val signedRows = bob.db.groupSignedEventDao().getByChatRoomIdAndKind(governed.roomId, 1)
            assertEquals(1, signedRows.size)
            val signedRow = signedRows.single()
            assertEquals(dealt.id, signedRow.signerKeyId)
            assertTrue(signedRow.toEvent().verify())
            assertTrue(signedRow.verifiesAsStoredKey(expectedNpubHex))

            // Cross-room refusal still blocks another governed group from touching this secret.
            val (_, bobOtherKey) = otherRoom(bob)
            val retireJson = StoredSecretStatement(secret = dealt.id).encode()
            val wrongRetire = event(StoredSecretEvents.RETIRE, otherMaterial.thresholdPublicKey.xOnly().value.toHex(), retireJson)
            assertEquals("A retirement for a secret another group holds", StoredSecretRefusal.of(bob.db, bobOtherKey, listOf(wrongRetire)))

            // Subgroup ceremony created inside governed.roomId (parentChatRoomId = governed.roomId) is refused too.
            val subgroupKeyId = "sub-ceremony".padEnd(64, '5')
            val subgroupKey = bobOtherKey.copy(id = subgroupKeyId, chatRoomId = governed.roomId, parentChatRoomId = governed.roomId)
            val wrongRecord = event(
                StoredSecretEvents.RECORD,
                otherMaterial.thresholdPublicKey.xOnly().value.toHex(),
                StoredSecretStatement(secret = dealt.id, deal = dealt.dealHash).encode(),
            )
            assertEquals("A record for a secret another group holds", StoredSecretRefusal.of(bob.db, subgroupKey, listOf(wrongRecord)))

            // Retire through the governed group's own key.
            StoredSecretManager.proposeRetire(bob.db, bob.room, bob.publicKey, dealt.id)
            governed.pump()
            governed.approveAllSigning()
            governed.devices.forEach { device ->
                assertEquals(StoredSecretState.RETIRED, device.secret(dealt.id)!!.state)
                assertNull(device.db.dkgSessionDao().getSessionById(dealt.id, device.publicKey)!!.secretShare)
            }
        } finally {
            governed.close()
        }
    }

    @Test
    fun `resume proposes record for governed Marmot group stuck in AWAITING_RECORD when ceremony room id differs`() = runBlocking<Unit> {
        val preCeremonyRoomId = "ceremony-resume".padEnd(64, 'c')
        val governed = StoredSecretNetwork(n = 3, t = 2, ceremonyRoomId = preCeremonyRoomId)
        try {
            val (alice, _) = governed.all()
            val dealt = StoredSecretManager.deal(
                alice.db, alice.room, alice.publicKey, alice.privateKey,
                StoredSecretType.NSEC, "Resumable Treasury", KeyPair().privKey!!.toHex(),
            )
            // Pump DEAL and ACK, then simulate a build that set AWAITING_RECORD with no recordSessionId.
            governed.pump()
            val existingSessionId = assertNotNull(alice.secret(dealt.id)!!.recordSessionId)
            val currentRow = assertNotNull(alice.secret(dealt.id))
            alice.db.storedSecretDao().upsert(currentRow.copy(recordSessionId = null))

            val moved = StoredSecretManager.resume(alice.db, alice.publicKey, alice.privateKey)
            assertTrue(moved > 0)
            val resumed = assertNotNull(alice.secret(dealt.id))
            assertEquals(StoredSecretState.AWAITING_RECORD, resumed.state)
            assertNotNull(resumed.recordSessionId)
            assertNotEquals(existingSessionId, resumed.recordSessionId)

            governed.pump()
            governed.approveAllSigning()
            governed.devices.forEach { device ->
                assertEquals(StoredSecretState.HELD, device.secret(dealt.id)!!.state)
            }

            // GroupKeyState pinning rejects a ceremony key that does not match GroupKeyState.
            val mismatchKey = assertNotNull(alice.db.dkgSessionDao().getSessionById(governed.ceremonyId, alice.publicKey))
            alice.db.groupKeyStateDao().upsert(
                GroupKeyState(
                    chatRoomId = governed.roomId,
                    dkgSessionId = "different-session".padEnd(64, '9'),
                    thresholdPublicKey = governed.thresholdPublicKey,
                    derivationPath = "m/9420/0/0",
                    announcedBy = governed.roomId,
                    announcedAt = Clock.System.now(),
                )
            )
            val recordEvent = event(
                StoredSecretEvents.RECORD,
                governed.roomId,
                StoredSecretStatement(secret = dealt.id, deal = dealt.dealHash).encode(),
            )
            assertEquals("A record for a secret another group holds", StoredSecretRefusal.of(alice.db, mismatchKey, listOf(recordEvent)))
        } finally {
            governed.close()
        }
    }

    @Test
    fun `custom-path governed room without GroupKeyState accepts its derived key and rejects a second ceremony hosted in that room`() = runBlocking<Unit> {
        val alice = network.all().first()
        val customPath = listOf(9420L, 1L, 0L)
        val customRoomId = SharedKeyDerivation.marmotGroupId(network.thresholdPublicKey, customPath)
        val preCeremonyRoomId = "custom-pre-ceremony".padEnd(64, 'd')
        val customChatRoom = ChatRoom(
            id = customRoomId,
            userPublicKey = alice.publicKey,
            subject = "Custom Path Group",
            description = SharedKeyDerivation.describe("Admins.", customPath),
            mlsGroupState = "00",
        )
        alice.db.chatRoomDao().upsert(customChatRoom)
        alice.db.chatRoomDao().upsert(ChatRoom(id = preCeremonyRoomId, userPublicKey = alice.publicKey, subject = "Pre", description = null, mlsGroupState = null))

        val roomKeyId = "custom-room-key".padEnd(64, '1')
        val roomKey = DkgSession(
            id = roomKeyId,
            chatRoomId = preCeremonyRoomId,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = alice.publicKey,
            threshold = network.t,
            participantCount = network.holders.size,
            stage = DkgRitualStage.COMPLETE,
            hostPublicKey = network.hostKeys[alice.index],
            round1Random = "1".repeat(64),
            round2AuxRandom = "2".repeat(64),
            thresholdPublicKey = network.thresholdPublicKey,
            secretShare = network.keyMaterial.secretShares[network.idOf[alice.index]].value.toHex(),
            publicShares = network.keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
            participantPublicKeys = DkgSession.formatParticipants(network.holders.toSet()),
        )
        alice.db.dkgSessionDao().upsert(roomKey)

        // A second complete ceremony hosted in customRoomId (parentChatRoomId = null) whose key does NOT derive customRoomId.
        val rogueKeyId = "custom-hosted-rogue".padEnd(64, '2')
        val rogueKey = DkgSession(
            id = rogueKeyId,
            chatRoomId = customRoomId,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = alice.publicKey,
            threshold = 2,
            participantCount = 3,
            stage = DkgRitualStage.COMPLETE,
            hostPublicKey = network.hostKeys[alice.index],
            round1Random = "1".repeat(64),
            round2AuxRandom = "2".repeat(64),
            thresholdPublicKey = otherMaterial.thresholdPublicKey.value.toHex(),
            secretShare = otherMaterial.secretShares[network.idOf[alice.index]].value.toHex(),
            publicShares = otherMaterial.publicShares.joinToString(",") { it.value.toHex() },
            participantPublicKeys = DkgSession.formatParticipants(network.holders.toSet()),
        )
        alice.db.dkgSessionDao().upsert(rogueKey)

        val secretId = "custom-secret".padEnd(64, '3')
        val dealHash = "dead".repeat(16)
        alice.db.storedSecretDao().upsert(
            StoredSecret(
                id = secretId,
                chatRoomId = customRoomId,
                userPublicKey = alice.publicKey,
                type = StoredSecretType.OPAQUE,
                label = "Custom Secret",
                thresholdPublicKey = "02" + "ab".repeat(32),
                threshold = network.t,
                dealerPublicKey = alice.publicKey,
                dealEventId = "deal".repeat(16),
                dealHash = dealHash,
                state = StoredSecretState.HELD,
            )
        )

        val recordEvent = event(
            StoredSecretEvents.RECORD,
            customRoomId,
            StoredSecretStatement(secret = secretId, deal = dealHash).encode(),
        )
        val retireEvent = event(
            StoredSecretEvents.RETIRE,
            customRoomId,
            StoredSecretStatement(secret = secretId).encode(),
        )

        // Real derived key is accepted for both RECORD and RETIRE; rogue hosted ceremony is refused.
        assertNull(StoredSecretRefusal.of(alice.db, roomKey, listOf(recordEvent)))
        assertNull(StoredSecretRefusal.of(alice.db, roomKey, listOf(retireEvent)))
        assertEquals("A record for a secret another group holds", StoredSecretRefusal.of(alice.db, rogueKey, listOf(recordEvent)))
        assertEquals("A retirement for a secret another group holds", StoredSecretRefusal.of(alice.db, rogueKey, listOf(retireEvent)))
    }

    @Test
    fun `custom-path governed room without key state deals records and retires while rejecting a rogue hosted ceremony`() = runBlocking<Unit> {
        val customPath = listOf(9420L, 7L, 0L)
        val preCeremonyRoomId = "custom-full-pre".padEnd(64, 'e')
        val governed = StoredSecretNetwork(
            n = 3,
            t = 2,
            ceremonyRoomId = preCeremonyRoomId,
            derivationPath = customPath,
        )
        try {
            val (alice, bob) = governed.all()
            governed.devices.forEach { device ->
                // The room also hosts a complete, but non-deriving, ceremony. It must never win
                // completedKey merely because its chatRoomId equals the governed room id.
                device.db.dkgSessionDao().upsert(
                    DkgSession(
                        id = "custom-rogue-${device.index}".padEnd(64, '4'),
                        chatRoomId = governed.roomId,
                        coordinatorPublicKey = alice.publicKey,
                        userPublicKey = device.publicKey,
                        threshold = 2,
                        participantCount = 3,
                        stage = DkgRitualStage.COMPLETE,
                        hostPublicKey = governed.hostKeys[device.index],
                        round1Random = "1".repeat(64),
                        round2AuxRandom = "2".repeat(64),
                        thresholdPublicKey = otherMaterial.thresholdPublicKey.value.toHex(),
                        secretShare = otherMaterial.secretShares[governed.idOf[device.index]].value.toHex(),
                        publicShares = otherMaterial.publicShares.joinToString(",") { it.value.toHex() },
                        participantPublicKeys = DkgSession.formatParticipants(governed.holders.toSet()),
                    )
                )
                assertEquals(governed.ceremonyId, FrostSigningManager.completedKey(device.db, governed.roomId, device.publicKey)?.id)
            }

            val dealt = StoredSecretManager.deal(
                alice.db,
                alice.room,
                alice.publicKey,
                alice.privateKey,
                StoredSecretType.OPAQUE,
                "Custom path secret",
                "custom path plaintext",
            )
            governed.pump()
            assertEquals(StoredSecretState.AWAITING_RECORD, alice.secret(dealt.id)!!.state)
            governed.approveAllSigning()
            governed.devices.forEach { assertEquals(StoredSecretState.HELD, it.secret(dealt.id)!!.state) }

            StoredSecretManager.proposeRetire(bob.db, bob.room, bob.publicKey, dealt.id)
            governed.pump()
            governed.approveAllSigning()
            governed.devices.forEach {
                assertEquals(StoredSecretState.RETIRED, it.secret(dealt.id)!!.state)
                assertNull(it.db.dkgSessionDao().getSessionById(dealt.id, it.publicKey)!!.secretShare)
            }
        } finally {
            governed.close()
        }
    }

    @Test
    fun `wrong-room wallet proposal for a dealt key writes no session transcript or outbound message`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.NSEC)
        val (alice, bob) = network.devices
        val (bobsOther, _) = otherRoom(bob)
        val beforeTranscript = bob.db.chatMessageDao().getChatMessagesByChatRoomId(otherRoomId).size
        val sessionId = "ab".repeat(32)
        val proposal = event(
            kind = FrostSigningEvents.TRANSACTION_PROPOSAL,
            author = alice.publicKey,
            content = "wallet proposal",
            tags = arrayOf(FrostKeyTag.assemble(secret.id), FrostSessionIdTag.assemble(sessionId)),
        )

        FrostSigningManager.processSigningPayload(bob.db, bobsOther, proposal, bob.publicKey, bob.privateKey)

        assertNull(bob.db.frostSigningSessionDao().getSessionById(sessionId, bob.publicKey))
        assertTrue(bob.db.frostSigningSessionDao().getItems(sessionId, bob.publicKey).isEmpty())
        assertTrue(bob.db.frostSigningSessionDao().getMessagesForSession(sessionId, bob.publicKey).isEmpty())
        assertEquals(beforeTranscript, bob.db.chatMessageDao().getChatMessagesByChatRoomId(otherRoomId).size)
        assertTrue(
            bob.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(otherRoomId, FrostSigningEvents.ALL.toList())
                .isEmpty()
        )
    }

    @Test
    fun `formatStoredSecretNpub formats hex pubkey as npub and falls back on non-hex input`() {
        assertEquals(
            "npub1kvnt3gauh2psa8cqns3kkjc6ppsx58exqtqet5p9tnhf92fh8unqah26ky",
            formatStoredSecretNpub("b326b8a3bcba830e9f009c236b4b1a08606a1f2602c195d0255cee92a9373f26"),
        )
        val kp = KeyPair()
        val hex = kp.pubKey.toHexKey()
        val expectedNpub = kp.pubKey.toNpub()
        assertEquals(expectedNpub, formatStoredSecretNpub(hex))
        assertTrue(formatStoredSecretNpub(hex).startsWith("npub1"))
        assertEquals("not-a-hex-key", formatStoredSecretNpub("not-a-hex-key"))
    }
}
