package mobi.giza.compose.managers

import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.security.DatabaseSecretKeySource

class AuxDatabaseManager(
    gizaGlobal: mobi.giza.compose.GizaGlobal
) {
    val auxDatabase by lazy {
        val keyDir = PlatformDatabaseBuilder.getDatabaseKeyDirectory(gizaGlobal.platformContext)
        getRoomDatabase(
            builder = PlatformDatabaseBuilder.getDatabaseBuilder(gizaGlobal.platformContext),
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(keyDir),
        )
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