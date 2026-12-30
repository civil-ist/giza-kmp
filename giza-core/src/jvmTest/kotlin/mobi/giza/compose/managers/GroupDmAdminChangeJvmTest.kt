package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.crypto.FrostSigningStateAuth
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupDmMessage
import mobi.giza.compose.database.model.GroupDmOutbound
import mobi.giza.compose.database.model.GroupDmScrubJob.Companion.ADMIN_REMOVAL_ROOM
import mobi.giza.compose.database.model.GroupDmScrubJob.Companion.adminRemovalSession
import mobi.giza.compose.database.model.GroupEcdhPartial
import mobi.giza.compose.database.model.GroupEcdhRound
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.groupdm.AdminSeal
import mobi.giza.compose.nostr.groupdm.EcdhPurpose
import mobi.giza.compose.nostr.groupdm.GroupDmManifest
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents

/**
 * Phase 10 of docs/group-threshold-ecdh.md: admin changes need nothing new. A removed admin is
 * cut off from new mail at once and forgets what it kept; a promoted one reads the history;
 * and a share rotation leaves every kept key valid, because the group's key never changed (D1).
 */
class GroupDmAdminChangeJvmTest {
    private val net = GroupDmNetwork(n = 4, t = 2)
    private val a get() = net.devices[0]
    private val b get() = net.devices[1]
    private val c get() = net.devices[2]
    private val d get() = net.devices[3]

    @BeforeTest
    fun setUp() = runBlocking {
        net.admins = net.members.take(3).toSet()
        net.install()
        net.all()
        net.openMessages()
    }

    @AfterTest
    fun tearDown() {
        GroupDmScrubStorage.verifyScrub = { it.scrubFreedPagesAndVacuumVerified() }
        net.close()
    }

    private val sender = KeyPair()

    private suspend fun texts(device: GroupDmNetwork.Device) =
        device.db.groupDmDao().getMessages(net.roomId).map { Event.fromJson(it.rumorJson).content }.sorted()

    private fun signingSession(device: GroupDmNetwork.Device, id: String) = FrostSigningSession(
        id = id,
        chatRoomId = net.roomId,
        coordinatorPublicKey = device.publicKey,
        userPublicKey = device.publicKey,
        dkgSessionId = "dkg-$id",
        threshold = 1,
        participantCount = 1,
        signerId = 1,
        stage = FrostSigningStage.COMPLETE,
    )

    private fun seal(device: GroupDmNetwork.Device, sessionId: String, ciphertext: String): FrostSigningItem {
        val event = RumorAssembler.assembleRumor(net.roomId, EventTemplate(1_800_000_000L, SealEvent.KIND, emptyArray(), ciphertext))
        return FrostSigningItem(sessionId = sessionId, userPublicKey = device.publicKey, itemIndex = 0, unsignedEventJson = event.toJson(), eventId = event.id,
            nonceRandom = "", signature = "f".repeat(128))
    }

    private suspend fun transport(
        device: GroupDmNetwork.Device,
        innerId: String,
        outerId: String,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ) {
        device.db.nostrEventDao().upsert(NostrEvent(id = outerId, pubKey = device.publicKey, kind = MarmotGroupEvent.KIND,
            tags = arrayOf(arrayOf("h", net.roomId)), content = "outer $innerId", sig = "0".repeat(128)))
        device.db.marmotGroupEventDao().upsert(MarmotGroupEvent(id = outerId, userPublicKey = device.publicKey,
            publicKey = device.publicKey, chatRoomId = net.roomId, signature = "0".repeat(128),
            encryptedContent = "encrypted $innerId", expiresAt = null))
        device.db.marmotInnerEventDao().upsert(MarmotInnerEvent(id = innerId, publicKey = device.publicKey,
            chatRoomId = net.roomId, kind = kind, tags = tags, content = content, marmotGroupEventId = outerId))
    }

