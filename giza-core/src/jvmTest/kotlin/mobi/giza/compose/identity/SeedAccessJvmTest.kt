package mobi.giza.compose.identity

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.data.DecryptSeedResult
import fr.acinq.phoenix.data.UserWallet
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.Path.Companion.toPath

/**
 * What a host's wallet is handed for a profile (docs/giza-library.md, D9): its phrase, only for a
 * phrase profile, and never a failure dressed as "no phrase".
 */
class SeedAccessJvmTest {
    private val words = "abandon ability able about above absent absorb abstract absurd abuse access accident".split(" ")

    private fun prefs(name: String) = PreferenceDataStoreFactory.createWithPath {
        Files.createTempDirectory("seed-access").resolve("$name.preferences_pb").toString().toPath()
    }

    private fun identity(kind: IdentityKind, key: String = "01"): Identity {
        val privateKey = PrivateKey(ByteVector32(key.repeat(32)))
        return Identity.signing(
            id = privateKey.publicKey().xOnly().toWalletId(),
            kind = kind,
            nostrPrivateKey = privateKey,
            userPrefs = UserPrefs(prefs("user-$key")),
            internalPrefs = InternalPrefs(prefs("internal-$key")),
        )
    }

    private fun storeWith(vararg ids: WalletId) =
        DecryptSeedResult.Success(ids.associateWith { UserWallet(walletId = it, nodeId = "node", words = words) })

    @Test
    fun `a phrase profile's words are its seed's`() {
        val profile = identity(IdentityKind.Mnemonic)

        assertEquals(SeedAccess.Phrase.Words(words), SeedAccess { storeWith(profile.id) }.phraseOf(profile))
    }

    @Test
    fun `a recovery-code profile is a phrase profile too`() {
        val profile = identity(IdentityKind.RecoveryCode)

        assertEquals(SeedAccess.Phrase.Words(words), SeedAccess { storeWith(profile.id) }.phraseOf(profile))
    }

    @Test
    fun `a bare key has no phrase, even where a seed shares its id`() {
        val bare = identity(IdentityKind.NostrSecret)

        assertEquals(SeedAccess.Phrase.None, SeedAccess { storeWith(bare.id) }.phraseOf(bare))
    }

    @Test
    fun `a phrase profile whose seed is gone has none, and an absent store is not a failure`() {
        val profile = identity(IdentityKind.Mnemonic)
        val other = identity(IdentityKind.Mnemonic, key = "02")

        assertEquals(SeedAccess.Phrase.None, SeedAccess { storeWith(other.id) }.phraseOf(profile))
        assertEquals(SeedAccess.Phrase.None, SeedAccess { DecryptSeedResult.Failure.SeedFileNotFound }.phraseOf(profile))
    }

    @Test
    fun `a store that cannot be read says so, rather than having no phrase`() {
        val profile = identity(IdentityKind.Mnemonic)

        val read = SeedAccess { DecryptSeedResult.Failure.KeyStoreFailure(IllegalStateException("locked")) }.phraseOf(profile)

        assertTrue(read is SeedAccess.Phrase.Unreadable, "$read")
    }

    @Test
    fun `the words never reach a log line`() {
        val text = SeedAccess.Phrase.Words(words).toString()

        assertFalse(words.any { it in text }, text)
    }
}
