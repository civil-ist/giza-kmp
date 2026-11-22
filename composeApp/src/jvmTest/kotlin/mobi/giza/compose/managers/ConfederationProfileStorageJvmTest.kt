package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.repository.DatabaseConfederationRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.ConfederationStatementFixture.key
import mobi.giza.compose.managers.ConfederationStatementFixture.npub
import mobi.giza.compose.managers.ConfederationStatementFixture.seal
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeState
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements

/** A confederation's profile changes, filed and read back (docs/confederation-profile.md, Phase 1). */
class ConfederationProfileStorageJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun close() = db.close()

    private val agora = key(1)
    private val polis = key(2)
    private val ekklesia = key(3)
    private val atlasKey = key(9)
    private val atlas = npub(atlasKey)
    private val now = Clock.System.now().epochSeconds

    private fun changeRumor(content: String = """{"name":"Atlas"}""", createdAt: Long = now) = ConfederationProfileStatements.change(
        npub(agora), listOf(npub(polis), npub(ekklesia)), atlas, 2, null, emptyArray(), content, createdAt,
        createdAt + ConfederationKinds.DEFAULT_CHANGE_EXPIRY_SECONDS,
    )

    private fun signed(by: PrivateKey, template: EventTemplate<Event>): Event {
        val pubKey = npub(by)
        val id = EventHasher.hashId(pubKey, template.createdAt, template.kind, template.tags, template.content)
        return Event(id, pubKey, template.createdAt, template.kind, template.tags, template.content, Nip01Crypto.sign(id.hexToByteArray(), by.value.toByteArray()).toHex())
    }

    private suspend fun file(by: PrivateKey, rumor: Event) = ConfederationProfileManager.recordStatement(db, rumor, seal(by, rumor), inboxRoomId = null)

    @Test
    fun `a change and its answers are filed under the confederation, once each`() = runBlocking {
        val rumor = changeRumor()
        assertTrue(file(agora, rumor))
        assertFalse(file(agora, rumor), "a second copy is the same one")
        val change = ConfederationProfileStatements.parseChange(rumor)!!
        assertTrue(file(polis, ConfederationProfileStatements.endorsement(npub(polis), change, now + 1)))

        val row = assertNotNull(db.confederationDao().getEvent(rumor.id))
        assertEquals(atlas, row.confederationId)
        assertEquals(rumor.id, row.proposalId, "a change stands as its own proposal")
        assertEquals(2, db.confederationDao().getEventsForConfederation(atlas).size)
        assertEquals(emptyList(), db.confederationDao().getProposals(), "not a formation proposal")

        assertEquals(ConfederationProfileChangeState.ENDORSED, ConfederationProfileManager.status(db, rumor.id)?.state)
    }

    @Test
    fun `a statement in a seal that is not its author's is dropped`() = runBlocking {
        val rumor = changeRumor()
        assertFalse(ConfederationProfileManager.recordStatement(db, rumor, seal(polis, rumor), null))
        assertEquals(null, db.confederationDao().getEvent(rumor.id))
    }

    @Test
    fun `a voucher is filed only if its group's key signed it`() = runBlocking {
        val change = ConfederationProfileStatements.parseChange(changeRumor())!!
        val voucher = signed(polis, ConfederationProfileStatements.voucherTemplate(change, now + 1))
        assertTrue(ConfederationProfileManager.recordVoucher(db, voucher))

        val forged = Event(voucher.id, npub(ekklesia), voucher.createdAt, voucher.kind, voucher.tags, voucher.content, voucher.sig)
        assertFalse(ConfederationProfileManager.recordVoucher(db, forged))

        file(agora, changeRumor())
        val status = assertNotNull(ConfederationProfileManager.status(db, change.id))
        assertEquals(setOf(npub(polis)), status.vouchers.keys)
    }

    @Test
    fun `the confederation's signed profile publishes one change and supersedes the older`() = runBlocking {
        val older = changeRumor("""{"name":"Atlas"}""", createdAt = now - 10)
        val newer = changeRumor("""{"name":"Atlas of the Coast"}""", createdAt = now)
        file(agora, older)
        file(agora, newer)
        val profile = ConfederationProfileStatements.parseChange(newer)!!.profile
        val signedProfile = signed(atlasKey, EventTemplate(profile.createdAt, profile.kind, profile.tags, profile.content))
        assertEquals(profile.id, signedProfile.id)
        assertTrue(ConfederationProfileManager.recordProfile(db, signedProfile, newer.id), "filed with no room for the confederation")
        assertFalse(ConfederationProfileManager.recordProfile(db, Event(signedProfile.id, atlas, signedProfile.createdAt, 0, signedProfile.tags, signedProfile.content, "00".repeat(64))))

        val states = ConfederationProfileManager.statusesOf(db, atlas).associate { it.change.id to it.state }
        assertEquals(ConfederationProfileChangeState.PUBLISHED, states[newer.id])
        assertEquals(ConfederationProfileChangeState.SUPERSEDED, states[older.id])
        assertEquals(listOf(newer.id, older.id), ConfederationProfileManager.statusesOf(db, atlas).map { it.change.id }, "newest first")

        val repository = DatabaseConfederationRepository(db, this)
        assertEquals(listOf(newer.id, older.id), repository.observeProfileChanges(atlas).first().map { it.change.id })
        assertEquals(ConfederationProfileChangeState.SUPERSEDED, repository.observeProfileChange(older.id).first()?.state)
    }
}
