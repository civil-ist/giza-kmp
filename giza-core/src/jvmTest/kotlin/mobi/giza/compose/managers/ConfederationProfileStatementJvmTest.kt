package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.frost.FrostSigningEvents

/**
 * A formed confederation's groups deciding its profile, group to group (docs/confederation-profile.md,
 * Phase 2): three real groups, each signing by FROST and holding an inbox, a charter naming them, and
 * every statement sealed by one group's quorum to every other group's inbox. Then what a member's
 * device refuses to sign.
 */
class ConfederationProfileStatementJvmTest {
    private val network = ConfederationTestGroups(keySeries = 3)
    private val agora = network.groups[0]
    private val polis = network.groups[1]
    private val ekklesia = network.groups[2]
    private val atlasKey = PrivateKey(ByteArray(32).also { it[0] = 0x4a; it[31] = 1 })
    private val atlas: HexKey = atlasKey.publicKey().xOnly().value.toHex()
    private val now get() = Clock.System.now().epochSeconds

    @BeforeTest
    fun setUp() = runBlocking {
        network.setUp()
        val charter = signed(
            atlasKey,
            EventTemplate(
                now - 60, ConfederationKinds.CHARTER,
                ConfederationCharterEvent.assembleTags("Atlas", network.groups.map { it.roomId }, threshold = 2),
                ConfederationCharterEvent.content("Atlas", 3),
            ),
        )
        network.everyDevice.forEach { assertTrue(ConfederationManager.record(it.db, charter)) }
    }

    @AfterTest
    fun close() = network.close()

    private fun signed(by: PrivateKey, template: EventTemplate<Event>): Event {
        val pubKey = by.publicKey().xOnly().value.toHex()
        val id = EventHasher.hashId(pubKey, template.createdAt, template.kind, template.tags, template.content)
        return Event(id, pubKey, template.createdAt, template.kind, template.tags, template.content, Nip01Crypto.sign(id.hexToByteArray(), by.value.toByteArray()).toHex())
    }

    private val profile = """{"name":"Atlas of the Coast","about":"Three groups"}"""

    private suspend fun proposeChange(content: String = profile, except: Set<GroupInboxHarness.Device> = emptySet()): HexKey {
        network.signed(agora, except) { device ->
            ConfederationProfileManager.proposeChange(device.db, device.room(), device.publicKey, atlas, emptyArray(), content).id
        }
        return agora.devices[0].db.confederationDao().getEventsForConfederation(atlas).single { it.kind == ConfederationKinds.CHANGE }.id
    }

    private suspend fun states(changeId: HexKey) = network.everyDevice.map { ConfederationProfileManager.status(it.db, changeId)?.state }.toSet()

    // ---- group to group ----------------------------------------------------------------------------

    @Test
    fun `a change reaches every admin of every group, and the proposer's quorum vouches for it`() = runBlocking<Unit> {
        val changeId = proposeChange()
        assertEquals(setOf(ConfederationChangeState.OPEN), states(changeId))
        network.everyDevice.forEach { device ->
            val status = assertNotNull(ConfederationProfileManager.status(device.db, changeId), "on ${device.name}")
            assertEquals(listOf(agora.roomId), status.endorsers)
            assertEquals("Atlas of the Coast", ConfederationChangeRefusal.metadataOf(status.change.event)?.anyName())
        }
        // Agora's voucher, signed in the same session, is on Agora's devices and nobody else's.
        agora.devices.forEach { assertEquals(setOf(agora.roomId), ConfederationProfileManager.status(it.db, changeId)!!.vouchers.keys) }
        polis.devices.forEach { assertEquals(emptySet(), ConfederationProfileManager.status(it.db, changeId)!!.vouchers.keys) }
        // Nobody's inbox shows it as a conversation.
        network.everyDevice.forEach { assertEquals(emptyList(), it.db.groupInboxDao().getMessages(network.groups.first { g -> it in g.devices }.roomId)) }
    }

    @Test
    fun `a second group's endorsement makes it endorsed everywhere`() = runBlocking {
        val changeId = proposeChange()
        network.signed(polis) { ConfederationProfileManager.proposeEndorsement(it.db, it.room(), it.publicKey, changeId).id }
        assertEquals(setOf(ConfederationChangeState.ENDORSED), states(changeId))
        polis.devices.forEach { assertEquals(setOf(polis.roomId), ConfederationProfileManager.status(it.db, changeId)!!.vouchers.keys) }
    }

