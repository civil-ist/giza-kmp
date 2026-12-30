package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlinx.coroutines.flow.Flow

/**
 * A ceremony's rows, one per profile taking part (docs/two-profiles-in-one-group.md, D3).
 *
 * Every read names the profile. A ceremony id or a room identifies no row any more: two
 * profiles on one phone each have one, and a read without the owner would hand back whichever
 * the database ordered first -- that profile's host key, randomness and share.
 * [getCeremonyThresholdPublicKey] is the one exception, and says why.
 */
@Dao
interface DkgSessionDao {
    @Query("SELECT * FROM DkgSession WHERE id = :sessionId AND userPublicKey = :userPublicKey")
    suspend fun getSessionById(sessionId: String, userPublicKey: HexKey): DkgSession?

    @Query("SELECT * FROM DkgSession WHERE id = :sessionId AND userPublicKey = :userPublicKey")
    fun observeSessionById(sessionId: String, userPublicKey: HexKey): Flow<DkgSession?>

    /**
     * The key a ceremony made, read without a profile. It is the one value that is the same
     * on every participant's row -- public, and the ceremony's rather than anybody's -- for
     * callers that want the room a key derives, which does not depend on who is asking.
     */
    /**
     * The profiles on this phone holding a row of [sessionId], for what the group decides about
     * the key as a whole -- a signed key state -- which each then applies to its own rows.
     */
    @Query("SELECT userPublicKey FROM DkgSession WHERE id = :sessionId ORDER BY userPublicKey")
    suspend fun getOwnersOf(sessionId: String): List<HexKey>

    @Query("SELECT thresholdPublicKey FROM DkgSession WHERE id = :sessionId AND thresholdPublicKey IS NOT NULL LIMIT 1")
    suspend fun getCeremonyThresholdPublicKey(sessionId: String): HexKey?

    /**
     * The ritual a room is currently running, newest first. A group may have
     * abandoned earlier attempts; the live one is the most recent.
     */
    @Query("SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND chatRoomId = :chatRoomId AND userPublicKey = :userPublicKey ORDER BY createdAt DESC LIMIT 1")
    fun observeLatestSessionForChatRoom(chatRoomId: String, userPublicKey: HexKey): Flow<DkgSession?>

