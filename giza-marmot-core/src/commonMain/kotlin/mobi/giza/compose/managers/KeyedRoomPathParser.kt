package mobi.giza.compose.managers

import com.vitorpamplona.mls.group.MlsGroup

/**
 * Pure parser for the derivation path recorded in a keyed Giza room's description.
 * Shared by `SharedKeyDerivation`, `AdminGovernance`, and `GovernanceGate`.
 */
object KeyedRoomPathParser {
    const val PATH_MARKER = "Shared key path: "
    private val INDEX_RANGE = 0L..0xFFFFFFFFL

    fun parsePath(description: String?): List<Long>? {
        val line = description
            ?.lineSequence()
            ?.firstOrNull { it.trimStart().startsWith(PATH_MARKER) }
            ?: return null

        return parsePathString(line.trimStart().removePrefix(PATH_MARKER).trim())
    }

    fun parsePathString(path: String): List<Long>? {
        if (!path.startsWith("m/")) return null

        return path.removePrefix("m/")
            .split("/")
            .map { segment ->
                val index = segment.toLongOrNull() ?: return null
                if (index !in INDEX_RANGE) return null
                index
            }
            .takeIf { it.isNotEmpty() }
    }

    fun isKeyedRoom(group: MlsGroup): Boolean = parsePath(group.roomDescription()) != null
}
