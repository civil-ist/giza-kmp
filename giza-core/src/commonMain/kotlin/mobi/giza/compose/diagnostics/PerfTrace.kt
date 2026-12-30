package mobi.giza.compose.diagnostics

/**
 * Marks [block] as a named section in a platform trace -- a Perfetto trace on Android, nothing
 * elsewhere -- so the slow parts of loading a screen show by name rather than as anonymous work
 * (docs/android-performance.md, Phase 0). The label is prefixed `giza:`; keep it short and static.
 */
inline fun <T> traceSection(label: String, block: () -> T): T {
    val started = beginTraceSection(label)
    try {
        return block()
    } finally {
        if (started) endTraceSection()
    }
}

/** Opens a section on this thread; false when the platform keeps no trace. */
@PublishedApi
internal expect fun beginTraceSection(label: String): Boolean

/** Closes the section this thread opened last. */
@PublishedApi
internal expect fun endTraceSection()
