package mobi.giza.compose

import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The premise of docs/confederation.md's D5, against quartz's real NIP-44: two devices that
 * hold the same ephemeral secret, nonce and plaintext produce the same payload, byte for
 * byte, and the coordinator alone opens it with their own key.
 */
class ConfederationSealPremiseJvmTest {
    private val ephemeral = PrivateKey.fromHex("11".repeat(32))
    private val coordinator = PrivateKey.fromHex("22".repeat(32))
    private val coordinatorPublic = coordinator.publicKey().xOnly().value.toByteArray()
    private val nonce = ByteArray(32) { it.toByte() }
    private val plaintext = """{"v":1,"admins":["aa","bb"]}"""

    private fun seal(nip44: Nip44v2, text: String = plaintext) = nip44.encryptWithNonce(
        text,
        nip44.getConversationKey(ephemeral.value.toByteArray(), coordinatorPublic),
        nonce,
    ).encodePayload()

    @Test
    fun `two devices seal the same plaintext to the same bytes`() {
        assertEquals(seal(Nip44v2()), seal(Nip44v2()))
    }

    @Test
    fun `another plaintext seals to other bytes`() {
        assertNotEquals(seal(Nip44v2()), seal(Nip44v2(), """{"v":1,"admins":["aa"]}"""))
    }

    @Test
    fun `the coordinator opens it with their own key and the ephemeral public key`() {
        val opened = Nip44v2().decrypt(
            seal(Nip44v2()),
            coordinator.value.toByteArray(),
            ephemeral.publicKey().xOnly().value.toByteArray(),
        )
        assertEquals(plaintext, opened)
    }
}
