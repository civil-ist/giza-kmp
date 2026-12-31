package mobi.giza.compose.database.model

import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupKinds
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.GroupRelaySet
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.quartz.experimental.nip82SoftwareApps.application.name
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.firstTagValue
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip50Search.SearchRelayListEvent
import com.vitorpamplona.quartz.nip51Lists.relayLists.BlockedRelayListEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.extension.GizaExtensions
import mobi.giza.compose.extension.HostChatRoom
import mobi.giza.compose.extension.HostExtensions
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.database.model.traits.LocalStoreEntity
import mobi.giza.compose.database.model.traits.SoftDeletableEntity
import mobi.giza.compose.database.model.traits.TimestampedEntity
import mobi.giza.compose.database.model.traits.UserViewableEntity
import mobi.giza.compose.exceptions.MarmotUnprocessableInnerEventException
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.ChronicleManager
import mobi.giza.compose.managers.GroupKeyStateManager
import mobi.giza.compose.managers.SubgroupManager
import mobi.giza.compose.managers.MarmotGroupName
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.nostr.chronicle.ChronicleEvent
import mobi.giza.compose.nostr.chronicle.ChronicleRequestEvent
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.GovernanceEvents
import mobi.giza.compose.nostr.frost.ShareRefreshEvents
import mobi.giza.compose.nostr.frost.ShareRepairEvents
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent

/** An addressed MLS direct message whose NIP-46 opening must happen after Room commits. */
data class PendingMarmotDirectMessage(
    val groupEventId: HexKey,
    val wrap: Event,
    val filedAs: HexKey,
    val chatRoomId: String,
    val senderIdentity: HexKey?,
)

/** One completion at a time across live ingestion, inbox reopen, and reindex. */
internal val deferredRemoteDirectMessageMutex = Mutex()

