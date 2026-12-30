package mobi.giza.compose.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import mobi.giza.compose.PlatformContext

actual fun platformNotifier(platformContext: PlatformContext): PlatformNotifier =
    AndroidNotifier(platformContext)

/**
 * Android's half of Phase 6: a channel per category, a `MessagingStyle` per room and category,
 * tagged with the notification's key so a newer post replaces the older one, and a lock-screen
 * version that names neither the room nor what was said (D9).
 */
class AndroidNotifier(private val platformContext: PlatformContext) : PlatformNotifier {
    private val context: Context = platformContext.applicationContext

    private val manager = NotificationManagerCompat.from(context)

    @Volatile
    private var names: NotificationChannelNames? = null

    override suspend fun prepare(names: NotificationChannelNames) {
        this.names = names
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val system = context.getSystemService(NotificationManager::class.java) ?: return
        system.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_MESSAGES, names.messages, NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = names.messagesDescription },
                NotificationChannel(CHANNEL_NEEDS_YOU, names.needsYou, NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = names.needsYouDescription },
                NotificationChannel(CHANNEL_GROUP_ACTIVITY, names.groupActivity, NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = names.groupActivityDescription },
            )
        )
    }

    override fun canPost(): Boolean = canPost(context)

    override fun post(notification: RoomNotification) {
        if (!canPost()) return
        val names = names ?: return

        val me = Person.Builder().setName(names.you).setKey(notification.userPublicKey).build()
        val style = NotificationCompat.MessagingStyle(me)
            .setConversationTitle(notification.title)
            .setGroupConversation(true)
        notification.lines.forEach { line ->
            val sender = line.senderName?.let { Person.Builder().setName(it).setKey(line.senderPublicKey).build() }
            style.addMessage(line.text, line.at.toEpochMilliseconds(), sender)
        }

        val locked = NotificationCompat.Builder(context, channelOf(notification.category))
            .setSmallIcon(platformContext.notificationIcon)
            .setContentTitle(platformContext.appLabel)
            .setContentText(names.newMessage)
            .build()

        val built = NotificationCompat.Builder(context, channelOf(notification.category))
            .setSmallIcon(platformContext.notificationIcon)
            .setStyle(style)
            .setContentTitle(notification.title)
            .setContentText(notification.lines.lastOrNull()?.text)
            .setNumber(notification.total)
            .setWhen(notification.lines.lastOrNull()?.at?.toEpochMilliseconds() ?: System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(
                if (notification.category == NotificationCategory.Messages) NotificationCompat.CATEGORY_MESSAGE
                else NotificationCompat.CATEGORY_REMINDER
            )
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(locked)
            .setOnlyAlertOnce(false)
            .setAutoCancel(true)
            .setContentIntent(openRoom(notification))
            .apply {
                // Only what somebody said can be answered or set aside from here. An approval is
                // opened, never decided in the shade. Phase 13.
                if (notification.category == NotificationCategory.Messages) {
                    addAction(markReadAction(notification, names))
                    addAction(replyAction(notification, names))
                }
            }
            .build()

        try {
            manager.notify(notification.key, NOTIFICATION_ID, built)
        } catch (denied: SecurityException) {
            // The permission was taken away between canPost and here. Nothing to do but not crash.
        }
    }

    override fun cancel(key: String) {
        manager.cancel(key, NOTIFICATION_ID)
    }

    /**
     * What a tap on [notification] starts. A pending intent is matched on everything but its extras
     * and its request code is only a hash -- "Aa|Messages" and "BB|Messages" share one -- so the key
     * goes in the data as well, or one room's tap could be handed another room's id and identity.
     */
    internal fun openRoom(notification: RoomNotification): PendingIntent {
        val intent = platformContext.launchIntent()
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .setData(dataOf(notification.key))
            .putExtra(NotificationTaps.EXTRA_USER_PUBLIC_KEY, notification.userPublicKey)
            .putExtra(NotificationTaps.EXTRA_CHAT_ROOM_ID, notification.chatRoomId)
        return PendingIntent.getActivity(
            context,
            notification.key.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun actionIntent(action: String, notification: RoomNotification): Intent =
        Intent(context, NotificationActionReceiver::class.java)
            .setAction(action)
            .setData(dataOf(notification.key))
            .putExtra(NotificationTaps.EXTRA_USER_PUBLIC_KEY, notification.userPublicKey)
            .putExtra(NotificationTaps.EXTRA_CHAT_ROOM_ID, notification.chatRoomId)
            .putExtra(NotificationActions.EXTRA_KEY, notification.key)

    /** The mark-read action's intent, kept apart from another room's as [openRoom]'s is. */
    internal fun markReadIntent(notification: RoomNotification): PendingIntent = PendingIntent.getBroadcast(
        context,
        (notification.key + NotificationActions.ACTION_MARK_READ).hashCode(),
        actionIntent(NotificationActions.ACTION_MARK_READ, notification),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The reply action's intent, mutable: the system writes the typed text into it. */
    internal fun replyIntent(notification: RoomNotification): PendingIntent = PendingIntent.getBroadcast(
        context,
        (notification.key + NotificationActions.ACTION_REPLY).hashCode(),
        actionIntent(NotificationActions.ACTION_REPLY, notification),
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun markReadAction(notification: RoomNotification, names: NotificationChannelNames): NotificationCompat.Action {
        val pending = markReadIntent(notification)
        return NotificationCompat.Action.Builder(0, names.markRead, pending)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
    }

    private fun replyAction(notification: RoomNotification, names: NotificationChannelNames): NotificationCompat.Action {
        val pending = replyIntent(notification)
        val input = RemoteInput.Builder(NotificationActions.REPLY_INPUT).setLabel(names.replyHint).build()
        return NotificationCompat.Action.Builder(0, names.reply, pending)
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    private fun dataOf(key: String): Uri = Uri.fromParts(DATA_SCHEME, key, null)

    private fun channelOf(category: NotificationCategory) = when (category) {
        NotificationCategory.Messages -> CHANNEL_MESSAGES
        NotificationCategory.NeedsYou -> CHANNEL_NEEDS_YOU
        NotificationCategory.GroupActivity -> CHANNEL_GROUP_ACTIVITY
    }

    companion object {
        /** Whether [context]'s app may post notifications now: switched on, and permitted on 13+. */
        fun canPost(context: Context): Boolean {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        }

        const val CHANNEL_MESSAGES = "messages"
        const val CHANNEL_NEEDS_YOU = "needs_you"
        const val CHANNEL_GROUP_ACTIVITY = "group_activity"

        /** One id for all: the key is the tag, and a tag and id together name a notification. */
        private const val NOTIFICATION_ID = 1

        /** Names a notification's intents apart; nothing resolves it, so no activity is offered it. */
        private const val DATA_SCHEME = "giza-notification"
    }
}
