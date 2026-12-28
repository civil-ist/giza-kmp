package mobi.giza.compose.database.importing

import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.LegacyImportRecord
import okio.FileNotFoundException
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.time.Clock

/**
 * Where an adopting host stands with its old database (docs/giza-library.md, D11): not imported
 * yet, imported this launch, ready to retire, or retired.
 *
 * Nothing here is taken on the host's word. That an import committed is a [LegacyImportRecord]
 * row, written by [GizaDatabase.importLegacy]'s own transaction, so it is there exactly when the
 * rows are. That the library database works on its own is [onLaunch] opening it -- which loads its
 * key and checks the state epoch and every FROST session against the ledger -- and reading that
 * row back, in a process other than the one that imported. Only then may the old file go, and
 * only once it is found gone ([retire]) is it recorded as retired.
 *
 * A host calls [onLaunch] on each start, before deciding whether to import, and acts on what it
 * returns. If the library database does not open, [onLaunch] throws, and the old file stays.
 */
public class LegacyImportLedger internal constructor(
    private val database: GizaDatabase,
    private val launch: String,
    private val fileSystem: FileSystem,
) {
    public constructor(database: GizaDatabase) : this(database, ThisLaunch.id, FileSystem.SYSTEM)

    private val logger = Logger.withTag("LegacyImportLedger")

    public enum class State {
        /** Nothing imported. The host imports, if there is an old database. */
        NOT_IMPORTED,

        /** Imported by this process. The old file stays until a later launch has opened the result. */
        IMPORTED,

        /** Imported by an earlier launch, and this one opened and verified it. The old file may go. */
        READY_TO_RETIRE,

        /** The old file is gone. Nothing more to do. */
        RETIRED,
    }

    /**
     * Opens and verifies the library database, then reads where the import stands. Throws when
     * the database does not open, and then nothing may be deleted.
     */
    public suspend fun onLaunch(): State {
        // Opening runs the library's whole open-time check: the key, the state epoch, the FROST
        // sessions against the ledger. A database that fails it throws here.
        database.secretCipherHolder.ensureReady(database)
        val record = readRecord() ?: return State.NOT_IMPORTED
        return when {
            record.retiredAt != null -> State.RETIRED
            record.importLaunch == launch -> State.IMPORTED
            else -> State.READY_TO_RETIRE
        }
    }

    /**
     * Deletes the old database at [oldDatabasePath] with its `-wal`, `-shm` and `-journal`, and
     * records it retired once each is proven gone. False when one is not: the state stays
     * [State.READY_TO_RETIRE] and the next launch tries again.
     *
     * The main file goes first, and nothing else is touched while it survives: a `-wal` can hold
     * committed rows its main file does not, so a main file left without it would have lost them.
     * A file is gone only when its directory can be read and does not name it, or that directory is
     * itself proven gone the same way. An error deleting or looking is never taken for absence.
     *
     * Refused, before anything is deleted, when any file it would delete is one of the library
     * database's own: its main file, `-wal`, `-shm` or `-journal`, however the path is spelled.
     */
    public suspend fun retire(oldDatabasePath: String): Boolean {
        val state = onLaunch()
        check(state == State.READY_TO_RETIRE) { "The old database is not ready to retire: $state" }
        val targets = SIDECARS.map { "$oldDatabasePath$it".toPath() }
        require(!touchesLibraryDatabase(targets)) { "Refusing to delete the library's own database files" }
        for (file in targets) {
            if (!deleteAndConfirm(file)) return false
        }
        database.useWriterConnection { t ->
            t.usePrepared("UPDATE `LegacyImportRecord` SET `retiredAt` = ? WHERE `id` = ?") { update ->
                update.bindLong(1, Clock.System.now().epochSeconds)
                update.bindLong(2, LegacyImportRecord.SINGLETON_ID.toLong())
                update.step()
            }
        }
        return true
    }

    private fun deleteAndConfirm(file: Path): Boolean {
        try {
            fileSystem.delete(file, mustExist = false)
        } catch (e: Exception) {
            logger.w(e) { "Could not delete $file" }
            return false
        }
        return isProvenGone(file)
    }

    /**
     * Gone only when its directory lists and does not name it. A directory that does not exist is
     * proven so by its own parent, the same way; one that cannot be read proves nothing.
     */
    private fun isProvenGone(file: Path): Boolean {
        var missing = file
        var directory = file.parent ?: ".".toPath()
        while (true) {
            try {
                return fileSystem.list(directory).none { it.name == missing.name }
            } catch (e: FileNotFoundException) {
                // The directory may be gone too. Its parent says whether it is.
                missing = directory
                directory = directory.parent ?: return false
            } catch (e: Exception) {
                logger.w(e) { "Could not confirm $file is gone" }
                return false
            }
        }
    }

    /** Whether any of [targets] is one of the library database's own files, compared canonically. */
    private suspend fun touchesLibraryDatabase(targets: List<Path>): Boolean {
        val own = database.useReaderConnection { t ->
            t.usePrepared("PRAGMA database_list") { stmt ->
                var file: String? = null
                while (stmt.step()) if (stmt.getText(1) == "main" && !stmt.isNull(2)) file = stmt.getText(2)
                file
            }
        }
        if (own.isNullOrEmpty()) return false
        // A sidecar may not exist yet, and only an existing path canonicalizes: then its folder does.
        fun canonical(p: Path): Path = runCatching { fileSystem.canonicalize(p) }.getOrNull()
            ?: p.parent?.let { parent -> runCatching { fileSystem.canonicalize(parent) / p.name }.getOrNull() }
            ?: p.normalized()
        val protected = SIDECARS.map { canonical("$own$it".toPath()) }.toSet()
        return targets.any { canonical(it) in protected }
    }

    private suspend fun readRecord(): LegacyImportRecord? = database.useReaderConnection { t ->
        t.usePrepared(
            "SELECT `importedAt`, `importLaunch`, `importedRows`, `droppedRows`, `retiredAt` " +
                "FROM `LegacyImportRecord` WHERE `id` = ?",
        ) { stmt ->
            stmt.bindLong(1, LegacyImportRecord.SINGLETON_ID.toLong())
            if (!stmt.step()) return@usePrepared null
            LegacyImportRecord(
                importedAt = stmt.getLong(0),
                importLaunch = stmt.getText(1),
                importedRows = stmt.getLong(2),
                droppedRows = stmt.getLong(3),
                retiredAt = if (stmt.isNull(4)) null else stmt.getLong(4),
            )
        }
    }

    private companion object {
        /** The main file first, then what SQLite keeps beside it. */
        val SIDECARS = listOf("", "-wal", "-shm", "-journal")
    }
}

/** This process: an import made by it is retired only by another. */
internal object ThisLaunch {
    val id: String = RandomInstance.bytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
