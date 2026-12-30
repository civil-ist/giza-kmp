package mobi.giza.compose.ui.platform

import mobi.giza.compose.PresentationServices
import mobi.giza.compose.calls.CallStrings
import mobi.giza.compose.nostr.media.ImageHints
import mobi.giza.compose.notifications.NotificationChannelNames
import mobi.giza.compose.notifications.NotificationStrings
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.action_mark_read
import mobi.giza.compose.resources.call_answer
import mobi.giza.compose.resources.call_channel
import mobi.giza.compose.resources.call_decline
import mobi.giza.compose.resources.call_hang_up
import mobi.giza.compose.resources.call_incoming
import mobi.giza.compose.resources.call_incoming_group
import mobi.giza.compose.resources.call_join
import mobi.giza.compose.resources.call_ongoing
import mobi.giza.compose.resources.call_ongoing_group
import mobi.giza.compose.resources.stay_connected_channel
import mobi.giza.compose.resources.stay_connected_notification
import mobi.giza.compose.resources.action_reply
import mobi.giza.compose.resources.action_reply_hint
import mobi.giza.compose.resources.notification_channel_group_activity
import mobi.giza.compose.resources.notification_channel_group_activity_description
import mobi.giza.compose.resources.notification_channel_messages
import mobi.giza.compose.resources.notification_channel_messages_description
import mobi.giza.compose.resources.notification_channel_needs_you
import mobi.giza.compose.resources.notification_channel_needs_you_description
import mobi.giza.compose.resources.notification_more
import mobi.giza.compose.resources.notification_new_message
import mobi.giza.compose.resources.notification_note_to_self
import mobi.giza.compose.resources.notification_someone
import mobi.giza.compose.resources.notification_you
import mobi.giza.compose.resources.voice_message_preview
import org.jetbrains.compose.resources.getString

/**
 * The engine's [PresentationServices] from Compose: the string catalogue for the words, and
 * Compose's image decoder for the pictures (docs/giza-library.md, Phase 2).
 */
object ComposePresentationServices : PresentationServices {

    override suspend fun notificationStrings(): NotificationStrings {
        val more = getString(Res.string.notification_more)
        val voice = getString(Res.string.voice_message_preview)
        return NotificationStrings(
            newMessage = getString(Res.string.notification_new_message),
            noteToSelf = getString(Res.string.notification_note_to_self),
            unknownSender = getString(Res.string.notification_someone),
            moreMessages = { count -> more.replace("%1\$d", count.toString()) },
            voiceMessage = { duration -> voice.replace("%1\$s", duration) },
        )
    }

    override suspend fun notificationChannelNames(): NotificationChannelNames = NotificationChannelNames(
        messages = getString(Res.string.notification_channel_messages),
        messagesDescription = getString(Res.string.notification_channel_messages_description),
        needsYou = getString(Res.string.notification_channel_needs_you),
        needsYouDescription = getString(Res.string.notification_channel_needs_you_description),
        groupActivity = getString(Res.string.notification_channel_group_activity),
        groupActivityDescription = getString(Res.string.notification_channel_group_activity_description),
        you = getString(Res.string.notification_you),
        newMessage = getString(Res.string.notification_new_message),
        markRead = getString(Res.string.action_mark_read),
        reply = getString(Res.string.action_reply),
        replyHint = getString(Res.string.action_reply_hint),
    )

    override suspend fun describeImage(bytes: ByteArray, mediaType: String): ImageHints? =
        ImageHintsOf.of(bytes, mediaType)

    override suspend fun stayConnectedStrings(): Pair<String, String> =
        getString(Res.string.stay_connected_channel) to getString(Res.string.stay_connected_notification)

    override suspend fun callStrings(): CallStrings = CallStrings(
        channelName = getString(Res.string.call_channel),
        incoming = getString(Res.string.call_incoming),
        ongoing = getString(Res.string.call_ongoing),
        answer = getString(Res.string.call_answer),
        decline = getString(Res.string.call_decline),
        hangUp = getString(Res.string.call_hang_up),
        incomingGroup = getString(Res.string.call_incoming_group),
        ongoingGroup = getString(Res.string.call_ongoing_group),
        join = getString(Res.string.call_join),
    )
}