    @Query("SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND chatRoomId = :chatRoomId AND userPublicKey = :userPublicKey ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestSessionForChatRoom(chatRoomId: String, userPublicKey: HexKey): DkgSession?

    /**
     * Every ceremony the room holds **of its own**, newest first -- never one it is
     * only hosting on a subgroup's behalf.
     *
     * In a NIP-17 room these are the groups its members have made there. The room's
     * id is derived from its members, so the same people making a second group land
     * in the same room, and each group is one of these rows rather than the room
     * itself (docs/nip17-multiple-ceremonies.md).
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND chatRoomId = :chatRoomId AND parentChatRoomId IS NULL " +
            "AND userPublicKey = :userPublicKey ORDER BY createdAt DESC"
    )
    suspend fun getOwnSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): List<DkgSession>

    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND chatRoomId = :chatRoomId AND parentChatRoomId IS NULL " +
            "AND userPublicKey = :userPublicKey ORDER BY createdAt DESC"
    )
    fun observeOwnSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): Flow<List<DkgSession>>

    /**
     * The room's own ceremonies that have not finished either way, newest first:
     * what `ChillDkgRitualManager.proposeRitual` may fold a repeated ask into.
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND chatRoomId = :chatRoomId AND parentChatRoomId IS NULL " +
            "AND userPublicKey = :userPublicKey AND stage NOT IN ('COMPLETE', 'FAILED') ORDER BY createdAt DESC"
    )
    suspend fun getRunningOwnSessionsFor(chatRoomId: String, userPublicKey: HexKey): List<DkgSession>

    /**
     * The room's newest ceremony *for one purpose*: the group's own when
     * [parentChatRoomId] is null, or the subgroup of that parent when it is not.
     *
     * A room routinely holds more than one, and since the move it is the ordinary
     * case rather than a corner: a parent's Marmot room hosts every subgroup
     * ceremony the group ever runs, alongside whatever it holds of its own.
     * `DkgSession.parentChatRoomId` is what tells those apart.
     *
     * It does **not** tell two subgroups of the same parent apart -- they share
     * both columns. Use [getLatestSubgroupSessionFor] where the question is which
     * subgroup; this answers "does this room hold a ceremony for that parent at
     * all", which is what a screen scoped to one lineage wants.
     *
     * Everything else about a ceremony is already keyed by session id -- the
     * messages, the approvals, the transcript -- so nothing below this needed to
     * learn about the second one.
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND chatRoomId = :chatRoomId AND " +
            "(parentChatRoomId = :parentChatRoomId OR " +
            "(:parentChatRoomId IS NULL AND parentChatRoomId IS NULL)) AND userPublicKey = :userPublicKey " +
            "ORDER BY createdAt DESC LIMIT 1"
    )
    suspend fun getLatestSessionFor(chatRoomId: String, parentChatRoomId: String?, userPublicKey: HexKey): DkgSession?

    /**
     * The newest ceremony making a subgroup of [parentChatRoomId] over exactly
     * these admins, or null if this device knows of none.
     *
     * What "may I open another" means for a subgroup, now that the ceremony runs
     * in the parent's room. It used to be answered by the room: the ceremony room
     * was derived from the admins, so the same admins were the same room and
     * [getLatestSessionFor] folded a second ask into the first. The parent's room
     * is the same room for every subgroup it ever makes, so that scoping would
     * refuse the parent's *second* subgroup on the strength of its first.
     *
     * [participantPublicKeys] is the same sorted string
     * `DkgSession.formatParticipants` writes, which is why it is sorted: the
     * coordinator builds the set from a picker and every other device from
     * p-tags, and the two have to match as strings for this to find anything.
     *
     * Deliberately not scoped by stage -- the caller decides what a *finished*
     * ceremony means. `ChillDkgRitualManager.proposeRitual` folds into one that
     * is still running and opens a new one otherwise, because a subgroup that
     * has been made is not a reason to refuse making another over the same
     * people.
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND chatRoomId = :chatRoomId AND " +
            "parentChatRoomId = :parentChatRoomId AND " +
            "participantPublicKeys = :participantPublicKeys AND userPublicKey = :userPublicKey " +
            "ORDER BY createdAt DESC LIMIT 1"
    )
    suspend fun getLatestSubgroupSessionFor(
        chatRoomId: String,
        parentChatRoomId: String,
        participantPublicKeys: String,
        userPublicKey: HexKey,
    ): DkgSession?

    /**
     * Every ceremony this room holds, newest first.
     *
     * A room holds more than one the moment a subgroup's admins are the whole
     * group, so the standing "this needs you" notice in the transcript cannot ask
     * about "the room's ceremony" -- it has to look at all of them and say which.
     */
    @Query("SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND chatRoomId = :chatRoomId AND userPublicKey = :userPublicKey ORDER BY createdAt DESC")
    fun observeSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): Flow<List<DkgSession>>

    /**
     * Every ceremony this device came out of holding a share, newest first.
     *
     * Signing happens in the admin room, whose id is derived from the key
     * rather than from the room the ceremony ran in, so the key is found by
     * matching that derivation rather than by a stored room id.
     *
     * A share of any generation counts (docs/frost-share-refresh.md): once a key
     * has been refreshed and its ceremony's share wiped, the share it holds is a
     * KeyShareGeneration row. Which generation signs is `ShareGenerations`'s to
     * say, not this query's.
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND thresholdPublicKey IS NOT NULL AND " +
            "userPublicKey = :userPublicKey AND (" +
            "secretShare IS NOT NULL OR " +
            "id IN (SELECT dkgSessionId FROM KeyShareGeneration WHERE secretShare IS NOT NULL AND userPublicKey = :userPublicKey)" +
            ") ORDER BY createdAt DESC"
    )
    suspend fun getKeyHoldingSessions(userPublicKey: HexKey): List<DkgSession>

    /**
     * Every completed ceremony row for [userPublicKey] with a derived threshold key (whether or
     * not this device holds a local secret share), newest first. Used by multi-device ceremony
     * leadership to compute generation-pinned active share holdings and non-holder attestations.
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND userPublicKey = :userPublicKey " +
            "AND stage = 'COMPLETE' AND thresholdPublicKey IS NOT NULL ORDER BY createdAt DESC"
    )
    suspend fun getCompletedSessionsForUser(userPublicKey: HexKey): List<DkgSession>

    /**
     * Ceremonies opened to make a subgroup of [parentChatRoomId], newest first.
     *
     * How a member gets back into a subgroup flow they closed the app during:
     * the child's room does not exist yet and its certificate may not be signed,
     * so the ceremony is the only thing on this device that knows the flow was
     * ever started.
     *
     * The parent named here is an unverified claim off the proposal -- see
     * `DkgSession.parentChatRoomId` -- so nothing may be granted on the strength
     * of appearing in this list. It decides which screen to offer, not who may
     * do what.
     */
    @Query("SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND parentChatRoomId = :parentChatRoomId AND userPublicKey = :userPublicKey ORDER BY createdAt DESC")
    suspend fun getByParentChatRoomId(parentChatRoomId: String, userPublicKey: HexKey): List<DkgSession>

