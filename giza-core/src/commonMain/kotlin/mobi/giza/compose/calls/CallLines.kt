package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.nostr.DisappearingMessages

/**
 * A call's line in its conversation: [ChatMessage.TYPE_VOICE_CALL]. docs/p2p-voice-calls.md, D7.
 *
 * Written by this device when a call ends, from its [CallRecord], and never sent: the other
 * person's device writes its own. The row's content is [Line] as JSON, so the transcript can
 * say it in the reader's language; the chat list, which speaks English throughout, reads
 * [previewText]. It expires under the room's disappearing policy, exactly as a message the user
 * wrote at the call's start would.
 */
object CallLines {

    @Serializable
    data class Line(
        val callId: String,
        val outgoing: Boolean,
        val reason: EndReason,
        val durationSeconds: Long? = null,
    ) {
        /** Whether the call reached connected and audio flowed. */
        val connected: Boolean get() = durationSeconds != null

        /** A call to this device that rang out, or that the caller gave up on while it rang. */
        val missed: Boolean get() = !outgoing && !connected && (reason == EndReason.TIMEOUT || reason == EndReason.PEER_HANGUP)
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(line: Line): String = json.encodeToString(Line.serializer(), line)

    fun decode(content: String): Line? = runCatching { json.decodeFromString(Line.serializer(), content) }.getOrNull()

    /** The line for [record], as this device saw it. */
    fun lineOf(record: CallRecord) = Line(record.callId, record.outgoing, record.reason, record.durationSeconds)

    /** `m:ss`, or `h:mm:ss` past an hour. */
    fun formatDuration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = (s % 60).toString().padStart(2, '0')
        return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$sec" else "$m:$sec"
    }

    /** The chat list's preview, in English as the rest of it is. */
    fun previewText(content: String): String {
        val line = decode(content) ?: return "Voice call"
        return when {
            line.connected -> "Voice call, ${formatDuration(line.durationSeconds!!)}"
            line.missed -> "Missed voice call"
            line.outgoing -> "Voice call, not answered"
            else -> "Voice call, not answered here"
        }
    }

    /**
     * The person [room] is a call with, or null when it is not one: its owner's own NIP-17 room,
     * still joined and unnamed, with just the owner and one other (D6). Both the call button and
     * [roomOf] go by this, so a room that shows the button is one an offer may ring in.
     */
    fun peerOf(room: LocalChatRoom): HexKey? {
        val chat = room.chatRoom
        if (chat.mlsGroupState != null || chat.leftGroupAt != null || !chat.subject.isNullOrBlank() || room.isNotesToSelf) return null
        val me = chat.userPublicKey.lowercase()
        val keys = room.localParticipants.map { it.participant.participantPublicKey.lowercase() }.toSet()
        if (me !in keys || keys.size != 2) return null
        return keys.single { it != me }
    }

    /**
     * The conversation a call with [peer] belongs to: [me]'s own room for which [peerOf] is
     * [peer] -- the room whose app bar has the call button. It decides whether an offer may ring
     * (D1) and where the call's line goes. A Marmot group of two is not it, nor another identity's
     * room with the same person on this device.
     */
    suspend fun roomOf(database: GizaDatabase, me: HexKey, peer: HexKey): String? {
        for (participant in database.participantDao().findParticipantByPublicKey(peer)) {
            val local = database.chatRoomDao().findChatRoomById(participant.chatRoomId) ?: continue
            if (!local.chatRoom.userPublicKey.equals(me, ignoreCase = true)) continue
            if (peerOf(local).equals(peer, ignoreCase = true)) return local.chatRoom.id
        }
        return null
    }

    /**
     * Writes [record]'s line into [me]'s one-to-one room with the other person. Nothing when there
     * is no such room: a call is only placed from one or rung from someone with one (D1, D6).
     * Returns the row's id, or null.
     */
    suspend fun write(database: GizaDatabase, me: HexKey, room: String?, record: CallRecord): Long? {
        val chatRoomId = room ?: return null
        val tags = DisappearingSettingsStore(database).stamp(
            chatRoomId = chatRoomId,
            userPublicKey = me,
            kind = ChatMessageEvent.KIND,
            createdAt = record.startedAt,
            tags = emptyArray(),
        )
        val expiresAt = DisappearingMessages.expirationOf(tags, record.startedAt)?.let { Instant.fromEpochSeconds(it) }
        val at = Instant.fromEpochSeconds(record.startedAt)
        return database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = if (record.outgoing) me else record.peer,
                isUserMessage = record.outgoing,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = chatRoomId,
                content = encode(lineOf(record)),
                messageType = ChatMessage.TYPE_VOICE_CALL,
                expiresAt = expiresAt,
                createdAt = at,
                updatedAt = at,
            ),
        )
    }
}
