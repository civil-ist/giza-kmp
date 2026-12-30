package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Ignore
import androidx.room3.Index
import androidx.room3.PrimaryKey
import mobi.giza.compose.database.model.traits.LocalStoreEntity
import mobi.giza.compose.database.model.traits.SoftDeletableEntity
import mobi.giza.compose.database.model.traits.TimestampedEntity
import mobi.giza.compose.database.model.traits.UserViewableEntity
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip01Core.tags.people.taggedUsers
import com.vitorpamplona.quartz.nip14Subject.subject
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.nostr.DisappearingMessages

@Entity(
    foreignKeys = [
        ForeignKey(
            entity = GiftWrapSeal::class,
            parentColumns = ["id"],
            childColumns = ["giftWrapSealId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    // A room's reactions and aliases read its payloads by kind (docs/android-performance.md,
    // Phase 1.2).
    indices = [Index("expiresAt"), Index("chatRoomId", "kind")],
)
data class GiftWrapPayload(
    @PrimaryKey
    val id: HexKey,

    /**
     * Sender Public Key
     */
    val publicKey: String,

    val chatRoomId: String,

    /**`
     * Payload Event Kind
     */
    val kind: Kind,

    /**
     * Tags for the unsigned giftwrap
     *
     * [
     *     ["p", "<receiver-1-pubkey>", "<relay-url>"],
     *     ["p", "<receiver-2-pubkey>", "<relay-url>"],
     *     ["e", "<kind-14-id>", "<relay-url>"] // if this is a reply
     *     ["subject", "<conversation-title>"],
     *     // rest of tags...
     *   ]
     *
     *   q tags MAY be used when citing events in the .content with NIP-21.
     */
    val tags: Array<Array<String>>,

    /**
     * content MUST be plain text. Fields id and created_at are required.
     */
    val content: String,
    val quotedEventId: String? = null,

    /**
     * Associated GiftWrapSeal
     */
    val giftWrapSealId: String? = null,

    /**
     * The rumor's `created_at`, and no default: it is part of the rumor's id
     * (docs/message-timestamps.md).
     */
    override val createdAt: Instant,
    override val updatedAt: Instant = createdAt,
    override val savedAt: Instant = Clock.System.now(),
    override val viewedAt: Instant? = null,
    override val deletedAt: Instant? = null, // Who this message should be seen by (used to derive conversationId)

    /**
     * The rumor's NIP-40 `expiration`, or null for never. Read off [tags] by default, so every
     * producer -- and the inbound path, which builds this from an unsealed rumor -- records it
     * without saying so, and the sweeper finds what is due without parsing every row's tags.
     * docs/disappearing-messages.md, D2 and D6.
     */
    val expiresAt: Instant? = DisappearingMessages.expirationOf(tags, createdAt.epochSeconds)?.let { Instant.fromEpochSeconds(it) },
): TimestampedEntity, LocalStoreEntity, UserViewableEntity, SoftDeletableEntity {
    @Ignore
    private val logger = Logger.withTag(TAG)

    fun aggregatedParticipantsPublicKey(): String? = try {
        logger.d("aggregateParticipantsPublicKeys")

        val hexKeySet = participantPTags()

        return ChatRoom.deriveChatRoomId(
            hexKeySet.map { it.pubKey }.toSet()
        )
    } catch (e: Throwable) {
        logger.e("Failed to aggregate participants publicKeys", e)
        return null
    }

    fun participantPTags(relayUrl: NormalizedRelayUrl? = null): Set<PTag> = try {
        val pTags = mutableSetOf(
            PTag(
                pubKey = publicKey,
                relayHint = relayUrl
            )
        )

        pTags.addAll(
            tags.taggedUsers().map {
                it
            }
        )

        // One per person. A PTag's equality includes its relay hint, so a note to self -- whose
        // `p` tag names its author with whatever hint the sender had -- would otherwise yield the
        // author twice, and two Participant rows for one person (docs/notes-to-self.md, Phase 0).
        return pTags.distinctBy { it.pubKey.lowercase() }.toSet()
    } catch (e: Throwable) {
        logger.e("Failed to get pTags", e)
        return emptySet()
    }

    fun parseSubject(): String? {
        return tags.subject()
    }

    /**
     * Canonical NIP-59 rumor ID (`sha256` of `[0, pubKey, createdAt, kind, tags, content]`).
     * Differs from [id] on inbound rows where [GiftWrapSeal.decryptGiftWrapPayload] stored `seal.id`.
     */
    fun rumorEventId(): HexKey = EventHasher.hashId(
        pubKey = publicKey.lowercase(),
        createdAt = createdAt.epochSeconds,
        kind = kind,
        tags = tags,
        content = content,
    ).lowercase()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as GiftWrapPayload

        if (kind != other.kind) return false
        if (id != other.id) return false
        if (publicKey != other.publicKey) return false
        if (!tags.contentDeepEquals(other.tags)) return false
        if (content != other.content) return false
        if (quotedEventId != other.quotedEventId) return false
        if (giftWrapSealId != other.giftWrapSealId) return false
        if (expiresAt != other.expiresAt) return false
        if (createdAt != other.createdAt) return false
        if (updatedAt != other.updatedAt) return false
        if (savedAt != other.savedAt) return false
        if (viewedAt != other.viewedAt) return false
        if (deletedAt != other.deletedAt) return false

        return true
    }

    override fun hashCode(): Int {
        var result = kind
        result = 31 * result + id.hashCode()
        result = 31 * result + publicKey.hashCode()
        result = 31 * result + tags.contentDeepHashCode()
        result = 31 * result + content.hashCode()
        result = 31 * result + (quotedEventId?.hashCode() ?: 0)
        result = 31 * result + (giftWrapSealId?.hashCode() ?: 0)
        result = 31 * result + (expiresAt?.hashCode() ?: 0)
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + updatedAt.hashCode()
        result = 31 * result + savedAt.hashCode()
        result = 31 * result + (viewedAt?.hashCode() ?: 0)
        result = 31 * result + (deletedAt?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "GiftWrapPayload(id=${id.take(8)}…, kind=$kind, room=${chatRoomId.take(8)}…, content=<redacted len=${content.length}>)"

    companion object {
        const val TAG = "GiftWrapPayload"
    }
}