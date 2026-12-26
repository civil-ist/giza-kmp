package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.Index
import kotlin.time.Instant

/**
 * A Blossom copy this device put up, kept with the key that can delete it until no live
 * attachment needs it. docs/p2p-media-webtorrent.md, D9.
 *
 * Written before the upload starts, so a send or a re-key that fails or is killed after the
 * upload, but before the attachment that names the copy is recorded, leaves the key behind and
 * not just the blob. Written too when deleting an attachment's copy fails, so the attachment's row
 * can go with its files without taking the key with it. The sweeper deletes the copy of any entry
 * no live attachment names, and tries again, further apart each time, for as long as it takes.
 */
@Entity(
    primaryKeys = ["server", "ciphertextSha256"],
    indices = [Index("nextAttemptAt")],
)
data class MediaCleanup(
    /** The server the copy was uploaded to: where its delete goes. */
    val server: String,
    /** The blob's hash, lowercase hex: what BUD-02's delete names. */
    val ciphertextSha256: String,
    /** The throwaway key that uploaded it, the only one that can delete it. */
    val uploadKeyHex: String,
    val createdAt: Instant,
    /** Not looked at before this, so a send still under way is never undone under it. */
    val nextAttemptAt: Instant,
    /** Deletes tried and refused so far, which space the next one out. */
    val attempts: Int = 0,
)
