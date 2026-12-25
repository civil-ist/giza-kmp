package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.LinkPreviews

/**
 * A link preview its sender carried in a chat message's rumor, as a receiver accepted it.
 * docs/link-previews.md, Phase 3.
 *
 * Keyed by the rumor rather than the chat line: the rumor's id is what both sides of a
 * conversation hold the message under, and it is set before the line exists. Exactly one of
 * [marmotInnerEventId] and [giftWrapPayloadId] is set, and each cascades, so a message that
 * disappears takes its preview with it. The thumbnail is stored beside the text it belongs to,
 * protected exactly as well, and never written anywhere else.
 */
@Entity(
    foreignKeys = [
        ForeignKey(
            entity = MarmotInnerEvent::class,
            parentColumns = ["id"],
            childColumns = ["marmotInnerEventId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = GiftWrapPayload::class,
            parentColumns = ["id"],
            childColumns = ["giftWrapPayloadId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("marmotInnerEventId"), Index("giftWrapPayloadId")],
)
data class ChatLinkPreview(
    /** The rumor's id: whichever of [marmotInnerEventId] and [giftWrapPayloadId] is set. */
    @PrimaryKey
    val id: HexKey,
    val marmotInnerEventId: HexKey? = null,
    val giftWrapPayloadId: HexKey? = null,

    val url: String,
    val title: String,
    val description: String? = null,
    /** Unix seconds, from the page's `article:published_time`. */
    val publishedAt: Long? = null,

    val imageMime: String? = null,
    val imageBytes: ByteArray? = null,
    val imageWidth: Int? = null,
    val imageHeight: Int? = null,
) {
    val image: LinkPreviews.Image?
        get() {
            val mime = imageMime ?: return null
            val bytes = imageBytes ?: return null
            return LinkPreviews.Image(mime, bytes, imageWidth ?: 0, imageHeight ?: 0)
        }

    override fun equals(other: Any?): Boolean =
        other is ChatLinkPreview && id == other.id && marmotInnerEventId == other.marmotInnerEventId &&
            giftWrapPayloadId == other.giftWrapPayloadId && url == other.url && title == other.title &&
            description == other.description && publishedAt == other.publishedAt &&
            imageMime == other.imageMime && imageWidth == other.imageWidth && imageHeight == other.imageHeight &&
            (imageBytes?.contentEquals(other.imageBytes) ?: (other.imageBytes == null))

    override fun hashCode(): Int =
        (id.hashCode() * 31 + url.hashCode()) * 31 + (imageBytes?.contentHashCode() ?: 0)

    companion object {
        fun of(
            preview: LinkPreviews.LinkPreview,
            marmotInnerEventId: HexKey? = null,
            giftWrapPayloadId: HexKey? = null,
        ): ChatLinkPreview {
            val id = requireNotNull(marmotInnerEventId ?: giftWrapPayloadId) { "A preview belongs to a rumor" }
            require((marmotInnerEventId == null) != (giftWrapPayloadId == null)) { "One rumor, from one table" }
            return ChatLinkPreview(
                id = id,
                marmotInnerEventId = marmotInnerEventId,
                giftWrapPayloadId = giftWrapPayloadId,
                url = preview.url,
                title = preview.title,
                description = preview.description,
                publishedAt = preview.publishedAt,
                imageMime = preview.image?.mime,
                imageBytes = preview.image?.bytes,
                imageWidth = preview.image?.width,
                imageHeight = preview.image?.height,
            )
        }
    }
}
