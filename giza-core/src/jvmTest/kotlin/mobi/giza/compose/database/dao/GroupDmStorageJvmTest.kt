package mobi.giza.compose.database.dao

import androidx.room3.useWriterConnection
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupConversationKey
import mobi.giza.compose.database.model.GroupDmMessage
import mobi.giza.compose.database.model.GroupDmWrap
import mobi.giza.compose.database.model.GroupEcdhPartial
import mobi.giza.compose.database.model.GroupEcdhRound
import mobi.giza.compose.managers.SigningProposalHarness
import mobi.giza.compose.nostr.groupdm.EcdhPurpose

/**
 * Phase 4 of docs/group-threshold-ecdh.md: redelivery of a partial, a wrap or a rumor changes
 * nothing, and wiping a room takes its kept keys and its mail with it.
 */
class GroupDmStorageJvmTest {
    private val harness = SigningProposalHarness()

    @AfterTest
    fun close() = harness.close()

    private val roundId = "r".repeat(64).replace('r', '1')

    @Test
    fun `redelivery is a no-op`() = runBlocking {
        val db = harness.openDevice(harness.members[0])
        val dao = db.groupDmDao()
        val round = GroupEcdhRound(id = roundId, chatRoomId = harness.roomId, generation = 0, point = "a".repeat(64), purpose = EcdhPurpose.WRAP, ref = "b".repeat(64))
        assertEquals(true, dao.insertRound(round) > 0)
        assertEquals(-1L, dao.insertRound(round.copy(point = "c".repeat(64))), "the same round, not a second")
        assertEquals("a".repeat(64), dao.getRound(roundId)?.point)

        val partial = GroupEcdhPartial(roundId, 1, harness.members[1], "02" + "d".repeat(64), "e".repeat(128), verified = true)
        assertEquals(true, dao.insertPartial(partial) > 0)
        assertEquals(-1L, dao.insertPartial(partial.copy(partial = "03" + "f".repeat(64))))
        assertEquals(listOf("02" + "d".repeat(64)), dao.getPartials(roundId).map { it.partial })
        val rawPartial = db.rawGroupDmDao().getPartials(roundId).single()
        assertTrue(DatabaseSecretCipher.isEncryptedText(rawPartial.partial))
        assertEquals("02" + "d".repeat(64), dao.getPartials(roundId).single().partial)

        val wrap = GroupDmWrap(id = "b".repeat(64), chatRoomId = harness.roomId, wrapJson = "{}", createdAt = Instant.fromEpochSeconds(1))
        assertEquals(true, dao.insertWrap(wrap) > 0)
        assertEquals(-1L, dao.insertWrap(wrap))

        val message = GroupDmMessage("9".repeat(64), harness.roomId, "c".repeat(64), "a".repeat(64), "{}", Instant.fromEpochSeconds(2), outgoing = false, wrapId = wrap.id)
        assertEquals(true, dao.insertMessage(message) > 0)
        assertEquals(-1L, dao.insertMessage(message.copy(wrapId = "8".repeat(64))), "the same rumor in another wrap")
        assertEquals(wrap.id, dao.getMessage(harness.roomId, message.rumorId)?.wrapId)
        val rawMessage = db.rawGroupDmDao().getMessage(harness.roomId, message.rumorId)!!
        assertTrue(DatabaseSecretCipher.isEncryptedText(rawMessage.rumorJson))
        assertEquals(message.rumorJson, dao.getMessage(harness.roomId, message.rumorId)?.rumorJson)
    }

