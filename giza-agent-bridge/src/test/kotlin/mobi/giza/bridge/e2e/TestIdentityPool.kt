package mobi.giza.bridge.e2e

import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import java.security.MessageDigest

/**
 * A fixed, deterministic set of test identities.
 *
 * Regenerating a random key per run makes every npub new, and a real relay has to allowlist
 * each one before it may write. Deriving from a constant seed instead means the same npubs
 * come back forever, so allowlisting them on `relay.twentyone.ist` is a one-time operation.
 *
 * **Test-only.** These private keys are public by construction; never use them for anything
 * holding value.
 */
object TestIdentityPool {
    private const val SEED = "giza-e2e-identity-pool-v1"

    /** Reserved index for the human/inviter identity, kept out of the client range. */
    const val HUMAN_INDEX: Int = 1000

    fun keys(count: Int, offset: Int = 0): List<KeyPair> = (offset until offset + count).map { index ->
        val digest = MessageDigest.getInstance("SHA-256").digest("$SEED/$index".toByteArray())
        KeyPair(privKey = digest)
    }

    fun pubkeysHex(count: Int): List<String> = keys(count).map { it.pubKey.toHexKey().lowercase() }
}
