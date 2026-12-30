package mobi.giza.compose.managers

import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.extension.HostExtensions
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.AggregatedNonce
import fr.acinq.bitcoin.crypto.frost.IndividualNonce
import fr.acinq.bitcoin.crypto.frost.SecretNonce
import fr.acinq.bitcoin.crypto.frost.Session
import fr.acinq.bitcoin.crypto.frost.TweakCache
import fr.acinq.bitcoin.utils.Either
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.crypto.FrostSigningStateAuth
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.KeyOrigin
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.chronicle.ChronicleEvent
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxReplyManifest
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent

/**
 * Signs a nostr event with a group's FROST threshold key, in one of its rooms.
 *
 * The shape is [ChillDkgRitualManager]'s, deliberately: the member who proposes
 * a signature coordinates it, protocol messages travel on the kinds in
 * [FrostSigningEvents], each inbound message is persisted and then the session
 * is asked whether it can move, and every step is recomputed from stored inputs
 * so a device killed mid-round resumes on the next message. What that manager's
 * own notes say about being message-driven applies here unchanged.
 *
 * ### Two transports, because a group signs before it has a room
 *
 * Almost every signature is made in the group's admin room, and there a
 * signing message is an ordinary Marmot inner event needing no addressing of its
 * own: the room already exists, its membership is exactly the share holders, and
 * its id is derived from the key. One encrypted group event reaches everyone.
 *
 * The exception is the group's *first* signature. A room's `GroupKeyState` is
 * now signed before the room it is about is created -- see
 * `GroupKeyStateManager.propose` -- so that session runs wherever the ceremony
 * ran: the members' NIP-17 room for a group's own key, where there is no MLS
 * tree and a message goes out as one sealed gift wrap per member, and the
 * parent's Marmot room for a subgroup's, where it is an ordinary group event.
 * [broadcast] is the only place that knows the difference; everything above it
 * is the same protocol either way.
 *
 * ### What it signs as
 *
 * The room's own key, not the group's root threshold key. A signing session is
 * created with the [SharedKeyDerivation] cache for the path the room was derived
 * at, so the `pubkey` on every event a room signs is that room's id -- see
 * [SharedKeyDerivation.marmotGroupId], where those are one value. A reader
 * holding a signed dialect therefore needs no lookup to check it: the author
 * they expect is the id of the room they found it in.
 *
 * A session in a ceremony's own room signs as the room that ceremony's key
 * derives -- the admin room that does not exist yet -- which is the same rule
 * read forwards: what a group signs as is the room the signature belongs to.
 *
 * The path comes from the room, never from a proposal -- [signingPath] -- because
 * it decides which key the group signs as.
 *
 * ### It signs a batch
 *
 * A session carries one or more events as [FrostSigningItem] rows, and runs one
 * FROST instance per event in lockstep: one signer set, one aggregate per item,
 * one partial signature per item per signer, one approval. Four group events
 * whatever the size, instead of four per event.
 *
 * That is all the batching there is, and all there can be. A Schnorr partial
 * signature is `s = k + e·x` with `e = H(R‖P‖m)`, so two messages under one
 * nonce give two equations in one unknown and the secret share falls out; a
 * batch shares only what is outside that equation. Every item has its own seed,
 * its own aggregate and its own `Session`, and [joinPayload] is the only place
 * they travel together.
 *
 * Three things are genuinely different from a ceremony, and each of them is why
 * this is a separate manager rather than another branch of that one.
 *
 * ### It does not need everybody
 *
 * A DKG cannot finish until every member takes part; that is what makes the key.
 * Signing with a t-of-n key needs t, and waiting for n would throw away the
 * property the group ran a ceremony to get. So the coordinator waits for the
 * threshold to be reachable, picks a signer set, and says who is in it. Members
 * outside the set do nothing and are not stalling anything.
 *
 * The same arithmetic runs the other way. A member who refuses takes one of
 * the n away rather than ending the session, and it is abandoned only once
 * fewer than t are left who could still sign -- see [recordDecline]. In a
 * 2-of-3 group one refusal is nothing the other two cannot sign around; the
 * second is the one that ends it.
 *
 * ### Restart-safety is forced, not chosen
 *
 * `SecretNonce` cannot be serialised and refuses to be used twice. Storing the
 * randomness it is derived from and regenerating on demand is the only way a
 * signing session can survive the app closing -- and it is safe only because an
 * item signs one message and cannot be made to sign another. See
 * [FrostSigningSession] for the two rules that hold that in place; both are
 * enforced here, in [acceptProposal] and in [record].
 *
 * ### One approval, not three
 *
 * A DKG asks three times because each step publishes something different and
 * commits the member to something different. Here every step serves one
 * decision -- sign these events or do not -- and they are fixed before the
 * member is asked. A second prompt would be the same question again. That holds
 * for a batch only as long as the member can see every event in it before
 * answering, which is the screen's side of the bargain.
 */
object FrostSigningManager {
    private const val TAG = "FrostSigningManager"

    private val logger = Logger.withTag(TAG)

    /**
     * Reference-counted per-session lock serializing [advance] so two concurrent callers can never
     * race across signer-set settlement, nonce regeneration, partial-signature generation, and
     * nonce wipe, with zero eviction race and bounded memory (only active sessions live in the map).
     */
    private class SessionLockEntry(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
    )

    private val sessionLocksGuard = Mutex()
    private val sessionLocks = mutableMapOf<String, SessionLockEntry>()

    internal var beforeCompleteCommitForTest: (suspend (FrostSigningSession) -> Unit)? = null
    internal var afterCompletionCommitForTest: (suspend (FrostSigningSession) -> Unit)? = null
    internal var beforeFailureCommitForTest: (suspend (FrostSigningSession) -> Unit)? = null
    internal var afterFailurePersistForTest: (() -> Unit)? = null
    /** Runs once a proposal has been checked and found to name no session yet, before one is filed. */
    internal var afterProposalUnknownForTest: (suspend (String) -> Unit)? = null
    /** Runs as a proposal is about to wait on its session's lock. */
    internal var beforeProposalLockForTest: (suspend (String) -> Unit)? = null
    /** Runs once a proposal holds the writer connection, before it takes its session's lock. */
    internal var insideProposalWriterForTest: (suspend (String) -> Unit)? = null
    /** Runs as a session's work is about to take the writer connection, before its lock. */
    internal var beforeSessionWriterForTest: (suspend (String) -> Unit)? = null
    /** Runs first thing inside a session's lock. */
    internal var insideSessionLockForTest: (suspend (String) -> Unit)? = null

    /**
     * Runs [block] holding the database's writer connection and then [sessionId]'s lock, in that
     * order at every entry. An arriving message already holds the writer when it gets here -- its
     * store is a transaction -- so a session's work that took the lock first and the writer at its
     * first write waited on the message while the message waited on it, and with the writer pinned
     * every write in the app stopped. Inside a caller's writer connection this is that connection.
     */
    private suspend fun <T> withSessionLock(database: GizaDatabase, sessionId: String, block: suspend () -> T): T {
        beforeSessionWriterForTest?.invoke(sessionId)
        return database.useWriterConnection { lockedSession(sessionId, block) }
    }

    private suspend fun <T> lockedSession(sessionId: String, block: suspend () -> T): T {
        val entry = sessionLocksGuard.withLock {
            sessionLocks.getOrPut(sessionId) { SessionLockEntry() }.also { it.waiters += 1 }
        }
        try {
            return entry.mutex.withLock {
                insideSessionLockForTest?.invoke(sessionId)
                block()
            }
        } finally {
            sessionLocksGuard.withLock {
                entry.waiters -= 1
                if (entry.waiters == 0 && sessionLocks[sessionId] === entry) {
                    sessionLocks.remove(sessionId)
                }
            }
        }
    }

    /**
     * The most events one session will sign.
     *
     * Enforced when proposing, and again -- independently -- when a proposal
     * arrives. The second check is the one that matters. A proposal is the only
     * place in this protocol where a remote party decides how much work everybody
     * else does: k native key generations, k signatures, and a group event
     * carrying k payloads, all from a single message. Until batching that was
     * bounded by never being more than one.
     *
     * Sized against what a group event will carry rather than picked round. A
     * signer's nonce message is k * 133 bytes of hex and commas and their partial
     * message k * 65, neither of which binds; the proposal carries k whole
     * events, which does.
     */
    const val MAX_BATCH_SIZE: Int = 64

    /**
     * The most a proposal may weigh, measured as it travels: JSON-escaped, as an
     * inner event's `content` (ChronicleEvent.escapedByteSize).
     *
     * [MAX_BATCH_SIZE] counts events, not bytes. Sixty-four relay lists are a few
     * KiB and sixty-four chapters of a document a few hundred, and a proposal too
     * big for the group event that carries it used to go out anyway and stall with
     * nothing said (Mantra, dbc794061). The chronicle page's bound, for the
     * chronicle's reason: a conformant Marmot decoder refuses an app payload over
     * 64 KiB, and the proposal rides inside one with the envelope around it.
     */
    const val MAX_PROPOSAL_BYTES: Int = ChronicleEvent.MAX_PAGE_BYTES

    /**
     * The most a proposal may weigh on arrival, measured as [MAX_PROPOSAL_BYTES]
     * is. Looser than what this device sends, on purpose: it is the bound a Marmot
     * decoder already holds a whole payload to (`MarmotJson.MAX_INPUT_BYTES`), so a
     * proposal from an older build that decoded is not refused here and split the
     * group; and it bounds a proposal that came by gift wrap, which no such decoder
     * saw.
     */
    const val MAX_ARRIVING_PROPOSAL_BYTES: Int = 64 * 1024

    /**
     * The reason a device gives for declining a session at a generation of the
     * key's shares it holds nothing of (docs/frost-share-refresh.md). Read by
     * other devices as the reason in a decline, like [WalletRefusal.REASON].
     */
    const val GENERATION_REFUSAL: String = "Holds no share of the generation this signs with"

    /**
     * How many seconds [broadcast] will step forward looking for an unused
     * outbound row id before giving up and publishing nothing.
     *
     * Only a repeat can collide at all -- a first publish differs from every
     * stored row in its content or its kind -- so this is the number of times
     * the same message can be re-published within one second. Four is past
     * anything a person pressing a button can do, and the cooldown on
     * `FrostSigningSession.resentAt` keeps it far from the limit.
     */
    private const val MAX_ID_SEARCH: Int = 4

    /**
     * How long after a resend the coordinator may send another.
     *
     * A resend is a publish. Without a floor under it a control that repeats a
     * 64-event proposal becomes a control that fills a room with them, and two
     * taps inside one second collide on the outbound row id -- see [broadcast].
     * Long enough that a second knock means a person decided to knock again,
     * short enough to be useful while somebody is watching the screen.
     */
    val RESEND_COOLDOWN: Duration = 5.minutes

    /**
     * How long [resendAll] waits between one session and the next.
     *
     * A resend publishes two messages, which is a burst the room is known to
     * survive -- `MlsGroupCache` covers a burst decrypted in one sync, and
     * [resend] keeps to two deliberately for that reason. Asking again about
     * three proposals at once is six, outside the budget somebody set with a bug
     * attached to it, so the sessions are spaced instead of the budget being
     * quietly raised.
     *
     * One second because that is the resolution the protocol works in.
     * `created_at` is stored to the second, relays offer no ordering, and "two
     * events published in the same second race, and exactly one survives" is how
     * a proposal was lost once already -- see `MlsGroupCache`. A second between
     * sessions puts each one's pair in a second of its own.
     */
    val RESEND_SPACING: Duration = 1.seconds

    /**
     * The kinds a member authors for a session, and so the ones [republishOwn]
     * may repeat. Everything else on the session is the coordinator's.
     */
    private val OWN_KINDS: List<Kind> = listOf(
        FrostSigningEvents.NONCE,
        FrostSigningEvents.PARTIAL_SIGNATURE,
        FrostSigningEvents.DECLINE
    )

    /**
     * Opens a signing session, making this device the coordinator.
     *
     * The event is signed as it stands apart from its `pubkey`, which is
     * replaced with the group's key: a signature over an event claiming
     * somebody else's author would verify against nothing.
     *
     * [key] names the ceremony to sign under, for the one caller that knows it
     * before the room does: `GroupKeyStateManager.propose`, whose whole job is to
     * establish the answer [completedKey] would otherwise look up -- a room
     * proposing its own key state cannot be asked which key it signs with.
     * Everybody else leaves it null and is resolved from the room, which is the
     * only form that cannot name a ceremony the room has nothing to do with.
     *
     * Even then it is taken only if this device actually holds a share of it, so
     * naming one cannot talk the session into signing with material it has not
     * got; anything else falls back as though none was given.
     */
    suspend fun proposeSigning(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        key: DkgSession? = null,
        createdAt: Long = Clock.System.now().epochSeconds,
        autoApproveCoordinator: Boolean = true,
    ): FrostSigningSession = proposeSigningBatch(
        database = database,
        localChatRoom = localChatRoom,
        userPublicKey = userPublicKey,
        events = listOf(EventTemplate<Event>(createdAt, kind, tags, content)),
        key = key,
        autoApproveCoordinator = autoApproveCoordinator,
    )

    /**
     * Opens a session over several events at once, making this device the
     * coordinator.
     *
     * One ceremony, one signer set, one approval and four group events, whatever
     * the size -- but k independent FROST instances underneath, because that is
     * the only thing a batch can be. See [FrostSigningItem] for why.
     *
     * A batch is all-or-nothing: if any item cannot be aggregated the session
     * fails and none of its events are applied. That makes a batch **only as
     * available as its worst item**, so events that do not belong together
     * should not be proposed together.
     *
     * A failed batch is retried by proposing a *new* one, never by re-proposing
     * this session. Its items' nonce seeds have already been published against an
     * aggregate; reusing any of them for a second attempt would produce two
     * partial signatures over one secret nonce, which is how a share is
     * extracted. [itemsOver] mints fresh seeds precisely so that a retry is a new
     * session by construction.
     */
    suspend fun proposeSigningBatch(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        events: List<EventTemplate<*>>,
        key: DkgSession? = null,
        proposalTags: Array<Array<String>> = emptyArray(),
        autoApproveCoordinator: Boolean = true,
    ): FrostSigningSession = proposeSigningBatch(
        database = database,
        localChatRoom = localChatRoom,
        userPublicKey = userPublicKey,
        lead = events.firstOrNull()
            ?: throw IllegalArgumentException("A signing session must be given something to sign"),
        dependents = { events.drop(1) },
        proposalTags = proposalTags,
        key = key,
        autoApproveCoordinator = autoApproveCoordinator,
    )

    /**
     * Opens a session over an event and the events that name it.
     *
     * The flat form above cannot express this. A chunk carries the id of the
     * chapter it belongs to, and that id is not knowable to a caller: it is a
     * hash over the *group's* key at the *room's* derivation path, and neither
     * is resolved until this function runs. A caller that computed it anyway
     * would be recomputing [signingPath], which is the one input in this
     * protocol that must never come from a proposer -- the path decides which
     * key the group signs as.
     *
     * So [lead] is built here and handed to [dependents], which returns the
     * events that reference it. Every id in the batch then comes from one place,
     * and an item naming a chapter nobody signed is not a mistake that can be
     * made rather than one that has to be tested for.
     *
     * The lead is item 0, so it is applied before anything that names it -- a
     * chunk row whose chapter does not exist yet is a foreign key violation.
     */
    suspend fun proposeSigningBatch(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        lead: EventTemplate<*>,
        dependents: (lead: Event) -> List<EventTemplate<*>>,
        key: DkgSession? = null,
        /**
         * Tags the proposal rumor carries beside the events, for what a signer needs to check
         * them and the signed events must not show: a confederation statement and the inbox manifest
         * (docs/confederation-without-coordinator.md, D6). Inside the group's encryption like the rest of it.
         */
        proposalTags: Array<Array<String>> = emptyArray(),
        autoApproveCoordinator: Boolean = true,
    ): FrostSigningSession {
        // A host kind that stays on the device is never put to a group to sign.
        mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(lead.kind, "a group signing proposal")
        // A stored key is named or nothing: falling back to the room's key would sign as the
        // group what the proposer meant to sign as the stored npub.
        if (key?.origin == KeyOrigin.DEALT && !(key.stage == DkgRitualStage.COMPLETE && ShareGenerations.canSign(database, key))) {
            throw IllegalStateException("This device holds no share of the stored key ${key.id}")
        }
        val ceremony = key?.takeIf { it.stage == DkgRitualStage.COMPLETE && ShareGenerations.canSign(database, it) }
            ?: completedKey(database, localChatRoom.chatRoom.id, userPublicKey)
            ?: throw IllegalStateException("This group has no shared key to sign with")

        // The generation the group signs with now. Every signer has to sign with
        // a share of this one, so the session names it and is fixed to it.
        val shares = ShareGenerations.active(database, ceremony)
        val signerId = shares.signerIds[userPublicKey]
            ?: throw IllegalStateException(
                "This device holds no share of generation ${shares.generation} of ceremony ${ceremony.id}"
            )

        val path = signingPath(database, localChatRoom, ceremony)
        val unsignedEventOf = { template: EventTemplate<*> ->
            unsignedEventOf(
                key = ceremony,
                path = path,
                kind = template.kind,
                tags = template.tags,
                content = template.content,
                createdAt = template.createdAt
            )
        }

        val leadEvent = unsignedEventOf(lead)
        val unsignedEvents = listOf(leadEvent) + dependents(leadEvent).map(unsignedEventOf)
        unsignedEvents.forEach {
            mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(it.kind, "a group signing proposal")
        }

        require(unsignedEvents.size <= MAX_BATCH_SIZE) {
            "A signing session will sign at most $MAX_BATCH_SIZE events, not ${unsignedEvents.size}"
        }
        val proposalContent = FrostSigningEvents.encodeProposal(unsignedEvents)
        val proposalBytes = ChronicleEvent.escapedByteSize(proposalContent)
        require(proposalBytes <= MAX_PROPOSAL_BYTES) {
            "A signing proposal carries at most $MAX_PROPOSAL_BYTES bytes, not $proposalBytes"
        }
        // What every signer would decline, refused before anybody is asked.
        StoredSecretRefusal.of(database, ceremony, unsignedEvents, localChatRoom.chatRoom.id)?.let { throw IllegalStateException(it) }
        // And what no reader would show (docs/group-nostr-profile-and-posts.md, D5): proposing is
        // the proposer's approval, so without this the session below would be approved and
        // advanced -- this device's nonce and all -- over an event its own signer declines.
        GroupStatementRefusal.of(unsignedEvents)?.let { why -> throw IllegalStateException("The proposal $why") }

        val sessionId = RandomInstance.bytes(32).toHex()
        // One second for the row and the proposal it publishes (Curare's F2): every receiver dates its
        // session by the proposal's created_at, so the proposer's list sorts the same as theirs.
        val proposedAt = Instant.fromEpochSeconds(Clock.System.now().epochSeconds)

        val session = FrostSigningSession(
            id = sessionId,
            chatRoomId = localChatRoom.chatRoom.id,
            coordinatorPublicKey = userPublicKey,
            userPublicKey = userPublicKey,
            dkgSessionId = ceremony.id,
            threshold = ceremony.threshold,
            // The table's size, not the ceremony's: an enrollment adds an id
            // (docs/member-admin-promotion.md, Phase 8).
            participantCount = shares.publicShares?.size ?: ceremony.participantCount,
            signerId = signerId,
            derivationPath = path?.let(SharedKeyDerivation::formatPath),
            generation = shares.generation,
            // Interactive human proposals agree on submission; external NIP-46 bunker
            // proposals leave signApprovedAt null so the bunker host must explicitly approve.
            signApprovedAt = if (autoApproveCoordinator) proposedAt else null,
            createdAt = proposedAt,
        )
        database.frostSigningSessionDao().upsertSessionAndItems(session, itemsOver(sessionId, userPublicKey, unsignedEvents))
        announceStarted(database, session)

        logger.i(
            "Proposing signature $sessionId over ${describe(unsignedEvents.size)} " +
                "(${unsignedEvents.joinToString { it.id.take(8) }}) with key ${ceremony.id}"
        )

        broadcast(
            database = database,
            localChatRoom = localChatRoom,
            session = session,
            kind = FrostSigningEvents.PROPOSAL,
            content = proposalContent,
            includeKey = true,
            extraTags = proposalTags,
            at = proposedAt,
        )

        advance(database, localChatRoom, sessionId, userPublicKey)

        return session
    }

    /**
     * Feeds one inbound signing message in and advances the session as far as it
     * will go. Safe to call twice with the same message: every write is keyed
     * and every step recomputed from stored inputs.
     */
    suspend fun processSigningPayload(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        /**
         * This device's nostr key, for the one check that needs it: opening a message's
         * manifest with the host key it derives (docs/group-threshold-ecdh.md, D13). Without
         * it a batch of seals is held rather than asked about.
         */
        nostrPrivateKey: ByteArray? = null,
    ) {
        val sessionId = FrostSigningEvents.parseSessionId(innerEvent.tags)
        if (sessionId == null) {
            logger.w("FROST payload ${innerEvent.id} has no session tag; dropping")
            return
        }
        // A proposal asks this under its session's lock, in [acceptProposal], where the answer
        // cannot change before it is acted on.
        if (innerEvent.kind != FrostSigningEvents.PROPOSAL && isScrubbedReplay(database, sessionId, userPublicKey)) {
            logger.i("Signing session $sessionId carries an expired group message; ignoring its replayed proposal")
            return
        }

        val session = if (innerEvent.kind == FrostSigningEvents.PROPOSAL) {
            acceptProposal(
                database = database,
                localChatRoom = localChatRoom,
                innerEvent = innerEvent,
                sessionId = sessionId,
                userPublicKey = userPublicKey,
                nostrPrivateKey = nostrPrivateKey,
            )
        } else if (innerEvent.kind == FrostSigningEvents.TRANSACTION_PROPOSAL) {
            declineWalletProposal(
                database = database,
                localChatRoom = localChatRoom,
                innerEvent = innerEvent,
                sessionId = sessionId,
                userPublicKey = userPublicKey,
                subject = if (FrostSigningEvents.isSweep(innerEvent.tags)) FrostSigningSubject.SWEEP else FrostSigningSubject.TRANSACTION
            )
        } else {
            // Not knowing the session is normal: a member catching up applies a
            // group's backlog in whatever order the epochs decrypt, so a nonce can
            // land before the proposal that asks for it. The inner event is already
            // stored, and [acceptProposal] replays it once the proposal turns up.
            database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey)
        }

