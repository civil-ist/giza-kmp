package mobi.giza.compose.nostr.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * The sweeper and a writer, on one file. docs/p2p-media-webtorrent.md, D9; found in review: the
 * sweeper could delete a file after another attachment committed the row naming it.
 */
class MediaFileClaimsJvmTest {

    @Test
    fun `a writer that comes along while the sweeper has a file waits until it is done`() = runBlocking {
        val path = "/media/claims-test-1"
        val events = mutableListOf<String>()
        val sweeperLooking = CompletableDeferred<Unit>()
        val letSweeperGo = CompletableDeferred<Unit>()

        val sweeper = async {
            MediaFileClaims.ifUnclaimed(path) {
                events += "sweeper found no row"
                sweeperLooking.complete(Unit)
                letSweeperGo.await()
                events += "sweeper deleted"
            }
        }
        sweeperLooking.await()
        val writer = async {
            MediaFileClaims.holding(listOf(path)) { events += "writer wrote and recorded" }
        }
        repeat(5) { yield() }
        letSweeperGo.complete(Unit)
        withTimeout(5_000) { sweeper.await(); writer.await() }

        assertEquals(listOf("sweeper found no row", "sweeper deleted", "writer wrote and recorded"), events)
    }

    @Test
    fun `the sweeper passes over a file a writer holds`() = runBlocking {
        val path = "/media/claims-test-2"
        MediaFileClaims.holding(listOf(path)) {
            assertNull(MediaFileClaims.ifUnclaimed(path) { "deleted" })
        }
        assertEquals("deleted", MediaFileClaims.ifUnclaimed(path) { "deleted" })
    }
}
