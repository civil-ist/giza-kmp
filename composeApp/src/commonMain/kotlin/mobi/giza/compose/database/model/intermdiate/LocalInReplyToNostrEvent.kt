package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Relation
import mobi.giza.compose.extensions.toFormattedTimeAndDateString

data class LocalInReplyToNostrEvent(
    @Embedded val inReplyToRelation: mobi.giza.compose.database.model.InReplyToRelation,

    @Relation(
        parentColumns = ["inReplyToNostrEventId"],
        entityColumns = ["id"]
    )
    val nostrEvent: mobi.giza.compose.database.model.NostrEvent,

    @Relation(
        parentColumns = ["inReplyToProfilePublicKey"],
        entityColumns = ["publicKey"]
    )
    val profile: mobi.giza.compose.database.model.Profile?,

    @Relation(
        entity = mobi.giza.compose.database.model.Mention::class,
        parentColumns = ["inReplyToNostrEventId"],
        entityColumns = ["mentioningNostrEventId"],
    )
    val mentionedProfiles: List<LocalMention> = emptyList(),
) {
}
