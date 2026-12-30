package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.PrimaryKey

/**
 * That this database holds an adopting host's old one, written by the import's own transaction
 * (docs/giza-library.md, D11). Its being here is the proof the import committed, so nothing else
 * has to be believed; [retiredAt] is when the host deleted the old file. At most one row.
 */
@Entity
data class LegacyImportRecord(
    @PrimaryKey
    val id: Int = SINGLETON_ID,
    /** Epoch seconds. */
    val importedAt: Long,
    /** The process that imported: a later launch is any other. */
    val importLaunch: String,
    val importedRows: Long,
    val droppedRows: Long,
    /** Epoch seconds the old file was found gone, or null while it is still there. */
    val retiredAt: Long? = null,
) {
    companion object {
        const val SINGLETON_ID: Int = 0
    }
}
