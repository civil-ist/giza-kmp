package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Junction
import androidx.room3.Relation
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.nostr.DeliveryStatus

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

    /** Every relay acknowledgement of this message's events, one per event and relay. */
    @Relation(
        parentColumns = ["id"],
        entityColumns = ["id"],
        associateBy = Junction(
            value = mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation::class,
            parentColumns = ["chatMessageId"],
            entityColumns = ["broadcastNostrEventReceiptId"],
        )
    )
    val broadcastNostrEventReceipts: List<mobi.giza.compose.database.model.BroadcastNostrEventReceipt> = emptyList(),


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

    /** Who a message this device sent was for, never the sender (docs/delivery-receipts.md, D3). */
    @Relation(
        parentColumns = ["id"],
        entityColumns = ["chatMessageId"]
    )
    val recipients: List<mobi.giza.compose.database.model.ChatMessageRecipient> = emptyList(),

    /** A link preview carried in a Marmot rumor (docs/link-previews.md, Phase 3). */
    @Relation(
        parentColumns = ["marmotInnerEventId"],
        entityColumns = ["marmotInnerEventId"]
    )
    val marmotLinkPreview: mobi.giza.compose.database.model.ChatLinkPreview? = null,

    /** A link preview carried in a NIP-17 rumor. */
    @Relation(
        parentColumns = ["giftWrapPayloadId"],
        entityColumns = ["giftWrapPayloadId"]
    )
    val giftWrapLinkPreview: mobi.giza.compose.database.model.ChatLinkPreview? = null,

    // Last, so the components before them keep their numbers for code built against the old class.

    /** Arrivals of this line's event over the Bluetooth mesh (docs/bluetooth-mesh.md, D7). */
    @Relation(
        parentColumns = ["id"],
        entityColumns = ["nostrEventId"],
        associateBy = Junction(
            value = mobi.giza.compose.database.model.ChatMessageNostrEventRelation::class,
            parentColumns = ["chatMessageId"],
            entityColumns = ["nostrEventId"],
        )
    )
    val meshArrivals: List<mobi.giza.compose.database.model.NostrEventArrival> = emptyList(),

    /** What this line owes, or owed, its recipients over the mesh (D6). */
    @Relation(
        parentColumns = ["id"],
        entityColumns = ["chatMessageId"]
    )
    val meshHandoffs: List<mobi.giza.compose.database.model.MeshHandoff> = emptyList(),
) {
    /** The constructor from before the mesh's two relations, for code built against it (D13). */
    @androidx.room3.Ignore
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        chatMessage: mobi.giza.compose.database.model.ChatMessage,
        profile: mobi.giza.compose.database.model.Profile?,
        chatMessageBroadcastNostrEventReceiptRelation: mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation? = null,
        broadcastNostrEventReceipts: List<mobi.giza.compose.database.model.BroadcastNostrEventReceipt> = emptyList(),
        chatMessageBroadcastNostrEventRequestRelation: mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation? = null,
        broadcastNostrEventRequests: List<mobi.giza.compose.database.model.BroadcastNostrEventRequest> = emptyList(),
        chatMessageNostrEventRelation: mobi.giza.compose.database.model.ChatMessageNostrEventRelation? = null,
        recipients: List<mobi.giza.compose.database.model.ChatMessageRecipient> = emptyList(),
        marmotLinkPreview: mobi.giza.compose.database.model.ChatLinkPreview? = null,
        giftWrapLinkPreview: mobi.giza.compose.database.model.ChatLinkPreview? = null,
    ) : this(
        chatMessage, profile, chatMessageBroadcastNostrEventReceiptRelation, broadcastNostrEventReceipts,
        chatMessageBroadcastNostrEventRequestRelation, broadcastNostrEventRequests, chatMessageNostrEventRelation,
        recipients, marmotLinkPreview, giftWrapLinkPreview, emptyList(), emptyList(),
    )

    /** The copy from before the mesh's two relations, for code built against it (D13). */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        chatMessage: mobi.giza.compose.database.model.ChatMessage = this.chatMessage,
        profile: mobi.giza.compose.database.model.Profile? = this.profile,
        chatMessageBroadcastNostrEventReceiptRelation: mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation? = this.chatMessageBroadcastNostrEventReceiptRelation,
        broadcastNostrEventReceipts: List<mobi.giza.compose.database.model.BroadcastNostrEventReceipt> = this.broadcastNostrEventReceipts,
        chatMessageBroadcastNostrEventRequestRelation: mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation? = this.chatMessageBroadcastNostrEventRequestRelation,
        broadcastNostrEventRequests: List<mobi.giza.compose.database.model.BroadcastNostrEventRequest> = this.broadcastNostrEventRequests,
        chatMessageNostrEventRelation: mobi.giza.compose.database.model.ChatMessageNostrEventRelation? = this.chatMessageNostrEventRelation,
        recipients: List<mobi.giza.compose.database.model.ChatMessageRecipient> = this.recipients,
        marmotLinkPreview: mobi.giza.compose.database.model.ChatLinkPreview? = this.marmotLinkPreview,
        giftWrapLinkPreview: mobi.giza.compose.database.model.ChatLinkPreview? = this.giftWrapLinkPreview,
    ): LocalChatMessage = copy(
        chatMessage = chatMessage, profile = profile,
        chatMessageBroadcastNostrEventReceiptRelation = chatMessageBroadcastNostrEventReceiptRelation,
        broadcastNostrEventReceipts = broadcastNostrEventReceipts,
        chatMessageBroadcastNostrEventRequestRelation = chatMessageBroadcastNostrEventRequestRelation,
        broadcastNostrEventRequests = broadcastNostrEventRequests,
        chatMessageNostrEventRelation = chatMessageNostrEventRelation, recipients = recipients,
        marmotLinkPreview = marmotLinkPreview, giftWrapLinkPreview = giftWrapLinkPreview,
        meshArrivals = meshArrivals, meshHandoffs = meshHandoffs,
    )

    /** It came in over the mesh, or a recipient's device acknowledged it over the mesh (D8). */
    val travelledOverMesh: Boolean
        get() = meshArrivals.isNotEmpty() ||
            meshHandoffs.any { it.state == mobi.giza.compose.database.model.MeshHandoff.DELIVERED }

    /** The preview to draw under this line, from whichever rumor it came in. */
    val linkPreview: mobi.giza.compose.database.model.ChatLinkPreview?
        get() = marmotLinkPreview ?: giftWrapLinkPreview

    /**
     * True when no relay accepted this message and every queued broadcast request ended in a
     * terminal [BroadcastStatus.REJECTED] refusal (e.g., `blocked:`, `invalid:`, `restricted:`).
     */
    val isBroadcastRejectedEverywhere: Boolean
        get() = chatMessageBroadcastNostrEventReceiptRelation == null &&
            broadcastNostrEventRequests.isNotEmpty() &&
            broadcastNostrEventRequests.all { it.status == BroadcastStatus.REJECTED }

    private val acceptedEventIds: Set<String>
        get() = broadcastNostrEventReceipts.filter { it.isAccepted }.mapTo(HashSet()) { it.nostrEventId }

    private val attempts: List<DeliveryStatus.Attempt>
        get() = broadcastNostrEventRequests.map { DeliveryStatus.Attempt(it.nostrEventId, it.status) }

    private fun mobi.giza.compose.database.model.ChatMessageRecipient.asRecipient() =
        DeliveryStatus.Recipient(recipientPublicKey, wrapNostrEventId, confirmed = confirmedAt != null)

    /** What the bubble shows under a message this device sent (docs/delivery-receipts.md, D1). */
    val deliveryStatus: DeliveryStatus
        get() = DeliveryStatus.of(
            recipients = recipients.map { it.asRecipient() },
            sharedEventId = chatMessage.marmotGroupEventId,
            acceptedEventIds = acceptedEventIds,
            attempts = attempts,
            // An own NIP-17 line linked to a wrap with no send attempt here came in from a relay:
            // another device of the user's wrote it. A line this device sent gets its attempts in
            // the same step that links it. A Marmot line's link is to its kind 445, and says
            // nothing of the kind.
            arrivedFromRelay = chatMessage.isUserMessage &&
                chatMessage.giftWrapPayloadId != null &&
                chatMessage.marmotGroupEventId == null &&
                chatMessageNostrEventRelation != null,
        )

    /** Where each recipient's copy has got to, for the message info sheet. */
    val recipientLegs: List<Pair<mobi.giza.compose.database.model.ChatMessageRecipient, DeliveryStatus.Leg>>
        get() {
            val accepted = acceptedEventIds
            val tried = attempts
            return recipients.map { it to DeliveryStatus.legOf(it.asRecipient(), chatMessage.marmotGroupEventId, accepted, tried) }
        }

    /**
     * The relay attempts that reach someone: every attempt but the sender's own NIP-17 copy, or
     * every attempt for a message sent before its recipients were recorded.
     */
    val recipientAttempts: List<mobi.giza.compose.database.model.BroadcastNostrEventRequest>
        get() {
            if (recipients.isEmpty()) return broadcastNostrEventRequests
            val reaching = recipients.mapNotNullTo(HashSet()) { it.wrapNostrEventId } + listOfNotNull(chatMessage.marmotGroupEventId)
            return broadcastNostrEventRequests.filter { it.nostrEventId in reaching }
        }
}
