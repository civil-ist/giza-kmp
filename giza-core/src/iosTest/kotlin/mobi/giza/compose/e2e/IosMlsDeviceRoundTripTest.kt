package mobi.giza.compose.e2e

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The iOS twin of [AndroidMlsDeviceRoundTripTest]: the same [MlsDeviceControl] against the
 * Darwin crypto actuals and the TLS codec on the iOS runtime.
 */
class IosMlsDeviceRoundTripTest {

    @Test
    fun controlSurfaceDrivesRealMlsRoundTrip() = runBlocking {
        val control = MlsDeviceControl()
        control.createGroup("ios-device")
        control.addPeer()

        val before = control.state()
        assertTrue(before.epoch >= 1, "adding a member must advance the epoch")
        assertEquals(2, before.members)

        control.sendFromOwner("hello from the ios device")
        assertEquals(listOf("hello from the ios device"), control.peerInbox())

        assertEquals(
            "hello back from the ios device",
            control.sendFromPeer("hello back from the ios device"),
        )
        assertTrue(before.epoch == control.state().epoch, "chat must not advance the epoch")
    }
}
