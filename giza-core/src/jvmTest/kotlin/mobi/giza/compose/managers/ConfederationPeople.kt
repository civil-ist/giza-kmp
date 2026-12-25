package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.withWriteTransaction
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationMember
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxWire
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWrap
import kotlinx.coroutines.flow.first
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync

/**
 * Every admin of every group a confederation names, one person to a device, each holding every
 * group's statement as their inboxes would have opened them, for the key ceremony
 * (docs/confederation-without-coordinator.md, D8). The statements come from
 * [ConfederationStatementFixture]; the inboxes themselves are [ConfederationTestGroups]'s business.
 *
 * Each device holds its groups' own rooms and inbox keys from the start, which the ceremony is read
 * and written through (docs/confederation-dkg-inboxes.md, Phase 5), and [pumpGroups] ferries the rooms,
 * runs the admins' turns at carrying and delivers the inboxes' wraps.
 */
/** The envelopes a group's room and its inbox carry: the ceremony's (30379) and signing's (30398). */
private val ENVELOPES = setOf(ConfederationRitualEvents.CARRIED, mobi.giza.compose.nostr.confederation.ConfederationSigningEvents.CARRIED)

class ConfederationPeople(
    /** Each group's admins, by the number [secret] makes a person's key from. A number in two groups is one person. */
    val adminsByGroup: List<List<Int>>,
    tag: Int = 0x61,
    val names: List<String> = listOf("Agora", "Polis", "Ekklesia").take(adminsByGroup.size),
    /** What the proposal calls the confederation, exactly as it is signed. */
    val confederationName: String = "Atlas",
) {
    private val tagByte = tag.toByte()
    fun secret(n: Int) = PrivateKey(ByteArray(32).also { it[0] = tagByte; it[31] = n.toByte() })
    fun npub(n: Int): HexKey = npub(secret(n))
    fun npub(key: PrivateKey): HexKey = key.publicKey().xOnly().value.toHex()

    val groupKeys = adminsByGroup.indices.map { secret(it + 1) }
    val groups = groupKeys.map(::npub)

    inner class Device(val secret: PrivateKey, val db: GizaDatabase) {
        val person = npub(secret)
        val received = mutableSetOf<String>()
        val nsec: ByteArray get() = secret.value.toByteArray()
    }

    val devices = linkedMapOf<HexKey, Device>()
    lateinit var proposal: Event
    lateinit var acceptances: List<Event>
    val proposalId: HexKey get() = proposal.id

    fun device(n: Int): Device = devices.getValue(npub(n))

    data class FormedSnapshot(
        val proposal: Event,
        val acceptances: List<Event>,
        val ceremonies: Map<HexKey, ConfederationCeremony>,
        val confederations: Map<HexKey, Confederation>,
        val memberGroups: List<HexKey>,
    )

    suspend fun captureFormedSnapshot(): FormedSnapshot = FormedSnapshot(
        proposal = proposal,
        acceptances = acceptances,
        ceremonies = devices.mapValues { (_, d) -> d.db.confederationCeremonyDao().getLatestForProposal(proposalId)!! },
        confederations = devices.mapValues { (_, d) -> d.db.confederationCeremonyDao().getConfederationForProposal(proposalId)!! },
        memberGroups = groups,
    )

    /**
     * Populates fresh per-device databases from a previously formed [FormedSnapshot], preserving
     * full Room/inbox/statement state without re-running the ChillDKG ceremony.
     */
    suspend fun restoreFormed(
        snapshot: FormedSnapshot,
        withoutInbox: Set<Int> = emptySet(),
    ) {
        proposal = snapshot.proposal
        acceptances = snapshot.acceptances
        val people = adminsByGroup.flatten().distinct()
        val statementSeals = everyStatement().map { (by, rumor) ->
            rumor to ConfederationStatementFixture.seal(by, rumor)
        }
        val profileEntries = profileEntriesFor(people)
        people.map(::secret).forEach { key ->
            val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
            val device = Device(key, db)
            devices[device.person] = device
            val ceremony = snapshot.ceremonies.getValue(device.person)
            val confederation = snapshot.confederations.getValue(device.person)
            val members = snapshot.memberGroups.map { ConfederationMember(confederation.id, it) }
            db.withWriteTransaction {
                profileEntries.forEach { (event, profile) ->
                    db.nostrEventDao().upsert(event)
                    db.profileDao().upsert(profile)
                }
                statementSeals.forEach { (rumor, seal) ->
                    ConfederationManager.recordStatement(db, rumor, seal, null)
                }
                db.confederationCeremonyDao().upsert(ceremony)
                db.confederationCeremonyDao().upsertConfederation(confederation)
                db.confederationCeremonyDao().insertMembers(members)
            }
        }
        withGroupRooms(withoutInbox)
    }

    /**
     * The statements, and a device per person holding them. [statementsFor] chooses which a device
     * holds; every one, by default.
     */
    suspend fun setUp(
        statementsFor: (Device) -> List<Pair<PrivateKey, Event>> = { everyStatement() },
        withoutInbox: Set<Int> = emptySet(),
    ) {
        val now = Clock.System.now().epochSeconds
        proposal = ConfederationStatementFixture.proposal(
            groupKeys[0], groups, adminsByGroup[0].map(::npub), name = confederationName, createdAt = now - 10, expiresAt = now + 1000,
        )
        acceptances = groupKeys.drop(1).mapIndexed { i, key ->
            ConfederationStatementFixture.acceptance(key, proposal, adminsByGroup[i + 1].map(::npub), createdAt = now - 5)
        }
        val people = adminsByGroup.flatten().distinct()
        val profileEntries = profileEntriesFor(people)
        val sealCache = mutableMapOf<Pair<HexKey, HexKey>, Event>()
        people.map(::secret).forEach { key ->
            val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
            val device = Device(key, db)
            devices[device.person] = device
            val statements = statementsFor(device).map { (by, rumor) ->
                val seal = sealCache.getOrPut(npub(by) to rumor.id) { ConfederationStatementFixture.seal(by, rumor) }
                rumor to seal
            }
            db.withWriteTransaction {
                profileEntries.forEach { (event, profile) ->
                    db.nostrEventDao().upsert(event)
                    db.profileDao().upsert(profile)
                }
                statements.forEach { (rumor, seal) ->
                    ConfederationManager.recordStatement(db, rumor, seal, null)
                }
            }
        }
        withGroupRooms(withoutInbox)
    }

    fun everyStatement(): List<Pair<PrivateKey, Event>> = listOf(groupKeys[0] to proposal) + groupKeys.drop(1).zip(acceptances)

    private fun profileEntriesFor(people: List<Int>): List<Pair<NostrEvent, Profile>> =
        (people.map(::npub).map { it to it.take(6) } + groups.mapIndexed { i, group -> group to names[i] }).map { (key, name) ->
            val eventId = Crypto.sha256(key.encodeToByteArray()).toHex()
            NostrEvent(id = eventId, pubKey = key, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)) to
                Profile(publicKey = key, nostrEventId = eventId, displayName = name, createdAt = Instant.fromEpochSeconds(1_790_000_000))
        }

    /** The ceremony and anything else in the groups' rooms and inboxes, until nothing moves: [pumpGroups] at now. */
    suspend fun pump() = pumpGroups()

    /** Every device but [except] joins: what each admin is offered, nobody opening it first. */
    suspend fun joinAll(except: Set<HexKey> = emptySet()) {
        devices.values.filter { it.person !in except }.forEach { join(it) }
    }

    suspend fun join(device: Device): ConfederationCeremony =
        ConfederationRitualManager.join(device.db, proposalId, device.person, device.nsec)

    /** Each device's latest ceremony for the proposal, or null where its owner never joined. */
    suspend fun ceremonies(): Map<HexKey, ConfederationCeremony?> =
        devices.values.associate { it.person to it.db.confederationCeremonyDao().getLatestForProposal(proposalId) }

    // ---- the groups' own rooms and inboxes (docs/confederation-room-removal.md) -----------------

    /** Each group's inbox secret, the same on every one of its admins' devices, as its inbox ceremony leaves it. */
    val inboxSecrets: List<PrivateKey> = groupKeys.indices.map { i -> PrivateKey(ByteArray(32).also { it[0] = (tagByte + 1).toByte(); it[1] = 0x1b; it[31] = (i + 1).toByte() }) }

    fun inboxKey(group: Int): HexKey = InboxWire.publicKeyOf(inboxSecrets[group].value.toByteArray())

    /** People a group has demoted since formation: still members of its room, no longer its admins. */
    val demoted = mutableMapOf<Int, Set<Int>>()

    /** People a group has removed since formation: in neither its room nor its admins. */
    val removed = mutableMapOf<Int, Set<Int>>()

    fun members(group: Int): List<Int> = adminsByGroup[group] - removed[group].orEmpty()

    fun admins(group: Int): List<Int> = members(group) - demoted[group].orEmpty()

    /** The group a device's person is in, by index, as [members] has it now. */
    fun groupsOf(device: Device): List<Int> = groups.indices.filter { i -> members(i).any { npub(it) == device.person } }

    /**
     * Every group's own room on each of its members' devices, its inbox key on each of its admins', and
     * every group's signed 10044 on every device, as the profile sync would bring them. Call again after
     * changing [demoted] or [removed]: a removed member's device loses the room, a demoted one the key.
     */
    suspend fun withGroupRooms(withoutInbox: Set<Int> = emptySet()) {
        val adminSets = groups.indices.map { i -> admins(i).map(::npub).toSet() }
        val memberSets = groups.indices.map { i -> members(i).map(::npub).toSet() }
        val inboxSecretsHex = inboxSecrets.map { it.value.toByteArray().toHex() }
        RoomAdmins.override = { id -> groups.indexOf(id).takeIf { it >= 0 }?.let { i -> RoomAdmins(adminSets[i], governed = false) } }
        RoomMembers.override = { id -> groups.indexOf(id).takeIf { it >= 0 }?.let { i -> memberSets[i] } }
        val announcements = groups.indices.map { i ->
            val template = InboxAnnouncement.keyTemplate(inboxKey(i), 1_790_000_000)
            NostrSignerSync(KeyPair(groupKeys[i].value.toByteArray())).sign<Event>(template.createdAt, template.kind, template.tags, template.content)
        }
        devices.values.forEach { device ->
            device.db.withWriteTransaction {
                groups.forEachIndexed { i, group ->
                    val announcement = announcements[i]
                    if (i !in withoutInbox) device.db.nostrEventDao().upsert(
                        NostrEvent(
                            id = announcement.id, pubKey = announcement.pubKey, kind = announcement.kind, tags = announcement.tags,
                            content = announcement.content, sig = announcement.sig, createdAt = Instant.fromEpochSeconds(announcement.createdAt),
                        )
                    )
                    val member = device.person in memberSets[i]
                    if (!member) {
                        device.db.chatRoomDao().findChatRoomById(group)?.let { device.db.chatRoomDao().delete(it.chatRoom) }
                        return@forEachIndexed
                    }
                    if (device.db.chatRoomDao().findChatRoomById(group) == null) {
                        device.db.chatRoomDao().upsert(ChatRoom(id = group, userPublicKey = device.person, subject = names[i], description = null, mlsGroupState = "00"))
                    }
                    if (i !in withoutInbox) device.db.groupSignedEventDao().record(GroupSignedEvent.fromEvent(announcement, chatRoomId = group))
                    val admin = device.person in adminSets[i]
                    device.db.inboxKeyDao().upsertKey(
                        InboxKey(
                            chatRoomId = group, userPublicKey = device.person, generation = 1, publicKey = inboxKey(i),
                            secretKey = if (admin) inboxSecretsHex[i] else null,
                            recoveryData = null, ceremonyId = "fixture-$i", state = InboxKeyState.ANNOUNCED,
                        )
                    )
                }
            }
        }
    }

    /** The signed events an envelope's content carries, of either scope. */
    fun carriedIn(content: String): List<Event> = ConfederationRitualEvents.decodeCarried(content).orEmpty()

    /** The signed events a wrap to one of the groups' inboxes carries, opened with the fixture's inbox secrets. */
    fun carriedIn(wrap: Event): List<Event> {
        val secrets = inboxSecrets.map { it.value.toByteArray() }
        val (index, seal) = InboxWrap.open(wrap, secrets) ?: return emptyList()
        val rumor = InboxSeal.open(seal, secrets[index])?.rumor ?: return emptyList()
        return if (rumor.kind in ENVELOPES) carriedIn(rumor.content) else emptyList()
    }

    /**
     * Until nothing moves: each group's room between its members' devices, every admin's turn at
     * carrying at [at], and every wrap owed to an inbox to every device -- the confederation's signing
     * and, since docs/confederation-dkg-inboxes.md Phase 4, its key ceremony. [hold] keeps back an
     * envelope or a wrap carrying any event it names; [away] devices neither send nor receive.
     * Lifted from `ConfederationSigningJvmTest`, which calls it unchanged.
     */
    suspend fun pumpGroups(
        at: Instant? = null,
        away: Set<Device> = emptySet(),
        hold: ((Event) -> Boolean)? = null,
        /** Devices that take part but never take a turn at carrying: an admin whose app is not running its sweep. */
        noCarry: Set<Device> = emptySet(),
    ) {
        val online = devices.values.filter { it !in away }
        val groupsByDevice = online.associateWith { d -> groupsOf(d).map { groups[it] } }
        val recipientGroupByKey = buildMap {
            groups.forEachIndexed { idx, group ->
                put(group.lowercase(), idx)
                put(inboxKey(idx).lowercase(), idx)
            }
        }
        val groupOnlineDevices = groups.indices.map { idx ->
            val groupPeople = adminsByGroup[idx].map(::npub).toSet()
            online.filter { it.person in groupPeople }
        }
        var moved = true
        while (moved) {
            moved = false
            for (from in online) for (group in groupsByDevice.getValue(from)) {
                from.db.marmotInnerEventDao().getByChatRoomAndKinds(group, ENVELOPES.toList())
                    .filter { it.publicKey == from.person }.sortedWith(compareBy({ it.createdAt }, { it.id }))
                    .forEach { q ->
                        if (hold != null && carriedIn(q.content).any(hold)) return@forEach
                        val deliveryKey = group + q.id
                        online.filter { it !== from && deliveryKey !in it.received }.forEach { to ->
                            val room = to.db.chatRoomDao().findChatRoomById(group) ?: return@forEach
                            if (!to.received.add(deliveryKey)) return@forEach
                            moved = true
                            to.db.marmotInnerEventDao().upsert(q)
                            val envelope = Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, "")
                            if (q.kind == ConfederationRitualEvents.CARRIED) ConfederationRitualManager.processFromRoom(to.db, room, envelope, to.person, to.nsec)
                            else ConfederationSigningManager.process(to.db, room, envelope, to.person, to.nsec)
                        }
                    }
            }
            online.filter { it !in noCarry }.forEach { d -> if (ConfederationBridge.sweep(d.db, d.person, d.nsec, at ?: Clock.System.now()) > 0) moved = true }
            online.forEach { from ->
                from.db.groupInboxDao().observeUnpublished().first().forEach { owed ->
                    val wrap = Event.fromJson(owed.eventJson)
                    if (hold != null && carriedIn(wrap).any(hold)) return@forEach
                    val recipients = InboxWrap.recipientOf(wrap)?.lowercase()
                        ?.let { recipientGroupByKey[it] }
                        ?.let { groupOnlineDevices[it] }
                        ?: online
                    recipients.forEach { to -> GroupInboxManager.receive(to.db, wrap, to.person, to.nsec) }
                    from.db.groupInboxDao().markPublished(owed.eventId, Clock.System.now())
                    moved = true
                }
            }
        }
    }

    fun close() {
        RoomAdmins.override = null
        RoomMembers.override = null
        devices.values.forEach { it.db.close() }
    }
}
