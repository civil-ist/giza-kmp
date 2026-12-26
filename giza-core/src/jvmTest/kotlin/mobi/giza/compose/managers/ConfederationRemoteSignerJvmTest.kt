package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.useWriterConnection
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationCarry
import mobi.giza.compose.database.model.ConfederationCeremonyStage
import mobi.giza.compose.database.model.ConfederationSigningAttempt
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseGroupInboxRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toKeyPair
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWire
import mobi.giza.compose.nostr.inbox.InboxWrap
import okio.Path.Companion.toPath

/**
 * End-to-end Milestone 2 integration test:
 *
 * Runs a full 2-group confederation DKG ceremony, cross-group NIP-4E inbox bridging
 * ([ConfederationBridge]), and confederation threshold signing ([ConfederationSigningManager])
 * where one admin (`11`) operates as a NIP-46 remote-signer identity:
 *
 * - Its [ConfederationActor.hostKeySeed] is a device-local 32-byte seed completely unrelated to
 *   its personal Nostr private key.
 * - Its [ConfederationActor.signer] is an async [NostrSigner] that asserts it is NEVER invoked
 *   during in-transaction `recordFromRoomOnly` calls (verifying SQLite write locks are never held
 *   across remote-signer waits).
 * - All 6 devices finish the ceremony with the exact same confederation public key and finish
 *   signing with the exact same valid Schnorr signature under that confederation key.
 */
class ConfederationRemoteSignerJvmTest {

    private val network = ConfederationPeople(
        adminsByGroup = listOf(listOf(11, 12, 13), listOf(21, 22, 23)),
        tag = 0x81,
    )

    @AfterTest
    fun tearDown() {
        ConfederationSigningManager.lockedForTest = null
        ConfederationSigningManager.beforeCompleteCommitForTest = null
        ConfederationSigningManager.forgetSignersForTest()
        network.close()
    }

    private class CountingRemoteSigner(
        private val delegate: NostrSignerInternal,
        var onBeforeSign: (suspend (Int) -> Unit)? = null,
    ) : NostrSigner(delegate.pubKey) {
        var forbidCalls: Boolean = false
        val signedKinds = mutableListOf<Int>()
        var nip44EncryptCount: Int = 0

        override fun isWriteable(): Boolean = true

        override suspend fun <T : Event> sign(
            createdAt: Long,
            kind: Int,
            tags: Array<Array<String>>,
            content: String,
        ): T {
            check(!forbidCalls) { "Remote signer sign(kind=$kind) must not run inside a DB transaction" }
            onBeforeSign?.invoke(kind)
            signedKinds += kind
            return delegate.sign(createdAt, kind, tags, content)
        }

        override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String =
            delegate.nip04Encrypt(plaintext, toPublicKey)

        override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String =
            delegate.nip04Decrypt(ciphertext, fromPublicKey)

        override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String {
            check(!forbidCalls) { "Remote signer nip44Encrypt must not run inside a DB transaction" }
            nip44EncryptCount++
            return delegate.nip44Encrypt(plaintext, toPublicKey)
        }

        override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String =
            delegate.nip44Decrypt(ciphertext, fromPublicKey)

        override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent =
            delegate.decryptZapEvent(event)

        override suspend fun deriveKey(nonce: HexKey): HexKey =
            throw UnsupportedOperationException("NIP-46 remote signer does not support deriveKey")

        override suspend fun signPsbt(psbtHex: String): String =
            delegate.signPsbt(psbtHex)

        override fun hasForegroundSupport(): Boolean = true
    }

    private data class RemoteFixture(
        val device: ConfederationPeople.Device,
        val actor: ConfederationActor,
        val signer: CountingRemoteSigner,
        val confederation: Confederation,
    )

