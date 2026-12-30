package mobi.giza.compose.notifications

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlin.time.Clock
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.extension.HostReminder
import mobi.giza.compose.extension.HostReminders
import mobi.giza.compose.extension.ReminderChannelNames
import mobi.giza.compose.extension.nextOccurrence
import org.json.JSONArray
import org.json.JSONObject

actual fun platformReminderScheduler(platformContext: PlatformContext): ReminderScheduler =
    AndroidReminderScheduler(platformContext.applicationContext, platformContext.notificationIcon)

/**
 * Android's reminders: one inexact alarm per reminder for its next occurrence, which posts it and
 * sets the one after. Inexact, so no exact-alarm permission; allowed while idle, so Doze delays it
 * by minutes rather than hours. The schedule is kept in the app's own preferences, because an alarm
 * fires, a phone reboots and a time zone changes while nothing of the host is running to ask.
 *
 * They post on a channel of their own ([HostReminders.CHANNEL_ID]), which the person can turn off.
 */
class AndroidReminderScheduler(
    private val context: Context,
    private val notificationIcon: Int,
) : ReminderScheduler {
    override suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>) {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(HostReminders.CHANNEL_ID, channel.name, NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = channel.description }
        )
        val store = ReminderStore(context)
        val wanted = reminders.map { it.key }.toSet()
        store.load().filter { it.key !in wanted }.forEach { gone -> ReminderAlarms.cancel(context, gone.key) }
        val icon = runCatching {
            context.resources.getResourceTypeName(notificationIcon) + "/" + context.resources.getResourceEntryName(notificationIcon)
        }.getOrNull()
        store.save(reminders, iconName = icon)
        reminders.forEach { ReminderAlarms.setNext(context, it) }
    }
}

/** The alarms behind [AndroidReminderScheduler], and what one does when it goes off. */
internal object ReminderAlarms {
    const val ACTION_FIRE = "mobi.giza.reminder.FIRE"
    const val EXTRA_KEY = "mobi.giza.reminder.key"

    /** One tag for reminders, apart from the rooms', so a key can never replace a room's notification. */
    private const val NOTIFICATION_ID = 2

    fun setNext(context: Context, reminder: HostReminder, clock: Clock = Clock.System) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val at = nextOccurrence(reminder.time, clock.now(), TimeZone.currentSystemDefault())
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilliseconds(), fireIntent(context, reminder.key))
    }

    fun cancel(context: Context, key: String) {
        context.getSystemService(AlarmManager::class.java)?.cancel(fireIntent(context, key))
        NotificationManagerCompat.from(context).cancel(tagOf(key), NOTIFICATION_ID)
    }

    /** Sets every stored reminder again: after a reboot, a change of clock or zone, an update. */
    fun restore(context: Context) {
        ReminderStore(context).load().forEach { setNext(context, it) }
    }

    /** Posts [key]'s reminder, if it is still declared, and sets its next occurrence. */
    fun fire(context: Context, key: String) {
        val store = ReminderStore(context)
        val reminder = store.load().firstOrNull { it.key == key } ?: return
        setNext(context, reminder)
        if (!AndroidNotifier.canPost(context)) return

        val open = openPendingIntent(context, reminder)
        val notification = NotificationCompat.Builder(context, HostReminders.CHANNEL_ID)
            .setSmallIcon(store.icon())
            .setContentTitle(reminder.title)
            .setContentText(reminder.text)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(tagOf(key), NOTIFICATION_ID, notification)
        } catch (denied: SecurityException) {
            // The permission went between canPost and here.
        }
    }

    private fun tagOf(key: String) = "reminder:$key"

    /**
     * What a tap on [reminder] starts. A pending intent is matched on everything but its extras and
     * its request code is only a hash -- "Aa" and "BB" share one -- so the key goes in the data as
     * well, or one reminder's tap could be handed another's route and identity.
     */
    fun openPendingIntent(context: Context, reminder: HostReminder): PendingIntent = PendingIntent.getActivity(
        context,
        tagOf(reminder.key).hashCode(),
        openIntent(context, reminder),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openIntent(context: Context, reminder: HostReminder): Intent =
        launchIntent(context)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .setData(dataOf(reminder.key))
            .putExtra(NotificationTaps.EXTRA_USER_PUBLIC_KEY, reminder.userPublicKey)
            .putExtra(NotificationTaps.EXTRA_HOST_ROUTE, reminder.routeKey)

    private fun dataOf(key: String): Uri = Uri.fromParts(DATA_SCHEME, key, null)

    private const val DATA_SCHEME = "giza-reminder"

    private fun fireIntent(context: Context, key: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        tagOf(key).hashCode(),
        Intent(context, ReminderAlarmReceiver::class.java).setAction(ACTION_FIRE).putExtra(EXTRA_KEY, key)
            // The key is in the data too, so two reminders' intents never compare equal.
            .setData(dataOf(key)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun launchIntent(context: Context): Intent =
        context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(context.packageName)
}

/** What is scheduled, in the app's own preferences: fixed words from the host, never a person's. */
private class ReminderStore(private val context: Context) {
    private val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(): List<HostReminder> = runCatching {
        val array = JSONArray(preferences.getString(KEY_REMINDERS, null) ?: return emptyList())
        (0 until array.length()).mapNotNull { index ->
            val stored = array.getJSONObject(index)
            runCatching {
                HostReminder(
                    key = stored.getString("key"),
                    userPublicKey = stored.getString("userPublicKey"),
                    time = LocalTime.fromSecondOfDay(stored.getInt("secondOfDay")),
                    title = stored.getString("title"),
                    text = stored.getString("text"),
                    routeKey = stored.getString("routeKey"),
                )
            }.getOrNull()
        }
    }.getOrDefault(emptyList())

    fun save(reminders: List<HostReminder>, iconName: String?) {
        val array = JSONArray()
        reminders.forEach { reminder ->
            array.put(
                JSONObject()
                    .put("key", reminder.key)
                    .put("userPublicKey", reminder.userPublicKey)
                    .put("secondOfDay", reminder.time.toSecondOfDay())
                    .put("title", reminder.title)
                    .put("text", reminder.text)
                    .put("routeKey", reminder.routeKey)
            )
        }
        preferences.edit().putString(KEY_REMINDERS, array.toString()).putString(KEY_ICON, iconName).apply()
    }

    /**
     * The host's status-bar icon, kept by name: an id can change with an update, and an alarm can
     * go off after an update before the host has run to say the new one.
     */
    @SuppressLint("DiscouragedApi")
    fun icon(): Int {
        // Kept as "type/name" -- a drawable or a mipmap -- which getIdentifier reads as it is.
        val name = preferences.getString(KEY_ICON, null)
        val id = name?.let { context.resources.getIdentifier(it, null, context.packageName) } ?: 0
        return if (id != 0) id else context.applicationInfo.icon
    }

    companion object {
        const val FILE = "mobi.giza.host_reminders"
        const val KEY_REMINDERS = "reminders"
        const val KEY_ICON = "icon"
    }
}

/** A reminder's alarm going off. Not exported: only this app's own alarms reach it. */
class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ReminderAlarms.ACTION_FIRE) return
        val key = intent.getStringExtra(ReminderAlarms.EXTRA_KEY) ?: return
        ReminderAlarms.fire(context, key)
    }
}

/**
 * Sets the reminders again when the system forgets alarms or moves the clock under them. Exported,
 * since the system sends these; each is a protected broadcast, and anything else is ignored.
 */
class ReminderRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in RESTORE_ON) return
        ReminderAlarms.restore(context)
    }

    private companion object {
        val RESTORE_ON = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
        )
    }
}
