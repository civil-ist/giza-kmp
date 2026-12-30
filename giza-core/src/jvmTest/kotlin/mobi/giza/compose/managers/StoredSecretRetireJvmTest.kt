package mobi.giza.compose.managers

import androidx.room3.withWriteTransaction
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip01Groups.MarmotGroupData
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/**
 * Phase 11 of docs/group-stored-secrets.md: the group stops holding a secret by the room's key
 * signing its retirement, and every holder wipes its share.
 */
class StoredSecretRetireJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2)

    @AfterTest
    fun close() {
        network.close()
    }

    private suspend fun held(type: StoredSecretType): StoredSecret {
        val alice = network.all().first()
        val secret = if (type == StoredSecretType.NSEC) KeyPair().privKey!!.toHex() else "the wifi password"
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, type, "Retiring", secret)
        network.pump()
        network.approveAllSigning()
        assertEquals(StoredSecretState.HELD, alice.secret(dealt.id)!!.state)
        return dealt
    }

    private suspend fun dealsAt(device: StoredSecretNetwork.Device, secretId: String): List<MarmotInnerEvent> =
        device.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.DEAL))
            .filter { StoredSecretEvents.parseSecretId(it.tags) == secretId }

    private fun openOwnShare(device: StoredSecretNetwork.Device, row: MarmotInnerEvent): String? = runCatching {
        val hostSecret = ChillDkgRitualManager.deriveHostSecretKey(device.privateKey)
        val hostPublic = hostSecret.publicKey().value.toHex()
        val dealerHost = StoredSecretEvents.value(row.tags, StoredSecretEvents.HOST_KEY_TAG)!!
        Nip44.decrypt(
            StoredSecretEvents.parseShares(row.tags).getValue(hostPublic),
            hostSecret.value.toByteArray(),
            dealerHost.hexToByteArray().copyOfRange(1, 33),
        )
    }.getOrNull()

    private suspend fun assertDealPurged(device: StoredSecretNetwork.Device, original: MarmotInnerEvent) {
        val current = device.db.marmotInnerEventDao().getById(original.id)
        if (current != null) {
            assertEquals("", current.content)
            assertTrue(StoredSecretEvents.parseShares(current.tags).isEmpty())
            assertNull(openOwnShare(device, current))
        }
        original.marmotGroupEventId?.let { outerId ->
            assertEquals("", device.db.marmotGroupEventDao().getMarmotGroupEventById(outerId)?.encryptedContent)
            assertEquals("", device.db.nostrEventDao().getNostrEventById(outerId)?.content)
        }
    }

    private suspend fun assertOuterPurged(device: StoredSecretNetwork.Device, outerId: String) {
        assertEquals("", device.db.marmotGroupEventDao().getMarmotGroupEventById(outerId)?.encryptedContent)
        assertEquals("", device.db.nostrEventDao().getNostrEventById(outerId)?.content)
    }

    /** Files through the production inner/outer link path, then dispatches the DEAL. */
    private suspend fun fileDealCopy(
        device: StoredSecretNetwork.Device,
        source: MarmotInnerEvent,
        roomId: String,
        innerId: String,
        outerId: String,
    ): MarmotInnerEvent {
        if (device.db.chatRoomDao().findChatRoomById(roomId) == null) {
            device.db.chatRoomDao().upsert(
                ChatRoom(id = roomId, userPublicKey = device.publicKey, subject = "Cross-room copy", description = null, mlsGroupState = null)
            )
        }
        val event = Event(innerId, source.publicKey, source.createdAt.epochSeconds, source.kind, source.tags, source.content, "")
        device.db.nostrEventDao().upsert(
            NostrEvent(
                id = outerId,
                pubKey = source.publicKey,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", roomId)),
                content = "outer transport $outerId",
                sig = "0".repeat(128),
            )
        )
        device.db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = outerId,
                userPublicKey = device.publicKey,
                publicKey = source.publicKey,
                chatRoomId = roomId,
                signature = "0".repeat(128),
                encryptedContent = "outer replay $outerId",
                expiresAt = null,
            )
        )
        val groupEvent = GroupEvent(
            id = outerId,
            pubKey = source.publicKey,
            createdAt = source.createdAt.epochSeconds,
            tags = arrayOf(arrayOf("h", roomId)),
            content = "outer transport $outerId",
            sig = "0".repeat(128),
        )
        assertNull(
            ChatMessage.fromGroupEventResult(
                database = device.db,
                activeKeyPair = device.keyPair,
                groupEvent = groupEvent,
                groupEventResult = GroupEventResult.ApplicationMessage(
                    groupId = roomId,
                    innerEventJson = event.toJson(),
                    senderLeafIndex = 1,
                    epoch = 1,
                ),
                senderIdentity = source.publicKey,
            )
        )
        StoredSecretManager.process(device.db, device.room, event, device.publicKey, device.privateKey)
        return requireNotNull(device.db.marmotInnerEventDao().getById(innerId))
    }

    private suspend fun redeliver(device: StoredSecretNetwork.Device, original: MarmotInnerEvent, secret: StoredSecret) {
        val before = device.secret(secret.id)!!
        device.db.marmotInnerEventDao().upsert(original)
        StoredSecretManager.process(
            device.db,
            device.room,
            Event(original.id, original.publicKey, original.createdAt.epochSeconds, original.kind, original.tags, original.content, ""),
            device.publicKey,
            device.privateKey,
        )
        val after = device.secret(secret.id)!!
        assertEquals(before.state, after.state)
        assertTrue(after.walScrubGeneration >= before.walScrubGeneration)
        assertDealPurged(device, original)
    }

    @Test
    fun `the group retires a stored nsec, every share is wiped, and it signs nothing more`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.NSEC)
        val (_, bob) = network.devices
        val originals = network.devices.associate { device ->
            val original = dealsAt(device, secret.id).single()
            assertTrue(openOwnShare(device, original)?.endsWith(":${secret.id}") == true)
            device to original
        }.toMutableMap()

        // Link Bob's canonical inner DEAL to both encrypted outer transport copies.
        val outerId = "44".repeat(32)
        bob.db.nostrEventDao().upsert(
            NostrEvent(id = outerId, pubKey = bob.publicKey, kind = 445, tags = emptyArray(), content = "outer transport", sig = "0".repeat(128))
        )
        bob.db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = outerId,
                userPublicKey = bob.publicKey,
                publicKey = bob.publicKey,
                chatRoomId = network.roomId,
                signature = "signature",
                encryptedContent = "outer replay copy",
                expiresAt = null,
            )
        )
        originals[bob] = originals.getValue(bob).copy(marmotGroupEventId = outerId)
        bob.db.marmotInnerEventDao().upsert(originals.getValue(bob))

        StoredSecretManager.proposeRetire(bob.db, bob.room, bob.publicKey, secret.id)
        network.pump()
        network.approveAllSigning()

        network.devices.forEach { device ->
            assertEquals(StoredSecretState.RETIRED, device.secret(secret.id)!!.state, "device ${device.index}")
            assertNull(device.db.dkgSessionDao().getSessionById(secret.id, device.publicKey)!!.secretShare, "device ${device.index} wiped its share")
            assertDealPurged(device, originals.getValue(device))
        }
        redeliver(bob, originals.getValue(bob), secret)
        assertFailsWith<IllegalStateException> {
            FrostSigningManager.proposeSigning(bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "after", key = bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey)!!)
        }
    }

    @Test
    fun `a retired secret can no longer be opened`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val (alice, bob) = network.devices
        val originals = network.devices.associate { device -> device to dealsAt(device, secret.id).single() }
        StoredSecretManager.proposeRetire(alice.db, alice.room, alice.publicKey, secret.id)
        network.pump()
        network.approveAllSigning()
        network.devices.forEach { device -> assertDealPurged(device, originals.getValue(device)) }
        redeliver(bob, originals.getValue(bob), secret)
        assertFailsWith<IllegalStateException> {
            StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        }
        // And it cannot be retired twice.
        assertFailsWith<IllegalStateException> { StoredSecretManager.proposeRetire(bob.db, bob.room, bob.publicKey, secret.id) }
    }

    @Test
    fun `retiring a secret closes an already OPENED recovery and prevents opening`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val (alice, bob) = network.devices
        val req = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "Before retire")
        network.pump()
        StoredSecretRecoveryManager.approve(alice.db, alice.room, alice.publicKey, alice.privateKey, req.id)
        network.pump()
        assertEquals("the wifi password", StoredSecretRecoveryManager.open(bob.db, req.id, bob.publicKey, bob.privateKey))
        assertEquals(StoredSecretRecoveryState.OPENED, bob.db.storedSecretDao().getRecovery(req.id)!!.state)

        StoredSecretManager.proposeRetire(alice.db, alice.room, alice.publicKey, secret.id)
        network.pump()
        network.approveAllSigning()

        assertNull(StoredSecretRecoveryManager.open(bob.db, req.id, bob.publicKey, bob.privateKey))
        assertNull(StoredSecretRecoveryManager.reveal(bob.db, req.id, bob.publicKey, bob.privateKey))
        assertEquals(StoredSecretRecoveryState.CLOSED, bob.db.storedSecretDao().getRecovery(req.id)!!.state)
        assertTrue(
            bob.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                .isEmpty()
        )
    }

    @Test
    fun `cross-room and repeatedly linked DEAL copies are cryptographically unopenable after retirement`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val bob = network.devices[1]
        val source = dealsAt(bob, secret.id).single()
        val crossRoomId = "ab".repeat(32)
        val preId = "cd".repeat(32)
        val preOuter1 = "01".repeat(32)
        val preOuter2 = "02".repeat(32)

        val preFirst = fileDealCopy(bob, source, crossRoomId, preId, preOuter1)
        assertTrue(openOwnShare(bob, preFirst)?.endsWith(":${secret.id}") == true)
        val preSecond = fileDealCopy(bob, source, crossRoomId, preId, preOuter2)
        assertEquals(crossRoomId, preSecond.chatRoomId)
        assertEquals(preOuter2, preSecond.marmotGroupEventId)
        assertOuterPurged(bob, preOuter1)
        assertTrue(openOwnShare(bob, preSecond)?.endsWith(":${secret.id}") == true)

        StoredSecretManager.proposeRetire(bob.db, bob.room, bob.publicKey, secret.id)
        network.pump()
        network.approveAllSigning()

        assertEquals(StoredSecretState.RETIRED, bob.secret(secret.id)!!.state)
        assertDealPurged(bob, preSecond)
        assertOuterPurged(bob, preOuter1)
        assertOuterPurged(bob, preOuter2)
        assertNull(openOwnShare(bob, requireNotNull(bob.db.marmotInnerEventDao().getById(preSecond.id))))

        val postId = "ef".repeat(32)
        val postOuter1 = "03".repeat(32)
        val postOuter2 = "04".repeat(32)
        val postFirst = fileDealCopy(bob, source, crossRoomId, postId, postOuter1)
        assertEquals(crossRoomId, postFirst.chatRoomId)
        assertEquals(postOuter1, postFirst.marmotGroupEventId)
        assertDealPurged(bob, postFirst)
        assertNull(openOwnShare(bob, requireNotNull(bob.db.marmotInnerEventDao().getById(postFirst.id))))
        val postSecond = fileDealCopy(bob, source, crossRoomId, postId, postOuter2)
        assertDealPurged(bob, postSecond)
        assertOuterPurged(bob, postOuter1)
        assertOuterPurged(bob, postOuter2)
        assertNull(openOwnShare(bob, requireNotNull(bob.db.marmotInnerEventDao().getById(postSecond.id))))
    }

    @Test
    fun `retirement sanitizes more than one thousand inner and outer DEAL copies`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val bob = network.devices[1]
        val source = dealsAt(bob, secret.id).single()
        val copies = (0 until 1_001).map { index ->
            "%064x".format(0x100000 + index) to "%064x".format(0x200000 + index)
        }
        bob.db.withWriteTransaction {
            copies.forEach { (innerId, outerId) ->
                bob.db.nostrEventDao().upsert(
                    NostrEvent(
                        id = outerId,
                        pubKey = source.publicKey,
                        kind = GroupEvent.KIND,
                        tags = arrayOf(arrayOf("h", network.roomId)),
                        content = "outer transport $outerId",
                        sig = "0".repeat(128),
                    )
                )
                bob.db.marmotGroupEventDao().upsert(
                    MarmotGroupEvent(
                        id = outerId,
                        userPublicKey = bob.publicKey,
                        publicKey = source.publicKey,
                        chatRoomId = network.roomId,
                        signature = "0".repeat(128),
                        encryptedContent = "outer replay $outerId",
                        expiresAt = null,
                    )
                )
                bob.db.marmotInnerEventDao().upsert(source.copy(id = innerId, marmotGroupEventId = outerId))
            }
        }
        assertTrue(openOwnShare(bob, copies.first().let { bob.db.marmotInnerEventDao().getById(it.first)!! })?.endsWith(":${secret.id}") == true)

        StoredSecretManager.proposeRetire(bob.db, bob.room, bob.publicKey, secret.id)
        network.pump()
        network.approveAllSigning()

        copies.forEach { (innerId, outerId) ->
            val purged = requireNotNull(bob.db.marmotInnerEventDao().getById(innerId))
            assertEquals("", purged.content)
            assertTrue(StoredSecretEvents.parseShares(purged.tags).isEmpty())
            assertNull(openOwnShare(bob, purged))
            assertOuterPurged(bob, outerId)
        }
    }

    @Test
    fun `outbound DEAL relinking erases replaced outer copies and skips broadcast after retirement`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val alice = network.devices.first()
        val dealRow = dealsAt(alice, secret.id).single()

        val mlsGroup = MlsGroup.create(
            identity = alice.publicKey.hexToByteArray(),
            initialExtensions = listOf(
                MarmotGroupData.bootstrap(
                    nostrGroupId = network.roomId,
                    creatorPubKey = alice.publicKey,
                    outboxRelays = Relays.DefaultDMRelayList.map { it.url },
                ).toExtension()
            ),
            policy = MarmotGroupPolicy,
        )
        val updatedRoom = alice.room.chatRoom.copy(mlsGroupState = mlsGroup.saveState().encodeTls().toHex())
        alice.db.chatRoomDao().upsert(updatedRoom)
        val localRoom = alice.room.copy(chatRoom = updatedRoom)

        val bob = network.devices[1]
        val liveInner = dealRow.copy(id = "71".repeat(32), publicKey = bob.publicKey, marmotGroupEventId = null)
        alice.db.marmotInnerEventDao().upsert(liveInner)
        val firstOuter = alice.db.marmotOutboundDao().encryptAndSendMarmotInnerEvent(
            localChatRoom = localRoom,
            mlsGroup = mlsGroup,
            marmotInnerEvent = liveInner,
            nostrSignerSync = NostrSignerSync(alice.keyPair),
        )
        assertTrue(firstOuter.encryptedContent().isNotEmpty())
        val firstBroadcasts = alice.db.broadcastNostrEventRequestDao()
            .getBroadcastNostrEventRequestsByNostrEventId(firstOuter.id)
        assertTrue(firstBroadcasts.isNotEmpty())

        // Second outbound relink while secret is still HELD must sanitize the replaced outer copy.
        val secondOuter = alice.db.marmotOutboundDao().encryptAndSendMarmotInnerEvent(
            localChatRoom = localRoom,
            mlsGroup = mlsGroup,
            marmotInnerEvent = liveInner,
            nostrSignerSync = NostrSignerSync(alice.keyPair),
        )
        assertTrue(secondOuter.id != firstOuter.id)
        assertOuterPurged(alice, firstOuter.id)

        // Retire the secret, clearing live inner + secondOuter ciphertext.
        StoredSecretManager.proposeRetire(alice.db, alice.room, alice.publicKey, secret.id)
        network.pump()
        network.approveAllSigning()
        assertEquals(StoredSecretState.RETIRED, alice.secret(secret.id)!!.state)
        assertDealPurged(alice, liveInner.copy(marmotGroupEventId = secondOuter.id))

        // Stale outbound send carrying the captured raw DEAL must not restore plaintext or queue broadcast.
        val postOuter = alice.db.marmotOutboundDao().encryptAndSendMarmotInnerEvent(
            localChatRoom = localRoom,
            mlsGroup = mlsGroup,
            marmotInnerEvent = liveInner,
            nostrSignerSync = NostrSignerSync(alice.keyPair),
        )
        assertOuterPurged(alice, postOuter.id)
        val purgedRow = requireNotNull(alice.db.marmotInnerEventDao().getById(liveInner.id))
        assertEquals("", purgedRow.content)
        assertTrue(StoredSecretEvents.parseShares(purgedRow.tags).isEmpty())
        assertNull(openOwnShare(alice, purgedRow))
        assertTrue(
            alice.db.broadcastNostrEventRequestDao()
                .getBroadcastNostrEventRequestsByNostrEventId(postOuter.id)
                .isEmpty()
        )
    }
}
