package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.managers.retentionSeconds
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
        /** A group call's line (docs/p2p-group-calls.md, G8). Absent from lines written before. */
        val group: Boolean = false,
        /** Who placed a group call. */
        val caller: HexKey? = null,
        /** Who audio flowed with, in a group call. */
        val joined: List<HexKey> = emptyList(),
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
    fun lineOf(record: CallRecord) = Line(
        callId = record.callId,
        outgoing = record.outgoing,
        reason = record.reason,
        durationSeconds = record.durationSeconds,
        group = record.group,
        caller = record.caller.takeIf { record.group },
        joined = if (record.group) record.joined.sorted() else emptyList(),
    )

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
        if (line.group) {
            return when {
                line.connected -> "Group call, ${formatDuration(line.durationSeconds!!)}"
                line.missed -> "Missed group call"
                line.outgoing -> "Group call, not answered"
                else -> "Group call, not joined"
            }
        }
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
     * Writes [record]'s line into [room], [me]'s conversation the call was in. Nothing when there
     * is none: a call is only placed from one or rung in one (D1, D6). Returns the row's id, or null.
     *
     * It expires as a message written at the call's start would: under the NIP-17 room's
     * disappearing policy, or in a Marmot group under the group's own retention ([groupRetention]),
     * which every member's client applies to everything in the room (docs/p2p-group-calls.md, G8).
     * A group whose state cannot be read gets the NIP-17 policy: a line that goes, rather than one
     * that stays when the group meant it to go.
     */
    suspend fun write(
        database: GizaDatabase,
        me: HexKey,
        room: String?,
        record: CallRecord,
        groupRetention: suspend (LocalChatRoom) -> Result<Long?> = { groupRetentionOf(database, it) },
    ): Long? {
        val chatRoomId = room ?: return null
        val local = database.chatRoomDao().findChatRoomById(chatRoomId)
        val retention = if (local?.chatRoom?.mlsGroupState != null) groupRetention(local) else null
        val expiresAt = if (retention != null && retention.isSuccess) {
            retention.getOrNull()?.takeIf { it > 0 }?.let { Instant.fromEpochSeconds(record.startedAt + it) }
        } else {
            val tags = DisappearingSettingsStore(database).stamp(
                chatRoomId = chatRoomId,
                userPublicKey = me,
                kind = ChatMessageEvent.KIND,
                createdAt = record.startedAt,
                tags = emptyArray(),
            )
            DisappearingMessages.expirationOf(tags, record.startedAt)?.let { Instant.fromEpochSeconds(it) }
        }
        val at = Instant.fromEpochSeconds(record.startedAt)
        return database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = if (record.outgoing) me else record.caller ?: record.peer,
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

    /** [room]'s Marmot group retention in seconds -- null for none -- or a failure when its state cannot be read. */
    private suspend fun groupRetentionOf(database: GizaDatabase, room: LocalChatRoom): Result<Long?> = try {
        // A cancelled read is not an unreadable state: falling back to the NIP-17 day would write
        // the line with the wrong expiry, so cancellation goes on up.
        val held = try {
            database.marmotEngine.groupFor(room.routingId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val group = held ?: room.chatRoom.toMlsGroup()
        Result.success(requireNotNull(group) { "no group for ${room.chatRoom.id.take(8)}" }.retentionSeconds())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
}
