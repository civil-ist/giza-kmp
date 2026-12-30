package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant

/**
 * A conversation with a bitchat user nearby (docs/bluetooth-mesh.md, D14): the third envelope, beside
 * Marmot and NIP-17, and never folded into either. Keyed by the peer's [fingerprint] alone, the
 * SHA-256 of their Noise static key, which is how bitchat knows a person. A `0x53` npub claim is shown
 * and never used to merge this with a Giza room, and a Giza contact who is nearby never appears here.
 *
 * Per profile, because the mesh runs for the active profile only (D4).
 */
@Entity(
    primaryKeys = ["userPublicKey", "fingerprint"],
    foreignKeys = [
        ForeignKey(
            entity = Profile::class,
            parentColumns = ["publicKey"],
            childColumns = ["userPublicKey"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("theirNostrPublicKey")],
)
data class MeshConversation(
    val userPublicKey: HexKey,
    /** Lowercase hex SHA-256 of [noisePublicKey]. */
    val fingerprint: String,
    val noisePublicKey: String,
    /** Their announce's Ed25519 key, which signs their public posts; null until an announce is seen. */
    val signingPublicKey: String? = null,
    /** The announce nickname: theirs to choose and to change, so never proof of anything. */
    val nickname: String,
    /** The npub a Sonar `0x53` claimed (D13). Shown, never trusted, never folded. */
    val claimedNpub: HexKey? = null,
    val favouritedByMe: Boolean = false,
    val favouritedMe: Boolean = false,
    /** The nearby Nostr key their verified `[FAVORITED]` named: where NIP-17 goes once both favourited. */
    val theirNostrPublicKey: HexKey? = null,
    /** What the last favourite notice we sent them said; null for never sent. */
    val favouriteNotified: Boolean? = null,
    /** Local only: nothing from this fingerprint is shown, stored or answered. */
    val blocked: Boolean = false,
    val lastMessageAt: Instant? = null,
    /** The newest message the person has been shown here, by [MeshConversationMessage.id]. */
    val lastReadMessageId: Long? = null,
    val createdAt: Instant,
    val updatedAt: Instant = createdAt,
) {
    /** Both have favourited: out of range, messages go over the internet (D14). */
    val mutualFavourite: Boolean get() = favouritedByMe && favouritedMe && theirNostrPublicKey != null
}

/**
 * One message in a [MeshConversation]: the plan's `ChatMessage.meshMessageId` row, kept apart so no
 * query over Giza's rooms can ever pick it up. [messageId] is bitchat's id; a long message sent in
 * parts (`id`, `id#2` …) is one row under the first part's id.
 */
@Entity(
    foreignKeys = [
        ForeignKey(
            entity = MeshConversation::class,
            parentColumns = ["userPublicKey", "fingerprint"],
            childColumns = ["userPublicKey", "fingerprint"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["userPublicKey", "fingerprint", "messageId", "isMine"], unique = true),
        Index("state"),
        Index("expiresAt"),
    ],
)
data class MeshConversationMessage(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val userPublicKey: HexKey,
    val fingerprint: String,
    val messageId: String,
    val isMine: Boolean,
    val content: String,
    /** Mine: [QUEUED], [SENT], [DELIVERED], [READ] or [FAILED]. Theirs: [RECEIVED], then [READ]. */
    val state: String,
    /**
     * [TRANSPORT_MESH] or [TRANSPORT_NOSTR]. Mine get it before anything is sent and keep it, so a
     * line whose send was cut short, by a crash or a cancellation after the radio or a relay may have
     * taken it, is only ever tried again the same way. Null while queued and not yet tried.
     */
    val transport: String? = null,
    /** The sender's clock: their packet's timestamp, or ours for what we write. */
    val sentAt: Instant,
    val createdAt: Instant,
    /** The person's disappearing policy, on Giza's copy only: bitchat has no expiry (D14). */
    val expiresAt: Instant? = null,
    /**
     * Theirs, when it came split (`id`, `id#2` …): each part's text by its number, as JSON, so a part
     * repeated is not added twice, parts out of order still read in order, and a later part that came
     * first still has a line. [content] is always these joined. Null for a line that came whole.
     */
    val parts: String? = null,
) {
    companion object {
        const val QUEUED = "queued"
        const val SENT = "sent"
        const val DELIVERED = "delivered"
        const val READ = "read"
        const val FAILED = "failed"
        const val RECEIVED = "received"

        const val TRANSPORT_MESH = "mesh"
        const val TRANSPORT_NOSTR = "nostr"
    }
}

/**
 * A post on bitchat's public mesh channel (D15): signed by its sender's announce key, read by everyone
 * nearby, relayed by strangers, and never encrypted. Kept a day, then swept, up to a row cap.
 */
@Entity(
    foreignKeys = [
        ForeignKey(
            entity = Profile::class,
            parentColumns = ["publicKey"],
            childColumns = ["userPublicKey"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["userPublicKey", "senderPeerId", "sentAtMs"], unique = true),
        Index("receivedAt"),
    ],
)
data class MeshBroadcast(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val userPublicKey: HexKey,
    /** The sender's mesh peer id, hex. */
    val senderPeerId: String,
    /** The sender's fingerprint, when their announce was seen: what blocking keys on. */
    val senderFingerprint: String?,
    val nickname: String,
    val content: String,
    val isMine: Boolean,
    val sentAtMs: Long,
    val receivedAt: Instant,
)
