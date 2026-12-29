package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.first
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import kotlin.test.assertEquals

/**
 * Several keyed groups, a device per member, each with an inbox its admins hold
 * (docs/group-inbox.md), for a confederation proposed between them
 * (docs/confederation-without-coordinator.md).
 *
 * Each group is a [GroupInboxHarness] with its own signing key: real FROST signatures by each
 * group's quorum, real inbox ceremonies, and the relays stood in for twice over -- every group's
 * signed 10044 and kind 0 reach every device as the profile sync would bring them, and every wrap a
 * device owes is handed by [deliver] to every device, which keeps what its inbox opens.
 */
class ConfederationTestGroups(
    names: List<String> = listOf("Agora", "Polis", "Ekklesia"),
    /** How many admins each group has: every one of them holds a share and the inbox key. */
    admins: Int = 3,
    threshold: Int = 2,
    /** Picks the groups' signing keys: two sets of groups in one test need different ones. */
    keySeries: Int = 0,
) {
    /**
     * Nested rather than inner: it needs nothing of the groups around it, and a clean compile of the
     * test source set left an inner `Group` without the Compose `${'$'}stable` field its users read.
     */
    class Group(val index: Int, val name: String, val memberNames: List<String>, val harness: GroupInboxHarness) {
        val roomId: HexKey get() = harness.roomId
        lateinit var devices: List<GroupInboxHarness.Device>
        val members: List<HexKey> get() = harness.signers
    }

    val groups: List<Group> = names.mapIndexed { i, name ->
        val memberNames = (1..admins).map { "${name.lowercase()}-$it" }
        val harness = GroupInboxHarness(
            names = memberNames,
            threshold = threshold,
            dealerSecret = ("c" + keySeries + (i + 1).toString().padStart(2, '0')).padEnd(62, '0') + "a1",
            subject = name,
        )
        Group(i, name, memberNames, harness)
    }

    val everyDevice get() = groups.flatMap { it.devices }

    init {
        val previous = RoomMembers.override
        RoomMembers.override = { id -> groups.firstOrNull { it.roomId == id }?.harness?.everyone?.toSet() ?: previous?.invoke(id) }
    }

    fun close() {
        groups.forEach { it.harness.close() }
        RoomAdmins.override = null
        RoomMembers.override = null
    }

    /**
     * Makes every group's devices, runs every group's inbox ceremony and announcement, and hands
     * each group's signed 10044 and kind 0 to every device. Groups in [withoutInbox] stay without one.
     */
    suspend fun setUp(withoutInbox: Set<String> = emptySet()) {
        groups.forEach { group -> group.devices = group.memberNames.map { group.harness.device(it) } }
        groups.filter { it.name !in withoutInbox }.forEach { group ->
            val first = group.devices[0]
            InboxKeyRitualManager.propose(first.db, first.room(), first.publicKey, first.secret)
            group.harness.pump()
            val announcement = first.db.frostSigningSessionDao().getSessionsForChatRoom(group.roomId, first.publicKey).single()
            FrostSigningManager.approve(group.devices[1].db, group.devices[1].room(), announcement.id, group.devices[1].publicKey)
            group.harness.pump()
        }
        groups.forEach { group ->
            val signed = group.devices[0].db.groupSignedEventDao().getByChatRoomId(group.roomId)
                .filter { it.kind == InboxAnnouncement.KEY_KIND || it.kind == InboxAnnouncement.RELAYS_KIND }
                .map { it.toEvent() }
            everyDevice.forEach { device ->
                signed.forEach { heard(device, it) }
                val eventId = "f${group.index}".padEnd(64, '0')
                device.db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = group.roomId, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
                device.db.profileDao().upsert(
                    Profile(publicKey = group.roomId, nostrEventId = eventId, displayName = group.name, createdAt = Instant.fromEpochSeconds(1_790_000_000))
                )
            }
        }
    }

    /** [event], as a relay would bring it to [device]. */
    suspend fun heard(device: GroupInboxHarness.Device, event: Event) {
        device.db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id, pubKey = event.pubKey, kind = event.kind, tags = event.tags, content = event.content,
                sig = event.sig, createdAt = Instant.fromEpochSeconds(event.createdAt),
            )
        )
    }

    /**
     * The relays between inboxes: every wrap a device owes goes to every device, which files what
     * its inbox keys open, and is marked sent. Returns how many wraps moved.
     */
    suspend fun deliver(except: Set<GroupInboxHarness.Device> = emptySet()): Int {
        var moved = 0
        everyDevice.forEach { from ->
            from.db.groupInboxDao().observeUnpublished().first().forEach { owed ->
                val wrap = Event.fromJson(owed.eventJson)
                everyDevice.filter { it !in except }.forEach { to -> GroupInboxManager.receive(to.db, wrap, to.publicKey, to.secret) }
                from.db.groupInboxDao().markPublished(owed.eventId, Clock.System.now())
                moved++
            }
        }
        return moved
    }

    /**
     * A confederation's signing, or its key ceremony (docs/confederation-dkg-inboxes.md), between these
     * groups, until nothing moves: each group's room, every admin's turn at carrying at [at], and the
     * inboxes (docs/confederation-room-removal.md, D4). [noCarry] devices take part but never carry.
     */
    suspend fun pumpConfederation(at: Instant? = null, noCarry: Set<GroupInboxHarness.Device> = emptySet()) {
        do {
            groups.forEach { it.harness.pump() }
            val carried = everyDevice.filter { it !in noCarry }.sumOf { ConfederationBridge.sweep(it.db, it.publicKey, it.secret, at ?: Clock.System.now()) }
            val moved = deliver()
        } while (carried > 0 || moved > 0)
        groups.forEach { it.harness.pump() }
    }

    /**
     * [group]'s first device proposes with [propose]; its second approves; the quorum signs; the
     * statement's wraps are delivered. Returns the signing session's id.
     */
    suspend fun signed(
        group: Group,
        except: Set<GroupInboxHarness.Device> = emptySet(),
        propose: suspend (GroupInboxHarness.Device) -> String,
    ): String {
        val sessionId = propose(group.devices[0])
        group.harness.pump()
        val second = group.devices[1]
        FrostSigningManager.approve(second.db, second.room(), sessionId, second.publicKey)
        group.harness.pump()
        group.devices.forEach { device ->
            assertEquals(
                FrostSigningStage.COMPLETE, device.db.frostSigningSessionDao().getSessionById(sessionId, device.publicKey)?.stage,
                "${group.name} signed on ${device.name}",
            )
        }
        deliver(except)
        return sessionId
    }
}
