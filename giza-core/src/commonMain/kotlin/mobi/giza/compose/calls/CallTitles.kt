package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey

/**
 * How a call is named where it rings and runs (docs/p2p-group-calls.md, Phase 4): a one-to-one
 * call by the other person; a group call by the group's name -- drawn as the room draws it, in
 * braces for a Marmot group (docs/group-name-braces.md) -- with who is calling while it rings. A
 * group with no name yet is named by its caller.
 */
object CallTitles {
    suspend fun of(
        call: CallState.Active,
        roomTitle: suspend (roomId: String) -> String?,
        nameOf: suspend (HexKey) -> String,
    ): CallTitle {
        val name = nameOf(call.peer)
        if (!call.group) return CallTitle(name)
        val group = call.roomId?.let { roomTitle(it) }?.takeIf { it.isNotBlank() } ?: return CallTitle(name)
        return CallTitle(group, caller = name.takeIf { call is CallState.Incoming })
    }
}
