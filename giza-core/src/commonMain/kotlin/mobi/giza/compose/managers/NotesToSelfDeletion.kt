package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ExpiredGiftWrap
import mobi.giza.compose.nostr.NotesToSelf

/**
 * Deleting a note to self, on this device and on every other one (docs/notes-to-self.md, D8).
 *
 * The deletion is a kind 5 to the author, naming the note's rumor id. That kind 5 is kept like any
 * note, and is itself the record that the note was deleted: no table of its own, and a device
 * restored from the recovery code fetches it back along with the note, in whichever order the
 * relays send them.
 *
 * The note's ciphertext stays on the relays, because its wrap was signed by a throwaway key that no
 * NIP-09 deletion can name. So every wrap of it this device held is remembered, until a date no
 * relay will reach, and a later sync never opens it again.
 */
object NotesToSelfDeletion {
    private val logger = Logger.withTag("NotesToSelfDeletion")

    /** How long a deleted note's wrap is remembered: for good, as a date the tombstone table can hold. */
    val REMEMBERED_UNTIL: Instant = Instant.fromEpochSeconds(253_402_300_799L) // 9999-12-31

    /** The rumor ids [ownerPublicKey] has deleted in their notes room [chatRoomId]. */
    suspend fun deletedRumorIds(database: GizaDatabase, chatRoomId: String, ownerPublicKey: HexKey): Set<HexKey> =
        database.giftWrapPayloadDao()
            .getByChatRoomAndKinds(chatRoomId, listOf(DeletionRequestEvent.KIND))
            .filter { it.publicKey.equals(ownerPublicKey, ignoreCase = true) }
            .flatMapTo(HashSet()) { NotesToSelf.deletedIds(it.tags) }

    /**
     * Deletes the notes in [chatRoomId] whose rumor ids are [rumorIds], everything that holds their
     * words with them, and remembers their wraps. Returns the chat lines that went.
     *
     * A note is found by its rumor id whichever device wrote it: the one that wrote it keys the row
     * on that id, and every other keys it on the seal's and recomputes the rumor's.
     */
    suspend fun forget(database: GizaDatabase, chatRoomId: String, rumorIds: Set<HexKey>): List<Long> {
        if (rumorIds.isEmpty()) return emptyList()
        val normalizedIds = rumorIds.mapTo(HashSet()) { it.lowercase() }
        val dao = database.disappearingDao()
        val notes = database.giftWrapPayloadDao()
            .getByChatRoomAndKinds(chatRoomId, listOf(ChatMessageEvent.KIND))
            .filter { it.id.lowercase() in normalizedIds || it.rumorEventId().lowercase() in normalizedIds }
        return notes.flatMap { note ->
            val wrapIds = buildSet {
                addAll(dao.wrapEventIdsOf(note.id))
                note.giftWrapSealId?.let { sealId -> addAll(dao.wrapEventIdsOfSeal(sealId)) }
            }
            wrapIds.forEach { wrapId -> dao.tombstone(ExpiredGiftWrap(wrapId, REMEMBERED_UNTIL)) }
            dao.sweepPayload(note)
        }.also { if (it.isNotEmpty()) logger.i { "Deleted ${notes.size} note(s) to self" } }
    }
}
