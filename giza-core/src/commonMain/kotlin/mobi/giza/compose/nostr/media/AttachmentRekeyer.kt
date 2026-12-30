package mobi.giza.compose.nostr.media

import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.MediaCleanup
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Encrypts a queued message's files again when the group moved past the epoch they were
 * encrypted under before the message went out. docs/p2p-media-webtorrent.md, Phase 5's race.
 *
 * From the sender's own cleaned copy, under the epoch the group is in now: a new ciphertext, so a
 * new torrent, seeded, and a new Blossom copy on the same server when the first had one. The
 * message is queued again with the new `imeta` tags, which gives it a new id, and its chat line
 * and attachment rows move to that id in one transaction; the old row goes, so the old message is
 * never sent. The old Blossom copies' upload keys go to [MediaCleanup] in that transaction too, so
 * no moment exists at which a copy is up and nothing holds its key. Then what the old ciphertext
 * left goes: its torrent, its file, and its Blossom copy.
 *
 * The new message is held to the new epoch as the first was, so a group that moves again is met
 * the same way. Nothing here sends anything: the outbound queue does.
 */
class AttachmentRekeyer(
    private val database: GizaDatabase,
    private val seeder: TorrentSeeder,
    private val directory: String,
    private val readFile: suspend (path: String) -> ByteArray?,
    private val writeFile: suspend (path: String, bytes: ByteArray) -> Unit,
    /** Where a Blossom copy is put up, recorded first so a failure cannot lose its key; null where none is. */
    private val copies: BlossomCopies?,
    private val sweeper: AttachmentSweeper,
    private val groupFor: suspend (routingId: HexKey) -> MlsGroup?,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private val logger = Logger.withTag("AttachmentRekeyer")
    private val mutex = Mutex()

    /** Returns the id of the message queued in place of [innerEventId], or null when there was nothing to do. */
    suspend fun rekey(innerEventId: HexKey): HexKey? = mutex.withLock {
        val inner = database.marmotInnerEventDao().getById(innerEventId) ?: return@withLock null
        if (inner.marmotGroupEventId != null) return@withLock null
        val room = database.chatRoomDao().findChatRoomById(inner.chatRoomId) ?: return@withLock null
        val group = groupFor(room.routingId) ?: return@withLock null
        val (epoch, secret) = MediaSecrets.current(group)
        val old = database.chatAttachmentDao().getByMessage(innerEventId).filter { it.isOwn }.sortedBy { it.position }
        if (old.isEmpty() || old.all { it.epoch == epoch }) return@withLock null

        val imetaIndexes = inner.tags.indices.filter { i ->
            val tag = inner.tags[i]
            tag.isNotEmpty() && tag[0] == "imeta"
        }
        val tags = inner.tags.copyOf()
        val policy = group.currentGroupState().encryptedMedia
        // Encrypted first, in memory, so every path the new copies take is known and claimed
        // before any of them is written: the sweeper never sees one with no row and no claim.
        val encryptedAgain = old.map { attachment ->
            val plaintext = attachment.localPath?.let { readFile(it) }
                ?: error("the sender's own copy of ${attachment.filename} is gone, so it cannot be encrypted again")
            val encrypted = AttachmentCrypto.encryptForGroup(plaintext, secret, attachment.mediaType, attachment.filename)
            attachment to encrypted
        }
        val paths = encryptedAgain.map { (_, encrypted) -> "$directory/${encrypted.ciphertextSha256.toHexKey()}" }

        return@withLock MediaFileClaims.holding(paths) {
            val made = mutableListOf<ChatAttachment>()
            var newId: HexKey? = null
            val swapped = try {
                encryptedAgain.forEach { (attachment, encrypted) ->
                    made += encryptAgain(attachment, encrypted, policy, room.chatRoom.blossomServerUrl, imetaIndexes, tags, innerEventId, epoch)
                }
                newId = EventHasher.hashId(
                    pubKey = inner.publicKey,
                    createdAt = inner.createdAt.epochSeconds,
                    kind = inner.kind,
                    tags = tags,
                    content = inner.content,
                )
                swap(innerEventId, newId, tags, old, made)
            } catch (e: Throwable) {
                undo(made)
                throw e
            }
            if (!swapped || newId == null) {
                // Sent while this was encrypting: the first went out after all, in its own
                // epoch, and the new copies are what is left over.
                undo(made)
                return@holding null
            }
            // Committed: the new rows name the copies now, and their removal deletes them.
            made.forEach { copy -> copy.blossomServer?.let { copies?.keptAt(it, copy.ciphertextSha256) } }
            finish(room, innerEventId, newId, epoch, old, made)
        }
    }

    /** [attachment], encrypted again as [encrypted]: written, seeded and copied where [policy] now allows, its `imeta` tag replaced in [tags]. */
    private suspend fun encryptAgain(
        attachment: ChatAttachment,
        encrypted: EncryptedAttachment,
        policy: com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2?,
        chatServer: String?,
        imetaIndexes: List<Int>,
        tags: Array<Array<String>>,
        innerEventId: HexKey,
        epoch: Long,
    ): ChatAttachment {
        val torrent = Torrents.build(encrypted.ciphertext, encrypted.ciphertextSha256)
        writeFile("$directory/${torrent.name}", encrypted.ciphertext)

        // Where it goes is the group's policy now, not when it was first encrypted: the epoch
        // that moved may have turned peer-to-peer files off, or on (D6).
        val firstServer = attachment.blossomServer ?: attachment.blossomUrl?.let { AttachmentSweeper.serverOf(it, attachment.ciphertextSha256) }
        val plan = AttachmentPlans.forGroup(policy, firstServer ?: chatServer)
            ?: error("the group's media policy now allows neither peer-to-peer files nor a Blossom server")
        val uploaded = plan.blossomServer?.let { copies?.upload(it, encrypted.ciphertext, encrypted.ciphertextSha256) }
        // Recorded as made before anything else can fail, so a failure undoes it too.
        var made = attachment.copy(
            ciphertextSha256 = encrypted.ciphertextSha256.toHexKey(),
            nonceHex = encrypted.nonce.toHexKey(),
            infoHash = null,
            torrentFile = null,
            blossomUrl = uploaded?.url,
            blossomUploadKeyHex = uploaded?.uploadKeyHex,
            blossomServer = uploaded?.server,
            blossomFailed = plan.blossomServer != null && uploaded == null,
            epoch = epoch,
        )
        val index = imetaIndexes.getOrNull(attachment.position)
            ?: error("message ${innerEventId.take(8)}… has no imeta tag for attachment ${attachment.position}")
        if (plan.torrent) {
            seeder.seed(torrent.bytes, directory, listOfNotNull(uploaded?.url))
            made = made.copy(infoHash = torrent.infoHash.toHexKey(), torrentFile = torrent.bytes)
        }
        if (made.infoHash == null && uploaded == null) {
            undo(listOf(made))
            error("${attachment.filename} has nowhere to go under the new epoch")
        }
        // A voice message keeps its duration and waveform: read off the tag it replaces.
        val voice = mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.fromImeta(tags[index])
        tags[index] = encrypted.imetaTag(MediaLocators.forSending(torrent.infoHash.takeIf { plan.torrent }, uploaded?.url), attachment.dim, attachment.thumbhash, voice)
        return made
    }

    /**
     * What encrypting again made, for a message that keeps its first files after all: the torrents
     * stop and the Blossom copies go, even under cancellation. The new ciphertext is the sweeper's,
     * since no row names it; a copy the server will not delete now stays recorded for it too.
     */
    private suspend fun undo(made: List<ChatAttachment>) = withContext(NonCancellable) {
        made.forEach { copy ->
            copy.infoHash?.let { runCatching { seeder.unseed(it) } }
            val server = copy.blossomServer
            val key = copy.blossomUploadKeyHex
            if (server != null && key != null) {
                runCatching { copies?.discard(BlossomUploader.Uploaded(copy.blossomUrl.orEmpty(), key, server), copy.ciphertextSha256) }
            }
        }
    }

    private suspend fun swap(
        innerEventId: HexKey,
        newId: HexKey,
        tags: Array<Array<String>>,
        old: List<ChatAttachment>,
        replaced: List<ChatAttachment>,
    ): Boolean = database.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                // Sent while this was encrypting: the first one went out after all, in its own
                // epoch, and the new copies are what is left over.
                val current = database.marmotInnerEventDao().getById(innerEventId)
                if (current == null || current.marmotGroupEventId != null) return@immediateTransaction false
                // The old rows hold the only keys that can delete the old Blossom copies. They go
                // to the cleanup record in this same transaction, due now, so a process that dies
                // before clearUp below still leaves the sweeper what it needs to delete them.
                val at = now()
                old.forEach { gone ->
                    val url = gone.blossomUrl
                    val key = gone.blossomUploadKeyHex
                    if (gone.isOwn && url != null && key != null) {
                        database.mediaCleanupDao().upsert(
                            MediaCleanup(
                                server = gone.blossomServer ?: AttachmentSweeper.serverOf(url, gone.ciphertextSha256),
                                ciphertextSha256 = gone.ciphertextSha256,
                                uploadKeyHex = key,
                                createdAt = at,
                                nextAttemptAt = at,
                            ),
                        )
                    }
                }
                database.marmotInnerEventDao().upsert(current.copy(id = newId, tags = tags))
                database.chatMessageDao().getChatMessagesByMarmotInnerEventId(innerEventId)?.let { line ->
                    database.chatMessageDao().upsert(line.copy(marmotInnerEventId = newId))
                }
                old.forEach { database.chatAttachmentDao().delete(it.messageEventId, it.position) }
                replaced.forEach { database.chatAttachmentDao().upsert(it.copy(messageEventId = newId)) }
                database.marmotInnerEventDao().deleteById(innerEventId)
                true
            }
        }

    private suspend fun finish(
        room: mobi.giza.compose.database.model.intermdiate.LocalChatRoom,
        innerEventId: HexKey,
        newId: HexKey,
        epoch: Long,
        old: List<ChatAttachment>,
        replaced: List<ChatAttachment>,
    ): HexKey {
        val members = membersOf(room)
        replaced.forEach { it.infoHash?.let { infoHash -> seeder.register(infoHash, room.chatRoom.id, room.chatRoom.userPublicKey, members) } }
        clearUp(old)
        logger.i { "Encrypted the files of ${innerEventId.take(8)}… again under epoch $epoch, as ${newId.take(8)}…" }
        return newId
    }

    /** What [gone] left that nothing else uses: its torrent, its ciphertext, its Blossom copy. Not the sender's own copy, which the message keeps. */
    private suspend fun clearUp(gone: List<ChatAttachment>) {
        try {
            sweeper.remove(gone.map { it.copy(localPath = null) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w("Could not clear up after encrypting again: ${e.message}")
        }
    }
}
