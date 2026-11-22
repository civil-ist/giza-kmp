package mobi.giza.compose.repository

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupDmOutbound
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom

/**
 * A group's direct messages on this device, for the relay layer and the screens
 * (docs/group-threshold-ecdh.md).
 */
interface GroupDmRepository {
    /** What this device owes relays: a signed 10050, or a wrap of a message the group signed. */
    fun observeOwed(): Flow<List<GroupDmOutbound>>

    suspend fun markPublished(outbound: GroupDmOutbound, at: Instant)

    suspend fun markAttempt(outbound: GroupDmOutbound, next: Instant)

    /** Where [chatRoomId] receives messages, as it changes; null while it has not opened them. */
    fun observeRelays(chatRoomId: HexKey): Flow<List<String>?>

    /** Whether [userPublicKey] is a current admin of [chatRoomId] holding a share: who sees the group's mail (D4, D12). */
    suspend fun isCurrentAdmin(chatRoomId: HexKey, userPublicKey: HexKey): Boolean

    /**
     * The rooms whose mail [userPublicKey] reads, with the relays to ask on and how far back,
     * as they change: what `live-group-dm` subscribes to (D9).
     */
    fun observeReadableRooms(userPublicKey: HexKey): Flow<List<mobi.giza.compose.managers.GroupDmInbox>>

    /** A wrap a relay sent: into the group's own pipeline if it is one of its, else nothing. Whether it was. */
    suspend fun receiveWrap(wrap: com.vitorpamplona.quartz.nip01Core.core.Event, userPublicKey: HexKey, nostrPrivateKey: ByteArray): Boolean

    /** Asks the group to sign [relays] as where it receives messages (D8). */
    suspend fun proposeRelays(localChatRoom: LocalChatRoom, userPublicKey: HexKey, relays: List<String>): FrostSigningSession
}