    private suspend fun formedRemoteFixture(): RemoteFixture {
        network.setUp()
        val remoteDevice = network.device(11)
        val distinctHostKeySeed = ByteArray(32) { (0x90 + it).toByte() }
        val remoteSigner = CountingRemoteSigner(NostrSignerInternal(KeyPair(privKey = remoteDevice.nsec)))
        val remoteActor = ConfederationActor(hostKeySeed = distinctHostKeySeed, signer = remoteSigner)
        network.devices.values.forEach { device ->
            if (device === remoteDevice) {
                ConfederationRitualManager.join(device.db, network.proposalId, device.person, remoteActor)
            } else {
                ConfederationRitualManager.join(device.db, network.proposalId, device.person, device.nsec)
            }
        }
        pumpWithRemoteDevice(remoteDevice, remoteActor, remoteSigner)
        network.ceremonies().forEach { (person, ceremony) ->
            assertEquals(ConfederationCeremonyStage.COMPLETE, ceremony?.stage, "${person.take(6)}: ${ceremony?.failureReason}")
        }
        val confederation = assertNotNull(remoteDevice.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId))
        return RemoteFixture(remoteDevice, remoteActor, remoteSigner, confederation)
    }

    private suspend fun endorsedChange(
        confederationId: HexKey,
        content: String,
    ): Pair<ConfederationChangeStatements.Change, List<Event>> {
        val now = Clock.System.now().epochSeconds
        val changeRumor = ConfederationChangeStatements.change(
            network.groups[0], network.groups.drop(1), confederationId,
            threshold = 2, base = null, eventTags = emptyArray(), eventContent = content,
            createdAt = now - 5, expiresAt = now + 1000, kind = TextNoteEvent.KIND,
        )
        val change = assertNotNull(ConfederationChangeStatements.parseChange(changeRumor))
        val endorsement = ConfederationChangeStatements.endorsement(network.groups[1], change, now - 4)
        network.devices.values.forEach { device ->
            ConfederationProfileManager.recordStatement(device.db, changeRumor, ConfederationStatementFixture.seal(network.groupKeys[0], changeRumor), null)
            ConfederationProfileManager.recordStatement(device.db, endorsement, ConfederationStatementFixture.seal(network.groupKeys[1], endorsement), null)
        }
        val vouchers = network.groups.indices.map { index ->
            val template = ConfederationChangeStatements.voucherTemplate(change, now - 3)
            val key = network.groupKeys[index]
            val id = EventHasher.hashId(network.groups[index], template.createdAt, template.kind, template.tags, template.content)
            Event(
                id, network.groups[index], template.createdAt, template.kind, template.tags, template.content,
                Nip01Crypto.sign(id.hexToByteArray(), key.value.toByteArray()).toHex(),
            )
        }
        network.devices.values.forEach { device -> vouchers.forEach { ConfederationProfileManager.recordVoucher(device.db, it) } }
        return change to vouchers
    }

    private suspend fun propose(
        fixture: RemoteFixture,
        change: ConfederationChangeStatements.Change,
        vouchers: List<Event>,
    ): ConfederationSigningAttempt = ConfederationSigningManager.propose(
        database = fixture.device.db,
        confederationId = fixture.confederation.id,
        userPublicKey = fixture.device.person,
        kind = TextNoteEvent.KIND,
        tags = emptyArray(),
        content = change.event.content,
        actor = fixture.actor,
        createdAt = change.event.createdAt,
        vouchers = vouchers,
    )

    private suspend fun pumpWithRemoteDevice(
        remoteDevice: ConfederationPeople.Device,
        remoteActor: ConfederationActor,
        remoteSigner: CountingRemoteSigner,
    ) {
        val online = network.devices.values.toList()
        val envelopes = listOf(ConfederationRitualEvents.CARRIED, ConfederationSigningEvents.CARRIED)
        var moved = true
        while (moved) {
            moved = false
            for (from in online) for (group in network.groups) {
                from.db.marmotInnerEventDao().getByChatRoomAndKinds(group, envelopes)
                    .filter { it.publicKey == from.person }
                    .sortedWith(compareBy({ it.createdAt }, { it.id }))
                    .forEach { q ->
                        online.filter { it !== from }.forEach { to ->
                            val room = to.db.chatRoomDao().findChatRoomById(group) ?: return@forEach
                            if (!to.received.add(group + q.id)) return@forEach
                            moved = true
                            to.db.marmotInnerEventDao().upsert(q)
                            val envelope = Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, "")
                            if (to === remoteDevice) {
                                // Mirror NostrDao.@Transaction (record-only, zero signer calls)
                                // followed by DatabaseNostrRepository post-lock drainHeard.
                                remoteSigner.forbidCalls = true
                                try {
                                    if (q.kind == ConfederationRitualEvents.CARRIED) {
                                        ConfederationRitualManager.recordFromRoomOnly(to.db, room, envelope, to.person)
                                    } else {
                                        ConfederationSigningManager.recordFromRoomOnly(to.db, room, envelope, to.person)
                                    }
                                } finally {
                                    remoteSigner.forbidCalls = false
                                }
                                if (q.kind == ConfederationRitualEvents.CARRIED) {
                                    ConfederationRitualManager.drainHeard(to.db, to.person, remoteActor)
                                } else {
                                    ConfederationSigningManager.drainHeard(to.db, to.person, remoteActor)
                                }
                            } else {
                                if (q.kind == ConfederationRitualEvents.CARRIED) {
                                    ConfederationRitualManager.processFromRoom(to.db, room, envelope, to.person, to.nsec)
                                } else {
                                    ConfederationSigningManager.process(to.db, room, envelope, to.person, to.nsec)
                                }
                            }
                        }
                    }
            }
            online.forEach { d ->
                val swept = if (d === remoteDevice) {
                    ConfederationBridge.sweep(d.db, d.person, remoteActor.signer, Clock.System.now())
                } else {
                    ConfederationBridge.sweep(d.db, d.person, d.nsec, Clock.System.now())
                }
                if (swept > 0) moved = true
            }
            online.forEach { from ->
                from.db.groupInboxDao().observeUnpublished().first().forEach { owed ->
                    val wrap = Event.fromJson(owed.eventJson)
                    online.forEach { to ->
                        if (to === remoteDevice) {
                            GroupInboxManager.receive(to.db, wrap, to.person, nostrPrivateKey = null, actor = remoteActor)
                        } else {
                            GroupInboxManager.receive(to.db, wrap, to.person, to.nsec)
                        }
                    }
                    from.db.groupInboxDao().markPublished(owed.eventId, Clock.System.now())
                    moved = true
                }
            }
        }
    }

    @Test
    fun `remote-signer admin with distinct hostKeySeed completes confederation DKG, inbox bridging, and threshold signing`() = runBlocking {
        val fixture = formedRemoteFixture()
        val remoteDevice = fixture.device
        val remoteSigner = fixture.signer
        val remoteActor = fixture.actor
        val confederation = fixture.confederation
        assertFalse(remoteActor.hostKeySeed.contentEquals(remoteDevice.nsec), "hostKeySeed must be independent of personal nsec")
        assertEquals(
            1,
            network.ceremonies().values.map { it!!.confederationPublicKey }.toSet().size,
            "every device derived the same confederation public key",
        )
        assertTrue(
            remoteSigner.signedKinds.containsAll(
                listOf(
                    ConfederationRitualEvents.HOST_KEYS,
                    ConfederationRitualEvents.DEALINGS,
                    ConfederationRitualEvents.AUTHORIZATIONS,
                    ConfederationRitualEvents.ACKNOWLEDGMENTS,
                    InboxSeal.KIND,
                )
            ),
            "remote signer signed all ceremony rounds and NIP-4E bridge seals: ${remoteSigner.signedKinds}",
        )
        assertTrue(remoteSigner.nip44EncryptCount > 0, "remote signer encrypted carried inbox envelopes via nip44Encrypt")

        // 2. Now sign a confederation post endorsed by both groups, with device 11 proposing and signing via remoteActor.
        val content = "Signed by a confederation with an Amber remote-signer admin"
        val (change, vouchers) = endorsedChange(confederation.id, content)

        val signEntered = CompletableDeferred<Unit>()
        val allowSign = CompletableDeferred<Unit>()
        remoteSigner.onBeforeSign = { kind ->
            if (kind == ConfederationSigningEvents.PROPOSAL && !signEntered.isCompleted) {
                signEntered.complete(Unit)
                allowSign.await()
            }
        }

        val proposeJob = async(Dispatchers.Default) {
            ConfederationSigningManager.propose(
                database = remoteDevice.db,
                confederationId = confederation.id,
                userPublicKey = remoteDevice.person,
                kind = TextNoteEvent.KIND,
                tags = emptyArray(),
                content = content,
                actor = remoteActor,
                createdAt = change.event.createdAt,
                vouchers = vouchers,
            )
        }
        withTimeout(5_000) { signEntered.await() }
        // While remote signing is suspended awaiting Amber approval, Room's writer connection
        // must remain free for concurrent app writes (no writer-pool starvation).
        val writerAcquired = withTimeout(2_000) {
            remoteDevice.db.useWriterConnection { true }
        }
        assertTrue(writerAcquired, "Room writer connection must stay free while awaiting remote signer approval")
        allowSign.complete(Unit)
        remoteSigner.onBeforeSign = null

        val attempt = proposeJob.await()
        pumpWithRemoteDevice(remoteDevice, remoteActor, remoteSigner)

        val attempts = network.devices.values.associate {
            it.person to it.db.confederationCeremonyDao().getAttempt(attempt.id)
        }
        attempts.forEach { (person, a) ->
            assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}")
        }
        val signedEvents = attempts.values.map { Event.fromJson(it!!.signedEventJson!!) }
        assertEquals(1, signedEvents.map { it.sig }.toSet().size, "every device produced the exact same confederation signature")
        assertTrue(
            GroupKeyStateEvent.isSignedByRoom(signedEvents.first(), confederation.id),
            "confederation post verifies as a valid Schnorr signature under the confederation public key",
        )
        assertTrue(
            remoteSigner.signedKinds.containsAll(
                listOf(
                    ConfederationSigningEvents.PROPOSAL,
                    ConfederationSigningEvents.AVAILABILITY,
                    ConfederationSigningEvents.SESSION,
                    ConfederationSigningEvents.NONCES,
                    ConfederationSigningEvents.CONFIRMATIONS,
                    ConfederationSigningEvents.PARTIALS,
                )
            ),
            "remote signer signed all confederation signing rounds: ${remoteSigner.signedKinds}",
        )
    }

    @Test
    fun `denied proposal and timed out availability leave no durable half-round and both retry`() = runBlocking {
        val fixture = formedRemoteFixture()
        val (change, vouchers) = endorsedChange(fixture.confederation.id, "Retry a remote signing")

        fixture.signer.onBeforeSign = { kind ->
            if (kind == ConfederationSigningEvents.PROPOSAL) throw IllegalStateException("Remote signer denied the proposal")
        }
        assertFailsWith<IllegalStateException> { propose(fixture, change, vouchers) }
        assertTrue(fixture.device.db.confederationCeremonyDao().getAttempts(fixture.confederation.id, fixture.device.person).isEmpty())
        val proposals = fixture.device.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(network.groups[0], listOf(ConfederationSigningEvents.CARRIED))
            .flatMap { ConfederationSigningEvents.decodeCarried(it.content).orEmpty() }
            .filter { it.pubKey == fixture.device.person && it.kind == ConfederationSigningEvents.PROPOSAL }
        assertEquals(emptyList(), proposals)

        fixture.signer.onBeforeSign = { kind ->
            if (kind == ConfederationSigningEvents.AVAILABILITY) withTimeout(5) { awaitCancellation() }
        }
        assertFailsWith<TimeoutCancellationException> { propose(fixture, change, vouchers) }
        fixture.signer.onBeforeSign = null

        val attempt = fixture.device.db.confederationCeremonyDao()
            .getAttempts(fixture.confederation.id, fixture.device.person).single()
        assertTrue(attempt.isRunning)
        assertNotNull(fixture.device.db.confederationCeremonyDao().getSigningMessage(attempt.id, fixture.device.person, ConfederationSigningEvents.PROPOSAL))
        assertNull(fixture.device.db.confederationCeremonyDao().getSigningMessage(attempt.id, fixture.device.person, ConfederationSigningEvents.AVAILABILITY))

        ConfederationSigningManager.drainHeard(fixture.device.db, fixture.device.person, fixture.actor)
        assertNotNull(fixture.device.db.confederationCeremonyDao().getSigningMessage(attempt.id, fixture.device.person, ConfederationSigningEvents.AVAILABILITY))
        pumpWithRemoteDevice(fixture.device, fixture.actor, fixture.signer)
        network.devices.values.forEach { device ->
            assertEquals(
                ConfederationSigningStage.COMPLETE,
                device.db.confederationCeremonyDao().getAttempt(attempt.id)?.stage,
                "${device.person.take(6)}: ${device.db.confederationCeremonyDao().getAttempt(attempt.id)?.failureReason}",
            )
        }
    }

    @Test
    fun `concurrent ritual drains produce one remote host-key output`() = runBlocking {
        network.setUp()
        val device = network.device(11)
        val signer = CountingRemoteSigner(NostrSignerInternal(KeyPair(privKey = device.nsec)))
        val actor = ConfederationActor(device.nsec, signer)
        val signEntered = CompletableDeferred<Unit>()
        val allowSign = CompletableDeferred<Unit>()
        var hostKeySigns = 0
        signer.onBeforeSign = { kind ->
            if (kind == ConfederationRitualEvents.HOST_KEYS) {
                hostKeySigns++
                if (hostKeySigns == 1) {
                    signEntered.complete(Unit)
                    allowSign.await()
                }
            }
        }

        val joining = async(Dispatchers.Default) {
            ConfederationRitualManager.join(device.db, network.proposalId, device.person, actor)
        }
        withTimeout(5_000) { signEntered.await() }
        val drains = List(2) {
            async(Dispatchers.Default) { ConfederationRitualManager.resumeRunning(device.db, device.person, actor) }
        }
        delay(100)
        allowSign.complete(Unit)
        joining.await()
        drains.awaitAll()

        assertEquals(1, hostKeySigns)
        assertEquals(
            1,
            device.db.confederationCeremonyDao().getCeremonyHeardForProposal(network.proposalId)
                .count { it.pubKey == device.person && it.kind == ConfederationRitualEvents.HOST_KEYS },
        )
    }

    @Test
    fun `a remote bridge failure writes no partial publications and retry completes the carry once`() = runBlocking {
        network.setUp()
        val device = network.device(11)
        val signer = CountingRemoteSigner(NostrSignerInternal(KeyPair(privKey = device.nsec)))
        val actor = ConfederationActor(device.nsec, signer)
        val message = NostrSignerInternal(KeyPair(privKey = device.nsec)).sign<Event>(
            Clock.System.now().epochSeconds,
            ConfederationRitualEvents.HOST_KEYS,
            arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)),
            "{}",
        )
        ConfederationBridge.heardInRoom(
            device.db, network.groups[0], ConfederationBridge.CarryScope.Ceremony(network.proposalId), listOf(message), device.person,
        )

        var sealAttempts = 0
        signer.onBeforeSign = { kind ->
            if (kind == InboxSeal.KIND) {
                sealAttempts++
                if (sealAttempts == 2) throw IllegalStateException("Remote signer denied the second seal")
            }
        }
        assertEquals(0, ConfederationBridge.sweep(device.db, device.person, actor.signer, Clock.System.now()))
        assertEquals(emptyList(), device.db.groupInboxDao().getPublicationsForRoom(network.groups[0]))
        assertTrue(
            device.db.confederationCeremonyDao().getCarries(network.groups[0])
                .filter { it.eventId == message.id && it.direction == ConfederationCarry.OUT }
                .all { it.doneAt == null },
        )

        signer.onBeforeSign = null
        assertEquals(1, ConfederationBridge.sweep(device.db, device.person, actor.signer, Clock.System.now()))
        val publications = device.db.groupInboxDao().getPublicationsForRoom(network.groups[0])
        assertEquals(network.groups.size, publications.size)
        assertEquals(network.groups.toSet(), publications.map { it.recipientPublicKey }.toSet())
        assertTrue(
            device.db.confederationCeremonyDao().getCarries(network.groups[0])
                .filter { it.eventId == message.id && it.direction == ConfederationCarry.OUT }
                .all { it.doneAt != null },
        )
        assertEquals(0, ConfederationBridge.sweep(device.db, device.person, actor.signer, Clock.System.now()))
        assertEquals(publications.map { it.eventId }.toSet(), device.db.groupInboxDao().getPublicationsForRoom(network.groups[0]).map { it.eventId }.toSet())
    }

    @Test
    fun `bridge encrypts to a newer relay inbox key instead of a stale local announcement`() = runBlocking {
        network.setUp()
        val device = network.device(11)
        val signer = CountingRemoteSigner(NostrSignerInternal(KeyPair(privKey = device.nsec)))
        val actor = ConfederationActor(device.nsec, signer)
        val target = 1
        val newSecret = network.secret(90)
        val newKey = InboxWire.publicKeyOf(newSecret.value.toByteArray())
        val template = InboxAnnouncement.keyTemplate(newKey, 1_790_000_100)
        val announcement = NostrSignerInternal(KeyPair(privKey = network.groupKeys[target].value.toByteArray())).sign<Event>(
            template.createdAt, template.kind, template.tags, template.content,
        )
        device.db.nostrEventDao().upsert(
            NostrEvent(
                id = announcement.id,
                pubKey = announcement.pubKey,
                kind = announcement.kind,
                tags = announcement.tags,
                content = announcement.content,
                sig = announcement.sig,
                createdAt = Instant.fromEpochSeconds(announcement.createdAt),
            )
        )
        val message = NostrSignerInternal(KeyPair(privKey = device.nsec)).sign<Event>(
            Clock.System.now().epochSeconds,
            ConfederationRitualEvents.HOST_KEYS,
            arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)),
            "{}",
        )
        ConfederationBridge.heardInRoom(
            device.db, network.groups[0], ConfederationBridge.CarryScope.Ceremony(network.proposalId), listOf(message), device.person,
        )
        assertEquals(1, ConfederationBridge.sweep(device.db, device.person, actor.signer, Clock.System.now()))

        val publication = device.db.groupInboxDao().getPublicationsForRoom(network.groups[0])
            .single { it.recipientPublicKey == network.groups[target] }
        val wrap = Event.fromJson(publication.eventJson)
        assertNotNull(InboxWrap.open(wrap, listOf(newSecret.value.toByteArray())))
        assertNull(InboxWrap.open(wrap, listOf(network.inboxSecrets[target].value.toByteArray())))
    }

    @Test
    fun `admin whose hostKeySeed rotated answers unavailable so remaining 2-of-3 quorum still signs cleanly`() = runBlocking {
        network.setUp()
        val remoteDevice = network.device(11)
        val originalHostKeySeed = ByteArray(32) { (0x90 + it).toByte() }
        val rotatedHostKeySeed = ByteArray(32) { (0x40 + it).toByte() }
        val remoteSigner = CountingRemoteSigner(NostrSignerInternal(KeyPair(privKey = remoteDevice.nsec)))
        val originalActor = ConfederationActor(hostKeySeed = originalHostKeySeed, signer = remoteSigner)

        // 1. Complete the 2-group (2-of-3 each) ceremony with originalHostKeySeed.
        network.devices.values.forEach { device ->
            if (device === remoteDevice) {
                ConfederationRitualManager.join(device.db, network.proposalId, device.person, originalActor)
            } else {
                ConfederationRitualManager.join(device.db, network.proposalId, device.person, device.nsec)
            }
        }
        pumpWithRemoteDevice(remoteDevice, originalActor, remoteSigner)
        val confederation = assertNotNull(
            remoteDevice.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId)
        )

        // 2. Simulate device 11 re-pairing with a new hostKeySeed (so its stored confederation
        //    recovery package no longer opens), while devices 12 & 13 and 21..23 remain healthy.
        val rotatedActor = ConfederationActor(hostKeySeed = rotatedHostKeySeed, signer = remoteSigner)
        val now = Clock.System.now().epochSeconds
        val content = "Confederation still signs when one admin rotates host key"
        val changeRumor = ConfederationChangeStatements.change(
            network.groups[0],
            network.groups.drop(1),
            confederation.id,
            threshold = 2,
            base = null,
            eventTags = emptyArray(),
            eventContent = content,
            createdAt = now - 5,
            expiresAt = now + 1000,
            kind = TextNoteEvent.KIND,
        )
        val change = assertNotNull(ConfederationChangeStatements.parseChange(changeRumor))
        val endorsement = ConfederationChangeStatements.endorsement(network.groups[1], change, now - 4)
        network.devices.values.forEach { d ->
            ConfederationProfileManager.recordStatement(d.db, changeRumor, ConfederationStatementFixture.seal(network.groupKeys[0], changeRumor), null)
            ConfederationProfileManager.recordStatement(d.db, endorsement, ConfederationStatementFixture.seal(network.groupKeys[1], endorsement), null)
        }
        val vouchers = network.groups.indices.map { idx ->
            val template = ConfederationChangeStatements.voucherTemplate(change, now - 3)
            val key = network.groupKeys[idx]
            val id = EventHasher.hashId(network.groups[idx], template.createdAt, template.kind, template.tags, template.content)
            Event(
                id,
                network.groups[idx],
                template.createdAt,
                template.kind,
                template.tags,
                template.content,
                Nip01Crypto.sign(id.hexToByteArray(), key.value.toByteArray()).toHex(),
            )
        }
        network.devices.values.forEach { d -> vouchers.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } }

        // Even when device 11 proposes with its rotated seed, it must answer NO for its own
        // unopenable seat so the remaining 2-of-3 admins (12 & 13) are selected and complete signing.
        val attempt = ConfederationSigningManager.propose(
            database = remoteDevice.db,
            confederationId = confederation.id,
            userPublicKey = remoteDevice.person,
            kind = TextNoteEvent.KIND,
            tags = emptyArray(),
            content = content,
            actor = rotatedActor,
            createdAt = change.event.createdAt,
            vouchers = vouchers,
        )
        pumpWithRemoteDevice(remoteDevice, rotatedActor, remoteSigner)

        val availability = assertNotNull(
            remoteDevice.db.confederationCeremonyDao()
                .getSigningMessage(attempt.id, remoteDevice.person, ConfederationSigningEvents.AVAILABILITY)
        )
        assertEquals(
            mapOf(network.groups[0] to ConfederationSigningEvents.NO),
            ConfederationRitualEvents.decodeByGroup(availability.payload),
            "admin whose share does not open must answer NO at availability time",
        )
        val attempts = network.devices.values.associate {
            it.person to it.db.confederationCeremonyDao().getAttempt(attempt.id)
        }
        attempts.forEach { (person, a) ->
            assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}")
        }
        val signedEvents = attempts.values.map { Event.fromJson(it!!.signedEventJson!!) }
        assertEquals(1, signedEvents.map { it.sig }.toSet().size)
        assertTrue(GroupKeyStateEvent.isSignedByRoom(signedEvents.first(), confederation.id))
    }

    @Test
    fun `remote-to-local converted admin preserves hostKeySeed across group inbox receive and followThroughCeremonies`() = runBlocking {
        val fixture = formedRemoteFixture()
        val convertedDevice = fixture.device
        val preservedHostSeed = fixture.actor.hostKeySeed
        val confederation = fixture.confederation
        assertFalse(preservedHostSeed.contentEquals(convertedDevice.nsec))

        // Build the converted local Identity: personal nsec is now held locally (toKeyPair().privKey != null),
        // while hostKeySeedOverride preserves the device-local seed used while remote.
        val prefsDir = Files.createTempDirectory("giza-converted-local-prefs").toFile()
        try {
            val privKey = PrivateKey(convertedDevice.nsec)
            val convertedIdentity = Identity.signing(
                id = privKey.publicKey().xOnly().toWalletId(),
                kind = IdentityKind.NostrSecret,
                nostrPrivateKey = privKey,
                userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("user.preferences_pb").path.toPath() }),
                internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("internal.preferences_pb").path.toPath() }),
                hostKeySeed = preservedHostSeed,
            )
            val convertedKeyPair = convertedIdentity.toKeyPair()
            assertNotNull(convertedKeyPair.privKey)
            assertTrue(convertedIdentity.hostKeySeed!!.contentEquals(preservedHostSeed))

            val activeIdentity = MutableStateFlow<Identity?>(convertedIdentity)
            val inboxRepo = DatabaseGroupInboxRepository(convertedDevice.db, this, activeIdentity)
            val chatRepo = DatabaseChatRepository(convertedDevice.db, this, activeIdentity)
            val convertedActor = ConfederationActor(preservedHostSeed, NostrSignerInternal(convertedKeyPair))

            // 1. Group inbox receive path: device 21 (group 1) proposes a confederation signing attempt
            //    and bridges it to group 0's NIP-4E inbox. Delivering the wrap through
            //    DatabaseGroupInboxRepository.receive with non-null nostrPrivateKey must still prefer
            //    Identity.hostKeySeed so device 11 opens its share and answers YES.
            val (change1, vouchers1) = endorsedChange(confederation.id, "Converted local admin inbox path")
            val proposer = network.device(21)
            val attempt1 = ConfederationSigningManager.propose(
                database = proposer.db,
                confederationId = confederation.id,
                userPublicKey = proposer.person,
                kind = TextNoteEvent.KIND,
                tags = emptyArray(),
                content = change1.event.content,
                nostrPrivateKey = proposer.nsec,
                createdAt = change1.event.createdAt,
                vouchers = vouchers1,
            )
            // Deliver proposer's queued group-1 room envelopes (proposal + availability) to a
            // group-1 admin so ConfederationBridge records the outbound carry owed to group 0's inbox.
            val group1Peer = network.device(22)
            val group1Room = assertNotNull(group1Peer.db.chatRoomDao().findChatRoomById(network.groups[1]))
            proposer.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(network.groups[1], listOf(ConfederationSigningEvents.CARRIED))
                .filter { it.publicKey == proposer.person }
                .sortedWith(compareBy({ it.createdAt }, { it.id }))
                .forEach { row ->
                    val env = Event(row.id, row.publicKey, row.createdAt.epochSeconds, row.kind, row.tags, row.content, "")
                    ConfederationSigningManager.process(group1Peer.db, group1Room, env, group1Peer.person, group1Peer.nsec)
                }
            assertEquals(1, ConfederationBridge.sweep(group1Peer.db, group1Peer.person, group1Peer.nsec, Clock.System.now()))
            val publishedWrap = group1Peer.db.groupInboxDao().observeUnpublished().first()
                .single { it.recipientPublicKey == network.groups[0] }
            inboxRepo.receive(Event.fromJson(publishedWrap.eventJson), convertedDevice.person, convertedKeyPair.privKey)

            val availability1 = assertNotNull(
                convertedDevice.db.confederationCeremonyDao()
                    .getSigningMessage(attempt1.id, convertedDevice.person, ConfederationSigningEvents.AVAILABILITY),
                "converted admin must answer availability on inbound group inbox wrap",
            )
            assertEquals(
                mapOf(network.groups[0] to ConfederationSigningEvents.YES),
                ConfederationRitualEvents.decodeByGroup(availability1.payload),
                "DatabaseGroupInboxRepository.receive must use preserved hostKeySeed rather than personal nsec",
            )

            // Finish signing round with device 11 running as converted local actor; all 6 devices must complete.
            group1Peer.db.groupInboxDao().markPublished(publishedWrap.eventId, Clock.System.now())
            network.devices.values.filter { it !== convertedDevice }.forEach { other ->
                GroupInboxManager.receive(other.db, Event.fromJson(publishedWrap.eventJson), other.person, other.nsec)
            }
            pumpWithRemoteDevice(convertedDevice, convertedActor, fixture.signer)
            val completed1 = assertNotNull(convertedDevice.db.confederationCeremonyDao().getAttempt(attempt1.id))
            assertEquals(ConfederationSigningStage.COMPLETE, completed1.stage, completed1.failureReason)
            assertTrue(GroupKeyStateEvent.isSignedByRoom(Event.fromJson(completed1.signedEventJson!!), confederation.id))

            // 2. followThroughCeremonies path: record a second proposal as heard on convertedDevice.db,
            //    then run DatabaseChatRepository.followThroughCeremonies(convertedKeyPair). It must
            //    drain using preservedHostSeed and answer YES rather than NO.
            val (change2, vouchers2) = endorsedChange(confederation.id, "Converted local admin followThrough path")
            val attempt2 = ConfederationSigningManager.propose(
                database = proposer.db,
                confederationId = confederation.id,
                userPublicKey = proposer.person,
                kind = TextNoteEvent.KIND,
                tags = emptyArray(),
                content = change2.event.content,
                nostrPrivateKey = proposer.nsec,
                createdAt = change2.event.createdAt,
                vouchers = vouchers2,
            )
            val group0Room = assertNotNull(convertedDevice.db.chatRoomDao().findChatRoomById(network.groups[0]))
            proposer.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(network.groups[1], listOf(ConfederationSigningEvents.CARRIED))
                .filter { it.publicKey == proposer.person }
                .sortedWith(compareBy({ it.createdAt }, { it.id }))
                .forEach { carriedRow ->
                    val carriedEnvelope = Event(
                        carriedRow.id, carriedRow.publicKey, carriedRow.createdAt.epochSeconds,
                        carriedRow.kind, carriedRow.tags, carriedRow.content, "",
                    )
                    ConfederationSigningManager.recordFromRoomOnly(
                        database = convertedDevice.db,
                        localChatRoom = group0Room,
                        innerEvent = carriedEnvelope,
                        userPublicKey = convertedDevice.person,
                    )
                }

            val followJob = launch { chatRepo.followThroughCeremonies(convertedKeyPair) }
            try {
                withTimeout(5_000) {
                    while (
                        convertedDevice.db.confederationCeremonyDao()
                            .getSigningMessage(attempt2.id, convertedDevice.person, ConfederationSigningEvents.AVAILABILITY) == null
                    ) {
                        delay(20)
                    }
                }
            } finally {
                followJob.cancel()
            }
            val availability2 = assertNotNull(
                convertedDevice.db.confederationCeremonyDao()
                    .getSigningMessage(attempt2.id, convertedDevice.person, ConfederationSigningEvents.AVAILABILITY)
            )
            assertEquals(
                mapOf(network.groups[0] to ConfederationSigningEvents.YES),
                ConfederationRitualEvents.decodeByGroup(availability2.payload),
                "DatabaseChatRepository.followThroughCeremonies must use preserved hostKeySeed rather than personal nsec",
            )
        } finally {
            prefsDir.deleteRecursively()
        }
    }

    @Test
    fun `R8 - withdrawal landing concurrently before remote-signer completion atomically aborts completion`() = runBlocking {
        val fixture = formedRemoteFixture()
        val remoteDevice = fixture.device
        val remoteActor = fixture.actor
        val remoteSigner = fixture.signer
        val confederation = fixture.confederation

        val (change, vouchers) = endorsedChange(confederation.id, "Withdrawn right before remote completion")
        val attempt = propose(fixture, change, vouchers)

        // Inject a proposing-group withdrawal on the remote device right after partials aggregate
        // and verify, immediately before complete() enters its atomic writer transaction.
        var withdrawalInjected = false
        ConfederationSigningManager.beforeCompleteCommitForTest = { targetAttempt ->
            if (!withdrawalInjected && targetAttempt.userPublicKey == remoteDevice.person && targetAttempt.id == attempt.id) {
                withdrawalInjected = true
                val withdrawal = ConfederationChangeStatements.objection(
                    group = network.groups[0],
                    change = change,
                    reason = "Withdrawn mid-flight",
                    createdAt = Clock.System.now().epochSeconds,
                )
                ConfederationProfileManager.recordStatement(
                    remoteDevice.db,
                    withdrawal,
                    ConfederationStatementFixture.seal(network.groupKeys[0], withdrawal),
                    null,
                )
            }
        }

        pumpWithRemoteDevice(remoteDevice, remoteActor, remoteSigner)

        assertTrue(withdrawalInjected, "Expected race hook to fire on remote device before completion commit")
        val remoteAttempt = assertNotNull(remoteDevice.db.confederationCeremonyDao().getAttempt(attempt.id))
        assertEquals(
            ConfederationSigningStage.FAILED,
            remoteAttempt.stage,
            "Remote signer must abort completion when withdrawal committed before atomic completion transaction",
        )
        assertNull(remoteAttempt.signedEventJson, "Withdrawn attempt must not store signedEventJson")
        assertNull(
            remoteDevice.db.confederationDao().getEvent(change.eventId),
            "Withdrawn attempt must not persist a signed confederation event",
        )
    }
}
