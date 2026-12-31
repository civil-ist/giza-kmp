package mobi.giza.compose.managers

import com.vitorpamplona.marmot.appComponents.GroupProfileV1

/**
 * A new group profile (`marmot.group.profile.v1`, `0x8001`) made from the one a group holds.
 *
 * A Giza room's description carries more than what a person wrote: the `Room id:` line every
 * joiner keys the room on ([MarmotRoomIdentity]) and, in a room with a shared key, the
 * `Shared key path:` its signing sessions rebuild their tweaks from ([SharedKeyDerivation]).
 * Neither is the description's to lose. A rename that wrote a bare description would leave
 * every later joiner keying the room on its routing address, apart from the members already in
 * it, so the addressing lines of the current description are kept, after the new text, in the
 * order they were in.
 *
 * The component is byte-capped (256 for the name, 4096 for the description). The factory cuts a
 * founding's description to fit, because nobody typed it; a rename is typed, so input that does
 * not fit is refused here in words rather than cut.
 */
object MarmotGroupProfileEdit {
    /** Whether [line] is the room's addressing, not something a person wrote. */
    private fun isAddressing(line: String): Boolean =
        MarmotRoomIdentity.parse(line) != null || SharedKeyDerivation.parsePath(line) != null

    /** What a person wrote in [description]: everything but its addressing lines. */
    fun publicPart(description: String?): String =
        description.orEmpty().lines().filterNot(::isAddressing).joinToString("\n").trim()

    /**
     * [current] with [name] and [publicDescription] in place of what it says, either kept when
     * null, and [current]'s addressing lines carried over.
     *
     * @throws IllegalArgumentException when the result does not fit the component.
     */
    fun edit(current: GroupProfileV1?, name: String?, publicDescription: String?): GroupProfileV1 {
        val newName = name ?: current?.name.orEmpty()
        val addressing = current?.description.orEmpty().lines().filter(::isAddressing).map { it.trim() }
        val text = (publicDescription ?: publicPart(current?.description)).trim()
        val newDescription = (listOf(text).filter { it.isNotEmpty() } + addressing).joinToString("\n\n")
        require(newName.encodeToByteArray().size <= GroupProfileV1.NAME_MAX_BYTES) {
            "A group's name can be at most ${GroupProfileV1.NAME_MAX_BYTES} bytes"
        }
        require(newDescription.encodeToByteArray().size <= GroupProfileV1.DESCRIPTION_MAX_BYTES) {
            "A group's description can be at most ${GroupProfileV1.DESCRIPTION_MAX_BYTES} bytes"
        }
        return GroupProfileV1(name = newName, description = newDescription)
    }
}
