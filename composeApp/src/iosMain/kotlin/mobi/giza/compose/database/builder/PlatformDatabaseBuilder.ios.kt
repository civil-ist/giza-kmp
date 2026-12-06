package mobi.giza.compose.database.builder

import androidx.room3.Room
import androidx.room3.RoomDatabase
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.security.IosStorageHardening
import kotlinx.cinterop.ExperimentalForeignApi
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSUserDomainMask

actual object PlatformDatabaseBuilder {
    actual fun getDatabaseBuilder(platformContext: PlatformContext): RoomDatabase.Builder<GizaDatabase> {
        IosStorageHardening.hardenLocalStorage()
        val dbFilePath = IosStorageHardening.prepareDatabaseFilePath(documentDirectory())
        return Room.databaseBuilder<GizaDatabase>(
            name = dbFilePath,
        )
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun documentDirectory(): String {
        val documentDirectory = NSFileManager.defaultManager.URLForDirectory(
            directory = NSDocumentDirectory,
            inDomain = NSUserDomainMask,
            appropriateForURL = null,
            create = false,
            error = null,
        )
        return requireNotNull(documentDirectory?.path)
    }

    actual fun getInMemoryDatabaseBuilder(platform: PlatformContext): RoomDatabase.Builder<GizaDatabase> {
        return Room.inMemoryDatabaseBuilder()
    }

    actual fun getDatabaseKeyDirectory(platformContext: PlatformContext): Path {
        return getPersistentDatabaseConfig(platformContext).keyDirectory
    }

    actual fun getPersistentDatabaseConfig(platformContext: PlatformContext): PersistentDatabaseConfig {
        IosStorageHardening.hardenLocalStorage()
        val dbFilePath = IosStorageHardening.prepareDatabaseFilePath(documentDirectory())
        val keyDir = requireNotNull(dbFilePath.toPath().parent) {
            "Resolved iOS database path has no parent directory"
        }
        return PersistentDatabaseConfig(
            builder = Room.databaseBuilder<GizaDatabase>(
                name = dbFilePath,
            ),
            keyDirectory = keyDir,
        )
    }

}

internal actual fun hardenDatabaseFilesAfterOpen(fileName: String) {
    IosStorageHardening.hardenDatabaseFiles(fileName)
}