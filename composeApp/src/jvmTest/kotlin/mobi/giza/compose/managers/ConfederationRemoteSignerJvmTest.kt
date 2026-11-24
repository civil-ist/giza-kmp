package mobi.giza.compose.managers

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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ConfederationCeremonyStage
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxSeal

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
        network.setUp()
        val remoteDevice = network.device(11)
        val distinctHostKeySeed = ByteArray(32) { (0x90 + it).toByte() }
        assertFalse(distinctHostKeySeed.contentEquals(remoteDevice.nsec), "hostKeySeed must be independent of personal nsec")

        val remoteSigner = CountingRemoteSigner(NostrSignerInternal(KeyPair(privKey = remoteDevice.nsec)))
        val remoteActor = ConfederationActor(hostKeySeed = distinctHostKeySeed, signer = remoteSigner)

        // 1. All 6 admins join the confederation key ceremony — device 11 via remoteActor.
        network.devices.values.forEach { device ->
            if (device === remoteDevice) {
                ConfederationRitualManager.join(device.db, network.proposalId, device.person, remoteActor)
            } else {
                ConfederationRitualManager.join(device.db, network.proposalId, device.person, device.nsec)
            }
        }
        pumpWithRemoteDevice(remoteDevice, remoteActor, remoteSigner)

        val ceremonies = network.ceremonies()
        ceremonies.forEach { (person, c) ->
            assertEquals(ConfederationCeremonyStage.COMPLETE, c?.stage, "${person.take(6)}: ${c?.failureReason}")
        }
        val confederation = assertNotNull(
            remoteDevice.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId)
        )
        assertEquals(
            1,
            ceremonies.values.map { it!!.confederationPublicKey }.toSet().size,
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
        val now = Clock.System.now().epochSeconds
        val content = "Signed by a confederation with an Amber remote-signer admin"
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
}
