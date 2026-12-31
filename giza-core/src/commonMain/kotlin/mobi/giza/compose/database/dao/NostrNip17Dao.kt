package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Transaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.time.Instant
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation
import mobi.giza.compose.database.model.ChatMessageNostrEventRelation
import mobi.giza.compose.database.model.ChatMessageRecipient
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GiftWrapMessage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GiftWrapSeal
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.DmRelayRouting
import mobi.giza.compose.nostr.Relays


@Dao
abstract class NostrNip17Dao(
    private val database: mobi.giza.compose.database.GizaDatabase
) {
    val logger = Logger.withTag(TAG)

    /**
     * Stands up a NIP-17 group locally: no MLS group, no key packages, no invites.
     * Membership under NIP-17 *is* the p-tag set on each message, so all that has to
     * exist up front is the room and its participants — the first message carries the
     * membership to everyone else.
     *
     * The id is [ChatRoom.deriveChatRoomId] over the members, the same aggregate the
     * inbound path derives from an arriving gift wrap. That makes it idempotent: two
     * people building the same group land on the same room rather than two.
     */
    @Transaction
    open suspend fun createNip17ChatRoom(
        userPublicKey: HexKey,
        participantPublicKeys: List<HexKey>,
        subject: String? = null,
        description: String? = null,
        relayHint: String? = Relays.DefaultDMRelayList.first().url
    ): LocalChatRoom? {
        val memberPublicKeys = (participantPublicKeys + userPublicKey).toSet()
        val chatRoomId = ChatRoom.deriveChatRoomId(memberPublicKeys)

        logger.d("createNip17ChatRoom: $chatRoomId for ${memberPublicKeys.size} member(s)")

        database.chatRoomDao().findChatRoomById(chatRoomId)?.let { existingChatRoom ->
            logger.i("Chat room $chatRoomId already exists; reusing it")
            val newSubject = if (existingChatRoom.chatRoom.subject.isNullOrBlank() && !subject.isNullOrBlank()) {
                subject
            } else {
                existingChatRoom.chatRoom.subject
            }
            val newDescription = if (existingChatRoom.chatRoom.description.isNullOrBlank() && !description.isNullOrBlank()) {
                description
            } else {
                existingChatRoom.chatRoom.description
            }
            if (newSubject != existingChatRoom.chatRoom.subject || newDescription != existingChatRoom.chatRoom.description) {
                database.chatRoomDao().upsert(
                    existingChatRoom.chatRoom.copy(
                        subject = newSubject,
                        description = newDescription,
                    )
                )
                return database.chatRoomDao().findChatRoomById(chatRoomId)
            }
            return existingChatRoom
        }

        val chatRoom = ChatRoom(
            id = chatRoomId,
            userPublicKey = userPublicKey,
            subject = subject,
            description = description,
            // No MLS state is what marks this a NIP-17 room: `sendChatMessage` reads
            // exactly this to decide between a group event and gift wraps.
            mlsGroupState = null
        )
        database.chatRoomDao().upsert(chatRoom)

        database.participantDao().upsert(
            memberPublicKeys.map { participantPublicKey ->
                Participant(
                    participantPublicKey = participantPublicKey,
                    chatRoomId = chatRoomId,
                    // Each member's own inbox where it is known (docs/nip17-inbox-routing.md, Phase 4).
                    relayHint = DmRelayRouting.inboxHintFor(database, participantPublicKey) ?: relayHint
                )
            }
        )
        mobi.giza.compose.managers.ChatReactionManager.replayStoredNip17Reactions(
            database = database,
            chatRoomId = chatRoomId,
        )

        return database.chatRoomDao().findChatRoomById(chatRoomId)
    }

    @Transaction
    open suspend fun getOrCreateChatRoom(
        chatRoomId: HexKey,
        activeUserPublicKey: HexKey,
        relayHint: String?,
        defaultSubject: String? = null,
        description: String? = null,
        mlsGroupState: String? = null
    ): LocalChatRoom? {
        logger.d("getOrCreateChatRoom: $chatRoomId")


        val hexKeys = setOf(
            activeUserPublicKey,
//            publicKey
        )

        val localChatRoom = database.chatRoomDao().findChatRoomById(chatRoomId)

        if (localChatRoom != null) {
            // TODO: might want to update the mlsGroupState?
            return localChatRoom
        } else {
            val profiles = database.profileDao().getProfileByPublicKeys(hexKeys.toList())

            if (profiles.isNotEmpty()) {
                // Create new chatRoom
                val chatRoom = ChatRoom(
                    id = chatRoomId,
                    userPublicKey = activeUserPublicKey,
                    subject = defaultSubject,
                    mlsGroupState = mlsGroupState,
                    description = description
                )
                database.chatRoomDao().upsert(chatRoom)

                database.participantDao().upsert(
                    profiles.map {
                        Participant(
                            participantPublicKey = it.publicKey,
                            chatRoomId = chatRoomId,
                            // Each member's own inbox where it is known (docs/nip17-inbox-routing.md, Phase 4).
                            relayHint = DmRelayRouting.inboxHintFor(database, it.publicKey) ?: relayHint
                        )
                    }
                )
                if (mlsGroupState == null) {
                    mobi.giza.compose.managers.ChatReactionManager.replayStoredNip17Reactions(
                        database = database,
                        chatRoomId = chatRoomId,
                    )
                }

                return LocalChatRoom(
                    chatRoom = chatRoom
                )
            }
        }

        return null
    }

    @Transaction
    open suspend fun persistAndBroadcastGiftWrap(
        giftWrapPayload: GiftWrapPayload,
        sealedRumorEvent: SealEvent,
        giftWrapEvent: GiftWrapEvent,
        receiverPublicKey: PTag
    ) {
        // Guard before persistence or broadcast queueing so direct callers cannot ship a local-only payload.
        mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(giftWrapPayload.kind, "a gift wrap")
        val nostrEvent = NostrEvent(
            id = giftWrapEvent.id,
            content = giftWrapEvent.content,
            createdAt = Instant.fromEpochSeconds(giftWrapEvent.createdAt),
            sig = giftWrapEvent.sig,
            pubKey = giftWrapEvent.pubKey,
            tags = giftWrapEvent.tags,
            kind = giftWrapEvent.kind
        )
        logger.d("NostrEvent: id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind}")

        database.nostrEventDao().insert(nostrEvent)

        val chatMessage = database.chatMessageDao().getChatMessagesByGiftWrapPayloadId(giftWrapPayload.id)

        logger.d("chatMessage: id=${chatMessage?.id}")
        chatMessage?.let {
            database.chatMessageNostrEventRelationDao().upsert(
                ChatMessageNostrEventRelation(
                    chatMessageId = it.id,
                    nostrEventId = nostrEvent.id
                )
            )
            // Who this wrap is for, unless it is the sender's own copy: that one is sent so other
            // devices have the message, and never counts towards it being sent
            // (docs/delivery-receipts.md, D2).
            val recipient = receiverPublicKey.pubKey.lowercase()
            if (it.isUserMessage && recipient != it.senderPublicKey.lowercase()) {
                database.chatMessageRecipientDao().insertAll(
                    listOf(
                        ChatMessageRecipient(
                            chatMessageId = it.id,
                            recipientPublicKey = recipient,
                            wrapNostrEventId = nostrEvent.id,
                        )
                    )
                )
            }
            // The same wrap, owed to the recipient over the Bluetooth mesh too, in this transaction
            // (docs/bluetooth-mesh.md, D6). The relay rows below are untouched.
            database.meshHandoffDao().insertAll(
                mobi.giza.compose.mesh.carrier.MeshHandoffPlanner.plan(
                    nostrEventId = nostrEvent.id,
                    recipients = listOf(recipient),
                    senderPublicKey = it.senderPublicKey,
                    chatMessageId = it.id,
                    isUserMessage = it.isUserMessage,
                    tags = giftWrapEvent.tags,
                    nowSeconds = kotlin.time.Clock.System.now().epochSeconds,
                    meshOn = database.meshPreferencesDao().get(it.senderPublicKey)?.enabled == true,
                    eventJsonBytes = giftWrapEvent.toJson().encodeToByteArray().size,
                )
            )
        }

        // Broadcast to the default DM relays and the recipient's verified inbox; with the inbox
        // unknown, InboxRedelivery sends it on once it is found (docs/nip17-inbox-routing.md).
        val targets = DmRelayRouting.targetsFor(database, receiverPublicKey.pubKey)
        val targetRelays = targets.relays
        logger.d("Broadcast gift wrap ${nostrEvent.id.take(8)}… for ${receiverPublicKey.pubKey.take(8)}… (inbox ${if (targets.inboxKnown) "known" else "unknown"}) to ${targetRelays.map { it.url }}")

        targetRelays.forEach { relayUrl ->
            logger.d("Submit BroadcastNostrEventRequest to $relayUrl")
            val broadcastNostrEventRequestIds = database.broadcastNostrEventRequestDao().insert(
                listOf(
                    BroadcastNostrEventRequest(
                        nostrEventId = nostrEvent.id,
                        relayURL = relayUrl.url
                    )
                )
            )

            chatMessage?.let {
                broadcastNostrEventRequestIds.forEach {
                    database.chatMessageBroadcastNostrEventRequestRelationDao().upsert(
                        ChatMessageBroadcastNostrEventRequestRelation(
                            chatMessageId = chatMessage.id,
                            broadcastNostrEventRequestId = it
                        )
                    )
                }
            }
        }


        logger.d("Insert gift wrap in DB")
        database.giftWrapMessageDao().upsert(
            GiftWrapMessage(
                id = giftWrapEvent.id,
                nostrEventId = nostrEvent.id,
                content = giftWrapEvent.content,
                createdAt = Instant.fromEpochSeconds(giftWrapEvent.createdAt),
                signature = giftWrapEvent.sig,
                publicKey = giftWrapEvent.pubKey,
                kind = giftWrapEvent.kind,
                receiverPublicKey = receiverPublicKey.pubKey,
                receiverRelayHit = receiverPublicKey.relayHint?.url,
                // Linked to what it carries, so the sweeper deletes this wrap with its payload and
                // never before it; dropped here when the payload is (docs/disappearing-messages.md, D6).
                giftWrapPayloadId = giftWrapPayload.id,
                expiresAt = giftWrapPayload.expiresAt,
            )
        )

        database.giftWrapSealDao().upsert(
            GiftWrapSeal(
                id = sealedRumorEvent.id,
                publicKey = sealedRumorEvent.pubKey,
                content = sealedRumorEvent.content,
                kind = sealedRumorEvent.kind,
                tags = sealedRumorEvent.tags,
                signature = sealedRumorEvent.sig,
                giftWrapMessageId = giftWrapEvent.id
            )
        )
        logger.d("persistAndBroadcastGiftWrap done")

        if (giftWrapPayload.giftWrapSealId == null) {
            // Only update the giftWrapPayload.giftWrapSealId on the first seal...
            database.giftWrapPayloadDao().upsert(
                giftWrapPayload.copy(
                    giftWrapSealId = sealedRumorEvent.id
                )
            )
            logger.d("GiftWrap now sealed: ${giftWrapPayload.id}")
        }

    }

    companion object {
        const val TAG = "NostrNip17Dao"
    }
}