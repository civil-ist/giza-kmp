package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Relation
import mobi.giza.compose.database.model.Post
import mobi.giza.compose.database.model.Profile

data class LocalPost(
    @Embedded val post: Post,
    @Relation(
        parentColumns = ["profilePublicKey"],
        entityColumns = ["publicKey"]
    )
    val profile: Profile
)
