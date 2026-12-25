package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Relation
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import com.vitorpamplona.quartz.nip01Core.core.HexKey

data class LocalNostrEvent(
    @Embedded val nostrEvent: mobi.giza.compose.database.model.NostrEvent,

    @Relation(
        parentColumns = ["pubKey"],
        entityColumns = ["publicKey"]
    )
    val profile: mobi.giza.compose.database.model.Profile?,

    @Relation(
        entity = mobi.giza.compose.database.model.RepostedRelation::class,
        parentColumns = ["id"],
        entityColumns = ["repostingNostrEventId"]
    )
    val localRepostedNostrEvent: LocalRepostedNostrEvent? = null,

    @Relation(
        entity = mobi.giza.compose.database.model.QuotedRelation::class,
        parentColumns = ["id"],
        entityColumns = ["quotingNostrEventId"]
    )
    val localQuotedNostrEvent: LocalQuotedNostrEvent? = null,

    @Relation(
        entity = mobi.giza.compose.database.model.InReplyToRelation::class,
        parentColumns = ["id"],
        entityColumns = ["replyingNostrEventId"]
    )
    val localInReplyToNostrEvent: LocalInReplyToNostrEvent? = null,

    @Relation(
        entity = mobi.giza.compose.database.model.Mention::class,
        parentColumns = ["id"],
        entityColumns = ["mentioningNostrEventId"],
    )
    val mentionedProfiles: List<LocalMention> = emptyList(),
) {
}
