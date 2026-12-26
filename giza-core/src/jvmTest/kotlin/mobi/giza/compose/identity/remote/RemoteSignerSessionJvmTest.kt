package mobi.giza.compose.identity.remote

import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponse
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteSignerSessionJvmTest {
    private val clientKeyPair = KeyPair()
    private val clientSigner = NostrSignerInternal(clientKeyPair)
    private val clientPublicKey = clientKeyPair.pubKey.toHexKey()
    private val remoteKeyPair = KeyPair()
    private val remoteSigner = NostrSignerInternal(remoteKeyPair)
    private val remotePublicKey = remoteKeyPair.pubKey.toHexKey()
    private val secret = "pairing-secret"

    private fun validator() = NostrConnectPairingValidator(clientPublicKey, clientSigner, secret)

    private suspend fun response(
        result: String? = secret,
        error: String? = null,
        recipient: String = clientPublicKey,
    ): NostrConnectEvent = NostrConnectEvent.create(
        BunkerResponse(id = "connect", result = result, error = error),
        recipient,
        remoteSigner,
    )

    @Test
    fun `the exact secret is accepted`() = runTest {
        val validator = validator()

        validator.onEvent(response())

        assertTrue(validator.remoteSignerPublicKey.isCompleted)
        assertEquals(remotePublicKey, validator.remoteSignerPublicKey.await())
    }

    @Test
    fun `a bare ack is rejected`() = runTest {
        val validator = validator()

        validator.onEvent(response(result = "ack"))

        assertFalse(validator.remoteSignerPublicKey.isCompleted)
    }

    @Test
    fun `a signed decryptable response for another recipient is rejected`() = runTest {
        val validator = validator()
        val encryptedForClient = response()
        val wrongRecipient = remoteSigner.sign<NostrConnectEvent>(
            createdAt = encryptedForClient.createdAt,
            kind = encryptedForClient.kind,
            tags = arrayOf(arrayOf("p", KeyPair().pubKey.toHexKey())),
            content = encryptedForClient.content,
        )

        validator.onEvent(wrongRecipient)

        assertFalse(validator.remoteSignerPublicKey.isCompleted)
    }

    @Test
    fun `a forged response is rejected`() = runTest {
        val validator = validator()
        val valid = response()
        val forged = NostrConnectEvent(
            id = valid.id,
            pubKey = valid.pubKey,
            createdAt = valid.createdAt,
            tags = valid.tags,
            content = valid.content,
            sig = valid.sig.replaceRange(0, 1, if (valid.sig.startsWith("0")) "1" else "0"),
        )

        validator.onEvent(forged)

        assertFalse(validator.remoteSignerPublicKey.isCompleted)
    }

    @Test
    fun `an unauthenticated error from an unidentified signer is ignored and does not abort pairing`() = runTest {
        val validator = validator()
        val attackerSigner = NostrSignerInternal(KeyPair())

        val spoofedError = NostrConnectEvent.create(
            BunkerResponse(id = "connect", result = null, error = "denied"),
            clientPublicKey,
            attackerSigner,
        )
        validator.onEvent(spoofedError)
        validator.onEvent(response(result = null, error = "denied"))

        assertFalse(validator.remoteSignerPublicKey.isCompleted, "unauthenticated errors must not abort pairing")

        // The genuine signer proving knowledge of the pairing secret still succeeds.
        validator.onEvent(response())
        assertTrue(validator.remoteSignerPublicKey.isCompleted)
        assertEquals(remotePublicKey, validator.remoteSignerPublicKey.await())
    }
}
