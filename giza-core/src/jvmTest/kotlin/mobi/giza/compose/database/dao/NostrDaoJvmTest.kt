package mobi.giza.compose.database.dao

import androidx.room3.Room
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.io.encoding.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.UnsignedNostrEvent
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.nostr.Relays
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * [NostrDao] is the funnel every event passes through, inbound and outbound, so its two
 * decisions are load-bearing for everything downstream: which of two copies of an event wins,
 * and what survives when the enrichment that follows a write fails.
 *
 * Both were reasoned about in comments rather than asserted. The publish path carries a
 * description of a bug that shipped -- indexing sharing the commit's transaction, so any throw
 * in it rolled back `signedAt` as well, leaving the notary to re-select the same unsigned row
 * forever and never sign anything queued behind it, including the MLS key package that goes
 * last.
 */
class NostrDaoJvmTest {

    private val db: GizaDatabase = getRoomDatabase(
        Room.inMemoryDatabaseBuilder<GizaDatabase>()
    )

    @AfterTest
    fun closeDb() = db.close()

    private val keyPair = KeyPair()
    private val author = keyPair.pubKey.toHexKey()
    private val relay = "wss://relay.example"

    /** A kind nothing dispatches on, so these tests see the funnel and not a kind handler. */
    private val inertKind = 31_337

    private fun event(
        id: String,
        createdAt: Instant,
        content: String = "original",
        kind: Int = inertKind,
        pubKey: String = author,
        unsignedNostrEventId: Long? = null,
    ) = NostrEvent(
        id = id.padEnd(64, '0'),
        pubKey = pubKey,
        kind = kind,
        tags = emptyArray(),
        content = content,
        sig = "0".repeat(128),
        createdAt = createdAt,
        unsignedNostrEventId = unsignedNostrEventId,
    )

    private suspend fun store(nostrEvent: NostrEvent) = db.nostrDao().storeNostrEvent(
        nostrEvent = nostrEvent,
        relayURL = relay,
        synchronizationRelayURLs = listOf(relay),
        level = 0,
        activeKeyPair = keyPair,
    )

    @Test
    fun `a first sighting of an event is stored`() = runBlocking {
        val incoming = event("1", Instant.fromEpochSeconds(1_000))

        store(incoming)

        assertEquals("original", db.nostrEventDao().getNostrEventById(incoming.id)?.content)
    }

    /**
     * Same id, later timestamp: the newer copy wins. Relays redeliver and negentropy re-syncs,
     * so an event arrives repeatedly and the funnel has to be idempotent in the right
     * direction.
     */
    @Test
    fun `a strictly newer copy of an event replaces the stored one`() = runBlocking {
        val first = event("1", Instant.fromEpochSeconds(1_000), content = "original")
        store(first)

        store(first.copy(createdAt = Instant.fromEpochSeconds(2_000), content = "newer"))

        assertEquals("newer", db.nostrEventDao().getNostrEventById(first.id)?.content)
    }

    @Test
    fun `an older copy of an event is ignored`() = runBlocking {
        val first = event("1", Instant.fromEpochSeconds(2_000), content = "original")
        store(first)

        store(first.copy(createdAt = Instant.fromEpochSeconds(1_000), content = "older"))

        assertEquals("original", db.nostrEventDao().getNostrEventById(first.id)?.content)
    }

    /**
     * The boundary. The comparison is a strict `>`, so a redelivery of the *same* event -- same
     * id, same timestamp, which is what a second relay hands over -- is a no-op rather than a
     * rewrite.
     */
    @Test
    fun `a redelivery at the same timestamp is a no-op`() = runBlocking {
        val first = event("1", Instant.fromEpochSeconds(1_000), content = "original")
        store(first)

        store(first.copy(content = "from another relay"))

        assertEquals("original", db.nostrEventDao().getNostrEventById(first.id)?.content)
    }

    /**
     * An event from an author with no profile leaves a placeholder behind rather than nothing.
     * The placeholder is stamped GENESIS_AT, which is the marker the sync path looks for --
     * without the row there is no record that this pubkey was ever seen and needs fetching.
     */
    @Test
    fun `an unknown author gets a placeholder profile to be synced later`() = runBlocking {
        val stranger = "f".repeat(64)

        store(event("1", Instant.fromEpochSeconds(1_000), pubKey = stranger))

        val profile = db.profileDao().getProfileByPublicKey(stranger)
        assertNotNull(profile, "no placeholder profile was created for an unseen author")
        assertEquals("LOADING...", profile.displayName)
    }

