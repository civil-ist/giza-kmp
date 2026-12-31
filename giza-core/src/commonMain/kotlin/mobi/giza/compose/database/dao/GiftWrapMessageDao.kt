package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert

@Dao
interface GiftWrapMessageDao {
    @Query("SELECT * FROM GiftWrapMessage")
    suspend fun  getAllGiftWrapMessages(): List<mobi.giza.compose.database.model.GiftWrapMessage>

    /**
     * Every wrap addressed to [receiverPublicKey] that the device stored and never
     * opened -- no seal names it. Fetched under another identity's key, or under a
     * read-only identity's none; the inbox sweep at activation opens them.
     */
    @Query(
        "SELECT * FROM GiftWrapMessage WHERE receiverPublicKey = :receiverPublicKey " +
            "AND id NOT IN (SELECT giftWrapMessageId FROM GiftWrapSeal WHERE giftWrapMessageId IS NOT NULL) " +
            "ORDER BY createdAt ASC"
    )
    suspend fun getUnopenedAddressedTo(receiverPublicKey: String): List<mobi.giza.compose.database.model.GiftWrapMessage>

    /**
     * Wraps this device sent to [receiverPublicKey] and stored since [since], that have not
     * expired by [now]: what a newly found inbox of theirs is owed (docs/nip17-inbox-routing.md,
     * Phase 2). A wrap's own `createdAt` is back-dated by NIP-59, so the window is on [savedAt].
     */
    @Query(
        "SELECT * FROM GiftWrapMessage WHERE receiverPublicKey = :receiverPublicKey " +
            "AND savedAt >= :since AND (expiresAt IS NULL OR expiresAt > :now) ORDER BY savedAt ASC"
    )
    suspend fun getSentToSince(
        receiverPublicKey: String,
        since: kotlin.time.Instant,
        now: kotlin.time.Instant,
    ): List<mobi.giza.compose.database.model.GiftWrapMessage>

    @Upsert
    suspend fun upsert(giftWrapMessage: mobi.giza.compose.database.model.GiftWrapMessage)

}