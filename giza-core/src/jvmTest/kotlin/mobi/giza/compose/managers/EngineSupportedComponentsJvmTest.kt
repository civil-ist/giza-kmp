package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.repository.DatabaseMarmotRepository

/**
 * An engine advertises the components it is built with, not a build-wide constant: its
 * KeyPackages, its own-leaf refresh and its founding requirement all read
 * [MarmotEngine.ordinarySupportedComponents]. A relaunch with a longer list is how a build that
 * gained a component behaves, and is what MDK's `set_account_devices_support` does to a client.
 */
class EngineSupportedComponentsJvmTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = TestHost.keyPackageClientName)

    private val withoutAccountDevices = GIZA_ORDINARY_SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1

    @Volatile
    private var supported: List<Int> = withoutAccountDevices

    init {
        db.prepareMarmotEngineForIdentity(identityToken = Any()) { database ->
            MarmotEngine(database, ordinarySupportedComponents = supported).also {
                // The test drives the refresh; the background pump must not race it.
                it.leafCapabilityRefreshBaseDelayMsForTest = Long.MAX_VALUE / 4
            }
        }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { db.marmotEngine.awaitDrained() }
        scope.cancel()
        db.close()
    }

    @Test
    fun anEngineWithoutAccountDevicesNeitherAdvertisesNorRefreshesItUntilRelaunchedWithIt() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "User")
        MarmotStandIn.seedProfile(db, peer.hex, "Peer")
        assertEquals(withoutAccountDevices, db.marmotEngine.ordinarySupportedComponents)

        val routingId = peer.createGroup("Plain", "Plain room.")
        peer.inviteApp(db, marmotRepo, user, routingId)

        // The KeyPackage the app published is the engine's, not the build's.
        val bundle = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).single()
        val advertised = AccountDevicesV1.advertised(
            KeyPackageUtils.decodeKeyPackage(bundle.tlsEncodedMarmotKeyPackage).leafNode.extensions,
        )
        assertFalse(AppComponentIds.ACCOUNT_DEVICES_V1 in advertised)
        assertTrue(NotaryEngine.hasRequiredOrdinaryComponents(bundle.tlsEncodedMarmotKeyPackage, withoutAccountDevices))
        assertFalse(NotaryEngine.hasRequiredOrdinaryComponents(bundle.tlsEncodedMarmotKeyPackage, GIZA_ORDINARY_SUPPORTED_COMPONENTS))

        // Nothing is missing from the leaf by this engine's measure, so nothing is refreshed.
        assertTrue(db.marmotEngine.groupManager.ownLeafMissingComponents(routingId).isEmpty())
        assertEquals(0, db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex).refreshedCount)

        // The same database, relaunched as a build that supports 0x800d.
        supported = GIZA_ORDINARY_SUPPORTED_COMPONENTS
        db.relaunchMarmotEngine()
        assertEquals(GIZA_ORDINARY_SUPPORTED_COMPONENTS, db.marmotEngine.ordinarySupportedComponents)
        db.marmotEngine.ensureRestored()
        assertEquals(setOf(AppComponentIds.ACCOUNT_DEVICES_V1), db.marmotEngine.groupManager.ownLeafMissingComponents(routingId))
        assertEquals(1, db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex).refreshedCount)
    }
}
