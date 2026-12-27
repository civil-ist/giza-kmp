package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Relation

data class LocalBroadcastNostrEventRequest(
    @Embedded val broadcastNostrEventRequest: mobi.giza.compose.database.model.BroadcastNostrEventRequest,

    /**
     * Null while the request is read without its event, which Curare's broadcast pump has seen
     * happen (its F8). Non-null, Room threw instead, and the throw ended the pump for the rest of the
     * session -- see BroadcastQueueOrphanJvmTest. Null here is a request that waits: the queries over
     * it re-run when NostrEvent changes.
     */
    @Relation(
        parentColumns = ["nostrEventId"],
        entityColumns = ["id"]
    )
    val nostrEvent: mobi.giza.compose.database.model.NostrEvent?,
)
