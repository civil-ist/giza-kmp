package mobi.giza.compose.nostr.media

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.isSuccess
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.mls.group.MlsGroup
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.retentionSeconds
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.security.DatabaseStateRollbackException
import okio.FileSystem
import okio.Path.Companion.toPath

/** What the chat screen asks of file transfers. Null in a preview, and wherever no runtime runs. */
interface AttachmentTransfers {
    /** Sends [file] into [room] with [caption], and returns its message's id. Throws [AttachmentSender.CannotSend] with a reason. */
    suspend fun send(room: LocalChatRoom, file: OutgoingFile, caption: String, replyTo: AttachmentReply? = null): HexKey

    /** Asks for an attachment that could not be fetched again. */
    suspend fun retry(attachment: ChatAttachment)

    /** The decrypted file's bytes, to save elsewhere, or null when it is not on this device. */
    suspend fun read(attachment: ChatAttachment): ByteArray?

    /** What each running torrent is doing, by infohash: its peers, and how far a fetch has got. */
    suspend fun progress(): Map<String, TorrentProgress>

    /** Records that this device played a voice message (docs/voice-messages.md, D6). Never sent. */
    suspend fun markPlayed(attachment: ChatAttachment) = Unit
}

/**
 * Files in chat, for the identity running. docs/p2p-media-webtorrent.md, Phase 8.
 *
 * [run] follows the active identity. For one that can sign, with the feature on, it starts a
 * [MediaTransferEngine] over its DM relays, seeds again what was being seeded before the app
 * stopped (D9), and fetches each attachment recorded as pending as soon as it is (D10), asking
 * again every [retryEvery] for those that found no source. A change of identity stops the engine
 * before the next one starts, so one identity's torrents are never answered as another's.
 *
 * Every file lives under [directory]: ciphertext named by its hash, which the engine seeds, and
 * decrypted files under `files/`. The directory is the app's own, beside the database.
 */