    private suspend fun proposal(device: GroupDmNetwork.Device, sessionId: String, innerId: String, outerId: String, groupDm: Boolean) {
        val manifestTags = if (groupDm) {
            arrayOf(arrayOf(GroupDmManifest.MANIFEST_TAG, "sealed manifest"), arrayOf(GroupDmManifest.SLOT_TAG, device.publicKey, "slot"))
        } else {
            arrayOf(arrayOf("inbox_manifest", "nip4e manifest"))
        }
        transport(device, innerId, outerId, FrostSigningEvents.PROPOSAL, FrostSigningEvents.assembleTags(sessionId) + manifestTags,
            if (groupDm) "group dm proposal" else "unrelated proposal")
    }

    private fun signedSeal(device: GroupDmNetwork.Device, item: FrostSigningItem, sessionId: String) = GroupSignedEvent(
        id = item.eventId, chatRoomId = net.roomId, publicKey = net.roomId, kind = SealEvent.KIND, tags = emptyArray(),
        content = "signed seal", signature = "f".repeat(128), frostSigningSessionId = sessionId,
        createdAt = Instant.fromEpochSeconds(1_800_000_000L),
    )

    @Test
    fun `after C's removal a new message opens on A and B, and C gets no slot, opens nothing, and forgets`(): Unit = runBlocking {
        net.receive(net.wrapFrom(sender, "before"), a, b, c)
        net.pump()
        assertEquals(listOf("before"), texts(c))
        assertNotNull(c.db.groupDmDao().getConversationKey(net.roomId, sender.pubKey.toHexKey()))

        net.admins = setOf(net.members[0], net.members[1])
        val after = net.wrapFrom(sender, "after")
        net.receive(after, a, b, c)
        val sentBefore = net.outbox(a).map { it.id }.toSet()
        net.pump()
        assertEquals(listOf("after", "before"), texts(a))
        assertEquals(listOf("after", "before"), texts(b))
        net.outbox(a).filter { it.id !in sentBefore && it.kind == GroupEcdhEvents.PARTIALS }.forEach {
            assertFalse(net.hostKeys[2] in AdminSeal.parseSlots(it.tags).keys, "no slot for C")
        }

        // C's device sees itself removed on its next sweep, and forgets.
        GroupEcdhManager.sweep(c.db, c.publicKey, c.privateKey)
        assertEquals(emptyList(), texts(c))
        assertEquals(emptyList(), c.db.groupDmDao().getConversationKeys(net.roomId))
        val line = c.db.chatMessageDao().getChatMessagesByChatRoomId(net.roomId).map { it.chatMessage }
            .single { it.messageType == ChatMessage.TYPE_GROUP_DM_FORGOTTEN }
        assertTrue("forgot" in line.content)
        // Once: a second sweep has nothing to forget.
        assertFalse(GroupDmReceiver.forgetIfRemoved(c.db, net.roomId, c.publicKey))
    }

