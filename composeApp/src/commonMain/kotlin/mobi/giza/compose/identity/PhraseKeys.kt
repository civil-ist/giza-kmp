package mobi.giza.compose.identity

import fr.acinq.bitcoin.DeterministicWallet
import fr.acinq.bitcoin.KeyPath
import fr.acinq.bitcoin.MnemonicCode
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.byteVector
import fr.acinq.phoenix.data.WalletId

/**
 * What a recovery phrase derives, now that it backs a key and no wallet
 * (docs/giza-wallet-removal.md, Phase 6).
 *
 * Two things, and both have to come out byte for byte as they did when lightning-kmp's
 * `LocalKeyManager` derived them, or a phrase restored here is somebody else:
 *
 *  - the nostr key, at NIP-06's `m/44'/1237'/0'/0/0`. `LocalKeyManager` took account
 *    `1'` off mainnet, but its chain was a constant, `Chain.Mainnet`, so no profile was
 *    ever made on the other branch;
 *  - the profile's id: the hash160 of the key at `m/50'/0'`, which was the node key
 *    (`LocalKeyManager.nodeKeyBasePath` on mainnet). The node is gone; the id is not,
 *    because it names the profile's preference files and saved metadata, and a new id
 *    would lose them without a word.
 *
 * Plain BIP32 over the BIP39 seed with an empty passphrase, which is what
 * `LocalKeyManager` did underneath. `ForkCompatibilityTest` pins both on NIP-06's own
 * test vector.
 */
object PhraseKeys {
    private val NOSTR_KEY_PATH = KeyPath("m/44'/1237'/0'/0/0")
    private val PROFILE_ID_PATH = KeyPath("m/50'/0'")

    /** The nostr key [words] derive. */
    fun nostrPrivateKey(words: List<String>): PrivateKey =
        master(words).derivePrivateKey(NOSTR_KEY_PATH).privateKey

    /** The id a profile made from [words] is filed under. */
    fun profileId(words: List<String>): WalletId =
        WalletId(master(words).derivePrivateKey(PROFILE_ID_PATH).publicKey)

    private fun master(words: List<String>): DeterministicWallet.ExtendedPrivateKey =
        DeterministicWallet.generate(MnemonicCode.toSeed(words, "").byteVector())
}
