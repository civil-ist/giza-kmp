package mobi.giza.compose.nostr.media

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Who may touch a media file, between writers and the sweeper. docs/p2p-media-webtorrent.md, D9.
 *
 * Whether a file is still wanted is read off the rows that name it, and between a send or a fetch
 * writing a file and recording its row there is none. The same file can be another attachment's,
 * since a file is named by its hash. So a writer [holding] its paths shares them with other
 * writers, and the sweeper deletes a path only through [ifUnclaimed], which has it alone: no
 * writer holds it while the sweeper looks at the rows and deletes, and a writer that comes along
 * meanwhile waits until the sweeper is done, then writes the file again.
 */
object MediaFileClaims {
    private val mutex = Mutex()
    private val claims = mutableMapOf<String, Int>()
    private val sweeping = mutableSetOf<String>()

    /** Bumped whenever the sweeper lets a path go, for a writer waiting on it. */
    private val released = MutableStateFlow(0L)

    /** Runs [block] with [paths] claimed, waiting while the sweeper has one. Writers share a claim. */
    suspend fun <T> holding(paths: Collection<String>, block: suspend () -> T): T {
        while (true) {
            val waitPast = mutex.withLock {
                if (paths.none { it in sweeping }) {
                    paths.forEach { claims[it] = (claims[it] ?: 0) + 1 }
                    null
                } else {
                    released.value
                }
            } ?: break
            released.first { it != waitPast }
        }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    paths.forEach { path ->
                        val left = (claims[path] ?: 1) - 1
                        if (left <= 0) claims.remove(path) else claims[path] = left
                    }
                }
            }
        }
    }

    /**
     * Runs [block] with [path] the sweeper's alone, or returns null without running it when a
     * writer holds it. Whatever [block] reads of the rows still holds when it deletes.
     */
    suspend fun <T> ifUnclaimed(path: String, block: suspend () -> T): T? {
        val got = mutex.withLock {
            if (path in claims || path in sweeping) false else sweeping.add(path)
        }
        if (!got) return null
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    sweeping.remove(path)
                    released.value += 1
                }
            }
        }
    }

    suspend fun isClaimed(path: String): Boolean = mutex.withLock { path in claims }
}
