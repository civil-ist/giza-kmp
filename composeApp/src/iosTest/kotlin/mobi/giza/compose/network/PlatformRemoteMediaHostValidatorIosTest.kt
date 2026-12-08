package mobi.giza.compose.network

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformRemoteMediaHostValidatorIosTest {
    @Test
    fun remoteMediaHostResolutionFailsClosedWithoutPinnedTransport() {
        assertFalse(platformClientPinsValidatedDns())
        assertTrue(resolvePublicRemoteMediaIps("example.com").isEmpty())
    }

    @Test
    fun refreshPlatformNat64PrefixesIfStaleCompletesWithoutError() = runTest {
        refreshPlatformNat64PrefixesIfStale(force = true)
    }
}