    @Test
    fun `partial and rumor ciphertexts cannot be transplanted to another row`() = runBlocking<Unit> {
        val db = harness.openDevice(harness.members[0])
        val raw = db.rawGroupDmDao()
        val dao = db.groupDmDao()
        raw.insertRound(
            GroupEcdhRound(id = roundId, chatRoomId = harness.roomId, generation = 0, point = "a".repeat(64), purpose = EcdhPurpose.SEAL)
        )
        dao.insertPartial(GroupEcdhPartial(roundId, 1, harness.members[0], "02" + "1".repeat(64), "a".repeat(128), verified = true))
        dao.insertPartial(GroupEcdhPartial(roundId, 2, harness.members[1], "02" + "2".repeat(64), "b".repeat(128), verified = true))
        val encryptedPartials = raw.getPartials(roundId)
        raw.upsertPartial(encryptedPartials[1].copy(partial = encryptedPartials[0].partial))
        assertFailsWith<DatabaseSecretDecryptionException> { dao.getPartials(roundId) }

        val first = GroupDmMessage("1".repeat(64), harness.roomId, "c".repeat(64), "a".repeat(64), "first plaintext", Instant.fromEpochSeconds(2), outgoing = false)
        val second = GroupDmMessage("2".repeat(64), harness.roomId, "d".repeat(64), "a".repeat(64), "second plaintext", Instant.fromEpochSeconds(3), outgoing = false)
        dao.insertMessage(first)
        dao.insertMessage(second)
        val encryptedFirst = raw.getMessage(harness.roomId, first.rumorId)!!
        val encryptedSecond = raw.getMessage(harness.roomId, second.rumorId)!!
        db.useWriterConnection { transactor ->
            transactor.usePrepared("UPDATE GroupDmMessage SET rumorJson = ? WHERE rumorId = ?") { statement ->
                statement.bindText(1, encryptedFirst.rumorJson)
                statement.bindText(2, encryptedSecond.rumorId)
                statement.step()
            }
        }
        assertFailsWith<DatabaseSecretDecryptionException> { dao.getMessage(harness.roomId, second.rumorId) }
    }

    @Test
    fun `one external rumor can be filed independently in two rooms`() = runBlocking {
        val db = harness.openDevice(harness.members[0])
        val otherRoom = "8".repeat(64)
        db.chatRoomDao().upsert(ChatRoom(id = otherRoom, userPublicKey = harness.members[0], subject = "Other", description = null, mlsGroupState = null))
        val message = GroupDmMessage("7".repeat(64), harness.roomId, "c".repeat(64), "a".repeat(64), "shared plaintext", Instant.fromEpochSeconds(2), outgoing = false)

        assertTrue(db.groupDmDao().insertMessage(message) > 0)
        assertTrue(db.groupDmDao().insertMessage(message.copy(chatRoomId = otherRoom)) > 0)
        assertEquals("shared plaintext", db.groupDmDao().getMessage(harness.roomId, message.rumorId)?.rumorJson)
        assertEquals("shared plaintext", db.groupDmDao().getMessage(otherRoom, message.rumorId)?.rumorJson)

        db.groupDmDao().wipeRoom(harness.roomId)
        assertNull(db.groupDmDao().getMessage(harness.roomId, message.rumorId))
        assertEquals("shared plaintext", db.groupDmDao().getMessage(otherRoom, message.rumorId)?.rumorJson)
    }

    @Test
    fun `wiping a room removes its keys, its mail and its rounds`() = runBlocking {
        val db = harness.openDevice(harness.members[0])
        val dao = db.groupDmDao()
        dao.insertRound(GroupEcdhRound(id = roundId, chatRoomId = harness.roomId, generation = 0, point = "a".repeat(64), purpose = EcdhPurpose.SEAL, ref = "b".repeat(64)))
        dao.insertPartial(GroupEcdhPartial(roundId, 1, harness.members[1], "02" + "d".repeat(64), "e".repeat(128), verified = true))
        dao.insertConversationKey(GroupConversationKey(harness.roomId, "a".repeat(64), "5".repeat(64), roundId))
        dao.insertWrap(GroupDmWrap(id = "b".repeat(64), chatRoomId = harness.roomId, wrapJson = "{}", createdAt = Instant.fromEpochSeconds(1)))
        dao.insertMessage(GroupDmMessage("9".repeat(64), harness.roomId, "c".repeat(64), "a".repeat(64), "{}", Instant.fromEpochSeconds(2), outgoing = false))
        assertNotNull(dao.getConversationKey(harness.roomId, "a".repeat(64)))
        assertEquals(false, dao.getConversationKey(harness.roomId, "a".repeat(64)).toString().contains("5555"), "a kept key never prints")

        dao.wipeRoom(harness.roomId)

        assertNull(dao.getConversationKey(harness.roomId, "a".repeat(64)))
        assertEquals(emptyList(), dao.getMessages(harness.roomId))
        assertNull(dao.getWrap("b".repeat(64)))
        assertNull(dao.getRound(roundId))
        assertEquals(emptyList(), dao.getPartials(roundId))
    }
}
