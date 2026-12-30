package mobi.giza.compose.notifications

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import mobi.giza.compose.PlatformContext
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A room's notification has its own tap, mark-read and reply intents. "Aa" and "BB" hash alike, so
 * with only a request code to tell them apart the second room's post would update the first's
 * extras, and tapping one would open the other room for the other identity.
 */
@RunWith(AndroidJUnit4::class)
class RoomNotificationIntentDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val notifier = AndroidNotifier(PlatformContext(context, android.R.drawable.ic_dialog_info))

    private fun room(chatRoomId: String, owner: String) = RoomNotification(
        userPublicKey = owner,
        chatRoomId = chatRoomId,
        category = NotificationCategory.Messages,
        title = "Title",
        lines = emptyList(),
        total = 1,
        profileName = null,
    )

    @Test
    fun rooms_whose_keys_hash_alike_keep_their_own_intents() {
        val a = room("Aa", "aa".repeat(32))
        val b = room("BB", "bb".repeat(32))
        assertEquals(a.key.hashCode(), b.key.hashCode())

        val pending = listOf(
            notifier.openRoom(a), notifier.openRoom(b),
            notifier.markReadIntent(a), notifier.markReadIntent(b),
            notifier.replyIntent(a), notifier.replyIntent(b),
        )
        try {
            assertNotEquals(pending[0], pending[1])
            assertNotEquals(pending[2], pending[3])
            assertNotEquals(pending[4], pending[5])
            // The same room again is the same token, updated in place.
            assertEquals(pending[0], notifier.openRoom(a.copy(title = "Newer")))
        } finally {
            pending.forEach { it.cancel() }
        }
    }
}
