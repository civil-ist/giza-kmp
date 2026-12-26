package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.ConfederationStatementFixture.key
import mobi.giza.compose.managers.ConfederationStatementFixture.npub
import mobi.giza.compose.managers.ConfederationStatementFixture.seal
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.notifications.NotificationClassifier

/**
 * What a member group's device writes when it hears about a change to its confederation's profile
 * (docs/confederation-profile.md, Phase 3): a line in each of its member groups' rooms, once per
 * statement, whatever order the wraps arrive in.
 */
class ConfederationProfileReceiveJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    private val agora = key(1)
    private val polis = key(2)
    private val ekklesia = key(3)
    private val atlasKey = key(9)
    private val atlas = npub(atlasKey)
    private val me = npub(key(20))
    private val now = Clock.System.now().epochSeconds

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        // This device is in Polis and Ekklesia.
        db.nostrEventDao().upsert(NostrEvent(id = "e$me".take(64), pubKey = me, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = me, nostrEventId = "e$me".take(64)))
        listOf(polis to "Polis", ekklesia to "Ekklesia").forEach { (k, subject) ->
            db.chatRoomDao().upsert(ChatRoom(id = npub(k), userPublicKey = me, subject = subject, description = null, mlsGroupState = "00"))
        }
        val tags = ConfederationCharterEvent.assembleTags("Atlas", listOf(npub(agora), npub(polis), npub(ekklesia)), threshold = 2)
        ConfederationManager.record(db, signed(atlasKey, EventTemplate(now - 60, ConfederationKinds.CHARTER, tags, "")))
    }

    @AfterTest
    fun close() = db.close()

    private fun signed(by: PrivateKey, template: EventTemplate<Event>): Event {
        val pubKey = npub(by)
        val id = EventHasher.hashId(pubKey, template.createdAt, template.kind, template.tags, template.content)
        return Event(id, pubKey, template.createdAt, template.kind, template.tags, template.content, Nip01Crypto.sign(id.hexToByteArray(), by.value.toByteArray()).toHex())
    }

    private val changeRumor: Event = ConfederationChangeStatements.change(
        npub(agora), listOf(npub(polis), npub(ekklesia)), atlas, 2, null, emptyArray(), """{"name":"Atlas"}""", now, now + 1000,
    )
    private val change: ConfederationChangeStatements.Change = ConfederationChangeStatements.parseChange(changeRumor)!!

    private suspend fun lines(room: PrivateKey) = db.chatMessageDao().getChatMessagesByChatRoomId(npub(room))
        .map { it.chatMessage }.filter { it.messageType in ChatMessage.CONFEDERATION_PROFILE_TYPES }

    @Test
    fun `a change from another group is a line in each of this device's member groups' rooms, that opens it`() = runBlocking<Unit> {
        ConfederationProfileManager.recordStatement(db, changeRumor, seal(agora, changeRumor), npub(polis))
        listOf(polis, ekklesia).forEach { room ->
            val line = lines(room).single()
            assertEquals(ChatMessage.TYPE_CONFEDERATION_PROFILE_PROPOSED, line.messageType)
            assertEquals("${ConfederationManager.nameOf(db, npub(agora))} proposes a new profile for {{Atlas}}", line.content)
            assertEquals(change.id, line.frostSigningSessionId, "the line opens the change")
        }
        // Heard again, nothing new.
        ConfederationProfileManager.recordStatement(db, changeRumor, seal(agora, changeRumor), npub(polis))
        assertEquals(1, lines(polis).size)
    }

    @Test
    fun `an answer that arrives before its change gets its line when the change does`() = runBlocking<Unit> {
        val objection = ConfederationChangeStatements.objection(npub(ekklesia), change, "Not that name", now + 5)
        ConfederationProfileManager.recordStatement(db, objection, seal(ekklesia, objection), npub(polis))
        assertEquals(emptyList(), lines(polis))

        ConfederationProfileManager.recordStatement(db, changeRumor, seal(agora, changeRumor), npub(polis))
        val polisLines = lines(polis).sortedBy { it.createdAt }
        assertEquals(
            listOf(ChatMessage.TYPE_CONFEDERATION_PROFILE_PROPOSED, ChatMessage.TYPE_CONFEDERATION_PROFILE_OBJECTED),
            polisLines.map { it.messageType },
        )
        assertEquals("${ConfederationManager.nameOf(db, npub(ekklesia))} objected to ${ConfederationManager.nameOf(db, npub(agora))}'s change to {{Atlas}}'s profile: Not that name", polisLines[1].content)
        assertEquals("This group objected to ${ConfederationManager.nameOf(db, npub(agora))}'s change to {{Atlas}}'s profile: Not that name", lines(ekklesia).single { it.messageType == ChatMessage.TYPE_CONFEDERATION_PROFILE_OBJECTED }.content)
    }

    @Test
    fun `statements from outside the confederation are rejected when its membership is known`() = runBlocking<Unit> {
        ConfederationProfileManager.recordStatement(db, changeRumor, seal(agora, changeRumor), npub(polis))
        val objection = ConfederationChangeStatements.objection(npub(key(4)), change, "Outside", now + 5)
        assertEquals(false, ConfederationProfileManager.recordStatement(db, objection, seal(key(4), objection), npub(polis)))

        val outsideChange = ConfederationChangeStatements.change(
            npub(key(4)), listOf(npub(agora), npub(polis), npub(ekklesia)), atlas, 2, null, emptyArray(), """{"name":"Outside"}""", now, now + 1000,
        )
        assertEquals(false, ConfederationProfileManager.recordStatement(db, outsideChange, seal(key(4), outsideChange), npub(polis)))
        assertEquals(ConfederationChangeState.OPEN, ConfederationProfileManager.status(db, change.id)?.state)
    }

    @Test
    fun `an outside answer before its change is rejected and never gets a line`() = runBlocking<Unit> {
        val objection = ConfederationChangeStatements.objection(npub(key(4)), change, "Outside", now + 5)
        assertEquals(false, ConfederationProfileManager.recordStatement(db, objection, seal(key(4), objection), npub(polis)))
        ConfederationProfileManager.recordStatement(db, changeRumor, seal(agora, changeRumor), npub(polis))
        assertEquals(ConfederationChangeState.OPEN, ConfederationProfileManager.status(db, change.id)?.state)
        assertEquals(listOf(ChatMessage.TYPE_CONFEDERATION_PROFILE_PROPOSED), lines(polis).map { it.messageType })
    }

    @Test
    fun `another group proposing notifies, and the answers are quiet`() {
        assertEquals(true, ChatMessage.TYPE_CONFEDERATION_PROFILE_PROPOSED in NotificationClassifier.GROUP_ACTIVITY)
        assertEquals(true, ChatMessage.TYPE_CONFEDERATION_PROFILE_PUBLISHED in NotificationClassifier.GROUP_ACTIVITY)
        assertEquals(true, ChatMessage.TYPE_CONFEDERATION_PROFILE_ENDORSED in NotificationClassifier.SILENT)
        assertEquals(true, ChatMessage.TYPE_CONFEDERATION_PROFILE_OBJECTED in NotificationClassifier.SILENT)
    }
}
