package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.AggregatedNonce
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.IndividualNonce
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import fr.acinq.bitcoin.crypto.frost.Session
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.fail
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.ui.view.state.ProposalListUIState
import mobi.giza.compose.ui.view.state.ProposalState

/**
 * A FROST group whose members are never online together: seven devices by
 * default, each with its own database and share, behind a relay that holds
 * what it is given. The harness for `FrostSigningRoundRobinJvmTest` and its
 * variants -- see docs/frost-round-robin-regression.md.
 *
 * [visit] is the only way any device does anything. It refuses to start while
 * somebody else is online, and checks on the way out that nobody offline moved.
 * That is the regression's one rule, held by the harness rather than by each
 * test remembering it.
 *
 * MLS is not run. The transport is the Marmot room's inner events, which is what
 * `FrostSigningManager.broadcast` writes for a room with an MLS state.
 *
 * @param signerIdOf each member's FROST id, in roster order. The ids follow the
 *   bytewise sort of the ceremony's host keys, so the host keys are made to sort
 *   this way. By default the roster order is the id order.
 * @param initialQueryLimit the most stored events the relay hands a device when
 *   it comes online, newest first, as the long-running sync asks for a group
 *   chunk's backlog (docs/long-running-sync.md). Null hands it everything it has
 *   not seen.
 */
