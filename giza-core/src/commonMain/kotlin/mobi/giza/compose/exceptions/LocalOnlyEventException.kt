package mobi.giza.compose.exceptions

/**
 * An event of a kind that never leaves the device reached a path that would send it.
 * Always a bug in the caller: nothing is sent.
 */
class LocalOnlyEventException(val kind: Int, val path: String) :
    IllegalStateException("A kind $kind event is kept on this device and is never sent by $path")