    @Test
    fun `admin removal durably purges transport and signing copies without touching NIP4E state`(): Unit = runBlocking {
        val targetId = "removed-admin-signing"
        val heldId = "held-group-dm-proposal"
        val otherId = "unrelated-nip4e-signing"
        val targetItem = seal(c, targetId, "target ciphertext")
        val heldItem = seal(c, heldId, "held proposal ciphertext")
        val otherItem = seal(c, otherId, "nip4e ciphertext")
        c.db.frostSigningSessionDao().upsertSessionAndItems(signingSession(c, targetId), listOf(targetItem))
        c.db.frostSigningSessionDao().upsertSessionAndItems(signingSession(c, heldId), listOf(heldItem))
        c.db.frostSigningSessionDao().upsertSessionAndItems(signingSession(c, otherId), listOf(otherItem))
        val targetBefore = assertNotNull(c.db.frostSigningSessionDao().getSessionById(targetId, c.publicKey))
        val otherBefore = assertNotNull(c.db.frostSigningSessionDao().getSessionById(otherId, c.publicKey))
        val rumor = RumorAssembler.assembleRumor(net.roomId, EventTemplate(1_800_000_000L, 14, emptyArray(), "outgoing"))
        c.db.groupDmDao().insertMessage(GroupDmMessage(rumorId = rumor.id, chatRoomId = net.roomId, conversationId = sender.pubKey.toHexKey(),
            senderPublicKey = net.roomId, rumorJson = rumor.toJson(), createdAt = Instant.fromEpochSeconds(1_800_000_000L),
            outgoing = true, signingSessionId = targetId))
        c.db.groupDmDao().insertOutbound(GroupDmOutbound(signingSessionId = targetId, sealId = targetItem.eventId,
            chatRoomId = net.roomId, recipient = sender.pubKey.toHexKey(), relays = "", wrapJson = "outbound ciphertext"))
        c.db.groupSignedEventDao().upsert(signedSeal(c, targetItem, targetId))
        c.db.groupSignedEventDao().upsert(signedSeal(c, heldItem, heldId))
        c.db.groupSignedEventDao().upsert(signedSeal(c, otherItem, otherId))
        proposal(c, targetId, "a".repeat(64), "b".repeat(64), groupDm = true)
        proposal(c, heldId, "c".repeat(64), "d".repeat(64), groupDm = true)
        proposal(c, otherId, "e".repeat(64), "f".repeat(64), groupDm = false)
        transport(c, "1".repeat(64), "2".repeat(64), GroupEcdhEvents.PARTIALS,
            arrayOf(arrayOf("dm_slot", c.publicKey, "sealed partial")), "partial ciphertext")
        transport(c, "3".repeat(64), "4".repeat(64), GroupEcdhEvents.FAILURE,
            arrayOf(arrayOf("dm_slot", c.publicKey, "sealed failure")), "failure ciphertext")
        c.db.groupDmDao().insertRound(GroupEcdhRound(id = "admin-round", chatRoomId = net.roomId, generation = 0,
            point = "a".repeat(64), purpose = EcdhPurpose.WRAP, ref = "wrap"))
        c.db.groupDmDao().insertPartial(GroupEcdhPartial(roundId = "admin-round", participantId = 1,
            senderPublicKey = c.publicKey, partial = "partial", proof = "proof", verified = true))

        net.admins = setOf(net.members[0], net.members[1])
        GroupDmScrubStorage.verifyScrub = { false }
        assertFalse(GroupDmReceiver.forgetIfRemoved(c.db, net.roomId, c.publicKey))

        assertEquals(emptyList(), texts(c))
        assertEquals(emptyList(), c.db.groupDmDao().getConversationKeys(net.roomId))
        assertNull(c.db.groupDmDao().newestWrapCreatedAt(net.roomId))
        assertEquals(emptyList(), c.db.groupDmDao().getOutbound(targetId))
        assertNull(c.db.groupDmDao().getRound("admin-round"))
        assertEquals(emptyList(), c.db.groupDmDao().getPartials("admin-round"))
        listOf(targetId, heldId).forEach { id ->
            assertEquals("", Event.fromJson(c.db.frostSigningSessionDao().getItems(id, c.publicKey).single().unsignedEventJson).content)
        }
        assertEquals(otherItem, c.db.frostSigningSessionDao().getItems(otherId, c.publicKey).single())
        assertNull(c.db.groupSignedEventDao().getById(targetItem.eventId))
        assertNull(c.db.groupSignedEventDao().getById(heldItem.eventId))
        assertNotNull(c.db.groupSignedEventDao().getById(otherItem.eventId))
        assertEquals("", c.db.marmotInnerEventDao().getById("a".repeat(64))?.content)
        assertEquals("", c.db.marmotInnerEventDao().getById("c".repeat(64))?.content)
        assertEquals("unrelated proposal", c.db.marmotInnerEventDao().getById("e".repeat(64))?.content)
        assertEquals("encrypted ${"e".repeat(64)}", c.db.marmotGroupEventDao().getMarmotGroupEventById("f".repeat(64))?.encryptedContent)
        listOf("1".repeat(64), "3".repeat(64)).forEach { id ->
            val inner = assertNotNull(c.db.marmotInnerEventDao().getById(id))
            assertEquals("", inner.content)
            assertTrue(inner.tags.isEmpty())
        }
        assertEquals("", c.db.marmotGroupEventDao().getMarmotGroupEventById("2".repeat(64))?.encryptedContent)
        assertEquals("", c.db.nostrEventDao().getNostrEventById("4".repeat(64))?.content)
        val targetAfter = assertNotNull(c.db.frostSigningSessionDao().getSessionById(targetId, c.publicKey))
        assertNotEquals(targetBefore.stateAuthMac, targetAfter.stateAuthMac)
        assertEquals(targetAfter.stateAuthMac, c.db.frostSigningSessionLedgerDao().getMac(targetId, c.publicKey))
        assertEquals(otherBefore, c.db.frostSigningSessionDao().getSessionById(otherId, c.publicKey))
        val roomJob = assertNotNull(c.db.groupDmScrubJobDao().get(net.roomId, ADMIN_REMOVAL_ROOM))
        assertNotNull(roomJob.artifactsDeletedAt)
        assertNull(roomJob.storageScrubbedAt)
        assertNotNull(c.db.groupDmScrubJobDao().get(net.roomId, adminRemovalSession(heldId)))

        GroupDmScrubStorage.verifyScrub = { it.scrubFreedPagesAndVacuumVerified() }
        assertTrue(GroupDmReceiver.forgetIfRemoved(c.db, net.roomId, c.publicKey), "the empty room short-circuited its durable retry")
        assertNotNull(c.db.groupDmScrubJobDao().get(net.roomId, ADMIN_REMOVAL_ROOM)?.storageScrubbedAt)
        assertNotNull(c.db.groupDmScrubJobDao().get(net.roomId, adminRemovalSession(heldId))?.storageScrubbedAt)
        assertFalse(GroupDmReceiver.forgetIfRemoved(c.db, net.roomId, c.publicKey))
        assertEquals(1, c.db.chatMessageDao().getChatMessagesByChatRoomId(net.roomId).count {
            it.chatMessage.messageType == ChatMessage.TYPE_GROUP_DM_FORGOTTEN
        })
    }

