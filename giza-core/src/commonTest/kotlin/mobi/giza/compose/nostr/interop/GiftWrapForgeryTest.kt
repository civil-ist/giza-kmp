package mobi.giza.compose.nostr.interop

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.crypto.verifyId
import com.vitorpamplona.quartz.nip01Core.crypto.verifySignature
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Seals that should not open, after nostr-tools' nip59.test.ts ("rejects a seal with an invalid
 * signature"). The wraps around them are honest; only the seal inside is not. Mallory is a real
 * correspondent of bob's here -- only a sender can make a seal bob's key opens -- so what is at
 * stake is not who wrote it but whether the seal's id, the key bob's device files the message
 * under, is one Mallory got to choose.
 */
class GiftWrapForgeryTest {

    private val bob = Nip17Golden.keyPair("bob")
    private val mallory = Nip17Golden.keyPair("mallory")

    private fun seal(author: KeyPair, text: String, createdAt: Long): SealEvent {
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = author.pubKey.toHexKey(),
            ev = EventTemplate(createdAt, ChatMessageEvent.KIND, arrayOf(arrayOf("p", bob.pubKey.toHexKey())), text),
        )
        val signer = NostrSignerSync(author)
        return signer.signNormal(createdAt, SealEvent.KIND, emptyArray(), signer.nip44Encrypt(rumor.toJson(), bob.pubKey.toHexKey()))
    }

    private fun wrap(seal: SealEvent): String =
        GiftWrapEvent.create(event = seal, recipientPubKey = bob.pubKey.toHexKey(), createdAt = seal.createdAt).toJson()

    @Test
    fun `an honest seal opens`() = runTest {
        val honest = seal(mallory, "hello bob", T0)
        val opened = assertNotNull(openAsGiza(wrap(honest), bob))
        assertEquals(honest.id, opened.seal.id)
        assertEquals("hello bob", opened.payload.content)
    }

    /** nostr-tools' case: the seal changed after it was signed, so neither id nor signature holds. */
    @Test
    fun `a seal whose signature does not verify is refused`() = runTest {
        val honest = seal(mallory, "hello bob", T0)
        val retimed = SealEvent(honest.id, honest.pubKey, honest.createdAt + 1, honest.tags, honest.content, honest.sig)
        assertFalse(retimed.verifyId())

        assertNull(openAsGiza(wrap(retimed), bob))
    }

    /**
     * A seal whose `id` is not its hash but another event's -- here an earlier seal of Mallory's
     * own, which bob's device keeps that message under -- signed over that id, so the signature
     * alone checks out. Filed, it would replace the earlier message in place.
     */
    @Test
    fun `a seal whose id is not its own hash is refused`() = runTest {
        val earlier = seal(mallory, "see you at 8", T0)
        val later = seal(mallory, "see you at 6", T0 + 60)
        val claimed = SealEvent(
            id = earlier.id,
            pubKey = later.pubKey,
            createdAt = later.createdAt,
            tags = later.tags,
            content = later.content,
            sig = Nip01Crypto.sign(earlier.id.hexToByteArray(), mallory.privKey!!).toHexKey(),
        )
        assertTrue(claimed.verifySignature())
        assertFalse(claimed.verifyId())

        assertNull(openAsGiza(wrap(claimed), bob))
    }

    private companion object {
        /** 2026-01-01T00:00:00Z, the goldens' clock. */
        const val T0 = 1_767_225_600L
    }
}
