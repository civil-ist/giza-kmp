package mobi.giza.compose.hermes

import com.sun.net.httpserver.HttpServer
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath

class HermesProvisioningClientJvmTest {

    @Test
    fun clientSendsNip98AndParsesGizaCreateResponse() = runTest {
        val signer = NostrSignerInternal(KeyPair())
        var capturedUrl = ""
        var capturedAuth = ""
        var capturedBody = ""
        var capturedTimeout = 0L

        val client = HermesProvisioningClient(
            endpointUrlProvider = { "https://agents.civil.ist" },
            httpTransport = HermesHttpTransport { url, auth, body, timeoutMs ->
                capturedUrl = url
                capturedAuth = auth
                capturedBody = body.decodeToString()
                capturedTimeout = timeoutMs
                HermesHttpResponse(
                    statusCode = 200,
                    bodyBytes = """{"ok":true,"result":{"name":"ops","pubkey":"${"a".repeat(64)}","npub":"npub1test","platform":"giza","stage":"ready-to-start","created":true,"model_preset":"deepseek-flash","model_id":"deepseek-flash"}}""".encodeToByteArray(),
                )
            },
        )

        val created = client.create(
            signer = signer,
            spec = HermesCreateSpec(
                name = "ops",
                relays = listOf("wss://ephemeral.mantra.press"),
                allowedUsers = listOf("c".repeat(64)),
                allowedGroups = listOf("d".repeat(64)),
                requireMention = true,
                modelPreset = "deepseek-flash",
                modelId = "deepseek-flash",
            ),
            apiKey = "sk-secret-value",
        )

        assertEquals("https://agents.civil.ist/v1/rpc/create", capturedUrl)
        assertTrue(capturedAuth.startsWith("Nostr "))
        assertTrue(capturedBody.contains(""""platform":"giza""""))
        assertTrue(capturedBody.contains(""""api_key":"sk-secret-value""""))
        assertEquals(HermesProvisioningClient.CREATE_TIMEOUT_MS, capturedTimeout)
        assertEquals("ops", created.name)
        assertEquals("giza", created.platform)
        assertEquals("ready-to-start", created.stage)
    }

    @Test
    fun clientRedactsApiKeyFromServerErrorsAndRejectsOversizedResponses() = runTest {
        val signer = NostrSignerInternal(KeyPair())
        val secret = "sk-do-not-leak-me"
        val client = HermesProvisioningClient(
            endpointUrlProvider = { "https://agents.civil.ist" },
            httpTransport = HermesHttpTransport { _, _, _, _ ->
                HermesHttpResponse(
                    statusCode = 400,
                    bodyBytes = """{"ok":false,"error":"rejected key $secret"}""".encodeToByteArray(),
                )
            },
        )

        val err = assertFailsWith<HermesProvisioningException> {
            client.create(
                signer = signer,
                spec = HermesCreateSpec(
                    name = "ops",
                    relays = listOf("wss://ephemeral.mantra.press"),
                    allowedUsers = listOf("c".repeat(64)),
                    modelPreset = "kimi-code-k3",
                    modelId = "k3",
                ),
                apiKey = secret,
            )
        }
        assertFalse(err.message.orEmpty().contains(secret))
        assertTrue(err.message.orEmpty().contains("[redacted API key]"))

        val oversizedClient = HermesProvisioningClient(
            endpointUrlProvider = { "https://agents.civil.ist" },
            httpTransport = HermesHttpTransport { _, _, _, _ ->
                HermesHttpResponse(200, ByteArray(HermesProvisioningClient.MAX_BYTES + 1))
            },
        )
        assertFailsWith<HermesProvisioningException> {
            oversizedClient.list(signer)
        }
    }

    @Test
    fun endpointStoreDefaultsAndPersistsNormalizedHttpsUrl() {
        val dir = "${System.getProperty("java.io.tmpdir")}/giza-hermes-endpoint-test-${System.nanoTime()}".toPath()
        try {
            val store = HermesEndpointStore(dir)
            assertEquals(HermesValidation.DEFAULT_ENDPOINT_URL, store.loadEndpointUrl())
            assertEquals("https://custom.civil.ist", store.saveEndpointUrl("https://custom.civil.ist/"))
            assertEquals("https://custom.civil.ist", store.loadEndpointUrl())
            assertFailsWith<IllegalArgumentException> {
                store.saveEndpointUrl("http://insecure.example")
            }
        } finally {
            FileSystem.SYSTEM.deleteRecursively(dir)
        }
    }

    @Test
    fun ktorTransportRejectsOversizedChunkedResponseWhileStreaming() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/rpc/list") { exchange ->
            // Chunked transfer (length = 0) so no Content-Length header is sent; streams > 64 KiB.
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                val chunk = ByteArray(8192) { 'x'.code.toByte() }
                repeat(12) {
                    runCatching { out.write(chunk); out.flush() }
                }
            }
        }
        server.start()
        try {
            val signer = NostrSignerInternal(KeyPair())
            val client = HermesProvisioningClient(
                endpointUrlProvider = { "http://127.0.0.1:${server.address.port}" },
                httpTransport = KtorHermesHttpTransport(),
                allowLoopbackHttp = true,
            )
            val err = assertFailsWith<HermesProvisioningException> {
                client.list(signer)
            }
            assertTrue(err.message.orEmpty().contains("64 KiB"))
        } finally {
            server.stop(0)
        }
    }
}
