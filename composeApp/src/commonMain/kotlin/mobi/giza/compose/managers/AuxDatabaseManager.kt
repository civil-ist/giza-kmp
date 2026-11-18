package mobi.giza.compose.managers

class AuxDatabaseManager(
    gizaGlobal: mobi.giza.compose.GizaGlobal
) {
    val auxDatabase by lazy {
        mobi.giza.compose.database.builder.getRoomDatabase(
            mobi.giza.compose.database.builder.PlatformDatabaseBuilder.getDatabaseBuilder(
                gizaGlobal.platformContext
            )
        )
    }

    /**
     * Dynamic data like user feeds and the likes will be in a in-memory db.
     *
     * We may also decide to just use the normal DB and manage what's saved better...
     */
    val inMemoryAuxDatabase by lazy {
        mobi.giza.compose.database.builder.getRoomDatabase(
            mobi.giza.compose.database.builder.PlatformDatabaseBuilder.getInMemoryDatabaseBuilder(
                gizaGlobal.platformContext
            )
        )
    }
}