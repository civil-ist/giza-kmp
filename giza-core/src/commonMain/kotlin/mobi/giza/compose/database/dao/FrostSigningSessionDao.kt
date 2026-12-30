package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.intermdiate.FrostSignerTally
import mobi.giza.compose.database.model.intermdiate.LocalFrostSigningSession

/**
 * A signing session's rows, one per profile taking part (docs/two-profiles-in-one-group.md, D3):
 * every read by session or room names the profile, whose signer id, nonces and share it is.
 */
@Dao
interface FrostSigningSessionDao {
    @Query("SELECT * FROM FrostSigningSession WHERE id = :sessionId AND userPublicKey = :userPublicKey")
    suspend fun getSessionById(sessionId: String, userPublicKey: HexKey): FrostSigningSession?

    /**
     * The profiles on this phone with a row in [sessionId], for what ends a session for the
     * whole room -- a scrub -- rather than for one of them. Names owners, never their state.
     */
    @Query("SELECT userPublicKey FROM FrostSigningSession WHERE id = :sessionId ORDER BY userPublicKey")
    suspend fun getOwnersOfSession(sessionId: String): List<HexKey>

    @Query("SELECT id FROM FrostSigningSession WHERE chatRoomId = :chatRoomId AND userPublicKey = :userPublicKey ORDER BY createdAt ASC, id ASC")
    suspend fun getSessionIdsForChatRoom(chatRoomId: String, userPublicKey: HexKey): List<String>

    @Query("SELECT id FROM FrostSigningSession WHERE userPublicKey = :userPublicKey AND stage = 'COMPLETE' ORDER BY createdAt ASC, id ASC")
    suspend fun getCompletedSessionIdsForUser(userPublicKey: HexKey): List<String>

    @Query("SELECT * FROM FrostSigningSession WHERE id = :sessionId AND userPublicKey = :userPublicKey")
    fun observeSessionById(sessionId: String, userPublicKey: HexKey): Flow<FrostSigningSession?>

