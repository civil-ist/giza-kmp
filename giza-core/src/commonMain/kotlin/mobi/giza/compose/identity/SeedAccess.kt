package mobi.giza.compose.identity

import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.data.DecryptSeedResult

/**
 * Read-only access to the recovery phrase behind a profile, for a host's own wallet
 * (docs/giza-library.md, D9).
 *
 * The library keeps profiles' phrases in `seed.dat` and is the only thing that writes it. A host
 * that keeps a wallet of its own -- Curare's Phoenix wallet, Mantra's -- needs the words of the
 * profile it is running as to start that wallet, and reads them through here rather than through
 * a `SeedManager` of its own: two copies of the seed code are a duplicate-class failure today, and
 * two opinions about what a phrase means once Phase 1 rewrites the storage under the library. When
 * it does, this is what keeps the host working.
 *
 * Nothing here writes, and nothing here is cached: each call reads the store as it stands.
 */
class SeedAccess internal constructor(private val load: () -> DecryptSeedResult) {

    constructor(phoenixGlobal: PhoenixGlobal) : this({ loadAndDecryptSeed(phoenixGlobal) })

    /** What reading a profile's phrase came to. */
    sealed interface Phrase {
        /** The phrase, as written down. */
        class Words(val words: List<String>) : Phrase {
            override fun toString(): String = "Words(***)"
            override fun equals(other: Any?): Boolean = other is Words && other.words == words
            override fun hashCode(): Int = words.hashCode()
        }

        /**
         * The profile has no phrase on this device: a bare key, a remote signer, a public key, or a
         * phrase profile whose seed the device no longer holds.
         */
        data object None : Phrase

        /** The store could not be read -- a key store that would not open, a file that would not parse. */
        data class Unreadable(val reason: String) : Phrase
    }

    /** The phrase [identity] was made from. Only a phrase profile -- [IdentityKind.hasBackup] -- has one. */
    fun phraseOf(identity: Identity): Phrase {
        if (!identity.kind.hasBackup) return Phrase.None
        return when (val result = load()) {
            is DecryptSeedResult.Success -> result.userWalletsMap[identity.id]?.let { Phrase.Words(it.words) } ?: Phrase.None
            DecryptSeedResult.Failure.SeedFileNotFound -> Phrase.None
            is DecryptSeedResult.Failure -> Phrase.Unreadable(result::class.simpleName ?: "unreadable")
        }
    }
}
