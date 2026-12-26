package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationCarry
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWrap

class ConfederationBridgeHardeningJvmTest {
    private val network = ConfederationPeople(
        adminsByGroup = listOf(listOf(11, 12), listOf(21, 22)),
        tag = 0x91,
    )
    private val target = 1
    private val directory: File = Files.createTempDirectory("giza-confederation-bridge").toFile()
    private val file = File(directory, "bridge.db")

    @BeforeTest
    fun setUp() = runBlocking { network.setUp() }

    @AfterTest
    fun tearDown() {
        network.close()
        RoomAdmins.override = null
        RoomMembers.override = null
        directory.deleteRecursively()
    }

    private fun open() = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))

    private fun relayList(relay: String, createdAt: Long): NostrEvent {
        val template = InboxAnnouncement.relaysTemplate(listOf(NormalizedRelayUrl(relay)), createdAt)
        val event = NostrSignerSync(KeyPair(network.groupKeys[target].value.toByteArray())).sign<Event>(
            template.createdAt, template.kind, template.tags, template.content,
        )
        return NostrEvent(
            id = event.id,
            pubKey = event.pubKey,
            kind = event.kind,
            tags = event.tags,
            content = event.content,
            sig = event.sig,
            createdAt = Instant.fromEpochSeconds(event.createdAt),
        )
    }

    private suspend fun store(event: NostrEvent) {
        network.device(11).db.nostrEventDao().upsert(event)
    }

    private suspend fun deliveryRelays(): List<String> {
        val device = network.device(11)
        val message = NostrSignerSync(KeyPair(device.nsec)).sign<Event>(
            Clock.System.now().epochSeconds,
            ConfederationRitualEvents.HOST_KEYS,
            arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)),
            "{}",
        )
        ConfederationBridge.heardInRoom(
            device.db,
            network.groups[0],
            ConfederationBridge.CarryScope.Ceremony(network.proposalId),
            listOf(message),
            device.person,
        )
        assertEquals(1, ConfederationBridge.sweep(device.db, device.person, device.nsec, Clock.System.now() + 10.minutes))
        return device.db.groupInboxDao().getPublicationsForRoom(network.groups[0])
            .single { it.recipientPublicKey == network.groups[target] }
            .relays
            .split(",")
    }

    @Test
    fun `an invalid stored 10050 cannot choose confederation delivery relays`() = runBlocking {
        store(relayList("wss://forged.example", Clock.System.now().epochSeconds).copy(sig = "0".repeat(128)))

        assertEquals(Relays.DefaultDMRelayList.map { it.url }, deliveryRelays())
    }

    @Test
    fun `a future-dated stored 10050 cannot choose confederation delivery relays`() = runBlocking {
        val future = Clock.System.now().epochSeconds + InboxAnnouncement.MAX_FUTURE_SKEW_SECONDS + 60
        store(relayList("wss://future.example", future))

        assertEquals(Relays.DefaultDMRelayList.map { it.url }, deliveryRelays())
    }

    @Test
    fun `a valid older 10050 still chooses relays beside rejected newer rows`() = runBlocking {
        val now = Clock.System.now().epochSeconds
        store(relayList("wss://older.example", now - 3600))
        store(relayList("wss://forged.example", now - 60).copy(sig = "0".repeat(128)))
        store(relayList("wss://future.example", now + InboxAnnouncement.MAX_FUTURE_SKEW_SECONDS + 60))

        assertEquals(listOf("wss://older.example/"), deliveryRelays())
    }

    @Test
    fun `an early carry and its committed publications survive cold reopen without duplication`() = runBlocking {
        val groupKeys = (1..3).map(ConfederationStatementFixture::key)
        val groups = groupKeys.map(ConfederationStatementFixture::npub)
        val admins = (21..23).map(ConfederationStatementFixture::npub)
        val userKey = ConfederationStatementFixture.key(21)
        val user = ConfederationStatementFixture.npub(userKey)
        val now = Clock.System.now().epochSeconds
        val proposal = ConfederationStatementFixture.proposal(
            groupKeys[0], groups, admins, createdAt = now - 10, expiresAt = now + 1_000,
        )
        val acceptances = groupKeys.drop(1).map { ConfederationStatementFixture.acceptance(it, proposal, admins) }
        val signed = NostrSignerSync(KeyPair(userKey.value.toByteArray())).sign<Event>(
            now, ConfederationRitualEvents.HOST_KEYS,
            arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, proposal.id)), "{}",
        )
        RoomAdmins.override = { id -> if (id == groups[0]) RoomAdmins(admins.toSet(), governed = false) else null }

        open().let { db ->
            try {
                val profileEvent = "f".repeat(64)
                db.nostrEventDao().upsert(NostrEvent(id = profileEvent, pubKey = user, kind = 0, tags = emptyArray(), content = "{}", sig = ""))
                db.profileDao().upsert(Profile(publicKey = user, nostrEventId = profileEvent))
                db.chatRoomDao().upsert(ChatRoom(id = groups[0], userPublicKey = user, subject = "Agora", description = null, mlsGroupState = "00"))
                val ownInboxSecret = ConfederationStatementFixture.key(90)
                db.inboxKeyDao().upsertKey(
                    InboxKey(
                        chatRoomId = groups[0], userPublicKey = user, generation = 1,
                        publicKey = ConfederationStatementFixture.npub(ownInboxSecret),
                        secretKey = ownInboxSecret.value.toByteArray().toHex(), recoveryData = null,
                        ceremonyId = "restart", state = InboxKeyState.ANNOUNCED,
                    )
                )
                groupKeys.forEachIndexed { index, groupKey ->
                    val inboxSecret = ConfederationStatementFixture.key(100 + index)
                    val template = InboxAnnouncement.keyTemplate(ConfederationStatementFixture.npub(inboxSecret), now)
                    val announcement = NostrSignerSync(KeyPair(groupKey.value.toByteArray())).sign<Event>(
                        template.createdAt, template.kind, template.tags, template.content,
                    )
                    db.nostrEventDao().upsert(NostrEvent.fromEvent(announcement)!!)
                }
                ConfederationStatementFixture.file(db, groupKeys[0], proposal)
                ConfederationBridge.heardInRoom(
                    db, groups[0], ConfederationBridge.CarryScope.Ceremony(proposal.id), listOf(signed), user,
                )
                val pending = assertNotNull(db.confederationCeremonyDao().getCarry(signed.id, groups[0], ConfederationCarry.OUT))
                assertNull(pending.doneAt)
                assertEquals(proposal.id, pending.confederationId)
                assertEquals(ConfederationCarry.CEREMONY, pending.scope)
            } finally {
                db.close()
            }
        }

        open().let { db ->
            try {
                val pending = assertNotNull(db.confederationCeremonyDao().getCarry(signed.id, groups[0], ConfederationCarry.OUT))
                assertNull(pending.doneAt)
                assertEquals(signed.toJson(), pending.eventJson)
                acceptances.forEachIndexed { index, acceptance ->
                    ConfederationStatementFixture.file(db, groupKeys[index + 1], acceptance)
                }
                assertEquals(1, ConfederationBridge.sweep(db, user, userKey.value.toByteArray(), Clock.System.now() + 10.minutes))
                val publications = db.groupInboxDao().getPublicationsForRoom(groups[0])
                assertEquals(groups.size, publications.size)
                assertEquals(groups.toSet(), publications.map { it.recipientPublicKey }.toSet())
                assertNotNull(db.confederationCeremonyDao().getCarry(signed.id, groups[0], ConfederationCarry.OUT)?.doneAt)
            } finally {
                db.close()
            }
        }

        open().let { db ->
            try {
                val before = db.groupInboxDao().getPublicationsForRoom(groups[0]).map { it.eventId }.toSet()
                assertEquals(groups.size, before.size)
                assertEquals(0, ConfederationBridge.sweep(db, user, userKey.value.toByteArray(), Clock.System.now() + 20.minutes))
                assertEquals(before, db.groupInboxDao().getPublicationsForRoom(groups[0]).map { it.eventId }.toSet())
            } finally {
                db.close()
            }
        }
    }

    private suspend fun assertExpiredCarriedDropped(kind: Int) {
        val now = Clock.System.now().epochSeconds
        val sender = network.secret(11)
        val signer = NostrSignerSync(KeyPair(sender.value.toByteArray()))
        val scopeTag = if (kind == ConfederationRitualEvents.CARRIED) {
            arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, network.proposalId)
        } else {
            ConfederationSigningEvents.confederationTag(network.proposalId)
        }
        val innerKind = if (kind == ConfederationRitualEvents.CARRIED) {
            ConfederationRitualEvents.FAILURE
        } else {
            ConfederationSigningEvents.FAILURE
        }
        val signed = signer.sign<Event>(now - 120, innerKind, arrayOf(scopeTag), "expired round")
        val rumor = RumorAssembler.assembleRumor<Event>(
            network.npub(sender),
            EventTemplate(
                now - 120,
                kind,
                arrayOf(scopeTag, arrayOf("expiration", (now - 60).toString())),
                ConfederationSigningEvents.encodeCarried(listOf(signed)),
            ),
        )
        val sealTemplate = InboxSeal.template(rumor, sender.value.toByteArray(), network.inboxKey(target), now - 120)
        val seal = signer.sign<Event>(sealTemplate.createdAt, sealTemplate.kind, sealTemplate.tags, sealTemplate.content)
        val wrap = InboxWrap.wrap(seal, network.groups[target], network.inboxKey(target))
        val device = network.device(21)

        assertNull(GroupInboxManager.receive(device.db, wrap, device.person))
        val stored = assertNotNull(device.db.groupInboxDao().getWrap(wrap.id))
        assertEquals(1, stored.openedGeneration)
        assertEquals("", stored.wrapJson)
        assertNull(
            device.db.confederationCeremonyDao().getCarry(signed.id, network.groups[target], ConfederationCarry.OUT),
            "an expired $kind envelope must not reach its protocol manager",
        )
    }

    @Test
    fun `an expired 30398 inbox envelope is blanked before signing dispatch`() = runBlocking {
        assertExpiredCarriedDropped(ConfederationSigningEvents.CARRIED)
    }

    @Test
    fun `an expired 30379 inbox envelope is blanked before ceremony dispatch`() = runBlocking {
        assertExpiredCarriedDropped(ConfederationRitualEvents.CARRIED)
    }

    @Test
    fun `envelopes fits an exact max-byte sole event without phantom comma inflation`() {
        val signer = KeyPair()
        val pubKey = signer.pubKey.toHexKey()
        val createdAt = 1_790_000_000L
        fun eventWithContentLen(len: Int): Event {
            val content = "x".repeat(len)
            val tags = emptyArray<Array<String>>()
            val id = EventHasher.hashId(pubKey, createdAt, ConfederationRitualEvents.HOST_KEYS, tags, content)
            return Event(id, pubKey, createdAt, ConfederationRitualEvents.HOST_KEYS, tags, content, "0".repeat(128))
        }
        val baseSize = eventWithContentLen(0).toJson().encodeToByteArray().size
        val exactLen = ConfederationKinds.MAX_CARRIED_BYTES - 2 - baseSize
        val exact = eventWithContentLen(exactLen)
        val encoded = ConfederationSigningEvents.encodeCarried(listOf(exact))
        assertEquals(ConfederationKinds.MAX_CARRIED_BYTES, encoded.encodeToByteArray().size)

        val batched = ConfederationBridge.envelopes(listOf(exact))
        assertEquals(listOf(listOf(exact)), batched)
        assertEquals(
            listOf(exact.toJson()),
            ConfederationSigningEvents.decodeCarried(ConfederationSigningEvents.encodeCarried(batched.single()))?.map { it.toJson() },
        )

        val oneOver = eventWithContentLen(exactLen + 1)
        assertEquals(emptyList(), ConfederationBridge.envelopes(listOf(oneOver)))
    }
}
