package mobi.giza.compose.network

import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.ui.composable.widgets.content.ContentParser
import mobi.giza.compose.ui.composable.widgets.content.ContentSegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteMediaSecurityJvmTest {

    @Test
    fun `remote media preferences default to tap-to-load with avatars disabled`() {
        RemoteMediaPolicy.resetPreferences()
        val prefs = RemoteMediaPolicy.preferences.value
        assertFalse(prefs.autoLoadPostMedia)
        assertFalse(prefs.autoLoadProfileAvatars)
    }

    @Test
    fun `remote media URL validation allows public https and blocks insecure or local destinations`() {
        assertEquals(
            "https://cdn.example.com/media/photo.png",
            RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://cdn.example.com/media/photo.png"),
        )
        assertEquals(
            "https://8.8.8.8/image.jpg",
            RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://8.8.8.8/image.jpg"),
        )

        val blocked = listOf(
            "http://cdn.example.com/photo.png",
            "file:///etc/passwd",
            "data:image/png;base64,AAAA",
            "wss://relay.example.com/pic.png",
            "https://user:pass@cdn.example.com/photo.png",
            "https://localhost/img.png",
            "https://sub.localhost/img.png",
            "https://router.local/img.png",
            "https://service.internal/img.png",
            "https://intranet/img.png",
            "https://127.0.0.1/img.png",
            "https://127.1/img.png",
            "https://2130706433/img.png",
            "https://0x7f000001/img.png",
            "https://0177.0.0.1/img.png",
            "https://10.0.0.1/img.png",
            "https://172.16.0.5/img.png",
            "https://192.168.1.1/img.png",
            "https://169.254.169.254/latest/meta-data",
            "https://100.64.0.1/img.png",
            "https://0.0.0.0/img.png",
            "https://[::1]/img.png",
            "https://[fe80::1]/img.png",
            "https://[fc00::1]/img.png",
            "https://[::ffff:127.0.0.1]/img.png",
            "https://[::ffff:169.254.169.254]/img.png",
        )
        for (url in blocked) {
            assertNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull(url),
                "Expected URL to be blocked: $url",
            )
        }
    }

    @Test
    fun `content parser refuses to classify http or local image URLs as media segments`() {
        val segments = ContentParser.parse(
            content = "http://127.0.0.1/leak.png\nhttps://192.168.1.2/lan.jpg\nhttps://cdn.example.com/safe.webp",
        )
        val images = segments.filterIsInstance<ContentSegment.ImageSegment>()
        assertEquals(1, images.size)
        assertEquals("https://cdn.example.com/safe.webp", images.single().meta.url)
    }

    @Test
    fun `safe remote media client validates redirects, content type, content length, and blocks local fetches`(): Unit = runBlocking {
        // Redirect validation
        assertEquals(
            "https://cdn2.example.com/pic.png",
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/pic.png",
                "https://cdn2.example.com/pic.png",
            ),
        )
        assertEquals(
            "https://cdn1.example.com/v2/pic.png",
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/v1/pic.png",
                "/v2/pic.png",
            ),
        )
        assertNull(
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/pic.png",
                "http://cdn2.example.com/pic.png",
            ),
        )
        assertNull(
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/pic.png",
                "https://127.0.0.1:8080/internal.png",
            ),
        )
        assertNull(
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/pic.png",
                "https://169.254.169.254/latest/meta-data",
            ),
        )

        // Response header limits
        assertTrue(RemoteMediaPolicy.isResponseContentLengthWithinLimit(RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES))
        assertFalse(RemoteMediaPolicy.isResponseContentLengthWithinLimit(RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES + 1L))
        assertFalse(RemoteMediaPolicy.isResponseContentLengthWithinLimit(-1L))
        assertTrue(RemoteMediaPolicy.isAllowedMediaContentType("image/png"))
        assertTrue(RemoteMediaPolicy.isAllowedMediaContentType("image/webp; charset=binary"))
        assertTrue(RemoteMediaPolicy.isAllowedMediaContentType("application/octet-stream"))
        assertFalse(RemoteMediaPolicy.isAllowedMediaContentType("text/html; charset=utf-8"))
        assertFalse(RemoteMediaPolicy.isAllowedMediaContentType("application/json"))

        // SafeRemoteMediaHttpClient fails closed before opening sockets for unsafe URLs and DNS-rebound hosts.
        val client = SafeRemoteMediaHttpClient.create(resolveHostCheck = { host -> host != "rebind.example.com" })
        try {
            assertFailsWith<IllegalArgumentException> {
                client.get("http://127.0.0.1/secret.png")
            }
            assertFailsWith<IllegalArgumentException> {
                client.get("https://rebind.example.com/photo.png")
            }
            assertNotNull(client)
        } finally {
            client.close()
        }
    }
}