    /**
     * The documented split. `commitPublishedNostrEvent` is the durable half and indexing is
     * best-effort enrichment in its own transaction, so a throw in indexing must leave the
     * commit standing.
     *
     * Indexing is made to fail here the way the code itself would fail it: publishing with no
     * target relays reaches `relayURLs.first()` inside the try, which throws. The assertion is
     * that everything the durable half wrote is still there afterwards -- above all `signedAt`,
     * because the notary drains one unsigned row at a time and a row whose `signedAt` was
     * rolled back is re-selected forever, blocking every event queued behind it.
     */
    @Test
    fun `a failure while indexing does not roll back the published event`() = runBlocking<Unit> {
        val unsignedId = db.unsignedNostrEventDao().upsert(
            UnsignedNostrEvent(
                pubKey = author,
                kind = inertKind,
                tags = emptyArray(),
                content = "to be published",
            )
        )
        val unsigned = db.unsignedNostrEventDao().getAUnsignedNostrEvents().single { it.id == unsignedId }
        val signed = event("1", Instant.fromEpochSeconds(1_000), unsignedNostrEventId = unsignedId)

        db.nostrDao().publishNostrEvent(
            unsignedNostrEvent = unsigned,
            nostrEvent = signed,
            relayURLs = emptyList(),
            activeKeyPair = keyPair,
        )

        assertNotNull(
            db.unsignedNostrEventDao().getAUnsignedNostrEvents().single { it.id == unsignedId }.signedAt,
            "signedAt was rolled back, so the notary would re-select this row forever",
        )
        assertNotNull(
            db.nostrEventDao().getNostrEventById(signed.id),
            "the signed event was rolled back with the indexing failure",
        )
    }

    /** The happy path of the same split, so the test above is not passing for the wrong reason. */
    @Test
    fun `a published event is stored and queued for every target relay`() = runBlocking {
        val unsignedId = db.unsignedNostrEventDao().upsert(
            UnsignedNostrEvent(
                pubKey = author,
                kind = inertKind,
                tags = emptyArray(),
                content = "to be published",
            )
        )
        val unsigned = db.unsignedNostrEventDao().getAUnsignedNostrEvents().single { it.id == unsignedId }
        val signed = event("1", Instant.fromEpochSeconds(1_000), unsignedNostrEventId = unsignedId)
        val relays = listOf("wss://one.example", "wss://two.example")

        db.nostrDao().publishNostrEvent(
            unsignedNostrEvent = unsigned,
            nostrEvent = signed,
            relayURLs = relays,
            activeKeyPair = keyPair,
        )

        assertNotNull(db.nostrEventDao().getNostrEventById(signed.id))
        val queued = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
            .filter { it.nostrEventId == signed.id }
        assertEquals(
            relays.toSet(),
            queued.map { it.relayURL }.toSet(),
            "a broadcast request is queued per target relay",
        )
    }

    /**
     * Rescheduling re-queues the broadcast and, where the event is a group message that already
     * has a chat line, re-links the two. Without the relation the line has no delivery state to
     * read and stays looking unsent no matter how the retry goes.
     */
    @Test
    fun `rescheduling relinks a broadcast to the chat line it belongs to`() = runBlocking {
        val groupEventId = "e".repeat(64)
        seedRoomWithChatLine(marmotGroupEventId = groupEventId)

        db.nostrDao().rescheduleBroadcastNostrEventRequests(
            listOf(BroadcastNostrEventRequest(nostrEventId = groupEventId, relayURL = relay))
        )

        val request = assertNotNull(
            db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(groupEventId),
            "the broadcast request was not queued",
        )
        val chatMessage = assertNotNull(
            db.chatMessageDao().getChatMessagesByMarmotGroupEventId(groupEventId)
        )
        val relation = assertNotNull(
            db.chatMessageBroadcastNostrEventRequestRelationDao()
                .getChatMessageBroadcastNostrEventRequestRelationByBroadcastRequest(request.id),
            "the re-queued broadcast was not linked back to its chat line",
        )
        assertEquals(chatMessage.id, relation.chatMessageId)
    }