class MediaRuntime(
    private val database: GizaDatabase,
    private val chatRepository: ChatRepository,
    private val publishTransport: () -> EventPublishTransport,
    val directory: String,
    private val scope: CoroutineScope,
    private val http: HttpClient,
    /** A picture's `dim` and `thumbhash`, from the presentation layer (PresentationServices). */
    private val describeImage: suspend (ByteArray, String) -> ImageHints?,
    private val retryEvery: Duration = RETRY_EVERY,
    private val now: () -> Instant = { Clock.System.now() },
) : AttachmentTransfers {
    private val logger = Logger.withTag("MediaRuntime")
    private val uploader = BlossomUploader(http)
    private val copies by lazy { BlossomCopies(uploader, database.mediaCleanupDao(), now) }
    private val attachments get() = database.chatAttachmentDao()
    private val mutex = Mutex()
    private var engine: MediaTransferEngine? = null
    private var userPublicKey: HexKey? = null

    /** Runs for as long as the process does, following [activeIdentity]. */
    suspend fun run(activeIdentity: StateFlow<Identity?>) {
        activeIdentity.collectLatest { identity ->
            val signer = identity?.signer
            if (identity == null || signer == null) return@collectLatest
            val started = MediaTransferEngine(
                signer = signer,
                publisher = DmRelayWrapPublisher(publishTransport(), relaysFor = { DmRelayWrapPublisher.dmRelaysOf(database, it) }),
                directory = directory,
                scope = scope,
                currentMembers = ::currentMembersOf,
                torrents = database.torrentCleanupDao(),
            )
            try {
                started.start()
                resumeInterrupted()
                mutex.withLock {
                    engine = started
                    userPublicKey = identity.nostrPublicKey
                }
                coroutineScope {
                    launch { seedAgain(started, identity.nostrPublicKey) }
                    launch { askAgainEvery() }
                    launch { encryptAgainWhenTheEpochMoves(started) }
                    attachments.observeByState(ChatAttachment.State.PENDING).conflate().collect { pending ->
                        pending.forEach { fetch(started, identity.nostrPublicKey, it) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Files could not be started for this identity", e)
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        engine = null
                        userPublicKey = null
                    }
                    runCatching { started.stop() }
                }
            }
        }
    }

    override suspend fun send(room: LocalChatRoom, file: OutgoingFile, caption: String, replyTo: AttachmentReply?): HexKey {
        // Encrypted-media-v2 references carry no size, so a receiver cannot hold back a large file
        // before fetching it. Giza sends nothing it would not fetch automatically (D10).
        if (!MediaLifetimes.fetchesAutomatically(file.bytes.size.toLong())) {
            throw AttachmentSender.CannotSend("the file is empty, or larger than ${MediaLifetimes.AUTO_FETCH_MAX_BYTES / (1024 * 1024)} MB")
        }
        val engine = engineFor(room.chatRoom.userPublicKey)
            ?: throw AttachmentSender.CannotSend("files are not running for this profile")
        val group = groupOf(room)
        val sentAt = now().epochSeconds
        val messageExpiresAt = if (group != null) {
            group.retentionSeconds()?.let { sentAt + it }
        } else {
            val policy = DisappearingSettingsStore(database).policyFor(room.chatRoom.id, room.chatRoom.userPublicKey)
            DisappearingMessages.expiryFor(FILE_MESSAGE_KIND, sentAt, policy, emptyArray())
        }
        val secret = group?.let { MediaSecrets.current(it) }
        return AttachmentSender(
            seeder = engine,
            directory = directory,
            writeFile = ::writeFile,
            copies = copies,
            chatRepository = chatRepository,
            now = now,
            describeImage = describeImage,
        ).send(
            room = room,
            file = file,
            caption = caption,
            mediaSecret = secret?.second,
            policy = group?.currentGroupState()?.encryptedMedia,
            messageExpiresAt = messageExpiresAt?.let(Instant::fromEpochSeconds),
            epoch = secret?.first,
            replyTo = replyTo,
        )
    }

    /**
     * As an engine starts: a fetch the last one had under way when it stopped, with the process
     * or a change of profile, is fetched again. Nothing else would move it out of `FETCHING`.
     */
    internal suspend fun resumeInterrupted() {
        val requeued = attachments.requeueInterrupted()
        if (requeued > 0) logger.i { "Asking again for $requeued file(s) whose fetch was cut off" }
    }

    override suspend fun retry(attachment: ChatAttachment) {
        attachments.setState(attachment.messageEventId, attachment.position, ChatAttachment.State.PENDING, attachment.localPath)
    }

    override suspend fun read(attachment: ChatAttachment): ByteArray? = attachment.localPath?.let { readFile(it) }

    override suspend fun progress(): Map<String, TorrentProgress> =
        mutex.withLock { engine }?.status().orEmpty().associateBy { it.infoHashHex }

    override suspend fun markPlayed(attachment: ChatAttachment) {
        database.chatAttachmentDao().markPlayed(attachment.messageEventId, attachment.position, now())
    }

    /** For the sweeper: stops a torrent if the engine is running it. */
    suspend fun stopTorrent(infoHashHex: String) {
        mutex.withLock { engine }?.stopTorrent(infoHashHex, deleteFiles = false)
    }

    /**
     * [chatRoomId]'s members as they are now: its participant rows, and in a Marmot room only
     * those the live group still has, so a commit the engine applied counts before its rows are
     * written, or across a restart that came between the two. An empty set for a room that is
     * gone, so nobody is heard from.
     */
    private suspend fun currentMembersOf(chatRoomId: String): Set<HexKey> {
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return emptySet()
        val rows = membersOf(room).map { it.lowercase() }.toSet()
        if (room.chatRoom.mlsGroupState == null) return rows
        val group = database.marmotEngine.groupFor(room.routingId) ?: return emptySet()
        return rows intersect mobi.giza.compose.managers.MarmotInboundManager.memberKeysOf(group, chatRoomId).map { it.lowercase() }.toSet()
    }

    private suspend fun engineFor(publicKey: HexKey): MediaTransferEngine? =
        mutex.withLock { engine?.takeIf { userPublicKey.equals(publicKey, ignoreCase = true) } }

    private suspend fun groupOf(room: LocalChatRoom): MlsGroup? =
        if (room.chatRoom.mlsGroupState == null) null else database.marmotEngine.groupFor(room.routingId) ?: room.chatRoom.toMlsGroup()

    /** What was being seeded when the app last stopped: the sender's own torrent, or one rebuilt from the ciphertext kept. */
    private suspend fun seedAgain(engine: MediaTransferEngine, me: HexKey) {
        attachments.getSeeding(now()).forEach { attachment ->
            runCatching {
                val room = database.chatRoomDao().findChatRoomById(attachment.chatRoomId) ?: return@runCatching
                if (!room.chatRoom.userPublicKey.equals(me, ignoreCase = true)) return@runCatching
                val infoHash = attachment.infoHash ?: return@runCatching
                val ciphertext = readFile("$directory/${attachment.ciphertextSha256}") ?: return@runCatching
                val torrent = attachment.torrentFile ?: Torrents.build(ciphertext, sha256(ciphertext)).bytes
                val sender = if (attachment.isOwn) me else senderOf(attachment) ?: return@runCatching
                engine.register(infoHash, attachment.chatRoomId, sender, membersOf(room))
                // A web seed only for this device's own copy: a received row's URL is its sender's
                // to name, and libtorrent would fetch it past the checks every other fetch goes
                // through (D5).
                engine.seed(torrent, directory, if (attachment.isOwn) listOfNotNull(attachment.blossomUrl) else emptyList())
            }.onFailure {
                if (it is CancellationException) throw it
                logger.w("Could not seed $attachment again: ${it.message}")
            }
        }
    }

    /**
     * A message whose files were encrypted under an epoch the group left before it went out:
     * its files are encrypted again under the new one, and it is queued again (Phase 5's race).
     */
    private suspend fun encryptAgainWhenTheEpochMoves(engine: MediaTransferEngine) {
        val rekeyer = AttachmentRekeyer(
            database = database,
            seeder = engine,
            directory = directory,
            readFile = ::readFile,
            writeFile = ::writeFile,
            copies = copies,
            sweeper = AttachmentSweeper(
                attachments = attachments,
                directory = directory,
                deleteFile = ::deleteFile,
                deleteBlossom = uploader::delete,
                cleanups = database.mediaCleanupDao(),
                stopTorrent = { engine.stopTorrent(it, deleteFiles = false) },
            ),
            groupFor = { database.marmotEngine.groupFor(it) },
            now = now,
        )
        AttachmentEpochs.epochMoved.collect { innerEventId ->
            runCatching { rekeyer.rekey(innerEventId) }.onFailure {
                if (it is CancellationException) throw it
                logger.w("Could not encrypt the files of ${innerEventId.take(8)}… again: ${it.message}")
            }
        }
    }

    /** Those that found no source go back to pending now and then: a sender comes back online (D13). */
    private suspend fun askAgainEvery() {
        while (true) {
            delay(retryEvery)
            attachments.requeueUnavailable()
        }
    }

    private suspend fun fetch(engine: MediaTransferEngine, me: HexKey, attachment: ChatAttachment) {
        try {
            val room = database.chatRoomDao().findChatRoomById(attachment.chatRoomId) ?: return
            if (!room.chatRoom.userPublicKey.equals(me, ignoreCase = true)) return
            val context = contextFor(room, attachment) ?: run {
                attachments.setState(attachment.messageEventId, attachment.position, ChatAttachment.State.UNAVAILABLE, null)
                return
            }
            // Held until the row says they are this attachment's: another may share them, by hash.
            val paths = listOf("$directory/${attachment.ciphertextSha256}", "$directory/files/${attachment.plaintextSha256}")
            MediaFileClaims.holding(paths) { fetchHeld(engine, attachment, context) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w("Could not fetch $attachment: ${e.message}")
            attachments.setState(attachment.messageEventId, attachment.position, ChatAttachment.State.UNAVAILABLE, null)
        }
    }

    private suspend fun fetchHeld(engine: MediaTransferEngine, attachment: ChatAttachment, context: FetchContext) {
        val state = AttachmentFetcher(
            seeder = engine,
            fetchTorrent = { infoHash, dir, webSeeds -> engine.fetch(infoHash, dir, webSeeds, maxBytes = MediaLifetimes.AUTO_FETCH_MAX_CIPHERTEXT_BYTES) },
            httpGet = ::httpGet,
            readFile = ::readFile,
            writeFile = ::writeFile,
            directory = directory,
            attachments = attachments,
            now = now,
            stopTorrent = { engine.stopTorrent(it, deleteFiles = true, preserveRetryProgress = true) },
        ).fetch(attachment, context)
        if (state != ChatAttachment.State.AVAILABLE) {
            logger.w { "Attachment fetch ended with state=$state infoHash=${attachment.infoHash?.take(8)}" }
        }
    }

    /** Who sent it, who may talk about its torrent, what the group allows, and the keys to try. */
    private suspend fun contextFor(room: LocalChatRoom, attachment: ChatAttachment): FetchContext? {
        val sender = senderOf(attachment) ?: return null
        val members = membersOf(room)
        return when (attachment.scheme) {
            ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2 -> {
                val group = groupOf(room) ?: return null
                val policy = group.currentGroupState().encryptedMedia
                val importedFileKey = runCatching {
                    database.marmotEngine.deviceGroupRouter?.importedAttachmentFileKey(
                        nostrGroupId = room.routingId,
                        ciphertextSha256 = attachment.ciphertextSha256,
                    )
                }.onFailure {
                    if (it is CancellationException || it is DatabaseStateRollbackException) throw it
                }.getOrNull()
                FetchContext(
                    sender = sender,
                    members = members,
                    // A group with no media policy allows only the spec's first kind, and names no
                    // default server to fall back on.
                    allowedLocatorKinds = policy?.allowedLocatorKinds?.toSet() ?: setOf(MediaLocators.BLOSSOM_V1),
                    defaultBlossomEndpoints = policy?.endpointsFor(MediaLocators.BLOSSOM_V1)?.map { it.baseUrl }.orEmpty(),
                    keys = AttachmentKeys.Group(
                        mediaSecrets = mediaSecretsFor(room, group, attachment.epoch),
                        fileKeys = listOfNotNull(importedFileKey),
                    ),
                    messageExpiresAt = attachment.messageExpiresAt,
                )
            }
            ChatAttachment.Scheme.NIP17_AES_GCM -> {
                val payload = database.giftWrapPayloadDao().getById(attachment.messageEventId) ?: return null
                fun tag(name: String) = payload.tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)
                val key = tag("decryption-key")?.let(Torrents::hexToBytes) ?: return null
                val nonce = tag("decryption-nonce")?.let(Torrents::hexToBytes) ?: return null
                FetchContext(
                    sender = sender,
                    members = members,
                    allowedLocatorKinds = null,
                    defaultBlossomEndpoints = emptyList(),
                    keys = AttachmentKeys.Nip17(key, nonce),
                    messageExpiresAt = attachment.messageExpiresAt,
                )
            }
        }
    }

    /** The message's epoch's media secret, then the one before's (the send-side race). */
    private suspend fun mediaSecretsFor(room: LocalChatRoom, group: MlsGroup, epoch: Long?): List<ByteArray> {
        val (currentEpoch, currentSecret) = MediaSecrets.current(group)
        val wanted = epoch ?: currentEpoch
        val retained = database.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(room.chatRoom.id)
            .associateBy { it.epoch }
        return listOf(wanted, wanted - 1).mapNotNull { e ->
            if (e == currentEpoch) {
                currentSecret
            } else {
                retained[e]?.exporterSecret?.takeIf { it.isNotEmpty() }?.let(MediaSecrets::fromExporterSecret)
            }
        }
    }

    private suspend fun senderOf(attachment: ChatAttachment): HexKey? = when (attachment.scheme) {
        ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2 ->
            database.chatMessageDao().getChatMessagesByMarmotInnerEventId(attachment.messageEventId)?.senderPublicKey
        ChatAttachment.Scheme.NIP17_AES_GCM ->
            database.giftWrapPayloadDao().getById(attachment.messageEventId)?.publicKey
    }

    /**
     * A Blossom copy, through [http], which is the hardened client in the app: `https` to public
     * hosts only, redirects checked, and no more read than the auto-fetch limit.
     */
    private suspend fun httpGet(url: String): ByteArray? {
        val response = http.get(url) {
            if (http.pluginOrNull(HttpTimeout) != null) timeout { requestTimeoutMillis = BLOSSOM_FETCH_TIMEOUT_MILLIS }
        }
        return if (response.status.isSuccess()) response.readRawBytes() else null
    }

    private suspend fun readFile(path: String): ByteArray? = withContext(Dispatchers.IO) {
        val file = path.toPath()
        if (FileSystem.SYSTEM.exists(file)) FileSystem.SYSTEM.read(file) { readByteArray() } else null
    }

    private suspend fun deleteFile(path: String) = withContext(Dispatchers.IO) {
        FileSystem.SYSTEM.delete(path.toPath(), mustExist = false)
    }

    private suspend fun writeFile(path: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val file = path.toPath()
        file.parent?.let { FileSystem.SYSTEM.createDirectories(it) }
        FileSystem.SYSTEM.write(file) { write(bytes) }
        Unit
    }

    companion object {
        /** NIP-17's file message. */
        const val FILE_MESSAGE_KIND = 15

        /** A whole fetch of a Blossom copy, at most the auto-fetch limit. */
        const val BLOSSOM_FETCH_TIMEOUT_MILLIS = 120_000L

        /** How often a file that found no source is asked for again. */
        val RETRY_EVERY: Duration = 10.minutes
    }
}

/**
 * Who is in [room] now, by Nostr key: its participants but those a commit marked removed. The
 * list a torrent is registered with, and the one each signal is checked against.
 */
internal fun membersOf(room: LocalChatRoom): List<HexKey> =
    room.localParticipants.filter { it.participant.deletedAt == null }.map { it.participant.participantPublicKey }.distinct()
