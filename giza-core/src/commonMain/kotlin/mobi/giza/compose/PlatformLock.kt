package mobi.giza.compose

/** Non-spinning re-entrant lock for short synchronous state transitions shared across platforms. */
internal expect class PlatformLock() {
    fun <T> withLock(block: () -> T): T
}