    @Test
    fun `two objections out of three decline it, and the proposer can withdraw one still open`() = runBlocking {
        val changeId = proposeChange()
        network.signed(polis) { ConfederationProfileManager.proposeObjection(it.db, it.room(), it.publicKey, changeId, "Too long").id }
        assertEquals(setOf(ConfederationChangeState.OPEN), states(changeId))
        network.signed(agora) { ConfederationProfileManager.proposeObjection(it.db, it.room(), it.publicKey, changeId).id }
        assertEquals(setOf(ConfederationChangeState.WITHDRAWN), states(changeId))
    }

    @Test
    fun `a device that missed the change answers from the invitation its signing proposal carries`() = runBlocking<Unit> {
        val forgetful = polis.devices[1]
        val changeId = proposeChange(except = setOf(forgetful))
        assertNull(ConfederationProfileManager.change(forgetful.db, changeId))
        network.signed(polis) { ConfederationProfileManager.proposeEndorsement(it.db, it.room(), it.publicKey, changeId).id }
        assertNotNull(ConfederationProfileManager.change(forgetful.db, changeId), "filed from the carried invitation")
    }

    @Test
    fun `a profile too long for every group's seal is refused before anything is asked`() = runBlocking<Unit> {
        val device = agora.devices[0]
        val failure = assertFailsWith<IllegalStateException> {
            ConfederationProfileManager.proposeChange(device.db, device.room(), device.publicKey, atlas, emptyArray(), """{"about":"${"a".repeat(20_000)}"}""")
        }
        assertEquals(ConfederationProfileManager.tooLongFor(3), failure.message)
    }

    // ---- refusals ----------------------------------------------------------------------------------

    private val proposer get() = agora.devices[0]
    private val signer get() = agora.devices[1]

