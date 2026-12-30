package mobi.giza.compose.database.model.intermdiate

import androidx.room3.Embedded
import androidx.room3.Relation
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.extensions.shortened
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.title
import mobi.giza.compose.nostr.NotesToSelf

data class LocalChatRoom(
    @Embedded val chatRoom: ChatRoom,

    @Relation(
        entity = Participant::class,
        parentColumns = ["id"],
        entityColumns = ["chatRoomId"],
    )
    val localParticipants: List<LocalParticipant> = emptyList(),

    /**
     * The room's newest line, or null for a room nothing has been said in yet.
     *
     * Only the chat-list queries fill this in; every other way of getting a room
     * leaves it null rather than paying for a join no screen reads. So a null here
     * means "not asked for" as often as it means "nothing said", which is why
     * nothing hangs a decision on it beyond what to draw.
     */
    @Embedded(prefix = "lastMessage_")
    val lastChatMessage: ChatRoomLastMessage? = null,
    /**
     * The addresses this room's kind:445 traffic travels under. Empty for a room from
     * before the table, which is addressed by its own id -- see [routingId].
     */
    @Relation(
        entity = MarmotRouting::class,
        parentColumns = ["id"],
        entityColumns = ["chatRoomId"],
    )
    val routings: List<MarmotRouting> = emptyList(),
) {
    /** One active account per npub, regardless of how many MLS device leaves it holds. */
    val accountParticipants: List<LocalParticipant>
        get() = localParticipants
            .filter { it.participant.deletedAt == null }
            .distinctBy { it.participant.participantPublicKey.lowercase() }

    /**
     * The `h` tag to stamp on what this room sends now: its current routing id, or its
     * own id when it has none recorded. See [MarmotRouting].
     */
    val routingId: HexKey
        get() = routings.filter { it.isActive }.maxByOrNull { it.activeFromEpoch }?.routingId ?: chatRoom.id

    /**
     * Every address this room has ever been reachable at, current first, for the
     * filters that fetch its history. A room with no row is its own one address.
     */
    val routingIds: List<HexKey>
        get() = routings.sortedByDescending { it.activeFromEpoch }.map { it.routingId }.ifEmpty { listOf(chatRoom.id) }

    /** Whether this is its owner's notes to self (docs/notes-to-self.md). */
    val isNotesToSelf: Boolean
        get() = NotesToSelf.isNotesToSelf(chatRoom)

    /**
     * One line saying what was last said here, under the room's name in the chat list.
     *
     * A quieter echo of how the transcript renders that same line, so the two never
     * disagree about what a room's newest activity was.
     */

    /**
     * The room's newest line as a single line of text, or null if there is none.
     *
     * Follows the transcript's own dispatch, for the same reasons it does:
     *
     * - a ritual, chronicle or membership line is nobody's words. The authored ones
     *   have content written as a predicate for an actor's name, so they get that name
     *   in front; the rest are whole sentences already and stand alone. Prefixing "a
     *   shared key ceremony started" with a member would read as them having announced
     *   it, and prefixing "Invited Bob to the group" with one reads as them saying it.
     * - a private message this device cannot open has no words to show. Saying that a
     *   private message was sent, and to whom, is all the group can learn from the line
     *   and all the preview should claim.
     * - anything else is somebody's words, prefixed with who said them -- except in a
     *   two-person room, where the only other name is already the row's title.
     */
    fun lastChatMessagePreviewText(): String? = lastChatMessagePreviewText(emptyMap())

    fun lastChatMessagePreviewText(
        extraProfiles: Map<HexKey, Profile>,
        /** The catalogue's "Voice message", which a line that is one reads as, with its length. */
        voiceMessageWord: String = "Voice message",
    ): String? {
        val lastChatMessage = lastChatMessage ?: return null

        if (lastChatMessage.messageType in ChatMessage.DKG_TYPES ||
            lastChatMessage.messageType in ChatMessage.FROST_TYPES ||
            lastChatMessage.messageType in ChatMessage.SHARE_REFRESH_TYPES ||
            lastChatMessage.messageType in ChatMessage.STORED_SECRET_TYPES ||
            lastChatMessage.messageType in ChatMessage.CHRONICLE_TYPES ||
            lastChatMessage.messageType in ChatMessage.MEMBERSHIP_TYPES ||
            lastChatMessage.messageType in ChatMessage.SUBGROUP_TYPES ||
            lastChatMessage.messageType in ChatMessage.GROUP_IDENTITY_TYPES
        ) {
            val isAuthored = lastChatMessage.messageType in ChatMessage.DKG_AUTHORED_TYPES ||
                lastChatMessage.messageType in ChatMessage.SHARE_REFRESH_AUTHORED_TYPES ||
                lastChatMessage.messageType in ChatMessage.STORED_SECRET_AUTHORED_TYPES ||
                lastChatMessage.messageType in ChatMessage.FROST_AUTHORED_TYPES

            return if (isAuthored) {
                "${nameFor(lastChatMessage.senderPublicKey, extraProfiles)} ${lastChatMessage.content}"
            } else {
                lastChatMessage.content
            }
        }

        if (lastChatMessage.messageType == ChatMessage.TYPE_VOICE_CALL) {
            return mobi.giza.compose.calls.CallLines.previewText(lastChatMessage.content)
        }

        if (lastChatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL) {
            val summary = mobi.giza.compose.nostr.AgentApprovals.previewText(lastChatMessage.content)
            return "${nameFor(lastChatMessage.senderPublicKey, extraProfiles)}: $summary"
        }

        if (lastChatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL_REPLY) {
            val summary = mobi.giza.compose.nostr.AgentApprovals.replyPreviewText(lastChatMessage.content)
            return if (lastChatMessage.isUserMessage) {
                "You: $summary"
            } else {
                "${nameFor(lastChatMessage.senderPublicKey, extraProfiles)}: $summary"
            }
        }

        if (lastChatMessage.messageType == ChatMessage.TYPE_DIRECT_MESSAGE &&
            lastChatMessage.content.isBlank()
        ) {
            return "${nameFor(lastChatMessage.senderPublicKey, extraProfiles)} sent a private message to " +
                nameFor(lastChatMessage.directMessageRecipientPublicKey, extraProfiles)
        }

        val isGroup = chatRoom.title != null || accountParticipants.count {
            !it.participant.participantPublicKey.equals(chatRoom.userPublicKey, ignoreCase = true)
        } > 1

        val voiceSeconds = lastChatMessage.voiceDurationSeconds
        val preview = if (voiceSeconds != null && lastChatMessage.content.isBlank()) {
            voiceMessageWord + " · " + mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.clock(voiceSeconds)
        } else {
            mobi.giza.compose.nostr.ChatMentions.replaceMentionsPlainText(
                text = mobi.giza.compose.nostr.LinkPreviews.chatListText(
                    lastChatMessage.content,
                    lastChatMessage.linkPreviewTitle,
                ),
                resolveName = { pubkey -> nameFor(pubkey, extraProfiles) },
            )
        }

        return when {
            // Every note is the user's own, so "You:" would only be noise.
            isNotesToSelf -> preview
            lastChatMessage.isUserMessage -> "You: $preview"
            isGroup -> "${nameFor(lastChatMessage.senderPublicKey, extraProfiles)}: $preview"
            else -> preview
        }
    }

    /** "someone" for a message with no recipient -- which no direct message has. */
    private fun nameFor(publicKey: HexKey?, extraProfiles: Map<HexKey, Profile>): String {
        if (publicKey == null) return "someone"
        if (publicKey.equals(chatRoom.userPublicKey, ignoreCase = true)) return "You"
        val participantProfile = accountParticipants
            .firstOrNull { it.participant.participantPublicKey.equals(publicKey, ignoreCase = true) }
            ?.profile
        if (participantProfile?.isResolved() == true) {
            return participantProfile.humanReadableNameOrPubkey()
        }
        val extraProfile = extraProfiles[publicKey]
            ?: extraProfiles[publicKey.lowercase()]
            ?: extraProfiles.entries.firstOrNull { it.key.equals(publicKey, ignoreCase = true) }?.value
        if (extraProfile?.isResolved() == true) {
            return extraProfile.humanReadableNameOrPubkey()
        }
        return publicKey.shortened()
    }

    override fun toString(): String =
        "LocalChatRoom(chatRoom=$chatRoom, participants=${accountParticipants.size}, routings=${routings.size})"
}