internal class OneOnlineGroup(
    val participants: Int = 7,
    val threshold: Int = 4,
    val names: List<String> = listOf("Alice", "Bob", "Carol", "Dave", "Erin", "Frank", "Grace"),
    val signerIdOf: List<Int> = (0 until participants).toList(),
    val initialQueryLimit: Int? = null,
) {
    /** Stands in for a completed ceremony; the tests are about what happens after one. */
    val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(
        thresholdSecretKey = PrivateKey(
            ByteVector32("4f07000000000000000000000000000000000000000000000000000000000047")
        ),
        nParticipants = participants,
        threshold = threshold
    )

    val thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex()

    /** The admin room: the group's key walked to the admin path, which is its id. */
    val roomId = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)

    private val ceremonyId = "ceremony".padEnd(64, '0')

    /** The members' nostr keys, in roster order. */
    val members = (1..participants).map { "a$it".repeat(32) }

    /** Host keys made to sort in FROST id order, so each member gets the id [signerIdOf] names. */
    private val hostKeys = signerIdOf.map { "2$it".padEnd(66, '0') }

    val devices = mutableListOf<Device>()
    val relay = Relay()
    val ledger = mutableListOf<Visit>()

    /** Which proposal an event is, by its id -- the same on every device. */
    private val labelOfEvent = mutableMapOf<HexKey, Int>()

    operator fun get(index: Int): Device = devices[index]

    fun signerIdOf(member: HexKey): Int = signerIdOf[members.indexOf(member)]

    fun close() = devices.forEach { it.db.close() }

    // ---- Devices -----------------------------------------------------------

    /**
     * One member's device: their own database, their own share, their own view
     * of the room. Nothing passes between two of these except through [relay].
     */
    inner class Device(
        val index: Int,
        val db: GizaDatabase,
        val room: LocalChatRoom
    ) {
        val name: String get() = names[index]
        val publicKey: HexKey get() = members[index]
        val signerId: Int get() = signerIdOf[index]

        override fun toString() = name
    }

    suspend fun open() {
        repeat(participants) { devices += device(it) }
    }

    private suspend fun device(index: Int): Device {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

        // Profile hangs off a nostr event, and a room off a profile. Neither is
        // anything these tests are about; they are the foreign keys in the way.
        members.forEach { member ->
            val nostrEventId = "e$member".take(64)
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = nostrEventId,
                    pubKey = member,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128)
                )
            )
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = nostrEventId))
        }

        // Not a real saved group -- nothing here runs MLS -- but a state that is
        // not null is the reading `broadcast` makes to put a signing message on
        // the room's inner events rather than in gift wraps.
        val chatRoom = ChatRoom(
            id = roomId,
            userPublicKey = members[index],
            subject = "#Ekklesia",
            description = SharedKeyDerivation.describe("Admins of the group."),
            mlsGroupState = "00"
        )
        db.chatRoomDao().upsert(chatRoom)

        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = roomId,
                coordinatorPublicKey = members.first(),
                userPublicKey = members[index],
                threshold = threshold,
                participantCount = participants,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeys[index],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPublicKey,
                secretShare = keyMaterial.secretShares[signerIdOf[index]].value.toHex(),
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() }
            )
        )

        members.forEachIndexed { memberIndex, member ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = ceremonyId,
                    userPublicKey = members[index],
                    participantPublicKey = member,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = hostKeys[memberIndex]
                )
            )
        }

        val localChatRoom = db.chatRoomDao().findChatRoomById(roomId) ?: LocalChatRoom(chatRoom = chatRoom)

        return Device(index, db, localChatRoom)
    }

    // ---- The relay ---------------------------------------------------------

    /** One protocol message as the relay holds it. */
    data class Queued(
        val id: HexKey,
        val publicKey: HexKey,
        val kind: Int,
        val tags: Array<Array<String>>,
        val content: String,
        val createdAt: Instant,
    ) {
        val sessionId: String? get() = FrostSigningEvents.parseSessionId(tags)

        fun toEvent(): Event = Event(
            id = id,
            pubKey = publicKey,
            createdAt = createdAt.epochSeconds,
            kind = kind,
            tags = tags,
            content = content,
            sig = ""
        )
    }

    /**
     * Holds everything it is given, in the order it was given. It reorders
     * nothing; with an [initialQueryLimit] it hands a device coming online only
     * the newest that many, and whatever is older than that and unseen is never
     * delivered at all -- which is what a `limit` with no `since` does.
     */
    inner class Relay {
        val log = mutableListOf<Queued>()
        val ids = mutableSetOf<HexKey>()
        private val seen = mutableMapOf<HexKey, MutableSet<HexKey>>()

        /** The one device allowed near the wire, or null between visits. */
        var online: Device? = null

        fun unread(device: Device): List<Queued> {
            val seenHere = seen.getOrPut(device.publicKey) { mutableSetOf() }
            val window = initialQueryLimit?.let { log.takeLast(it) } ?: log

            return window.filter { it.publicKey != device.publicKey && seenHere.add(it.id) }
        }

        fun publish(queued: Queued) {
            if (ids.add(queued.id)) log += queued
        }
    }

    /** Every protocol row this device has queued, oldest first, protocol order within a second. */
    suspend fun outbox(device: Device): List<Queued> = device.db.marmotInnerEventDao()
        .getByChatRoomAndKinds(chatRoomId = roomId, kinds = FrostSigningEvents.ALL.toList())
        .filter { it.publicKey == device.publicKey }
        .map { Queued(it.id, it.publicKey, it.kind, it.tags, it.content, it.createdAt) }
        .sortedWith(compareBy({ it.createdAt }, { it.kind }))

    /** What this device has queued that the relay has not been given yet. */
    private suspend fun unpublished(device: Device): List<Queued> =
        outbox(device).filterNot { it.id in relay.ids }

    /**
     * What an offline device must not change: what it has queued, and where each
     * of its sessions stands.
     */
    private suspend fun fingerprint(device: Device): List<String> =
        outbox(device).map { it.id } +
            device.db.frostSigningSessionDao().getSessionsForChatRoom(roomId, device.publicKey)
                .sortedBy { it.id }
                .map { "${it.id}:${it.stage}:${it.signerIds}:${it.signApprovedAt != null}" }

    // ---- A visit -----------------------------------------------------------

    /** What one visit did, for the ledger and the oracle. */
    data class Visit(
        val number: Int,
        val who: String,
        val delivered: Int,
        /** Published by catching up and opening the room, before any tap. */
        val onArrival: Map<Kind, Int>,
        /** Everything the visit published, arrival included. */
        val published: Map<Kind, Int>,
        val approved: List<Int>,
    ) {
        override fun toString() =
            "V$number $who: delivered $delivered, published ${published.toSortedMap()} " +
                "(on arrival ${onArrival.toSortedMap()}), approved ${approved.size}"
    }

    /**
     * One member coming online, catching up, doing [act], and going offline.
     *
     * @param storeOnly messages filed on arrival but never dispatched, as a
     *   device killed between the two would leave them.
     * @param deliver the order the relay hands the backlog over in. Publish order
     *   by default; a real relay makes no promise, and hands one back newest first.
     */
    suspend fun visit(
        device: Device,
        storeOnly: (Queued) -> Boolean = { false },
        deliver: (List<Queued>) -> List<Queued> = { it },
        act: suspend () -> List<Int> = { emptyList() }
    ): Visit {
        relay.online?.let { fail("${device.name} came online while ${it.name} still was") }

        val others = devices.filter { it !== device }
        val before = others.associateWith { fingerprint(it) }

        relay.online = device

        // Catching up. Stored before it is dispatched, as the real inbound path
        // does, which is what lets a message that arrives before its proposal be
        // replayed afterwards rather than lost.
        val unread = deliver(relay.unread(device))
        unread.forEach { queued ->
            device.db.marmotInnerEventDao().upsert(
                MarmotInnerEvent(
                    id = queued.id,
                    publicKey = queued.publicKey,
                    kind = queued.kind,
                    createdAt = queued.createdAt,
                    tags = queued.tags,
                    content = queued.content,
                    chatRoomId = roomId
                )
            )
            if (storeOnly(queued)) return@forEach

            asOnline(device) {
                FrostSigningManager.processSigningPayload(
                    database = device.db,
                    localChatRoom = device.room,
                    innerEvent = queued.toEvent(),
                    userPublicKey = device.publicKey
                )
            }
        }

        // Opening the room, as `ChatMessageListViewModel.initiate` does. It takes
        // answered sessions as far as their stored state allows -- which, with
        // nothing killed mid-step, is exactly as far as catching up already did.
        // With something killed, it is where the rest goes out.
        val caughtUp = unpublished(device).map { it.id }
        asOnline(device) { FrostSigningManager.resumeAnswered(device.db, device.room, device.publicKey) }
        if (unread.none(storeOnly)) {
            assertEquals(
                caughtUp,
                unpublished(device).map { it.id },
                "${device.name}: opening the room published something catching up had not"
            )
        }
        val onArrival = unpublished(device).groupingBy { it.kind }.eachCount()

        val approved = act()

        // The exit gate: a visit is over only once everything it queued is on
        // the relay. A message left behind would go out on the next visit and
        // shift every count after it by a lap.
        val published = unpublished(device)
        published.forEach(relay::publish)
        assertEquals(emptyList(), unpublished(device).map { it.id }, "${device.name} left with messages unsent")

        relay.online = null

        others.forEach { other ->
            assertEquals(before[other], fingerprint(other), "${other.name} moved while offline")
        }

        return Visit(
            number = ledger.size,
            who = device.name,
            delivered = unread.size,
            onArrival = onArrival,
            published = published.groupingBy { it.kind }.eachCount(),
            approved = approved
        ).also { ledger += it }
    }

    /** Runs [block] on [device], which has to be the one online. */
    suspend fun <T> asOnline(device: Device, block: suspend () -> T): T {
        check(relay.online === device) {
            "${device.name} acted while ${relay.online?.name ?: "nobody"} was online"
        }
        return block()
    }

    /** The ledger, for a failure message: a long schedule fails at some visit, and this says which. */
    fun ledgerText(): String = ledger.joinToString("\n")

    // ---- Proposing ---------------------------------------------------------

    /**
     * A dialect per label, each its own one-event session, proposed by [device]
     * in label order. Distinct names, languages and timestamps, so every event id
     * differs and every label can be read back off any device.
     */
    suspend fun proposeEach(device: Device, labels: IntRange): List<FrostSigningSession> = labels.map { n ->
        val template = dialect(n)
        val session = asOnline(device) {
            FrostSigningManager.proposeSigning(
                database = device.db,
                localChatRoom = device.room,
                userPublicKey = device.publicKey,
                kind = template.kind,
                tags = template.tags,
                content = template.content,
                createdAt = template.createdAt
            )
        }
        device.db.frostSigningSessionDao().getItems(session.id, device.publicKey).forEach { labelOfEvent[it.eventId] = n }
        session
    }

    /** The same dialects, as one batch session per range. */
    suspend fun proposeBatches(device: Device, batches: List<IntRange>): List<FrostSigningSession> =
        batches.map { labels ->
            val session = asOnline(device) {
                FrostSigningManager.proposeSigningBatch(
                    database = device.db,
                    localChatRoom = device.room,
                    userPublicKey = device.publicKey,
                    events = labels.map(::dialect)
                )
            }
            device.db.frostSigningSessionDao().getItems(session.id, device.publicKey).forEachIndexed { index, item ->
                labelOfEvent[item.eventId] = labels.first + index
            }
            session
        }

    /**
     * A text note per label. Curare proposed dialects, a nip30303 kind Giza no longer has; any kind
     * the group signs serves, because labels are read back by event id. A kind:1 with words in it is
     * one GroupStatementRefusal lets through.
     */
    private fun dialect(n: Int): EventTemplate<Event> {
        val label = n.toString().padStart(2, '0')
        return EventTemplate(
            createdAt = 1_760_000_000L + n,
            kind = 1,
            tags = emptyArray(),
            content = "Regression $label",
        )
    }

    // ---- What a member sees, and does -------------------------------------

    suspend fun sessions(device: Device) =
        device.db.frostSigningSessionDao().getSessionsForChatRoom(roomId, device.publicKey)

    /** The labels a session signs, in item order. */
    suspend fun labelsOf(device: Device, session: FrostSigningSession): List<Int> =
        device.db.frostSigningSessionDao().getItems(session.id, device.publicKey).map { item ->
            assertNotNull(labelOfEvent[item.eventId], "${device.name} holds a session nobody proposed")
        }

    /** A session's label: its first event's, which is what a list row is named after. */
    suspend fun labelOf(device: Device, session: FrostSigningSession): Int = labelsOf(device, session).first()

    suspend fun sessionFor(device: Device, label: Int): FrostSigningSession =
        sessions(device).first { labelOf(device, it) == label }

    /**
     * The rows of the room's proposal list, by label, as `ProposalListViewModel`
     * builds them: the same `isAwaitingApproval` and the same tally query, read
     * through the same `state` and `progress` -- so a filter here cannot count
     * what the screen would not.
     */
    suspend fun board(device: Device): Map<Int, ProposalListUIState.Proposal> {
        val tallies = device.db.frostSigningSessionDao()
            .observeSignerTalliesForChatRoom(
                chatRoomId = roomId,
                userPublicKey = device.publicKey,
                kinds = listOf(FrostSigningEvents.NONCE, FrostSigningEvents.PARTIAL_SIGNATURE),
                hostKeyKind = DkgRitualEvents.HOST_KEY
            )
            .first()
            .groupBy { it.sessionId }

        return sessions(device).associate { session ->
            val items = device.db.frostSigningSessionDao().getItems(session.id, device.publicKey)
            fun counted(kind: Kind) =
                tallies[session.id].orEmpty().firstOrNull { it.kind == kind }?.members ?: 0

            labelOf(device, session) to ProposalListUIState.Proposal(
                session = session,
                proposerName = names[0],
                awaitsYou = FrostSigningManager.isAwaitingApproval(session, items),
                noncesOffered = counted(FrostSigningEvents.NONCE),
                partialSignatures = counted(FrostSigningEvents.PARTIAL_SIGNATURE)
            )
        }
    }

    /** The labels under *Needs you*, newest first, as the list orders them. */
    suspend fun needsYou(device: Device): List<Int> =
        board(device).filterValues { it.state == ProposalState.NEEDS_YOU }.keys.sortedDescending()

    /**
     * "Ready to sign" on the first [count] rows under *Needs you*.
     *
     * Taken by label rather than by the list's own order. The list is the same on
     * every device (`ProposalListOrderJvmTest`), but fifty proposals made in one
     * loop share a second, and the id that breaks the tie is not the label order
     * the regression's batches are written in.
     */
    suspend fun readyToSign(device: Device, count: Int = 20, skip: Set<Int> = emptySet()): List<Int> {
        val batch = needsYou(device).filterNot { it in skip }.take(count)

        batch.forEach { label ->
            val session = sessionFor(device, label)
            asOnline(device) { FrostSigningManager.approve(device.db, device.room, session.id, device.publicKey) }
        }

        return batch
    }

    /** "Don't sign" on one row. */
    suspend fun decline(device: Device, label: Int) {
        val session = sessionFor(device, label)
        asOnline(device) { FrostSigningManager.decline(device.db, device.room, session.id, device.publicKey) }
    }

    /** The proposer's *Ask again* on one row; whether anything went out. */
    suspend fun askAgain(device: Device, label: Int): Boolean {
        val session = sessionFor(device, label)
        return asOnline(device) { FrostSigningManager.resend(device.db, device.room, session.id, device.publicKey) }
    }

    // ---- Reading the finished wire -----------------------------------------

    /** Nonces [coordinator] holds from members the session's signer set then left out. */
    suspend fun unusedNonces(coordinator: Device): Int = sessions(coordinator).sumOf { session ->
        val chosen = session.signerIdList() ?: return@sumOf 0
        coordinator.db.frostSigningSessionDao().getMessagesByKind(session.id, coordinator.publicKey, FrostSigningEvents.NONCE)
            .count { signerIdOf(it.signerPublicKey) !in chosen }
    }

    /**
     * Whether a partial signature on the wire is its sender's part of the
     * signature over *its own* session's events, checked against that session's
     * aggregates and the nonces its sender published, as [coordinator] holds
     * them. A part signed for the wrong proposal would pass any count.
     */
    suspend fun isPartFor(coordinator: Device, queued: Queued): Boolean {
        val sessionId = assertNotNull(queued.sessionId)
        val session = assertNotNull(coordinator.db.frostSigningSessionDao().getSessionById(sessionId, coordinator.publicKey))
        val items = coordinator.db.frostSigningSessionDao().getItems(sessionId, coordinator.publicKey)
        val signerIds = assertNotNull(session.signerIdList())
        val signerId = signerIdOf(queued.publicKey)

        val theirNonces = assertNotNull(
            coordinator.db.frostSigningSessionDao().getMessage(sessionId, coordinator.publicKey, FrostSigningEvents.NONCE, queued.publicKey)
        ).payload.split(",")
        val parts = queued.content.split(",")
        val tweakCache = SharedKeyDerivation.derive(thresholdPublicKey, session.pathIndices()).cache

        return items.indices.all { index ->
            val item = items[index]
            val signing = Session.create(
                aggregatedNonce = AggregatedNonce(assertNotNull(item.aggregatedNonce).hexToByteArray()),
                signerIds = signerIds.map { it.toUInt() },
                signerPublicShares = signerIds.map { keyMaterial.publicShares[it] },
                nParticipants = participants,
                threshold = threshold,
                tweakCache = tweakCache,
                message = ByteVector(item.eventId.hexToByteArray())
            )

            // `signerIndex` is the signer's place in the set, not their FROST id.
            // The two agree only while the set is 0..t-1.
            signing.verify(
                partialSig = ByteVector32(parts[index]),
                publicNonce = IndividualNonce(theirNonces[index].hexToByteArray()),
                publicShare = keyMaterial.publicShares[signerId],
                signerIndex = signerIds.indexOf(signerId)
            )
        }
    }
}
