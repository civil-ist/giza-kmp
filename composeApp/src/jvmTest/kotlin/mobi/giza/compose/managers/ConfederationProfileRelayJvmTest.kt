package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseConfederationRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.ConfederationStatementFixture.key
import mobi.giza.compose.managers.ConfederationStatementFixture.npub
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.inbox.InboxAnnouncement

/**
 * The confederation's profile on the public wire (docs/confederation-profile.md, Phase 6): a device
 * that holds only the charter -- a member of a member group who is not an admin -- hears the signed
 * profile off a relay, files it, and says so in its group's room; and an owed profile goes to every
 * member group's inbox relays as well as the public ones.
 */
class ConfederationProfileRelayJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val repository = DatabaseConfederationRepository(db, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))

    private val agora = key(1)
    private val polis = key(2)
    private val atlasKey = key(9)
    private val atlas = npub(atlasKey)
    private val me = npub(key(20))
    private val now = Clock.System.now().epochSeconds

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        db.nostrEventDao().upsert(NostrEvent(id = "e$me".take(64), pubKey = me, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = me, nostrEventId = "e$me".take(64)))
        // A member of Polis, and nothing more: no record of the confederation, no inbox key.
        db.chatRoomDao().upsert(ChatRoom(id = npub(polis), userPublicKey = me, subject = "#Polis", description = null, mlsGroupState = "00"))
        val tags = ConfederationCharterEvent.assembleTags("Atlas", listOf(npub(agora), npub(polis)), threshold = 2)
        assertTrue(ConfederationManager.record(db, signed(atlasKey, EventTemplate(now - 60, ConfederationKinds.CHARTER, tags, ""))))
    }

    @AfterTest
    fun close() = db.close()

    private fun signed(by: PrivateKey, template: EventTemplate<Event>): Event {
        val pubKey = npub(by)
        val id = EventHasher.hashId(pubKey, template.createdAt, template.kind, template.tags, template.content)
        return Event(id, pubKey, template.createdAt, template.kind, template.tags, template.content, Nip01Crypto.sign(id.hexToByteArray(), by.value.toByteArray()).toHex())
    }

    private fun profile(content: String, at: Long = now, by: PrivateKey = atlasKey) = signed(by, EventTemplate(at, MetadataEvent.KIND, emptyArray(), content))

    private suspend fun publishedLines() = db.chatMessageDao().getChatMessagesByChatRoomId(npub(polis))
        .map { it.chatMessage }.filter { it.messageType == ChatMessage.TYPE_CONFEDERATION_PROFILE_PUBLISHED }

    @Test
    fun `a member with only the charter hears the profile, and its group's room says so`() = runBlocking<Unit> {
        assertTrue(repository.record(profile("""{"name":"Atlas of the Coast"}""")), "filed from the relay")
        assertEquals("Atlas of the Coast", repository.observeProfile(atlas).first()?.name())
        val line = publishedLines().single()
        assertEquals("Atlas has a new profile, as Atlas of the Coast", line.content)
        assertEquals(atlas, line.frostSigningSessionId, "the line opens the confederation")
        assertEquals(listOf(atlas), repository.observeKnownConfederations().first(), "and the relays are asked for it by its key")
    }

    @Test
    fun `an older profile heard late changes nothing a reader sees`() = runBlocking<Unit> {
        repository.record(profile("""{"name":"Atlas of the Coast"}""", at = now))
        repository.record(profile("""{"name":"Atlas"}""", at = now - 100))
        assertEquals("Atlas of the Coast", repository.observeProfile(atlas).first()?.name())
        assertEquals(1, publishedLines().size)
    }

    @Test
    fun `a kind 0 from anyone but a known confederation is not the confederation's`() = runBlocking<Unit> {
        assertFalse(repository.record(profile("""{"name":"Someone"}""", by = key(30))))
        assertFalse(repository.record(Event(profile("{}").id, atlas, now, 0, emptyArray(), "{}", "00".repeat(64))), "nor one its key did not sign")
        assertEquals(emptyList(), publishedLines())
    }

    @Test
    fun `an owed profile goes to every member group's inbox relays as well`() = runBlocking<Unit> {
        val relays = listOf("wss://agora.example.com", "wss://polis.example.com")
        listOf(agora, polis).zip(relays).forEach { (group, url) ->
            val announcement = signed(group, InboxAnnouncement.relaysTemplate(listOf(RelayUrlNormalizer.normalizeOrNull(url)!!), now - 30))
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = announcement.id, pubKey = announcement.pubKey, kind = announcement.kind, tags = announcement.tags,
                    content = announcement.content, sig = announcement.sig, createdAt = Instant.fromEpochSeconds(announcement.createdAt),
                )
            )
        }
        repository.record(profile("""{"name":"Atlas"}"""))
        val row = db.confederationDao().getEventsForConfederation(atlas).single { it.kind == MetadataEvent.KIND }
        assertEquals(relays.map { "$it/" }.toSet(), repository.extraRelaysFor(row).toSet())
    }
}