    @Test
    fun `admin removal fails nonterminal signing sessions cleanly and still emits the forgotten notice`(): Unit = runBlocking {
        val activeId = "nonterminal-removed-admin-signing"
        val item = seal(c, activeId, "in-flight ciphertext").copy(nonceRandom = "cafe".repeat(16))
        val session = signingSession(c, activeId).copy(stage = FrostSigningStage.COLLECTING_NONCES)
        c.db.frostSigningSessionDao().upsertSessionAndItems(session, listOf(item))
        val before = assertNotNull(c.db.frostSigningSessionDao().getSessionById(activeId, c.publicKey))
        val rumor = RumorAssembler.assembleRumor(net.roomId, EventTemplate(1_800_000_000L, 14, emptyArray(), "in-flight"))
        c.db.groupDmDao().insertMessage(
            GroupDmMessage(
                rumorId = rumor.id, chatRoomId = net.roomId, conversationId = sender.pubKey.toHexKey(),
                senderPublicKey = net.roomId, rumorJson = rumor.toJson(),
                createdAt = Instant.fromEpochSeconds(1_800_000_000L), outgoing = true, signingSessionId = activeId,
            )
        )
        c.db.groupDmDao().insertOutbound(
            GroupDmOutbound(signingSessionId = activeId, sealId = item.eventId, chatRoomId = net.roomId, recipient = sender.pubKey.toHexKey(), relays = "", wrapJson = "in-flight outbound")
        )
        c.db.groupSignedEventDao().upsert(signedSeal(c, item, activeId))
        proposal(c, activeId, "9".repeat(64), "8".repeat(64), groupDm = true)

        net.admins = setOf(net.members[0], net.members[1])
        assertTrue(GroupDmReceiver.forgetIfRemoved(c.db, net.roomId, c.publicKey))

        val failed = assertNotNull(c.db.frostSigningSessionDao().getSessionById(activeId, c.publicKey))
        assertEquals(FrostSigningStage.FAILED, failed.stage)
        assertEquals("Removed from group admins", failed.failureReason)
        assertNotEquals(before.stateAuthMac, failed.stateAuthMac)
        assertEquals(failed.stateAuthMac, c.db.frostSigningSessionLedgerDao().getMac(activeId, c.publicKey))
        val afterItem = c.db.frostSigningSessionDao().getItems(activeId, c.publicKey).single()
        assertEquals(FrostSigningStateAuth.WIPED_NONCE_SENTINEL, afterItem.nonceRandom)
        assertNull(afterItem.signature)
        assertEquals("", Event.fromJson(afterItem.unsignedEventJson).content)
        assertEquals("", c.db.marmotInnerEventDao().getById("9".repeat(64))?.content)
        assertEquals("", c.db.marmotGroupEventDao().getMarmotGroupEventById("8".repeat(64))?.encryptedContent)
        assertNull(c.db.groupSignedEventDao().getById(item.eventId))
        assertEquals(1, c.db.chatMessageDao().getChatMessagesByChatRoomId(net.roomId).count {
            it.chatMessage.messageType == ChatMessage.TYPE_GROUP_DM_FORGOTTEN
        })
    }

