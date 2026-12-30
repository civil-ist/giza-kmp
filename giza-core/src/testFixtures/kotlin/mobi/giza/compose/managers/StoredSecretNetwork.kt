package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents

/**
 * A keyed group of [n] on as many devices, for docs/group-stored-secrets.md: every member has
 * a real nostr key, so host keys derive as the app derives them and seals open only where they
 * should; each device is its own database; nothing passes between them but the inner events
 * [pump] ferries. ShareRefreshRitualJvmTest's harness, cut down to what a stored secret uses.
 */
class StoredSecretNetwork(
    n: Int = 3,
    val t: Int = 2,
    val extraMembers: Int = 0,
    val ceremonyRoomId: HexKey? = null,
    val derivationPath: List<Long>? = null,
) {
    val keyPairs: List<KeyPair> = List(n + extraMembers) { KeyPair() }
    val members: List<HexKey> = keyPairs.map { it.pubKey.toHexKey() }

    /** The first [n] members hold the room's key; the rest are members only. */
    val holders: List<HexKey> = members.take(n)
    val hostKeys: List<HexKey> = keyPairs.map { ChillDkgRitualManager.deriveHostPublicKey(it.privKey!!).value.toHex() }
    private val holderHostKeys = hostKeys.take(n)
    val idOf: List<Int> = holderHostKeys.map { holderHostKeys.sorted().indexOf(it) }

    val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(PrivateKey(ByteVector32("5ec2e75".padEnd(64, '3'))), n, t)
    val thresholdPublicKey: HexKey = keyMaterial.thresholdPublicKey.value.toHex()
    val roomId: HexKey = SharedKeyDerivation.marmotGroupId(thresholdPublicKey, derivationPath ?: SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH)
    val ceremonyId: HexKey = "ce".repeat(32)

    inner class Device(val index: Int, val db: GizaDatabase, val room: LocalChatRoom) {
        val keyPair: KeyPair get() = keyPairs[index]
        val publicKey: HexKey get() = members[index]
        val privateKey: ByteArray get() = keyPair.privKey!!
        val received = mutableSetOf<String>()
        suspend fun secret(id: HexKey): StoredSecret? = db.storedSecretDao().getById(id)
        suspend fun secrets(): List<StoredSecret> = db.storedSecretDao().getForChatRoom(roomId)
    }

    val devices = mutableListOf<Device>()

    suspend fun device(index: Int, database: GizaDatabase? = null): Device {
        val db = database ?: getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        members.forEach { member ->
            val nostrEventId = "e$member".take(64)
            db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = member, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = nostrEventId))
        }
        val publicKey = members[index]
        val chatRoom = ChatRoom(id = roomId, userPublicKey = publicKey, subject = "Ekklesia", description = SharedKeyDerivation.describe("Admins.", derivationPath ?: SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH), mlsGroupState = "00")
        db.chatRoomDao().upsert(chatRoom)
        if (ceremonyRoomId != null && ceremonyRoomId != roomId) {
            db.chatRoomDao().upsert(ChatRoom(id = ceremonyRoomId, userPublicKey = publicKey, subject = "Pre-ceremony", description = null, mlsGroupState = null))
        }
        val holds = index < holders.size
        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = ceremonyRoomId ?: roomId,
                coordinatorPublicKey = members.first(),
                userPublicKey = publicKey,
                threshold = t,
                participantCount = holders.size,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeys[index],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPublicKey,
                secretShare = if (holds) keyMaterial.secretShares[idOf[index]].value.toHex() else null,
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
                participantPublicKeys = mobi.giza.compose.database.model.DkgSession.formatParticipants(holders.toSet()),
            )
        )
        holders.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(DkgParticipantMessage(sessionId = ceremonyId, userPublicKey = publicKey, participantPublicKey = member, kind = DkgRitualEvents.HOST_KEY, payload = hostKeys[i]))
        }
        return Device(index, db, LocalChatRoom(chatRoom = chatRoom)).also { devices += it }
    }

    suspend fun all(): List<Device> = members.indices.map { device(it) }

    fun close() = devices.forEach { it.db.close() }

    private val ferried = (StoredSecretEvents.MESSAGES + FrostSigningEvents.ALL).toList()

    suspend fun outbox(device: Device): List<MarmotInnerEvent> =
        device.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(chatRoomId = roomId, kinds = ferried)
            .filter { it.publicKey == device.publicKey }
            .sortedWith(compareBy({ it.createdAt }, { it.kind }))

    /** Carries every device's outbox to every other until nothing new moves. */
    suspend fun pump(
        between: List<Device> = devices,
        hold: (MarmotInnerEvent, Device) -> Boolean = { _, _ -> false },
        tamper: (MarmotInnerEvent, Device) -> MarmotInnerEvent = { e, _ -> e },
    ) {
        var moved = true
        while (moved) {
            moved = false
            for (from in between) for (to in between) {
                if (from === to) continue
                outbox(from).forEach { queued ->
                    if (queued.id in to.received || hold(queued, to)) return@forEach
                    to.received += queued.id
                    moved = true
                    val delivered = tamper(queued, to)
                    to.db.marmotInnerEventDao().upsert(delivered.copy(chatRoomId = roomId))
                    val event = Event(queued.id, queued.publicKey, queued.createdAt.epochSeconds, queued.kind, delivered.tags, delivered.content, "")
                    if (StoredSecretEvents.isMessageKind(event.kind)) {
                        StoredSecretManager.process(to.db, to.room, event, to.publicKey, to.privateKey)
                    } else {
                        FrostSigningManager.processSigningPayload(to.db, to.room, event, to.publicKey, to.privateKey)
                    }
                }
            }
        }
    }

    /** Every holder approves every signing session it is asked about, until none is asked. */
    suspend fun approveAllSigning(between: List<Device> = devices) {
        var asked = true
        while (asked) {
            asked = false
            for (device in between) {
                val dao = device.db.frostSigningSessionDao()
                dao.getSessionsForChatRoom(roomId, device.publicKey)
                    .filter { FrostSigningManager.isAwaitingApproval(it, dao.getItems(it.id, device.publicKey)) }
                    .forEach { session ->
                        FrostSigningManager.approve(device.db, device.room, session.id, device.publicKey)
                        asked = true
                    }
            }
            pump(between)
        }
    }
}
