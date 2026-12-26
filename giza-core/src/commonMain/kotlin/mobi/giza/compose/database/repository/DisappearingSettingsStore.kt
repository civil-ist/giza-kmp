package mobi.giza.compose.database.repository

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.DisappearingSetting
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.NotesToSelf

/**
 * How long what a person writes lasts: their default, and a conversation's override.
 * docs/disappearing-messages.md, D4. The screens read and write through this; the send path asks
 * [policyFor] once per message.
 */
class DisappearingSettingsStore(private val database: GizaDatabase) {

    /** The identity's default, a day until they choose otherwise. */
    suspend fun defaultFor(userPublicKey: HexKey): Long =
        database.disappearingDao().getDefault(userPublicKey) ?: DisappearingMessages.DEFAULT_SECONDS

    fun observeDefault(userPublicKey: HexKey): Flow<Long> =
        database.disappearingDao().observeDefault(userPublicKey).map { it ?: DisappearingMessages.DEFAULT_SECONDS }

    suspend fun saveDefault(userPublicKey: HexKey, seconds: Long) {
        require(DisappearingMessages.isValidPolicy(seconds)) { "Not a policy: $seconds seconds" }
        database.disappearingDao().upsertSetting(DisappearingSetting(userPublicKey, seconds, Clock.System.now()))
    }

    /** The conversation's own setting: null follows the default, `0` is Off here only. */
    fun observeOverride(chatRoomId: String): Flow<Long?> = database.disappearingDao().observeRoomOverride(chatRoomId)

    suspend fun saveOverride(chatRoomId: String, seconds: Long?) {
        require(seconds == null || DisappearingMessages.isValidPolicy(seconds)) { "Not a policy: $seconds seconds" }
        database.disappearingDao().setRoomOverride(chatRoomId, seconds)
    }

    /** Whether the one-time notice has been shown in [chatRoomId] (D9); a room not found reads as shown. */
    fun observeNoticeShown(chatRoomId: String): Flow<Boolean> =
        database.disappearingDao().observeNoticeShown(chatRoomId).map { it ?: true }

    suspend fun markNoticeShown(chatRoomId: String, at: Instant) {
        database.disappearingDao().markNoticeShown(chatRoomId, at)
    }

    /** The policy a message queued now in [chatRoomId] by [userPublicKey] is stamped with. */
    suspend fun policyFor(chatRoomId: String, userPublicKey: HexKey): Long =
        DisappearingMessages.policyFor(
            roomOverride = database.disappearingDao().getRoomOverride(chatRoomId),
            identityDefault = defaultFor(userPublicKey),
            isNotesToSelf = isNotesToSelf(chatRoomId, userPublicKey),
        )

    /** [policyFor] as it changes, for the screens: the hourglass, the notice, the setting. */
    fun observePolicy(chatRoomId: String, userPublicKey: HexKey): Flow<Long> =
        combine(observeOverride(chatRoomId), observeDefault(userPublicKey)) { override, default ->
            DisappearingMessages.policyFor(override, default, isNotesToSelf(chatRoomId, userPublicKey))
        }

    /** What "follow the default" means in [chatRoomId]: Off in a note to self, else the identity's. */
    fun observeRoomDefault(chatRoomId: String, userPublicKey: HexKey): Flow<Long> =
        if (isNotesToSelf(chatRoomId, userPublicKey)) flowOf(DisappearingMessages.OFF) else observeDefault(userPublicKey)

    /**
     * Whether [chatRoomId] is [userPublicKey]'s notes to self (docs/notes-to-self.md, D4). By id:
     * a Marmot room's id is its group's and never this derivation, and this is asked before a
     * message's row exists, so there may be no room row worth reading yet.
     */
    fun isNotesToSelf(chatRoomId: String, userPublicKey: HexKey): Boolean =
        NotesToSelf.isNotesRoomOf(chatRoomId, userPublicKey)

    /**
     * [tags] with the rumor's expiry under the room's policy: what every producer of a NIP-17
     * `GiftWrapPayload` calls *before* it hashes the rumor's id, since the tag is one of the fields
     * the id covers. docs/disappearing-messages.md, Phase 3.
     */
    suspend fun stamp(
        chatRoomId: String,
        userPublicKey: HexKey,
        kind: Kind,
        createdAt: Long,
        tags: Array<Array<String>>,
    ): Array<Array<String>> {
        // A notes-room deletion record must never expire, even when the notes room has a finite
        // disappearing override: otherwise an offline device or fresh restore can keep or re-file
        // an earlier permanent note after the kind-5 expires (docs/notes-to-self.md, D8).
        val policy = if (kind == DeletionRequestEvent.KIND && isNotesToSelf(chatRoomId, userPublicKey)) {
            DisappearingMessages.OFF
        } else {
            policyFor(chatRoomId, userPublicKey)
        }
        return DisappearingMessages.stamp(kind, createdAt, policy, tags)
    }
}
