package mobi.giza.compose.nostr.media

import co.touchlab.kermit.Logger
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.database.dao.ChatAttachmentDao
import mobi.giza.compose.database.dao.MediaCleanupDao
import mobi.giza.compose.database.dao.TorrentCleanupDao
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.MediaCleanup

/**
 * Ends what an attachment leaves behind when its time is up. docs/p2p-media-webtorrent.md, D9 and
 * Phase 7.
 *
 * Three things end an attachment, checked in this order:
 *
 * - **The message expired**: everything goes. The torrent stops and its ciphertext is deleted, the
 *   decrypted file is deleted, a Blossom copy this device put up is deleted with the key that put
 *   it there (the server named in the attachment, never the chat's current setting), and the row
 *   goes. A copy someone else uploaded is theirs to delete.
 * - **Its room was deleted** from this device by hand: the same, through [remove], which the
 *   delete path also calls straight away. This pass is for a delete the app did not live to
 *   finish.
 * - **The seeding cap passed**, for a message that lives on: the torrent stops and its ciphertext
 *   is deleted, and the file stays for as long as its message does.
 *
 * [stopTorrent] is null when no engine is running, which is when nothing is being seeded anyway.
 * A Blossom copy a server will not delete yet is kept in [cleanups] with its key, and asked about
 * again, further apart each time, for as long as it takes: the row can go with its files without
 * the key going with it. The same pass deletes a copy recorded there that no live row names, which
 * is what a send or a re-key that failed after its upload leaves. Likewise a torrent the engine
 * recorded in [torrents] that no live row wants running is stopped: what a send, a fetch or a
 * re-key whose own stop failed leaves.
 */
