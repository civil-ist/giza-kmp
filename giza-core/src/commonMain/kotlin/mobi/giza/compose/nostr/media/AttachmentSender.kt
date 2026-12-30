package mobi.giza.compose.nostr.media

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip17Dm.files.ChatMessageEncryptedFileHeaderEvent
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.repository.ChatRepository

/** Where one file goes: a torrent, a Blossom copy, or both. docs/p2p-media-webtorrent.md, D3, D6 and D8. */
data class AttachmentPlan(val torrent: Boolean, val blossomServer: String?)

object AttachmentPlans {
    /**
     * In a Marmot room the group's policy decides (D6). The torrent only when the policy allows
     * `webtorrent-v1`. A Blossom copy on the chat's server when the person set one and the policy
     * allows `blossom-v1`; and when the torrent is not allowed, on the group's first default
     * endpoint if the person set none, so the file still goes somewhere the group's clients will
     * fetch. Null when neither is possible: the file cannot be sent in this group.
     */
    fun forGroup(policy: EncryptedMediaPolicyV2?, chatServer: String?): AttachmentPlan? {
        val allowed = policy?.allowedLocatorKinds.orEmpty()
        val torrent = MediaLocators.WEBTORRENT_V1 in allowed
        val server = when {
            MediaLocators.BLOSSOM_V1 !in allowed -> null
            chatServer != null -> chatServer
            !torrent -> policy?.endpointsFor(MediaLocators.BLOSSOM_V1)?.firstOrNull()?.baseUrl
            else -> null
        }
        return if (!torrent && server == null) null else AttachmentPlan(torrent, server)
    }

    /** A NIP-17 room has no policy: always the torrent, and the chat's server when the person set one (D7, D8). */
    fun forNip17(chatServer: String?) = AttachmentPlan(torrent = true, blossomServer = chatServer)
}

/** Where in the conversation a file goes: the message it answers, and its thread. */
data class AttachmentReply(val eventId: HexKey?, val messageId: Long?, val threadRootEventId: HexKey?)

/**
 * A file a person chose to send. [voice] marks a voice message recorded in the composer, whose
 * duration and waveform go with it (docs/voice-messages.md, D2).
 */
class OutgoingFile(
    val bytes: ByteArray,
    val filename: String,
    val mediaType: String,
    val voice: mobi.giza.compose.nostr.media.voice.VoiceNoteMeta? = null,
)

/**
 * Sends one file into a chat. docs/p2p-media-webtorrent.md, Phase 5.
 *
 * Strips metadata, encrypts (D1), builds the torrent of the ciphertext (D3) and writes the
 * ciphertext where the engine seeds from, seeds it, uploads the optional Blossom copy (D5, D8),
 * and queues the message with its attachment recorded in the same transaction: kind 9 with an `imeta` tag in a Marmot room,
 * kind 15 in a NIP-17 room. A failed upload still sends the message, with what succeeded, and
 * marks the attachment's backup copy failed.
 */