    @Test
    fun `after a promotion, the new admin's device answers rounds and reads the history`(): Unit = runBlocking {
        net.receive(net.wrapFrom(sender, "history"), a, b, c, d)
        net.pump()
        assertEquals(emptyList(), texts(d))

        net.admins = net.members.toSet()
        // D's catch-up brings the old wrap; the others answer it although they combined long ago.
        net.devices.forEach { device -> device.db.groupDmDao().getWrapsInState(net.roomId, "OPENED").firstOrNull()?.let { net.receive(Event.fromJson(it.wrapJson), d) } }
        net.pump()
        assertEquals(listOf("history"), texts(d))

        // And D answers a new round as one of the admins, with A's app closed.
        val fresh = net.wrapFrom(KeyPair(), "new")
        net.receive(fresh, b, d)
        net.pump(between = listOf(b, d))
        assertEquals(listOf("history", "new"), texts(d))
        assertEquals(listOf("history", "new"), texts(b))
    }

    @Test
    fun `a share rotation after the removal leaves every kept key valid on A and B`(): Unit = runBlocking {
        net.receive(net.wrapFrom(sender, "one"), a, b, c)
        net.pump()
        val keyBefore = a.db.groupDmDao().getConversationKey(net.roomId, sender.pubKey.toHexKey())!!.conversationKey

        net.admins = setOf(net.members[0], net.members[1])
        rotate(without = c)
        assertEquals(1, a.context()!!.generation)

        // The kept key opens the next message's seal; only the wrap's round runs, at generation 1.
        net.receive(net.wrapFrom(sender, "two"), a, b)
        net.pump(between = listOf(a, b))
        assertEquals(listOf("one", "two"), texts(a))
        assertEquals(keyBefore, a.db.groupDmDao().getConversationKey(net.roomId, sender.pubKey.toHexKey())!!.conversationKey)

        // A new correspondent's key, made at generation 1, is the one their own app computes.
        val newcomer = KeyPair()
        net.receive(net.wrapFrom(newcomer, "hello"), a, b)
        net.pump(between = listOf(a, b))
        val kept = a.db.groupDmDao().getConversationKey(net.roomId, newcomer.pubKey.toHexKey())!!.conversationKey
        assertEquals(Nip44v2().computeConversationKey(newcomer.privKey!!, net.roomId.hexToByteArray()).toHex(), kept)
        // C, rotated out and no longer an admin, takes no part.
        assertNull(c.context())
    }

    /** Generation 1 on the same key, `s'ᵢ = sᵢ + k·(i+1)`, with [without] withheld, as a rotation would leave it. */
    private suspend fun rotate(without: GroupDmNetwork.Device) {
        val k = PrivateKey(Crypto.sha256("rotation".encodeToByteArray()))
        val shares = net.keyMaterial.secretShares.mapIndexed { id, s -> s + k * PrivateKey(ByteArray(32).also { it[31] = (id + 1).toByte() }) }
        val publicShares = shares.joinToString(",") { it.publicKey().value.toHex() }
        net.devices.forEach { device ->
            val withheld = device === without
            device.db.keyShareDao().upsert(
                KeyShareGeneration(
                    dkgSessionId = net.ceremonyId, userPublicKey = device.publicKey, generation = 1,
                    secretShare = if (withheld) null else shares[net.idOf[device.index]].value.toHex(),
                    publicShares = publicShares, state = ShareGenerationState.ACTIVE, activatedAt = Clock.System.now(),
                )
            )
            device.db.keyShareDao().upsert(net.members.indices.map { i ->
                KeyShareMember(net.ceremonyId, device.publicKey, 1, net.idOf[i], net.members[i], net.hostKeys[i], if (net.devices[i] === without) ShareStanding.RETIRED else ShareStanding.LIVE)
            })
        }
    }
}
