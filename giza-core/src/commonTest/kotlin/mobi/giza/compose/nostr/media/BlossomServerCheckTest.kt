package mobi.giza.compose.nostr.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/** Whether a typed address can hold a person's file copies. docs/p2p-media-webtorrent.md, D5 and D8. */
class BlossomServerCheckTest {

    private fun answering(status: Int?): suspend (String, Map<String, String>) -> Int? = { _, _ -> status }

    @Test
    fun `an address with no scheme is taken as https - and asked about uploads where BUD-06 says`() = runTest {
        var asked: String? = null
        var headers: Map<String, String> = emptyMap()
        val result = BlossomServerCheck.check("  blossom.example  ") { url, h ->
            asked = url
            headers = h
            200
        }

        assertEquals(BlossomServerCheck.Result.Usable("https://blossom.example/"), result)
        assertEquals("https://blossom.example/upload", asked)
        assertEquals(setOf("X-SHA-256", "X-Content-Length", "X-Content-Type"), headers.keys)
    }

    @Test
    fun `a plain http address is refused before anything is asked`() = runTest {
        var asked = false
        val result = BlossomServerCheck.check("http://blossom.example") { _, _ -> asked = true; 200 }

        assertEquals(BlossomServerCheck.Result.NeedsHttps, result)
        assertEquals(false, asked)
    }

    @Test
    fun `a server that answers nothing - or fails - cannot be reached`() = runTest {
        assertEquals(BlossomServerCheck.Result.Unreachable, BlossomServerCheck.check("blossom.example", answering(null)))
        assertEquals(BlossomServerCheck.Result.Unreachable, BlossomServerCheck.check("blossom.example", answering(503)))
        assertEquals(BlossomServerCheck.Result.Unreachable, BlossomServerCheck.check("blossom.example") { _, _ -> error("no route") })
        assertEquals(BlossomServerCheck.Result.Unreachable, BlossomServerCheck.check("https://blossom.example/?q=1", answering(200)))
    }

    @Test
    fun `a server that wants uploads signed - or does not speak BUD-06 - is usable`() = runTest {
        listOf(401, 404, 405).forEach { status ->
            assertEquals(
                BlossomServerCheck.Result.Usable("https://blossom.example/"),
                BlossomServerCheck.check("https://blossom.example", answering(status)),
                "status $status",
            )
        }
    }

    @Test
    fun `a server that refuses the upload is said to`() = runTest {
        listOf(403, 411, 413, 415).forEach { status ->
            assertEquals(BlossomServerCheck.Result.RefusesUploads, BlossomServerCheck.check("https://blossom.example", answering(status)), "status $status")
        }
    }
}