@Entity(
    foreignKeys = [
        ForeignKey(
            entity = ChatRoom::class,
            parentColumns = ["id"],
            childColumns = ["chatRoomId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = GiftWrapPayload::class,
            parentColumns = ["id"],
            childColumns = ["giftWrapPayloadId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = MarmotGroupEvent::class,
            parentColumns = ["id"],
            childColumns = ["marmotGroupEventId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = MarmotInnerEvent::class,
            parentColumns = ["id"],
            childColumns = ["marmotInnerEventId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    // The chat list reads the newest line of every room the user is in, once per
    // room, and re-reads all of them each time a message lands anywhere; a transcript
    // reads a room in the same order. `(chatRoomId, createdAt, id)` answers both from
    // the index, without sorting the room's history each time, and serves a lookup
    // by room alone as well (docs/android-performance.md, Phase 1.2). The three event
    // columns are how ingestion finds a message, and how a cascading delete does.
    indices = [
        Index("chatRoomId", "createdAt", "id"),
        Index("expiresAt"),
        Index("threadRootEventId"),
        Index("giftWrapPayloadId"),
        Index("marmotGroupEventId"),
        Index("marmotInnerEventId"),
    ],
)
data class ChatMessage(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    val senderPublicKey: String,
    val isUserMessage: Boolean,

    val giftWrapPayloadId: HexKey?,
    val marmotGroupEventId: HexKey?,
    val marmotInnerEventId: HexKey?,
    val chatRoomId: String,

    val replyToMessageId: Long? = null,
    /** Canonical 64-hex event ID of the message this line quotes/replies to inline (NIP-10 `reply`), or null. */
    val replyToEventId: HexKey? = null,
    val quotedMessageId: Long? = null,

    /**
     * The `marmotInnerEventId` of the root group message this reply belongs to,
     * parsed from a NIP-10 `["e", <root>, "", "root"]` tag on `kind:9` rumors,
     * or null for top-level channel messages.
     */
    val threadRootEventId: HexKey? = null,

    val content: String,
    val messageType: String = "message",

    /**
     * Who a direct message was for, or null for anything else.
     *
     * Carried on the row rather than read back off the wrap so the transcript can name
     * the recipient without a join, on both the line the two of them can read and the
     * line everybody else gets. See docs/marmot-direct-messages.md.
     */
    val directMessageRecipientPublicKey: HexKey? = null,

    /**
     * When this line disappears, from its rumor's NIP-40 `expiration`, or null for never. The
     * sweeper deletes it, and everything holding its words, from then on; a line that arrives
     * already past it is never filed. docs/disappearing-messages.md, D6.
     */
    val expiresAt: Instant? = null,

    /**
     * The signing session a [FROST_TYPES] line belongs to, or null for anything else.
     *
     * The transcript used to work this out from the type and the clock: a request
     * was over once a line of the right type appeared after it. That reads a room
     * signing one thing at a time correctly and a room signing two things at once
     * wrongly -- a chapter and the translation that depends on it are proposed as
     * two sessions, and either one finishing dropped the summons on both. There is
     * nothing in a row's type or time that can tell them apart, so the session has
     * to be on the row.
     *
     * Null on every line written before this column existed, which the rules below
     * fall back to their old behaviour for. Correct for those rooms too: nothing
     * that predates the batch proposals ran two sessions at once.
     */
    val frostSigningSessionId: String? = null,

    /**
     * The ceremony a [DKG_TYPES] line belongs to, or null for anything else.
     *
     * The pair to [frostSigningSessionId], and added for the same reason one
     * ceremony at a time stopped being true. A room's ceremony room is derived
     * from its members, so a subgroup whose admins are the whole group runs in
     * the room the group's own ceremony ran in -- and then "the room's ceremony"
     * names two things. A screen opened from one of these lines has to reach the
     * ceremony the line is *about*, not the newest one in the room, or a member
     * asked to join a subgroup is shown a ceremony that finished last week and
     * told there is nothing to do.
     *
     * Null on every line written before this column existed, which the readers
     * below fall back to the clock for. Correct for those rooms too: nothing that
     * predates subgroups ran two ceremonies at once.
     */
    val dkgSessionId: String? = null,

    /**
     * When this line happened, and no default: its author's claim for somebody's message or a
     * caption about their event, this device's clock for what it did or concluded. A default of
     * now is how captions came to be dated when they were received (docs/message-timestamps.md).
     */
    override val createdAt: Instant,
    override val updatedAt: Instant = createdAt,
    override val savedAt: Instant = Clock.System.now(),
    override val viewedAt: Instant? = null,
    override val deletedAt: Instant? = null, // Who this message should be seen by (used to derive conversationId)
): TimestampedEntity, LocalStoreEntity, UserViewableEntity, SoftDeletableEntity {

    override fun toString(): String =
        "ChatMessage(id=$id, room=${chatRoomId.take(8)}…, sender=${senderPublicKey.take(8)}…, type=$messageType, content=<redacted len=${content.length}>)"

    companion object {
        private val logger = Logger.withTag("ChatMessage")

        /**
         * A one-to-one message inside a group, as a line in the group's chat.
         *
         * Written by both sides of the room. For its two parties [content] is the words;
         * for everybody else it is empty, and the line says only that a private message
         * was sent and to whom -- which is all the group can learn, and all it should.
         *
         * [directMessageRecipientPublicKey] is set on every one of these regardless of
         * who can read it, because naming the recipient is the point of the line the
         * bystanders get. See docs/marmot-direct-messages.md.
         */
        /** An ordinary line of conversation: the default [messageType]. */
        const val TYPE_MESSAGE = "message"

        const val TYPE_DIRECT_MESSAGE = "directMessage"

        /**
         * Select Hermes / agent system notices tagged with `["giza-notice", "<category>"]` on
         * `kind:9` chat rumors. Rendered as compact borderless system rows (reusing `RitualNotice`)
         * rather than full message bubbles, and kept silent for notifications and unread badges.
         */
        const val TYPE_AGENT_LIFECYCLE = "agentLifecycle"
        const val TYPE_AGENT_PROGRESS = "agentProgress"
        const val TYPE_AGENT_WARNING = "agentWarning"

        val AGENT_NOTICE_TYPES = setOf(
            TYPE_AGENT_LIFECYCLE,
            TYPE_AGENT_PROGRESS,
            TYPE_AGENT_WARNING,
        )

        /**
         * Structured Hermes / agent command approval requests (`["giza-approval", "<request_id>"]`)
         * and directed human decisions (`["giza-approval-reply", "<request_id>", "<choice>"]`)
         * carried on standard `kind:9` Marmot rumors.
         */
        const val TYPE_AGENT_APPROVAL = "agentApproval"
        const val TYPE_AGENT_APPROVAL_REPLY = "agentApprovalReply"

        val AGENT_APPROVAL_TYPES = setOf(
            TYPE_AGENT_APPROVAL,
            TYPE_AGENT_APPROVAL_REPLY,
        )

        /**
         * A ChillDKG ritual message, as a line in the group's chat.
         *
         * There is one per protocol message the ritual sends -- every member's host
         * key, both of their rounds, and both of the coordinator's aggregates --
         * plus the three that bracket them: started, complete, abandoned.
         *
         * These rows are not anybody's words: no [ChatMessage.giftWrapPayloadId], no
         * event behind them, and nothing sent to say them. Each device writes its own
         * from the ritual messages it already received, which is why they cost no
         * traffic and cannot disagree with the ritual they describe.
         *
         * [ChatMessageListViewModel] renders these as a system line rather than a
         * bubble, since attributing "a shared key ceremony started" to the
         * coordinator would read as something they said.
         */
        const val TYPE_DKG_STARTED = "dkgStarted"
        const val TYPE_DKG_HOST_KEY = "dkgHostKey"
        const val TYPE_DKG_ROUND_1 = "dkgRound1"
        const val TYPE_DKG_COORDINATOR_ROUND_1 = "dkgCoordinatorRound1"
        const val TYPE_DKG_ROUND_2 = "dkgRound2"
        const val TYPE_DKG_CERTIFICATE = "dkgCertificate"
        const val TYPE_DKG_COMPLETE = "dkgComplete"
        const val TYPE_DKG_FAILED = "dkgFailed"

        /**
         * The ritual is waiting on this device's owner and will publish nothing
         * until they act. Unauthored on purpose: these are addressed to the reader
         * rather than said by anyone, so they read "Your approval is needed", not
         * "You your approval is needed".
         *
         * One type per step rather than one for all three, because the row is the
         * only thing the transcript keeps: a line rendered days later has no session
         * to ask what was being requested, so which step it was has to be in the
         * type. Sharing one type left every request wearing the same icon.
         */
        const val TYPE_DKG_APPROVAL_NEEDED_HOST_KEY = "dkgApprovalNeededHostKey"
        const val TYPE_DKG_APPROVAL_NEEDED_ROUND_1 = "dkgApprovalNeededRound1"
        const val TYPE_DKG_APPROVAL_NEEDED_ROUND_2 = "dkgApprovalNeededRound2"

        /**
         * The single type the three above replaced. Still recognised so rows already
         * written keep rendering as system lines instead of turning into chat
         * bubbles attributed to the reader. Nothing writes it any more.
         */
        const val TYPE_DKG_APPROVAL_NEEDED_LEGACY = "dkgApprovalNeeded"

        /**
         * The line each request is answered by: the step it asked for, published by
         * this device. Approving is the only thing that causes that to be written,
         * so its presence is what marks a request done.
         *
         * The legacy type is absent on purpose -- it does not say which step it was
         * asking for, so nothing can be said about whether it was answered.
         */
        val DKG_REQUEST_FULFILMENTS = mapOf(
            TYPE_DKG_APPROVAL_NEEDED_HOST_KEY to TYPE_DKG_HOST_KEY,
            TYPE_DKG_APPROVAL_NEEDED_ROUND_1 to TYPE_DKG_ROUND_1,
            TYPE_DKG_APPROVAL_NEEDED_ROUND_2 to TYPE_DKG_ROUND_2,
        )

        /** The lines that are asking rather than reporting. */
        val DKG_REQUEST_TYPES = setOf(
            TYPE_DKG_APPROVAL_NEEDED_HOST_KEY,
            TYPE_DKG_APPROVAL_NEEDED_ROUND_1,
            TYPE_DKG_APPROVAL_NEEDED_ROUND_2,
            TYPE_DKG_APPROVAL_NEEDED_LEGACY,
        )

        /**
         * A share refresh, as lines in the group's chat (docs/frost-share-refresh.md,
         * Phase 7). Not anybody's words, so drawn as system lines; the step lines name
         * the member whose device took the step, the request line is addressed to the
         * reader, and the last two report.
         */
        const val TYPE_SHARE_REFRESH_STARTED = "shareRefreshStarted"
        const val TYPE_SHARE_REFRESH_DEALT = "shareRefreshDealt"
        const val TYPE_SHARE_REFRESH_CONFIRMED = "shareRefreshConfirmed"
        const val TYPE_SHARE_REFRESH_APPROVAL_NEEDED = "shareRefreshApprovalNeeded"

        /** Took part in a rotation with nothing to decide (docs/admin-change-rotation.md, Phase 5). */
        const val TYPE_SHARE_REFRESH_TOOK_PART = "shareRefreshTookPart"
        const val TYPE_SHARE_REFRESH_COMPLETE = "shareRefreshComplete"
        const val TYPE_SHARE_REFRESH_FAILED = "shareRefreshFailed"

        /** A share repair -- re-enrollment -- as lines in the chat (docs/frost-share-refresh.md, Phase 10). */
        const val TYPE_SHARE_REPAIR_REQUESTED = "shareRepairRequested"
        const val TYPE_SHARE_REPAIR_APPROVAL_NEEDED = "shareRepairApprovalNeeded"
        const val TYPE_SHARE_REPAIRED = "shareRepaired"
        const val TYPE_SHARE_REPAIR_FAILED = "shareRepairFailed"

        /** A secret stored with the group, as lines in the chat (docs/group-stored-secrets.md). */
        const val TYPE_STORED_SECRET_DEALT = "storedSecretDealt"
        const val TYPE_STORED_SECRET_HELD = "storedSecretHeld"
        const val TYPE_STORED_SECRET_FAILED = "storedSecretFailed"
        const val TYPE_STORED_SECRET_RETIRED = "storedSecretRetired"
        const val TYPE_STORED_SECRET_RECOVERY_REQUESTED = "storedSecretRecoveryRequested"
        const val TYPE_STORED_SECRET_RECOVERY_APPROVAL_NEEDED = "storedSecretRecoveryApprovalNeeded"
        const val TYPE_STORED_SECRET_RECOVERED = "storedSecretRecovered"

        val STORED_SECRET_TYPES = setOf(
            TYPE_STORED_SECRET_DEALT,
            TYPE_STORED_SECRET_HELD,
            TYPE_STORED_SECRET_FAILED,
            TYPE_STORED_SECRET_RETIRED,
            TYPE_STORED_SECRET_RECOVERY_REQUESTED,
            TYPE_STORED_SECRET_RECOVERY_APPROVAL_NEEDED,
            TYPE_STORED_SECRET_RECOVERED,
        )

        /** The stored-secret lines a named member's device did, which read after their name. */
        val STORED_SECRET_AUTHORED_TYPES = setOf(
            TYPE_STORED_SECRET_DEALT,
            TYPE_STORED_SECRET_RECOVERY_REQUESTED,
            TYPE_STORED_SECRET_RECOVERED,
        )

        val SHARE_REFRESH_TYPES = setOf(
            TYPE_SHARE_REFRESH_STARTED,
            TYPE_SHARE_REFRESH_DEALT,
            TYPE_SHARE_REFRESH_CONFIRMED,
            TYPE_SHARE_REFRESH_APPROVAL_NEEDED,
            TYPE_SHARE_REFRESH_TOOK_PART,
            TYPE_SHARE_REFRESH_COMPLETE,
            TYPE_SHARE_REFRESH_FAILED,
            TYPE_SHARE_REPAIR_REQUESTED,
            TYPE_SHARE_REPAIR_APPROVAL_NEEDED,
            TYPE_SHARE_REPAIRED,
            TYPE_SHARE_REPAIR_FAILED,
        )

        /** The share refresh lines a named member's device did. */
        val SHARE_REFRESH_AUTHORED_TYPES = setOf(
            TYPE_SHARE_REFRESH_STARTED,
            TYPE_SHARE_REFRESH_DEALT,
            TYPE_SHARE_REFRESH_CONFIRMED,
            TYPE_SHARE_REFRESH_TOOK_PART,
            TYPE_SHARE_REPAIR_REQUESTED,
            TYPE_SHARE_REPAIRED,
        )

        val DKG_TYPES = setOf(
            TYPE_DKG_STARTED,
            TYPE_DKG_HOST_KEY,
            TYPE_DKG_ROUND_1,
            TYPE_DKG_COORDINATOR_ROUND_1,
            TYPE_DKG_ROUND_2,
            TYPE_DKG_CERTIFICATE,
            TYPE_DKG_COMPLETE,
            TYPE_DKG_FAILED,
        ) + DKG_REQUEST_TYPES

        /**
         * The ritual lines somebody did, as opposed to ones that simply happened.
         * For these [senderPublicKey] is the member who acted, and their content is
         * written as a predicate for their name to be read in front of.
         *
         * Every protocol message is one of these: each is a thing a named member's
         * device sent, and which member it was is the whole point of showing it --
         * a ritual finishes only once every member has taken part, so a stalled one
         * is a question about who has not.
         *
         * A finished ceremony is the exception, and has no actor: the group ends up
         * with a key, nobody hands it to them.
         */
        /**
         * A FROST signing session, as lines in the group's chat.
         *
         * The same shape as the ceremony's, and for the same reason: signing with
         * the group's key is otherwise a black box, and a session stalled on one
         * member gives no way to see whose door to knock on.
         */
        const val TYPE_FROST_STARTED = "frostStarted"
        const val TYPE_FROST_NONCE = "frostNonce"
        const val TYPE_FROST_SIGNER_SET = "frostSignerSet"
        const val TYPE_FROST_PARTIAL_SIGNATURE = "frostPartialSignature"
        const val TYPE_FROST_SIGNATURE = "frostSignature"
        const val TYPE_FROST_COMPLETE = "frostComplete"
        const val TYPE_FROST_FAILED = "frostFailed"

        /**
         * A member refused to sign, and the session went on without them.
         *
         * Its own type rather than a failure, because it is not one: a t-of-n key
         * can do without `n - t` members, and this line is one of the refusals
         * the key can absorb. The refusal that leaves too few to sign is written
         * as [TYPE_FROST_FAILED] instead, saying both that the member declined
         * and that it was the one that ended the session.
         */
        const val TYPE_FROST_DECLINED = "frostDeclined"

        /**
         * The coordinator re-published a session for the members it had heard
         * nothing from.
         *
         * Its own type rather than a step, because nothing moved: somebody
         * knocked. A session can be left waiting on a member whose copy of the
         * proposal never arrived -- MLS dropped the generation, or a
         * disappearing-message group expired it off the relay -- and a resend is
         * the only thing that reaches them. The line exists so a second knock
         * reads as a second knock. See docs/frost-session-resend.md.
         */
        const val TYPE_FROST_RESENT = "frostResent"

        /** Addressed to the reader rather than said by anyone -- see [DKG_REQUEST_TYPES]. */
        const val TYPE_FROST_APPROVAL_NEEDED = "frostApprovalNeeded"

        /**
         * Answering the request publishes this device's nonce, not its signature:
         * approving is agreeing to take part, and the coordinator may then pick a
         * quorum that does not include this member. Keying the answer on the
         * partial signature would leave a member who agreed, and was not needed,
         * looking like they never replied.
         */
        val FROST_REQUEST_FULFILMENTS = mapOf(
            TYPE_FROST_APPROVAL_NEEDED to TYPE_FROST_NONCE,
        )

        /** The signing lines that ask rather than report. */
        val FROST_REQUEST_TYPES = setOf(TYPE_FROST_APPROVAL_NEEDED)

        /**
         * The signing lines that end a session, whichever way it went.
         *
         * A request usually stops being one by being answered, but that is not
         * the only way. A quorum that signs without the reader asks them for
         * nothing further, and a session that is abandoned asks nobody for
         * anything -- in both there is nothing of the reader's own either side
         * of the request, so the session's own ending is the only thing left to
         * read it from.
         *
         * A ceremony has no equivalent because a ceremony step can only be
         * taken or waited for. Signing is the one thing a member can refuse --
         * and a refusal the session survives is the third way a request can be
         * over, read by [settledRequests] from the reader's own
         * [TYPE_FROST_DECLINED] line rather than from here: it settles only
         * the refuser's request, where these settle everybody's.
         */
        // The signer set settles a request as the signature does (Curare's F1): it is the quorum's
        // choice made, names only members who offered a nonce, and is never revised.
        val FROST_SETTLEMENTS = setOf(TYPE_FROST_SIGNER_SET, TYPE_FROST_COMPLETE, TYPE_FROST_FAILED)

        /** Every signing line, for rendering them as system lines rather than bubbles. */
        val FROST_TYPES = setOf(
            TYPE_FROST_STARTED,
            TYPE_FROST_NONCE,
            TYPE_FROST_SIGNER_SET,
            TYPE_FROST_PARTIAL_SIGNATURE,
            TYPE_FROST_SIGNATURE,
            TYPE_FROST_COMPLETE,
            TYPE_FROST_FAILED,
            TYPE_FROST_DECLINED,
            TYPE_FROST_RESENT,
            TYPE_FROST_APPROVAL_NEEDED,
        )

        /**
         * The signing lines somebody did, as opposed to ones that simply happened.
         * Their content is written as a predicate for the actor's name to be read
         * in front of. A finished signature has no actor: the group ends up with
         * one, nobody hands it to them.
         */
        val FROST_AUTHORED_TYPES = setOf(
            TYPE_FROST_STARTED,
            TYPE_FROST_NONCE,
            TYPE_FROST_SIGNER_SET,
            TYPE_FROST_PARTIAL_SIGNATURE,
            TYPE_FROST_SIGNATURE,
            TYPE_FROST_FAILED,
            TYPE_FROST_DECLINED,
            TYPE_FROST_RESENT,
        )

        val DKG_AUTHORED_TYPES = setOf(
            TYPE_DKG_STARTED,
            TYPE_DKG_HOST_KEY,
            TYPE_DKG_ROUND_1,
            TYPE_DKG_COORDINATOR_ROUND_1,
            TYPE_DKG_ROUND_2,
            TYPE_DKG_CERTIFICATE,
            TYPE_DKG_FAILED,
        )

        /**
         * A kind:445 arrived that the group could not read at the time.
         *
         * Both are placeholders for a message still to come: the outer layer was
         * encrypted under an epoch whose exporter secret we did not hold yet, or
         * the commit is one of several competing for an epoch and none has been
         * applied. Neither says anything a member wrote.
         */
        /**
         * Handing a member the group's signed record, as lines in the chat.
         *
         * One line per chronicle rather than per page. A member who joins a working
         * group has a room that fills itself in without explanation, and the
         * alternative to saying so once is either silence -- which looks like a
         * group that has done nothing -- or a line per applied payload, which is
         * the transcript the chronicle deliberately does not write.
         *
         * Content is self-contained: these are not predicates for a name to be
         * read in front of, so they stay out of the AUTHORED sets. A recipient's
         * name is written into the sent line the way the invite line writes one,
         * which does not follow a rename and is the accepted cost for a line
         * about a thing that happened once.
         *
         * The received line names no sender on purpose. A chronicle can be
         * assembled out of pages from more than one member, so attributing the
         * catch-up to one of them would be a guess dressed as a fact.
         */
        const val TYPE_CHRONICLE_REQUESTED = "chronicleRequested"
        const val TYPE_CHRONICLE_SENT = "chronicleSent"
        const val TYPE_CHRONICLE_RECEIVED = "chronicleReceived"

        /**
         * The group certified another group as its child.
         *
         * A system line rather than a bubble: nobody said it, the group signed
         * it. It is written in the *parent's* room, which is the only place the
         * certificate is ever made, and it is there for the members of that room
         * who are not in the child -- for whom this is the only notice a subgroup
         * exists at all.
         */
        const val TYPE_SUBGROUP_CERTIFIED = "subgroupCertified"

        /**
         * A Bennu member's group having signed something that announces a wallet -- a
         * group wallet, a member's guarded wallet, a Lightning wallet -- in a room this
         * device is in. Giza has no wallet and signs for none (docs/giza-wallet-removal.md),
         * so this is the one line it writes about one, and it says that. The rest of a
         * wallet's traffic is no line at all.
         */
        const val TYPE_WALLET_NOT_TAKEN_PART_IN = "walletNotTakenPartIn"

        /**
         * Lines the curated-lists feature wrote: the group signing a list's schema,
         * and an entry into one. The feature is gone and nothing writes either any
         * more, but rows already in a transcript still carry them, and a type
         * missing from [GROUP_IDENTITY_TYPES] renders as a chat bubble -- so they
         * stay, as names only, to keep those rows system lines.
         */
        private const val TYPE_LEGACY_GROUP_SCHEMA_SIGNED = "groupSchemaSigned"
        private const val TYPE_LEGACY_GROUP_ENTRY_CURATED = "groupEntryCurated"

        /**
         * The group signed a new nostr profile for itself.
         *
         * A system line rather than a bubble: nobody said it, the group signed it.
         * Whoever filled the form in proposed it and a quorum agreed, and the
         * transcript of that happening is the signing session's own -- this is the
         * line saying what the group now is, which is worth having in the room
         * because a rename is the kind of thing members should not have to go
         * looking for.
         *
         * Written only for a profile the *room* signed. A kind:0 authored by
         * anybody else that reaches this room is a member's own profile travelling
         * as a rumor, which is not the group saying anything.
         *
         * The stored string is the one Bennu wrote before it removed the feature,
         * so a row an older build left in a transcript reads as this type.
         * docs/group-nostr-profile-and-posts.md, D3.
         */
        const val TYPE_GROUP_PROFILE_SIGNED = "groupProfileSigned"

        /**
         * The group signed something to say publicly, in its own name.
         *
         * A system line like the profile's, and the line names the post rather
         * than repeating it, because the post itself is on the group's screen
         * where it can be read whole.
         */
        const val TYPE_GROUP_POST_SIGNED = "groupPostSigned"

        /**
         * The group signed an event of a kind a host claims, and the host said what it was
         * (`HostKind.line`, docs/giza-library.md, Phase 8): a system line in the host's words, like
         * the post's in the library's.
         */
        const val TYPE_GROUP_HOST_SIGNED = "groupHostSigned"

        /**
         * A member's own event of a kind a host claims (`HostKind.received`), in the host's words:
         * Mantra's submissions. A notice from the member, not a bubble, since the words are the host's.
         */
        const val TYPE_HOST_RECEIVED = "hostReceived"

        /**
         * The group signed one of its relay lists (`GroupRelaySet`): a system line
         * naming which, since the list itself is on the group's relays screen.
         *
         * The stored string is the one Bennu and Curare wrote, so a row an older build
         * filed renders as this one (docs/group-nostr-profile-and-posts.md, D1 and D3).
         */
        const val TYPE_GROUP_RELAYS_SIGNED = "groupRelaysSigned"

        /**
         * This device forgot the group's direct messages on seeing its member removed as an
         * admin. docs/group-threshold-ecdh.md, D14.
         */
        const val TYPE_GROUP_DM_FORGOTTEN = "groupDmForgotten"

        /**
         * A voice call between this device and the other person in a one-to-one room: placed,
         * answered, missed or declined, and how long it lasted (docs/p2p-voice-calls.md, D7).
         * Written by this device alone when the call ends, never sent, and expiring under the
         * room's disappearing policy as a message would. The content is the call's JSON
         * (`CallLines`), which the transcript draws in the reader's language.
         */
        const val TYPE_VOICE_CALL = "voiceCall"

        /**
         * Every line the group signed, for the one check the transcript
         * dispatches on. A type missing from here renders as a chat bubble,
         * silently, looking exactly like somebody having said it.
         */
        /**
         * What a group said about a confederation, or had said to it (docs/confederation.md,
         * Phase 6): a proposal, an acceptance, a rejection, a withdrawal. System lines,
         * written by each device from the confederation's own table the first time it files
         * the event -- whether a session here signed it or a relay brought it -- so the line
         * is written once without a key to dedupe on.
         */
        const val TYPE_CONFEDERATION_PROPOSED = "confederationProposed"
        const val TYPE_CONFEDERATION_ACCEPTED = "confederationAccepted"
        const val TYPE_CONFEDERATION_REJECTED = "confederationRejected"
        const val TYPE_CONFEDERATION_WITHDRAWN = "confederationWithdrawn"

        /** The confederation's key ceremony, in its NIP-17 room (docs/confederation.md, Phase 11). */
        const val TYPE_CONFEDERATION_CEREMONY_STARTED = "confederationCeremonyStarted"
        const val TYPE_CONFEDERATION_CEREMONY_COMPLETE = "confederationCeremonyComplete"
        const val TYPE_CONFEDERATION_CEREMONY_FAILED = "confederationCeremonyFailed"

        /** A group's room, on its admins' devices: the group is now part of a formed confederation (Phase 12). */
        const val TYPE_CONFEDERATION_FORMED = "confederationFormed"

        /**
         * A proposal for the confederation to sign, and one that did not finish (Phase 14), in the room
         * of each group the person holds a seat in (docs/confederation-room-removal.md, D9).
         */
        const val TYPE_CONFEDERATION_SIGNING_PROPOSED = "confederationSigningProposed"
        const val TYPE_CONFEDERATION_SIGNING_FAILED = "confederationSigningFailed"

        /**
         * The confederation asking this person to sign, for their seats: a post or its charter, when
         * every role holder answered as a person. No longer written -- what a confederation signs its
         * groups decide (docs/confederation-proposals.md) -- but kept, since a device may hold such lines.
         */
        const val TYPE_CONFEDERATION_SIGNING_ASKED = "confederationSigningAsked"

        /**
         * What a formed confederation signs, decided by its groups (docs/confederation-profile.md, D8;
         * docs/confederation-proposals.md): a group proposing a profile, a post or its charter, another
         * endorsing or objecting to it, and the new profile once the confederation has signed it.
         * Named for profiles, which went this way first; the values are stored, so they stay. Written
         * by each device into its own member groups' rooms. [frostSigningSessionId] carries the
         * proposal's id, or for a published profile the confederation's, so the line opens what it is about.
         */
        const val TYPE_CONFEDERATION_PROFILE_PROPOSED = "confederationProfileProposed"
        const val TYPE_CONFEDERATION_PROFILE_ENDORSED = "confederationProfileEndorsed"
        const val TYPE_CONFEDERATION_PROFILE_OBJECTED = "confederationProfileObjected"
        const val TYPE_CONFEDERATION_PROFILE_PUBLISHED = "confederationProfilePublished"

        val CONFEDERATION_PROFILE_TYPES = setOf(
            TYPE_CONFEDERATION_PROFILE_PROPOSED,
            TYPE_CONFEDERATION_PROFILE_ENDORSED,
            TYPE_CONFEDERATION_PROFILE_OBJECTED,
            TYPE_CONFEDERATION_PROFILE_PUBLISHED,
        )

        /** A confederation's key ceremony, said in each seat group's room; each opens the ceremony by its proposal. */
        val CONFEDERATION_CEREMONY_TYPES = setOf(
            TYPE_CONFEDERATION_CEREMONY_STARTED,
            TYPE_CONFEDERATION_CEREMONY_COMPLETE,
            TYPE_CONFEDERATION_CEREMONY_FAILED,
        )

        val CONFEDERATION_TYPES = CONFEDERATION_PROFILE_TYPES + setOf(
            TYPE_CONFEDERATION_PROPOSED,
            TYPE_CONFEDERATION_ACCEPTED,
            TYPE_CONFEDERATION_REJECTED,
            TYPE_CONFEDERATION_WITHDRAWN,
            TYPE_CONFEDERATION_CEREMONY_STARTED,
            TYPE_CONFEDERATION_CEREMONY_COMPLETE,
            TYPE_CONFEDERATION_CEREMONY_FAILED,
            TYPE_CONFEDERATION_FORMED,
            TYPE_CONFEDERATION_SIGNING_PROPOSED,
            TYPE_CONFEDERATION_SIGNING_ASKED,
            TYPE_CONFEDERATION_SIGNING_FAILED,
        )

        /**
         * The group's inbox (docs/group-inbox.md): its key ceremony starting, finishing or
         * failing, written by `InboxKeyRitualManager` on every device in the room. Three lines a
         * ceremony rather than a ladder per step: nobody is asked anything in it, so there is
         * nobody whose door the ladder would tell a member to knock on until it stalls, and the
         * ceremony's screen names them then.
         */
        const val TYPE_INBOX_KEY_STARTED = "inboxKeyStarted"
        const val TYPE_INBOX_KEY_COMPLETE = "inboxKeyComplete"
        const val TYPE_INBOX_KEY_FAILED = "inboxKeyFailed"

        /** The group signed an announcement of its inbox's key (10044) or relays (10050). */
        const val TYPE_INBOX_ANNOUNCED = "inboxAnnounced"
        const val TYPE_INBOX_RELAYS_ANNOUNCED = "inboxRelaysAnnounced"

        /** This device wiped the group's inbox when its owner stopped being an admin (D14). */
        const val TYPE_INBOX_FORGOTTEN = "inboxForgotten"

        val INBOX_TYPES = setOf(
            TYPE_INBOX_KEY_STARTED,
            TYPE_INBOX_KEY_COMPLETE,
            TYPE_INBOX_KEY_FAILED,
            TYPE_INBOX_ANNOUNCED,
            TYPE_INBOX_RELAYS_ANNOUNCED,
            TYPE_INBOX_FORGOTTEN,
        )

        val GROUP_IDENTITY_TYPES = setOf(
            TYPE_GROUP_PROFILE_SIGNED,
            TYPE_GROUP_RELAYS_SIGNED,
            TYPE_GROUP_POST_SIGNED,
            TYPE_GROUP_HOST_SIGNED,
            TYPE_GROUP_DM_FORGOTTEN,
            TYPE_LEGACY_GROUP_SCHEMA_SIGNED,
            TYPE_LEGACY_GROUP_ENTRY_CURATED,
            TYPE_WALLET_NOT_TAKEN_PART_IN,
        ) + CONFEDERATION_TYPES + INBOX_TYPES

        /**
         * Every subgroup line, for the one check the transcript dispatches on.
         *
         * One member today, and a set anyway. A type missing from here renders as
         * a chat bubble -- silently, and looking exactly like a member having said
         * "The group made Translation team a subgroup".
         */
        val SUBGROUP_TYPES = setOf(
            TYPE_SUBGROUP_CERTIFIED,
        )

        /**
         * Every chronicle line, for the one check the transcript dispatches on.
         *
         * A type missing from here renders as a chat bubble -- silently, and
         * looking exactly like a member having said "Caught up on 12 items".
         */
        val CHRONICLE_TYPES = setOf(
            TYPE_CHRONICLE_REQUESTED,
            TYPE_CHRONICLE_SENT,
            TYPE_CHRONICLE_RECEIVED,
        )

        /**
         * Adding a member to the group, as lines in the group's chat.
         *
         * An invite is two separate things, and in an established group they can be
         * minutes apart: the membership change this device commits, and the Welcome
         * that lets the invitee in going on the wire. The second waits on a relay
         * acknowledging the commit -- see docs/marmot-membership.md -- and it is the
         * one that can fail after the screen that asked for it has closed, which
         * leaves the transcript as the only place able to say so.
         *
         * So [TYPE_MEMBER_INVITED] is written the moment the invite is made, and
         * [TYPE_MEMBER_INVITE_SENT] only where the Welcome is delivered later than
         * that. Where the two happen together -- a group that is still only its
         * creator has nobody to inform, so its Welcome goes out immediately -- there
         * is one line, because there was one event.
         *
         * Written by the inviter's device, for itself. None of these travels: what
         * the group receives is the commit, and each member's transcript is written
         * from what it made of that. A member watching from the side sees nothing
         * here, correctly.
         *
         * Content is a whole sentence rather than a predicate, so these stay out of
         * the AUTHORED sets and nothing prefixes a name to them. The invitee's name
         * is written into the content the way the chronicle's is, which does not
         * follow a rename and is the accepted cost for a line about a thing that
         * happened once.
         */
        const val TYPE_MEMBER_INVITED = "memberInvited"
        const val TYPE_MEMBER_INVITE_SENT = "memberInviteSent"
        const val TYPE_MEMBER_INVITE_FAILED = "memberInviteFailed"

        /**
         * What the group's state said changed, as lines in the group's chat.
         *
         * Derived, never received. v2 spells these as kind `1210` system rows and
         * is explicit that a row which arrives over the wire is one member's
         * assertion, not a fact; a row derived from the commit this device applied
         * cannot be forged by one member, and every device applying that commit
         * derives the same one. So these are written by `processGroupMembershipChanges`
         * from the difference between the room's members before a commit and after
         * it, on every device that applies it -- and by the device that made the
         * change, for what it did. See docs/marmot-v2.md, Phase 7.
         *
         * [TYPE_MEMBER_LEFT] covers a member who left and one an admin removed
         * alike: the tree does not say which, and a line that guessed would be a
         * caption no other device writes.
         */
        const val TYPE_MEMBER_ADDED = "memberAdded"
        const val TYPE_MEMBER_LEFT = "memberLeft"
        const val TYPE_GROUP_DISBANDED = "groupDisbanded"

        /**
         * A member became an admin, or stopped being one -- derived like the lines
         * above, from the group's admin set before and after a commit, on every
         * device that applies it. docs/member-admin-promotion.md, Phase 2.
         */
        const val TYPE_ADMIN_ADDED = "adminAdded"
        const val TYPE_ADMIN_REMOVED = "adminRemoved"

        /**
         * An offer to make a member an admin of a keyed room, or their answer to one:
         * this device's own account of what it asked or said, before the group signs
         * anything. docs/member-admin-promotion.md, Phase 8.
         */
        const val TYPE_ADMIN_OFFERED = "adminOffered"

        /**
         * A change to a governed room that this device refused: a commit sent bare,
         * or an envelope whose check failed. Every device refuses the same ones,
         * so every device says so. docs/member-admin-promotion.md, Phase 4a.
         */
        const val TYPE_CHANGE_NOT_APPLIED = "changeNotApplied"

        /**
         * A change this device asked for that every relay refused, so the line
         * written when it was asked for -- a removal, a disband -- did not come
         * true. The invite's own version is [TYPE_MEMBER_INVITE_FAILED].
         */
        const val TYPE_CHANGE_REJECTED = "changeRejected"

        /**
         * The admin room this device was welcomed into did not name every member
         * of the ceremony that made its key as an admin. Derived at the Welcome
         * from this device's own record of the ceremony, never received.
         * docs/robust-group-admins.md, Phase 3.
         *
         * Retired: no longer written (docs/remove-founding-admins-card.md, D3).
         * Kept, and kept in [MEMBERSHIP_TYPES], because rows written before are
         * still on devices, as the user's own, and out of the set each would
         * render as a bubble from the user.
         */
        const val TYPE_FOUNDING_ADMINS_MISSING = "foundingAdminsMissing"

        /**
         * A Welcome for a group this device already holds under another of its profiles, refused
         * (docs/two-profiles-in-one-group.md, slice 0). Written into the room the other profile
         * holds, the only room the device has for the group. The inviter's device sees nothing of
         * this and believes the invite landed, so the line names the inviter, the invitee and the
         * holder. Mantra's value, so its imported lines keep rendering as notices.
         */
        const val TYPE_WELCOME_REFUSED_OTHER_PROFILE = "welcomeRefusedOtherProfile"

        /**
         * Every membership line, for the one check the transcript dispatches on.
         *
         * A type missing from here renders as a chat bubble -- silently, and looking
         * exactly like the inviter having said "Invited Bob to the group".
         */
        val MEMBERSHIP_TYPES = setOf(
            TYPE_MEMBER_INVITED,
            TYPE_MEMBER_INVITE_SENT,
            TYPE_MEMBER_INVITE_FAILED,
            TYPE_MEMBER_ADDED,
            TYPE_MEMBER_LEFT,
            TYPE_GROUP_DISBANDED,
            TYPE_ADMIN_ADDED,
            TYPE_ADMIN_REMOVED,
            TYPE_ADMIN_OFFERED,
            TYPE_CHANGE_NOT_APPLIED,
            TYPE_CHANGE_REJECTED,
            TYPE_FOUNDING_ADMINS_MISSING,
            TYPE_WELCOME_REFUSED_OTHER_PROFILE,
            TYPE_HOST_RECEIVED,
        )

        const val TYPE_UNDECRYPTABLE_OUTER_LAYER = "undecryptableOuterLayer"
        const val TYPE_PENDING_COMMIT = "pendingCommit"

        /**
         * The lines a reindex is allowed to replace.
         *
         * A group event that left one of these behind was never read, so replaying
         * it can only improve on what is there. Every other line -- a message, an
         * applied commit, anything this device sent -- is the final word on its
         * group event and a replay must leave it alone.
         */
        val UNRESOLVED_MARMOT_TYPES = setOf(
            TYPE_UNDECRYPTABLE_OUTER_LAYER,
            TYPE_PENDING_COMMIT,
        )

        /**
         * The row to write for a group event that was just read, given the line that
         * event already has. Null means leave what is there alone.
         *
         * [ChatMessage.id] is autogenerated, so writing [fresh] as it comes always
         * inserts. That is right the first time a group event is read and wrong every
         * time after: a replay would leave the room showing each recovered message
         * twice, once as "Undecryptable Message" and once as itself. A group event has
         * exactly one line and a deterministic id, so [existing] is what makes a
         * re-read an update instead.
         *
         * A placeholder never overwrites a line that says something. A group event
         * this device sent already has its line, written on the way out, and a replay
         * that cannot read back our own ratchet-consumed message must not replace it
         * with "Undecryptable Message".
         *
         * [viewedAt] and [savedAt] stay with [existing]: when a line was first seen is
         * a fact about the reader, not about the event, and a re-read is not a new
         * arrival. Its id stays too, so the broadcast and nostr-event relations
         * pointing at that row keep pointing at it.
         */
        fun reconcileMarmotLine(
            fresh: ChatMessage,
            existing: ChatMessage?,
        ): ChatMessage? {
            if (existing == null) return fresh

            val freshIsPlaceholder = fresh.messageType in UNRESOLVED_MARMOT_TYPES
            val existingIsPlaceholder = existing.messageType in UNRESOLVED_MARMOT_TYPES

            if (freshIsPlaceholder && !existingIsPlaceholder) return null

            return fresh.copy(
                id = existing.id,
                updatedAt = if (freshIsPlaceholder && existingIsPlaceholder) existing.updatedAt else fresh.updatedAt,
                savedAt = existing.savedAt,
                viewedAt = existing.viewedAt,
            )
        }

        /**
         * The request lines this device has since answered, by row id.
         *
         * A request is answered when the step it asked for has been published by
         * this device -- which is exactly what approving it does. The transcript
         * already records that as an authored line, so the answer is read from
         * the list rather than from the session, and it stays right for a room
         * that has run more than one ceremony.
         */
        fun answeredRequests(messages: List<ChatMessage>): Set<Long> = messages
            .mapNotNull { request ->
                val published = (DKG_REQUEST_FULFILMENTS + FROST_REQUEST_FULFILMENTS)[request.messageType]
                    ?: return@mapNotNull null

                val done = messages.any {
                    it.messageType == published &&
                        it.isUserMessage &&
                        it.isAbout(request)
                }

                request.id.takeIf { done }
            }
            .toSet()

        /**
         * Whether this line is part of the same piece of business as [request].
         *
         * A signing line says which session it belongs to, and that answer is
         * exact: two sessions running at once are two separate decisions, and
         * one of them ending says nothing about the other.
         *
         * Everything else falls back to the clock, which is what the transcript
         * always used. It is right for a ceremony -- a room runs one at a time --
         * and it is what a line written before [frostSigningSessionId] existed
         * has to be read by.
         */
        private fun ChatMessage.isAbout(request: ChatMessage): Boolean = when {
            frostSigningSessionId != null && request.frostSigningSessionId != null ->
                frostSigningSessionId == request.frostSigningSessionId

            // Ceremonies say which one they are now too. The clock used to be
            // right here because a room ran one at a time; a room that holds a
            // group's own ceremony and a subgroup's would otherwise credit an
            // answer given to one as an answer to the other.
            dkgSessionId != null && request.dkgSessionId != null ->
                dkgSessionId == request.dkgSessionId

            else -> createdAt >= request.createdAt
        }

        /**
         * The signing requests that are no longer open, by row id.
         *
         * Not the same thing as [answeredRequests], and deliberately kept apart
         * from it: these are requests the reader never answered, so they have
         * earned no tick and claiming otherwise would credit them with a
         * signature they refused or were never needed for. What they have run
         * out of is a decision to make -- see [FROST_SETTLEMENTS].
         *
         * The reader's own refusal settles their request too, and only theirs.
         * The session is still open -- the others may yet sign it -- so it is
         * not an ending, and another member's refusal leaves the reader with
         * exactly the decision they had.
         */
        fun settledRequests(messages: List<ChatMessage>): Set<Long> = messages
            .filter { request ->
                request.messageType in FROST_REQUEST_TYPES &&
                    messages.any { it.settles() && it.isAbout(request) }
            }
            .map { it.id }
            .toSet()

        private fun ChatMessage.settles(): Boolean =
            messageType in FROST_SETTLEMENTS ||
                (messageType == TYPE_FROST_DECLINED && isUserMessage)

        /**
         * Files one direct message, from whichever side of it this device is on.
         *
         * The decision is [MarmotDirectMessage.classify]'s, which is where it is tested;
         * this turns it into rows. See docs/marmot-direct-messages.md.
         *
         * [filedAs] is the id of the `MarmotInnerEvent` row the caller wrote for the
         * payload as it arrived -- the wrap's own id in a legacy room, the envelope's in
         * a current-profile one. The line for a message this device cannot read has to
         * hang off a row that exists, and `ChatMessage.marmotInnerEventId` is a foreign
         * key that says so.
         */
        /** A durable unresolved row: enough routing and attribution to reopen after a restart. */
        private fun deferredDirectMessage(
            groupEventId: HexKey,
            chatRoomId: String,
            wrap: Event,
            filedAs: HexKey,
            senderIdentity: HexKey?,
            publishedAt: Long?,
        ): ChatMessage = ChatMessage(
            giftWrapPayloadId = null,
            messageType = TYPE_UNDECRYPTABLE_OUTER_LAYER,
            marmotGroupEventId = groupEventId,
            marmotInnerEventId = filedAs,
            senderPublicKey = senderIdentity ?: wrap.pubKey,
            directMessageRecipientPublicKey = wrap.tags.firstTagValue("p"),
            isUserMessage = false,
            chatRoomId = chatRoomId,
            createdAt = MessageTime.fromWrap(wrap.createdAt, publishedAt),
            content = "",
        )

        private suspend fun directMessage(
            database: GizaDatabase,
            activeKeyPair: KeyPair,
            groupEventId: HexKey,
            chatRoomId: String,
            wrap: Event,
            filedAs: HexKey,
            senderIdentity: HexKey?,
            // The kind:445's time, which a wrap this device cannot open is checked against.
            publishedAt: Long?,
            signer: NostrSigner? = null,
            preClassified: MarmotDirectMessage.Delivery? = null,
        ): ChatMessage? {
            val recipientPublicKey = wrap.tags.firstTagValue("p")

            if (preClassified == null && activeKeyPair.privKey == null && signer == null) {
                val activeHex = activeKeyPair.pubKey.toHex()
                if (senderIdentity == activeHex) {
                    logger.d("Direct message ${wrap.id} is ours; the row written on send is the only copy")
                    return null
                }
                if (recipientPublicKey == null || recipientPublicKey.equals(activeHex, ignoreCase = true)) {
                    return deferredDirectMessage(groupEventId, chatRoomId, wrap, filedAs, senderIdentity, publishedAt)
                }
            }

            val delivery = preClassified ?: if (activeKeyPair.privKey == null && signer != null) {
                MarmotDirectMessage.classify(wrap, signer, senderIdentity)
            } else {
                MarmotDirectMessage.classify(wrap, activeKeyPair, senderIdentity)
            }
            return when (delivery) {
                // Our own words coming back. We cannot open our own wrap -- its key was
                // discarded at send time -- so this is indistinguishable from a
                // bystander's view by decryption alone, and filing it as one would
                // replace the words on the row `sendChatMessage` wrote with an empty
                // placeholder. That row is the only copy of them that exists.
                // `NostrDao.persistInboundChatMessage` carries the same guard, for the
                // same reason, on the NIP-17 path.
                MarmotDirectMessage.Delivery.Ours -> {
                    logger.d("Direct message ${wrap.id} is ours; the row written on send is the only copy")
                    null
                }

                // A forged or malformed message costs its own line and nothing else. It
                // is dropped rather than thrown because the caller is inside
                // storeNostrEvent's transaction, and this must not cost the whole event.
                is MarmotDirectMessage.Delivery.Rejected -> {
                    logger.e("Dropping direct message ${wrap.id}: ${delivery.reason}")
                    if (preClassified != null) {
                        // A deferred rejection is terminal. Settle the placeholder as an
                        // unreadable private-message line rather than prompting on every replay.
                        ChatMessage(
                            giftWrapPayloadId = null,
                            messageType = TYPE_DIRECT_MESSAGE,
                            marmotGroupEventId = groupEventId,
                            marmotInnerEventId = filedAs,
                            senderPublicKey = senderIdentity ?: wrap.pubKey,
                            directMessageRecipientPublicKey = recipientPublicKey,
                            isUserMessage = false,
                            chatRoomId = chatRoomId,
                            createdAt = MessageTime.fromWrap(wrap.createdAt, publishedAt),
                            content = "",
                        )
                    } else {
                        null
                    }
                }

                // Not ours to read. The group is meant to see that a private message was
                // sent and to whom, and nothing more.
                MarmotDirectMessage.Delivery.Unreadable -> {
                    // Relays redeliver and negentropy re-syncs; the wrap yields the same
                    // id every time, so this is what keeps a second delivery from becoming
                    // a second line. ChatMessage.id is autogenerated and would take a
                    // duplicate.
                    if (database.chatMessageDao().getChatMessagesByMarmotInnerEventId(filedAs) != null) {
                        return null
                    }

                    ChatMessage(
                        giftWrapPayloadId = null,
                        messageType = TYPE_DIRECT_MESSAGE,
                        marmotGroupEventId = groupEventId,
                        marmotInnerEventId = filedAs,
                        senderPublicKey = senderIdentity ?: wrap.pubKey,
                        directMessageRecipientPublicKey = recipientPublicKey,
                        isUserMessage = false,
                        chatRoomId = chatRoomId,
                        createdAt = MessageTime.fromWrap(wrap.createdAt, publishedAt),
                        content = ""
                    )
                }

                is MarmotDirectMessage.Delivery.Readable -> {
                    val opened = delivery.opened

                    if (database.chatMessageDao().getChatMessagesByMarmotInnerEventId(opened.rumor.id) != null) {
                        return null
                    }

                    // Keyed on the rumor, not the wrap. This is the id the sender queued,
                    // so both sides of the conversation hold the same message under the
                    // same identity.
                    database.marmotInnerEventDao().upsert(
                        MarmotInnerEvent(
                            id = opened.rumor.id,
                            publicKey = opened.rumor.pubKey,
                            marmotGroupEventId = groupEventId,
                            tags = opened.rumor.tags,
                            content = opened.rumor.content,
                            chatRoomId = chatRoomId,
                            kind = opened.rumor.kind,
                            createdAt = Instant.fromEpochSeconds(opened.rumor.createdAt)
                        )
                    )

                    ChatMessage(
                        giftWrapPayloadId = null,
                        messageType = TYPE_DIRECT_MESSAGE,
                        marmotGroupEventId = groupEventId,
                        marmotInnerEventId = opened.rumor.id,
                        senderPublicKey = opened.seal.pubKey,
                        directMessageRecipientPublicKey = recipientPublicKey,
                        isUserMessage = false,
                        chatRoomId = chatRoomId,
                        createdAt = MessageTime.claimed(opened.rumor.createdAt),
                        content = opened.rumor.content
                    )
                }
            }
        }

        /** Persists a direct message whose remote classification already ran outside Room. */
        suspend fun fromDirectMessageDelivery(
            database: GizaDatabase,
            activeKeyPair: KeyPair,
            pending: PendingMarmotDirectMessage,
            delivery: MarmotDirectMessage.Delivery,
        ): ChatMessage? = directMessage(
            database = database,
            activeKeyPair = activeKeyPair,
            groupEventId = pending.groupEventId,
            chatRoomId = pending.chatRoomId,
            wrap = pending.wrap,
            filedAs = pending.filedAs,
            senderIdentity = pending.senderIdentity,
            publishedAt = database.marmotGroupEventDao().getMarmotGroupEventById(pending.groupEventId)?.createdAt?.epochSeconds,
            preClassified = delivery,
        )

        /**
         * [senderIdentity] is the MLS credential identity of the leaf that sent this,
         * resolved by the caller, which holds the group. It is not derivable from the
         * payload: a direct message's wrap is keyed to a throwaway key and names nobody,
         * and even for kinds that do carry a pubkey the MLS frame is the authenticated
         * source while the field is merely asserted.
         *
         * It is also the only thing [ChatMessage.isUserMessage] can honestly be computed
         * from. Every arm below used to compare the active key against `groupEvent.pubKey`
         * -- the kind:445's signer, which is a fresh random ephemeral key on every send
         * (`NostrSignerInternal(KeyPair())` in `encryptAndSendMarmotInnerEvent`). That can
         * never equal anybody's identity, so it was false for every Marmot message in
         * every room, and every one of them rendered as somebody else's.
         *
         * Null for results that carry no leaf index -- the commit and proposal statuses --
         * which yields false, exactly as before.
         */
        suspend fun fromGroupEventResult(
            database: GizaDatabase,
            activeKeyPair: KeyPair,
            groupEvent: GroupEvent,
            groupEventResult: GroupEventResult,
            senderIdentity: HexKey? = null,
            signer: NostrSigner? = null,
            deferDirectMessage: Boolean = false,
        ): ChatMessage? {
            return when(groupEventResult) {
                is GroupEventResult.ApplicationMessage -> {
                    val event = mobi.giza.compose.extensions.parseEventQuietlyOrNull(groupEventResult.innerEventJson)
                        ?: throw MarmotUnprocessableInnerEventException(
                            "Unprocessable Marmot inner event " +
                                "(groupEventId=${groupEvent.id.take(8)}…, " +
                                "groupId=${groupEventResult.groupId.take(8)}…, " +
                                "epoch=${groupEventResult.epoch}, " +
                                "leaf=${groupEventResult.senderLeafIndex}, " +
                                "len=${groupEventResult.innerEventJson.length})"
                        )

                    // Device-group coordination is never an ordinary-room inner row or bubble.
                    if (MarmotDeviceGroupKinds.isDeviceGroupKind(event.kind) ||
                        mobi.giza.compose.managers.DeviceGroupSignedStateBridge.isSignedStateKind(event.kind) ||
                        event.kind == mobi.giza.compose.managers.DeviceCeremonyLeadership.CUSTODY_SYNC_KIND
                    ) {
                        return null
                    }

                    // A key ceremony's or a signing session's own message. Decided
                    // first: 30310-30312 were nip30303 document kinds too, and round
                    // 1 of a subgroup's ceremony (30312) was read as a document
                    // submission, failed to parse, and landed in the parent's chat
                    // as raw hex -- see docs/ceremony-creation.md, finding F11. Stored like
                    // every inner event, so a ceremony can replay what arrived
                    // before its proposal; acted on by the managers
                    // `NostrDao.fileGroupEventResult` dispatches to, which write
                    // their own transcript lines.
                    //
                    // Except a direct message's envelope. It shares 30330 with a
                    // signing session's decline, and is told apart by what it
                    // carries: an envelope holds a gift wrap, a decline does not.
                    // Treating every 30330 as a decline dropped every direct
                    // message in a current-profile room.
                    //
                    // Bennu's wallet kinds are not protocol here: Giza takes no part,
                    // so nothing acts on them, and `applyInnerEvent` gives each one a
                    // line or none. docs/giza-wallet-removal.md.
                    val isDirectMessageEnvelope = MarmotDirectMessage.wrapInside(event) != null
                    val isProtocolMessage = !isDirectMessageEnvelope && (
                        event.kind in DkgRitualEvents.ALL ||
                            event.kind in FrostSigningEvents.ALL ||
                            event.kind in ShareRefreshEvents.ALL ||
                            event.kind in ShareRepairEvents.ALL ||
                            event.kind in mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.MESSAGES ||
                            event.kind in GroupEcdhEvents.ALL ||
                            event.kind in GovernanceEvents.ALL ||
                            event.kind in ConfederationSigningEvents.ALL
                    )

                    // A stored-secret DEAL has one inner row but may arrive in many outer events.
                    // Delegate to StoredSecretManager.fileDealTransport so previous outer copies are
                    // erased and terminal secrets / already-sanitized rows stay scrubbed.
                    val filedInner = MarmotInnerEvent(
                        id = event.id,
                        publicKey = event.pubKey,
                        marmotGroupEventId = groupEvent.id,
                        tags = event.tags,
                        content = event.content,
                        chatRoomId = groupEventResult.groupId,
                        kind = event.kind,
                        createdAt = Instant.fromEpochSeconds(event.createdAt)
                    )
                    if (event.kind == mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.DEAL) {
                        mobi.giza.compose.managers.StoredSecretManager.fileDealTransport(
                            database = database,
                            innerEvent = filedInner,
                            outerEvent = null,
                            outerGroupEvent = null,
                            outerGroupEventId = groupEvent.id,
                        )
                    } else {
                        database.marmotInnerEventDao().upsert(filedInner)
                    }

                    if (isProtocolMessage) return null

                    // A direct message is not a payload to apply. It is
                    // gift wrapped for one member, and what this device does with it
                    // depends only on whether its key opens it. A legacy room carries
                    // the wrap itself; a current-profile room carries it inside an
                    // envelope authored by the sender -- see MarmotDirectMessage. The
                    // row above was filed under the payload's own id either way, and
                    // that is the id the line for a message we cannot read hangs off.
                    if (event.kind == GiftWrapEvent.KIND) {
                        if (deferDirectMessage) {
                            return deferredDirectMessage(groupEvent.id, groupEventResult.groupId, event, event.id, senderIdentity, groupEvent.createdAt)
                        }
                        return directMessage(
                            database = database,
                            activeKeyPair = activeKeyPair,
                            groupEventId = groupEvent.id,
                            chatRoomId = groupEventResult.groupId,
                            wrap = event,
                            filedAs = event.id,
                            senderIdentity = senderIdentity,
                            publishedAt = groupEvent.createdAt,
                            signer = signer,
                        )
                    }

                    if (event.kind == MarmotDirectMessage.ENVELOPE_KIND) {
                        val wrap = MarmotDirectMessage.wrapInside(event)
                        if (wrap == null) {
                            logger.e("Dropping direct message envelope ${event.id}: it holds no wrap")
                            return null
                        }
                        if (deferDirectMessage) {
                            return deferredDirectMessage(groupEvent.id, groupEventResult.groupId, wrap, event.id, senderIdentity, groupEvent.createdAt)
                        }
                        return directMessage(
                            database = database,
                            activeKeyPair = activeKeyPair,
                            groupEventId = groupEvent.id,
                            chatRoomId = groupEventResult.groupId,
                            wrap = wrap,
                            filedAs = event.id,
                            senderIdentity = senderIdentity,
                            publishedAt = groupEvent.createdAt,
                            signer = signer,
                        )
                    }

                    // A chronicle is neither a document nor a submission: it is a
                    // bundle of documents addressed to one member who is missing
                    // them. Intercepted here rather than in applyInnerEvent for
                    // the same reason the gift wrap above is -- deciding whether
                    // to act needs the active key, which applyInnerEvent has no
                    // business knowing.
                    if (event.kind == ChronicleEvent.KIND) {
                        ChronicleManager.receive(
                            database = database,
                            chatRoomId = groupEventResult.groupId,
                            userPublicKey = activeKeyPair.pubKey.toHex(),
                            page = event,
                        )

                        // No chat line, and not for want of one worth writing.
                        // One line per chronicle is right; one per page is not, and
                        // the pages of a chronicle are not distinguishable from
                        // each other here. That is Phase 7's, and until then a
                        // silent catch-up beats a transcript full of envelopes.
                        return null
                    }

                    // Somebody in the room holds none of its signed work and is
                    // asking. Any member may answer and none is elected to: a
                    // duplicate answer costs bandwidth and nothing else, since
                    // pages are idempotent and everyone but the recipient ignores
                    // them. A member with nothing signed answers nothing, which
                    // is the honest reply from one still catching up themselves.
                    if (event.kind == ChronicleRequestEvent.KIND) {
                        ChronicleManager.sendTo(
                            database = database,
                            chatRoomId = groupEventResult.groupId,
                            userPublicKey = activeKeyPair.pubKey.toHex(),
                            // The MLS frame is the authenticated source. For these
                            // kinds MIP-03 already forces the two to agree, so the
                            // fallback is for a result that carries no leaf index.
                            recipient = senderIdentity ?: event.pubKey,
                        )

                        return null
                    }

                    applyInnerEvent(
                        database = database,
                        groupId = groupEventResult.groupId,
                        event = event,
                        marmotGroupEventId = groupEvent.id,
                        marmotInnerEventId = event.id,
                        senderPublicKey = event.pubKey,
                        isUserMessage = senderIdentity == activeKeyPair.pubKey.toHex(),
                        createdAt = MessageTime.claimed(event.createdAt),
                        authenticatedSender = senderIdentity ?: event.pubKey,
                    )
                }
                is GroupEventResult.CommitPending -> {
                    ChatMessage(
                        giftWrapPayloadId = null,
                        marmotGroupEventId = groupEvent.id,
                        marmotInnerEventId = null,
                        messageType = TYPE_PENDING_COMMIT,
                        senderPublicKey = groupEvent.pubKey,
                        isUserMessage = senderIdentity == activeKeyPair.pubKey.toHex(),
                        chatRoomId = groupEventResult.groupId,
                        createdAt = MessageTime.claimed(groupEvent.createdAt),
                        content = "Pending Commit in epoch ${groupEventResult.epoch}", // TODO: Figure out what to do here...
                    )
                }
                is GroupEventResult.CommitProcessed -> {
                    ChatMessage(
                        giftWrapPayloadId = null,
                        marmotGroupEventId = groupEvent.id,
                        marmotInnerEventId = null,
                        messageType = "processedCommit",
                        senderPublicKey = groupEvent.pubKey,
                        isUserMessage = senderIdentity == activeKeyPair.pubKey.toHex(),
                        chatRoomId = groupEventResult.groupId,
                        createdAt = MessageTime.claimed(groupEvent.createdAt),
                        content = "Processed Commit in epoch ${groupEventResult.newEpoch}", // TODO: Figure out what to do here...
                    )
                }
                is GroupEventResult.Duplicate -> {

//                    ChatMessage(
//                        giftWrapPayloadId = null,
//                        groupEventId = groupEvent.id,
//                        messageType = "duplicate",
//                        senderPublicKey = groupEvent.pubKey,
//                        isUserMessage = senderIdentity == activeKeyPair.pubKey.toHex(),
//                        chatRoomId = groupEventResult.groupId,
//                        createdAt = Instant.fromEpochSeconds(groupEvent.createdAt),
//                        content = groupEventResult.innerEventJson, // TODO: Figure out what to do here...
//                    )
                    null
                }
                is GroupEventResult.Error -> {
//                    ChatMessage(
//                        giftWrapPayloadId = null,
//                        groupEventId = groupEvent.id,
//                        messageType = "error",
//                        senderPublicKey = groupEvent.pubKey,
//                        isUserMessage = senderIdentity == activeKeyPair.pubKey.toHex(),
//                        chatRoomId = groupEventResult.groupId,
//                        createdAt = Instant.fromEpochSeconds(groupEvent.createdAt),
//                        content = groupEventResult.innerEventJson, // TODO: Figure out what to do here...
//                    )
                    null
                }
                is GroupEventResult.ProposalStaged -> {
                    ChatMessage(
                        giftWrapPayloadId = null,
                        marmotGroupEventId = groupEvent.id,
                        marmotInnerEventId = null,
                        messageType = "proposalStaged",
                        senderPublicKey = groupEvent.pubKey,
                        isUserMessage = senderIdentity == activeKeyPair.pubKey.toHex(),
                        chatRoomId = groupEventResult.groupId,
                        createdAt = MessageTime.claimed(groupEvent.createdAt),
                        content = "Proposal staged: ${groupEventResult.senderLeafIndex}", // TODO: Figure out what to do here...
                    )
                }
                is GroupEventResult.UndecryptableOuterLayer -> {
                    ChatMessage(
                        giftWrapPayloadId = null,
                        marmotGroupEventId = groupEvent.id,
                        marmotInnerEventId = null,
                        messageType = TYPE_UNDECRYPTABLE_OUTER_LAYER,
                        senderPublicKey = groupEvent.pubKey,
                        isUserMessage = senderIdentity == activeKeyPair.pubKey.toHex(),
                        chatRoomId = groupEventResult.groupId,
                        createdAt = MessageTime.claimed(groupEvent.createdAt),
                        content = "Undecryptable Message", // TODO: Figure out what to do here...
                    )
                }
                // Neither is a delivery. quartz 1.15.2's inbound processor produces both
                // from its convergence engine: the first is a payload that decrypted only
                // on a losing fork, which the library is explicit must not be rendered,
                // and the second is input a disbanded or unrecoverable group refuses
                // outright. [MarmotInboundManager] drives MlsGroup itself and never
                // constructs either, so today these are unreachable; if it adopts the
                // engine they get no chat line, the same as a duplicate.
                is GroupEventResult.AppMessageOnCandidateBranch -> null
                is GroupEventResult.RefusedByLifecycle -> null
            }
        }

        /**
         * Apply one [event] the group delivered, and describe it for the
         * transcript.
         *
         * [event] is what is being applied; the other parameters are how it
         * arrived -- [marmotInnerEventId], [senderPublicKey] and [createdAt]
         * belong to the message a member actually sent.
         *
         * [groupSignedEventId] is the third way in, and the one with no
         * envelope at all: a `GroupSignedEvent` the group put its own signature
         * to, applied by `FrostSigningManager` when a session completes or by
         * `ChronicleManager` when a page arrives. Both Marmot ids are null for
         * those -- there is no group event and no inner event behind them --
         * which is why they need an id of their own, and why every row this
         * writes carries it.
         */
        /** A member as a transcript line names them: their profile's name, or the start of their key. */
        internal suspend fun memberName(database: GizaDatabase, publicKey: HexKey): String =
            database.profileDao().getProfileByPublicKey(publicKey)?.humanReadableNameOrPubkey() ?: publicKey.take(8)

        internal suspend fun applyInnerEvent(
            database: GizaDatabase,
            groupId: String,
            event: Event,
            marmotGroupEventId: HexKey?,
            marmotInnerEventId: HexKey?,
            senderPublicKey: HexKey,
            isUserMessage: Boolean,
            createdAt: Instant,
            groupSignedEventId: HexKey? = null,
            authenticatedSender: HexKey = senderPublicKey,
            extensions: GizaExtensions = HostExtensions.current,
        ): ChatMessage? {
            // The last resort: raw JSON in a bubble, the only trace an
            // unrecognised payload leaves.
            fun unsupported() = ChatMessage(
                giftWrapPayloadId = null,
                messageType = "unsupported",
                marmotGroupEventId = marmotGroupEventId,
                marmotInnerEventId = marmotInnerEventId,
                senderPublicKey = senderPublicKey,
                isUserMessage = isUserMessage,
                chatRoomId = groupId,
                createdAt = createdAt,
                content = event.toJson(),
            )

            // A kind a host claims and has a line for (`HostKind.line`). Above the library's arms:
            // a host claims nothing in the library's bands but a retired wallet kind it signs
            // itself, which it can say better than the library's refusal. Verified as the group's
            // post is, so no member can put a line in the group's mouth. An event that fails is
            // not the group signing anything, and goes on to the library's arms as it did before
            // the host claimed the kind -- a member's wallet event is still refused as one, and a
            // kind the library has no arm for is still unsupported.
            //
            // A host whose line throws is treated as one with no line, for the same arms: this runs
            // inside the transaction that files the group's event, and an exception out of here
            // would undo the filing and fail again on every retry, for one line's sake.
            val hostKind = extensions.kinds[event.kind]
            val groupSigned = hostKind != null && GroupSignedEvent.fromEvent(event, chatRoomId = groupId).verifies()
            val hostRoom = object : HostChatRoom {
                override val chatRoomId: String = groupId

                override suspend fun signedEvents(kind: Kind): List<GroupSignedEvent> =
                    database.groupSignedEventDao().getByChatRoomIdAndKind(groupId, kind)
            }

            // A member's own event of a host's kind, not the group's signature on one (`HostKind.received`):
            // Mantra's submissions. From the sender the room authenticated, and never an event the
            // group's key verifies, which is the group speaking and `line`'s to say. A host whose
            // filing throws is one with no `received`, as a host whose line throws is one with no line.
            hostKind?.received?.takeIf { !groupSigned }?.let { hostReceived ->
                val answer = try {
                    Result.success(hostReceived.received(event, hostRoom, authenticatedSender))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logger.e("The host couldn't file ${event.id} of kind ${event.kind}", e)
                    null
                }
                if (answer == null) return@let
                val content = answer.getOrNull() ?: return null
                return ChatMessage(
                    giftWrapPayloadId = null,
                    messageType = TYPE_HOST_RECEIVED,
                    marmotGroupEventId = marmotGroupEventId,
                    marmotInnerEventId = marmotInnerEventId,
                    senderPublicKey = authenticatedSender,
                    isUserMessage = isUserMessage,
                    chatRoomId = groupId,
                    createdAt = createdAt,
                    content = content,
                )
            }

            hostKind?.line?.takeIf { groupSigned }?.let { hostLine ->
                // Wrapped, so a host's null (no line) is told apart from its failure (no answer).
                val answer = try {
                    Result.success(hostLine.line(event, hostRoom))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logger.e("The host couldn't say a line for ${event.id} of kind ${event.kind}", e)
                    null
                }
                if (answer == null) return@let
                val content = answer.getOrNull() ?: return null
                return ChatMessage(
                    giftWrapPayloadId = null,
                    messageType = TYPE_GROUP_HOST_SIGNED,
                    marmotGroupEventId = marmotGroupEventId,
                    marmotInnerEventId = marmotInnerEventId,
                    senderPublicKey = senderPublicKey,
                    isUserMessage = isUserMessage,
                    chatRoomId = groupId,
                    createdAt = createdAt,
                    content = content,
                )
            }

            return when (event.kind) {
                // First, above every content kind: protocol kinds are never
                // content, whatever else might share their number, and a `when`
                // takes the first arm that matches. The ceremony's 30310 and 30311
                // once reached document arms that sat above this one.
                //
                // A signing session's own protocol messages. FrostSigningManager
                // applies them and writes its own transcript lines naming who did
                // what, so an "unsupported" row here would be a second, worse
                // account of the same thing.
                in FrostSigningEvents.ALL -> null

                // A key ceremony's own protocol messages, for the same reason.
                // These reach a Marmot room when the group is standing up a
                // subgroup: the child's ChillDKG runs in the parent's room,
                // because the child has no room until the ceremony has made the
                // key its id is derived from. `ChillDkgRitualManager` applies
                // them and writes the ladder of lines naming who joined, who
                // contributed and who confirmed.
                //
                // Null for every member of the room, including the ones the
                // ceremony is not with. They were never in the participant set
                // and their device drops the proposal, so the alternative to no
                // line at all is an "unsupported" one for a ceremony that is
                // none of their business.
                in DkgRitualEvents.ALL -> null

                // A share refresh's protocol messages. `ShareRefreshManager`
                // applies them and writes the lines that report them.
                in ShareRefreshEvents.ALL -> null
                in ShareRepairEvents.ALL -> null

                // A stored secret's deal and recoveries. `StoredSecretManager` writes
                // the lines, and only holders read the deal (docs/group-stored-secrets.md).
                in mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.MESSAGES -> null

                // The admins' partials for the group's mail: one message per pass, and
                // a line each would bury the room (docs/group-threshold-ecdh.md, D11).
                in GroupEcdhEvents.ALL -> null

                // The inbox key ceremony's messages (docs/group-inbox.md).
                // `InboxKeyRitualManager` files them and writes its own lines.
                in InboxKeyRitualEvents.ALL -> null

                // A reply's seals, signed by the group (docs/group-inbox.md, D10). The
                // signing session's own lines say the group signed something; a line naming
                // the reply would reach members who are not admins, who must learn nothing of
                // the inbox (D9). The same for a message the group writes by threshold ECDH
                // (docs/group-threshold-ecdh.md, D12).
                com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent.KIND -> null

                ChatEvent.KIND -> {
                    val threadRoot = mobi.giza.compose.nostr.ChatThreads
                        .extractThreadRootEventId(event.tags)
                        ?.takeUnless { it.equals(marmotInnerEventId, ignoreCase = true) }
                    val replyToEvent = mobi.giza.compose.nostr.ChatReplies
                        .extractReplyTargetEventId(event.tags, allowUnmarked = false)
                        ?.takeUnless { it.equals(marmotInnerEventId, ignoreCase = true) }
                    val approvalRequest = mobi.giza.compose.nostr.AgentApprovals
                        .extractApprovalRequest(event.tags, event.content)
                    val approvalReply = if (approvalRequest == null) {
                        mobi.giza.compose.nostr.AgentApprovals
                            .extractApprovalReply(event.tags, event.content)
                    } else {
                        null
                    }
                    val (messageType, storedContent) = when {
                        approvalRequest != null -> TYPE_AGENT_APPROVAL to
                            mobi.giza.compose.nostr.AgentApprovals.encodeRequest(approvalRequest)
                        approvalReply != null -> TYPE_AGENT_APPROVAL_REPLY to
                            mobi.giza.compose.nostr.AgentApprovals.encodeReply(approvalReply)
                        else -> (
                            mobi.giza.compose.nostr.AgentNotices
                                .extractNoticeMessageType(event.tags)
                                ?: TYPE_MESSAGE
                            ) to event.content
                    }
                    ChatMessage(
                        giftWrapPayloadId = null,
                        messageType = messageType,
                        marmotGroupEventId = marmotGroupEventId,
                        marmotInnerEventId = marmotInnerEventId,
                        senderPublicKey = senderPublicKey,
                        isUserMessage = isUserMessage,
                        chatRoomId = groupId,
                        createdAt = createdAt,
                        content = storedContent,
                        replyToEventId = replyToEvent,
                        threadRootEventId = threadRoot,
                    )
                }
                // The group saying what key one of its rooms signs with, arriving
                // here the way every group-signed event does: applied by
                // `FrostSigningManager` once a quorum has signed the proposal it
                // was carried in.
                //
                // [groupId] is where the signing happened, which is usually not
                // the room the state is about -- a group agrees this before the
                // room exists, so there is routinely nothing to write yet and
                // `GroupKeyStateManager.adopt` files it when the room appears.
                //
                // Recorded rather than believed either way. `GroupKeyStateManager`
                // keeps a state only if the room it *names* rederives from the key
                // it names, and the group holding that key signed it, so a state
                // reaching this line still has to earn the row.
                //
                // No chat line: this is standing state rather than something
                // that happened, and the session that produced it has already
                // written the transcript of it happening. Falling through to
                // "unsupported" would put the raw event in the chat underneath
                // that.
                GroupKeyStateEvent.KIND -> {
                    GroupKeyStateManager.record(
                        database = database,
                        chatRoomId = groupId,
                        innerEvent = event
                    )
                    null
                }

                // The group has certified another group as its child. Verified
                // again here rather than trusted: this arm is reached both from a
                // completed signing session, where the signature has already been
                // checked, and from an arriving inner event, where a member could
                // have sent a rumor of this kind -- and it cannot tell which.
                //
                // Unlike the key state above this *does* write a line. A key state
                // is standing state whose session already wrote the transcript; a
                // subgroup being born is something that happened, and it happened
                // on behalf of members of this room who are not in the child and
                // will otherwise never be told it exists.
                //
                // The name is the one the parent certified, which is the only one
                // that was ever put to this room -- the child may since have been
                // renamed, and this line is a record of what was agreed rather
                // than a view of what is. The name is drawn into the sentence
                // in braces as it is written, whatever mark the certificate was
                // signed under: it certified the name, not the punctuation. The
                // one place braces reach the disk, inside a sentence and never in
                // a name column (docs/group-name-braces.md, D6).
                SubgroupBirthCertificateEvent.KIND -> {
                    SubgroupManager.record(
                        database = database,
                        chatRoomId = groupId,
                        innerEvent = event
                    ) ?: return null

                    val name = SubgroupBirthCertificateEvent.parseName(event.tags)?.let(MarmotGroupName::display)
                    val admins = SubgroupBirthCertificateEvent.parseAdminPublicKeys(event.tags).size

                    ChatMessage(
                        giftWrapPayloadId = null,
                        messageType = TYPE_SUBGROUP_CERTIFIED,
                        marmotGroupEventId = marmotGroupEventId,
                        marmotInnerEventId = marmotInnerEventId,
                        senderPublicKey = senderPublicKey,
                        isUserMessage = isUserMessage,
                        chatRoomId = groupId,
                        createdAt = createdAt,
                        content = "The group made ${name ?: "a subgroup"} a subgroup, " +
                            "run by $admins of its members"
                    )
                }

                // The group's own profile: a kind:0 the room's key signed, filed
                // as a `GroupSignedEvent` by `FrostSigningManager.complete` before
                // it applies it, and read off those by `GroupNostrProfile`. A
                // `Profile` row is not an option: it hangs off `NostrEvent` by
                // foreign key, and a group-signed event is not one.
                //
                // A kind:0 anybody else authored is a member's own profile passing
                // through the room -- identity plumbing nobody sends on purpose --
                // and is neither a line nor a raw-JSON bubble.
                // docs/group-nostr-profile-and-posts.md.
                // The group announcing its inbox (docs/group-inbox.md, D5 and D6): a 10044
                // naming the key its admins made, or a 10050 naming where mail should go.
                // Verified, as a post is, so no member can put the announcement in the group's
                // mouth; anything else of these kinds says nothing here.
                InboxAnnouncement.KEY_KIND, InboxAnnouncement.RELAYS_KIND -> {
                    val signed = GroupSignedEvent.fromEvent(event, chatRoomId = groupId)
                    if (!event.pubKey.equals(groupId, ignoreCase = true) || !signed.verifies()) return null
                    val content = if (event.kind == InboxAnnouncement.KEY_KIND) {
                        val announced = database.groupSignedEventDao().getByChatRoomIdAndKind(groupId, InboxAnnouncement.KEY_KIND)
                            .count { it.publicKey.equals(groupId, ignoreCase = true) }
                        if (announced <= 1) {
                            "The group has an inbox. Anyone on nostr can now write to it privately, and every admin can read what arrives."
                        } else {
                            "The group changed its inbox key. Mail sent to the old key can still be read by the admins who held it."
                        }
                    } else {
                        "The group said where its private mail should arrive."
                    }
                    ChatMessage(
                        giftWrapPayloadId = null,
                        messageType = if (event.kind == InboxAnnouncement.KEY_KIND) TYPE_INBOX_ANNOUNCED else TYPE_INBOX_RELAYS_ANNOUNCED,
                        marmotGroupEventId = marmotGroupEventId,
                        marmotInnerEventId = marmotInnerEventId,
                        senderPublicKey = senderPublicKey,
                        isUserMessage = isUserMessage,
                        chatRoomId = groupId,
                        createdAt = createdAt,
                        content = content,
                    )
                }

                MetadataEvent.KIND -> {
                    if (!event.pubKey.equals(groupId, ignoreCase = true)) return null

                    val profile = GroupNostrProfile.of(
                        signedEvent = GroupSignedEvent.fromEvent(event, chatRoomId = groupId),
                        chatRoomId = groupId,
                    ) ?: return null

                    ChatMessage(
                        giftWrapPayloadId = null,
                        messageType = TYPE_GROUP_PROFILE_SIGNED,
                        marmotGroupEventId = marmotGroupEventId,
                        marmotInnerEventId = marmotInnerEventId,
                        senderPublicKey = senderPublicKey,
                        isUserMessage = isUserMessage,
                        chatRoomId = groupId,
                        createdAt = createdAt,
                        content = profile.name()?.let { "The group is now called $it" }
                            ?: "The group signed a new profile for itself"
                    )
                }

                // The group saying something publicly, in its own name -- a
                // different thing from a member saying something in the room. A
                // room's messages are `ChatEvent`s; this is a kind:1 authored by
                // the room's own key, so any reader can check the group said it
                // and that no single member could have.
                //
                // Verified rather than checked by author alone: a rumor carries an
                // empty signature and any pubkey its sender likes, so an author
                // check would let one member put words in the group's mouth.
                //
                // A kind:1 that fails falls through to `unsupported` rather than
                // vanishing. It is content, somebody meant it, and it has rendered
                // as an unsupported event since before any of this existed.
                TextNoteEvent.KIND -> {
                    val signed = GroupSignedEvent.fromEvent(event, chatRoomId = groupId)
                    if (!signed.verifies()) return unsupported()

                    ChatMessage(
                        giftWrapPayloadId = null,
                        messageType = TYPE_GROUP_POST_SIGNED,
                        marmotGroupEventId = marmotGroupEventId,
                        marmotInnerEventId = marmotInnerEventId,
                        senderPublicKey = senderPublicKey,
                        isUserMessage = isUserMessage,
                        chatRoomId = groupId,
                        createdAt = createdAt,
                        content = "The group posted in its own name"
                    )
                }

                // One of the group's relay lists (docs/group-nostr-profile-and-posts.md,
                // D1), signed by the room's own key and verified as a post is, so no
                // member can put a list in the group's mouth. Read off the filed
                // `GroupSignedEvent` by `GroupRelayList`; this is only the line. A
                // member's own relay list is identity plumbing nobody sends into a
                // room on purpose, and is neither a line nor a raw-JSON bubble.
                // The Messages list (10050) is the inbox's, and its arm is above.
                AdvertisedRelayListEvent.KIND,
                SearchRelayListEvent.KIND,
                BlockedRelayListEvent.KIND -> {
                    if (!event.pubKey.equals(groupId, ignoreCase = true)) return null
                    if (!GroupSignedEvent.fromEvent(event, chatRoomId = groupId).verifies()) return null
                    val set = GroupRelaySet.ofKind(event.kind) ?: return null

                    ChatMessage(
                        giftWrapPayloadId = null,
                        messageType = TYPE_GROUP_RELAYS_SIGNED,
                        marmotGroupEventId = marmotGroupEventId,
                        marmotInnerEventId = marmotInnerEventId,
                        senderPublicKey = senderPublicKey,
                        isUserMessage = isUserMessage,
                        chatRoomId = groupId,
                        createdAt = createdAt,
                        content = "The group signed its ${set.name.lowercase()} relay list"
                    )
                }

                // v2's two non-chat kinds. A kind:1210 that arrives is one member's
                // assertion about what the group's state became, and this device
                // derives that for itself from the commit it applied (see
                // [TYPE_MEMBER_ADDED]); a kind:1009 is an edit the app does not
                // apply. Neither is a line, and neither is a raw-JSON bubble from
                // a White Noise member. Every other unknown kind keeps the bubble,
                // which is the only trace an unrecognised payload leaves.
                MarmotAppEvent.KIND_SYSTEM, MarmotAppEvent.KIND_EDIT -> null

                // A member's delivery receipt. It is evidence, recorded by DeliveryEvidence,
                // and never a line (docs/delivery-receipts.md, R7).
                mobi.giza.compose.nostr.DeliveryReceipt.KIND -> null

                // A member saying they joined or left the group's call (docs/p2p-group-calls.md,
                // Phase 7): recorded for the room's "call in progress", never a line. Only one the
                // group delivered, in the name of the member who sent it.
                mobi.giza.compose.nostr.call.CallPresence.KIND -> {
                    if (marmotGroupEventId != null && event.pubKey.equals(authenticatedSender, ignoreCase = true)) {
                        mobi.giza.compose.nostr.call.CallPresence.parse(event.tags)?.let { notice ->
                            mobi.giza.compose.calls.CallPresenceStore.shared.record(groupId, authenticatedSender, notice, event.createdAt)
                        }
                    }
                    null
                }

                // A member's reaction to a message, and NIP-09 reaction retractions.
                // DeliveryEvidence has already recorded the reaction citation before this runs.
                com.vitorpamplona.quartz.nip25Reactions.ReactionEvent.KIND -> {
                    mobi.giza.compose.managers.ChatReactionManager.recordInboundReaction(
                        database = database,
                        chatRoomId = groupId,
                        eventId = event.id,
                        reactorPublicKey = authenticatedSender,
                        tags = event.tags,
                        content = event.content,
                        createdAt = createdAt,
                        expiresAt = null,
                    )
                    null
                }

                com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent.KIND -> {
                    mobi.giza.compose.managers.ChatReactionManager.applyInboundDeletion(
                        database = database,
                        chatRoomId = groupId,
                        senderPublicKey = authenticatedSender,
                        tags = event.tags,
                    )
                    null
                }

                // A confederation event the group signed. Its lines are written from the
                // confederation's own table, which hears the same events from relays as
                // well as from a session here, so this arm writes nothing rather than a
                // raw-JSON bubble (docs/confederation.md, Phase 5).
                in ConfederationKinds.ALL -> null
                // A profile change's voucher, signed beside its seals: carried into the
                // confederation's room, and never a line (docs/confederation-profile.md, D5).
                ConfederationKinds.VOUCHER -> null

                // Bennu's wallets, which a Bennu member can bring into a room this
                // device shares. What announces one is a line saying Giza takes no part;
                // everything else -- the wallet's protocol and its traffic -- is none,
                // rather than the raw-JSON bubble an unknown kind gets. Kinds with arms
                // of their own above are still read by them until those arms go
                // (docs/giza-wallet-removal.md, Phases 1-4).
                in RetiredKinds.WALLET, in RetiredKinds.GROUP_LIGHTNING ->
                    if (event.kind in RetiredKinds.ANNOUNCEMENTS) {
                        ChatMessage(
                            giftWrapPayloadId = null,
                            messageType = TYPE_WALLET_NOT_TAKEN_PART_IN,
                            marmotGroupEventId = marmotGroupEventId,
                            marmotInnerEventId = marmotInnerEventId,
                            senderPublicKey = senderPublicKey,
                            isUserMessage = isUserMessage,
                            chatRoomId = groupId,
                            createdAt = createdAt,
                            content = "The group signed a wallet into being. This app doesn't take part in wallets"
                        )
                    } else null

                else -> unsupported()
            }
        }
    }
}