    /**
     * The relation is conditional; the queueing is not. An event with no chat line -- anything
     * that is not a group message -- must still be re-queued for broadcast.
     *
     * The event itself has to exist: `BroadcastNostrEventRequest.nostrEventId` is a foreign key
     * onto NostrEvent, so "no chat line" is the only thing missing here. Writing this test
     * against an id that was never stored fails with SQLite 787 instead, which is worth knowing
     * -- a caller cannot schedule a broadcast for an event it has not saved.
     */
    @Test
    fun `rescheduling an event with no chat line still queues the broadcast`() = runBlocking {
        val plainEventId = "9".repeat(64)
        db.nostrEventDao().upsert(event(plainEventId, Instant.fromEpochSeconds(1_000)))

        db.nostrDao().rescheduleBroadcastNostrEventRequests(
            listOf(BroadcastNostrEventRequest(nostrEventId = plainEventId, relayURL = relay))
        )

        val request = assertNotNull(
            db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(plainEventId),
            "the broadcast was not queued just because there was no chat line to link",
        )
        assertNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(plainEventId))
        assertNull(
            db.chatMessageBroadcastNostrEventRequestRelationDao()
                .getChatMessageBroadcastNostrEventRequestRelationByBroadcastRequest(request.id),
            "no chat line means no relation should have been invented",
        )
    }

    @Test
    fun `ephemeral kind 445 group event does not create placeholder profile or sync request`() = runBlocking {
        val ephemeralPubKey = KeyPair().pubKey.toHexKey()
        val groupEvent = event(
            id = "e".repeat(64),
            createdAt = Instant.fromEpochSeconds(1_000),
            kind = com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent.KIND,
            pubKey = ephemeralPubKey,
        )

        store(groupEvent)

        assertNull(
            db.profileDao().getProfileByPublicKey(ephemeralPubKey),
            "kind:445 ephemeral pubkey must not create a placeholder Profile",
        )
        val syncRequests = db.negentropySynchronizeRequestDao().getAll()
        assertTrue(
            syncRequests.none { ephemeralPubKey in (it.synchronizationFilter.authors ?: emptyArray()) },
            "kind:445 ephemeral pubkey must not trigger profile/keypackage Negentropy sync: $syncRequests",
        )
    }

    @Test
    fun `foreign-device welcome is kept sealed without failing transaction or looping reopenInbox`() = runBlocking {
        // One local bundle on this device, and a separate foreign bundle for another device.
        val localBundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(keyPair))
        val foreignBundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(keyPair))
        db.marmotKeyPackageBundleDao().upsert(
            MarmotKeyPackageBundle(
                id = "k".repeat(64),
                publicKey = author,
                tlsEncodedMarmotKeyPackage = localBundle.keyPackage.toTlsBytes(),
                ncryptsecInitPrivateKey = localBundle.initPrivateKey.toHexKey(),
                ncryptsecEncryptionPrivateKey = localBundle.encryptionPrivateKey.toHexKey(),
                ncryptsecSignaturePrivateKey = localBundle.signaturePrivateKey.toHexKey(),
            )
        )

        val inviter = KeyPair()
        val inviterHex = inviter.pubKey.toHexKey()
        val routingId = RandomInstance.bytes(32)
        val group = CurrentProfileGroupFactory.createGroup(
            signer = NostrSignerInternal(inviter),
            nostrGroupId = routingId,
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = GroupProfileV1(name = "other device group", description = ""),
        )
        val welcomeBytes = assertNotNull(group.addMember(foreignBundle.keyPackage.toTlsBytes()).welcomeBytes)

        val inviterSigner = NostrSignerSync(inviter)
        val welcomeTemplate = WelcomeEvent.build(
            welcomeBase64 = Base64.encode(welcomeBytes),
            keyPackageEventId = "f".repeat(64),
            relays = Relays.DefaultDMRelayList,
            nostrGroupId = routingId.toHexKey(),
        )
        val rumor = RumorAssembler.assembleRumor<WelcomeEvent>(pubKey = inviterHex, ev = welcomeTemplate)
        val seal = inviterSigner.signNormal<SealEvent>(
            createdAt = rumor.createdAt,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = inviterSigner.nip44Encrypt(rumor.toJson(), author),
        )
        val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = author, createdAt = rumor.createdAt)
        val wrapEvent = NostrEvent(
            id = wrap.id,
            pubKey = wrap.pubKey,
            kind = wrap.kind,
            tags = wrap.tags,
            content = wrap.content,
            sig = wrap.sig,
            createdAt = Instant.fromEpochSeconds(wrap.createdAt),
        )

        store(wrapEvent)
        store(wrapEvent)

        assertTrue(db.chatRoomDao().getChatRoomListByUserPublicKey(author).isEmpty())
        assertNotNull(db.nostrEventDao().getNostrEventById(wrapEvent.id))
        assertTrue(db.giftWrapMessageDao().getUnopenedAddressedTo(author).isEmpty())
        assertEquals(1, db.giftWrapSealDao().getAllGiftWrapSeals().size)
        assertTrue(db.giftWrapPayloadDao().observeUnsealedGiftWrapPayloads(author).first().isEmpty())
        assertEquals(0, db.nostrDao().reopenInbox(keyPair))
    }

    @Test
    fun `persistAndBroadcastGiftWrap unions defaults with verified recipient kind 10050`() = runBlocking {
        val recipient = KeyPair()
        val recipientHex = recipient.pubKey.toHexKey()
        val recipientSigner = NostrSignerSync(recipient)
        val relayList = recipientSigner.signNormal<Event>(
            createdAt = 1_000L,
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(
                arrayOf("relay", "wss://inbox.example"),
                arrayOf("relay", "ws://cleartext.example"),
                arrayOf("relay", "wss://localhost"),
            ),
            content = "",
        )
        db.nostrEventDao().upsert(
            NostrEvent(
                id = relayList.id,
                pubKey = relayList.pubKey,
                kind = relayList.kind,
                tags = relayList.tags,
                content = relayList.content,
                sig = relayList.sig,
                createdAt = Instant.fromEpochSeconds(relayList.createdAt),
            )
        )

        val payload = GiftWrapPayload(
            id = "p".repeat(64),
            chatRoomId = "r".repeat(64),
            publicKey = author,
            kind = 14,
            tags = emptyArray(),
            content = "hi",
            createdAt = Instant.fromEpochSeconds(1_700_000_000L),
        )
        db.giftWrapPayloadDao().upsert(payload)
        val senderSigner = NostrSignerSync(keyPair)
        val seal = senderSigner.signNormal<SealEvent>(
            createdAt = 1_700_000_000L,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = senderSigner.nip44Encrypt("""{"kind":14,"content":"hi"}""", recipientHex),
        )
        val giftWrap = GiftWrapEvent.create(event = seal, recipientPubKey = recipientHex, createdAt = 1_700_000_100L)

        db.nostrNip17Dao().persistAndBroadcastGiftWrap(
            giftWrapPayload = payload,
            sealedRumorEvent = seal,
            giftWrapEvent = giftWrap,
            receiverPublicKey = PTag(recipientHex, null),
        )

        val queuedRelays = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
            .filter { it.nostrEventId == giftWrap.id }
            .map { it.relayURL }
            .toSet()
        assertEquals(
            (Relays.DefaultDMRelayList.map { it.url } + "wss://inbox.example/").toSet(),
            queuedRelays,
        )
    }

    @Test
    fun `DatabaseChatRepository returns newest verified kind 10050 unioned with defaults`() = runBlocking {
        val peer = KeyPair()
        val peerHex = peer.pubKey.toHexKey()
        val peerSigner = NostrSignerSync(peer)
        val older = peerSigner.signNormal<Event>(
            createdAt = 1_000L,
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(arrayOf("relay", "wss://older.example")),
            content = "",
        )
        val newer = peerSigner.signNormal<Event>(
            createdAt = 2_000L,
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(arrayOf("relay", "wss://newer.example")),
            content = "",
        )
        listOf(older, newer).forEach { ev ->
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = ev.id,
                    pubKey = ev.pubKey,
                    kind = ev.kind,
                    tags = ev.tags,
                    content = ev.content,
                    sig = ev.sig,
                    createdAt = Instant.fromEpochSeconds(ev.createdAt),
                )
            )
        }

        val repo = DatabaseChatRepository(db, this)
        assertEquals(newer.id, repo.getChatMessageRelayForPublicKey(peerHex)?.id)
        assertEquals(
            (Relays.DefaultDMRelayList.map { it.url } + "wss://newer.example/").distinct(),
            repo.getDmRelaysForPublicKey(peerHex).map { it.url },
        )
    }

    @Test
    fun `observeDmRelaysForPublicKey ignores unrelated events and sees updates past 5 rows`() = runBlocking {
        val peer = KeyPair()
        val peerHex = peer.pubKey.toHexKey()
        val peerSigner = NostrSignerSync(peer)
        val initial = peerSigner.signNormal<Event>(
            createdAt = 1_000L,
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(arrayOf("relay", "wss://initial-obs.example")),
            content = "",
        )
        db.nostrEventDao().upsert(
            NostrEvent(
                id = initial.id,
                pubKey = initial.pubKey,
                kind = initial.kind,
                tags = initial.tags,
                content = initial.content,
                sig = initial.sig,
                createdAt = Instant.fromEpochSeconds(initial.createdAt),
            )
        )

        val repo = DatabaseChatRepository(db, this)
        val collected = async {
            repo.observeDmRelaysForPublicKey(peerHex)
                .take(2)
                .toList()
        }
        // Let the first emission settle.
        kotlinx.coroutines.delay(50)

        // Insert >5 unrelated/other-kind events: must NOT emit a duplicate list or push valid 10050 out.
        repeat(6) { idx ->
            db.nostrEventDao().upsert(
                event("u$idx", Instant.fromEpochSeconds(1_500L + idx), kind = 1, pubKey = peerHex)
            )
        }
        kotlinx.coroutines.delay(50)

        val updated = peerSigner.signNormal<Event>(
            createdAt = 2_000L,
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(arrayOf("relay", "wss://updated-obs.example")),
            content = "",
        )
        db.nostrEventDao().upsert(
            NostrEvent(
                id = updated.id,
                pubKey = updated.pubKey,
                kind = updated.kind,
                tags = updated.tags,
                content = updated.content,
                sig = updated.sig,
                createdAt = Instant.fromEpochSeconds(updated.createdAt),
            )
        )

        val emissions = collected.await()
        assertEquals(2, emissions.size)
        assertEquals(
            (Relays.DefaultDMRelayList.map { it.url } + "wss://initial-obs.example/").distinct(),
            emissions[0].map { it.url },
        )
        assertEquals(
            (Relays.DefaultDMRelayList.map { it.url } + "wss://updated-obs.example/").distinct(),
            emissions[1].map { it.url },
        )
    }

    private suspend fun seedRoomWithChatLine(marmotGroupEventId: String) {
        val profileEventId = "c".repeat(64)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = author,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            )
        )
        db.profileDao().upsert(Profile(publicKey = author, userName = "author", nostrEventId = profileEventId))
        val roomId = "b".repeat(64)
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = author,
                subject = null,
                description = null,
                mlsGroupState = null,
            )
        )
        db.nostrEventDao().upsert(
            event(marmotGroupEventId, Instant.fromEpochSeconds(1_000), kind = 445)
        )
        db.marmotGroupEventDao().upsert(
            mobi.giza.compose.database.model.MarmotGroupEvent(
                id = marmotGroupEventId,
                userPublicKey = author,
                publicKey = author,
                chatRoomId = roomId,
                signature = "0".repeat(128),
                encryptedContent = "ciphertext",
                expiresAt = null,
            )
        )
        db.chatMessageDao().upsert(
            mobi.giza.compose.database.model.ChatMessage(
                content = "a sent message",
                chatRoomId = roomId,
                senderPublicKey = author,
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = marmotGroupEventId,
                marmotInnerEventId = null,
                createdAt = kotlin.time.Clock.System.now(),
            )
        )
    }

    @Test
    fun `creating a NIP-17 DKG room queues profile sync for newly minted participant placeholders`() = runBlocking {
        val peerA = KeyPair()
        val peerB = KeyPair()
        val receiverHex = author
        val peerAHex = peerA.pubKey.toHexKey()
        val peerBHex = peerB.pubKey.toHexKey()
        val sessionId = "1".repeat(64)

        val proposalTags = mobi.giza.compose.nostr.dkg.DkgRitualEvents.assembleTags(
            sessionId = sessionId,
            threshold = 2,
            subject = "dkg-profile-sync-test",
        ) + arrayOf(
            arrayOf("p", receiverHex),
            arrayOf("p", peerBHex),
        )
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = peerAHex,
            ev = com.vitorpamplona.quartz.nip01Core.signers.eventTemplate(
                kind = mobi.giza.compose.nostr.dkg.DkgRitualEvents.PROPOSAL,
                description = "",
                createdAt = 1_700_000_100L,
            ) {
                proposalTags.forEach { add(it) }
            },
        )
        val peerASigner = NostrSignerSync(peerA)
        val seal = peerASigner.signNormal<SealEvent>(
            createdAt = rumor.createdAt,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = peerASigner.nip44Encrypt(rumor.toJson(), receiverHex),
        )
        val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = receiverHex, createdAt = rumor.createdAt)
        val nostrEvent = NostrEvent(
            id = wrap.id,
            pubKey = wrap.pubKey,
            kind = wrap.kind,
            tags = wrap.tags,
            content = wrap.content,
            sig = wrap.sig,
            createdAt = Instant.fromEpochSeconds(wrap.createdAt),
        )

        store(nostrEvent)

        val syncRequests = db.negentropySynchronizeRequestDao().getAll()
        val queuedAuthors = syncRequests.flatMap { it.synchronizationFilter.authors?.toList().orEmpty() }.toSet()
        assertTrue(peerAHex in queuedAuthors, "coordinator placeholder should be queued for profile sync")
        assertTrue(peerBHex in queuedAuthors, "participant placeholder should be queued for profile sync")
    }
}
