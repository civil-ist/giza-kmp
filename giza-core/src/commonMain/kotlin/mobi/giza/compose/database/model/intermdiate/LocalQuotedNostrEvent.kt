package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Relation
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.QuotedRelation

data class LocalQuotedNostrEvent(
    @Embedded val quotedRelation: mobi.giza.compose.database.model.QuotedRelation,

    @Relation(
        parentColumns = ["quotedNostrEventId"],
        entityColumns = ["id"]
    )
    val nostrEvent: mobi.giza.compose.database.model.NostrEvent,

    @Relation(
        parentColumns = ["quotedProfilePublicKey"],
        entityColumns = ["publicKey"]
    )
    val profile: mobi.giza.compose.database.model.Profile?,

    @Relation(
        entity = mobi.giza.compose.database.model.Mention::class,
        parentColumns = ["quotedNostrEventId"],
        entityColumns = ["mentioningNostrEventId"],
    )
    val mentionedProfiles: List<LocalMention> = emptyList(),
) {
}