    private suspend fun declines(device: GroupInboxHarness.Device, roomId: HexKey) =
        device.db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.DECLINE))
            .filter { it.publicKey == device.publicKey }.map { it.content }

    private suspend fun assertAsked(device: GroupInboxHarness.Device, sessionId: String) {
        val session = assertNotNull(device.db.frostSigningSessionDao().getSessionById(sessionId, device.publicKey))
        assertNull(session.signDeclinedAt, "not declined: ${ConfederationRefusal.reasonFor(device.db, sessionId, device.publicKey)}")
    }

    private suspend fun assertDeclined(device: GroupInboxHarness.Device, roomId: HexKey, sessionId: String, reason: String) {
        val session = assertNotNull(device.db.frostSigningSessionDao().getSessionById(sessionId, device.publicKey))
        assertNotNull(session.signDeclinedAt, "declined: ${ConfederationRefusal.reasonFor(device.db, sessionId, device.publicKey)}")
        assertEquals(listOf(reason), declines(device, roomId))
    }

    private suspend fun propose(build: suspend (GroupInboxHarness.Device) -> FrostSigningSession): FrostSigningSession =
        build(proposer).also { agora.harness.pump() }

    @Test
    fun `a change is put to the member with what it would change`() = runBlocking {
        val session = propose { ConfederationProfileManager.proposeChange(it.db, it.room(), it.publicKey, atlas, emptyArray(), profile) }
        assertAsked(signer, session.id)
        val notes = ConfederationRefusal.notes(signer.db, agora.roomId, session.id, signer.publicKey, signer.db.frostSigningSessionDao().getItems(session.id, signer.publicKey).map { Event.fromJson(it.unsignedEventJson) })
        assertTrue(notes.contains("A new profile for {{Atlas}}"), "$notes")
        assertTrue(notes.contains("Name: (none) → Atlas of the Coast"), "$notes")
        assertTrue(notes.contains("2 of 3 groups must endorse it"), "$notes")
    }

    @Test
    fun `a device that holds a newer profile than the change edits declines it`() = runBlocking {
        val newer = signed(atlasKey, EventTemplate(now - 30, 0, emptyArray(), """{"name":"Atlas"}"""))
        ConfederationProfileManager.recordProfile(signer.db, newer)
        val session = propose { ConfederationProfileManager.proposeChange(it.db, it.room(), it.publicKey, atlas, emptyArray(), profile) }
        assertDeclined(signer, agora.roomId, session.id, ConfederationChangeRefusal.STALE)
    }

    @Test
    fun `a device that has never heard of the confederation declines`() = runBlocking {
        signer.db.confederationDao().getCharters(atlas).forEach { signer.db.confederationDao().deleteEvent(it.id) }
        val session = propose { ConfederationProfileManager.proposeChange(it.db, it.room(), it.publicKey, atlas, emptyArray(), profile) }
        assertDeclined(signer, agora.roomId, session.id, ConfederationChangeRefusal.UNKNOWN_CONFEDERATION)
    }

    @Test
    fun `a profile nothing could show is declined`() = runBlocking {
        val session = propose { ConfederationProfileManager.proposeChange(it.db, it.room(), it.publicKey, atlas, emptyArray(), "not a profile") }
        assertDeclined(signer, agora.roomId, session.id, ConfederationChangeRefusal.UNREADABLE)
    }

    @Test
    fun `a voucher for anything but exactly the change is declined`() = runBlocking {
        val session = propose { device ->
            val rumor = ConfederationChangeStatements.change(
                agora.roomId, listOf(polis.roomId, ekklesia.roomId), atlas, 2, null, emptyArray(), profile, now, now + 1000,
            )
            val other = ConfederationChangeStatements.parseChange(
                ConfederationChangeStatements.change(agora.roomId, listOf(polis.roomId, ekklesia.roomId), atlas, 2, null, emptyArray(), "{}", now, now + 1000),
            )!!
            ConfederationManager.proposeStatement(
                device.db, device.room(), device.publicKey, rumor, listOf(polis.roomId, ekklesia.roomId), invitation = null,
                extra = listOf(ConfederationChangeStatements.voucherTemplate(other, now)),
            )
        }
        assertDeclined(signer, agora.roomId, session.id, ConfederationChangeRefusal.VOUCHER)
    }

    @Test
    fun `a change with no voucher is declined`() = runBlocking {
        val session = propose { device ->
            val rumor = ConfederationChangeStatements.change(
                agora.roomId, listOf(polis.roomId, ekklesia.roomId), atlas, 2, null, emptyArray(), profile, now, now + 1000,
            )
            ConfederationManager.proposeStatement(device.db, device.room(), device.publicKey, rumor, listOf(polis.roomId, ekklesia.roomId), invitation = null)
        }
        assertDeclined(signer, agora.roomId, session.id, ConfederationChangeRefusal.VOUCHER)
    }

    @Test
    fun `a voucher asked for on its own is declined`() = runBlocking {
        val change = ConfederationChangeStatements.parseChange(
            ConfederationChangeStatements.change(agora.roomId, listOf(polis.roomId, ekklesia.roomId), atlas, 2, null, emptyArray(), profile, now, now + 1000),
        )!!
        val session = propose { FrostSigningManager.proposeSigningBatch(it.db, it.room(), it.publicKey, listOf(ConfederationChangeStatements.voucherTemplate(change, now))) }
        assertDeclined(signer, agora.roomId, session.id, ConfederationRefusal.SHAPE)
    }

    @Test
    fun `answering a change that is closed, or twice, is declined`() = runBlocking {
        val changeId = proposeChange()
        network.signed(polis) { ConfederationProfileManager.proposeObjection(it.db, it.room(), it.publicKey, changeId).id }
        val again = ConfederationProfileManager.proposeEndorsement(polis.devices[0].db, polis.devices[0].room(), polis.devices[0].publicKey, changeId)
        polis.harness.pump()
        assertDeclined(polis.devices[1], polis.roomId, again.id, ConfederationChangeRefusal.ANSWERED)

        network.signed(ekklesia) { ConfederationProfileManager.proposeObjection(it.db, it.room(), it.publicKey, changeId).id }
        assertEquals(setOf(ConfederationChangeState.DECLINED), states(changeId))
        val late = ConfederationProfileManager.proposeObjection(agora.devices[0].db, agora.devices[0].room(), agora.devices[0].publicKey, changeId)
        agora.harness.pump()
        assertDeclined(agora.devices[1], agora.roomId, late.id, ConfederationChangeRefusal.CLOSED)
    }
}
