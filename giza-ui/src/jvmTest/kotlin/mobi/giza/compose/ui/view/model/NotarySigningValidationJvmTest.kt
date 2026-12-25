package mobi.giza.compose.ui.view.model

import mobi.giza.compose.managers.matchesSigningRequest
import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NotarySigningValidationJvmTest {
    private val publicKey = "de1a1e64d1c4e0d6bd97b0e73d4dfd0e1ec1cdd1e6d8d0e2b9a7f3c5d0e1a2b3"
    private val createdAt = 1_700_000_000L
    private val kind = 1
    private val tags = arrayOf(arrayOf("p", "recipient"), arrayOf("e", "event", "relay"))
    private val content = "requested content"

    private fun event(
        eventPublicKey: String = publicKey,
        eventCreatedAt: Long = createdAt,
        eventKind: Int = kind,
        eventTags: Array<Array<String>> = tags,
        eventContent: String = content,
    ) = Event(
        id = "id",
        pubKey = eventPublicKey,
        createdAt = eventCreatedAt,
        kind = eventKind,
        tags = eventTags,
        content = eventContent,
        sig = "sig",
    )

    private fun Event.matchesRequest() = matchesSigningRequest(
        this@NotarySigningValidationJvmTest.publicKey,
        this@NotarySigningValidationJvmTest.createdAt,
        this@NotarySigningValidationJvmTest.kind,
        this@NotarySigningValidationJvmTest.tags,
        this@NotarySigningValidationJvmTest.content,
    )

    @Test
    fun `the exact signing request matches`() {
        assertTrue(event().matchesRequest())
    }

    @Test
    fun `any changed signed field is rejected`() {
        val changed = listOf(
            "pubkey" to event(eventPublicKey = "aa11bb22cc33dd44ee55ff6600778899aabbccddeeff00112233445566778899"),
            "createdAt" to event(eventCreatedAt = createdAt + 1),
            "kind" to event(eventKind = kind + 1),
            "tag value" to event(eventTags = arrayOf(arrayOf("p", "recipient"), arrayOf("e", "event", "other-relay"))),
            "tag order" to event(eventTags = tags.reversedArray()),
            "content" to event(eventContent = "changed content"),
        )

        changed.forEach { (field, event) -> assertFalse(event.matchesRequest(), field) }
    }
}
