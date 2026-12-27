package mobi.giza.compose

/**
 * Reads a device preference that a host's earlier release kept in a file of another name
 * ([HostLegacyNames.androidBackgroundPreferences]), carrying the old value over once.
 *
 * The library's own file wins as soon as it holds a value. Until then the first legacy file that
 * holds one is copied into it, and read from there ever after, so a later change to the old file
 * changes nothing. With no value anywhere, the default is returned and nothing is written.
 */
internal object LegacyPreferenceCarryOver {

    /** One preference file's boolean values, by file name. */
    interface BooleanFiles {
        fun get(file: String, key: String): Boolean?
        fun put(file: String, key: String, value: Boolean)
    }

    fun read(
        files: BooleanFiles,
        file: String,
        legacyFiles: List<String>,
        key: String,
        default: Boolean,
    ): Boolean {
        files.get(file, key)?.let { return it }
        val carried = legacyFiles.asSequence()
            .filter { it != file }
            .firstNotNullOfOrNull { files.get(it, key) }
            ?: return default
        files.put(file, key, carried)
        return carried
    }
}
