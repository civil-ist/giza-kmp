package mobi.giza.compose.notifications

import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatMessage.Companion as Line

/** What kind of notification a line is, which decides its channel and its switch. D7. */
enum class NotificationCategory {
    /** What somebody said to you. */
    Messages,

    /** A decision this device is waiting on. */
    NeedsYou,

    /** Something that happened to a group you are in. */
    GroupActivity,
}

/**
 * Which lines notify, and as what. docs/notifications-and-background-sync.md, D7.
 *
 * Every `TYPE_` on [ChatMessage] is in exactly one of the four sets below, and
 * `NotificationClassifierTest` fails on one that is in none: a new transcript line has to decide
 * whether it notifies when it is added, not after somebody complains that it did, or did not.
 * A type nobody declared -- a literal written somewhere without a constant -- is silent.
 */
object NotificationClassifier {

    val MESSAGES: Set<String> = setOf(Line.TYPE_MESSAGE, Line.TYPE_DIRECT_MESSAGE)

    /**
     * Addressed to the reader, and written by the reader's own device: these lines carry
     * `isUserMessage = true` (`ChillDkgRitualManager.announce` and its siblings set it from the
     * session's own key), so unlike the other two categories they are not dropped for being ours.
     */
    val NEEDS_YOU: Set<String> = setOf(
        Line.TYPE_DKG_APPROVAL_NEEDED_HOST_KEY,
        Line.TYPE_DKG_APPROVAL_NEEDED_ROUND_1,
        Line.TYPE_DKG_APPROVAL_NEEDED_ROUND_2,
        Line.TYPE_DKG_APPROVAL_NEEDED_LEGACY,
        Line.TYPE_SHARE_REFRESH_APPROVAL_NEEDED,
        Line.TYPE_STORED_SECRET_RECOVERY_APPROVAL_NEEDED,
        Line.TYPE_SHARE_REPAIR_APPROVAL_NEEDED,
        Line.TYPE_FROST_APPROVAL_NEEDED,
        Line.TYPE_AGENT_APPROVAL,
    )

    /** The end of something, or a change in who is in the group. Not the steps in between. */
    val GROUP_ACTIVITY: Set<String> = setOf(
        Line.TYPE_DKG_COMPLETE,
        Line.TYPE_DKG_FAILED,
        Line.TYPE_SHARE_REFRESH_COMPLETE,
        Line.TYPE_SHARE_REFRESH_FAILED,
        Line.TYPE_SHARE_REPAIRED,
        Line.TYPE_SHARE_REPAIR_FAILED,
        Line.TYPE_STORED_SECRET_HELD,
        Line.TYPE_STORED_SECRET_FAILED,
        Line.TYPE_STORED_SECRET_RETIRED,
        Line.TYPE_STORED_SECRET_RECOVERED,
        Line.TYPE_FROST_COMPLETE,
        Line.TYPE_FROST_FAILED,
        Line.TYPE_SUBGROUP_CERTIFIED,
        Line.TYPE_CONFEDERATION_PROPOSED,
        Line.TYPE_CONFEDERATION_ACCEPTED,
        Line.TYPE_CONFEDERATION_REJECTED,
        Line.TYPE_CONFEDERATION_FORMED,
        // Another group asking this one about the confederation's profile, and the profile it ends in.
        Line.TYPE_CONFEDERATION_PROFILE_PROPOSED,
        Line.TYPE_CONFEDERATION_PROFILE_PUBLISHED,
        Line.TYPE_INBOX_KEY_COMPLETE,
        Line.TYPE_MEMBER_ADDED,
        Line.TYPE_MEMBER_LEFT,
        Line.TYPE_GROUP_DISBANDED,
        Line.TYPE_ADMIN_ADDED,
        Line.TYPE_ADMIN_REMOVED,
    )

