package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import kotlin.time.Instant

/**
 * A torrent this device's engine may be running, kept until it is stopped. docs/p2p-media-webtorrent.md, D9.
 *
 * Written as a torrent starts, seeded or fetched, and deleted only once stopping it succeeded. A
 * send, fetch or re-key that fails part way stops what it started, and if that stop fails too, or
 * the coroutine is cancelled under it, the entry is still here. The sweeper stops any entry whose
 * torrent no attachment wants running any more, and tries again until it can.
 */
@Entity(indices = [Index("nextAttemptAt")])
data class TorrentCleanup(
    /** The torrent's v1 infohash, lowercase hex. */
    @PrimaryKey val infoHash: String,
    val createdAt: Instant,
    /** Not looked at before this, so a send or fetch still under way is never stopped under it. */
    val nextAttemptAt: Instant,
)
