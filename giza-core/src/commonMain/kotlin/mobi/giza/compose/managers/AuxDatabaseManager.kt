package mobi.giza.compose.managers

import mobi.giza.compose.HostLegacyNames
import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.security.DatabaseSecretKeySource

class AuxDatabaseManager(
    gizaGlobal: mobi.giza.compose.GizaGlobal,
    /** The marker owners the host's earlier releases used in `aux.db` (`GizaHost.legacyNames`). */
    private val legacyNames: HostLegacyNames = HostLegacyNames.NONE,
) {
    val auxDatabase by lazy {
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(gizaGlobal.platformContext)
        getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        ).also { it.hostLegacyNames = legacyNames }
    }

    /**
     * Dynamic data like user feeds and the likes will be in a in-memory db.
     *
     * We may also decide to just use the normal DB and manage what's saved better...
     */
    val inMemoryAuxDatabase by lazy {
        getRoomDatabase(
            builder = PlatformDatabaseBuilder.getInMemoryDatabaseBuilder(gizaGlobal.platformContext),
            secretKeySource = DatabaseSecretKeySource.EphemeralForInMemory,
        )
    }
}