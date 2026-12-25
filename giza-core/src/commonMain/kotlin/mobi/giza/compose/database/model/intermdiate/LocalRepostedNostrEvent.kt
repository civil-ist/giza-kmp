package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Relation
import mobi.giza.compose.extensions.toFormattedTimeAndDateString

data class LocalRepostedNostrEvent(
    @Embedded val repostedRelation: mobi.giza.compose.database.model.RepostedRelation,

    @Relation(
        parentColumns = ["repostedNostrEventId"],
        entityColumns = ["id"]
    )
    val nostrEvent: mobi.giza.compose.database.model.NostrEvent,

    @Relation(
        parentColumns = ["repostedProfilePublicKey"],
        entityColumns = ["publicKey"]
    )
    val profile: mobi.giza.compose.database.model.Profile?,

    @Relation(
        entity = mobi.giza.compose.database.model.Mention::class,
        parentColumns = ["repostedNostrEventId"],
        entityColumns = ["mentioningNostrEventId"],
    )
    val mentionedProfiles: List<LocalMention> = emptyList(),
) {
}
