package mobi.giza.compose.nostr.media

import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.nostr.media.voice.VoiceNoteMeta

/**
 * The attachments an arriving message carries, as rows to fetch. docs/p2p-media-webtorrent.md, Phase 6.
 *
 * Recorded inside the transaction that files the message, so nothing here touches the network;
 * fetching is the transfer engine's, afterwards. A tag that does not parse is skipped: the spec
 * makes rejection attachment-local, and the message still shows.
 */
object AttachmentRecords {

    /** The `imeta` attachments of a Marmot message (kind 9), which arrived in [epoch] (or null when imported via history sync). */
    fun fromGroupMessage(
        messageEventId: HexKey,
        chatRoomId: String,
        tags: Array<Array<String>>,
        epoch: Long?,
        sentAt: Instant,
        messageExpiresAt: Instant? = null,
    ): List<ChatAttachment> =
        tags.filter { it.isNotEmpty() && it[0] == "imeta" }
            .mapNotNull { tag ->
                EncryptedMediaV2.parseImetaTagOrNull(tag)?.let { it to VoiceNoteMeta.fromImeta(tag)?.forMediaType(it.mediaType) }
            }
            .mapIndexed { position, (reference, voice) ->
                ChatAttachment(
                    messageEventId = messageEventId,
                    position = position,
                    chatRoomId = chatRoomId,
                    isOwn = false,
                    scheme = ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2,
                    mediaType = reference.mediaType,
                    filename = reference.filename,
                    plaintextSha256 = reference.plaintextSha256.toHexKey(),
                    ciphertextSha256 = reference.ciphertextSha256.toHexKey(),
                    nonceHex = reference.nonce.toHexKey(),
                    dim = reference.dim,
                    thumbhash = reference.thumbhash,
                    epoch = epoch,
                    infoHash = MediaLocators.infoHashOf(reference)?.toHexKey(),
                    blossomUrl = reference.locators.firstOrNull { it.kind == MediaLocators.BLOSSOM_V1 }?.value?.let(::fetchableUrlOrNull),
                    sentAt = sentAt,
                    messageExpiresAt = messageExpiresAt,
                    durationSeconds = voice?.durationSeconds,
                    waveform = voice?.waveform?.joinToString(" "),
                )
            }

    /**
     * The attachment of a NIP-17 file message (kind 15): its content is the file's URL, and its
     * tags the hashes, the cipher and, from Giza, NIP-94's `magnet` and `i`. Null when it names no
     * file Giza can fetch or check.
     */
    fun fromFileMessage(
        messageEventId: HexKey,
        chatRoomId: String,
        content: String,
        tags: Array<Array<String>>,
        sentAt: Instant,
        messageExpiresAt: Instant? = null,
    ): ChatAttachment? {
        fun tag(name: String) = tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)
        val ciphertextSha256 = tag("x")?.lowercase()?.takeIf { it.length == 64 } ?: return null
        val plaintextSha256 = tag("ox")?.lowercase()?.takeIf { it.length == 64 } ?: return null
        val nonce = tag("decryption-nonce") ?: return null
        if (tag("decryption-key") == null || tag("encryption-algorithm")?.lowercase() != "aes-gcm") return null

        val infoHash = (tag("magnet") ?: content.takeIf { it.startsWith("magnet:") })
            ?.let(Torrents::infoHashOf)?.toHexKey()
            ?: tag("i")?.lowercase()?.takeIf { it.length == Torrents.INFO_HASH_LENGTH * 2 }
        val blossomUrl = content.takeIf { it.startsWith("https://") }?.let(::fetchableUrlOrNull)
        if (infoHash == null && blossomUrl == null) return null
        val voice = VoiceNoteMeta.fromFileMessageTags(tags)?.forMediaType(tag("file-type"))

        return ChatAttachment(
            messageEventId = messageEventId,
            position = 0,
            chatRoomId = chatRoomId,
            isOwn = false,
            scheme = ChatAttachment.Scheme.NIP17_AES_GCM,
            mediaType = tag("file-type") ?: "application/octet-stream",
            filename = ciphertextSha256,
            plaintextSha256 = plaintextSha256,
            ciphertextSha256 = ciphertextSha256,
            nonceHex = nonce.lowercase(),
            dim = tag("dim"),
            thumbhash = tag("thumbhash"),
            infoHash = infoHash,
            blossomUrl = blossomUrl,
            sentAt = sentAt,
            messageExpiresAt = messageExpiresAt,
            durationSeconds = voice?.durationSeconds,
            waveform = voice?.waveform?.joinToString(" "),
        )
    }

    /**
     * A peer-named URL, kept only when it is one the app would fetch remote media from: `https`, a
     * public host, no credentials, within the length the policy allows. Anything else is dropped
     * as it is recorded, and the file is fetched from its other sources or not at all.
     */
    private fun fetchableUrlOrNull(url: String): String? = mobi.giza.compose.network.RemoteMediaPolicy.validateRemoteMediaUrlOrNull(url)
}

/**
 * A voice message's fields only on audio: on a photo they would make the chat list say "Voice
 * message · 0:12" over a picture (docs/voice-messages.md, D2).
 */
private fun VoiceNoteMeta.forMediaType(mediaType: String?): VoiceNoteMeta? =
    takeIf { mediaType?.trim()?.lowercase()?.startsWith("audio/") == true }
