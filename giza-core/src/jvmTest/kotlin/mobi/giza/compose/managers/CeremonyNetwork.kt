package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.crypto.curve25519.Ed25519
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip01Groups.MarmotGroupData
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.random.Random
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents

/**
 * Several devices running one key ceremony, and the signing sessions after it, with
 * the relay played by a loop.
 *
 * Each member has a database of their own, as on a phone, and nothing is shared
 * between them but the ceremony's messages. The ritual queues what a device sends
 * in its room's outbound store -- gift-wrap payloads in a NIP-17 room, inner
 * events in a Marmot one -- and [deliver] reads those back out and hands each to
 * every other device the way the inbound path does: stored first, in the store
 * `replayStoredMessages` reads, and then fed to `processRitualPayload`.
 *
 * What it does not do is encrypt. The transports are tested elsewhere; what this
 * is for is the ritual itself, run with real ChillDKG from a proposal to a key,
 * which no other test does. [GroupFixtures] gets its key material from a trusted
 * dealer.
 */
class CeremonyNetwork private constructor(
    val transport: Transport,
    val roomId: String,
    val devices: List<Device>,
) : AutoCloseable {

    enum class Transport { NIP17, MARMOT }

    /**
     * One member, signed in on a database. Two members may be signed in on the same
     * one -- two profiles on one phone (docs/two-profiles-in-one-group.md) -- in which
     * case each is still a participant of its own and [db] is shared between them.
     */
    class Device(
        val keys: KeyPair,
        val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()),
    ) {
        val publicKey: HexKey = keys.pubKey.toHexKey()
        val privateKey: ByteArray get() = keys.privKey!!

        /**
         * What the app hands the ritual as `nostrPrivateKey`: the identity's host-key seed. The
         * profile's own secret unless it is a remote signer, or a local identity that kept one.
         */
        var hostKeySeed: ByteArray = keys.privKey!!

        override fun toString() = publicKey.take(8)
    }

    /** Which messages each device has already been handed, by device and event id. */
    private val delivered = mutableSetOf<Pair<HexKey, HexKey>>()

    /**
     * What the relay does to a message on its way to one receiver: the identity by
     * default. A test standing in for a dishonest sender rewrites it here, which is
     * the same as the sender having written it that way -- nothing on the path
     * checks a rumor's id against its content.
     */
    var tamper: (sender: Device, receiver: Device, event: Event) -> Event = { _, _, event -> event }

    /** Everything [device] has queued for its room, of [kind]. */
    suspend fun sent(device: Device, kind: Int): List<Event> =
        outboundOf(device).filter { it.kind == kind }

    val coordinator: Device get() = devices.first()

    /** The device's own copy of the room, read fresh: the ritual rewrites it. */
    suspend fun room(device: Device): LocalChatRoom =
        checkNotNull(device.db.chatRoomDao().findChatRoomById(roomId)) {
            "$device has no room $roomId"
        }

    /** The ceremony as this member has it, or null if it never recorded one. */
    suspend fun session(device: Device, sessionId: String): DkgSession? =
        device.db.dkgSessionDao().getSessionById(sessionId, device.publicKey)

    suspend fun pendingApproval(device: Device, sessionId: String): DkgApprovalStep? =
        session(device, sessionId)?.let { ChillDkgRitualManager.pendingApproval(device.db, it) }

    suspend fun propose(
        threshold: Int,
        participants: Set<HexKey>? = null,
        parentChatRoomId: HexKey? = null,
        subject: String? = null,
        /** Who opens it. Any member can; the first device is only the default. */
        from: Device = coordinator,
    ): DkgSession = ChillDkgRitualManager.proposeRitual(
        database = from.db,
        localChatRoom = room(from),
        userPublicKey = from.publicKey,
        nostrPrivateKey = from.hostKeySeed,
        threshold = threshold,
        parentChatRoomId = parentChatRoomId,
        participantPublicKeys = participants,
        subject = subject,
    )

    suspend fun approve(device: Device, sessionId: String, step: DkgApprovalStep) =
        ChillDkgRitualManager.approve(
            database = device.db,
            localChatRoom = room(device),
            sessionId = sessionId,
            userPublicKey = device.publicKey,
            step = step,
            nostrPrivateKey = device.hostKeySeed,
        )

    /** What the app does once per activation; see `ChillDkgRitualManager.resumeRunning`. */
    suspend fun resume(device: Device): Int =
        ChillDkgRitualManager.resumeRunning(device.db, device.publicKey, device.hostKeySeed)

    /**
     * Hands every message queued so far to every device that has not had it.
     * Returns how many handings there were, so a caller can tell a quiet network.
     *
     * [random], when given, shuffles each pass: relays hand events back in no
     * particular order, and a round-1 message beating its proposal is a case the
     * ritual is written for.
     */
    suspend fun deliver(random: Random? = null): Int {
        val outbound = devices.flatMap { sender ->
            outboundOf(sender).map { event -> sender to event }
        }

        val handings = outbound.flatMap { (sender, event) ->
            devices
                .filter { it !== sender }
                .filter { (it.publicKey to event.id) !in delivered }
                .map { receiver -> Triple(sender, receiver, event) }
        }.let { if (random != null) it.shuffled(random) else it }

        handings.forEach { (sender, receiver, sent) ->
            delivered += receiver.publicKey to sent.id
            val event = tamper(sender, receiver, sent)

            store(receiver, event)
            if (event.kind in DkgRitualEvents.ALL) {
                ChillDkgRitualManager.processRitualPayload(
                    database = receiver.db,
                    localChatRoom = room(receiver),
                    innerEvent = event,
                    userPublicKey = receiver.publicKey,
                    nostrPrivateKey = receiver.hostKeySeed,
                )
            } else {
                FrostSigningManager.processSigningPayload(
                    database = receiver.db,
                    localChatRoom = room(receiver),
                    innerEvent = event,
                    userPublicKey = receiver.publicKey,
                )
            }
        }

        return handings.size
    }

    /** Delivers until a pass moves nothing. */
    suspend fun deliverUntilQuiet(random: Random? = null) {
        repeat(MAX_PASSES) {
            if (deliver(random) == 0) return
        }
        error("The network was still busy after $MAX_PASSES passes")
    }

    /** What [sender] has queued for its room, as the rumors the others receive. */
    private suspend fun outboundOf(sender: Device): List<Event> {
        // The ceremony's own messages, and the signing sessions that follow it --
        // the key state the group signs once it has a key.
        val kinds = (DkgRitualEvents.ALL + FrostSigningEvents.ALL).toList()

        return when (transport) {
            Transport.NIP17 -> sender.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(roomId, kinds)
                .filter { it.publicKey == sender.publicKey }
                .map { Event(it.id, it.publicKey, it.createdAt.epochSeconds, it.kind, it.tags, it.content, "") }

            Transport.MARMOT -> sender.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(roomId, kinds)
                .filter { it.publicKey == sender.publicKey }
                .map { Event(it.id, it.publicKey, it.createdAt.epochSeconds, it.kind, it.tags, it.content, "") }
        }
    }

    /** Stores [event] the way the inbound path does before it dispatches on kind. */
    private suspend fun store(receiver: Device, event: Event) {
        val createdAt = kotlin.time.Instant.fromEpochSeconds(event.createdAt)

        when (transport) {
            Transport.NIP17 -> receiver.db.giftWrapPayloadDao().upsert(
                GiftWrapPayload(
                    id = event.id,
                    publicKey = event.pubKey,
                    chatRoomId = roomId,
                    kind = event.kind,
                    tags = event.tags,
                    content = event.content,
                    createdAt = createdAt,
                )
            )

            Transport.MARMOT -> receiver.db.marmotInnerEventDao().upsert(
                MarmotInnerEvent(
                    id = event.id,
                    publicKey = event.pubKey,
                    kind = event.kind,
                    createdAt = createdAt,
                    tags = event.tags,
                    content = event.content,
                    chatRoomId = roomId,
                )
            )
        }
    }

    override fun close() = devices.map { it.db }.distinct().forEach { it.close() }

    companion object {
        private const val MAX_PASSES = 50

        /**
         * A NIP-17 group of [size] members, the first of whom will open the
         * ceremony. The room's id is derived from its members, so every device
         * standing up its own copy lands on the same one.
         */
        suspend fun nip17(
            size: Int,
            subject: String = "Robust group",
            /**
             * How many of the members, from the first, are profiles signed in on one
             * phone and so share a database. One means every member has a phone of
             * their own.
             */
            onOneDevice: Int = 1,
        ): CeremonyNetwork {
            require(onOneDevice in 1..size)
            val shared = if (onOneDevice > 1) getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()) else null
            val devices = List(size) { index ->
                if (shared != null && index < onOneDevice) Device(KeyPair(), shared) else Device(KeyPair())
            }
            val everyone = devices.map { it.publicKey }

            val rooms = devices.map { device ->
                everyone.forEach { seedProfile(device.db, it) }
                checkNotNull(
                    device.db.nostrNip17Dao().createNip17ChatRoom(
                        userPublicKey = device.publicKey,
                        participantPublicKeys = everyone - device.publicKey,
                        subject = subject,
                    )
                ) { "createNip17ChatRoom returned null on $device" }
            }

            val roomId = rooms.map { it.chatRoom.id }.distinct().single()
            return CeremonyNetwork(Transport.NIP17, roomId, devices)
        }

        /**
         * A Marmot room of [size] members with id [roomId], standing in for the
         * parent a subgroup's ceremony runs in. The MLS group is real but not
         * joint, as in `SubgroupCeremonyInParentRoomTest`: messages are handed
         * across directly rather than encrypted between trees.
         */
        suspend fun marmot(size: Int, roomId: String, subject: String = "Ekklesia"): CeremonyNetwork {
            val devices = List(size) { Device(KeyPair()) }
            val everyone = devices.map { it.publicKey }

            devices.forEach { device ->
                everyone.forEach { seedProfile(device.db, it) }

                val metadata = MarmotGroupData(
                    nostrGroupId = roomId,
                    name = subject,
                    description = SharedKeyDerivation.describe("Admins of $subject."),
                    adminPubkeys = everyone,
                    relays = Relays.DefaultDMRelayList.map { it.url }
                )
                val mlsGroup = MlsGroup.create(
                    KeyPair().pubKey,
                    Ed25519.generateKeyPair().privateKey,
                    listOf(metadata.toExtension()),
                    policy = MarmotGroupPolicy,
                )

                device.db.chatRoomDao().upsert(
                    ChatRoom(
                        id = roomId,
                        userPublicKey = device.publicKey,
                        subject = subject,
                        description = metadata.description,
                        mlsGroupState = mlsGroup.saveState().encodeTls().toHex(),
                    )
                )
                device.db.participantDao().upsert(
                    everyone.map {
                        Participant(participantPublicKey = it, chatRoomId = roomId, relayHint = null)
                    }
                )
            }

            return CeremonyNetwork(Transport.MARMOT, roomId, devices)
        }

        private suspend fun seedProfile(database: GizaDatabase, publicKey: HexKey) {
            if (database.profileDao().getProfileByPublicKey(publicKey) != null) return

            val nostrEventId = publicKey.take(63) + "f"
            database.nostrEventDao().upsert(
                NostrEvent(
                    id = nostrEventId,
                    pubKey = publicKey,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                )
            )
            database.profileDao().upsert(
                Profile(publicKey = publicKey, userName = "member", nostrEventId = nostrEventId)
            )
        }
    }
}