class AttachmentSender(
    private val seeder: TorrentSeeder,
    private val directory: String,
    private val writeFile: suspend (path: String, bytes: ByteArray) -> Unit,
    /** Where a Blossom copy is put up, recorded first so a failure cannot lose its key; null where none is. */
    private val copies: BlossomCopies?,
    private val chatRepository: ChatRepository,
    private val now: () -> Instant = { kotlin.time.Clock.System.now() },
    /**
     * A picture's size and ThumbHash, from the cleaned bytes, for the receiver to draw before the
     * file arrives (D13); null where none is made, and for what is not a picture.
     */
    private val describeImage: (suspend (bytes: ByteArray, mediaType: String) -> ImageHints?)? = null,
) {
    class CannotSend(message: String) : Exception(message)

    /**
     * [mediaSecret] and [policy] are the Marmot room's, current epoch; both null in a NIP-17
     * room. [messageExpiresAt] is when the message will expire, for the seeding end (D9).
     * [epoch] is the one [mediaSecret] is from, recorded on the attachment: the message may go out
     * only in that epoch, because its receivers derive the key from the epoch it arrives in, and
     * `MarmotOutboundDao` holds it to that.
     */
    suspend fun send(
        room: LocalChatRoom,
        file: OutgoingFile,
        caption: String,
        mediaSecret: ByteArray?,
        policy: EncryptedMediaPolicyV2?,
        messageExpiresAt: Instant?,
        epoch: Long? = null,
        /** The message it answers, and the thread it is in: a file keeps the place its words would have. */
        replyTo: AttachmentReply? = null,
    ): HexKey {
        val isGroup = mediaSecret != null
        val plan = if (isGroup) {
            AttachmentPlans.forGroup(policy, room.chatRoom.blossomServerUrl)
                ?: throw CannotSend("this group's media policy allows neither peer-to-peer files nor a Blossom server")
        } else {
            AttachmentPlans.forNip17(room.chatRoom.blossomServerUrl)
        }

        val clean = MediaSanitizer.stripMetadata(file.bytes, file.mediaType)
        if (!MediaLifetimes.fetchesAutomatically(clean.size.toLong())) {
            throw CannotSend("this file is over the ${MediaLifetimes.AUTO_FETCH_MAX_BYTES / (1024 * 1024)} MiB limit after metadata removal")
        }
        val hints = describeImage?.invoke(clean, file.mediaType)
        val encrypted = if (isGroup) {
            AttachmentCrypto.encryptForGroup(clean, mediaSecret!!, file.mediaType, file.filename)
        } else {
            AttachmentCrypto.encryptForNip17(clean, file.mediaType, file.filename)
        }
        if (encrypted.ciphertext.size.toLong() > MediaLifetimes.AUTO_FETCH_MAX_CIPHERTEXT_BYTES) {
            throw CannotSend("this encrypted file exceeds the maximum transfer size")
        }

        val torrent = Torrents.build(encrypted.ciphertext, encrypted.ciphertextSha256)
        val ciphertextPath = "$directory/${torrent.name}"
        // The sender's own copy to show, the cleaned plaintext, under its hash: nothing else on
        // the device can decrypt it back once the message is gone.
        val ownCopy = "$directory/$PLAINTEXT_DIRECTORY/${encrypted.plaintextSha256.toHexKey()}"
        // Held until the row that names them is recorded, so the sweeper does not take a file
        // another attachment shares while this one has no row yet.
        return MediaFileClaims.holding(listOf(ciphertextPath, ownCopy)) {
            sendHeld(room, caption, isGroup, plan, clean, hints, encrypted, torrent, ciphertextPath, ownCopy, messageExpiresAt, epoch, replyTo, file.voice)
        }
    }

    private suspend fun sendHeld(
        room: LocalChatRoom,
        caption: String,
        isGroup: Boolean,
        plan: AttachmentPlan,
        clean: ByteArray,
        hints: ImageHints?,
        encrypted: EncryptedAttachment,
        torrent: TorrentFile,
        ciphertextPath: String,
        ownCopy: String,
        messageExpiresAt: Instant?,
        epoch: Long?,
        replyTo: AttachmentReply?,
        voice: mobi.giza.compose.nostr.media.voice.VoiceNoteMeta?,
    ): HexKey {
        // The files are the sweeper's if this goes no further: no row names them, and it deletes
        // what no row names once nothing claims it. What is not on disk is undone below.
        writeFile(ciphertextPath, encrypted.ciphertext)
        writeFile(ownCopy, clean)

        var uploaded: BlossomUploader.Uploaded? = null
        var infoHash: ByteArray? = null
        var registeredInfoHash: String? = null
        val ciphertextSha256Hex = encrypted.ciphertextSha256.toHexKey()
        val messageId = try {
            uploaded = plan.blossomServer?.let { server -> copies?.upload(server, encrypted.ciphertext, encrypted.ciphertextSha256) }
            if (!plan.torrent && uploaded == null) throw CannotSend("the Blossom upload failed, and this group allows nothing else")
            if (plan.torrent) {
                seeder.register(torrent.infoHashHex, room.chatRoom.id, room.chatRoom.userPublicKey, membersOf(room))
                registeredInfoHash = torrent.infoHashHex
                seeder.seed(torrent.bytes, directory, listOfNotNull(uploaded?.url))
                infoHash = torrent.infoHash
            }
            queueRecorded(room, caption, isGroup, plan, uploaded, infoHash, hints, encrypted, torrent, ownCopy, messageExpiresAt, epoch, replyTo, voice)
        } catch (e: Throwable) {
            // Nothing names what was made for a message that was not queued: the torrent stops
            // and the Blossom copy goes, even when the send was cancelled. A copy the server will
            // not delete now stays recorded, for the sweeper to try again.
            withContext(NonCancellable) {
                (infoHash?.toHexKey() ?: registeredInfoHash)?.let { runCatching { seeder.unseed(it) } }
                uploaded?.let { copy -> runCatching { copies?.discard(copy, ciphertextSha256Hex) } }
            }
            throw e
        }
        // The row that names the copy is committed with the message: deleting it is that row's now.
        uploaded?.let { copy -> runCatching { copies?.kept(copy, ciphertextSha256Hex) } }

        sendCaptionAfter(room, isGroup, caption, replyTo)
        return messageId
    }

    private suspend fun queueRecorded(
        room: LocalChatRoom,
        caption: String,
        isGroup: Boolean,
        plan: AttachmentPlan,
        uploaded: BlossomUploader.Uploaded?,
        infoHash: ByteArray?,
        hints: ImageHints?,
        encrypted: EncryptedAttachment,
        torrent: TorrentFile,
        ownCopy: String,
        messageExpiresAt: Instant?,
        epoch: Long?,
        replyTo: AttachmentReply?,
        voice: mobi.giza.compose.nostr.media.voice.VoiceNoteMeta?,
    ): HexKey {
        val blossomFailed = plan.blossomServer != null && uploaded == null
        val sentAt = now()
        // The row this message is queued with, in the same transaction: the message's id is
        // only known once it is queued, and the repository fills it in.
        val record = ChatAttachment(
            messageEventId = "",
            position = 0,
            chatRoomId = room.chatRoom.id,
            isOwn = true,
            scheme = if (isGroup) ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2 else ChatAttachment.Scheme.NIP17_AES_GCM,
            mediaType = encrypted.mediaType,
            filename = encrypted.filename,
            plaintextSha256 = encrypted.plaintextSha256.toHexKey(),
            ciphertextSha256 = encrypted.ciphertextSha256.toHexKey(),
            nonceHex = encrypted.nonce.toHexKey(),
            dim = hints?.dim,
            thumbhash = hints?.thumbhash,
            infoHash = infoHash?.toHexKey(),
            torrentFile = if (infoHash != null) torrent.bytes else null,
            blossomUrl = uploaded?.url,
            blossomUploadKeyHex = uploaded?.uploadKeyHex,
            blossomServer = uploaded?.server,
            blossomFailed = blossomFailed,
            localPath = ownCopy,
            state = ChatAttachment.State.AVAILABLE,
            epoch = epoch,
            sentAt = sentAt,
            messageExpiresAt = messageExpiresAt,
            durationSeconds = voice?.durationSeconds,
            waveform = voice?.waveform?.joinToString(" "),
            // The sender heard it as they recorded it.
            playedAt = voice?.let { sentAt },
            seedingEndsAt = infoHash?.let {
                Instant.fromEpochSeconds(MediaLifetimes.seedingEndsAt(sentAt.epochSeconds, messageExpiresAt?.epochSeconds))
            },
        )

        return queue(room, caption, isGroup, encrypted, infoHash, uploaded, hints, record, replyTo, voice)
    }

    private suspend fun sendCaptionAfter(room: LocalChatRoom, isGroup: Boolean, caption: String, replyTo: AttachmentReply?) {
        // A kind-15 file message's content is its URL, and it has nowhere for words: the caption
        // goes as the next message, where it is read beside the file rather than lost.
        if (!isGroup && caption.isNotBlank()) {
            try {
                chatRepository.sendChatMessage(
                    text = caption,
                    localChatRoom = room,
                    threadRootEventId = replyTo?.threadRootEventId,
                    replyToEventId = replyTo?.eventId,
                    replyToMessageId = replyTo?.messageId,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // The file went; sending it again for its caption would send it twice.
                Logger.withTag("AttachmentSender").w("The file went, its caption did not: ${e.message}")
            }
        }
    }

    private suspend fun queue(
        room: LocalChatRoom,
        caption: String,
        isGroup: Boolean,
        encrypted: EncryptedAttachment,
        infoHash: ByteArray?,
        uploaded: BlossomUploader.Uploaded?,
        hints: ImageHints?,
        record: ChatAttachment,
        replyTo: AttachmentReply?,
        voice: mobi.giza.compose.nostr.media.voice.VoiceNoteMeta?,
    ): HexKey =
        if (isGroup) {
            val tag = encrypted.imetaTag(MediaLocators.forSending(infoHash, uploaded?.url), hints?.dim, hints?.thumbhash, voice)
            chatRepository.sendAttachmentMessage(
                caption, room, MARMOT_CHAT_KIND, arrayOf(tag), listOf(record),
                replyToEventId = replyTo?.eventId, replyToMessageId = replyTo?.messageId, threadRootEventId = replyTo?.threadRootEventId,
            )
        } else {
            val cipher = requireNotNull(encrypted.nip17Cipher)
            val template = ChatMessageEncryptedFileHeaderEvent.build(
                to = emptyList(),
                url = MediaLocators.nip17ContentUrl(infoHash, uploaded?.url),
                cipher = cipher,
                mimeType = encrypted.mediaType,
                hash = encrypted.ciphertextSha256.toHexKey(),
                size = encrypted.ciphertext.size,
                originalHash = encrypted.plaintextSha256.toHexKey(),
                magnetUri = infoHash?.let(Torrents::magnetUri),
                torrentInfoHash = infoHash?.toHexKey(),
                dimension = hints?.let { aspect ->
                    val (w, h) = aspect.dim.split('x').map { it.toInt() }
                    com.vitorpamplona.quartz.nip94FileMetadata.tags.DimensionTag(w, h)
                },
                thumbhash = hints?.thumbhash,
            )
            val tags = voice?.let { template.tags + it.fileMessageTags() } ?: template.tags
            chatRepository.sendAttachmentMessage(
                template.content, room, ChatMessageEncryptedFileHeaderEvent.KIND, tags, listOf(record),
                replyToEventId = replyTo?.eventId, replyToMessageId = replyTo?.messageId, threadRootEventId = replyTo?.threadRootEventId,
            )
        }

    private companion object {
        /** NIP-C7 chat, the kind a Marmot room's messages are. */
        const val MARMOT_CHAT_KIND = 9

        /** Decrypted files, beside the ciphertext the engine seeds. */
        const val PLAINTEXT_DIRECTORY = "files"
    }
}
