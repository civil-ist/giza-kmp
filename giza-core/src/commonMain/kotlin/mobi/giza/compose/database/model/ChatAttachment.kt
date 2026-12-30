package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * One file attached to a chat message, sent or received. docs/p2p-media-webtorrent.md, Phase 2.
 *
 * A message carries its attachments as `imeta` tags (encrypted-media-v2, in a Marmot room) or as
 * one kind-15 file message (NIP-17); [position] is the attachment's order in its message. The
 * hashes and the nonce are what the tag said, and are checked again after every fetch.
 *
 * No key is kept here. A Marmot attachment's key is derived from the epoch's retained exporter
 * secret (`MarmotRetainedEpochSecret`, encrypted at rest); a NIP-17 attachment's is in the kind-15
 * message it came in, and is read from there when the file is decrypted.
 */
@Entity(
    foreignKeys = [
        ForeignKey(
            entity = ChatRoom::class,
            parentColumns = ["id"],
            childColumns = ["chatRoomId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    primaryKeys = ["messageEventId", "position"],
    indices = [
        Index("chatRoomId"),
        Index("infoHash"),
        Index("seedingEndsAt"),
        Index("messageExpiresAt"),
    ],
)
data class ChatAttachment(
    /** The id of the rumor or inner event that carried the attachment, lowercase hex. */
    val messageEventId: HexKey,
    val position: Int,
    val chatRoomId: String,
    /** Whether this device sent it, and so holds the torrent's only copy until someone fetches it. */
    val isOwn: Boolean,
    val scheme: Scheme,
    /** The canonical media type, exactly as it went into key derivation. */
    val mediaType: String,
    val filename: String,
    val plaintextSha256: HexKey,
    val ciphertextSha256: HexKey,
    /** The 12-byte AEAD nonce (encrypted-media-v2) or the AES-GCM nonce (kind 15), hex. */
    val nonceHex: String,
    val dim: String? = null,
    val thumbhash: String? = null,
    /**
     * The MLS epoch whose media secret keys a Marmot attachment: the one its message arrived in,
     * or, for one this device sent, the one it was encrypted under, which its message has to go
     * out in. Null for a NIP-17 attachment.
     */
    val epoch: Long? = null,
    /** The torrent's v1 infohash, hex, when the sender seeded one (D3). */
    val infoHash: String? = null,
    /** The sender's own `.torrent`, kept so seeding survives a restart. Null on a receiver. */
    val torrentFile: ByteArray? = null,
    /** The Blossom copy, when there is one (D5). */
    val blossomUrl: String? = null,
    /**
     * The throwaway key that signed the Blossom upload, hex, kept so the copy can be deleted when
     * the message expires (D9). It authorizes deleting one blob of ciphertext and nothing else.
     */
    val blossomUploadKeyHex: String? = null,
    /**
     * The server this device's Blossom copy was uploaded to, and so where it is deleted from. The
     * descriptor's URL in [blossomUrl] may name another host, a CDN in front of it. Null for a copy
     * someone else put up, and for one recorded before this was kept.
     */
    val blossomServer: String? = null,
    /**
     * When this attachment began to go: its files are deleted at once, and the row stays while
     * this device's Blossom copy has not yet been deleted, to be tried again, for a while.
     */
    val removalStartedAt: Instant? = null,
    /** Whether the sender's Blossom upload failed, which the attachment shows (D8). */
    val blossomFailed: Boolean = false,
    /** The decrypted file on this device, when it has it. */
    val localPath: String? = null,
    val state: State = State.PENDING,
    val sentAt: Instant = Clock.System.now(),
    /** When this device stops seeding (D9), or null when it has nothing to seed. */
    val seedingEndsAt: Instant? = null,
    /**
     * When the carrying message expires, or null for one that does not: the rumor's `expiration`
     * in a NIP-17 room, the kind-445 event's (the group's retention) in a Marmot room. Then the
     * file, its torrent and any Blossom copy this device put there all go (D9).
     */
    val messageExpiresAt: Instant? = null,
    /**
     * A voice message's length in whole seconds, as its `duration` field said, after the bounds a
     * receiver checks. Null for any other file. docs/voice-messages.md, D2 and D8.
     */
    val durationSeconds: Int? = null,
    /** A voice message's `waveform` field, space-separated values from 0 to 100; null as [durationSeconds]. */
    val waveform: String? = null,
    /** When this device first played it; never sent. docs/voice-messages.md, D6. */
    val playedAt: Instant? = null,
) {
    enum class Scheme {
        /** A Marmot room: encrypted-media-v2, keyed by the message's epoch. */
        ENCRYPTED_MEDIA_V2,

        /** A NIP-17 room: a kind-15 file message with its own random AES-GCM key. */
        NIP17_AES_GCM,
    }

    enum class State {
        /** Recorded, not yet fetched. */
        PENDING,

        /** Being fetched from a peer or a server. */
        FETCHING,

        /** Decrypted and on disk at [localPath]. */
        AVAILABLE,

        /** No locator this device can use, or every source failed for now. */
        UNAVAILABLE,

        /** Fetched bytes that did not hash or decrypt to what the tag said. */
        FAILED,
    }

    override fun toString(): String =
        "ChatAttachment(message=${messageEventId.take(8)}…, position=$position, state=$state, own=$isOwn)"
}

/** The voice message this attachment is, when its message said so. docs/voice-messages.md, D2. */
val ChatAttachment.voiceNote: mobi.giza.compose.nostr.media.voice.VoiceNoteMeta?
    get() = mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.parse(durationSeconds?.toString(), waveform)

/**
 * Whether the voice player can play it: Ogg Opus, which is all it decodes (docs/voice-messages.md,
 * D3). Other audio, an MP3 or a voice message another client recorded as M4A, is a file to save.
 */
val ChatAttachment.isOggOpus: Boolean
    get() = mediaType.substringBefore(';').trim().lowercase() in OGG_OPUS_MEDIA_TYPES

private val OGG_OPUS_MEDIA_TYPES = setOf("audio/ogg", "audio/opus")
