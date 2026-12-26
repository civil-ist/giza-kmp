package mobi.giza.compose

/**
 * The on-disk names a host's own earlier releases used, where the library now uses its own.
 *
 * A host that was a renamed copy of Giza before it adopted the library may have respelled some
 * internal names with its brand. The library spells them its way and, left alone, reads only that,
 * so an install upgraded from such a release would lose track of what the old names held: a second
 * process could take a profile lock the new one doesn't know about, a verified WAL scrub owed after
 * an isolated leave would be forgotten, and a revoked link preview could be sent. The host lists its
 * old spellings here and the library honours them alongside its own (docs/library/adopting.md).
 *
 * The library never spells an app's name, so these strings only ever come from a host. Empty by
 * default, and Giza's is empty: Giza never used other names.
 */
data class HostLegacyNames(
    /**
     * Profile lock files in the desktop data directory, besides the library's `.giza-profile.lock`.
     * The desktop app takes every one of them, so an older release still running on the same
     * directory makes the new one fail as "already running", and the other way round.
     */
    val desktopProfileLockFileNames: List<String> = emptyList(),
    /**
     * Owners under which an older release recorded a pending verified WAL scrub in `aux.db`'s
     * `MarmotDeviceGroupBlob` table, besides `MarmotEngine.PENDING_WAL_SCRUB_OWNER`. A marker under
     * any of them is owed a verified scrub, and none is cleared until that scrub has succeeded.
     */
    val walScrubMarkerOwners: List<String> = emptyList(),
    /**
     * Owners under which an older release recorded revoked link-preview broadcasts in `aux.db`,
     * besides `LinkPreviewSettingsStore.REVOKED_BROADCAST_OWNER`. A tombstone under any of them
     * keeps its broadcast from being rescheduled, registered or sent. They are read, never deleted.
     */
    val revokedLinkPreviewOwners: List<String> = emptyList(),
    /**
     * Android `SharedPreferences` files that held the stay-connected choice, besides the library's.
     * Read once, to carry the choice over, before the library's file has a value of its own.
     */
    val androidBackgroundPreferences: List<String> = emptyList(),
) {
    init {
        (walScrubMarkerOwners + revokedLinkPreviewOwners).forEach { owner ->
            require(owner.isNotBlank()) { "A legacy owner must not be blank" }
            // The table's other owners are profile keys. A legacy name that could be one would read,
            // and clear, a real profile's rows.
            require(!PROFILE_KEY.matches(owner)) { "A legacy owner must not look like a profile key: $owner" }
        }
        (desktopProfileLockFileNames + androidBackgroundPreferences).forEach { name ->
            require(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name) {
                "A legacy file name must be a plain name in the app's own directory: $name"
            }
        }
    }

    companion object {
        /** No legacy names: the library reads only its own. Giza's. */
        val NONE: HostLegacyNames = HostLegacyNames()

        private val PROFILE_KEY = Regex("[0-9a-fA-F]{64}")
    }
}
