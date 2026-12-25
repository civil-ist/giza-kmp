package mobi.giza.compose.identity.recoverycode

import fr.acinq.bitcoin.MnemonicCode
import fr.acinq.phoenix.utils.MnemonicLanguage

/**
 * What a recovery code derives: twenty-four words, and from them everything a phrase does.
 *
 * The code's root key is read as BIP39 entropy -- thirty-two bytes and their eight checksum
 * bits are exactly twenty-four words -- and the words go to `PhraseKeys` as they stand: the
 * empty passphrase, BIP32, NIP-06's path for the nostr key and `m/50'/0'` for the profile id.
 * So a code is a 24-word phrase in another notation, its words typed into any NIP-06 client
 * land on the npub Giza shows, and every path a phrase will ever have, a code has too.
 *
 * The words do not give the code back: the HMAC under [RecoveryCode.rootKey] runs one way.
 * See docs/recovery-code-v3.md, "The one decision". `RecoveryCodeKeysTest` pins three codes
 * to their words, npub and id, cross-checked against docs/scripts/recovery-code-keys.py.
 */
object RecoveryCodeKeys {

    /** The 24 words [code] is. */
    fun words(code: RecoveryCode): List<String> =
        MnemonicCode.toMnemonics(code.rootKey().toByteArray(), MnemonicLanguage.English.wordlist())
}