class AttachmentSweeper(
    private val attachments: ChatAttachmentDao,
    /** Where the engine keeps ciphertext; null before an engine has run, when there is none to delete. */
    private val directory: String?,
    private val deleteFile: suspend (path: String) -> Unit,
    private val deleteBlossom: (suspend (server: String, ciphertextSha256Hex: String, uploadKeyHex: String) -> Boolean)?,
    private val stopTorrent: (suspend (infoHashHex: String) -> Unit)?,
    /**
     * The files in a directory and when each was last written, in epoch milliseconds; null where
     * the sweeper is not to look for files no row names.
     */
    private val listFiles: (suspend (directory: String) -> List<Pair<String, Long>>)? = null,
    /** Blossom copies still to delete; null where there is no database to keep them in. */
    private val cleanups: MediaCleanupDao? = null,
    /** Torrents the engine may be running ([TorrentLedger]); null where there is no database. */
    private val torrents: TorrentCleanupDao? = null,
) {
    private val logger = Logger.withTag("AttachmentSweeper")

    data class Swept(
        val expired: Int = 0,
        val stoppedSeeding: Int = 0,
        val blossomDeleted: Int = 0,
        val deletedWithRoom: Int = 0,
        val orphansDeleted: Int = 0,
        /** Torrents the engine recorded that nothing wanted running any more, stopped. */
        val torrentsStopped: Int = 0,
    ) {
        val isEmpty: Boolean get() = expired == 0 && stoppedSeeding == 0 && deletedWithRoom == 0 && orphansDeleted == 0 && torrentsStopped == 0
    }

    /** What [remove] did: Blossom copies deleted, and rows kept to be tried again. */
    data class Removal(val blossomDeleted: Int, val kept: Int)

    suspend fun sweep(now: Instant): Swept {
        val expired = attachments.getMessageExpired(now)
        fun key(a: ChatAttachment) = a.messageEventId to a.position
        val expiredKeys = expired.map(::key).toSet()
        val inDeletedRooms = attachments.getInDeletedRooms().filter { key(it) !in expiredKeys }
        val goingKeys = expiredKeys + inDeletedRooms.map(::key)
        // Begun before, and kept for their Blossom copy: tried again.
        val retried = attachments.getRemovalStarted().filter { key(it) !in goingKeys }
        val removal = remove(expired + inDeletedRooms + retried, now)

        val removedKeys = goingKeys + retried.map(::key)
        // The seeding end is cleared only once the torrent has stopped and its ciphertext is gone,
        // or is kept for another attachment: until then the row is what asks again next pass.
        val stopped = attachments.getSeedingEnded(now).filter { key(it) !in removedKeys }.filter { attachment ->
            val stillSeeded = attachment.infoHash?.let { infoHash ->
                attachments.getByInfoHash(infoHash).any { other -> other.seedingEndsAt?.let { it > now } == true }
            } == true
            val done = stillSeeded || stopAndClear(attachment)
            if (done) attachments.stopSeeding(attachment.messageEventId, attachment.position)
            done
        }

        val orphans = sweepOrphans(now)
        val cleanedUp = sweepCleanups(now)
        val torrentsStopped = sweepTorrents(now)
        val swept = Swept(
            expired = expired.size,
            stoppedSeeding = stopped.size,
            blossomDeleted = removal.blossomDeleted + cleanedUp,
            deletedWithRoom = inDeletedRooms.size,
            orphansDeleted = orphans,
            torrentsStopped = torrentsStopped,
        )
        if (!swept.isEmpty) {
            logger.i {
                "Swept ${swept.expired} expired attachment(s) and ${swept.deletedWithRoom} in deleted rooms, " +
                    "stopped seeding ${swept.stoppedSeeding} and ${swept.torrentsStopped} torrent(s) nothing wanted, " +
                    "deleted ${swept.orphansDeleted} file(s) no row named"
            }
        }
        return swept
    }

    /**
     * Everything [gone] leaves behind, as when a message expires. Each is marked as going first,
     * so its files stop counting as used. Then whatever no other attachment still uses goes: the
     * torrent, the ciphertext, the decrypted file, the same file sent in two chats sharing a path,
     * and a file being written for an attachment not yet recorded left alone ([MediaFileClaims]).
     * Then this device's Blossom copy is deleted, with its key, from the server it was put on.
     *
     * The row goes last, once every file of its own is gone. A file that would not delete keeps
     * the row, so the next sweep tries again. A Blossom copy the server would not delete goes to
     * [cleanups] with its key, to be tried again there, and the row goes; with nowhere to keep
     * it, the row stays and the next sweep asks again. Nothing is given up on.
     */
    suspend fun remove(gone: List<ChatAttachment>, now: Instant = kotlin.time.Clock.System.now()): Removal {
        var blossomDeleted = 0
        var kept = 0
        for (attachment in gone) {
            attachments.markRemovalStarted(attachment.messageEventId, attachment.position, now)
            val filesGone = try {
                deleteOwnFiles(attachment)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w("Could not delete the files of $attachment; trying again later: ${e.message}")
                false
            }

            var blossomGone = true
            if (attachment.isOwn && attachment.blossomUrl != null && attachment.blossomUploadKeyHex != null && deleteBlossom != null) {
                val server = attachment.blossomServer ?: serverOf(attachment.blossomUrl, attachment.ciphertextSha256)
                val deleted = try {
                    deleteBlossom(server, attachment.ciphertextSha256, attachment.blossomUploadKeyHex)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (deleted) {
                    blossomDeleted += 1
                    // A re-key records the copy before its row goes; the copy is gone now.
                    runCatching { cleanups?.delete(server, attachment.ciphertextSha256) }.onFailure { if (it is CancellationException) throw it }
                } else {
                    blossomGone = keepForLater(server, attachment.ciphertextSha256, attachment.blossomUploadKeyHex, now)
                }
            }

            if (filesGone && blossomGone) {
                attachments.delete(attachment.messageEventId, attachment.position)
            } else {
                kept += 1
            }
        }
        return Removal(blossomDeleted, kept)
    }

    /**
     * Records a Blossom copy the server would not delete, to ask again later. Whether it is kept
     * somewhere now, so that what named it can go.
     */
    private suspend fun keepForLater(server: String, ciphertextSha256: String, uploadKeyHex: String, now: Instant): Boolean {
        val store = cleanups ?: return false
        return runCatching {
            store.upsert(
                MediaCleanup(
                    server = server,
                    ciphertextSha256 = ciphertextSha256,
                    uploadKeyHex = uploadKeyHex,
                    createdAt = now,
                    nextAttemptAt = Instant.fromEpochSeconds(now.epochSeconds + backoffSeconds(1)),
                    attempts = 1,
                ),
            )
        }.onFailure { if (it is CancellationException) throw it }.isSuccess
    }

    /**
     * Blossom copies recorded and due: deleted unless a live row of this device's names one, in
     * which case the record goes and the row's removal deletes the copy. A file a send still
     * claims is left for the next pass. Returns the copies deleted.
     */
    private suspend fun sweepCleanups(now: Instant): Int {
        val store = cleanups ?: return 0
        val delete = deleteBlossom ?: return 0
        var deleted = 0
        for (cleanup in runCatching { store.getDue(now) }.getOrDefault(emptyList())) {
            if (directory != null && MediaFileClaims.isClaimed("$directory/${cleanup.ciphertextSha256}")) continue
            if (store.countLiveOwners(cleanup.server, cleanup.ciphertextSha256) > 0) {
                store.delete(cleanup.server, cleanup.ciphertextSha256)
                continue
            }
            val ok = try {
                delete(cleanup.server, cleanup.ciphertextSha256, cleanup.uploadKeyHex)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                store.delete(cleanup.server, cleanup.ciphertextSha256)
                deleted += 1
            } else {
                val attempts = cleanup.attempts + 1
                store.upsert(cleanup.copy(attempts = attempts, nextAttemptAt = Instant.fromEpochSeconds(now.epochSeconds + backoffSeconds(attempts))))
            }
        }
        return deleted
    }

    /**
     * Torrents the engine recorded and is due to be asked about: stopped unless a live attachment
     * still wants them running, in which case that attachment's own end stops them. A stop that
     * fails leaves the record, due again a while later. Returns the torrents stopped.
     */
    private suspend fun sweepTorrents(now: Instant): Int {
        val store = torrents ?: return 0
        var count = 0
        for (record in runCatching { store.getDue(now) }.getOrDefault(emptyList())) {
            if (store.countWanting(record.infoHash, now) > 0) {
                store.upsert(record.copy(nextAttemptAt = Instant.fromEpochSeconds(now.epochSeconds + ORPHAN_AGE_SECONDS)))
                continue
            }
            val ok = try {
                stopTorrent?.invoke(record.infoHash)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w("Could not stop torrent ${record.infoHash.take(8)}…; trying again later: ${e.message}")
                false
            }
            if (ok) {
                // No engine running means no torrent running: the record is done with either way.
                store.delete(record.infoHash)
                count += 1
            } else {
                store.upsert(record.copy(nextAttemptAt = Instant.fromEpochSeconds(now.epochSeconds + ORPHAN_AGE_SECONDS)))
            }
        }
        return count
    }

    /** The torrent and files [attachment] has that no other attachment, not itself going, uses. Throws when one will not delete. */
    private suspend fun deleteOwnFiles(attachment: ChatAttachment) {
        val id = attachment.messageEventId
        val position = attachment.position
        attachment.infoHash?.let { infoHash ->
            if (attachments.countOthersByInfoHash(infoHash, id, position) == 0) stopTorrent?.invoke(infoHash)
        }
        // Each looked at and deleted with no writer holding it: one that commits a row naming the
        // file in between would otherwise lose the file it just wrote. A claimed path skips deletion
        // and MUST throw so remove() keeps the attachment row and retries on the next sweep.
        val ciphertextDone = directory?.let { dir ->
            MediaFileClaims.ifUnclaimed("$dir/${attachment.ciphertextSha256}") {
                if (attachments.countOthersByCiphertext(attachment.ciphertextSha256, id, position) == 0) {
                    deleteFile("$dir/${attachment.ciphertextSha256}")
                }
                true
            } ?: false
        } ?: true
        val plaintextDone = attachment.localPath?.let { path ->
            MediaFileClaims.ifUnclaimed(path) {
                if (attachments.countOthersByLocalPath(path, id, position) == 0) deleteFile(path)
                true
            } ?: false
        } ?: true
        check(ciphertextDone && plaintextDone) { "attachment files are currently claimed; retry later" }
    }

    /**
     * Files under [directory] that no attachment names, unclaimed and last written over
     * [ORPHAN_AGE_SECONDS] ago: what a send or a fetch that stopped part way, or a crash, left. Only
     * names an attachment's file could have, a hash, are looked at.
     */
    private suspend fun sweepOrphans(now: Instant): Int {
        val list = listFiles ?: return 0
        val dir = directory ?: return 0
        var deleted = 0
        val candidates = runCatching { list(dir) + list("$dir/$PLAINTEXT_DIRECTORY") }.getOrDefault(emptyList())
        for ((path, modifiedMillis) in candidates) {
            val name = path.substringAfterLast('/')
            if (name.length != 64 || !name.all { it in '0'..'9' || it in 'a'..'f' }) continue
            if (now.toEpochMilliseconds() - modifiedMillis < ORPHAN_AGE_SECONDS * 1000) continue
            val gone = MediaFileClaims.ifUnclaimed(path) {
                val named = if (path.startsWith("$dir/$PLAINTEXT_DIRECTORY/")) {
                    attachments.countByLocalPath(path) > 0
                } else {
                    attachments.countByCiphertext(name) > 0
                }
                !named && runCatching { deleteFile(path) }.isSuccess
            }
            if (gone == true) deleted += 1
        }
        return deleted
    }

    /**
     * Stops the torrent, if any, and deletes its ciphertext, which is all a torrent keeps on disk.
     * Whether both are done: false when the torrent would not stop, the file would not delete, or
     * a writer held the file, and the next pass is to try again.
     */
    private suspend fun stopAndClear(attachment: ChatAttachment): Boolean {
        val stoppedTorrent = attachment.infoHash?.let { infoHash ->
            runCatching { stopTorrent?.invoke(infoHash) }.onFailure { if (it is CancellationException) throw it }.isSuccess
        } ?: true
        // A torrent still running keeps its file until it stops: the next pass does both.
        if (!stoppedTorrent) return false
        val dir = directory ?: return true
        val ciphertext = "$dir/${attachment.ciphertextSha256}"
        val cleared = MediaFileClaims.ifUnclaimed(ciphertext) {
            // Still seeded for another attachment, or about to be fetched for one: kept.
            val wanted = attachments.getByInfoHash(attachment.infoHash ?: "").any { other ->
                other.removalStartedAt == null && !(other.messageEventId == attachment.messageEventId && other.position == attachment.position) &&
                    (other.seedingEndsAt != null || other.state != ChatAttachment.State.AVAILABLE)
            }
            wanted || runCatching { deleteFile(ciphertext) }.onFailure { if (it is CancellationException) throw it }.isSuccess
        } == true
        return cleared
    }

    companion object {
        /** How long after its [attempts]th refusal a Blossom delete is tried again: an hour, doubling, at most a day. */
        fun backoffSeconds(attempts: Int): Long = minOf(3600L shl (attempts - 1).coerceIn(0, 5), 24 * 3600L)

        /** How old a file no row names has to be before it goes: older than any send or fetch takes. */
        const val ORPHAN_AGE_SECONDS: Long = 3600

        /** Where decrypted files are kept, under the ciphertext's directory. */
        const val PLAINTEXT_DIRECTORY = "files"

        /**
         * The server a Blossom URL lives on: the URL without its last path segment when that segment
         * is the blob's hash (BUD-01's `<server>/<sha256>`, perhaps with an extension), else its origin.
         */
        internal fun serverOf(blobUrl: String, ciphertextSha256Hex: String): String {
            val path = blobUrl.substringAfter("://").substringAfter('/', "")
            val last = path.substringAfterLast('/')
            return if (last.substringBefore('.').equals(ciphertextSha256Hex, ignoreCase = true)) {
                blobUrl.removeSuffix("/$last")
            } else {
                blobUrl.substringBefore("://") + "://" + blobUrl.substringAfter("://").substringBefore('/')
            }
        }
    }
}
