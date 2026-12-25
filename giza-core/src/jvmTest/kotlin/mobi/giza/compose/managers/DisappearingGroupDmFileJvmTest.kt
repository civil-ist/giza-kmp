package mobi.giza.compose.managers

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupDmMessage
import mobi.giza.compose.database.model.GroupDmOutbound
import mobi.giza.compose.database.model.GroupDmWrap
import mobi.giza.compose.database.model.GroupDmWrapState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.DisappearingMessages.HOUR
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.groupdm.GroupDmManifest
import mobi.giza.compose.security.DatabaseSecretKeySource

class DisappearingGroupDmFileJvmTest {
    private val appDir = Files.createTempDirectory("group-dm-expiry-file-").toFile()
    private val user = KeyPair().pubKey.toHexKey()
    private val group = KeyPair().pubKey.toHexKey()
    private val peer = KeyPair().pubKey.toHexKey()
    private val createdAt = 1_800_000_000L
    private val expiresAt = createdAt + HOUR
    private val sessionId = "file-expiry-session"
    private val canaries = listOf(
        "incoming wrap ciphertext canary",
        "incoming seal ciphertext canary",
        "duplicate wrap ciphertext canary",
        "outgoing signed seal ciphertext canary",
        "outgoing outbound wrap ciphertext canary",
        "proposal inner ciphertext canary",
        "proposal outer nostr ciphertext canary",
        "proposal outer marmot ciphertext canary",
        "incoming plaintext canary",
        "outgoing plaintext canary",
    )

    @AfterTest
    fun cleanup() {
        GroupDmScrubStorage.verifyScrub = { it.scrubFreedPagesAndVacuumVerified() }
        JvmKeyStore.lock()
        appDir.deleteRecursively()
    }

    private fun openDatabase(): GizaDatabase {
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        return getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
    }

    private fun rumor(from: String, expiry: Long?, text: String): Event {
        val tags = listOfNotNull(arrayOf("p", peer), expiry?.let { arrayOf("expiration", it.toString()) }).toTypedArray()
        return RumorAssembler.assembleRumor(from, EventTemplate(createdAt, 14, tags, text))
    }

    private suspend fun seed(db: GizaDatabase) {
        val profileEvent = "e$user".take(64)
        db.nostrEventDao().upsert(NostrEvent(profileEvent, user, 0, emptyArray(), "{}", "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = user, nostrEventId = profileEvent))
        db.chatRoomDao().upsert(ChatRoom(group, user, subject = "Expiry", description = null, mlsGroupState = null))

        val incoming = rumor(peer, expiresAt, "incoming plaintext canary")
        listOf("a".repeat(64) to canaries[0], "b".repeat(64) to canaries[2]).forEach { (id, ciphertext) ->
            db.groupDmDao().insertWrap(
                GroupDmWrap(
                    id = id,
                    chatRoomId = group,
                    wrapJson = ciphertext,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                    state = GroupDmWrapState.OPENED,
                    sealJson = canaries[1],
                    rumorId = incoming.id,
                )
            )
        }
        db.groupDmDao().insertMessage(
            GroupDmMessage(incoming.id, group, peer, peer, incoming.toJson(), Instant.fromEpochSeconds(createdAt), outgoing = false, wrapId = "a".repeat(64))
        )

        val outgoing = rumor(group, expiresAt, "outgoing plaintext canary")
        db.groupDmDao().insertMessage(
            GroupDmMessage(outgoing.id, group, peer, group, outgoing.toJson(), Instant.fromEpochSeconds(createdAt), outgoing = true, signingSessionId = sessionId)
        )
        db.groupDmDao().insertOutbound(
            GroupDmOutbound(sessionId, "c".repeat(64), group, peer, "", wrapJson = canaries[4])
        )
        db.groupSignedEventDao().upsert(
            GroupSignedEvent(
                id = "d".repeat(64), chatRoomId = group, publicKey = group, kind = SealEvent.KIND,
                tags = emptyArray(), content = canaries[3], signature = "f".repeat(128),
                frostSigningSessionId = sessionId, createdAt = Instant.fromEpochSeconds(createdAt),
            )
        )
        val outerId = "e".repeat(64)
        db.nostrEventDao().upsert(NostrEvent(outerId, user, 445, emptyArray(), canaries[6], "0".repeat(128)))
        db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(outerId, user, user, group, "0".repeat(128), canaries[7], expiresAt = null)
        )
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = "f".repeat(64), publicKey = user, chatRoomId = group, kind = FrostSigningEvents.PROPOSAL,
                tags = FrostSigningEvents.assembleTags(sessionId) + arrayOf(GroupDmManifest.MANIFEST_TAG, "manifest"),
                content = canaries[5], marmotGroupEventId = outerId,
            )
        )

        val kept = rumor(peer, null, "unexpired plaintext survives")
        db.groupDmDao().insertMessage(
            GroupDmMessage(kept.id, group, peer, peer, kept.toJson(), Instant.fromEpochSeconds(createdAt), outgoing = false)
        )
    }

    @Test
    fun `expiry scrubs every file backed copy and resumes after failure and a pinned WAL reader`(): Unit = runBlocking {
        JvmKeyStore.lock()
        JvmKeyStore.unlock("group-dm-expiry-file-passphrase".toCharArray(), appDir)
        val db = openDatabase()
        try {
            seed(db)
            val now = Instant.fromEpochSeconds(expiresAt)
            GroupDmScrubStorage.verifyScrub = { false }
            DisappearingMessageSweeper.sweep(db, ProtocolRetention, now)
            val pending = db.groupDmScrubJobDao().pending()
            assertEquals(2, pending.size)
            assertTrue(pending.all { it.storageScrubbedAt == null })

            GroupDmScrubStorage.verifyScrub = { it.scrubFreedPagesAndVacuumVerified(maxAttempts = 1) }
            val reader = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
            reader.execSQL("BEGIN")
            reader.prepare("SELECT count(*) FROM GroupDmScrubJob").use { it.step() }
            DisappearingMessageSweeper.sweep(db, ProtocolRetention, now)
            assertTrue(db.groupDmScrubJobDao().pending().isNotEmpty(), "a pinned reader must not complete the scrub")
            reader.execSQL("COMMIT")
            reader.close()

            GroupDmScrubStorage.verifyScrub = { it.scrubFreedPagesAndVacuumVerified() }
            DisappearingMessageSweeper.sweep(db, ProtocolRetention, now)
            assertTrue(db.groupDmScrubJobDao().pending().isEmpty())
            assertEquals("", db.groupDmDao().getWrap("a".repeat(64))!!.wrapJson)
            assertEquals("", db.groupDmDao().getWrap("b".repeat(64))!!.wrapJson)
            assertNull(db.groupSignedEventDao().getById("d".repeat(64)))
            assertEquals("", db.marmotInnerEventDao().getById("f".repeat(64))!!.content)
            assertEquals("", db.marmotGroupEventDao().getMarmotGroupEventById("e".repeat(64))!!.encryptedContent)
            assertTrue(db.groupDmDao().getMessages(group).any { !it.outgoing && it.wrapId == null })
        } finally {
            db.close()
        }

        val disk = appDir.walkTopDown().filter { it.isFile && it.name.startsWith("aux.db") }
            .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }
        canaries.forEach { canary -> assertTrue(canary !in disk, "expired copy survived: $canary") }
        assertNotNull(File(appDir, "aux.db"))
    }
}
