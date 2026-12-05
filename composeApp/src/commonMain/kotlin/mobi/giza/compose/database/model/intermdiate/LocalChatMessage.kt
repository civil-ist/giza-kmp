package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Junction
import androidx.room3.Relation
import mobi.giza.compose.database.model.BroadcastStatus

data class LocalChatMessage(
    @Embedded val chatMessage: mobi.giza.compose.database.model.ChatMessage,

    @Relation(
        parentColumns = ["senderPublicKey"],
        entityColumns = ["publicKey"]
    )
    val profile: mobi.giza.compose.database.model.Profile?,

    @Relation(
        parentColumns = ["id"],
        entityColumns = ["chatMessageId"]
    )
    val chatMessageBroadcastNostrEventReceiptRelation: mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation? = null,


    @Relation(
        parentColumns = ["id"],
        entityColumns = ["chatMessageId"]
    )
    val chatMessageBroadcastNostrEventRequestRelation: mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation? = null,

    @Relation(
        parentColumns = ["id"],
        entityColumns = ["id"],
        associateBy = Junction(
            value = mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation::class,
            parentColumns = ["chatMessageId"],
            entityColumns = ["broadcastNostrEventRequestId"],
        )
    )
    val broadcastNostrEventRequests: List<mobi.giza.compose.database.model.BroadcastNostrEventRequest> = emptyList(),

    @Relation(
        parentColumns = ["id"],
        entityColumns = ["chatMessageId"]
    )
    val chatMessageNostrEventRelation: mobi.giza.compose.database.model.ChatMessageNostrEventRelation? = null,
) {
    /**
     * True when no relay accepted this message and every queued broadcast request ended in a
     * terminal [BroadcastStatus.REJECTED] refusal (e.g., `blocked:`, `invalid:`, `restricted:`).
     */
    val isBroadcastRejectedEverywhere: Boolean
        get() = chatMessageBroadcastNostrEventReceiptRelation == null &&
            broadcastNostrEventRequests.isNotEmpty() &&
            broadcastNostrEventRequests.all { it.status == BroadcastStatus.REJECTED }
}
