package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxReplyManifest
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWire

/**
 * What docs/confederation-profile.md rests on, checked before anything is built on it (Phase 0,
 * checks 2, 3 and 5). Check 1 is a reading of quartz and the app's kinds, and check 4 is
 * `ConfederationSigningJvmTest`'s first case, which Phase 5 flips; both are recorded in the plan.
 */
class ConfederationProfilePremiseJvmTest {
    private val databases = mutableListOf<GizaDatabase>()
    private var network: ConfederationTestGroups? = null

    @AfterTest
    fun close() {
        databases.forEach { it.close() }
        network?.close()
    }

    private fun key(n: Int, tag: Int) = ByteArray(32).also { it[0] = tag.toByte(); it[30] = (n shr 8).toByte(); it[31] = n.toByte() }

    private fun signed(secret: ByteArray, template: EventTemplate<Event>): Event {
        val pubKey = InboxWire.publicKeyOf(secret)
        val id = EventHasher.hashId(pubKey, template.createdAt, template.kind, template.tags, template.content)
        return Event(id, pubKey, template.createdAt, template.kind, template.tags, template.content, Nip01Crypto.sign(id.hexToByteArray(), secret).toHex())
    }

    // ---- check 2: a batch of seals and one voucher, as the code stands ---------------------

    @Test
    fun `today a statement's batch holding anything but seals is declined as a shape this device does not sign`() = runBlocking {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        val group = InboxWire.publicKeyOf(key(1, 0x41))
        val seal = Event("aa".repeat(32), group, 1_790_000_000, InboxSeal.KIND, arrayOf(arrayOf("n", "ab".repeat(32))), "sealed", "")
        val voucher = Event("bb".repeat(32), group, 1_790_000_000, 9438, arrayOf(arrayOf("profile", "cc".repeat(32))), "", "")
        val carried = ConfederationRefusal.Carried(rumorJson = """{"kind":9435}""", invitationJson = null)
        assertEquals(
            ConfederationRefusal.SHAPE,
            ConfederationRefusal.of(db, group, "dd".repeat(32), listOf(seal, voucher), carried, manifest = null),
            "Phase 2 teaches the refusal a voucher beside the seals",
        )
    }

    // ---- check 3: how big a profile change to N groups is -----------------------------------

    /** The bytes a FROST proposal for one 9435 to [groups] groups carries, with a kind:0 of [profileBytes]. */
    private fun changeBytes(groups: Int, profileBytes: Int): Int {
        val npubs = (0 until groups).map { InboxWire.publicKeyOf(key(it, 0x51)) }
        val confederation = InboxWire.publicKeyOf(key(0, 0x55))
        val inboxSecret = key(0, 0x52)
        val about = "a".repeat(profileBytes)
        val profile = """{"pubkey":"$confederation","created_at":1790000000,"kind":0,"tags":[],"content":"{\"name\":\"Atlas\",\"about\":\"$about\"}"}"""
        val tags = npubs.drop(1).map { arrayOf("p", it) } + listOf(
            arrayOf("confederation", confederation), arrayOf("base", "ee".repeat(32)), arrayOf("expiration", "1790259200"),
        )
        val rumor = RumorAssembler.assembleRumor<Event>(npubs[0], EventTemplate(1_790_000_000, 9435, tags.toTypedArray(), profile))
        val recipients = npubs.mapIndexed { i, npub ->
            val announced = if (i == 0) InboxWire.publicKeyOf(inboxSecret) else InboxWire.publicKeyOf(key(i, 0x54))
            val announcement = if (i == 0) null else signed(key(i, 0x51), InboxAnnouncement.keyTemplate(announced, 1_789_000_000))
            Triple(npub, announced, announcement)
        }
        val seals = recipients.map { (_, announced, _) ->
            val t = InboxSeal.template(rumor, inboxSecret, announced, 1_789_900_000)
            val id = EventHasher.hashId(npubs[0], t.createdAt, t.kind, t.tags, t.content)
            Event(id, npubs[0], t.createdAt, t.kind, t.tags, t.content, "")
        }
        val voucherTags = arrayOf(
            arrayOf("confederation", confederation), arrayOf("profile", "ff".repeat(32)), arrayOf("e", rumor.id), arrayOf("expiration", "1790259200"),
        )
        val voucher = Event(EventHasher.hashId(npubs[0], 1_790_000_000, 9438, voucherTags, ""), npubs[0], 1_790_000_000, 9438, voucherTags, "", "")
        val manifest = InboxReplyManifest(0, recipients.map { (npub, k, announcement) -> InboxReplyManifest.Entry(npub, k, announcement?.toJson()) }, 0)
        return FrostSigningEvents.encodeProposal(seals + voucher).length + manifest.seal(inboxSecret).length + InboxSeal.rumorJson(rumor).length
    }