        if (session == null) {
            logger.i("No signing session $sessionId for kind ${innerEvent.kind}; leaving it stored")
            return
        }

        if (session.chatRoomId != localChatRoom.chatRoom.id) {
            logger.w("Signing payload $sessionId arrived in room ${localChatRoom.chatRoom.id} but belongs to room ${session.chatRoomId}; dropping")
            return
        }

        val sessionKey = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey)
        if (sessionKey != null && isCrossRoomDealtKey(sessionKey, session.chatRoomId)) {
            failCrossRoomDealtSession(database, session)
            return
        }

        // A transaction or a sweep is a wallet's to sign, and Giza declines every one
        // (docs/giza-wallet-removal.md, Phase 1). Filed first, serialized under the session lock
        // so it cannot race a concurrent decision and produce contradictory markers.
        if (FrostSigningEvents.isProposal(innerEvent.kind)) {
            declineIfWallet(database, session)
        }

        // The other answer a device can give on its owner's behalf, and only to one
        // question: what the room a ceremony it finished signs with, or a rotation
        // it completed. For that there is exactly one true statement, and
        // `vouchesFor` signs nothing else -- any other proposal, a key state
        // included, is asked about as before. docs/automatic-key-ceremony.md,
        // Phase 7, and docs/rotate-shares-single-approval.md, Phase 5.
        // A rotation's key state can arrive before the rotation completes here, and
        // is asked again then ([resumeAt]).
        if (FrostSigningEvents.isProposal(innerEvent.kind)) approveIfVouched(database, session)

        if (session.stage == FrostSigningStage.FAILED) {
            logger.i("Session $sessionId already failed; ignoring kind ${innerEvent.kind}")
            return
        }

        // A resent proposal can carry the coordinator saying it has heard nothing
        // from this device. If it has, this device says it again -- the same
        // bytes, under its own key, because nobody else can send them for it.
        //
        // Ahead of [record] and [advance] so that a nonce lost on its way to the
        // coordinator goes out on the same pass that learns it was lost. Only
        // from the coordinator, and only messages already on file: see
        // [republishOwn].
        if (FrostSigningEvents.isProposal(innerEvent.kind) &&
            innerEvent.pubKey == session.coordinatorPublicKey &&
            FrostSigningEvents.parseSilentMembers(innerEvent.tags)
                ?.contains(session.userPublicKey) == true
        ) {
            republishOwn(database, localChatRoom, session)
        }

        if (!record(database, session, innerEvent)) return

        advance(database, localChatRoom, session.id, session.userPublicKey)
    }

    /**
     * Files a proposal over a transaction or a sweep as a session this device has
     * declined, without reading what it spends: Giza signs neither, and can no longer
     * check either (docs/giza-wallet-removal.md). [advance] publishes the decline, so
     * the group counts it rather than waiting. Null for a proposal this device could
     * not have signed anyway -- a key it does not hold -- which is dropped as before.
     */
    private suspend fun declineWalletProposal(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        sessionId: String,
        userPublicKey: HexKey,
        subject: FrostSigningSubject
    ): FrostSigningSession? {
        database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey)?.let { return it }

        val key = FrostSigningEvents.parseKey(innerEvent.tags)
            ?.let { database.dkgSessionDao().getSessionById(it, userPublicKey) }
            ?.takeIf { it.stage == DkgRitualStage.COMPLETE }
            ?: return null
        if (isCrossRoomDealtKey(key, localChatRoom.chatRoom.id)) {
            logger.w("Wallet proposal $sessionId names a dealt key from another room; dropping before filing it")
            return null
        }
        val signerId = signerIdOf(database, key, userPublicKey) ?: return null

        logger.w("Signing proposal $sessionId is a wallet's ($subject); declining")
        val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path = null)
            .copy(subject = subject, signDeclinedAt = Clock.System.now())
        database.frostSigningSessionDao().upsert(declined)
        announceStarted(database, declined)
        return declined
    }

    private fun newSession(
        sessionId: String,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        key: DkgSession,
        signerId: Int,
        path: List<Long>?,
        generation: Int = 0,
        participantCount: Int = key.participantCount,
    ) = FrostSigningSession(
        id = sessionId,
        chatRoomId = localChatRoom.chatRoom.id,
        // Whoever proposes coordinates. Aggregating nonces and partial
        // signatures gives no power over the outcome -- a wrong aggregate
        // produces a signature that does not verify, not a forged one.
        coordinatorPublicKey = innerEvent.pubKey,
        userPublicKey = userPublicKey,
        dkgSessionId = key.id,
        threshold = key.threshold,
        participantCount = participantCount,
        signerId = signerId,
        derivationPath = path?.let(SharedKeyDerivation::formatPath),
        generation = generation,
        // Dated by the proposal, not by its arrival, which differs on every device and in a backlog
        // ties to the second (Curare's F2). Capped at now, so a proposal from the future cannot sit
        // above everything after it.
        createdAt = minOf(Instant.fromEpochSeconds(innerEvent.createdAt), Clock.System.now()),
    )

    private fun isCrossRoomDealtKey(
        key: DkgSession,
        sessionChatRoomId: String,
    ): Boolean =
        key.origin == KeyOrigin.DEALT && key.chatRoomId != sessionChatRoomId

    private suspend fun failCrossRoomDealtSession(
        database: GizaDatabase,
        session: FrostSigningSession,
    ) {
        if (session.stage == FrostSigningStage.COMPLETE || session.stage == FrostSigningStage.FAILED) return
        logger.w("Signing session ${session.id} references dealt key ${session.dkgSessionId} belonging to another group; failing locally")
        val failed = settleSession(
            database = database,
            session = session,
            stage = FrostSigningStage.FAILED,
            failureReason = "A stored key belonging to another group",
        )
        if (failed != null) database.scrubFreedPages()
    }

    /**
     * Records a proposal. Returns the session, whether it was just created or
     * already known.
     *
     * Publishes nothing: a signature is the one thing a group's key exists to
     * produce, so a relay delivering an event to a phone in a pocket must not be
     * enough to make it happen.
     */
    private suspend fun acceptProposal(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        sessionId: String,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray? = null,
    ): FrostSigningSession? {
        var recorded: FrostSigningSession? = null
        beforeProposalLockForTest?.invoke(sessionId)
        // Checked and filed as one step. The live copy of a proposal and a stored one being
        // recovered could each find no session and each file one, the second over whatever the
        // first had started -- its nonces, its approval. The writer is taken here, before the hook a
        // test holds it at; [withSessionLock] takes it again, which inside it is the same connection.
        val session = database.useWriterConnection {
            insideProposalWriterForTest?.invoke(sessionId)
            withSessionLock(database, sessionId) {
                if (isScrubbedReplay(database, sessionId, userPublicKey)) {
                    logger.i("Signing session $sessionId carries an expired group message; ignoring its replayed proposal")
                    null
                } else {
                    recordProposal(database, localChatRoom, innerEvent, sessionId, userPublicKey, nostrPrivateKey) { recorded = it }
                }
            }
        }
        // Outside the lock: a replayed message advances the session, which takes it.
        recorded?.let { replayStoredMessages(database, localChatRoom, it) }
        return session
    }

    private suspend fun isScrubbedReplay(database: GizaDatabase, sessionId: String, userPublicKey: HexKey): Boolean =
        database.groupDmScrubJobDao().hasSigningSession(sessionId) &&
            database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey) == null

    /**
     * [acceptProposal]'s check and filing, under the session's lock. [onRecorded] is handed a
     * session just filed to be asked about, whose earlier messages are replayed once the lock is
     * released.
     */
    private suspend fun recordProposal(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        sessionId: String,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray?,
        onRecorded: (FrostSigningSession) -> Unit,
    ): FrostSigningSession? {
        // Before anything reads it, a session this device already holds included: a re-proposal is
        // decoded to be compared, and how much this device holds and hashes is the thing bounded.
        val arrivingBytes = ChronicleEvent.escapedByteSize(innerEvent.content)
        if (arrivingBytes > MAX_ARRIVING_PROPOSAL_BYTES) {
            logger.w(
                "Signing proposal $sessionId carries $arrivingBytes bytes, " +
                    "more than the $MAX_ARRIVING_PROPOSAL_BYTES this device will take; dropping"
            )
            return null
        }
        // This profile's row: two profiles in one group are two signers (docs/two-profiles-in-one-group.md, D3).
        database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey)?.let { existing ->
            if (existing.chatRoomId != localChatRoom.chatRoom.id) {
                logger.w("Signing proposal $sessionId arrived in room ${localChatRoom.chatRoom.id} but belongs to room ${existing.chatRoomId}; dropping")
                return null
            }
            val existingKey = database.dkgSessionDao().getSessionById(existing.dkgSessionId, existing.userPublicKey)
            if (existingKey != null && isCrossRoomDealtKey(existingKey, existing.chatRoomId)) {
                failCrossRoomDealtSession(database, existing)
                return null
            }
            // The events a session signs are fixed at creation. A second proposal
            // under the same id carrying different ones is either a mistake or an
            // attempt to get two signatures out of one secret nonce, which is how
            // a share is extracted -- so it is refused, not applied.
            val proposed = FrostSigningEvents.decodeProposal(innerEvent.content)
            val signing = database.frostSigningSessionDao().getItems(sessionId, userPublicKey).map { it.eventId }
            if (proposed != null && signing != proposed.map { it.id }) {
                logger.w(
                    "Session $sessionId re-proposed with ${describe(proposed.size)} " +
                        "(${proposed.joinToString { it.id.take(8) }}), but it is already signing " +
                        "${signing.joinToString { it.take(8) }}; ignoring"
                )
            }
            return existing
        }
        afterProposalUnknownForTest?.invoke(sessionId)

        val dkgSessionId = FrostSigningEvents.parseKey(innerEvent.tags)
        if (dkgSessionId == null) {
            logger.w("Signing proposal $sessionId names no key; dropping")
            return null
        }

        val key = database.dkgSessionDao().getSessionById(dkgSessionId, userPublicKey)
        if (key == null || key.stage != DkgRitualStage.COMPLETE) {
            logger.w("Signing proposal $sessionId names key $dkgSessionId, which this device does not hold; dropping")
            return null
        }
        if (key.origin == KeyOrigin.DEALT && key.chatRoomId != localChatRoom.chatRoom.id) {
            logger.w("Signing proposal $sessionId names dealt key $dkgSessionId belonging to another group; dropping")
            return null
        }

        val signerId = signerIdOf(database, key, userPublicKey)
        if (signerId == null) {
            logger.w("Signing proposal $sessionId is for a ceremony this device did not take part in; dropping")
            return null
        }

        val generation = FrostSigningEvents.parseGeneration(innerEvent.tags)

        val proposed = FrostSigningEvents.decodeProposal(innerEvent.content)
        if (proposed == null) {
            logger.w("Signing proposal $sessionId does not carry any events; dropping")
            return null
        }

        // Checked here as well as when proposing, because this is where a remote
        // party gets to decide how much work this device does. See [MAX_BATCH_SIZE].
        if (proposed.size > MAX_BATCH_SIZE) {
            logger.w(
                "Signing proposal $sessionId asks for ${proposed.size} events, " +
                    "more than the $MAX_BATCH_SIZE this device will sign at once; dropping"
            )
            return null
        }

        // Rebuilt from the event's own fields rather than trusted. The id is the
        // 32 bytes every signer puts their share behind, so taking the proposer's
        // word for it would let them have the group sign one thing while being
        // shown another.
        //
        // The author it is rebuilt under comes from this device's own reading of
        // the room, for the same reason. A proposer who could choose the path
        // could choose the key the group signs as, and every signer would put
        // their share behind an author none of them checked.
        val path = signingPath(database, localChatRoom, key)
        // `n` is the generation's table, which an enrollment grows
        // (docs/member-admin-promotion.md, Phase 8); the ceremony's count otherwise.
        val n = generation?.let { ShareGenerations.at(database, key, it) }?.publicShares?.size ?: key.participantCount
        val unsignedEvents = proposed.map { event ->
            unsignedEventOf(
                key = key,
                path = path,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                createdAt = event.createdAt
            )
        }

        // All of them or none. A batch's length is what every later payload is
        // checked against, so quietly dropping one bad event would leave a session
        // that rejects every signer's contribution for being the wrong size --
        // a stall with nothing to blame it on.
        unsignedEvents.forEachIndexed { index, rebuilt ->
            if (rebuilt.id != proposed[index].id) {
                logger.w(
                    "Signing proposal $sessionId carries id ${proposed[index].id} at $index " +
                        "but its fields hash to ${rebuilt.id}; dropping"
                )
                return null
            }
        }

        // A wallet's to sign: declined on arrival, and said out loud so the group
        // counts it. Giza can no longer check a spend, a member wallet or a guarded
        // subgroup, and a device that signs what it cannot check is a rubber stamp.
        // Filed as a session so that [advance] publishes the decline the way it
        // publishes any other -- and again after a crash, until a copy is on file.
        // docs/giza-wallet-removal.md, Phase 1.
        // A host that claims a kind decides it with its own check instead (docs/giza-library.md, D7).
        UnclaimedProposalRefusal.of(unsignedEvents, HostExtensions.current)?.let { refusal ->
            logger.w("Signing proposal $sessionId ${refusal.detail}; declining")
            val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: 0, participantCount = n)
                .copy(signDeclinedAt = Clock.System.now())
            database.frostSigningSessionDao().upsertSessionAndItems(declined, itemsOver(sessionId, userPublicKey, unsignedEvents))
            announceStarted(database, declined)
            return declined
        }

        // A profile or a post that nothing would show once signed: a kind:0 that is
        // not a profile, a kind:1 with nothing in it. Declined on arrival for the
        // wallet's reason -- Giza signs only what it can check -- and filed the same
        // way, so the decline goes out through [advance].
        // docs/group-nostr-profile-and-posts.md, D5.
        GroupStatementRefusal.of(unsignedEvents)?.let { why ->
            logger.w("Signing proposal $sessionId $why; declining")
            val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: 0, participantCount = n)
                .copy(signDeclinedAt = Clock.System.now())
            database.frostSigningSessionDao().upsertSessionAndItems(declined, itemsOver(sessionId, userPublicKey, unsignedEvents))
            announceStarted(database, declined)
            return declined
        }

        // A secret stored with the group: a record or retirement that names the deal this
        // device checked, and nothing else. docs/group-stored-secrets.md, D7.
        StoredSecretRefusal.of(database, key, unsignedEvents, localChatRoom.chatRoom.id)?.let { why ->
            logger.w("Signing proposal $sessionId $why; declining")
            val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: 0, participantCount = n)
                .copy(signDeclinedAt = Clock.System.now())
            database.frostSigningSessionDao().upsertSessionAndItems(declined, itemsOver(sessionId, userPublicKey, unsignedEvents))
            announceStarted(database, declined)
            return declined
        }

        // A message the group would send: every signer reads it first, and declines one
        // it cannot read or that says different things to different people. One still
        // waiting on a recipient's key is held, stored, and asked once the key is made.
        // docs/group-threshold-ecdh.md, D13.
        var groupDm: GroupDmRefusal.Verdict.Readable? = null
        if (GroupDmRefusal.involves(unsignedEvents)) {
            when (val verdict = GroupDmRefusal.check(database, localChatRoom, innerEvent.pubKey, unsignedEvents, innerEvent.tags, userPublicKey, nostrPrivateKey)) {
                is GroupDmRefusal.Verdict.Declined -> {
                    logger.w("Signing proposal $sessionId: a message from the group ${verdict.why}; declining")
                    val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: 0, participantCount = n)
                        .copy(signDeclinedAt = Clock.System.now())
                    database.frostSigningSessionDao().upsertSessionAndItems(declined, itemsOver(sessionId, userPublicKey, unsignedEvents))
                    announceStarted(database, declined)
                    return declined
                }
                GroupDmRefusal.Verdict.Waiting -> {
                    logger.i("Signing proposal $sessionId: waiting on a recipient's key before asking")
                    return null
                }
                is GroupDmRefusal.Verdict.Readable -> groupDm = verdict
            }
        }

        // A change to a governed room whose commit does not say what its statement
        // says -- or that the group's door would refuse anyway -- is declined before
        // anybody is asked, for the wallet's reason: a device that signs what it
        // cannot stand behind is a rubber stamp. docs/member-admin-promotion.md, Phase 5.
        unsignedEvents.firstOrNull { it.kind == GovernanceStatementEvent.KIND }?.let { statement ->
            GovernanceManager.refusalOf(database, localChatRoom, statement)?.let { why ->
                logger.w("Signing proposal $sessionId carries a change that is refused: $why; declining")
                val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: 0, participantCount = n)
                    .copy(signDeclinedAt = Clock.System.now())
                database.frostSigningSessionDao().upsertSessionAndItems(declined, itemsOver(sessionId, userPublicKey, unsignedEvents))
                announceStarted(database, declined)
                return declined
            }
        }

        // A confederation's statement this device can check and finds wrong -- seals that do
        // not all hold it, an admin list that is not this group's, a proposal already answered
        // -- is declined before anybody is asked. What it carries to be checked with is kept
        // either way, since approval checks again.
        // docs/confederation-without-coordinator.md, D6.
        val inboxManifest = InboxReplyManifest.sealedIn(innerEvent.tags)
        val confederation = ConfederationRefusal.Carried.from(innerEvent.tags)
            .takeIf { ConfederationRefusal.involves(unsignedEvents, it) }
        confederation?.let { carried ->
            ConfederationRefusal.of(database, localChatRoom.chatRoom.id, userPublicKey, unsignedEvents, carried, inboxManifest)
        }?.let { why ->
            logger.w("Signing proposal $sessionId: $why")
            val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: 0, participantCount = n)
                .copy(signDeclinedAt = Clock.System.now())
            database.frostSigningSessionDao().upsertSessionAndItems(declined, itemsOver(sessionId, userPublicKey, unsignedEvents))
            ConfederationRefusal.remember(database, sessionId, userPublicKey, confederation, why)
            announceStarted(database, declined)
            return declined
        }

        // The group's inbox: an announcement of a key its admins did not make together, or
        // of one since replaced, or relays a stranger could not reach, is declined before
        // anybody is asked. docs/group-inbox.md, D5.
        // A reply from the group's inbox carries its manifest beside the seals (D11), kept so
        // approval can read the reply again and the signed seals can be sent. A confederation's
        // statement carries one too, and is the confederation's refusal's to read, above.
        if (confederation == null && InboxRefusal.involves(unsignedEvents)) {
            when (val verdict = InboxRefusal.check(database, localChatRoom, userPublicKey, unsignedEvents, inboxManifest)) {
                is InboxRefusal.Verdict.Refuse -> {
                    logger.w("Signing proposal $sessionId: ${verdict.reason}")
                    val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: 0, participantCount = n)
                        .copy(signDeclinedAt = Clock.System.now())
                    database.frostSigningSessionDao().upsertSessionAndItems(declined, itemsOver(sessionId, userPublicKey, unsignedEvents))
                    InboxRefusal.remember(database, sessionId, localChatRoom.chatRoom.id, verdict.reason, inboxManifest)
                    announceStarted(database, declined)
                    return declined
                }
                InboxRefusal.Verdict.Allow, InboxRefusal.Verdict.Pending -> Unit
            }
        }

        // A share of the generation the proposal names, or a refusal said out loud.
        // Signing with any other generation's share would put a partial signature
        // behind the wrong public share -- it cannot aggregate -- and staying
        // silent would leave the group waiting on a member who cannot help.
        // Withheld from a refresh, or never told of one, this device declines.
        // docs/frost-share-refresh.md, Phase 6.
        val signable = generation?.let { ShareGenerations.at(database, key, it) }
        // A generation this device has confirmed and is waiting on the
        // certificate for is not one it lacks: the proposal routinely arrives
        // first, since the coordinator asks the group to sign the moment its own
        // refresh completes. The session waits, and the refresh resumes it when
        // the generation activates (ShareRefreshManager).
        val awaitingCertificate = generation != null && signable == null &&
            database.keyShareDao().getGeneration(key.id, key.userPublicKey, generation)?.state == ShareGenerationState.PENDING
        if (!awaitingCertificate &&
            (generation == null || signable?.secretShare == null || signable.signerIds[userPublicKey] == null)
        ) {
            logger.w(
                "Signing proposal $sessionId signs with generation ${generation ?: "(unreadable)"} of key " +
                    "${key.id}, of which this device holds no share; declining"
            )
            // An unreadable tag is filed as -1: no generation, so nothing reads it as a
            // share this device holds, and the decline says why.
            val declined = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: -1, participantCount = n)
                .copy(signDeclinedAt = Clock.System.now())
            database.frostSigningSessionDao().upsertSessionAndItems(declined, itemsOver(sessionId, userPublicKey, unsignedEvents))
            announceStarted(database, declined)
            return declined
        }

        unsignedEvents.forEach { rebuilt ->
            if (rebuilt.kind != GroupKeyStateEvent.KIND) return@forEach
            SubgroupManager.refuseKeyState(key, rebuilt)?.let { reason ->
                logger.w("Signing proposal $sessionId carries a key state that $reason; dropping")
                return null
            }
        }

        val session = newSession(sessionId, localChatRoom, innerEvent, userPublicKey, key, signerId, path, generation ?: 0, participantCount = n)
        database.frostSigningSessionDao().upsertSessionAndItems(session, itemsOver(sessionId, userPublicKey, unsignedEvents))
        confederation?.let { ConfederationRefusal.remember(database, sessionId, userPublicKey, it, null) }
        // Read, so filed: every admin's device sees what the group is sending (D12).
        groupDm?.let { GroupDmSender.record(database, session, localChatRoom.chatRoom.id, it.rumor, it.manifest) }
        if (inboxManifest != null && InboxRefusal.involves(unsignedEvents)) {
            InboxRefusal.remember(database, sessionId, localChatRoom.chatRoom.id, null, inboxManifest)
        }
        announceStarted(database, session)

        logger.i(
            "Recorded signing session $sessionId over ${describe(unsignedEvents.size)} " +
                "(${unsignedEvents.joinToString { it.id.take(8) }}); awaiting approval"
        )

        onRecorded(session)

        return session
    }

    /**
     * Feeds in every message of this session that arrived before the proposal did.
     *
     * They were dropped at the time for want of a session to file them under, but
     * the inbound path stores every payload it decrypts before dispatching on
     * kind, so nothing was actually lost — this reads them back out.
     *
     * Out of whichever store the room's transport writes to, which has to be the
     * same reading [broadcast] makes: a session in a NIP-17 room has its backlog
     * in the gift-wrap payloads and none at all in the inner events, and looking
     * in the wrong one is a stall with nothing to blame it on.
     */
    private suspend fun replayStoredMessages(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        /** The room's stored messages, read once by a caller replaying several sessions (Curare's F4). */
        received: List<Event>? = null,
    ): Boolean {
        val stored = (received ?: storedSigningMessages(database, localChatRoom)).filter { stored ->
            !FrostSigningEvents.isProposal(stored.kind) &&
                FrostSigningEvents.parseSessionId(stored.tags) == session.id
        }

        if (stored.isEmpty()) return true

        logger.i("Replaying ${stored.size} stored message(s) for signing session ${session.id}")

        stored.forEach { innerEvent ->
            // False when the message ends the session, so the caller does not advance a dead one.
            if (!record(database, session, innerEvent)) return false
        }
        return true
    }

    /** Every signing message the room's transport has stored, as [replayStoredMessages] reads them. */
    private suspend fun storedSigningMessages(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
    ): List<Event> {
        val chatRoomId = localChatRoom.chatRoom.id
        val kinds = FrostSigningEvents.ALL.toList()
        return if (localChatRoom.chatRoom.mlsGroupState != null) {
            database.marmotInnerEventDao()
                .getByChatRoomAndKinds(chatRoomId = chatRoomId, kinds = kinds)
                .map { stored ->
                    Event(
                        id = stored.id,
                        pubKey = stored.publicKey,
                        createdAt = stored.createdAt.epochSeconds,
                        kind = stored.kind,
                        tags = stored.tags,
                        content = stored.content,
                        sig = ""
                    )
                }
        } else {
            database.giftWrapPayloadDao()
                .getByChatRoomAndKinds(chatRoomId = chatRoomId, kinds = kinds)
                .map { stored ->
                    Event(
                        id = stored.id,
                        pubKey = stored.publicKey,
                        createdAt = stored.createdAt.epochSeconds,
                        kind = stored.kind,
                        tags = stored.tags,
                        content = stored.content,
                        sig = ""
                    )
                }
        }
    }

    /**
     * Files one signing message. Returns false when the message ends the session,
     * so the caller stops rather than trying to advance a dead one.
     */
    private suspend fun record(
        database: GizaDatabase,
        session: FrostSigningSession,
        innerEvent: Event
    ): Boolean {
        when (innerEvent.kind) {
            FrostSigningEvents.PROPOSAL,
            FrostSigningEvents.TRANSACTION_PROPOSAL -> Unit // handled by acceptProposal and acceptSpendProposal

            FrostSigningEvents.NONCE,
            FrostSigningEvents.PARTIAL_SIGNATURE -> {
                if (!isParticipant(database, session, innerEvent.pubKey)) {
                    logger.w(
                        "Session ${session.id}: kind ${innerEvent.kind} from ${innerEvent.pubKey.take(8)}, " +
                            "who holds no share of key ${session.dkgSessionId}; ignoring"
                    )
                    return true
                }

                val known = database.frostSigningSessionDao()
                    .getMessage(session.id, session.userPublicKey, innerEvent.kind, innerEvent.pubKey) != null

                database.frostSigningSessionDao().upsert(
                    FrostSignerMessage(
                        sessionId = session.id,
                        userPublicKey = session.userPublicKey,
                        signerPublicKey = innerEvent.pubKey,
                        kind = innerEvent.kind,
                        payload = innerEvent.content
                    )
                )

                if (!known) {
                    announceStep(database, session, innerEvent.kind, innerEvent.pubKey, MessageTime.claimed(innerEvent.createdAt))
                }
            }

            FrostSigningEvents.SIGNER_SET -> {
                if (!isFromCoordinator(session, innerEvent)) return true

                val signerIds = FrostSigningEvents.parseSignerIds(innerEvent.tags)
                if (signerIds == null) {
                    logger.w("Session ${session.id}: signer set carries no ids; ignoring")
                    return true
                }

                // Write-once, and this is the load-bearing one. Signing the same
                // message twice under one secret nonce against two different
                // aggregated nonces is exactly how a secret share is extracted, so
                // a coordinator that sends a second, different signer set is
                // ignored rather than obeyed. The session stalls; the share does
                // not leak.
                //
                // `signerIds` is the gate for the whole batch: it and every item's
                // aggregated nonce are written together, so a session holding one
                // holds all of them.
                if (current(database, session).signerIds != null) return true

                val aggregated = splitForSession(database, session, innerEvent.content)
                    ?: return true

                if (applyAggregate(database, session, signerIds, aggregated)) {
                    // Here rather than left to [advance], which stops at the approval gate for a member
                    // who never answered (Curare's F1). The set is fixed for everybody once it exists,
                    // and a session left reading COLLECTING_NONCES would show that member a proposal
                    // still short of members when it is already being signed.
                    moveTo(database, session, FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES)
                    announceStep(database, session, innerEvent.kind, innerEvent.pubKey, MessageTime.claimed(innerEvent.createdAt))
                }
            }

            FrostSigningEvents.SIGNATURE -> {
                if (!isFromCoordinator(session, innerEvent)) return true

                // Write-once as a unit, for the same reason the aggregate is: a
                // batch that had some of its signatures would be one the group
                // could neither finish nor safely retry.
                if (isSigned(database, session)) return true

                val signatures = splitForSession(database, session, innerEvent.content)
                    ?: return true

                if (applySignatures(database, session, signatures)) {
                    announceStep(database, session, innerEvent.kind, innerEvent.pubKey, MessageTime.claimed(innerEvent.createdAt))
                }
            }

            FrostSigningEvents.FAILURE -> {
                if (!isParticipant(database, session, innerEvent.pubKey)) {
                    logger.w(
                        "Session ${session.id}: FAILURE from ${innerEvent.pubKey.take(8)}, " +
                            "who holds no share of key ${session.dkgSessionId}; ignoring"
                    )
                    return true
                }
                if (hasVerifiedSignatures(database, session)) {
                    logger.w(
                        "Session ${session.id}: ignoring FAILURE from ${innerEvent.pubKey.take(8)} " +
                            "because verified signatures are already stored"
                    )
                    return true
                }
                fail(
                    database = database,
                    session = session,
                    reason = "Abandoned by ${innerEvent.pubKey.take(8)}: ${innerEvent.content}",
                    culprit = innerEvent.pubKey,
                    at = MessageTime.claimed(innerEvent.createdAt),
                )
                return false
            }

            FrostSigningEvents.DECLINE -> {
                return recordDecline(
                    database = database,
                    session = session,
                    member = innerEvent.pubKey,
                    reason = innerEvent.content,
                    at = MessageTime.claimed(innerEvent.createdAt),
                )
            }
        }

        return true
    }

    /**
     * Files one member's refusal, and ends the session if it is the refusal
     * that leaves too few members to sign. Returns false when it is, so the
     * caller stops rather than trying to advance a dead one.
     *
     * The count is this device's own, made from the refusals it has received,
     * and every device makes the same one: the threshold and the participant
     * count came off the ceremony, and a refusal is a message like any other.
     * Nobody announces the abandonment, because nobody has to -- each device
     * reaches it on its own the way each writes its own transcript, and a
     * FAILURE sent to say so would name one member as the culprit for what was
     * the group's arithmetic.
     *
     * Only a ceremony participant's refusal counts, and only theirs is kept. A
     * subgroup's ceremony runs in the parent's room over a subset of it, so a
     * message here can come from a member who holds no share, and a refusal to
     * sign from somebody who could not have signed takes nobody out of the n.
     * A member who has already offered a nonce cannot refuse through the app --
     * the screen offers one answer or the other -- so a refusal is never
     * counted against a signer.
     *
     * The transcript line is written once, on the first delivery; the count is
     * recomputed on every one, which costs nothing and is idempotent by
     * [fail]'s own guard.
     */
    private suspend fun recordDecline(
        database: GizaDatabase,
        session: FrostSigningSession,
        member: HexKey,
        reason: String,
        at: Instant,
    ): Boolean {
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return true
        val participants = participantIds(database, key, session).keys
        // A device that missed a refresh has no row for the proposal's generation yet; allow it
        // to record its own GENERATION_REFUSAL once so advance() does not re-broadcast it, while
        // keeping remote DECLINE/FAILURE messages fail-closed for unknown or pending generations.
        val isOwnUnknownGenerationRefusal =
            member == session.userPublicKey &&
                reason == GENERATION_REFUSAL &&
                ShareGenerations.participantIdsAt(database, key, session.generationOrZero()) == null &&
                member in ShareGenerations.active(database, key).participantIds.keys

        if (member !in participants && !isOwnUnknownGenerationRefusal) {
            logger.w(
                "Session ${session.id}: refusal from ${member.take(8)}, who holds no share of " +
                    "key ${key.id}; ignoring"
            )
            return true
        }
        if (hasVerifiedSignatures(database, session)) {
            logger.w(
                "Session ${session.id}: ignoring decline from ${member.take(8)} " +
                    "because verified signatures are already stored"
            )
            return true
        }

        val known = database.frostSigningSessionDao()
            .getMessage(session.id, session.userPublicKey, FrostSigningEvents.DECLINE, member) != null

        database.frostSigningSessionDao().upsert(
            FrostSignerMessage(
                sessionId = session.id,
                userPublicKey = session.userPublicKey,
                signerPublicKey = member,
                kind = FrostSigningEvents.DECLINE,
                payload = reason
            )
        )

        val declined = database.frostSigningSessionDao()
            .getMessagesByKind(session.id, session.userPublicKey, FrostSigningEvents.DECLINE)
            .map { it.signerPublicKey }
            .filter { it in participants }
            .toSet()
            .size
        val willing = session.participantCount - declined

        if (declined >= session.declinesThatAbandon()) {
            fail(
                database = database,
                session = session,
                reason = "Abandoned: $declined of ${session.participantCount} members declined " +
                    "to sign, leaving fewer than the ${session.threshold} it takes.",
                culprit = member,
                content = "declined to sign. That leaves fewer than the ${session.threshold} of " +
                    "${session.participantCount} members it takes, so the signature is " +
                    "abandoned. Nothing was signed, and it is safe to ask again.",
                at = at,
            )
            return false
        }

        if (!known) {
            announce(
                database = database,
                session = session,
                messageType = ChatMessage.TYPE_FROST_DECLINED,
                content = "declined to sign. It takes ${session.threshold} of " +
                    "${session.participantCount} members, and $willing could still sign.",
                actor = member,
                at = at,
            )
        }

        return true
    }

    /** Whether [session] is waiting on this device and is a key state it can vouch for. */
    private suspend fun signsAsItsOwnKeyState(database: GizaDatabase, session: FrostSigningSession): Boolean {
        val current = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey) ?: return false
        if (current.signApprovedAt != null || current.signDeclinedAt != null) return false
        if (current.stage == FrostSigningStage.COMPLETE || current.stage == FrostSigningStage.FAILED) return false

        return GroupKeyStateManager.vouchesFor(
            database = database,
            session = current,
            items = database.frostSigningSessionDao().getItems(current.id, current.userPublicKey),
        )
    }

    /**
     * The one inbox question a device answers for its owner: the group's announcement of the
     * key a rotation made, once the group has announced an inbox before and this device holds
     * the new key. docs/group-inbox.md, D5.
     */
    private suspend fun announcesItsRotatedInbox(database: GizaDatabase, session: FrostSigningSession): Boolean {
        val current = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey) ?: return false
        if (current.signApprovedAt != null || current.signDeclinedAt != null) return false
        if (current.stage == FrostSigningStage.COMPLETE || current.stage == FrostSigningStage.FAILED) return false
        val room = database.chatRoomDao().findChatRoomById(current.chatRoomId) ?: return false
        return InboxRefusal.vouchesFor(database, room, current, database.frostSigningSessionDao().getItems(current.id, current.userPublicKey))
    }

    private suspend fun inboxVerdictNow(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        items: List<FrostSigningItem>
    ): InboxRefusal.Verdict? {
        if (session.subject != FrostSigningSubject.EVENTS) return null
        val events = items.mapNotNull { Event.fromJsonOrNull(it.unsignedEventJson) }
        if (!InboxRefusal.involves(events)) return null
        if (ConfederationRefusal.isStatementSession(database, session.id, session.userPublicKey)) return null
        return InboxRefusal.check(database, localChatRoom, session.userPublicKey, events, database.groupInboxDao().getSigning(session.id)?.manifest)
    }

    /** Whether [session] is waiting on this device and is a wallet's to sign. */
    private suspend fun declinesAsWallet(database: GizaDatabase, session: FrostSigningSession): Boolean =
        session.signApprovedAt == null && session.signDeclinedAt == null &&
            refusedSessionReason(session, database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)) != null

    /**
     * Why this device declines [session] rather than signs it: a transaction or a sweep, events
     * [WalletRefusal] says are a wallet's, or events a host's check refuses
     * ([UnclaimedProposalRefusal]); null when none of these applies.
     * docs/giza-wallet-removal.md, Phase 1, and docs/giza-library.md, D7.
     */
    private fun refusedSessionReason(session: FrostSigningSession, items: List<FrostSigningItem>): String? {
        if (session.subject != FrostSigningSubject.EVENTS) return WalletRefusal.REASON
        return items.firstNotNullOfOrNull { item ->
            Event.fromJsonOrNull(item.unsignedEventJson)?.let { UnclaimedProposalRefusal.of(it, HostExtensions.current) }
        }?.reason
    }

    /**
     * Events [GroupStatementRefusal] says nothing would show once signed: a profile
     * no reader could parse, a post with nothing in it.
     * docs/group-nostr-profile-and-posts.md, D5.
     */
    private fun isUnshowableSession(session: FrostSigningSession, items: List<FrostSigningItem>): Boolean =
        unshowableReason(session, items) != null

    /** The reason [GroupStatementRefusal] gives for [session], or null when it declines nothing in it. */
    private fun unshowableReason(session: FrostSigningSession, items: List<FrostSigningItem>): String? =
        if (session.subject != FrostSigningSubject.EVENTS) {
            null
        } else {
            GroupStatementRefusal.reasonFor(items.mapNotNull { Event.fromJsonOrNull(it.unsignedEventJson) })
        }

    /**
     * The confederation refusal that applies to [session] now, read again from what it
     * carried when it arrived. docs/confederation.md, D6.
     */
    private suspend fun confederationRefusalNow(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        items: List<FrostSigningItem>
    ): String? {
        if (session.subject != FrostSigningSubject.EVENTS) return null
        val events = items.mapNotNull { Event.fromJsonOrNull(it.unsignedEventJson) }
        val carried = ConfederationRefusal.Carried.from(database.confederationDao().getSigning(session.id, session.userPublicKey))
        if (!ConfederationRefusal.involves(events, carried)) return null
        return ConfederationRefusal.of(
            database = database,
            chatRoomId = localChatRoom.chatRoom.id,
            userPublicKey = session.userPublicKey,
            events = events,
            carried = carried,
            manifest = database.groupInboxDao().getSigning(session.id)?.manifest,
        )
    }

    private fun isFromCoordinator(
        session: FrostSigningSession,
        innerEvent: Event
    ): Boolean {
        if (innerEvent.pubKey == session.coordinatorPublicKey) return true

        logger.w(
            "Session ${session.id}: kind ${innerEvent.kind} from " +
                "${innerEvent.pubKey.take(8)}, who is not the coordinator; ignoring"
        )
        return false
    }

    /**
     * Takes every step the stored messages now allow, in order, stopping at the
     * first one still waiting on somebody.
     *
     * Each step asks whether its output already exists rather than whether the
     * stage says it has run, so re-entering after a crash — or after the same
     * message is delivered twice — repeats no work and skips none.
     */
    private suspend fun advance(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        /** Whose row: a signing session's id names one per profile taking part. */
        userPublicKey: HexKey
    ) = withSessionLock(database, sessionId) {
        advanceLocked(database, localChatRoom, sessionId, userPublicKey)
    }

    private suspend fun advanceLocked(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        userPublicKey: HexKey
    ) {
        var session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey) ?: return
        if (session.stage == FrostSigningStage.COMPLETE || session.stage == FrostSigningStage.FAILED) return
        if (session.chatRoomId != localChatRoom.chatRoom.id) {
            logger.w("Signing session $sessionId belongs to room ${session.chatRoomId}, not ${localChatRoom.chatRoom.id}; ignoring")
            return
        }

        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return
        if (isCrossRoomDealtKey(key, session.chatRoomId)) {
            failCrossRoomDealtSession(database, session)
            return
        }
        val thresholdPublicKey = key.thresholdPublicKey ?: return
        // The generation the session was opened at, never whichever is newest:
        // see FrostSigningSession.generation. Null when this device holds nothing
        // of it, which only a session it has declined can be.
        val shares = ShareGenerations.at(database, key, session.generationOrZero())

        try {
            // A signature the group has already made settles this session whether
            // or not its owner ever answered: a t-of-n key does not need everybody,
            // so a quorum can finish while one member's phone is still in a pocket.
            // Ahead of the gate below because that gate is about keeping this
            // device's own material off the wire, and finishing puts none of it
            // there -- while going on to ask would be asking for a decision that
            // can no longer change anything, and would let a late "don't sign"
            // abandon a signature that exists.
            if (isSigned(database, session)) {
                val sendSignature = coordinatorSignatureBroadcastIfMissing(database, localChatRoom, session)
                var deferredBroadcast: (suspend () -> Unit)? = null
                if (sendSignature != null) {
                    when {
                        hasOwnSigningGovernanceProposal(database, session.id, session.userPublicKey) -> deferredBroadcast = sendSignature
                        hasOwnUnconfirmedGovernanceProposal(database, session.id, session.userPublicKey) -> Unit
                        else -> sendSignature()
                    }
                }
                complete(database, session, deferredBroadcast)
                return
            }

            // Nothing of this device's own goes out before its owner has said so.
            // Returns rather than throws: the session is not failing, it is waiting
            // on a person, and everything received stays stored so it resumes the
            // moment they approve.
            //
            // A refusal is the other way of having said so, and it returns from
            // the same place: there is nothing more of this device's to publish,
            // and the session goes on around it -- the signature arriving is what
            // closes it, at the top of this pass. What a refusal does publish is
            // itself, on the same terms as a nonce below: whenever the row says
            // the owner refused and no copy of the message is on file, so that a
            // device killed between deciding and sending says it on the next
            // message rather than leaving the group to wait on a member who has
            // already answered.
            if (session.signApprovedAt == null) {
                if (session.signDeclinedAt == null) {
                    val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)
                    // Asked only while there is a decision in it (Curare's F1). A member who has not
                    // answered cannot be in a signer set, so one existing means it was settled without
                    // them -- [isAwaitingApproval] reads the same thing.
                    if (
                        session.signerIdList() == null &&
                        inboxVerdictNow(database, localChatRoom, session, items) != InboxRefusal.Verdict.Pending
                    ) {
                        announceApprovalNeeded(database, session)
                    }
                } else if (ownMessage(database, session, FrostSigningEvents.DECLINE) == null) {
                    publishDecline(database, localChatRoom, session)
                    session = current(database, session)
                    if (session.stage == FrostSigningStage.FAILED) return
                }
                // A coordinator must still aggregate other peers' nonces and partial signatures
                // even before it decides or after it declines, so t-of-n tolerates host refusal.
                if (!session.isCoordinator()) return
            }

            val secretShare = shares?.secretShare
            if (session.signApprovedAt != null && secretShare == null) return

            // The room's key rather than the group's root key. A signature
            // aggregates against whatever the cache carries, so the cache and the
            // author on the event have to be the same derivation -- and the
            // session stores the path exactly so that every pass rebuilds the
            // same one.
            val publicShares = shares?.publicShares

            // The events this session signs, in the order the proposal fixed. Every
            // join below is positional against it.
            val items = database.frostSigningSessionDao().getItems(sessionId, userPublicKey)
            if (items.isEmpty()) return

            // One cache for every item: each signs as the room. A transaction or a
            // sweep is a Bennu peer's, declined on arrival, and never reaches here.
            val tweakCaches: List<TweakCache> = when (session.subject) {
                FrostSigningSubject.EVENTS -> SharedKeyDerivation
                    .derive(thresholdPublicKey, session.pathIndices())
                    .cache
                    .let { cache -> List(items.size) { cache } }

                FrostSigningSubject.TRANSACTION, FrostSigningSubject.SWEEP ->
                    throw IllegalStateException("This device does not sign for wallets")
            }

            val messages = items.map { ByteVector(it.eventId.hexToByteArray()) }

            val ownNonces = ownMessage(database, session, FrostSigningEvents.NONCE)
            val ownPartials = ownMessage(database, session, FrostSigningEvents.PARTIAL_SIGNATURE)

            // One nonce per item, regenerated rather than stored -- SecretNonce
            // refuses both. Safe because an item's message can never change; see
            // the notes on FrostSigningSession.
            //
            // On demand rather than up front, and that is the point of the `lazy`:
            // `advance` runs on every arriving message, so at a batch of k this is
            // k native key generations each time, usually to find there is nothing
            // left to publish. A guard computed here instead would have to predict
            // whether this device turns out to be a signer, which it cannot -- the
            // coordinator settles the signer set further down this same pass.
            val nonces by lazy {
                val activeShare = requireNotNull(secretShare)
                items.mapIndexed { index, item ->
                    if (item.nonceRandom.isEmpty()) {
                        throw DatabaseSecretDecryptionException(
                            "FROST nonce seed already consumed for session ${session.id}",
                        )
                    }
                    SecretNonce.generate(
                        sessionRandom = ByteVector32(item.nonceRandom),
                        secretShare = activeShare,
                        publicShare = publicShares?.getOrNull(session.signerId),
                        tweakedThresholdPublicKey = tweakCaches[index].tweakedPublicKey,
                        message = messages[index],
                        extraInput = null
                    )
                }
            }

            if (session.signApprovedAt != null && ownNonces == null) {
                publishOwn(
                    database,
                    localChatRoom,
                    session,
                    FrostSigningEvents.NONCE,
                    joinPayload(nonces.map { (_, publicNonce) -> publicNonce.data.toHex() })
                )
            }

            if (session.isCoordinator() && session.signerIds == null) {
                val offered = orderedNonces(database, session, items.size) ?: return
                val chosen = offered.take(session.threshold)
                val chosenIds = chosen.map { (id, _) -> id }

                // One aggregate per item, each built from that item's nonce from
                // each chosen signer. Reusing one across two items would be reusing
                // R across two messages, which is the whole thing this design is
                // arranged to make impossible.
                val aggregated = items.indices.map { index ->
                    IndividualNonce.aggregate(chosen.map { (_, offeredNonces) -> offeredNonces[index] })
                        .orThrow("aggregating nonces")
                        .toByteArray()
                        .toHex()
                }

                if (!applyAggregate(database, session, chosenIds, aggregated)) return
                session = current(database, session)
            }

            val signerIds = session.signerIdList() ?: return
            // Re-read, because the aggregate above is written to the item rows.
            val aggregated = database.frostSigningSessionDao().getItems(sessionId, userPublicKey).sortedBy { it.itemIndex }
            if (session.isCoordinator() &&
                aggregated.isNotEmpty() &&
                aggregated.all { it.aggregatedNonce != null }
            ) {
                publishCoordinatorMessageIfMissing(
                    database = database,
                    localChatRoom = localChatRoom,
                    session = session,
                    kind = FrostSigningEvents.SIGNER_SET,
                    payload = joinPayload(aggregated.map { it.aggregatedNonce!! }),
                    signerIds = signerIds,
                )
            }
            session = moveTo(database, session, FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES)

            // Fail closed if this device's authenticated monotonic latch says we already produced
            // a partial signature for this session, even if the FrostSignerMessage row was deleted (H2).
            if (session.ownPartialSignedAt != null && ownPartials == null) {
                throw DatabaseSecretDecryptionException(
                    "Partial-signature ledger missing for already-signed FROST session ${session.id}",
                )
            }

            // A member outside the chosen set has nothing to contribute and is not
            // holding anybody up. They stay in the session to receive the finished
            // signatures like everybody else -- and leaving here rather than
            // building k FROST sessions to do nothing with is the same saving the
            // nonce short-circuit above makes.
            val signing = session.signApprovedAt != null &&
                secretShare != null &&
                session.isSigner() &&
                ownPartials == null &&
                session.ownPartialSignedAt == null
            val aggregating = session.isCoordinator() && !isSigned(database, session)
            if (!signing && !aggregating) {
                complete(database, session)
                return
            }

            // One FROST session per item. `Session.create` binds the message and
            // the aggregate together, so only the signer set, the shares and the
            // tweak cache are shared across a batch.
            val signingSessions = aggregated.mapIndexed { index, item ->
                Session.create(
                    aggregatedNonce = AggregatedNonce(
                        (item.aggregatedNonce ?: return).hexToByteArray()
                    ),
                    signerIds = signerIds.map { it.toUInt() },
                    signerPublicShares = publicShares?.let { shares ->
                        signerIds.mapNotNull { shares.getOrNull(it) }.takeIf { it.size == signerIds.size }
                    },
                    nParticipants = session.participantCount,
                    threshold = session.threshold,
                    tweakCache = tweakCaches[index],
                    message = messages[index]
                )
            }

            if (signing) {
                val partialSignatures = signingSessions.mapIndexed { index, signingSession ->
                    signingSession
                        .sign(nonces[index].first, secretShare, session.signerId.toUInt())
                        .orThrow("signing")
                        .toHex()
                }
                val partialPayload = joinPayload(partialSignatures)
                // Commit outbound broadcast queueing, FrostSignerMessage(PARTIAL_SIGNATURE),
                // monotonic ownPartialSignedAt + stateAuthMac, wiped nonceRandom seeds, AND the
                // monotonic DatabaseStateEpoch ratchet inside ONE atomic SQLite transaction (H2 + H3).
                val recorded = database.withMonotonicStateAdvance(shouldAdvance = { it }) {
                    // Transactional compare-and-set BEFORE queueing outbound PARTIAL_SIGNATURE:
                    // guarantees at most one partial signature per session even across concurrent
                    // callers or racing signer-set updates (H2).
                    val latestSession = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey)
                        ?: return@withMonotonicStateAdvance false
                    val latestItems = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)
                    val existingPartial = ownMessage(database, latestSession, FrostSigningEvents.PARTIAL_SIGNATURE)
                    val aggregateMatches = latestItems.size == aggregated.size &&
                        latestItems.zip(aggregated).all { (cur, snap) ->
                            cur.eventId == snap.eventId && cur.aggregatedNonce == snap.aggregatedNonce
                        }
                    if (
                        latestSession.ownPartialSignedAt != null ||
                        existingPartial != null ||
                        latestSession.stage == FrostSigningStage.COMPLETE ||
                        latestSession.stage == FrostSigningStage.FAILED ||
                        latestSession.signDeclinedAt != null ||
                        latestSession.signerIds != session.signerIds ||
                        !aggregateMatches ||
                        latestItems.any { it.nonceRandom.isEmpty() }
                    ) {
                        false
                    } else if (!broadcast(database, localChatRoom, latestSession, FrostSigningEvents.PARTIAL_SIGNATURE, partialPayload)) {
                        false
                    } else {
                        val now = Clock.System.now()
                        val updatedSession = latestSession.copy(
                            ownPartialSignedAt = now,
                            updatedAt = now,
                        )
                        val wipedItems = latestItems.map { item ->
                            item.copy(nonceRandom = FrostSigningStateAuth.WIPED_NONCE_SENTINEL)
                        }
                        database.frostSigningSessionDao().recordOwnPartialAndWipeSessionNonces(
                            session = updatedSession,
                            wipedItems = wipedItems,
                            message = FrostSignerMessage(
                                sessionId = latestSession.id,
                                userPublicKey = latestSession.userPublicKey,
                                signerPublicKey = latestSession.userPublicKey,
                                kind = FrostSigningEvents.PARTIAL_SIGNATURE,
                                payload = partialPayload,
                            ),
                        )
                        true
                    }
                }
                if (recorded) {
                    database.scrubFreedPages()
                    session = current(database, session)
                    announceStep(database, session, FrostSigningEvents.PARTIAL_SIGNATURE, session.userPublicKey, Clock.System.now())
                }
            }

            var pendingSignatureBroadcast: (suspend () -> Unit)? = null
            if (aggregating) {
                val partials = orderedPartialSignatures(database, session, signerIds, aggregated.size)
                    ?: return

                val signatures = signingSessions.mapIndexed { index, signingSession ->
                    signingSession
                        .aggregateSigs(partials.map { ByteVector32(it[index]) })
                        .orThrow("aggregating partial signatures")
                        .toHex()
                }

                if (!applySignatures(database, session, signatures)) return
                session = current(database, session)

                coordinatorSignatureBroadcastIfMissing(database, localChatRoom, session)?.let { sendSignature ->
                    when {
                        hasOwnSigningGovernanceProposal(database, session.id, session.userPublicKey) -> pendingSignatureBroadcast = sendSignature
                        hasOwnUnconfirmedGovernanceProposal(database, session.id, session.userPublicKey) -> Unit
                        else -> sendSignature()
                    }
                }
            }

            complete(database, session, pendingSignatureBroadcast)
        } catch (e: CancellationException) {
            // The sync was torn down mid-step, which says nothing about the session.
            throw e
        } catch (e: DatabaseSecretDecryptionException) {
            // Tamper / integrity failure must fail closed without mutating or re-sealing the row.
            throw e
        } catch (e: DatabaseSecretKeyException) {
            throw e
        } catch (e: Throwable) {
            logger.e("Signing session $sessionId failed", e)
            failOut(database, localChatRoom, session, e.message ?: e::class.simpleName ?: "Unknown error")
        }
    }

    /**
     * Verifies the group's signature, uses the event, and closes the session.
     *
     * The payoff: a signature that verifies is one the group made, whoever
     * relayed it. Checking rather than trusting is what keeps a faulty or
     * dishonest coordinator from passing off something that will be rejected by
     * every relay it reaches.
     *
     * Reached only with the session still open -- [advance] returns above this
     * on a settled one -- so the milestone is written once by construction,
     * like every other line in the transcript.
     */
    private suspend fun hasOwnSigningGovernanceProposal(
        database: GizaDatabase,
        sessionId: String,
        userPublicKey: HexKey,
    ): Boolean = database.frostSigningSessionDao().getItems(sessionId, userPublicKey).any { item ->
        database.governanceProposalDao().getById(item.eventId)?.stage == GovernanceProposalStage.SIGNING
    }

    private suspend fun hasOwnUnconfirmedGovernanceProposal(
        database: GizaDatabase,
        sessionId: String,
        userPublicKey: HexKey,
    ): Boolean = database.frostSigningSessionDao().getItems(sessionId, userPublicKey).any { item ->
        val proposal = database.governanceProposalDao().getById(item.eventId) ?: return@any false
        when (proposal.stage) {
            GovernanceProposalStage.SIGNING -> true
            GovernanceProposalStage.PUBLISHED -> {
                val commitRow = database.marmotCommitResultDao().getMarmotCommitRequestById(proposal.commitEventId)
                commitRow == null || (commitRow.rejectedObligationBytes == null && commitRow.deletedAt == null)
            }
            else -> false
        }
    }

    private suspend fun hasQueuedCoordinatorMessage(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        kind: Kind,
    ): Boolean {
        val isMarmotRoom = localChatRoom.chatRoom.mlsGroupState != null
        return if (isMarmotRoom) {
            database.marmotInnerEventDao()
                .getByChatRoomAndKinds(session.chatRoomId, listOf(kind))
                .any {
                    it.publicKey == session.userPublicKey &&
                        FrostSigningEvents.parseSessionId(it.tags) == session.id
                }
        } else {
            database.giftWrapPayloadDao()
                .getByChatRoomAndKinds(session.chatRoomId, listOf(kind))
                .any {
                    it.publicKey == session.userPublicKey &&
                        FrostSigningEvents.parseSessionId(it.tags) == session.id
                }
        }
    }

    /**
     * Checks the durable [FrostSignerMessage] publication marker first, then backfills it if a
     * coordinator payload row is still queued, so expired payloads swept by [ProtocolRetention]
     * are never re-published on later room resumes.
     */
    private suspend fun hasPublishedCoordinatorMessage(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        kind: Kind,
        payload: HexKey,
    ): Boolean {
        if (ownMessage(database, session, kind) != null) return true
        if (!hasQueuedCoordinatorMessage(database, localChatRoom, session, kind)) return false
        database.frostSigningSessionDao().upsert(
            FrostSignerMessage(
                sessionId = session.id,
                userPublicKey = session.userPublicKey,
                signerPublicKey = session.userPublicKey,
                kind = kind,
                payload = payload,
            )
        )
        return true
    }

    private suspend fun publishCoordinatorMessageIfMissing(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        kind: Kind,
        payload: HexKey,
        signerIds: List<Int>? = null,
    ): Boolean {
        val published = database.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                if (hasPublishedCoordinatorMessage(database, localChatRoom, session, kind, payload)) {
                    return@immediateTransaction false
                }
                if (!broadcast(database, localChatRoom, session, kind, payload, signerIds = signerIds)) {
                    return@immediateTransaction false
                }
                database.frostSigningSessionDao().upsert(
                    FrostSignerMessage(
                        sessionId = session.id,
                        userPublicKey = session.userPublicKey,
                        signerPublicKey = session.userPublicKey,
                        kind = kind,
                        payload = payload,
                    )
                )
                true
            }
        }
        if (!published) return false
        announceStep(database, session, kind, session.userPublicKey, Clock.System.now())
        return true
    }

    private suspend fun coordinatorSignatureBroadcastIfMissing(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
    ): (suspend () -> Unit)? {
        if (!session.isCoordinator()) return null
        val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey).sortedBy { it.itemIndex }
        if (items.isEmpty() || items.any { !it.isSigned() }) return null
        val payload = joinPayload(items.map { it.signature!! })
        if (hasPublishedCoordinatorMessage(database, localChatRoom, session, FrostSigningEvents.SIGNATURE, payload)) {
            return null
        }
        return {
            publishCoordinatorMessageIfMissing(
                database = database,
                localChatRoom = localChatRoom,
                session = session,
                kind = FrostSigningEvents.SIGNATURE,
                payload = payload,
            )
        }
    }

    /**
     * Broadcasts the completed FROST [FrostSigningEvents.SIGNATURE] for [sessionId] if this
     * device coordinated it, all items are signed, and no outbound `SIGNATURE` event
     * has been queued yet (e.g. after a crash between governance commit confirmation or
     * signature aggregation and the outbound broadcast).
     */
    private suspend fun isGroupDmScrubbedOrRemovedAdmin(
        database: GizaDatabase,
        session: FrostSigningSession,
        items: List<FrostSigningItem>,
    ): Boolean = database.groupDmScrubJobDao().hasSigningSession(session.id) ||
        (GroupDmRefusal.involvesItems(items) && (
            database.groupDmScrubJobDao().hasPendingAdminRemoval(session.chatRoomId) ||
                RoomAdmins.of(database, session.chatRoomId)?.admins?.let { session.userPublicKey !in it } == true
            ))

    /**
     * [broadcastCompletedSignatureIfMissing] for every profile here with a row in [sessionId], for a
     * caller that holds the session id and not its owner: a governance proposal is the phone's.
     * Only the coordinator's row broadcasts.
     */
    suspend fun broadcastCompletedSignaturesIfMissing(database: GizaDatabase, sessionId: String) {
        database.frostSigningSessionDao().getOwnersOfSession(sessionId).forEach { owner ->
            broadcastCompletedSignatureIfMissing(database, sessionId, owner)
        }
    }

    suspend fun broadcastCompletedSignatureIfMissing(
        database: GizaDatabase,
        sessionId: String,
        userPublicKey: HexKey,
    ) {
        val session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey) ?: return
        if (session.stage != FrostSigningStage.COMPLETE || !session.isCoordinator()) return
        val items = database.frostSigningSessionDao().getItems(sessionId, userPublicKey)
        if (isGroupDmScrubbedOrRemovedAdmin(database, session, items)) return
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey)
        if (key != null && isCrossRoomDealtKey(key, session.chatRoomId)) {
            logger.w("Completed session $sessionId references dealt key ${session.dkgSessionId} from another group; not broadcasting")
            return
        }
        val localChatRoom = database.chatRoomDao().findChatRoomById(session.chatRoomId) ?: return
        coordinatorSignatureBroadcastIfMissing(database, localChatRoom, session)?.invoke()
    }

    /** Atomically claims a session's terminal state, its nonce wipe, and that transition's durable writes. */
    private suspend fun settleSession(
        database: GizaDatabase,
        session: FrostSigningSession,
        stage: FrostSigningStage,
        failureReason: String? = null,
        expectedItems: List<FrostSigningItem>? = null,
        onCommitted: suspend (FrostSigningSession) -> Unit = {},
    ): FrostSigningSession? = database.withMonotonicStateAdvance(shouldAdvance = { it != null }) {
        val current = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey) ?: return@withMonotonicStateAdvance null
        if (current.stage == FrostSigningStage.COMPLETE || current.stage == FrostSigningStage.FAILED) {
            return@withMonotonicStateAdvance null
        }
        val currentItems = database.frostSigningSessionDao().getItems(current.id, current.userPublicKey)
        if (expectedItems != null && (
            currentItems.size != expectedItems.size ||
                currentItems.zip(expectedItems).any { (currentItem, expected) ->
                    currentItem.eventId != expected.eventId || currentItem.signature != expected.signature
                }
            )
        ) {
            return@withMonotonicStateAdvance null
        }
        val next = current.copy(stage = stage, failureReason = failureReason ?: current.failureReason, updatedAt = Clock.System.now())
        val wiped = currentItems.map {
            it.copy(
                nonceRandom = FrostSigningStateAuth.WIPED_NONCE_SENTINEL,
                signature = if (stage == FrostSigningStage.FAILED) null else it.signature,
            )
        }
        database.frostSigningSessionDao().upsertSessionAndItems(next, wiped)
        onCommitted(next)
        next
    }

    private fun verifiedSignedEvents(items: List<FrostSigningItem>): List<Event> = items.map { item ->
        val signature = item.signature ?: throw IllegalStateException("A completed session has an unsigned item")
        val signedEvent = signedEvent(item, signature)
        check(signedEvent.id == item.eventId && signedEvent.verify()) {
            "The aggregated signature does not verify against ${item.eventId}"
        }
        signedEvent
    }

    private suspend fun complete(
        database: GizaDatabase,
        session: FrostSigningSession,
        deferredSignatureBroadcast: (suspend () -> Unit)? = null,
    ) {
        val expiredGroupDm = database.groupDmScrubJobDao().hasSigningSession(session.id)
        val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)
        if (items.isEmpty() || items.any { !it.isSigned() }) return

        // A Bennu peer's transaction or sweep: declined on arrival, so never signed
        // by this device, and nothing of it is this device's to complete.
        if (session.subject != FrostSigningSubject.EVENTS) return

        // Every signature is checked before any event is applied. A batch is
        // all-or-nothing, so a bad one anywhere has to fail the session rather
        // than leave some of its events already filed.
        val signedEvents = verifiedSignedEvents(items)

        beforeCompleteCommitForTest?.invoke(session)
        val shouldSuppressGroupDm = expiredGroupDm || isGroupDmScrubbedOrRemovedAdmin(database, session, items)
        val committed = settleSession(
            database = database,
            session = session,
            stage = FrostSigningStage.COMPLETE,
            expectedItems = items,
            onCommitted = { committedSession ->
                if (!shouldSuppressGroupDm && !isGroupDmScrubbedOrRemovedAdmin(database, committedSession, items)) {
                    val storedKey = database.dkgSessionDao().getSessionById(committedSession.dkgSessionId, committedSession.userPublicKey)
                        ?.takeIf { it.origin == KeyOrigin.DEALT }?.id
                    recordSignedEvents(database, committedSession, signedEvents, storedKey)
                }
            },
        ) ?: return
        database.scrubFreedPages()
        if (shouldSuppressGroupDm || isGroupDmScrubbedOrRemovedAdmin(database, committed, items)) {
            logger.i("Signing session ${committed.id} finished after its group message expired or admin removal began; leaving its artifacts for the scrub job")
            return
        }
        afterCompletionCommitForTest?.invoke(committed)
        followThroughCompleted(database, committed, signedEvents, deferredSignatureBroadcast)
    }

    /** Replays every effect of a committed signature; each durable ledger absorbs a repeat. */
    private suspend fun followThroughCompleted(
        database: GizaDatabase,
        session: FrostSigningSession,
        signedEvents: List<Event>,
        deferredSignatureBroadcast: (suspend () -> Unit)? = null,
    ) {
        // A stored nsec's signature is that key's, not the room's: filed under its secret id
        // and never read as something the room said (docs/group-stored-secrets.md, D8).
        val storedKey = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey)
            ?.takeIf { it.origin == KeyOrigin.DEALT }?.id

        // A signature exists to be used. Every device has the event and the
        // signature by now, so each applies the result itself rather than
        // waiting to be sent something it can already build -- the same
        // reasoning the transcript lines are written on. Nothing goes on the
        // wire from here: a signed event authored by the threshold key cannot
        // travel as an inner event anyway, because the outbound pipeline
        // re-authors rumors as their sender and would strip the group's
        // signature off.
        if (storedKey == null) applySignedEvents(database, session, signedEvents)

        // A change to a governed room this device proposed: now it can be sent.
        // Swallowed like the rest -- the signature is made either way.
        // When the session held an own governance proposal, the coordinator defers
        // broadcasting 30324 until the governance commit confirms in the new epoch so
        // peers do not advance epochs first and drop the pre-commit 30324 message.
        var signatureBroadcastDeferred = false
        try {
            signatureBroadcastDeferred = GovernanceManager.onSigned(
                database = database,
                signedEvents = signedEvents,
                onCommitConfirmed = deferredSignatureBroadcast,
            )
        } catch (e: Throwable) {
            logger.e("Signed session ${session.id} but could not publish its change", e)
        }
        if (!signatureBroadcastDeferred && deferredSignatureBroadcast != null &&
            !hasOwnUnconfirmedGovernanceProposal(database, session.id, session.userPublicKey)
        ) {
            try {
                deferredSignatureBroadcast()
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                logger.e("Signed session ${session.id} but could not broadcast fallback signature", e)
            }
        }

        // The group's inbox announced: its key's state moves, and the device that
        // proposed the announcement owes it to relays. docs/group-inbox.md, D7.
        try {
            InboxAnnouncements.onSigned(database, session, signedEvents)
            InboxReplies.onSigned(database, session, signedEvents)
        } catch (e: Throwable) {
            logger.e("Signed session ${session.id} but could not file its inbox announcement", e)
        }

        // A confederation event: filed, and owed to relays by the device that
        // proposed it. docs/confederation.md, D9.
        try {
            ConfederationManager.onSigned(database, session, signedEvents)
        } catch (e: Throwable) {
            logger.e("Signed session ${session.id} but could not file its confederation event", e)
        }

        // A stored secret the group now holds, or no longer does.
        // docs/group-stored-secrets.md, D7.
        try {
            StoredSecretManager.onSigned(database, session, signedEvents)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logger.e("Signed session ${session.id} but could not file its stored secret", e)
        }

        // A message from the group: wrapped for each recipient by the device that
        // proposed it, and owed to their relays. docs/group-threshold-ecdh.md, D10.
        try {
            GroupDmSender.onSigned(database, session, signedEvents)
        } catch (e: Throwable) {
            logger.e("Signed session ${session.id} but could not wrap its message", e)
        }

        if (database.chatMessageDao().countSessionLines(session.id, ChatMessage.TYPE_FROST_COMPLETE) == 0) {
            announce(
                database = database,
                session = session,
                messageType = ChatMessage.TYPE_FROST_COMPLETE,
                content = "The group signed ${describe(signedEvents.size)}. It took " +
                    "${session.threshold} of ${session.participantCount} members.",
                actor = session.coordinatorPublicKey,
                // This device's conclusion, written when it reached it.
                at = Clock.System.now(),
            )
        }

        logger.i("Signing session ${session.id} complete")
    }

    /** Files the original signed bytes, merging rather than replacing anything already known. */
    private suspend fun recordSignedEvents(
        database: GizaDatabase,
        session: FrostSigningSession,
        signedEvents: List<Event>,
        signerKeyId: String? = null,
    ) {
        database.groupSignedEventDao().recordAll(
            signedEvents.map { signedEvent ->
                GroupSignedEvent.fromEvent(
                    event = signedEvent,
                    chatRoomId = session.chatRoomId,
                    derivationPath = session.derivationPath,
                    frostSigningSessionId = session.id,
                    signerKeyId = signerKeyId,
                )
            }
        )
    }

    /**
     * Applies signed events through the inbound dispatcher, consuming existing session-tagged lines
     * so a completed-session replay adds only effects missing after an interrupted earlier pass.
     */
    private suspend fun applySignedEvents(
        database: GizaDatabase,
        session: FrostSigningSession,
        signedEvents: List<Event>,
    ) {
        val unmatched = database.chatMessageDao().getLinesForSigningSession(session.id).toMutableList()
        // A wave of one kind -- three posts, a host's batch of dialects -- is one line in the
        // transcript, the session's own "the group signed N events", not N identical lines under it
        // (Mantra, 226653d2). Each event is still applied; only its line is left out. A kind that
        // appears once in the batch keeps its line, as a profile beside its relay lists does.
        val kindCounts = signedEvents.groupingBy { it.kind }.eachCount()
        signedEvents.forEach { signedEvent ->
            if (signedEvent.kind == ChatEvent.KIND) return@forEach
            try {
                ChatMessage.applyInnerEvent(
                    database = database,
                    groupId = session.chatRoomId,
                    event = signedEvent,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    senderPublicKey = session.coordinatorPublicKey,
                    isUserMessage = session.isCoordinator(),
                    createdAt = Clock.System.now(),
                )?.takeIf { kindCounts[signedEvent.kind] == 1 }?.let { message ->
                    val tagged = message.copy(frostSigningSessionId = session.id)
                    val known = unmatched.indexOfFirst {
                        it.chatRoomId == tagged.chatRoomId && it.messageType == tagged.messageType &&
                            it.senderPublicKey == tagged.senderPublicKey && it.content == tagged.content
                    }
                    if (known >= 0) unmatched.removeAt(known) else database.chatMessageDao().upsert(tagged)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                logger.e("Signed ${signedEvent.id} but could not apply it locally", e)
            }
        }
    }

    /**
     * The event this session produces, with the signature on it.
     *
     * Public so a caller can take the finished event and do whatever it was
     * signing it for — the session's job ends at a valid signature.
     */
    fun signedEvent(item: FrostSigningItem, signature: HexKey): Event {
        val unsigned = Event.fromJson(item.unsignedEventJson)

        return Event(
            id = unsigned.id,
            pubKey = unsigned.pubKey,
            createdAt = unsigned.createdAt,
            kind = unsigned.kind,
            tags = unsigned.tags,
            content = unsigned.content,
            sig = signature
        )
    }

    /** The finished event, or null while this item is still running. */
    fun signedEvent(item: FrostSigningItem): Event? =
        item.signature?.let { signedEvent(item, it) }

    /** Every finished event of a batch, empty while any of them is still running. */
    fun signedEvents(items: List<FrostSigningItem>): List<Event> =
        items.map { it.signature ?: return emptyList() }
            .mapIndexed { index, signature -> signedEvent(items[index], signature) }

    /**
     * The items a session signs: one per event, each with its own nonce seed.
     *
     * Independent seeds rather than one derived per index, which would work and
     * save nothing worth having. Independence means an off-by-one anywhere in
     * the index handling produces a session that fails to aggregate, instead of
     * one that signs two messages under a single nonce.
     */
    private fun itemsOver(sessionId: String, userPublicKey: HexKey, events: List<Event>): List<FrostSigningItem> =
        events.mapIndexed { index, event ->
            FrostSigningItem(
                sessionId = sessionId,
                userPublicKey = userPublicKey,
                itemIndex = index,
                unsignedEventJson = event.toJson(),
                eventId = event.id,
                nonceRandom = RandomInstance.bytes(32).toHex()
            )
        }

    /**
     * Records the coordinator's signer set and the aggregated nonce each item is
     * signed against, as one write. Returns false when the message does not fit
     * the batch, so the caller neither announces nor acts on it.
     *
     * The two belong together. [FrostSigningSession.signerIds] is what the rest
     * of the session gates on, so a session holding it while an item still had no
     * aggregate would stall on a message that has already been delivered — and
     * the write that cleared the stall would be a second aggregate for an item
     * that had one, which is the case the write-once rule exists to prevent.
     * Items first, in one transaction, then the session: the gate is only ever
     * set on a batch that is entirely ready.
     */
    private suspend fun applyAggregate(
        database: GizaDatabase,
        session: FrostSigningSession,
        signerIds: List<Int>,
        aggregatedNonces: List<HexKey>
    ): Boolean = database.useWriterConnection { transactor ->
        transactor.immediateTransaction {
            val currentSession = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey)
                ?: return@immediateTransaction false
            val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)
            if (currentSession.signerIds != null || items.any { it.aggregatedNonce != null }) {
                logger.w("Session ${session.id}: refusing to overwrite already-settled signer set / aggregated nonce")
                return@immediateTransaction false
            }
            if (items.isEmpty() || items.size != aggregatedNonces.size) {
                logger.w(
                    "Session ${session.id}: signer set carries ${aggregatedNonces.size} " +
                        "aggregated nonce(s) for ${items.size} item(s); ignoring"
                )
                return@immediateTransaction false
            }

            val updatedItems = items.mapIndexed { index, item -> item.copy(aggregatedNonce = aggregatedNonces[index]) }
            val updatedSession = currentSession.copy(
                signerIds = signerIds.joinToString(","),
                updatedAt = Clock.System.now(),
            )
            database.frostSigningSessionDao().upsertSessionAndItems(updatedSession, updatedItems)
            true
        }
    }

    internal var applySignaturesInterceptorForTest: (
        suspend (String, List<HexKey>, suspend () -> Boolean) -> Boolean
    )? = null

    /**
     * Records the group's finished signatures, all of them or none. Returns false
     * when the message does not fit the batch.
     *
     * Settled as a unit for the same reason the aggregate is: a batch holding
     * some of its signatures is one the group can neither finish nor safely
     * retry, since a retry means fresh nonces for events that already have a
     * signature against the old ones.
     */
    private suspend fun applySignatures(
        database: GizaDatabase,
        session: FrostSigningSession,
        signatures: List<HexKey>
    ): Boolean {
        val write: suspend () -> Boolean = {
            database.useWriterConnection { transactor ->
                transactor.immediateTransaction {
                    val latest = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey)
                        ?: return@immediateTransaction false
                    if (latest.stage == FrostSigningStage.FAILED || latest.stage == FrostSigningStage.COMPLETE) {
                        return@immediateTransaction false
                    }
                    val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)
                    if (items.isEmpty() || items.size != signatures.size) {
                        logger.w(
                            "Session ${session.id}: ${signatures.size} signature(s) for " +
                                "${items.size} item(s); ignoring"
                        )
                        return@immediateTransaction false
                    }
                    if (items.any { it.isSigned() }) {
                        logger.w("Session ${session.id}: refusing to overwrite an existing signature")
                        return@immediateTransaction false
                    }

                    database.frostSigningSessionDao().upsertItems(
                        items.mapIndexed { index, item -> item.copy(signature = signatures[index]) }
                    )
                    true
                }
            }
        }
        return applySignaturesInterceptorForTest?.invoke(session.id, signatures, write) ?: write()
    }

    /**
     * Whether the group has produced every signature this session was opened for.
     *
     * Counted rather than flagged, so it cannot disagree with the rows it
     * describes. A session with no items is not signed — it is one whose proposal
     * has not landed yet.
     */
    private suspend fun isSigned(database: GizaDatabase, session: FrostSigningSession): Boolean {
        val total = database.frostSigningSessionDao().countItems(session.id, session.userPublicKey)

        return total > 0 && database.frostSigningSessionDao().countSignedItems(session.id, session.userPublicKey) == total
    }

    /**
     * Whether [member] holds a non-retired share participation in [session]'s key generation.
     */
    private suspend fun isParticipant(
        database: GizaDatabase,
        session: FrostSigningSession,
        member: HexKey,
    ): Boolean {
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return false
        return member in participantIds(database, key, session).keys
    }

    /**
     * Whether all items of [session] already hold valid Schnorr signatures for the group key.
     * Once valid signatures are stored, late FAILURE or DECLINE messages must not overwrite
     * the session to FAILED before [advance] completes it.
     */
    private suspend fun hasVerifiedSignatures(
        database: GizaDatabase,
        session: FrostSigningSession,
    ): Boolean {
        if (session.subject != FrostSigningSubject.EVENTS) return false
        val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)
        if (items.isEmpty() || items.any { !it.isSigned() }) return false
        return items.all { item ->
            runCatching {
                val sig = item.signature ?: return@runCatching false
                val signedEvent = signedEvent(item, sig)
                Nip01Crypto.verify(
                    signature = sig.hexToByteArray(),
                    hash = item.eventId.hexToByteArray(),
                    pubKey = signedEvent.pubKey.hexToByteArray(),
                )
            }.getOrDefault(false)
        }
    }

    /** "the event" or "3 events", for a transcript line that reads the same at either size. */
    private fun describe(count: Int): String = if (count == 1) "the event" else "$count events"

    /**
     * The nonces on offer, as (signer id, nonce), ordered by signer id — or null
     * while fewer than the threshold have arrived.
     *
     * Ordered so that every device that recomputes the aggregate from the same
     * set arrives at the same bytes. FROST binds the signer set into the
     * challenge, so an order nobody else derives is a signature nobody can
     * aggregate.
     */
    private suspend fun orderedNonces(
        database: GizaDatabase,
        session: FrostSigningSession,
        items: Int
    ): List<Pair<Int, List<IndividualNonce>>>? {
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return null
        val idByMember = signerIds(database, key, session)

        val offered = database.frostSigningSessionDao()
            .getMessagesByKind(session.id, session.userPublicKey, FrostSigningEvents.NONCE)
            .mapNotNull { message ->
                val id = idByMember[message.signerPublicKey] ?: return@mapNotNull null
                val values = splitPayload(message.payload, items) ?: run {
                    logger.w(
                        "Session ${session.id}: ${message.signerPublicKey.take(8)} offered a " +
                            "nonce payload that is not $items value(s); leaving them out"
                    )
                    return@mapNotNull null
                }

                id to values.map { IndividualNonce(it.hexToByteArray()) }
            }
            .sortedBy { (id, _) -> id }

        if (offered.size < session.threshold) {
            logger.d("Session ${session.id}: ${offered.size}/${session.threshold} nonces")
            return null
        }

        return offered
    }

    /**
     * The chosen signers' partial signatures in signer-set order, or null while
     * any are missing. Aggregation needs exactly one per signer, positionally
     * matched to the set the session was created with.
     */
    private suspend fun orderedPartialSignatures(
        database: GizaDatabase,
        session: FrostSigningSession,
        signerIds: List<Int>,
        items: Int
    ): List<List<ByteArray>>? {
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return null
        val memberById = signerIds(database, key, session).entries.associate { (member, id) -> id to member }

        val payloadByMember = database.frostSigningSessionDao()
            .getMessagesByKind(session.id, session.userPublicKey, FrostSigningEvents.PARTIAL_SIGNATURE)
            .associate { it.signerPublicKey to it.payload }

        val partials = signerIds.mapNotNull { id ->
            val payload = memberById[id]?.let { payloadByMember[it] } ?: return@mapNotNull null

            splitPayload(payload, items)?.map { it.hexToByteArray() }
        }

        if (partials.size < signerIds.size) {
            logger.d("Session ${session.id}: ${partials.size}/${signerIds.size} partial signatures")
            return null
        }

        return partials
    }

    /**
     * A signer's whole contribution to a batch, as one payload.
     *
     * Comma separated, the encoding [FrostSigningSession.signerIds] already uses,
     * and at a batch of one it is the bare value — which is what keeps a
     * single-event session on exactly the wire it has always been on.
     *
     * One row per signer per kind rather than one per item, deliberately.
     * [FrostSignerMessage]'s key is what makes a redelivered message replace its
     * predecessor instead of adding a row, and splitting by item would multiply
     * the ways a partial delivery can look like a complete one.
     */
    private fun joinPayload(values: List<HexKey>): String = values.joinToString(",")

    /**
     * The other half, and strict: a payload not carrying exactly [expected]
     * values is refused rather than truncated or padded.
     *
     * Checked here rather than in [record] on purpose. Payloads are stored
     * without being parsed, which is what lets a nonce arrive before the proposal
     * that would give it a length to be checked against. This runs where the
     * session — and so the length — is known.
     */
    private fun splitPayload(payload: String, expected: Int): List<HexKey>? =
        payload.split(",").map { it.trim() }.takeIf { it.size == expected }

    /** [splitPayload] against the number of events this session signs. */
    private suspend fun splitForSession(
        database: GizaDatabase,
        session: FrostSigningSession,
        payload: String
    ): List<HexKey>? {
        val expected = database.frostSigningSessionDao().countItems(session.id, session.userPublicKey)

        return splitPayload(payload, expected) ?: run {
            logger.w(
                "Session ${session.id}: payload carries ${payload.split(",").size} value(s) " +
                    "for $expected item(s); ignoring"
            )
            null
        }
    }

    /**
     * Who can sign in [session], keyed by nostr public key: every member holding a
     * share of the generation it signs with. See [ShareGenerations]; at the
     * ceremony's own generation this is every ceremony participant, at its index
     * in the ceremony's participant order.
     */
    private suspend fun signerIds(
        database: GizaDatabase,
        key: DkgSession,
        session: FrostSigningSession
    ): Map<HexKey, Int> =
        ShareGenerations.at(database, key, session.generationOrZero())?.signerIds.orEmpty()

    /** Every member with a participant id in [key] at [session]'s generation, whether or not they can sign at it. */
    private suspend fun participantIds(
        database: GizaDatabase,
        key: DkgSession,
        session: FrostSigningSession
    ): Map<HexKey, Int> =
        ShareGenerations.participantIdsAt(database, key, session.generationOrZero()).orEmpty()

    private suspend fun signerIdOf(
        database: GizaDatabase,
        key: DkgSession,
        member: HexKey
    ): Int? = ShareGenerations.participantIdOf(database, key, member)

    private fun FrostSigningSession.generationOrZero(): Int = generation ?: 0

    /**
     * The key a room signs with, or null when it has none.
     *
     * Signing usually runs in the admin room, which is never where the ceremony
     * ran: the admin room's id is derived from the key the ceremony produces, so
     * it cannot exist until afterwards. A group's own ceremony runs in the NIP-17
     * room its members share; a subgroup's runs in its parent's Marmot room.
     *
     * They are bound together by the room's [GroupKeyState]: the statement the
     * room opened with and the group signed, naming the ceremony behind it. That
     * is a lookup rather than a search, and it carries the derivation path, so a
     * room derived anywhere other than [SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH]
     * is findable at all -- which the rederivation below cannot manage, since it
     * can only rederive at the one path the constant names.
     *
     * The state buys none of its authority from being written down. It is only
     * ever stored having rederived the room it describes, so what actually binds
     * a room to a key is still that the room's id *is* the key, and a room still
     * cannot be pointed at a key it was not derived from.
     *
     * Two fallbacks behind it. The first is the original scan over every
     * ceremony this device holds a share for, rederiving each one's room id
     * until one matches; the second is a ceremony held in this very room, which
     * is not how the app wires things today but costs one lookup to keep honest.
     *
     * That second one asks for the room's *own* ceremony, and the distinction is
     * load-bearing now rather than pedantic. A parent's Marmot room hosts the
     * ChillDKG of every subgroup it makes, so it holds completed ceremonies whose
     * key belongs to a child; handing one back here would have the parent sign as
     * its own subgroup, silently, for every member who holds no key-state row --
     * which is every member welcomed after the parent's own ceremony. A ceremony
     * naming a parent is never the room's own key, and that is all it takes to
     * tell them apart.
     *
     * And it answers only when there is one answer. A NIP-17 room holds a ceremony
     * for every group its members have made there -- the same people always share
     * one, since its id is derived from them -- so with two finished keys "the key
     * this room signs with" has none, and guessing the newest would sign as a group
     * the proposer never meant. Nothing that runs today asks it of a NIP-17 room:
     * the one signing there is the key state, which names its key
     * (docs/nip17-multiple-ceremonies.md, P5). Anything that comes to must do the same.
     *
     * They are not only for rooms that predate the table. A room's key state is
     * signed before the room exists and filed as the room is created, so a
     * device that missed that session -- a member invited later, a reinstall --
     * has a room and no state, and the scan is what keeps it usable.
     * `GroupKeyStateManager.propose` is the one caller that does not come
     * through here at all, because it names the ceremony outright: the room it
     * runs in is the NIP-17 room the ceremony was held in, which signs nothing
     * else and has no key state of its own.
     */
    suspend fun completedKey(database: GizaDatabase, chatRoomId: String, userPublicKey: HexKey): DkgSession? {
        GroupKeyStateManager.keyStateFor(database, chatRoomId)?.let { state ->
            database.dkgSessionDao().getSessionById(state.dkgSessionId, userPublicKey)?.takeIf { key ->
                key.stage == DkgRitualStage.COMPLETE &&
                    key.thresholdPublicKey == state.thresholdPublicKey &&
                    ShareGenerations.canSign(database, key)
            }?.let { return it }
        }

        val roomPath = database.chatRoomDao()
            .findChatRoomById(chatRoomId)
            ?.chatRoom
            ?.description
            ?.let(SharedKeyDerivation::parsePath)
        database.dkgSessionDao().getKeyHoldingSessions(userPublicKey).firstOrNull { session ->
            session.stage == DkgRitualStage.COMPLETE &&
                derivesRoomId(session.thresholdPublicKey, chatRoomId, roomPath) &&
                ShareGenerations.canSign(database, session)
        }?.let { return it }

        val own = database.dkgSessionDao()
            .getOwnSessionsForChatRoom(chatRoomId, userPublicKey)
            .filter { it.stage == DkgRitualStage.COMPLETE && ShareGenerations.canSign(database, it) }
        if (own.size > 1) {
            logger.w("$chatRoomId holds ${own.size} keys of its own; a signature there has to name one")
        }
        return own.singleOrNull()
    }

    /** Whether [userPublicKey] can sign for this group at all, read by the UI so it offers nothing that would fail. */
    suspend fun canSign(database: GizaDatabase, chatRoomId: String, userPublicKey: HexKey): Boolean =
        completedKey(database, chatRoomId, userPublicKey) != null

    private fun derivesRoomId(thresholdPublicKey: HexKey?, chatRoomId: String, roomPath: List<Long>?): Boolean {
        if (thresholdPublicKey == null) return false
        if (runCatching { SharedKeyDerivation.marmotGroupId(thresholdPublicKey) == chatRoomId }.getOrDefault(false)) {
            return true
        }
        return roomPath != null && runCatching {
            SharedKeyDerivation.marmotGroupId(thresholdPublicKey, roomPath) == chatRoomId
        }.getOrDefault(false)
    }

    /**
     * Whether [key] is the completed ceremony key that signs for [chatRoomId].
     *
     * A governed Marmot group's `chatRoomId` is derived from its threshold public key via
     * [SharedKeyDerivation.marmotGroupId] (or pinned by [GroupKeyStateManager.keyStateFor]),
     * whereas the ChillDKG ceremony itself ran in an earlier room (`key.chatRoomId`). Matching
     * `key.chatRoomId == chatRoomId` alone misses every real governed Marmot group.
     */
    internal suspend fun isRoomCeremonyKey(database: GizaDatabase, chatRoomId: String, key: DkgSession): Boolean {
        if (key.origin != KeyOrigin.CEREMONY || key.stage != DkgRitualStage.COMPLETE) return false

        GroupKeyStateManager.keyStateFor(database, chatRoomId)?.let { state ->
            return key.id == state.dkgSessionId && key.thresholdPublicKey == state.thresholdPublicKey
        }

        val roomPath = database.chatRoomDao()
            .findChatRoomById(chatRoomId)
            ?.chatRoom
            ?.description
            ?.let(SharedKeyDerivation::parsePath)
        if (derivesRoomId(key.thresholdPublicKey, chatRoomId, roomPath)) return true

        if (key.chatRoomId != chatRoomId || key.parentChatRoomId != null) return false

        val derivedByAnotherKey = database.dkgSessionDao().getKeyHoldingSessions(key.userPublicKey).any { candidate ->
            candidate.id != key.id &&
                candidate.origin == KeyOrigin.CEREMONY &&
                candidate.stage == DkgRitualStage.COMPLETE &&
                derivesRoomId(candidate.thresholdPublicKey, chatRoomId, roomPath)
        }
        return !derivedByAnotherKey
    }

    /**
     * The path off [key] that a signature made in this room is derived at, or
     * null when the room is not derived from [key] at all.
     *
     * A room's id *is* its key, so a candidate path is right exactly when
     * walking it reaches the room -- which makes this self-checking rather than
     * trusting. Three candidates, in descending order of how much they know:
     * the room's [GroupKeyState] if the group has signed one, the path recorded
     * in the room's own MIP-01 description, and the default the app derives at.
     * Whichever answers, it answers the same thing: two paths reaching one key
     * is not a thing that happens.
     *
     * Nothing here comes off a proposal. The path decides what key the group
     * signs as, so a proposer able to choose it could have every signer put
     * their share behind an author of the proposer's choosing.
     *
     * ### The room a group signs from before it has one
     *
     * One case cannot be self-checked, because there is nothing yet to check
     * against: the room a ceremony ran in, signing the very statement that lets
     * the room the ceremony's key derives be created -- see
     * `GroupKeyStateManager.propose`. What the group signs as there is the room
     * it is about to make: the ceremony's key at the app's admin path.
     *
     * Two rooms are that room. A group's own ceremony runs in the NIP-17 room its
     * members share, whose id is an aggregation of their keys, so it is derived
     * from nothing and no path reaches it. A *subgroup's* ceremony runs in the
     * parent's Marmot room, which is derived from the parent's key and so reaches
     * itself at some path -- just never from the child's, which is the key being
     * signed under here.
     *
     * Each is admitted on the narrowest thing that identifies it, and the path is
     * the constant rather than anything off the wire. Every input is read from
     * this device's own database, so a proposer still chooses nothing: naming
     * some other ceremony this device holds a share for gets no path at all, and
     * a session with no path signs as the bare threshold key, which is not an
     * identity any room answers to.
     *
     * `key.parentChatRoomId` is the unverified claim off a proposal, and admitting
     * it here grants nothing. The signature it enables is by the child's key over
     * the child's own id -- both derived from a ceremony every signer contributed
     * to -- so a member who put a false parent on a proposal gets a key state for
     * a room made from a key they helped make, which is what they would have got
     * by telling the truth.
     *
     * Null is not a failure. `completedKey` will find a key for a Marmot room
     * that was never derived from it -- the fallback kept for rooms the app no
     * longer makes -- and such a room has no key of its own to sign as, so it
     * signs as the group's threshold key, which is what it always did.
     */
    private suspend fun signingPath(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        key: DkgSession
    ): List<Long>? {
        // A stored nsec signs as itself: its npub is what the world follows, and a tweak would
        // be a key nobody knows (docs/group-stored-secrets.md, D8).
        if (key.origin == KeyOrigin.DEALT) return null
        val thresholdPublicKey = key.thresholdPublicKey ?: return null
        val chatRoomId = localChatRoom.chatRoom.id

        val candidates = listOfNotNull(
            GroupKeyStateManager.keyStateFor(database, chatRoomId)?.pathIndices(),
            SharedKeyDerivation.parsePath(localChatRoom.chatRoom.description),
            SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH
        )

        candidates.firstOrNull { path ->
            runCatching {
                SharedKeyDerivation.marmotGroupId(thresholdPublicKey, path) == chatRoomId
            }.getOrDefault(false)
        }?.let { return it }

        val isCeremonyRoom = key.chatRoomId == chatRoomId
        val isSubgroupCeremony = key.parentChatRoomId == chatRoomId

        if (isCeremonyRoom && (localChatRoom.chatRoom.mlsGroupState == null || isSubgroupCeremony)) {
            return SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH
        }

        return null
    }

    /**
     * The unsigned event a session signs: the caller's fields under the room's
     * own key, with the id computed from them.
     *
     * [path] is the room's, so the author is the room's id -- see
     * [SharedKeyDerivation.marmotGroupId], where those are one value. A null
     * path means no derivation at all, which is the group's threshold key
     * itself; that is what a room not derived from the key signs as, because
     * there is no room key for it to be.
     */
    private fun unsignedEventOf(
        key: DkgSession,
        path: List<Long>?,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        createdAt: Long
    ): Event {
        // Nostr identifies an author by the x-only key a BIP-340 signature
        // verifies against, which for a FROST key is the tweaked key the signing
        // cache carries -- not the 33-byte value the ceremony reports.
        val groupPubKey = SharedKeyDerivation
            .derive(key.thresholdPublicKey!!, path ?: emptyList())
            .hex

        return Event(
            id = EventHasher.hashId(
                pubKey = groupPubKey,
                createdAt = createdAt,
                kind = kind,
                tags = tags,
                content = content
            ),
            pubKey = groupPubKey,
            createdAt = createdAt,
            kind = kind,
            tags = tags,
            content = content,
            sig = ""
        )
    }

    /**
     * Turns a failed FROST step into an exception so it joins [advance]'s single
     * failure path.
     *
     * The library reports these as `Either`, because a partial signature that
     * will not aggregate is a normal outcome of collecting them from other
     * people rather than a bug. This session has one response to all of them —
     * there is no signature, so it dies and the group is told — and what is
     * worth keeping is which step failed.
     */
    private fun <T> Either<Throwable, T>.orThrow(step: String): T = when (this) {
        is Either.Right -> value
        is Either.Left -> throw IllegalStateException("FROST $step failed: ${value.message}", value)
    }

    /** This device's own message of [kind], if it has published one. */
    private suspend fun ownMessage(
        database: GizaDatabase,
        session: FrostSigningSession,
        kind: Kind
    ): FrostSignerMessage? = database.frostSigningSessionDao().getMessage(
        sessionId = session.id,
        userPublicKey = session.userPublicKey,
        kind = kind,
        signerPublicKey = session.userPublicKey
    )

    /**
     * Applies [transform] to the *stored* session and returns what was written.
     *
     * Callers hold a session across several steps, each of which may write; going
     * back to the row means a later write cannot silently undo an earlier one by
     * copying from a stale snapshot.
     */
    private suspend fun update(
        database: GizaDatabase,
        session: FrostSigningSession,
        transform: (FrostSigningSession) -> FrostSigningSession
    ): FrostSigningSession {
        val current = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey) ?: session
        val updated = transform(current)

        if (updated == current) return current

        val stamped = updated.copy(updatedAt = Clock.System.now())
        val shouldWipeNonces = stamped.stage == FrostSigningStage.COMPLETE ||
            stamped.stage == FrostSigningStage.FAILED ||
            stamped.signDeclinedAt != null
        if (shouldWipeNonces) {
            val items = database.frostSigningSessionDao().getItems(stamped.id, stamped.userPublicKey)
            val hasLiveNonce = items.any { it.nonceRandom.isNotEmpty() }
            val clearSignatures = stamped.stage == FrostSigningStage.FAILED && items.any { it.isSigned() }
            if (hasLiveNonce || clearSignatures) {
                val wipedItems = items.map {
                    it.copy(
                        nonceRandom = FrostSigningStateAuth.WIPED_NONCE_SENTINEL,
                        signature = if (stamped.stage == FrostSigningStage.FAILED) null else it.signature,
                    )
                }
                database.withMonotonicStateAdvance {
                    database.frostSigningSessionDao().upsertSessionAndItems(stamped, wipedItems)
                }
                database.scrubFreedPages()
                return stamped
            }
        }
        database.frostSigningSessionDao().upsert(stamped)

        return stamped
    }

    /**
     * Fails a nonterminal group-DM signing session cleanly inside the monotonic state guard so
     * disappearing-message expiry and admin removal never leave live nonces or ciphertext behind.
     */
    suspend fun failForGroupDmScrub(database: GizaDatabase, sessionId: String, reason: String): Boolean =
        // A scrub is the room's, and every profile on this phone with a row in the session
        // carried the same expired message: each row ends.
        database.frostSigningSessionDao().getOwnersOfSession(sessionId)
            .map { owner -> failForGroupDmScrub(database, sessionId, owner, reason) }
            .all { it }

    private suspend fun failForGroupDmScrub(database: GizaDatabase, sessionId: String, userPublicKey: HexKey, reason: String): Boolean {
        val current = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey) ?: return true
        if (current.stage == FrostSigningStage.COMPLETE || current.stage == FrostSigningStage.FAILED) return true
        val updated = update(database, current) { latest ->
            if (latest.stage == FrostSigningStage.COMPLETE || latest.stage == FrostSigningStage.FAILED) {
                latest
            } else {
                latest.copy(stage = FrostSigningStage.FAILED, failureReason = reason)
            }
        }
        return updated.stage == FrostSigningStage.COMPLETE || updated.stage == FrostSigningStage.FAILED
    }

    /**
     * Moves the progress label forward, never back. Stages are declared in the
     * order the session runs them, so a message arriving out of order cannot
     * walk the UI back down the ladder.
     */
    private suspend fun moveTo(
        database: GizaDatabase,
        session: FrostSigningSession,
        stage: FrostSigningStage
    ): FrostSigningSession = update(database, session) { current ->
        val settled =
            current.stage == FrostSigningStage.COMPLETE || current.stage == FrostSigningStage.FAILED

        if (settled || current.stage.ordinal >= stage.ordinal) current else current.copy(stage = stage)
    }

    /**
     * Ends the session, and puts the line saying so in the group's chat with
     * [culprit]'s name in front of it.
     *
     * [content] is that line's predicate. The default is the one a fault gets;
     * a refusal that tips the count writes its own, because what happened there
     * is that a member declined, and the abandonment is the arithmetic of it.
     */
    /**
     * Takes another pass at every session of [dkgSessionId] still running at
     * [generation], which has just become signable here. A session proposed while
     * this device still waited on that generation's certificate stops at the share
     * it did not yet have; nothing else would wake it until the next message.
     *
     * That includes the generation's own key state, which the coordinator proposes
     * the moment its certificate verifies -- often before this device's. On arrival
     * this device could not vouch for it, since the rotation it names was not yet
     * complete here; now it can, so it asks again rather than leaving the owner a
     * question the device can answer (docs/rotate-shares-single-approval.md, Phase 5).
     */
    suspend fun resumeAt(database: GizaDatabase, localChatRoom: LocalChatRoom, dkgSessionId: String, userPublicKey: HexKey, generation: Int) {
        database.frostSigningSessionDao().getOpenSessionsForKey(dkgSessionId, userPublicKey)
            .filter { (it.generation ?: 0) == generation && it.chatRoomId == localChatRoom.chatRoom.id }
            .forEach { session ->
                approveIfVouched(database, session)
                advance(database, localChatRoom, session.id, session.userPublicKey)
            }
    }

    /**
     * Takes another pass at every open session in [localChatRoom] once an inbox key ceremony has
     * finished here (docs/group-inbox.md, D5): an announcement of the key it made, proposed
     * before this device had made it, can now be vouched for or asked about.
     */
    suspend fun resumeInboxAnnouncements(database: GizaDatabase, localChatRoom: LocalChatRoom, userPublicKey: HexKey) {
        database.frostSigningSessionDao().getOpenUnansweredSessionsFor(userPublicKey)
            .filter { it.chatRoomId == localChatRoom.chatRoom.id }
            .forEach { session ->
                approveIfVouched(database, session)
                advance(database, localChatRoom, session.id, session.userPublicKey)
            }
    }

    /**
     * Signs every open key state this user's device can now vouch for and has not
     * been answered about -- what a build that asked about them left waiting. Run
     * by the sweep beside the rituals' (docs/rotate-shares-single-approval.md,
     * Phase 5). Returns how many it approved.
     */
    suspend fun resumeVouched(database: GizaDatabase, userPublicKey: HexKey): Int {
        var resumed = 0
        database.frostSigningSessionDao().getOpenUnansweredSessionsFor(userPublicKey).forEach { session ->
            val ready = isSigned(database, session) || approveIfVouched(database, session)
            if (!ready) return@forEach
            val localChatRoom = database.chatRoomDao().findChatRoomById(session.chatRoomId) ?: return@forEach
            advance(database, localChatRoom, session.id, session.userPublicKey)
            resumed += 1
        }
        return resumed
    }

    /**
     * Atomically declines wallet proposals under [withSessionLock], re-checking that no decision
     * has already been recorded so automatic refusal cannot race concurrent local/remote decisions.
     */
    private suspend fun declineIfWallet(database: GizaDatabase, session: FrostSigningSession): Boolean =
        withSessionLock(database, session.id) {
            val latest = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey) ?: return@withSessionLock false
            if (latest.stage == FrostSigningStage.COMPLETE || latest.stage == FrostSigningStage.FAILED) {
                return@withSessionLock false
            }
            if (!declinesAsWallet(database, latest)) return@withSessionLock false
            update(database, latest) { it.copy(signDeclinedAt = Clock.System.now()) }
            true
        }

    /**
     * Atomically approves [session] on its owner's behalf under [withSessionLock] when
     * [signsAsItsOwnKeyState] or [announcesItsRotatedInbox] says this device can. Checks terminal
     * stage, existing approve/decline decision markers, already-signed items, and signer-set
     * membership inside the lock — while exempting automatic vouching from the UI-only
     * `approvalRequestedAt` gate required for manual kind:10044 approval.
     */
    internal suspend fun approveIfVouched(database: GizaDatabase, session: FrostSigningSession): Boolean =
        withSessionLock(database, session.id) {
            val latest = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey) ?: return@withSessionLock false
            if (latest.stage == FrostSigningStage.COMPLETE || latest.stage == FrostSigningStage.FAILED) {
                return@withSessionLock false
            }
            if (latest.signApprovedAt != null || latest.signDeclinedAt != null) {
                return@withSessionLock false
            }
            val items = database.frostSigningSessionDao().getItems(latest.id, latest.userPublicKey)
            if (items.isNotEmpty() && items.all { it.isSigned() }) return@withSessionLock false
            if (latest.signerIdList()?.contains(latest.signerId) == false) return@withSessionLock false
            if (!signsAsItsOwnKeyState(database, latest) && !announcesItsRotatedInbox(database, latest)) {
                return@withSessionLock false
            }
            logger.i("Session ${latest.id} is a key state this device can vouch for; signing")
            update(database, latest) { it.copy(signApprovedAt = Clock.System.now()) }
            true
        }

    /**
     * Ends every session of [dkgSessionId] still running at a generation older than
     * [generation], whose shares are about to be deleted (docs/frost-share-refresh.md,
     * Phase 8). Out loud: a session that would otherwise stall on a share that no
     * longer exists says why, and it is safe to ask again.
     */
    suspend fun failRotated(database: GizaDatabase, dkgSessionId: String, userPublicKey: HexKey, generation: Int) {
        database.frostSigningSessionDao().getOpenSessionsForKey(dkgSessionId, userPublicKey)
            .filter { (it.generation ?: 0) < generation }
            .forEach { session ->
                fail(
                    database = database,
                    session = session,
                    reason = "This share was rotated before the session finished",
                    content = "was asked to sign with shares the group has since rotated. Nothing was signed, and it is safe to ask again."
                )
            }
    }

    private suspend fun fail(
        database: GizaDatabase,
        session: FrostSigningSession,
        reason: String,
        culprit: HexKey = session.userPublicKey,
        content: String = "abandoned the signature. Nothing was signed, and it is safe to ask again.",
        // A member's FAILURE or DECLINE is dated by their message; anything this device decided, now.
        at: Instant = Clock.System.now(),
    ) = failOnce(database, null, session, reason, culprit, content, null, at)

    /** Ends a local fault and queues its announcement in the same transaction. */
    private suspend fun failOut(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        reason: String,
    ) = failOnce(database, localChatRoom, session, reason, session.userPublicKey, content = "abandoned the signature. Nothing was signed, and it is safe to ask again.", wireReason = reason, at = Clock.System.now())

    private suspend fun failOnce(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom?,
        session: FrostSigningSession,
        reason: String,
        culprit: HexKey,
        content: String,
        wireReason: String?,
        at: Instant,
    ) {
        val current = database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey) ?: session
        if (current.stage == FrostSigningStage.FAILED || current.stage == FrostSigningStage.COMPLETE) return
        if (hasVerifiedSignatures(database, current)) {
            runCatching { complete(database, current) }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    logger.e("Session ${current.id} holds verified signatures but could not be completed during fail()", err)
                }
            return
        }

        beforeFailureCommitForTest?.invoke(current)
        val failed = settleSession(
            database = database,
            session = current,
            stage = FrostSigningStage.FAILED,
            failureReason = reason,
            onCommitted = { committed ->
                if (localChatRoom != null && wireReason != null &&
                    database.frostSigningSessionDao().getMessagesByKind(committed.id, committed.userPublicKey, FrostSigningEvents.FAILURE).isEmpty()
                ) {
                    check(broadcast(database, localChatRoom, committed, FrostSigningEvents.FAILURE, wireReason)) {
                        "Could not queue the signing failure"
                    }
                    database.frostSigningSessionDao().upsert(
                        FrostSignerMessage(
                            sessionId = committed.id,
                            userPublicKey = committed.userPublicKey,
                            signerPublicKey = committed.userPublicKey,
                            kind = FrostSigningEvents.FAILURE,
                            payload = wireReason,
                        )
                    )
                    afterFailurePersistForTest?.invoke()
                }
                announce(database, committed, ChatMessage.TYPE_FROST_FAILED, content, culprit, at)
            },
        )
        if (failed != null) database.scrubFreedPages()
    }

    /**
     * Terminally aborts an external signing request in its own room. A completed or already
     * signed session wins the race; otherwise the group receives one FAILURE and late approvals
     * are no longer actionable.
     */
    suspend fun abortExternal(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        userPublicKey: HexKey,
        reason: String,
    ): Boolean = withSessionLock(database, sessionId) {
        val session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey)
            ?: return@withSessionLock false
        if (session.chatRoomId != localChatRoom.chatRoom.id) return@withSessionLock false
        failAndBroadcastOnce(database, localChatRoom, session, reason)
    }

    private class FailureBroadcastRefused : Exception()

    /** Caller holds the session lock shared with [advance]. */
    private suspend fun failAndBroadcastOnce(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        reason: String,
    ): Boolean {
        val published = try {
            database.useWriterConnection { transactor ->
                transactor.immediateTransaction {
                    val latest = current(database, session)
                    if (latest.stage == FrostSigningStage.COMPLETE || latest.stage == FrostSigningStage.FAILED) {
                        return@immediateTransaction false
                    }
                    // applySignatures checks FAILED in its own transaction. If its valid signatures
                    // committed first, leave them untouched and complete after this transaction.
                    if (hasVerifiedSignatures(database, latest)) return@immediateTransaction false
                    if (database.frostSigningSessionDao().getMessagesByKind(
                            latest.id,
                            latest.userPublicKey,
                            FrostSigningEvents.FAILURE,
                        ).isNotEmpty()
                    ) {
                        fail(database, latest, reason)
                        return@immediateTransaction false
                    }

                    // State, nonce wipe, transcript, outbound payload, and its dedup marker are one
                    // commit: a crash cannot leave a durable FAILED row with an orphaned ceremony.
                    fail(database, latest, reason)
                    val failed = current(database, latest)
                    if (failed.stage != FrostSigningStage.FAILED) return@immediateTransaction false
                    if (!broadcast(database, localChatRoom, failed, FrostSigningEvents.FAILURE, reason)) {
                        throw FailureBroadcastRefused()
                    }
                    database.frostSigningSessionDao().upsert(
                        FrostSignerMessage(
                            sessionId = latest.id,
                            userPublicKey = latest.userPublicKey,
                            signerPublicKey = failed.userPublicKey,
                            kind = FrostSigningEvents.FAILURE,
                            payload = reason,
                        )
                    )
                    true
                }
            }
        } catch (_: FailureBroadcastRefused) {
            false
        } finally {
            withContext(NonCancellable) {
                database.flushPendingStateEpochCommit()
                database.flushPendingWalScrubIfNeeded()
            }
        }
        if (!published) {
            val latest = current(database, session)
            if (latest.stage != FrostSigningStage.COMPLETE &&
                latest.stage != FrostSigningStage.FAILED &&
                hasVerifiedSignatures(database, latest)
            ) {
                fail(database, latest, reason)
            }
        }
        return published
    }

    /** The stored session, for reading a column back before overwriting it. */
    private suspend fun current(
        database: GizaDatabase,
        session: FrostSigningSession
    ): FrostSigningSession =
        database.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey) ?: session

    /**
     * Whether this session is waiting on its owner to agree to sign.
     *
     * Mirrors the gate in [advance]: pending exactly when [advance] would stop at
     * it. The two must agree, or the screen offers an approval that does nothing,
     * or none while the session sits still.
     */
    fun isAwaitingApproval(
        session: FrostSigningSession,
        items: List<FrostSigningItem>
    ): Boolean {
        if (session.stage == FrostSigningStage.COMPLETE || session.stage == FrostSigningStage.FAILED) {
            return false
        }

        // The group signed it without needing this member, and [advance] closes
        // the session on its next pass without asking them anything. Offering the
        // decision anyway would be offering two bad answers: a nonce nobody is
        // waiting for, or a refusal nobody is counting.
        if (items.isNotEmpty() && items.all { it.isSigned() }) return false

        // The same, one stage earlier (Curare's F1). A signer set is written once and names only
        // members who offered a nonce, so a set that leaves this member out is final: an approval
        // now would publish a nonce nobody reads, and a refusal nobody counts. Asked anyway, the
        // second three members of a 4-of-7 group approved proposals the first three had already
        // taken to signers.
        if (session.signerIdList()?.contains(session.signerId) == false) return false

        if (session.approvalRequestedAt == null && items.any {
            Event.fromJsonOrNull(it.unsignedEventJson)?.kind == InboxAnnouncement.KEY_KIND
        }) return false

        // Either answer is an answer. A member who refused is not asked again,
        // even though the session is still open around them: the question was
        // theirs to answer once, and it has been.
        return session.signApprovedAt == null && session.signDeclinedAt == null
    }

    internal enum class DecisionAttemptResult {
        APPROVED,
        DECLINED,
        DECLINED_BY_POLICY,
        IGNORED_ALREADY_DECIDED,
    }

    /**
     * Records that this device's owner agreed to sign, then lets the session run
     * as far as the next thing it is waiting on.
     *
     * Approving a session not waiting on it is a no-op rather than an error: a
     * stale screen left open across a redelivery should not publish anything.
     */
    suspend fun approve(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        /** Whose answer: a session id names one row per profile taking part. */
        userPublicKey: HexKey,
    ) {
        approveWithOutcome(database, localChatRoom, sessionId, userPublicKey)
    }

    /**
     * Atomically checks [isAwaitingApproval] and records either an approval or policy refusal
     * under [withSessionLock], guaranteeing first-decision-wins serialization against concurrent
     * local or remote [decline] calls before invoking [advance].
     */
    internal suspend fun approveWithOutcome(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        userPublicKey: HexKey,
    ): DecisionAttemptResult {
        val result = withSessionLock(database, sessionId) {
            val session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey)
                ?: return@withSessionLock DecisionAttemptResult.IGNORED_ALREADY_DECIDED
            if (session.chatRoomId != localChatRoom.chatRoom.id) {
                logger.w("Signing session $sessionId belongs to room ${session.chatRoomId}, not ${localChatRoom.chatRoom.id}; ignoring approve")
                return@withSessionLock DecisionAttemptResult.IGNORED_ALREADY_DECIDED
            }
            val items = database.frostSigningSessionDao().getItems(sessionId, userPublicKey)

            if (!isAwaitingApproval(session, items)) {
                logger.i("Session $sessionId is not waiting on an approval; ignoring it")
                return@withSessionLock DecisionAttemptResult.IGNORED_ALREADY_DECIDED
            }

            // Nothing should be asking, since [processSigningPayload] declines these on arrival. This is
            // the backstop, for a session filed before it did.
            if (refusedSessionReason(session, items) != null) {
                logger.w("Session $sessionId is a wallet's to sign, and this device declines those; declining")
                update(database, session) { it.copy(signDeclinedAt = Clock.System.now()) }
                return@withSessionLock DecisionAttemptResult.DECLINED_BY_POLICY
            }

            // The same backstop for a profile or a post nothing would show, for a
            // session an older build filed before it declined those on arrival.
            if (isUnshowableSession(session, items)) {
                logger.w("Session $sessionId signs a profile or a post nothing could show; declining")
                update(database, session) { it.copy(signDeclinedAt = Clock.System.now()) }
                return@withSessionLock DecisionAttemptResult.DECLINED_BY_POLICY
            }

            // A message from the group this device did not read on arrival -- filed by an
            // older build, or reached here some other way -- is declined, never signed blind.
            // Read means filed: GroupDmSender.record wrote it as outgoing. D13.
            if (session.subject == FrostSigningSubject.EVENTS && GroupDmRefusal.involvesItems(items) &&
                database.groupDmDao().getMessageBySigningSession(sessionId) == null
            ) {
                logger.w("Session $sessionId signs a message from the group this device has not read; declining")
                update(database, session) { it.copy(signDeclinedAt = Clock.System.now()) }
                return@withSessionLock DecisionAttemptResult.DECLINED_BY_POLICY
            }

            // Checked again rather than trusted from arrival: the group's admins can change
            // while a member decides, and the seal has to hold the ones it has when it signs.
            // docs/confederation.md, D6.
            confederationRefusalNow(database, localChatRoom, session, items)?.let { why ->
                logger.w("Session $sessionId: $why")
                database.confederationDao().getSigning(sessionId, userPublicKey)?.let {
                    database.confederationDao().upsertSigning(it.copy(refusal = why))
                }
                update(database, session) { it.copy(signDeclinedAt = Clock.System.now()) }
                return@withSessionLock DecisionAttemptResult.DECLINED_BY_POLICY
            }

            // And the inbox's, checked again: a newer key can be made, or the admins change,
            // while a member decides. docs/group-inbox.md, D5.
            when (val verdict = inboxVerdictNow(database, localChatRoom, session, items)) {
                is InboxRefusal.Verdict.Refuse -> {
                    logger.w("Session $sessionId: ${verdict.reason}")
                    InboxRefusal.remember(database, sessionId, localChatRoom.chatRoom.id, verdict.reason)
                    update(database, session) { it.copy(signDeclinedAt = Clock.System.now()) }
                    return@withSessionLock DecisionAttemptResult.DECLINED_BY_POLICY
                }
                InboxRefusal.Verdict.Pending -> {
                    logger.i("Session $sessionId is waiting for its inbox key ceremony; ignoring approval")
                    return@withSessionLock DecisionAttemptResult.IGNORED_ALREADY_DECIDED
                }
                InboxRefusal.Verdict.Allow, null -> Unit
            }

            // And a stored secret's, checked again: a holder can decline the deal, or the
            // group retire the secret, while a member decides. docs/group-stored-secrets.md.
            val storedSecretKey = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey)
            if (storedSecretKey != null && isCrossRoomDealtKey(storedSecretKey, session.chatRoomId)) {
                failCrossRoomDealtSession(database, session)
                return@withSessionLock DecisionAttemptResult.DECLINED_BY_POLICY
            }
            val storedSecretEvents = items.mapNotNull { Event.fromJsonOrNull(it.unsignedEventJson) }
            if (storedSecretKey != null) {
                StoredSecretRefusal.of(database, storedSecretKey, storedSecretEvents, session.chatRoomId)?.let { why ->
                    logger.w("Session $sessionId: $why")
                    update(database, session) { it.copy(signDeclinedAt = Clock.System.now()) }
                    return@withSessionLock DecisionAttemptResult.DECLINED_BY_POLICY
                }
            }

            update(database, session) { it.copy(signApprovedAt = Clock.System.now()) }
            logger.i("Session $sessionId: signing approved")
            DecisionAttemptResult.APPROVED
        }
        if (result == DecisionAttemptResult.APPROVED || result == DecisionAttemptResult.DECLINED_BY_POLICY) {
            advance(database, localChatRoom, sessionId, userPublicKey)
        }
        return result
    }

    /**
     * Refuses to sign, and tells the group so the coordinator can pick somebody
     * else rather than wait.
     *
     * A t-of-n group can sign without this member, so declining is a normal
     * outcome and not a failure of the session — but only if it is said out loud.
     * Silence is indistinguishable from a phone in a pocket.
     *
     * It used to end the session on the spot, which made one member's no into
     * everybody's. Now it is one refusal among however many the key can do
     * without: [recordDecline] counts them, on this device as on every other,
     * and the session is abandoned only once fewer than the threshold could
     * still sign -- so in a 2-of-3 group the first refusal changes nothing the
     * other two can do, and the second ends it.
     *
     * The same shape as [approve]: the decision is written to the row, and
     * [advance] does the publishing, so that a device killed in between says
     * it on the next message rather than never.
     */
    suspend fun decline(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        /** Whose answer: a session id names one row per profile taking part. */
        userPublicKey: HexKey,
    ) {
        declineWithOutcome(database, localChatRoom, sessionId, userPublicKey)
    }

    internal suspend fun declineWithOutcome(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        userPublicKey: HexKey,
    ): DecisionAttemptResult {
        val result = withSessionLock(database, sessionId) {
            val session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey)
                ?: return@withSessionLock DecisionAttemptResult.IGNORED_ALREADY_DECIDED
            if (session.chatRoomId != localChatRoom.chatRoom.id) {
                logger.w("Signing session $sessionId belongs to room ${session.chatRoomId}, not ${localChatRoom.chatRoom.id}; ignoring decline")
                return@withSessionLock DecisionAttemptResult.IGNORED_ALREADY_DECIDED
            }
            val items = database.frostSigningSessionDao().getItems(sessionId, userPublicKey)

            if (!isAwaitingApproval(session, items)) {
                logger.i("Session $sessionId is not waiting on an approval; ignoring the refusal")
                return@withSessionLock DecisionAttemptResult.IGNORED_ALREADY_DECIDED
            }

            update(database, session) { it.copy(signDeclinedAt = Clock.System.now()) }
            logger.i("Session $sessionId: signing declined")
            DecisionAttemptResult.DECLINED
        }
        if (result == DecisionAttemptResult.DECLINED) {
            advance(database, localChatRoom, sessionId, userPublicKey)
        }
        return result
    }

    /**
     * Broadcasts this device's refusal AND files it, so it is counted here the
     * way it will be everywhere else.
     *
     * Not [publishOwn], although it is the same two steps in the same order,
     * because the local copy is not just a copy: filing it is what may end the
     * session, and [recordDecline] is the one place that decides.
     */
    /**
     * Re-publishes what this device wrote for a session, for the members it has
     * heard nothing from. Returns whether anything went out.
     *
     * A member can be left with nothing at all for a session they would have
     * agreed to. Several ways, and only some of them heal on their own: a group
     * event that decrypted to nothing because MLS had moved its ratchet past the
     * generation it arrived at, which is terminal at the receiver and invisible
     * to the sender (`docs/mls-skipped-keys.md`); a disappearing-message group
     * whose kind:445 expired off the relay before they synced; a member added to
     * the room after the proposal, holding a share from an earlier ceremony. In
     * each of them the session sits in [FrostSigningStage.COLLECTING_NONCES]
     * until somebody gives up, and the member it was waiting on never knew.
     *
     * A resend repairs all three because a resent message is a *new* message:
     * new `created_at`, new id, encrypted at a generation the receiver has not
     * passed, carrying a fresh expiry.
     *
     * ### Only this device's own messages, and only the coordinator's
     *
     * What goes out is the proposal, the signer set and the signature -- the
     * three the coordinator authors. A member's nonce, partial signature or
     * refusal is not resent and cannot be: [record] files a signer's message
     * under the inner event's own `pubKey`, so a relayed copy would be filed
     * under the relayer, and for a refusal that is a way to manufacture one.
     * Nor is there a need. A nonce and a partial signature are read by nobody
     * but the coordinator -- [orderedNonces] and [orderedPartialSignatures] are
     * both called under `isCoordinator` -- and the coordinator already holds
     * them, which is how it knows who is quiet. What the resend does for a
     * silent member instead is name them, in `FrostSilentMembersTag`, so their
     * own device republishes what it already said. See [republishOwn].
     *
     * Coordinator-only, and that is correctness rather than etiquette.
     * [acceptProposal] takes `coordinatorPublicKey` from the proposal's author,
     * so a non-coordinator resending it to a member with no session row would
     * have that member believe the resender coordinates -- and then drop the
     * real coordinator's signer set through [isFromCoordinator].
     *
     * ### Who it goes to
     *
     * [membersOwing], which asks what the stage makes sense of: who has said
     * nothing at all while nonces are being collected, and which of the chosen
     * signers has yet to sign once they have been chosen. The first question
     * asked at the second stage names only members who owe nothing, which is
     * how a session could sit in [FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES]
     * with a control that refused to knock.
     *
     * ### The minimum the stage requires
     *
     * | stage | what goes out |
     * |---|---|
     * | [FrostSigningStage.COLLECTING_NONCES] | the proposal |
     * | [FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES] | the proposal, then the signer set |
     * | [FrostSigningStage.COMPLETE] | the proposal, then the signature |
     * | [FrostSigningStage.FAILED] | nothing -- refused |
     *
     * The proposal goes in every case because a device with no session row can
     * apply nothing else: a signer set naming ids it has no items for, and a
     * signature over events it has never seen, are both dropped.
     * [FrostSigningStage.COMPLETE] is worth repeating rather than skipping --
     * a member who never received the signature never ran [complete], so the
     * signed events were never applied to their store.
     *
     * Two and not three, deliberately. Publishing in bursts is what the
     * skipped-keys bug feeds on, and a recovery for it that re-creates it is no
     * recovery. `MlsGroupCache` covers a burst decrypted in one sync, which is
     * what makes [proposeSigningBatch]'s own two-message burst work; this stays
     * inside the same budget.
     *
     * A failed session is refused rather than repaired. Its items' nonce seeds
     * have been published against an aggregate already, so the retry is a fresh
     * proposal and never this one again -- which is what [fail] tells the group.
     */
    /**
     * Asks again about several sessions, one after another, and says how many
     * actually published.
     *
     * One at a time and spaced, which is the whole reason this is here rather
     * than a loop at the call site: a caller that launched [resend] per session
     * would put every one of their two-message bursts into the same second, and
     * the room's tolerance for that is the thing `MlsGroupCache` documents the
     * limits of. See [RESEND_SPACING].
     *
     * A session that publishes nothing is stepped over rather than stopping the
     * run -- a cooldown that has not expired, or one that turns out to be
     * waiting on nobody, is a reason to skip it and not to abandon the others.
     * The count returned is of the ones that went out, so a caller can say "two
     * of three" rather than claiming all of them.
     */
    suspend fun resendAll(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionIds: List<String>,
        userPublicKey: HexKey,
    ): Int {
        var sent = 0

        sessionIds.forEachIndexed { index, sessionId ->
            // Before, not after, so the last session is not followed by a pause
            // nobody is waiting through.
            if (index > 0) delay(RESEND_SPACING)

            if (resend(database, localChatRoom, sessionId, userPublicKey)) sent++
        }

        logger.i("Asked again about $sent of ${sessionIds.size} session(s)")

        return sent
    }

    suspend fun resend(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        userPublicKey: HexKey,
    ): Boolean {
        val session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey) ?: return false
        if (database.groupDmScrubJobDao().hasSigningSession(sessionId)) {
            logger.i("Session $sessionId carried an expired group message; not resending it")
            return false
        }
        if (session.chatRoomId != localChatRoom.chatRoom.id) {
            logger.w("Signing session $sessionId belongs to room ${session.chatRoomId}, not ${localChatRoom.chatRoom.id}; not resending")
            return false
        }
        val sessionKey = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey)
        if (sessionKey != null && isCrossRoomDealtKey(sessionKey, session.chatRoomId)) {
            failCrossRoomDealtSession(database, session)
            return false
        }

        if (!session.isCoordinator()) {
            logger.i("Session $sessionId was not proposed by this device; it is not ours to resend")
            return false
        }

        if (session.stage == FrostSigningStage.FAILED) {
            logger.i("Session $sessionId was abandoned; nothing to resend. Propose afresh instead")
            return false
        }

        val items = database.frostSigningSessionDao().getItems(sessionId, userPublicKey)
        if (items.isEmpty()) {
            logger.w("Session $sessionId holds no items; nothing to resend")
            return false
        }

        val now = Clock.System.now()
        session.resentAt?.let { last ->
            if (now - last < RESEND_COOLDOWN) {
                logger.i("Session $sessionId was resent less than $RESEND_COOLDOWN ago; not again yet")
                return false
            }
        }

        val owed = membersOwing(database, session)
        if (owed.isEmpty()) {
            logger.i("Session $sessionId is waiting on nobody; nothing to resend")
            return false
        }

        // The proposal as it was first sent: the events, or the transaction.
        val (proposalKind, proposalContent, proposalTags) = when (session.subject) {
            FrostSigningSubject.EVENTS -> {
                val unsigned = items.mapNotNull { Event.fromJsonOrNull(it.unsignedEventJson) }
                if (unsigned.size != items.size) {
                    // Refused rather than shortened. A proposal that quietly lost an
                    // event would have every signer's contribution rejected for being
                    // the wrong length, which is a stall with nothing to blame.
                    logger.w(
                        "Session $sessionId: only ${unsigned.size} of ${items.size} stored events could " +
                            "be read; not resending a proposal that is missing one"
                    )
                    return false
                }
                Triple(
                    FrostSigningEvents.PROPOSAL,
                    FrostSigningEvents.encodeProposal(unsigned),
                    // What a confederation event is checked with goes again with it.
                    ConfederationRefusal.carriedTagsFor(database, sessionId, userPublicKey) +
                        // And a reply's manifest (docs/group-inbox.md, D11).
                        InboxRefusal.carriedTagsFor(database, sessionId)
                )
            }

            // A Bennu peer's, declined on arrival: this device proposed none, so has
            // none to resend.
            FrostSigningSubject.TRANSACTION, FrostSigningSubject.SWEEP -> {
                logger.w("Session $sessionId: a wallet's, which this device does not propose; nothing to resend")
                return false
            }
        }

        logger.i(
            "Resending session $sessionId at ${session.stage} to ${owed.size} member(s) " +
                "(${owed.joinToString { it.take(8) }})"
        )

        // The proposal first, so a device that has nothing has somewhere to file
        // what follows it.
        var sent = broadcast(
            database = database,
            localChatRoom = localChatRoom,
            session = session,
            kind = proposalKind,
            content = proposalContent,
            includeKey = true,
            silentMembers = owed.toList(),
            extraTags = proposalTags
        )

        when (session.stage) {
            FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES -> {
                val chosen = session.signerIdList()
                val aggregated = items.map { it.aggregatedNonce }
                if (chosen != null && aggregated.all { it != null }) {
                    val extraSent = broadcast(
                        database = database,
                        localChatRoom = localChatRoom,
                        session = session,
                        kind = FrostSigningEvents.SIGNER_SET,
                        content = joinPayload(aggregated.map { it!! }),
                        signerIds = chosen
                    )
                    sent = sent || extraSent
                }
            }

            FrostSigningStage.COMPLETE -> {
                val signatures = items.map { it.signature }
                if (signatures.all { it != null }) {
                    val extraSent = broadcast(
                        database = database,
                        localChatRoom = localChatRoom,
                        session = session,
                        kind = FrostSigningEvents.SIGNATURE,
                        content = joinPayload(signatures.map { it!! })
                    )
                    sent = sent || extraSent
                }
            }

            FrostSigningStage.COLLECTING_NONCES, FrostSigningStage.FAILED -> Unit
        }

        if (!sent) {
            logger.w("Session $sessionId: no resend could be queued; leaving its resend state unchanged")
            return false
        }

        update(database, session) { it.copy(resentAt = now) }
        announceResent(database, session, owed.size)

        return true
    }

    /**
     * The share holders this session is still waiting on, which is a different
     * set of people at each stage.
     *
     * Off the ceremony rather than off the room, like [recordDecline]'s own
     * count and `FrostSigningUIState.Loaded.members`: a room can hold members
     * added after its key was made who hold no share, and a subgroup's ceremony
     * room is the parent, which holds everybody the subgroup is not. A door that
     * cannot answer is not one to knock on.
     *
     * ### The question changes when the stage does
     *
     * While nonces are being collected the question is who has said *nothing*,
     * and a member with any message on file has answered it.
     *
     * Past that point that reading is not merely imprecise, it is inverted. A
     * session reaches [FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES] only
     * because enough members offered a nonce, so everybody who could be holding
     * it up has been heard from -- and asking who is silent returns the members
     * who were never chosen and owe nothing, while the chosen signer whose
     * partial signature went missing is never named. That is a knock on the
     * wrong door; and once the unchosen have answered or refused it is no knock
     * at all, because the set is empty and [resend] gives up before it reaches
     * the stage it was written for.
     *
     * So the later stage asks its own question: of the signers the coordinator
     * chose, who has yet to send a partial signature. Naming them is the half of
     * a resend that only they can carry out -- a partial signature is read by
     * nobody but the coordinator, so one lost on the way here can be repeated by
     * no other device. See [republishOwn].
     *
     * [FrostSigningStage.COMPLETE] keeps the first reading, and correctly: the
     * signature is the coordinator's own and nobody answers it, so having heard
     * nothing at all is still exactly what it means to have missed the session.
     *
     * A member who declined is never here, at either stage. They answered, and
     * the session is counting their refusal; knocking again would be asking a
     * question they have already closed.
     */
    suspend fun membersOwing(
        database: GizaDatabase,
        session: FrostSigningSession
    ): Set<HexKey> {
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return emptySet()
        if (isCrossRoomDealtKey(key, session.chatRoomId)) return emptySet()
        val holders = signerIds(database, key, session)

        val collectingPartials = session.stage == FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES
        val chosen = session.signerIdList()?.toSet()

        // Whose answer the session is short of: the chosen signers once there
        // are any, every share holder before that. A stage that says signers
        // have been chosen and names none is nothing to knock about -- it cannot
        // happen, since [advance] writes the ids before it moves the stage, and
        // guessing at the set would be guessing at who is owed.
        val asked = when {
            !collectingPartials -> holders.keys
            chosen != null -> holders.filterValues { it in chosen }.keys
            else -> return emptySet()
        }

        val answered = database.frostSigningSessionDao()
            .getMessagesForSession(session.id, session.userPublicKey)
            .filter { message ->
                // A nonce is the previous stage's answer. Counting it here is
                // what made every signer look like somebody who had replied.
                !collectingPartials ||
                    message.kind == FrostSigningEvents.PARTIAL_SIGNATURE ||
                    message.kind == FrostSigningEvents.DECLINE
            }
            .map { it.signerPublicKey }
            .toSet()

        return asked - answered - session.userPublicKey
    }

    /**
     * Takes every answered session in a room as far as its stored messages now
     * allow. The one thing here that no message drives.
     *
     * Being message-driven is this manager's whole shape, and it is not quite
     * enough on its own. A pass of [advance] is where a device publishes its
     * nonce and its partial signature, and a device killed part way through one
     * -- the coordinator's signer set recorded, the signature not yet made --
     * has nothing left to wake it. The message that would have is already filed,
     * so it is never processed again; and the coordinator's [resend] cannot
     * reach past that either, because what it asks a quiet member for is a
     * message this device believes it has already sent.
     *
     * **It publishes nothing new.** [advance]'s own gates decide what goes out,
     * and each asks whether a message exists rather than whether a stage says it
     * ran, so a session with nothing outstanding takes no steps at all. Only
     * sessions whose owner has answered are advanced, so this cannot put this
     * device's material behind events nobody agreed to: the approval gate is the
     * one thing a resume must not reach past, and this does not come near it.
     * Every open session has its stored messages filed first, answered or not --
     * filing publishes nothing -- and a stored proposal that never became a
     * session is accepted as an arriving one would be, which asks its owner.
     * [nostrPrivateKey] is the key the inbound path hands an arriving one, for a message from
     * the group, whose manifest it opens; without it that proposal is held as before.
     *
     * A refusal is an answer too, and resumes for the same reason: a device
     * killed between deciding and publishing says it on the next pass rather
     * than leaving the group waiting on a member who has already made up their
     * mind.
     */
    suspend fun resumeAnswered(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        /** Whose sessions: each profile in the room has its own rows. */
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray? = null,
    ) {
        val sessionIds = database.frostSigningSessionDao()
            .getSessionIdsForChatRoom(localChatRoom.chatRoom.id, userPublicKey)

        // The room's stored signing messages, read once for every session (Curare's F4). The inbound
        // path stores a message before dispatching it, so a device killed between the two holds, say,
        // a signer set that never reached the session's rows, and advancing from the rows alone
        // returns before signing. Filing them again first is idempotent and publishes nothing.
        val storedMessages = storedSigningMessages(database, localChatRoom)

        acceptStoredProposals(database, localChatRoom, storedMessages, known = sessionIds.toSet(), userPublicKey = userPublicKey, nostrPrivateKey = nostrPrivateKey)

        // Enumerate raw session IDs first and authenticate/filter/advance each session inside its
        // own catch so one tampered/corrupt session fails closed without halting healthy sessions.
        sessionIds.forEach { sessionId ->
            try {
                val stored = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey) ?: return@forEach
                if (stored.stage == FrostSigningStage.FAILED) return@forEach

                // Filed before the session is judged, whatever its owner has said. Filing is no answer
                // on their behalf -- it publishes nothing -- and what it files can settle the session:
                // the group's final signature, stored and never dispatched, on a device whose owner
                // was asked and has not answered. Judged first, that session was left alone and
                // stayed under *Needs you* holding everything that settles it.
                if (stored.stage != FrostSigningStage.COMPLETE &&
                    !replayStoredMessages(database, localChatRoom, stored, storedMessages)
                ) {
                    return@forEach
                }

                val session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey) ?: return@forEach
                val resumable = session.stage != FrostSigningStage.COMPLETE &&
                    session.stage != FrostSigningStage.FAILED &&
                    (session.signApprovedAt != null ||
                        session.signDeclinedAt != null ||
                        session.approvalRequestedAt == null ||
                        isSigned(database, session) ||
                        session.isCoordinator())
                if (session.stage == FrostSigningStage.COMPLETE) {
                    resumeCompletedSession(database, session.id, session.userPublicKey)
                } else if (resumable) {
                    advance(database, localChatRoom, session.id, session.userPublicKey)
                }
            } catch (e: DatabaseSecretDecryptionException) {
                logger.e("Session $sessionId failed integrity verification during resume; skipping", e)
            } catch (e: DatabaseSecretKeyException) {
                logger.e("Session $sessionId failed secret key verification during resume; skipping", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Session $sessionId could not be recovered; skipping", e)
            }
        }
    }

    /**
     * Proposals the room's transport stored and that never became a session: a device killed
     * between storing one and dispatching it. Nothing else would ever accept them -- a redelivered
     * proposal is a duplicate the store drops -- so each goes through the acceptance an arriving
     * proposal gets, authentication and all, and waits for its owner as it would have.
     *
     * Event proposals only. A wallet's proposal is one Giza declines aloud, and the wallets' own
     * sessions were removed on purpose (docs/giza-wallet-removal.md); a stored one coming back
     * would be a refusal sent for a session nobody is still running.
     */
    private suspend fun acceptStoredProposals(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        storedMessages: List<Event>,
        known: Set<String>,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray?,
    ) {
        storedMessages
            .filter { it.kind == FrostSigningEvents.PROPOSAL }
            .mapNotNull { proposal -> FrostSigningEvents.parseSessionId(proposal.tags)?.let { it to proposal } }
            .filter { (sessionId, _) -> sessionId !in known }
            .distinctBy { (sessionId, _) -> sessionId }
            .forEach { (sessionId, proposal) ->
                try {
                    logger.i("Signing session $sessionId was stored and never opened; accepting its proposal")
                    processSigningPayload(
                        database = database,
                        localChatRoom = localChatRoom,
                        innerEvent = proposal,
                        userPublicKey = userPublicKey,
                        nostrPrivateKey = nostrPrivateKey,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (e: Throwable) {
                    logger.e("Stored proposal for session $sessionId could not be accepted; skipping", e)
                }
            }
    }

    /** Replays completed signatures whose artifacts or effects were interrupted after the terminal commit. */
    suspend fun resumeCompleted(database: GizaDatabase, userPublicKey: HexKey) {
        database.frostSigningSessionDao().getCompletedSessionIdsForUser(userPublicKey).forEach { sessionId ->
            try {
                resumeCompletedSession(database, sessionId, userPublicKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Session $sessionId could not be recovered; skipping", e)
            }
        }
    }

    private suspend fun resumeCompletedSession(database: GizaDatabase, sessionId: String, userPublicKey: HexKey) = withSessionLock(database, sessionId) {
        val session = database.frostSigningSessionDao().getSessionById(sessionId, userPublicKey)
            ?.takeIf { it.stage == FrostSigningStage.COMPLETE && it.subject == FrostSigningSubject.EVENTS } ?: return@withSessionLock
        if (database.groupDmScrubJobDao().hasSigningSession(session.id)) {
            logger.i("Completed signing session ${session.id} has a scrub job; skipping cold recovery")
            return@withSessionLock
        }
        val room = database.chatRoomDao().findChatRoomById(session.chatRoomId) ?: return@withSessionLock
        val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey).sortedBy { it.itemIndex }
        if (items.isEmpty()) return@withSessionLock
        if (isGroupDmScrubbedOrRemovedAdmin(database, session, items)) {
            logger.i("Completed signing session ${session.id} has an expiry or admin-removal scrub job; skipping cold recovery")
            return@withSessionLock
        }
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey)
        if (key != null && isCrossRoomDealtKey(key, session.chatRoomId)) {
            logger.w("Completed session ${session.id} references dealt key ${session.dkgSessionId} from another group; skipping cold recovery")
            return@withSessionLock
        }
        val signedEvents = verifiedSignedEvents(items)
        val storedKey = key?.takeIf { it.origin == KeyOrigin.DEALT }?.id
        recordSignedEvents(database, session, signedEvents, storedKey)

        val deferred = if (hasOwnSigningGovernanceProposal(database, session.id, session.userPublicKey)) {
            coordinatorSignatureBroadcastIfMissing(database, room, session)
        } else {
            null
        }
        followThroughCompleted(database, session, signedEvents, deferred)
    }

    /**
     * Re-publishes the messages *this* device authored for a session, because
     * the coordinator says it never received them.
     *
     * The other half of a resend, and the only half that can repair a signal
     * lost on its way *to* the coordinator. [advance] republishes a message it
     * has no local copy of; a device that published its nonce and recorded it
     * has a copy, so it will never send that nonce again however long the
     * coordinator waits. This is how it learns to.
     *
     * The stored bytes, never regenerated. They are byte-identical either way --
     * `SecretNonce.generate` is deterministic in the seed and the message, and
     * an item's message cannot change -- so this cannot produce a second nonce
     * for one message, which is the thing the whole design is arranged to make
     * impossible. Reading the row just avoids k native key generations to arrive
     * at the same answer.
     *
     * **It publishes nothing new.** Only messages already on file go out, so a
     * device whose owner has not decided sends nothing and falls through to
     * [advance], which does what it always does: write the approval request and
     * wait on a person. A message from the coordinator must never be able to
     * talk a device into putting its share behind events its owner has not
     * agreed to -- that is [acceptProposal]'s "publishes nothing" rule, and the
     * gate enforcing it is untouched.
     *
     * Caller checks that the request came from the coordinator. A member who
     * could name another member as silent could make them publish on demand --
     * the same bytes they already sent, so nothing on the wire changes, but it
     * is not a trigger to leave lying around.
     */
    private suspend fun republishOwn(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession
    ) {
        if (session.chatRoomId != localChatRoom.chatRoom.id) {
            logger.w("Signing session ${session.id} belongs to room ${session.chatRoomId}, not ${localChatRoom.chatRoom.id}; not republishing")
            return
        }
        val own = OWN_KINDS.mapNotNull { kind -> ownMessage(database, session, kind) }
        if (own.isEmpty()) return

        logger.i(
            "Session ${session.id}: the coordinator has not heard from this device; " +
                "republishing ${own.size} message(s) it already sent"
        )

        // To the room, not to the coordinator alone. Only the coordinator reads a
        // nonce, so addressing one would be the honest shape -- but on NIP-17 the
        // p-tag set is the room's identity rather than a recipient list, and
        // naming fewer members files the message under a different room. See
        // [recipientTags].
        own.forEach { message ->
            broadcast(
                database = database,
                localChatRoom = localChatRoom,
                session = session,
                kind = message.kind,
                content = message.payload
            )
        }
    }

    /**
     * Whether this device holds a share of the generation [session] signs with.
     * Not holding one is the only refusal that is not a person's: the device
     * cannot sign, so it says so rather than leaving the group to wait.
     */
    private suspend fun holdsShareFor(database: GizaDatabase, session: FrostSigningSession): Boolean {
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return false
        val shares = ShareGenerations.at(database, key, session.generationOrZero()) ?: return false
        return shares.secretShare != null && shares.signerIds[session.userPublicKey] != null
    }

    private suspend fun publishDecline(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession
    ) {
        val items = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)
        val confederationReason = ConfederationRefusal.reasonFor(database, session.id, session.userPublicKey)
        val inboxReason = InboxRefusal.reasonFor(database, session.id)
        val refusedReason = refusedSessionReason(session, items)
        val unshowableReason = unshowableReason(session, items)
        val reason = when {
            confederationReason != null -> confederationReason
            inboxReason != null -> inboxReason
            refusedReason != null -> refusedReason
            unshowableReason != null -> unshowableReason
            session.subject == FrostSigningSubject.EVENTS && GroupDmRefusal.involvesItems(items) ->
                GroupDmRefusal.reasonFor(database, session.chatRoomId, session.userPublicKey)
            !holdsShareFor(database, session) -> GENERATION_REFUSAL
            else -> "Declined to sign"
        }

        broadcast(
            database = database,
            localChatRoom = localChatRoom,
            session = session,
            kind = FrostSigningEvents.DECLINE,
            content = reason
        )

        recordDecline(
            database = database,
            session = session,
            member = session.userPublicKey,
            reason = reason,
            at = Clock.System.now(),
        )
    }

    /**
     * The line saying the coordinator knocked again.
     *
     * Its own type rather than another step: nothing moved, somebody asked. The
     * ladder should show that the knock happened so that a second one reads as a
     * second one -- which `FrostSigningSession.resentAt` makes true, since it is
     * what stops a tap from writing a line without publishing anything.
     *
     * Counted rather than named. Who is quiet is on the screen above this line,
     * member by member, and a transcript line listing four pubkeys is a line
     * nobody reads.
     */
    private suspend fun announceResent(
        database: GizaDatabase,
        session: FrostSigningSession,
        owed: Int
    ) {
        val one = owed == 1
        val who = if (one) "the member" else "the $owed members"

        // What they are short of, not just that they are quiet. Past the nonces
        // the members being asked have answered once already, and a line saying
        // they have not answered would be the screen contradicting itself.
        val what = when (session.stage) {
            FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES ->
                if (one) "who has not signed their part" else "who have not signed their part"

            else -> if (one) "who has not answered" else "who have not answered"
        }

        announce(
            database = database,
            session = session,
            messageType = ChatMessage.TYPE_FROST_RESENT,
            content = "asked $who $what to take another look.",
            actor = session.coordinatorPublicKey,
            at = Clock.System.now(),
        )
    }

    private suspend fun announceStarted(database: GizaDatabase, session: FrostSigningSession) {
        val count = database.frostSigningSessionDao().countItems(session.id, session.userPublicKey)

        announce(
            database = database,
            session = session,
            messageType = ChatMessage.TYPE_FROST_STARTED,
            content = (
                if (session.subject == FrostSigningSubject.TRANSACTION) "asked the group to spend from its wallet"
                else "asked the group to sign " + (if (count > 1) "$count events" else "something") + " with its shared key"
            ) + ". It takes ${session.threshold} of ${session.participantCount} members to do it.",
            actor = session.coordinatorPublicKey,
            // The proposal's time: a received session is created at it, held back from the future.
            at = session.createdAt,
        )
    }

    /**
     * Tells the group's chat that this session is waiting on the reader.
     *
     * Written once, guarded by [FrostSigningSession.approvalRequestedAt], because
     * [advance] runs on every arriving message and would otherwise ask again on
     * each one.
     */
    private suspend fun announceApprovalNeeded(
        database: GizaDatabase,
        session: FrostSigningSession
    ) {
        if (current(database, session).approvalRequestedAt != null) return

        update(database, session) { it.copy(approvalRequestedAt = Clock.System.now()) }

        val count = database.frostSigningSessionDao().countItems(session.id, session.userPublicKey)

        announce(
            database = database,
            session = session,
            messageType = ChatMessage.TYPE_FROST_APPROVAL_NEEDED,
            content = (
                if (session.subject == FrostSigningSubject.TRANSACTION) "Your approval is needed to spend from the group's wallet. "
                else "Your approval is needed to sign " + (if (count > 1) "$count events " else "") + "with the group's shared key. "
            ) + "Nothing has been published from this device yet.",
            actor = session.userPublicKey,
            at = Clock.System.now(),
        )
    }

    /**
     * Puts one protocol message in the group's chat, as a line naming who sent it.
     *
     * Same reasoning as the ceremony's transcript: these are things a particular
     * member's device did, and a signature made with the group's key is worth
     * being able to watch. The wording describes what a step accomplishes rather
     * than what it is called.
     */
    private suspend fun announceStep(
        database: GizaDatabase,
        session: FrostSigningSession,
        kind: Kind,
        actor: HexKey,
        at: Instant,
    ) {
        // A batch is still one line per member per step -- what changes is the
        // number in it. Every one of these lines describes work that covered the
        // whole batch, so saying so is the difference between a member reading
        // "signed their part" and knowing what they signed.
        val count = database.frostSigningSessionDao().countItems(session.id, session.userPublicKey)
        val batch = count > 1

        val (messageType, content) = when (kind) {
            FrostSigningEvents.NONCE -> ChatMessage.TYPE_FROST_NONCE to
                "offered to help sign, sending the one-time " +
                    (if (batch) "values their signatures need." else "value their signature needs.")

            FrostSigningEvents.SIGNER_SET -> ChatMessage.TYPE_FROST_SIGNER_SET to
                "chose who is signing and combined their one-time values."

            FrostSigningEvents.PARTIAL_SIGNATURE -> ChatMessage.TYPE_FROST_PARTIAL_SIGNATURE to
                "signed their part" + (
                    if (session.subject == FrostSigningSubject.TRANSACTION) " of the transaction"
                    else if (batch) " of all $count events" else ""
                ) +
                    ". On its own it proves nothing; combined with the others it is " +
                    "the group's " + (if (batch) "signatures." else "signature.")

            FrostSigningEvents.SIGNATURE -> ChatMessage.TYPE_FROST_SIGNATURE to
                "combined the parts into the group's " +
                    (if (batch) "$count signatures." else "signature.")

            // PROPOSAL, FAILURE and DECLINE are announced by the code that acts on
            // them -- each says more than the message itself carries.
            else -> return
        }

        announce(
            database = database,
            session = session,
            messageType = messageType,
            content = content,
            actor = actor,
            at = at,
        )
    }

    /**
     * Puts a signing milestone in the group's chat.
     *
     * Each device writes its own row from the messages it has already received, so
     * this costs no traffic and cannot disagree with the session it describes.
     * Written once by construction rather than de-duplication: every caller checks
     * before it writes, because [ChatMessage] has no key to make a second insert a
     * no-op.
     *
     * Every line names its session. A room signs repeatedly and can have two
     * sessions open at once, so which one a line is about is the difference
     * between a request that is still asking and one that has been answered --
     * see [ChatMessage.frostSigningSessionId].
     */
    private suspend fun announce(
        database: GizaDatabase,
        session: FrostSigningSession,
        messageType: String,
        content: String,
        actor: HexKey,
        // When it happened: the member's message for a step they took, this device's clock
        // for what this device did or concluded (docs/message-timestamps.md, Phase 2).
        at: Instant,
    ) {
        database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = actor,
                isUserMessage = actor == session.userPublicKey,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = session.chatRoomId,
                content = content,
                messageType = messageType,
                frostSigningSessionId = session.id,
                createdAt = at,
            )
        )
    }

    /**
     * Broadcasts one of this device's own protocol messages AND records it
     * locally. The local copy matters: the coordinator signs too, and its own
     * message has to be in the aggregation alongside everyone else's.
     *
     * Queued before it is recorded, because [advance] republishes any message it
     * has no local copy of. A crash between the two therefore costs a duplicate
     * broadcast — which every receiver folds away — rather than a message the
     * group waits on forever.
     *
     * Which cuts both ways, so a [broadcast] that queued nothing records
     * nothing: the local copy is the thing that stops the next pass from trying
     * again.
     */
    private suspend fun publishOwn(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        kind: Kind,
        content: String
    ) {
        // Nothing is recorded if nothing was queued. The local copy is what stops
        // [advance] from publishing this again, so writing one for a message that
        // did not go out would be a message the group waits on forever -- the
        // opposite of the trade this order is for.
        if (!broadcast(database, localChatRoom, session, kind, content)) return

        val known = ownMessage(database, session, kind) != null

        database.frostSigningSessionDao().upsert(
            FrostSignerMessage(
                sessionId = session.id,
                userPublicKey = session.userPublicKey,
                signerPublicKey = session.userPublicKey,
                kind = kind,
                payload = content
            )
        )

        if (!known) announceStep(database, session, kind, session.userPublicKey, Clock.System.now())
    }

    /**
     * Queues one of this device's signing messages for the outbound pipeline,
     * on whichever transport the room it is in has.
     *
     * In a Marmot room it is an unprocessed inner event: `NotaryEngine` picks
     * it up, MLS-encrypts it and broadcasts it as a kind:445 for the room -- the
     * same path every other event in a Marmot group takes.
     *
     * In a NIP-17 room it is a gift-wrap payload, sealed once per recipient and
     * broadcast the way a ritual message is. That is not a second-class path; it
     * is the only one a group has before it owns a Marmot room, which is exactly
     * where the group's first signature is made -- see
     * `GroupKeyStateManager.propose`.
     *
     * The p-tags are the difference between the two, and they are not
     * cosmetic. A group event is encrypted to the group and who is in it is the
     * MLS tree's business, so a Marmot message names nobody; a gift wrap is
     * addressed and sealed per recipient, so a NIP-17 message has to name
     * everybody or the members it left out never see it. Neither shape lets a
     * recipient list decide anything: the signer set comes from the ceremony's
     * host keys either way, so tagging somebody does not put them in it, and
     * failing to tag somebody only stops them hearing.
     */
    private suspend fun broadcast(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: FrostSigningSession,
        kind: Kind,
        content: String,
        includeKey: Boolean = false,
        signerIds: List<Int>? = null,
        silentMembers: List<HexKey>? = null,
        extraTags: Array<Array<String>> = emptyArray(),
        /** The first `created_at` the id search tries; a proposal passes its row's (Curare's F2). */
        at: Instant = Clock.System.now(),
    ): Boolean {
        val sessionTags = FrostSigningEvents.assembleTags(
            sessionId = session.id,
            dkgSessionId = if (includeKey) session.dkgSessionId else null,
            signerIds = signerIds,
            silentMembers = silentMembers,
            generation = session.generation
        ) + extraTags

        // No MLS state is what marks a room NIP-17 -- the same reading
        // `NostrNip17Dao.getOrCreateChatRoom` writes and `sendChatMessage` makes
        // when it chooses between a group event and gift wraps.
        val isMarmotRoom = localChatRoom.chatRoom.mlsGroupState != null

        val tags = if (isMarmotRoom) {
            sessionTags
        } else {
            recipientTags(localChatRoom, session.userPublicKey) + sessionTags
        }

        // The rumor id the outbound pipeline will recompute from these same
        // fields when it assembles the event to encrypt, on either transport --
        // and with it the second this message claims to have been written in,
        // because that second is one of the fields.
        //
        // Which is why this is a search and not an assignment. `created_at` is
        // stored to the second, so a message re-published inside the same second
        // as the copy it repeats hashes to the same id; upserting that would put
        // an already-sent row back on the outbound queue with its
        // `marmotGroupEventId` cleared -- sending the message twice and losing
        // the row's mapping to the group event it became. So an id already in
        // the store is stepped past rather than written over. One second of drift
        // per collision is nothing a protocol message reads, and no caller
        // publishes faster than [MAX_ID_SEARCH] identical messages a second.
        //
        // On the NIP-17 transport the rumor also carries its expiry, after at least the signing
        // floor (docs/disappearing-messages.md, D2). It is worked out from `created_at`, so it is
        // stamped again each time the search steps the second on. A Marmot room's messages
        // follow the group's own retention instead.
        val store = DisappearingSettingsStore(database)
        suspend fun stamped(at: Long): Array<Array<String>> =
            if (isMarmotRoom) tags else store.stamp(localChatRoom.chatRoom.id, session.userPublicKey, kind, at, tags)

        var createdAt = at.epochSeconds
        var rumorTags = stamped(createdAt)
        var id = EventHasher.hashId(
            pubKey = session.userPublicKey,
            createdAt = createdAt,
            tags = rumorTags,
            content = content,
            kind = kind
        )
        var attempts = 0

        while (attempts < MAX_ID_SEARCH && isQueued(database, isMarmotRoom, id)) {
            createdAt += 1
            rumorTags = stamped(createdAt)
            id = EventHasher.hashId(
                pubKey = session.userPublicKey,
                createdAt = createdAt,
                tags = rumorTags,
                content = content,
                kind = kind
            )
            attempts += 1
        }

        // Refused rather than written over. The row this would replace is a
        // message this device has already queued or sent, and clearing its
        // mapping is strictly worse than not repeating it.
        if (attempts >= MAX_ID_SEARCH) {
            logger.w(
                "Session ${session.id}: kind $kind already queued at every second tried; " +
                    "not publishing it again"
            )
            return false
        }

        if (isMarmotRoom) {
            database.marmotInnerEventDao().upsert(
                MarmotInnerEvent(
                    id = id,
                    publicKey = session.userPublicKey,
                    kind = kind,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                    tags = tags,
                    content = content,
                    chatRoomId = localChatRoom.chatRoom.id
                )
            )
        } else {
            database.giftWrapPayloadDao().upsert(
                GiftWrapPayload(
                    id = id,
                    publicKey = session.userPublicKey,
                    kind = kind,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                    tags = rumorTags,
                    content = content,
                    chatRoomId = localChatRoom.chatRoom.id
                )
            )
        }

        return true
    }

    /** Whether this id is already an outbound row on the room's transport. */
    private suspend fun isQueued(
        database: GizaDatabase,
        isMarmotRoom: Boolean,
        id: HexKey
    ): Boolean = if (isMarmotRoom) {
        database.marmotInnerEventDao().getById(id) != null
    } else {
        database.giftWrapPayloadDao().getById(id) != null
    }

    /**
     * One p-tag per member of a NIP-17 room, the sender excepted.
     *
     * The sender is left out rather than tagged because a gift wrap is sealed
     * per recipient and this device already has its own copy -- `publishOwn`
     * records it locally. Deduplicated by member, since `localParticipants` is a
     * row list and a room can carry the same person twice.
     *
     * **Every member, always.** This list is not a recipient list that a caller
     * may narrow -- on this transport it is the room's *identity*. A receiver
     * computes the room a payload belongs to as
     * `ChatRoom.deriveChatRoomId({sender} + p-tags)`; see
     * `GiftWrapPayload.aggregatedParticipantsPublicKey`, which is what
     * `GiftWrapSeal.decryptGiftWrapPayload` files an inbound payload under. Leave
     * a member out and the id changes, so the message is filed under a room that
     * is not the one it was sent in -- and `getOrCreateChatRoom` will mint that
     * room rather than reject it, which turns a lost message into a phantom
     * conversation in the reader's list.
     *
     * A resend was briefly narrowed to the members it was for, on the reasoning
     * that a wrap is sealed per recipient and repeating one for the whole room
     * wastes wraps. Both halves of that were wrong: the saving does not exist
     * either, because `sealGiftWrapPayload` seals for every participant of the
     * room it looks up rather than for the p-tags it was handed.
     */
    private fun recipientTags(
        localChatRoom: LocalChatRoom,
        senderPublicKey: HexKey
    ): Array<Array<String>> = localChatRoom.localParticipants
        .distinctBy { it.participant.participantPublicKey }
        .filter { it.participant.participantPublicKey != senderPublicKey }
        .map { localParticipant ->
            PTag.assemble(
                localParticipant.participant.participantPublicKey,
                localParticipant.participant.relayHint?.let { NormalizedRelayUrl(it) }
            )
        }
        .toTypedArray()
}
