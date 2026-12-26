package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.GiftWrapPayload
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

@Dao
interface GiftWrapPayloadDao {
    @Query("SELECT * FROM GiftWrapPayload")
    suspend fun  getAllGiftWrapUnsigned(): List<GiftWrapPayload>

    /**
     * Everything this key has queued for sealing and not yet sealed, oldest first.
     *
     * A backlog, not a head, for the reason spelled out on
     * `MarmotInnerEventDao.observeUnprocessedMarmotInnerEvents`: nothing takes a row off
     * this queue but a successful seal, so one payload that cannot be sealed used to be
     * the whole queue. That is not hypothetical here -- `sealGiftWrapPayload` refuses a
     * payload belonging to an MLS room outright, and a Welcome whose joiner published no
     * key package produces no wraps at all. Either one returns leaving `giftWrapSealId`
     * null, and every payload behind it waited on a row that would never move.
     *
     * `id` breaks the tie because `createdAt` is stored to the second; there was no
     * ordering here at all before, so which row was "the head" was whatever SQLite
     * happened to return first.
     */
    @Query(
        "SELECT * FROM GiftWrapPayload " +
            "WHERE publicKey = :publicKey AND giftWrapSealId IS NULL " +
            "ORDER BY createdAt ASC, id ASC"
    )
    fun observeUnsealedGiftWrapPayloads(publicKey: String): Flow<List<GiftWrapPayload>>

    /**
     * Every payload of the given kinds this device holds for a room, oldest first.
     *
     * Lets a handler read back messages it could not act on when they arrived.
     * Payloads are stored before the inbound path dispatches on kind, so one that
     * turned up too early — a ChillDKG round message ahead of the proposal that
     * opens the ritual — is here waiting rather than lost.
     */
    @Query(
        "SELECT * FROM GiftWrapPayload " +
            "WHERE chatRoomId = :chatRoomId AND kind IN (:kinds) " +
            "ORDER BY createdAt ASC"
    )
    suspend fun getByChatRoomAndKinds(chatRoomId: String, kinds: List<Kind>): List<GiftWrapPayload>

    @Query(
        "SELECT p.* FROM GiftWrapPayload p " +
            "INNER JOIN ChatMessage m ON m.giftWrapPayloadId = p.id " +
            "WHERE m.chatRoomId = :chatRoomId AND p.chatRoomId = :chatRoomId AND p.kind = :kind " +
            "ORDER BY m.id ASC, p.id ASC"
    )
    fun observeFiledByChatRoomAndKind(chatRoomId: String, kind: Kind): Flow<List<GiftWrapPayload>>

    /**
     * Every payload of [kinds], in whichever room it was filed: a confederation's ceremony looks
     * here for what was sent to it before its owner joined, since a sender whose statements differ
     * from this device's names other people, and so another room
     * (docs/confederation-without-coordinator.md, D3 and D8).
     */
    @Query("SELECT * FROM GiftWrapPayload WHERE kind IN (:kinds) ORDER BY createdAt ASC")
    suspend fun getByKinds(kinds: List<Kind>): List<GiftWrapPayload>

    @Query(
        "SELECT p.* FROM GiftWrapPayload p " +
            "INNER JOIN ChatMessage m ON m.giftWrapPayloadId = p.id " +
            "WHERE m.chatRoomId = :chatRoomId AND p.chatRoomId = :chatRoomId " +
            "AND p.kind = :kind AND LOWER(p.publicKey) = LOWER(:publicKey) " +
            "AND p.createdAt = :createdAt AND p.content = :content AND p.id != :excludeId " +
            "ORDER BY p.id ASC"
    )
    suspend fun getFiledSameRumorCandidates(
        chatRoomId: String,
        kind: Kind,
        publicKey: String,
        createdAt: Instant,
        content: String,
        excludeId: String,
    ): List<GiftWrapPayload>

    @Upsert
    suspend fun upsert(giftWrapPayload: GiftWrapPayload)

    /**
     * One row by its id. The same job as `MarmotInnerEventDao.getById`, for the
     * other transport: an id is a hash over `created_at` to the second, so a
     * re-publish inside that second collides with the copy it is repeating and
     * an upsert would un-send it.
     */
    @Query("SELECT * FROM GiftWrapPayload WHERE id = :id")
    suspend fun getById(id: String): GiftWrapPayload?

    @Insert
    suspend fun insert(giftWrapPayload: GiftWrapPayload)

    @Query(
        "SELECT * FROM GiftWrapPayload " +
            "WHERE publicKey = :publicKey AND giftWrapSealId IS NULL " +
            "ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getUnsealedByPublicKey(publicKey: String): List<GiftWrapPayload>

    @Query("DELETE FROM GiftWrapPayload WHERE id = :id AND giftWrapSealId IS NULL")
    suspend fun deleteUnsealedById(id: String): Int

    @Query(
        "SELECT p.* FROM GiftWrapPayload p " +
            "INNER JOIN GiftWrapMessage m ON m.giftWrapPayloadId = p.id " +
            "WHERE m.nostrEventId = :nostrEventId"
    )
    suspend fun getByWrapNostrEventId(nostrEventId: String): List<GiftWrapPayload>

    @Query(
        "SELECT DISTINCT p.* FROM GiftWrapPayload p " +
            "INNER JOIN GiftWrapMessage m ON m.giftWrapPayloadId = p.id " +
            "INNER JOIN BroadcastNostrEventRequest b ON b.nostrEventId = m.nostrEventId " +
            "WHERE p.publicKey = :publicKey AND p.giftWrapSealId IS NOT NULL " +
            "AND b.status IN ('pending', 'processing', 'failed')"
    )
    suspend fun getSealedWithUnfinishedBroadcasts(publicKey: String): List<GiftWrapPayload>

    @Query(
        "SELECT DISTINCT m.nostrEventId FROM GiftWrapMessage m " +
            "WHERE m.giftWrapPayloadId IN (:payloadIds)"
    )
    suspend fun getWrapNostrEventIdsByPayloadIds(payloadIds: List<String>): List<String>
}