    /**
     * A room's signing sessions, newest first, each with the events it signs and
     * the member who proposed it.
     *
     * Unlike a DKG a group signs repeatedly, so there is no single "current" one
     * to observe -- and no single one to show, which is what the proposal list
     * exists for. See [LocalFrostSigningSession] for why the items travel with
     * the session rather than being fetched per row.
     */
    @Transaction
    @Query("SELECT * FROM FrostSigningSession WHERE chatRoomId = :chatRoomId AND userPublicKey = :userPublicKey ORDER BY createdAt DESC, id DESC")
    fun observeSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): Flow<List<LocalFrostSigningSession>>

    /**
     * How many members have sent each kind of message, for every session in a
     * room, in one query.
     *
     * The list shows each proposal's progress -- three of the four nonces it
     * needs, two of the three signatures -- and a query per row would be one per
     * proposal on a screen whose whole point is that a room has several.
     *
     * The join to `DkgParticipantMessage` is what makes the figure honest rather
     * than merely available. A nonce or a partial signature is recorded without
     * any check on who sent it, unlike a refusal; `FrostSigningManager`'s
     * `orderedNonces` then drops the ones from members who hold no share when it
     * aggregates. Counting those here would have a row read ahead of the session
     * it describes -- saying the group has what it needs while the coordinator
     * is still waiting -- which is the one direction a progress figure must
     * never be wrong in. `HOST_KEY` is the message that makes somebody a share
     * holder, and the entity's primary key makes it at most one row per member,
     * so the join cannot multiply a count either.
     *
     * @param hostKeyKind `DkgRitualEvents.HOST_KEY`; passed rather than written
     *   in, because a kind inlined into SQL is a kind nothing would renumber.
     */
    @Query(
        """
        SELECT m.sessionId AS sessionId,
               m.kind AS kind,
               COUNT(DISTINCT m.signerPublicKey) AS members
          FROM FrostSignerMessage m
          JOIN FrostSigningSession s ON s.id = m.sessionId AND s.userPublicKey = m.userPublicKey
         WHERE s.chatRoomId = :chatRoomId
           AND s.userPublicKey = :userPublicKey
           AND m.kind IN (:kinds)
           AND (
               (COALESCE(s.generation, 0) = 0 AND EXISTS (
                   SELECT 1 FROM DkgParticipantMessage d
                    WHERE d.sessionId = s.dkgSessionId
                      AND d.userPublicKey = s.userPublicKey
                      AND d.participantPublicKey = m.signerPublicKey
                      AND d.kind = :hostKeyKind
               ))
               OR
               (COALESCE(s.generation, 0) > 0 AND EXISTS (
                   SELECT 1 FROM KeyShareMember k
                    WHERE k.dkgSessionId = s.dkgSessionId
                      AND k.userPublicKey = s.userPublicKey
                      AND k.generation = s.generation
                      AND k.memberPublicKey = m.signerPublicKey
                      AND k.standing = 'LIVE'
               ))
           )
         GROUP BY m.sessionId, m.kind
        """
    )
    fun observeSignerTalliesForChatRoom(
        chatRoomId: String,
        userPublicKey: HexKey,
        kinds: List<Kind>,
        hostKeyKind: Kind,
    ): Flow<List<FrostSignerTally>>

    @Query("SELECT * FROM FrostSigningSession WHERE chatRoomId = :chatRoomId AND userPublicKey = :userPublicKey ORDER BY createdAt DESC, id DESC LIMIT 1")
    suspend fun getLatestSessionForChatRoom(chatRoomId: String, userPublicKey: HexKey): FrostSigningSession?

    @Query("SELECT * FROM FrostSigningSession WHERE chatRoomId = :chatRoomId AND userPublicKey = :userPublicKey ORDER BY createdAt DESC, id DESC")
    suspend fun getSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): List<FrostSigningSession>

    /** Sessions of one key still running: what a share rotation has to end. */
    /** Sessions still running that [userPublicKey]'s owner has neither approved nor declined. */
    @Query(
        "SELECT * FROM FrostSigningSession WHERE userPublicKey = :userPublicKey AND stage NOT IN ('COMPLETE', 'FAILED') " +
            "AND signApprovedAt IS NULL AND signDeclinedAt IS NULL ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getOpenUnansweredSessionsFor(userPublicKey: HexKey): List<FrostSigningSession>

    @Query("SELECT * FROM FrostSigningSession WHERE dkgSessionId = :dkgSessionId AND userPublicKey = :userPublicKey AND stage NOT IN ('COMPLETE', 'FAILED')")
    suspend fun getOpenSessionsForKey(dkgSessionId: String, userPublicKey: HexKey): List<FrostSigningSession>

    @Upsert
    suspend fun upsert(frostSigningSession: FrostSigningSession)

    @Upsert
    suspend fun upsert(frostSignerMessage: FrostSignerMessage)

    /**
     * A session's events, in the order the batch fixed at proposal.
     *
     * Every join of nonces and partial signatures is positional, so this
     * ordering is part of the protocol rather than a presentation choice —
     * two devices reading a batch in different orders aggregate against
     * different messages.
     */
    @Query("SELECT * FROM FrostSigningItem WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey ORDER BY itemIndex ASC")
    suspend fun getItems(sessionId: String, userPublicKey: HexKey): List<FrostSigningItem>

    @Query("SELECT * FROM FrostSigningItem WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey ORDER BY itemIndex ASC")
    fun observeItems(sessionId: String, userPublicKey: HexKey): Flow<List<FrostSigningItem>>

    @Query("SELECT * FROM FrostSigningItem WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey AND itemIndex = :itemIndex")
    suspend fun getItem(sessionId: String, userPublicKey: HexKey, itemIndex: Int): FrostSigningItem?

    @Upsert
    suspend fun upsert(frostSigningItem: FrostSigningItem)

    /**
     * Writes a whole batch's worth of items at once.
     *
     * A transaction rather than a loop because the coordinator's two broadcasts
     * each settle every item together: a half-written aggregate would leave the
     * session gated on `signerIds` while some items had no nonce to aggregate
     * against, which is a stall no message can clear.
     */
    @Transaction
    @Upsert
    suspend fun upsertItems(items: List<FrostSigningItem>)

    /** Atomically persists a [FrostSigningSession] together with its [FrostSigningItem] batch. */
    @Transaction
    suspend fun upsertSessionAndItems(
        session: FrostSigningSession,
        items: List<FrostSigningItem>,
    ) {
        upsert(session)
        if (items.isNotEmpty()) {
            upsertItems(items)
        }
    }

    /**
     * Atomically records this device's own `PARTIAL_SIGNATURE` message together with the
     * session's monotonic `ownPartialSignedAt` / `stateAuthMac` and wiped item `nonceRandom`
     * seeds inside a single SQLite transaction (H2).
     */
    @Transaction
    suspend fun recordOwnPartialAndWipeSessionNonces(
        session: FrostSigningSession,
        wipedItems: List<FrostSigningItem>,
        message: FrostSignerMessage,
    ) {
        upsert(message)
        upsert(session)
        if (wipedItems.isNotEmpty()) {
            upsertItems(wipedItems)
        }
    }

    /** How many events this session signs. Derived rather than stored — see [FrostSigningItem]. */
    @Query("SELECT COUNT(*) FROM FrostSigningItem WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey")
    suspend fun countItems(sessionId: String, userPublicKey: HexKey): Int

    /** How many of them the group has finished. Equal to [countItems] once it is done. */
    @Query("SELECT COUNT(*) FROM FrostSigningItem WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey AND signature IS NOT NULL")
    suspend fun countSignedItems(sessionId: String, userPublicKey: HexKey): Int

    @Query("SELECT * FROM FrostSignerMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey AND kind = :kind ORDER BY createdAt ASC")
    suspend fun getMessagesByKind(sessionId: String, userPublicKey: HexKey, kind: Kind): List<FrostSignerMessage>

    @Query("SELECT * FROM FrostSignerMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey ORDER BY createdAt ASC")
    fun observeMessages(sessionId: String, userPublicKey: HexKey): Flow<List<FrostSignerMessage>>

    /**
     * Every message a session has received, of every kind.
     *
     * What a resend reads to work out who it is still waiting on. Which rows
     * count as an answer depends on what the session is collecting: while it
     * wants nonces, any row at all -- a nonce, a partial signature, a refusal;
     * once the signers are chosen, only their partial signature or their
     * refusal. See `FrostSigningManager.membersOwing`.
     */
    @Query("SELECT * FROM FrostSignerMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey ORDER BY createdAt ASC")
    suspend fun getMessagesForSession(sessionId: String, userPublicKey: HexKey): List<FrostSignerMessage>

    @Query("SELECT COUNT(*) FROM FrostSignerMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey AND kind = :kind")
    suspend fun countMessagesByKind(sessionId: String, userPublicKey: HexKey, kind: Kind): Int

    @Query("SELECT * FROM FrostSignerMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey AND kind = :kind AND signerPublicKey = :signerPublicKey")
    suspend fun getMessage(sessionId: String, userPublicKey: HexKey, kind: Kind, signerPublicKey: HexKey): FrostSignerMessage?
}