    /**
     * Every ceremony [userPublicKey] has joined that has not finished either way,
     * oldest first: what `ChillDkgRitualManager.resumeRunning` moves on.
     *
     * Joined, because a ceremony nobody here agreed to has nothing of this
     * device's to send. Stage by name, which is how Room stores an enum.
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND userPublicKey = :userPublicKey AND " +
            "hostKeyApprovedAt IS NOT NULL AND stage NOT IN ('COMPLETE', 'FAILED') " +
            "ORDER BY createdAt ASC"
    )
    suspend fun getRunningSessionsFor(userPublicKey: HexKey): List<DkgSession>

    /**
     * Nonterminal ceremonies for [userPublicKey] where this device has not locally approved
     * (`hostKeyApprovedAt IS NULL`), oldest first. Used by `ChillDkgRitualManager.resumeRunning`
     * to recover passive linked-device observers across crashes between `CERTIFICATE` ingest and
     * passive completion.
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND userPublicKey = :userPublicKey AND " +
            "hostKeyApprovedAt IS NULL AND stage NOT IN ('COMPLETE', 'FAILED') " +
            "ORDER BY createdAt ASC"
    )
    suspend fun getUnapprovedRunningSessionsFor(userPublicKey: HexKey): List<DkgSession>

    /**
     * Every ceremony [userPublicKey] opened that has finished with a key: what
     * `CeremonyFollowThrough` takes on to a working room.
     */
    @Query(
        "SELECT * FROM DkgSession WHERE origin = 'CEREMONY' AND userPublicKey = :userPublicKey AND " +
            "coordinatorPublicKey = :userPublicKey AND stage = 'COMPLETE' AND " +
            "thresholdPublicKey IS NOT NULL ORDER BY createdAt ASC"
    )
    fun observeCompletedSessionsCoordinatedBy(userPublicKey: HexKey): Flow<List<DkgSession>>

    @Upsert
    suspend fun upsert(dkgSession: DkgSession)

    @Upsert
    suspend fun upsert(dkgParticipantMessage: DkgParticipantMessage)

    @Query(
        "UPDATE DkgSession SET stage = 'COMPLETE', thresholdPublicKey = :thresholdPublicKey, " +
            "secretShare = :secretShare, publicShares = :publicShares, recoveryData = :recoveryData, " +
            "updatedAt = :updatedAt WHERE id = :sessionId AND userPublicKey = :userPublicKey AND origin = 'CEREMONY' AND " +
            "stage NOT IN ('COMPLETE', 'FAILED')"
    )
    suspend fun completeIfRunning(
        sessionId: String,
        userPublicKey: HexKey,
        thresholdPublicKey: HexKey?,
        secretShare: HexKey?,
        publicShares: String?,
        recoveryData: HexKey?,
        updatedAt: kotlin.time.Instant,
    ): Int

    @Query(
        "UPDATE DkgSession SET stage = 'FAILED', failureReason = :reason, updatedAt = :updatedAt " +
            "WHERE id = :sessionId AND userPublicKey = :userPublicKey AND origin = 'CEREMONY' AND stage NOT IN ('COMPLETE', 'FAILED')"
    )
    suspend fun failIfRunning(sessionId: String, userPublicKey: HexKey, reason: String, updatedAt: kotlin.time.Instant): Int

    /** The messages of [kind] in [userPublicKey]'s view of the ritual: what that profile received. */
    @Query("SELECT * FROM DkgParticipantMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey AND kind = :kind ORDER BY participantPublicKey ASC")
    suspend fun getMessagesByKind(sessionId: String, userPublicKey: HexKey, kind: Kind): List<DkgParticipantMessage>

    @Query("SELECT * FROM DkgParticipantMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey ORDER BY createdAt ASC")
    fun observeMessages(sessionId: String, userPublicKey: HexKey): Flow<List<DkgParticipantMessage>>

    @Query("SELECT COUNT(*) FROM DkgParticipantMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey AND kind = :kind")
    suspend fun countMessagesByKind(sessionId: String, userPublicKey: HexKey, kind: Kind): Int

    /** [participantPublicKey]'s message of [kind], as [userPublicKey] received it. */
    @Query("SELECT * FROM DkgParticipantMessage WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey AND kind = :kind AND participantPublicKey = :participantPublicKey")
    suspend fun getMessage(sessionId: String, userPublicKey: HexKey, kind: Kind, participantPublicKey: HexKey): DkgParticipantMessage?
}
