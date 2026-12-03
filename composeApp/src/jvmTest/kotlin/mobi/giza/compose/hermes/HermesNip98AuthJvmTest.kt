package mobi.giza.compose.hermes

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.extensions.toHex

class HermesNip98AuthJvmTest {

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun buildsValidSignedNip98HeaderWithPayloadHash() = runTest {
        val signer = NostrSignerInternal(KeyPair())
        val url = "https://agents.civil.ist/v1/rpc/create"
        val body = """{"action":"create","name":"ops"}""".encodeToByteArray()

        val header = HermesNip98Auth.buildAuthorizationHeader(
            signer = signer,
            method = "POST",
            url = url,
            bodyBytes = body,
            createdAt = 1_795_640_000L,
        )

        assertTrue(header.startsWith("Nostr "))
        val eventJson = Base64.decode(header.removePrefix("Nostr ")).decodeToString()
        val event = Event.fromJsonOrNull(eventJson)
        assertNotNull(event)
        assertEquals(27235, event.kind)
        assertEquals("", event.content)
        assertEquals(1_795_640_000L, event.createdAt)
        assertEquals(signer.pubKey, event.pubKey)
        assertTrue(event.verify())

        val tagsByName = event.tags.associate { it[0] to it[1] }
        assertEquals(url, tagsByName["u"])
        assertEquals("POST", tagsByName["method"])
        assertEquals(sha256(body).toHex(), tagsByName["payload"])
    }
}
