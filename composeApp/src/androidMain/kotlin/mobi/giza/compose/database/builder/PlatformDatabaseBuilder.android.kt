package mobi.giza.compose.database.builder

import androidx.room3.Room
import androidx.room3.RoomDatabase
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.GizaDatabase
import okio.Path
import okio.Path.Companion.toPath

actual object PlatformDatabaseBuilder {
    actual fun getDatabaseBuilder(platformContext: PlatformContext): RoomDatabase.Builder<GizaDatabase> {
        val appContext = platformContext.applicationContext

        val dbFile = appContext.getDatabasePath("aux.db")
        return Room.databaseBuilder<GizaDatabase>(
            context = appContext,
            name = dbFile.absolutePath
        )
    }

    actual fun getInMemoryDatabaseBuilder(platform: PlatformContext): RoomDatabase.Builder<GizaDatabase> {
        return Room.inMemoryDatabaseBuilder(
            context = platform.applicationContext
        )
    }

    actual fun getDatabaseKeyDirectory(platformContext: PlatformContext): Path {
        val dbDir = platformContext.applicationContext.getDatabasePath("aux.db").parentFile
            ?: platformContext.applicationContext.filesDir
        return dbDir.absolutePath.toPath()
    }

    actual fun getPersistentDatabaseConfig(platformContext: PlatformContext): PersistentDatabaseConfig {
        val appContext = platformContext.applicationContext
        val dbFile = appContext.getDatabasePath("aux.db")
        val dbDir = dbFile.parentFile ?: appContext.filesDir
        return PersistentDatabaseConfig(
            builder = Room.databaseBuilder<GizaDatabase>(
                context = appContext,
                name = dbFile.absolutePath,
            ),
            keyDirectory = dbDir.absolutePath.toPath(),
        )
    }
}

internal actual fun hardenDatabaseFilesAfterOpen(fileName: String) = Unit