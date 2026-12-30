package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.crypto.FrostSigningStateAuth
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupConversationKey
import mobi.giza.compose.database.model.GroupDmMessage
import mobi.giza.compose.database.model.GroupDmOutbound
import mobi.giza.compose.database.model.GroupDmWrap
import mobi.giza.compose.database.model.GroupDmWrapState
import mobi.giza.compose.database.model.GroupEcdhPartial
import mobi.giza.compose.database.model.GroupEcdhRound
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.DisappearingMessages.DAY
import mobi.giza.compose.nostr.DisappearingMessages.HOUR
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.groupdm.EcdhPurpose
import mobi.giza.compose.nostr.groupdm.GroupDmManifest
import mobi.giza.compose.nostr.groupdm.GroupDmSeal

/**
 * docs/disappearing-messages.md, Phase 7: a group's expired messages leave the device with the
 * words of the wraps that carried them, and a confederation's statements are left alone.
 */
class DisappearingGroupMessagesJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() {
        GroupDmScrubStorage.verifyScrub = { it.scrubFreedPagesAndVacuumVerified() }
        GroupDmSender.beforeWrapWriteForTest = null
        GroupDmSender.afterProposeBeforeRecordForTest = null
        db.close()
    }

    private val user = KeyPair().pubKey.toHexKey()
    private val group = KeyPair().pubKey.toHexKey()
    private val alice = KeyPair().pubKey.toHexKey()
    private val createdAt = 1_800_000_000L

    private suspend fun seed(database: GizaDatabase = db) {
        val nostrEventId = user.take(63) + "f"
        database.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = user, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        database.profileDao().upsert(Profile(publicKey = user, userName = "member", nostrEventId = nostrEventId))
        database.chatRoomDao().upsert(ChatRoom(id = group, userPublicKey = user, subject = "group", description = null, mlsGroupState = null))
    }

    private fun rumor(kind: Int, from: String, expiry: Long?): Event {
        val tags = listOfNotNull(arrayOf("p", alice), expiry?.let { arrayOf("expiration", it.toString()) }).toTypedArray()
        return RumorAssembler.assembleRumor(from, EventTemplate(createdAt, kind, tags, "dumela"))
    }

    private fun signingSession(id: String, stage: FrostSigningStage) = FrostSigningSession(
        id = id,
        chatRoomId = group,
        coordinatorPublicKey = user,
        userPublicKey = user,
        dkgSessionId = "dkg-$id",
        threshold = 1,
        participantCount = 1,
        signerId = 1,
        stage = stage,
    )

    private fun seal(sessionId: String, index: Int, ciphertext: String): FrostSigningItem {
        val event = RumorAssembler.assembleRumor(group, EventTemplate(createdAt, SealEvent.KIND, emptyArray(), ciphertext))
        return FrostSigningItem(
            sessionId = sessionId,
            userPublicKey = user,
            itemIndex = index,
            unsignedEventJson = event.toJson(),
            eventId = event.id,
            nonceRandom = "",
            signature = "f".repeat(128),
        )
    }

    private suspend fun proposal(sessionId: String, innerId: String, groupEventId: String, content: String) {
        db.nostrEventDao().upsert(
            NostrEvent(
                id = groupEventId,
                pubKey = user,
                kind = MarmotGroupEvent.KIND,
                tags = emptyArray(),
                content = "nostr payload $sessionId",
                sig = "0".repeat(128),
            )
        )
        db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = groupEventId,
                userPublicKey = user,
                publicKey = user,
                chatRoomId = group,
                signature = "0".repeat(128),
                encryptedContent = "marmot payload $sessionId",
                expiresAt = null,
            )
        )
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = innerId,
                publicKey = user,
                chatRoomId = group,
                kind = FrostSigningEvents.PROPOSAL,
                tags = FrostSigningEvents.assembleTags(sessionId) +
                    arrayOf(GroupDmManifest.MANIFEST_TAG, "manifest $sessionId") +
                    arrayOf(GroupDmManifest.SLOT_TAG, user, "slot $sessionId"),
                content = content,
                marmotGroupEventId = groupEventId,
            )
        )
    }

    private fun signedEvent(id: String, sessionId: String, kind: Int, content: String) = GroupSignedEvent(
        id = id,
        chatRoomId = group,
        publicKey = group,
        kind = kind,
        tags = emptyArray(),
        content = content,
        signature = "f".repeat(128),
        frostSigningSessionId = sessionId,
        createdAt = Instant.fromEpochSeconds(createdAt),
    )

    @Test
    fun `an expired group message goes, its wrap keeps only its id, and what was owed is dropped`(): Unit = runBlocking {
        seed()
        val received = rumor(14, alice, createdAt + HOUR)
        db.groupDmDao().insertWrap(GroupDmWrap(id = "w".repeat(64), chatRoomId = group, wrapJson = "{ciphertext}", createdAt = Instant.fromEpochSeconds(createdAt), state = GroupDmWrapState.OPENED, sealJson = "{seal}"))
        db.groupDmDao().insertWrap(GroupDmWrap(id = "d".repeat(64), chatRoomId = group, wrapJson = "{duplicate ciphertext}", createdAt = Instant.fromEpochSeconds(createdAt), state = GroupDmWrapState.OPENED, sealJson = "{duplicate seal}", rumorId = received.id))
        listOf(
            Triple("wrap-round", EcdhPurpose.WRAP, "w".repeat(64)),
            Triple("duplicate-wrap-round", EcdhPurpose.WRAP, "d".repeat(64)),
            Triple("seal-round", EcdhPurpose.SEAL, "w".repeat(64)),
            Triple("recipient-round", EcdhPurpose.RECIPIENT, "w".repeat(64)),
        ).forEach { (id, purpose, ref) ->
            db.groupDmDao().insertRound(GroupEcdhRound(id = id, chatRoomId = group, generation = 1, point = "a".repeat(64), purpose = purpose, ref = ref))
            db.groupDmDao().insertPartial(GroupEcdhPartial(roundId = id, participantId = 1, senderPublicKey = alice, partial = "partial", proof = "proof", verified = true))
        }
        db.groupDmDao().insertMessage(
            GroupDmMessage(rumorId = received.id, chatRoomId = group, conversationId = alice, senderPublicKey = alice, rumorJson = received.toJson(),
                createdAt = Instant.fromEpochSeconds(createdAt), outgoing = false, wrapId = "w".repeat(64))
        )
        val sent = rumor(14, group, createdAt + HOUR)
        db.groupDmDao().insertMessage(
            GroupDmMessage(rumorId = sent.id, chatRoomId = group, conversationId = alice, senderPublicKey = group, rumorJson = sent.toJson(),
                createdAt = Instant.fromEpochSeconds(createdAt), outgoing = true, signingSessionId = "session")
        )
        db.groupDmDao().insertOutbound(GroupDmOutbound(signingSessionId = "session", sealId = "s".repeat(64), chatRoomId = group, recipient = alice, relays = ""))
        val kept = rumor(14, alice, null)
        db.groupDmDao().insertMessage(
            GroupDmMessage(rumorId = kept.id, chatRoomId = group, conversationId = alice, senderPublicKey = alice, rumorJson = kept.toJson(),
                createdAt = Instant.fromEpochSeconds(createdAt), outgoing = false)
        )
        assertEquals(Instant.fromEpochSeconds(createdAt + HOUR), assertNotNull(db.groupDmDao().getMessage(group, received.id)).expiresAt)

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + HOUR))

        assertNull(db.groupDmDao().getMessage(group, received.id))
        assertNull(db.groupDmDao().getMessage(group, sent.id))
        assertNotNull(db.groupDmDao().getMessage(group, kept.id), "a message with no expiry was swept")
        val wrap = assertNotNull(db.groupDmDao().getWrap("w".repeat(64)), "the ledger row went, so a re-sync would file it again")
        assertEquals("", wrap.wrapJson)
        assertNull(wrap.sealJson)
        val duplicate = assertNotNull(db.groupDmDao().getWrap("d".repeat(64)))
        assertEquals("", duplicate.wrapJson)
        assertNull(duplicate.sealJson)
        assertNull(db.groupDmDao().getRound("wrap-round"))
        assertNull(db.groupDmDao().getRound("duplicate-wrap-round"))
        assertNotNull(db.groupDmDao().getRound("seal-round"))
        assertNotNull(db.groupDmDao().getRound("recipient-round"))
        assertEquals(1, db.groupDmDao().getPartials("seal-round").size)
        assertEquals(1, db.groupDmDao().getPartials("recipient-round").size)
        assertEquals(emptyList(), db.groupDmDao().getOutbound("session"))
    }

    @Test
    fun `terminal expiry deletes signing artifacts and preserves unrelated authenticated state`(): Unit = runBlocking {
        seed()
        val targetId = "target-session-0001"
        val otherId = "other-session-0002"
        val targetItems = listOf(seal(targetId, 0, "target ciphertext one"), seal(targetId, 1, "target ciphertext two"))
        val otherItem = seal(otherId, 0, "unrelated ciphertext")
        val targetSession = signingSession(targetId, FrostSigningStage.COMPLETE)
        val otherSession = signingSession(otherId, FrostSigningStage.COMPLETE)
        db.frostSigningSessionDao().upsertSessionAndItems(targetSession, targetItems)
        db.frostSigningSessionDao().upsertSessionAndItems(otherSession, listOf(otherItem))
        val targetBefore = assertNotNull(db.frostSigningSessionDao().getSessionById(targetId, user))
        val otherBefore = assertNotNull(db.frostSigningSessionDao().getSessionById(otherId, user))
        val sent = rumor(14, group, createdAt + HOUR)
        db.groupDmDao().insertMessage(
            GroupDmMessage(rumorId = sent.id, chatRoomId = group, conversationId = alice, senderPublicKey = group, rumorJson = sent.toJson(),
                createdAt = Instant.fromEpochSeconds(createdAt), outgoing = true, signingSessionId = targetId)
        )
        targetItems.forEach { item ->
            db.groupDmDao().insertOutbound(GroupDmOutbound(signingSessionId = targetId, sealId = item.eventId, chatRoomId = group,
                recipient = alice, relays = "", wrapJson = "outbound ${item.eventId}"))
            db.groupSignedEventDao().upsert(signedEvent(item.eventId, targetId, SealEvent.KIND, "signed ${item.eventId}"))
        }
        val nonSeal = signedEvent("5".repeat(64), targetId, 1, "unrelated statement")
        val otherSeal = signedEvent(otherItem.eventId, otherId, SealEvent.KIND, "unrelated seal")
        db.groupSignedEventDao().upsert(nonSeal)
        db.groupSignedEventDao().upsert(otherSeal)
        proposal(targetId, "1".repeat(64), "2".repeat(64), "target proposal")
        proposal(otherId, "3".repeat(64), "4".repeat(64), "unrelated proposal")
        db.groupDmDao().insertConversationKey(GroupConversationKey(group, alice, "shared secret", "round"))

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + HOUR))

        assertNull(db.groupDmDao().getMessage(group, sent.id))
        assertEquals(emptyList(), db.groupDmDao().getOutbound(targetId))
        targetItems.forEach { assertNull(db.groupSignedEventDao().getById(it.eventId)) }
        assertNotNull(db.groupSignedEventDao().getById(nonSeal.id))
        assertNotNull(db.groupSignedEventDao().getById(otherSeal.id))
        assertNotNull(db.groupDmDao().getConversationKey(group, alice), "the conversation key went with one expired message")

        val targetAfterItems = db.frostSigningSessionDao().getItems(targetId, user)
        assertEquals(listOf(0, 1), targetAfterItems.map { it.itemIndex })
        assertEquals(targetItems.map { it.eventId }, targetAfterItems.map { it.eventId })
        assertEquals(targetItems.map { it.signature }, targetAfterItems.map { it.signature })
        targetAfterItems.forEach { assertEquals("", Event.fromJson(it.unsignedEventJson).content) }
        assertEquals(otherItem, db.frostSigningSessionDao().getItems(otherId, user).single())
        val targetAfter = assertNotNull(db.frostSigningSessionDao().getSessionById(targetId, user))
        assertNotEquals(targetBefore.stateAuthMac, targetAfter.stateAuthMac)
        assertEquals(targetBefore.copy(stateAuthMac = targetAfter.stateAuthMac), targetAfter)
        assertEquals(targetAfter.stateAuthMac, db.frostSigningSessionLedgerDao().getMac(targetId, user))
        assertEquals(otherBefore, db.frostSigningSessionDao().getSessionById(otherId, user))

        val targetProposal = assertNotNull(db.marmotInnerEventDao().getById("1".repeat(64)))
        assertEquals("", targetProposal.content)
        assertNotNull(targetProposal.deletedAt)
        assertFalse(targetProposal.tags.any { it.firstOrNull() == GroupDmManifest.MANIFEST_TAG || it.firstOrNull() == GroupDmManifest.SLOT_TAG })
        assertEquals("unrelated proposal", db.marmotInnerEventDao().getById("3".repeat(64))?.content)
        assertEquals("", db.marmotGroupEventDao().getMarmotGroupEventById("2".repeat(64))?.encryptedContent)
        assertEquals("", db.nostrEventDao().getNostrEventById("2".repeat(64))?.content)
        assertEquals("marmot payload $otherId", db.marmotGroupEventDao().getMarmotGroupEventById("4".repeat(64))?.encryptedContent)
        assertEquals("nostr payload $otherId", db.nostrEventDao().getNostrEventById("4".repeat(64))?.content)

        assertFalse(GroupDmSender.sendAgain(db, targetId))
        val room = assertNotNull(db.chatRoomDao().findChatRoomById(group))
        assertFalse(FrostSigningManager.resend(db, room, targetId, user))
        GroupDmSender.record(db, targetSession, group, sent, GroupDmManifest(emptyList(), null))
        assertNull(db.groupDmDao().getMessage(group, sent.id), "a replayed proposal resurrected the expired message")
    }

    @Test
    fun `a stalled nonterminal signing session is failed cleanly and redacted on expiry`(): Unit = runBlocking {
        seed()
        val sessionId = "live-session-0003"
        val item = seal(sessionId, 0, "live ciphertext").copy(nonceRandom = "deadbeef".repeat(8))
        val session = signingSession(sessionId, FrostSigningStage.COLLECTING_NONCES)
        db.frostSigningSessionDao().upsertSessionAndItems(session, listOf(item))
        val beforeSession = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, user))
        proposal(sessionId, "6".repeat(64), "7".repeat(64), "live proposal")
        val sent = rumor(14, group, createdAt + HOUR)
        db.groupDmDao().insertMessage(
            GroupDmMessage(rumorId = sent.id, chatRoomId = group, conversationId = alice, senderPublicKey = group, rumorJson = sent.toJson(),
                createdAt = Instant.fromEpochSeconds(createdAt), outgoing = true, signingSessionId = sessionId)
        )
        db.groupDmDao().insertOutbound(GroupDmOutbound(signingSessionId = sessionId, sealId = item.eventId, chatRoomId = group,
            recipient = alice, relays = "", wrapJson = "live outbound"))
        db.groupSignedEventDao().upsert(signedEvent(item.eventId, sessionId, SealEvent.KIND, "signed live seal"))

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + HOUR))

        assertNull(db.groupDmDao().getMessage(group, sent.id))
        assertEquals(emptyList(), db.groupDmDao().getOutbound(sessionId))
        assertNull(db.groupSignedEventDao().getById(item.eventId))
        val failedSession = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, user))
        assertEquals(FrostSigningStage.FAILED, failedSession.stage)
        assertEquals("Expired before signing finished", failedSession.failureReason)
        assertNotEquals(beforeSession.stateAuthMac, failedSession.stateAuthMac)
        assertEquals(failedSession.stateAuthMac, db.frostSigningSessionLedgerDao().getMac(sessionId, user))
        val afterItem = db.frostSigningSessionDao().getItems(sessionId, user).single()
        assertEquals(FrostSigningStateAuth.WIPED_NONCE_SENTINEL, afterItem.nonceRandom)
        assertNull(afterItem.signature)
        assertEquals("", Event.fromJson(afterItem.unsignedEventJson).content)
        assertEquals("", db.marmotInnerEventDao().getById("6".repeat(64))?.content)
        assertEquals("", db.marmotGroupEventDao().getMarmotGroupEventById("7".repeat(64))?.encryptedContent)
        assertEquals("", db.nostrEventDao().getNostrEventById("7".repeat(64))?.content)
        val complete = assertNotNull(db.groupDmScrubJobDao().get(group, sent.id))
        assertNotNull(complete.artifactsDeletedAt)
        assertNotNull(complete.storageScrubbedAt)
    }

    @Test
    fun `legacy unattributed duplicate wraps are scrubbed on expiry and unresolvable wraps block completion`(): Unit = runBlocking {
        seed()
        val peerKey = KeyPair()
        val groupKey = KeyPair()
        val convKey = Nip44v2().computeConversationKey(groupKey.privKey!!, peerKey.pubKey)
        db.groupDmDao().insertConversationKey(GroupConversationKey(group, peerKey.pubKey.toHexKey(), convKey.toHex(), "conv-round"))

        val expiredRumor = rumor(14, peerKey.pubKey.toHexKey(), createdAt + HOUR)
        val expiredSeal = NostrSignerSync(peerKey).sign<Event>(
            createdAt, SealEvent.KIND, emptyArray(),
            Nip44v2().encrypt(GroupDmSeal.rumorJson(expiredRumor), convKey).encodePayload(),
        )
        val liveRumor = rumor(14, peerKey.pubKey.toHexKey(), createdAt + DAY)
        val liveSeal = NostrSignerSync(peerKey).sign<Event>(
            createdAt, SealEvent.KIND, emptyArray(),
            Nip44v2().encrypt(GroupDmSeal.rumorJson(liveRumor), convKey).encodePayload(),
        )
        val w1 = "a1".repeat(32)
        val w2 = "a2".repeat(32)
        val w3 = "a3".repeat(32)
        db.groupDmDao().insertWrap(GroupDmWrap(id = w1, chatRoomId = group, wrapJson = "{w1}", createdAt = Instant.fromEpochSeconds(createdAt), state = GroupDmWrapState.OPENED, sealJson = expiredSeal.toJson(), rumorId = null))
        db.groupDmDao().insertWrap(GroupDmWrap(id = w2, chatRoomId = group, wrapJson = "{w2}", createdAt = Instant.fromEpochSeconds(createdAt), state = GroupDmWrapState.OPENED, sealJson = expiredSeal.toJson(), rumorId = null))
        db.groupDmDao().insertWrap(GroupDmWrap(id = w3, chatRoomId = group, wrapJson = "{w3}", createdAt = Instant.fromEpochSeconds(createdAt), state = GroupDmWrapState.OPENED, sealJson = liveSeal.toJson(), rumorId = null))
        db.groupDmDao().insertRound(GroupEcdhRound(id = "dup-wrap-round", chatRoomId = group, generation = 1, point = "b".repeat(64), purpose = EcdhPurpose.WRAP, ref = w2))
        db.groupDmDao().insertPartial(GroupEcdhPartial(roundId = "dup-wrap-round", participantId = 1, senderPublicKey = alice, partial = "p", proof = "q", verified = true))
        db.groupDmDao().insertMessage(GroupDmMessage(rumorId = expiredRumor.id, chatRoomId = group, conversationId = alice, senderPublicKey = peerKey.pubKey.toHexKey(), rumorJson = expiredRumor.toJson(), createdAt = Instant.fromEpochSeconds(createdAt), outgoing = false, wrapId = w1))
        db.groupDmDao().insertMessage(GroupDmMessage(rumorId = liveRumor.id, chatRoomId = group, conversationId = alice, senderPublicKey = peerKey.pubKey.toHexKey(), rumorJson = liveRumor.toJson(), createdAt = Instant.fromEpochSeconds(createdAt), outgoing = false, wrapId = w3))

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + HOUR))

        assertNull(db.groupDmDao().getMessage(group, expiredRumor.id))
        assertEquals("", db.groupDmDao().getWrap(w1)?.wrapJson)
        assertNull(db.groupDmDao().getWrap(w1)?.sealJson)
        assertEquals("", db.groupDmDao().getWrap(w2)?.wrapJson)
        assertNull(db.groupDmDao().getWrap(w2)?.sealJson)
        assertNull(db.groupDmDao().getRound("dup-wrap-round"))
        assertEquals(emptyList(), db.groupDmDao().getPartials("dup-wrap-round"))
        val cleanJob = assertNotNull(db.groupDmScrubJobDao().get(group, expiredRumor.id))
        assertNotNull(cleanJob.artifactsDeletedAt)
        assertNotNull(cleanJob.storageScrubbedAt)
        val backfilled = assertNotNull(db.groupDmDao().getWrap(w3))
        assertEquals(liveRumor.id, backfilled.rumorId)
        assertNotNull(backfilled.sealJson)

        // Separate unopenable unattributed wrap in the room prevents falsely marking a new expiry job clean.
        val blockedRumor = rumor(14, peerKey.pubKey.toHexKey(), createdAt + DAY)
        val blockedPrimary = "b1".repeat(32)
        val unresolvedLegacy = "b2".repeat(32)
        db.groupDmDao().insertWrap(GroupDmWrap(id = blockedPrimary, chatRoomId = group, wrapJson = "{primary}", createdAt = Instant.fromEpochSeconds(createdAt), state = GroupDmWrapState.OPENED, sealJson = liveSeal.toJson(), rumorId = blockedRumor.id))
        db.groupDmDao().insertWrap(GroupDmWrap(id = unresolvedLegacy, chatRoomId = group, wrapJson = "{unknown}", createdAt = Instant.fromEpochSeconds(createdAt), state = GroupDmWrapState.OPENED, sealJson = "corrupt", rumorId = null))
        db.groupDmDao().insertMessage(GroupDmMessage(rumorId = blockedRumor.id, chatRoomId = group, conversationId = alice, senderPublicKey = peerKey.pubKey.toHexKey(), rumorJson = blockedRumor.toJson(), createdAt = Instant.fromEpochSeconds(createdAt), outgoing = false, wrapId = blockedPrimary))

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + DAY))

        assertNull(db.groupDmDao().getMessage(group, blockedRumor.id))
        assertEquals("", db.groupDmDao().getWrap(blockedPrimary)?.wrapJson)
        val blockedJob = assertNotNull(db.groupDmScrubJobDao().get(group, blockedRumor.id))
        assertNull(blockedJob.artifactsDeletedAt)
        assertNull(blockedJob.storageScrubbedAt)
    }

    @Test
    fun `a failed storage scrub resumes from the durable artifact checkpoint`(): Unit = runBlocking {
        seed()
        val received = rumor(14, alice, createdAt + HOUR)
        val wrapId = "8".repeat(64)
        db.groupDmDao().insertWrap(GroupDmWrap(id = wrapId, chatRoomId = group, wrapJson = "wrap ciphertext",
            createdAt = Instant.fromEpochSeconds(createdAt), state = GroupDmWrapState.OPENED, sealJson = "seal ciphertext"))
        db.groupDmDao().insertMessage(GroupDmMessage(rumorId = received.id, chatRoomId = group, conversationId = alice,
            senderPublicKey = alice, rumorJson = received.toJson(), createdAt = Instant.fromEpochSeconds(createdAt), outgoing = false, wrapId = wrapId))
        GroupDmScrubStorage.verifyScrub = { false }

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + HOUR))

        val pending = assertNotNull(db.groupDmScrubJobDao().get(group, received.id))
        assertNotNull(pending.artifactsDeletedAt)
        assertNull(pending.storageScrubbedAt)
        assertNull(db.groupDmDao().getMessage(group, received.id))
        GroupDmScrubStorage.verifyScrub = { it.scrubFreedPagesAndVacuumVerified() }

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + HOUR + 1))

        val complete = assertNotNull(db.groupDmScrubJobDao().get(group, received.id))
        assertNotNull(complete.storageScrubbedAt)
        assertTrue(complete.generation > pending.generation)
    }

    @Test
    fun `an expired inbox reply goes, and a confederation statement stays`(): Unit = runBlocking {
        seed()
        val reply = rumor(14, alice, createdAt + DAY)
        val statement = rumor(ConfederationKinds.PROPOSAL, alice, createdAt + DAY)
        listOf(reply, statement).forEach {
            db.groupInboxDao().insertMessage(
                GroupInboxMessage(chatRoomId = group, rumorId = it.id, wrapId = null, conversationId = alice, participants = alice,
                    senderPublicKey = alice, kind = it.kind, rumorJson = it.toJson(), createdAt = createdAt, generation = 1, outgoing = false)
            )
        }

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + DAY))

        assertNull(db.groupInboxDao().getMessage(group, reply.id))
        assertNotNull(db.groupInboxDao().getMessage(group, statement.id), "a statement went with the conversation's messages")
    }

    @Test
    fun `concurrent expiry scrub during wrapOwed never resurrects an outbound row`(): Unit = runBlocking {
        seed()
        val sessionId = "concurrent-wrap-scrub-0004"
        val signerKey = KeyPair()
        val signedSeal = NostrSignerSync(signerKey).sign<Event>(createdAt, SealEvent.KIND, emptyArray(), "sealed ciphertext")
        val item = FrostSigningItem(
            sessionId = sessionId,
            userPublicKey = user,
            itemIndex = 0,
            unsignedEventJson = signedSeal.toJson(),
            eventId = signedSeal.id,
            nonceRandom = "",
            signature = signedSeal.sig,
        )
        val session = signingSession(sessionId, FrostSigningStage.COMPLETE)
        db.frostSigningSessionDao().upsertSessionAndItems(session, listOf(item))
        val sent = rumor(14, signerKey.pubKey.toHexKey(), createdAt + HOUR)
        db.groupDmDao().insertMessage(
            GroupDmMessage(
                rumorId = sent.id,
                chatRoomId = group,
                conversationId = alice,
                senderPublicKey = group,
                rumorJson = sent.toJson(),
                createdAt = Instant.fromEpochSeconds(createdAt),
                outgoing = true,
                signingSessionId = sessionId,
            )
        )
        db.groupDmDao().insertOutbound(
            GroupDmOutbound(
                signingSessionId = sessionId,
                sealId = signedSeal.id,
                chatRoomId = group,
                recipient = alice,
                relays = "wss://relay.example",
                wrapJson = null,
            )
        )

        var hookCalls = 0
        GroupDmSender.beforeWrapWriteForTest = { id ->
            if (id == sessionId) {
                hookCalls += 1
                DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = Instant.fromEpochSeconds(createdAt + HOUR))
            }
        }

        GroupDmSender.onSigned(db, session, listOf(signedSeal))
        assertEquals(1, hookCalls)
        assertFalse(GroupDmSender.sendAgain(db, sessionId))
        assertEquals(emptyList(), db.groupDmDao().getOutbound(sessionId))
        assertEquals(emptyList(), db.groupDmDao().getOwed())
        assertNull(db.groupDmDao().getMessage(group, sent.id))
        val job = assertNotNull(db.groupDmScrubJobDao().get(group, sent.id))
        assertNotNull(job.artifactsDeletedAt)
        assertNotNull(job.storageScrubbedAt)
    }

    @Test
    fun `pending admin removal suppresses group DM completion without dropping non-DM sessions`(): Unit = runBlocking {
        seed()
        val signerKey = KeyPair()
        val thresholdPublicKey = PrivateKey(signerKey.privKey!!).publicKey().value.toHex()
        val dkgId = "dkg-pending-removal-check"
        db.dkgSessionDao().upsert(
            DkgSession(
                id = dkgId,
                chatRoomId = group,
                coordinatorPublicKey = user,
                userPublicKey = user,
                threshold = 1,
                participantCount = 1,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = "02" + "1".repeat(64),
                round1Random = "00".repeat(32),
                round2AuxRandom = "00".repeat(32),
                thresholdPublicKey = thresholdPublicKey,
            )
        )
        db.groupDmScrubJobDao().enqueueAdminRemoval(group)
        assertTrue(db.groupDmScrubJobDao().hasPendingAdminRemoval(group))

        val room = assertNotNull(db.chatRoomDao().findChatRoomById(group))
        suspend fun runSignatureDelivery(sessionId: String, kind: Int, tags: Array<Array<String>>, content: String): Event {
            val signed = NostrSignerSync(signerKey).sign<Event>(createdAt, kind, tags, content)
            val unsignedJson = RumorAssembler.assembleRumor<Event>(
                pubKey = signed.pubKey,
                ev = EventTemplate(signed.createdAt, signed.kind, signed.tags, signed.content),
            ).toJson()
            val session = signingSession(sessionId, FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES).copy(
                dkgSessionId = dkgId,
            )
            val item = FrostSigningItem(
                sessionId = sessionId,
                userPublicKey = user,
                itemIndex = 0,
                unsignedEventJson = unsignedJson,
                eventId = signed.id,
                nonceRandom = "",
                signature = null,
            )
            db.frostSigningSessionDao().upsertSessionAndItems(session, listOf(item))
            val sigEvent = RumorAssembler.assembleRumor<Event>(
                pubKey = user,
                ev = EventTemplate(createdAt, FrostSigningEvents.SIGNATURE, FrostSigningEvents.assembleTags(sessionId), signed.sig),
            )
            FrostSigningManager.processSigningPayload(db, room, sigEvent, user)
            return signed
        }

        val nonDmEvent = runSignatureDelivery("non-dm-during-removal-0001", 1, emptyArray(), "governance or group note")
        assertEquals(FrostSigningStage.COMPLETE, db.frostSigningSessionDao().getSessionById("non-dm-during-removal-0001", user)?.stage)
        assertNotNull(db.groupSignedEventDao().getById(nonDmEvent.id))

        val groupDmSeal = runSignatureDelivery("group-dm-during-removal-0002", SealEvent.KIND, emptyArray(), "sealed group dm")
        assertEquals(FrostSigningStage.COMPLETE, db.frostSigningSessionDao().getSessionById("group-dm-during-removal-0002", user)?.stage)
        assertNull(db.groupSignedEventDao().getById(groupDmSeal.id))
    }

    @Test
    fun `cold completed-session recovery skips expired or admin-removed group DM seals while recovering non-DM sessions`(): Unit = runBlocking {
        seed()
        val signerKey = KeyPair()
        val thresholdPublicKey = PrivateKey(signerKey.privKey!!).publicKey().value.toHex()
        val dkgId = "dkg-cold-recovery-check"
        db.dkgSessionDao().upsert(
            DkgSession(
                id = dkgId,
                chatRoomId = group,
                coordinatorPublicKey = user,
                userPublicKey = user,
                threshold = 1,
                participantCount = 1,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = "02" + "1".repeat(64),
                round1Random = "00".repeat(32),
                round2AuxRandom = "00".repeat(32),
                thresholdPublicKey = thresholdPublicKey,
            )
        )

        suspend fun seedCompleted(sessionId: String, kind: Int, content: String): Event {
            val signed = NostrSignerSync(signerKey).sign<Event>(createdAt, kind, emptyArray(), content)
            val unsignedJson = RumorAssembler.assembleRumor<Event>(
                pubKey = signed.pubKey,
                ev = EventTemplate(signed.createdAt, signed.kind, signed.tags, signed.content),
            ).toJson()
            val session = signingSession(sessionId, FrostSigningStage.COMPLETE).copy(dkgSessionId = dkgId)
            val item = FrostSigningItem(
                sessionId = sessionId,
                userPublicKey = user,
                itemIndex = 0,
                unsignedEventJson = unsignedJson,
                eventId = signed.id,
                nonceRandom = FrostSigningStateAuth.WIPED_NONCE_SENTINEL,
                signature = signed.sig,
            )
            db.frostSigningSessionDao().upsertSessionAndItems(session, listOf(item))
            return signed
        }

        // Case 1: EXPIRY scrub job suppresses cold recovery and signature broadcast of a COMPLETE group-DM session.
        val expiredSessionId = "cold-recovery-expired-dm"
        val expiredSeal = seedCompleted(expiredSessionId, SealEvent.KIND, "expired seal")
        val expiredRumor = rumor(14, group, createdAt + HOUR)
        db.groupDmDao().insertMessage(
            GroupDmMessage(
                rumorId = expiredRumor.id,
                chatRoomId = group,
                conversationId = alice,
                senderPublicKey = group,
                rumorJson = expiredRumor.toJson(),
                createdAt = Instant.fromEpochSeconds(createdAt),
                outgoing = true,
                signingSessionId = expiredSessionId,
            )
        )
        db.groupDmScrubJobDao().enqueueDue(Instant.fromEpochSeconds(createdAt + HOUR))
        FrostSigningManager.resumeCompleted(db, user)
        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, expiredSessionId, user)
        assertNull(db.groupSignedEventDao().getById(expiredSeal.id))
        assertEquals(emptyList(), db.groupDmDao().getOutbound(expiredSessionId))
        assertEquals(0, db.giftWrapPayloadDao().getByChatRoomAndKinds(group, listOf(FrostSigningEvents.SIGNATURE)).size)

        // Case 2: Pending ADMIN_REMOVAL suppresses a COMPLETE group-DM seal, while a non-DM COMPLETE session still recovers.
        db.groupDmScrubJobDao().enqueueAdminRemoval(group)
        val removalDmSessionId = "cold-recovery-removal-dm"
        val removalSeal = seedCompleted(removalDmSessionId, SealEvent.KIND, "admin removal seal")
        val nonDmSessionId = "cold-recovery-non-dm"
        val nonDmEvent = seedCompleted(nonDmSessionId, 1, "recovered governance or note")

        FrostSigningManager.resumeCompleted(db, user)
        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, removalDmSessionId, user)
        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, nonDmSessionId, user)

        assertNull(db.groupSignedEventDao().getById(removalSeal.id))
        assertNotNull(db.groupSignedEventDao().getById(nonDmEvent.id))
        val broadcasts = db.giftWrapPayloadDao().getByChatRoomAndKinds(group, listOf(FrostSigningEvents.SIGNATURE))
        assertEquals(listOf(nonDmSessionId), broadcasts.mapNotNull { FrostSigningEvents.parseSessionId(it.tags) })
    }

    @Test
    fun `admin removal fences an in-flight group DM session caught between propose and record`(): Unit = runBlocking {
        val net = GroupDmNetwork(n = 3, t = 2)
        val recipient = KeyPair()
        val r = recipient.pubKey.toHexKey()
        val proposePaused = CompletableDeferred<String>()
        val allowRecord = CompletableDeferred<Unit>()
        try {
            net.admins = net.members.toSet()
            net.install()
            net.all()
            net.openMessages()
            val a = net.devices[0]
            val profile = NostrSignerSync(recipient).sign<Event>(1_700_000_000, 0, emptyArray(), """{"name":"recipient"}""")
            val inbox = NostrSignerSync(recipient).sign<Event>(1_700_000_000, 10050, arrayOf(arrayOf("relay", "wss://r.example")), "")
            net.devices.forEach { dev ->
                dev.db.nostrEventDao().upsert(NostrEvent(id = profile.id, pubKey = profile.pubKey, kind = profile.kind, tags = profile.tags, content = profile.content, sig = profile.sig, createdAt = Instant.fromEpochSeconds(profile.createdAt)))
                dev.db.nostrEventDao().upsert(NostrEvent(id = inbox.id, pubKey = inbox.pubKey, kind = inbox.kind, tags = inbox.tags, content = inbox.content, sig = inbox.sig, createdAt = Instant.fromEpochSeconds(inbox.createdAt)))
            }
            // Prepare ECDH conversation key first so the test send hits proposeSigningBatch directly.
            val prep = GroupDmSender.send(a.db, a.room, a.publicKey, a.privateKey, listOf(r), "prep")
            if (prep is GroupDmSender.Outcome.Preparing) net.pump()

            GroupDmSender.afterProposeBeforeRecordForTest = { sessionId ->
                proposePaused.complete(sessionId)
                allowRecord.await()
            }
            val sendJob = async(Dispatchers.IO) {
                GroupDmSender.send(a.db, a.room, a.publicKey, a.privateKey, listOf(r), "in-flight secret")
            }
            val sessionId = withTimeout(10.seconds) { proposePaused.await() }

            // Strip any queued MarmotInnerEvent proposal so only FrostSigningSession + FrostSigningItem exist.
            a.db.useWriterConnection { conn ->
                conn.usePrepared("DELETE FROM MarmotInnerEvent WHERE chatRoomId = '${net.roomId}' AND kind = ${FrostSigningEvents.PROPOSAL}") { it.step() }
            }
            assertTrue(a.db.groupDmDao().getOutbound(sessionId).isEmpty())

            // Admin removal runs to completion while send() is still paused before record().
            net.admins = net.members.drop(1).toSet()
            assertTrue(GroupDmReceiver.forgetIfRemoved(a.db, net.roomId, a.publicKey))
            assertFalse(a.db.groupDmScrubJobDao().hasPendingAdminRemoval(net.roomId))
            assertTrue(a.db.groupDmScrubJobDao().hasSigningSession(sessionId))
            assertEquals(FrostSigningStage.FAILED, a.db.frostSigningSessionDao().getSessionById(sessionId, a.publicKey)?.stage)
            assertEquals("", Event.fromJsonOrNull(a.db.frostSigningSessionDao().getItems(sessionId, a.publicKey).single().unsignedEventJson)?.content)

            // Resuming send() and running recovery passes must leave all artifacts erased and unfenced.
            allowRecord.complete(Unit)
            withTimeout(10.seconds) { sendJob.await() }
            FrostSigningManager.resumeCompleted(a.db, a.publicKey)
            FrostSigningManager.resumeAnswered(a.db, a.room, a.publicKey)
            FrostSigningManager.broadcastCompletedSignatureIfMissing(a.db, sessionId, a.publicKey)

            assertEquals(FrostSigningStage.FAILED, a.db.frostSigningSessionDao().getSessionById(sessionId, a.publicKey)?.stage)
            assertEquals("", Event.fromJsonOrNull(a.db.frostSigningSessionDao().getItems(sessionId, a.publicKey).single().unsignedEventJson)?.content)
            assertTrue(a.db.groupDmDao().getMessages(net.roomId).none { it.signingSessionId == sessionId })
            assertTrue(a.db.groupDmDao().getOutbound(sessionId).isEmpty())
            assertTrue(a.db.groupSignedEventDao().getByFrostSigningSessionId(sessionId).isEmpty())
        } finally {
            allowRecord.complete(Unit)
            GroupDmSender.afterProposeBeforeRecordForTest = null
            net.close()
        }
    }
}
