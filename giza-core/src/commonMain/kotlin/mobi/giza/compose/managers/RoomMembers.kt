package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.GizaDatabase

internal object RoomMembers {
    var override: (suspend (chatRoomId: String) -> Set<HexKey>?)? = null

    suspend fun of(database: GizaDatabase, chatRoomId: String): Set<HexKey>? {
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return null
        override?.let { return it(chatRoomId) }
        val group = runCatching { database.marmotEngine.groupFor(room.routingId) }.getOrNull() ?: return null
        return group.currentMemberIdentities().toSet()
    }
}