    /** The longest profile text, in steps of 50 bytes, a change to [groups] groups can carry. */
    private fun largestProfile(groups: Int): Int =
        (0..400).map { it * 50 }.lastOrNull { changeBytes(groups, it) <= ConfederationKinds.MAX_STATEMENT_BYTES } ?: -1

    @Test
    fun `a profile change carries the profile once per group, so the profile it can carry shrinks as the groups grow`() {
        val at4k = (2..ConfederationKinds.MAX_SUPERGROUP_GROUPS).associateWith { changeBytes(it, 4_000) }
        println("Profile change proposal bytes by groups, a 4 KB profile: $at4k")
        val largest = (2..ConfederationKinds.MAX_SUPERGROUP_GROUPS).associateWith(::largestProfile)
        println("Largest profile text that fits, by groups: $largest")
        assertTrue(at4k.getValue(ConfederationKinds.MAX_SUPERGROUP_GROUPS) > ConfederationKinds.MAX_STATEMENT_BYTES, "a 4 KB profile does not fit twelve groups")
        assertTrue(largest.getValue(ConfederationKinds.MAX_SUPERGROUP_GROUPS) >= 1_000, "a profile of a kilobyte fits twelve groups: $largest")
    }

    // ---- check 5: a voucher verifies on a device in neither the group's room nor its inbox ----

    @Test
    fun `a voucher the group's quorum signed verifies under its npub anywhere`() = runBlocking<Unit> {
        val groups = ConfederationTestGroups(names = listOf("Agora", "Polis"), keySeries = 2).also { network = it }
        groups.setUp()
        val agora = groups.groups[0]
        val now = kotlin.time.Clock.System.now().epochSeconds
        // Signed the way Giza signs one: beside the seals of a change, in the same session
        // (Phase 2 declines a voucher asked for on its own). The charter names the two groups.
        val atlasKey = ByteArray(32).also { it[0] = 0x4b; it[31] = 1 }
        val atlas = InboxWire.publicKeyOf(atlasKey)
        val charter = signed(atlasKey, EventTemplate(now - 60, ConfederationKinds.CHARTER,
            mobi.giza.compose.nostr.confederation.ConfederationCharterEvent.assembleTags("Atlas", groups.groups.map { it.roomId }, threshold = 2), ""))
        groups.everyDevice.forEach { ConfederationManager.record(it.db, charter) }
        val sessionId = groups.signed(agora) { device ->
            ConfederationProfileManager.proposeChange(device.db, device.room(), device.publicKey, atlas, emptyArray(), """{"name":"Atlas"}""").id
        }
        val voucher = agora.devices[2].db.groupSignedEventDao().getByChatRoomIdAndKind(agora.roomId, 9438)
            .single { it.frostSigningSessionId == sessionId }.toEvent()

        // A device that knows only Agora's npub: no room, no inbox key, no share.
        assertTrue(GroupKeyStateEvent.isSignedByRoom(voucher, agora.roomId), "Agora's quorum signed it as Agora")
        val forged = Event(voucher.id, groups.groups[1].roomId, voucher.createdAt, voucher.kind, voucher.tags, voucher.content, voucher.sig)
        assertTrue(!GroupKeyStateEvent.isSignedByRoom(forged, groups.groups[1].roomId), "and not as anyone else")
    }
}
