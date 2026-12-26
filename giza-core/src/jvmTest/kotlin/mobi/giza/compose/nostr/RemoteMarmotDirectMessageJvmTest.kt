package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.runBlocking

/** NIP-46-specific boundaries that the synchronous delivery tests cannot exercise. */
class RemoteMarmotDirectMessageJvmTest {
    private val alice = NostrSignerSync(KeyPair())
    private val bobKeys = KeyPair()
    private val carolKeys = KeyPair()

    private class RemoteSigner(
        private val delegate: NostrSignerInternal,
        private val onDecrypt: suspend () -> String = { "" },
    ) : NostrSigner(delegate.pubKey) {
        var decryptions = 0

        override fun isWriteable(): Boolean = true
        override suspend fun <T : Event> sign(createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String): T =
            delegate.sign(createdAt, kind, tags, content)
        override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip04Encrypt(plaintext, toPublicKey)
        override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip04Decrypt(ciphertext, fromPublicKey)
        override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip44Encrypt(plaintext, toPublicKey)
        override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String {
            decryptions++
            val result = onDecrypt()
            return if (result.isEmpty()) delegate.nip44Decrypt(ciphertext, fromPublicKey) else result
        }
        override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent = delegate.decryptZapEvent(event)
        override suspend fun deriveKey(nonce: HexKey): HexKey = delegate.deriveKey(nonce)
        override suspend fun signPsbt(psbtHex: String): String = delegate.signPsbt(psbtHex)
        override fun hasForegroundSupport(): Boolean = true
    }

    private fun wrapToBob(): Event = MarmotDirectMessage.wrap(
        signer = alice,
        recipientPublicKey = bobKeys.pubKey.toHexKey(),
        kind = ChatMessageEvent.KIND,
        createdAt = 1_700_000_000,
        tags = emptyArray(),
        content = "for bob only",
    )

    @Test
    fun `a bystander is unreadable without asking their remote signer`() = runBlocking {
        val carol = RemoteSigner(NostrSignerInternal(carolKeys)) {
            throw AssertionError("a bystander must not issue a NIP-46 decrypt")
        }

        val delivery = MarmotDirectMessage.classify(wrapToBob(), carol, alice.pubKey)

        assertEquals(MarmotDirectMessage.Delivery.Unreadable, delivery)
        assertEquals(0, carol.decryptions)
    }

    @Test
    fun `the recipient reads through an async signer`() = runBlocking {
        val bob = RemoteSigner(NostrSignerInternal(bobKeys))

        val delivery = MarmotDirectMessage.classify(wrapToBob(), bob, alice.pubKey)

        val readable = assertIs<MarmotDirectMessage.Delivery.Readable>(delivery)
        assertEquals("for bob only", readable.opened.rumor.content)
        assertEquals(2, bob.decryptions)
    }

    @Test
    fun `a signer timeout escapes instead of becoming a permanent unreadable line`(): Unit = runBlocking {
        val bob = RemoteSigner(NostrSignerInternal(bobKeys)) {
            throw SignerExceptions.TimedOutException("Amber is offline")
        }

        assertFailsWith<SignerExceptions.TimedOutException> {
            MarmotDirectMessage.classify(wrapToBob(), bob, alice.pubKey)
        }
    }

    @Test
    fun `cancellation is not swallowed as a decryption failure`(): Unit = runBlocking {
        val bob = RemoteSigner(NostrSignerInternal(bobKeys)) {
            throw CancellationException("profile switched")
        }

        assertFailsWith<CancellationException> {
            MarmotDirectMessage.classify(wrapToBob(), bob, alice.pubKey)
        }
    }
}