    /** Steps, protocol, history and refusals: the transcript, not news. */
    val SILENT: Set<String> = setOf(
        Line.TYPE_DKG_STARTED,
        Line.TYPE_DKG_HOST_KEY,
        Line.TYPE_DKG_ROUND_1,
        Line.TYPE_DKG_COORDINATOR_ROUND_1,
        Line.TYPE_DKG_ROUND_2,
        Line.TYPE_DKG_CERTIFICATE,
        Line.TYPE_SHARE_REFRESH_STARTED,
        Line.TYPE_SHARE_REFRESH_DEALT,
        Line.TYPE_SHARE_REFRESH_CONFIRMED,
        Line.TYPE_SHARE_REFRESH_TOOK_PART,
        Line.TYPE_SHARE_REPAIR_REQUESTED,
        Line.TYPE_STORED_SECRET_DEALT,
        Line.TYPE_STORED_SECRET_RECOVERY_REQUESTED,
        Line.TYPE_FROST_STARTED,
        Line.TYPE_FROST_NONCE,
        Line.TYPE_FROST_SIGNER_SET,
        Line.TYPE_FROST_PARTIAL_SIGNATURE,
        Line.TYPE_FROST_SIGNATURE,
        Line.TYPE_FROST_DECLINED,
        Line.TYPE_FROST_RESENT,
        Line.TYPE_CHRONICLE_REQUESTED,
        Line.TYPE_CHRONICLE_SENT,
        Line.TYPE_CHRONICLE_RECEIVED,
        Line.TYPE_WALLET_NOT_TAKEN_PART_IN,
        // The two legacy group-statement types are private to ChatMessage, kept only so old rows
        // still read; named here by value. The reflection in the test sees them all the same.
        "groupSchemaSigned",
        "groupEntryCurated",
        Line.TYPE_GROUP_PROFILE_SIGNED,
        Line.TYPE_GROUP_POST_SIGNED,
        Line.TYPE_GROUP_HOST_SIGNED,
        // A member's own event of a host's kind, in the host's words: the transcript, as the host line beside it.
        Line.TYPE_HOST_RECEIVED,
        Line.TYPE_GROUP_RELAYS_SIGNED,
        Line.TYPE_CONFEDERATION_WITHDRAWN,
        Line.TYPE_CONFEDERATION_CEREMONY_STARTED,
        Line.TYPE_CONFEDERATION_CEREMONY_COMPLETE,
        Line.TYPE_CONFEDERATION_CEREMONY_FAILED,
        Line.TYPE_CONFEDERATION_SIGNING_PROPOSED,
        // No longer written: nobody is asked what the groups decide (docs/confederation-proposals.md).
        Line.TYPE_CONFEDERATION_SIGNING_ASKED,
        Line.TYPE_CONFEDERATION_SIGNING_FAILED,
        Line.TYPE_CONFEDERATION_PROFILE_ENDORSED,
        Line.TYPE_CONFEDERATION_PROFILE_OBJECTED,
        Line.TYPE_INBOX_KEY_STARTED,
        Line.TYPE_INBOX_KEY_FAILED,
        Line.TYPE_INBOX_ANNOUNCED,
        Line.TYPE_INBOX_RELAYS_ANNOUNCED,
        Line.TYPE_INBOX_FORGOTTEN,
        // The same housekeeping for the group's direct messages (docs/group-threshold-ecdh.md, D14).
        Line.TYPE_GROUP_DM_FORGOTTEN,
        // A call's line, written when it ends: the ringing was the notification.
        Line.TYPE_VOICE_CALL,
        Line.TYPE_MEMBER_INVITED,
        Line.TYPE_MEMBER_INVITE_SENT,
        // A refusal: written into the holder's room for the record, about an invite it did not send.
        Line.TYPE_WELCOME_REFUSED_OTHER_PROFILE,
        Line.TYPE_MEMBER_INVITE_FAILED,
        Line.TYPE_ADMIN_OFFERED,
        Line.TYPE_CHANGE_NOT_APPLIED,
        Line.TYPE_CHANGE_REJECTED,
        Line.TYPE_FOUNDING_ADMINS_MISSING,
        Line.TYPE_UNDECRYPTABLE_OUTER_LAYER,
        Line.TYPE_PENDING_COMMIT,
        Line.TYPE_AGENT_LIFECYCLE,
        Line.TYPE_AGENT_PROGRESS,
        Line.TYPE_AGENT_WARNING,
        Line.TYPE_AGENT_APPROVAL_REPLY,
    )

    /** [line]'s category, or null for a line that never notifies. */
    fun categoryOf(line: ChatMessage): NotificationCategory? = when (line.messageType) {
        in NEEDS_YOU -> NotificationCategory.NeedsYou
        in MESSAGES -> NotificationCategory.Messages.takeUnless { line.isUserMessage }
        in GROUP_ACTIVITY -> NotificationCategory.GroupActivity.takeUnless { line.isUserMessage }
        else -> null
    }
}
