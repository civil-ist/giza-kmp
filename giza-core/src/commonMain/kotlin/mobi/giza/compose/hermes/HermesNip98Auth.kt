package mobi.giza.compose.hermes

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import mobi.giza.compose.extensions.toHex

/**
 * Builds NIP-98 HTTP authorization headers (`kind:27235`) signed through Giza's unified
 * [NostrSigner], so both local keys and NIP-46 remote signers (Amber) work identically.
 */
object HermesNip98Auth {
    const val KIND: Int = 27235

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun buildAuthorizationHeader(
        signer: NostrSigner,
        method: String,
        url: String,
        bodyBytes: ByteArray,
        createdAt: Long = Clock.System.now().epochSeconds,
    ): String {
        val tags = buildList {
            add(arrayOf("u", url))
            add(arrayOf("method", method.uppercase()))
            if (bodyBytes.isNotEmpty()) {
                add(arrayOf("payload", sha256(bodyBytes).toHex()))
            }
        }.toTypedArray()

        val template = EventTemplate<Event>(
            createdAt = createdAt,
            kind = KIND,
            tags = tags,
            content = "",
        )
        val signedEvent = signer.sign(template)
        val encoded = Base64.encode(signedEvent.toJson().encodeToByteArray())
        return "Nostr $encoded"
    }
}
