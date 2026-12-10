package mobi.giza.compose.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives [MlsDeviceControl] on the Android device: secp256k1 natives, the marmot engine and
 * the TLS codec all run on the actual phone rather than the host JVM.
 */
@RunWith(AndroidJUnit4::class)
class AndroidMlsDeviceRoundTripTest {

    @Test
    fun controlSurfaceDrivesRealMlsRoundTrip() = runBlocking {
        val control = MlsDeviceControl()
        control.createGroup("android-device")
        control.addPeer()

        val before = control.state()
        assertTrue(before.epoch >= 1, "adding a member must advance the epoch")
        assertEquals(2, before.members)
        assertTrue(before.roomId.length == 64 && before.routingId.length == 64)

        control.sendFromOwner("hello from the android device")
        assertEquals(listOf("hello from the android device"), control.peerInbox())

        assertEquals(
            "hello back from the android device",
            control.sendFromPeer("hello back from the android device"),
        )
        assertTrue(before.epoch == control.state().epoch, "chat must not advance the epoch")
    }
}
