package mobi.giza.compose.database.dao

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip14Subject.SubjectTag
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealedRumorEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * A NIP-17 group's name reaches every member, whichever of its messages they read first.
 *
 * Only the key ceremony's proposal carries the name (`subject`). A member catching up
 * reads the backlog newest first, so their copy of the room was made from somebody's
 * round message and stayed nameless: three of the seven on the desktop round-robin run
 * (docs/frost-round-robin-fixes.md).
 */
class Nip17RoomSubjectJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val relay = "wss://relay.example"
    private val us = KeyPair()
    private val peer = KeyPair()

    private var sent = 0L

    /** A ritual message from [peer] to the two of us, wrapped as NIP-17 wraps it. */
    private fun ritualMessage(kind: Int, subject: String? = null): NostrEvent {
        val createdAt = 1_700_000_000L + sent++
        val tags = buildList {
            add(arrayOf("p", us.pubKey.toHexKey()))
            add(arrayOf("p", peer.pubKey.toHexKey()))
            subject?.let { add(SubjectTag.assemble(it)) }
        }.toTypedArray()
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = peer.pubKey.toHexKey(),
            ev = EventTemplate(createdAt = createdAt, kind = kind, tags = tags, content = ""),
        )

        val signer = NostrSignerSync(peer)
        val seal = signer.signNormal<SealedRumorEvent>(
            createdAt = createdAt,
            kind = SealedRumorEvent.KIND,
            tags = emptyArray(),
            content = signer.nip44Encrypt(plaintext = rumor.toJson(), toPublicKey = us.pubKey.toHexKey()),
        )
        val giftWrap = GiftWrapEvent.create(event = seal, recipientPubKey = us.pubKey.toHexKey(), createdAt = createdAt)
        return NostrEvent(
            id = giftWrap.id,
            pubKey = giftWrap.pubKey,
            kind = giftWrap.kind,
            tags = giftWrap.tags,
            content = giftWrap.content,
            sig = giftWrap.sig,
            createdAt = Instant.fromEpochSeconds(giftWrap.createdAt),
        )
    }

    private suspend fun receive(event: NostrEvent) =
        db.nostrDao().storeNostrEvent(event, relay, listOf(relay), 0, us)

    private suspend fun subject(): String? {
        val room = assertNotNull(
            db.chatRoomDao().getChatRoomListByUserPublicKey(us.pubKey.toHexKey()).singleOrNull(),
            "one room"
        )
        return room.chatRoom.subject
    }

    @Test
    fun `a room made from a nameless message takes its name from the proposal that follows`() = runBlocking {
        receive(ritualMessage(DkgRitualEvents.HOST_KEY))
        assertNull(subject(), "a host key carries no name")

        receive(ritualMessage(DkgRitualEvents.PROPOSAL, subject = "#Frosty"))
        assertEquals("#Frosty", subject())
    }

    @Test
    fun `a named room keeps its name`() = runBlocking {
        receive(ritualMessage(DkgRitualEvents.PROPOSAL, subject = "#Frosty"))
        receive(ritualMessage(DkgRitualEvents.PROPOSAL, subject = "#Older"))

        assertEquals("#Frosty", subject())
    }
}
