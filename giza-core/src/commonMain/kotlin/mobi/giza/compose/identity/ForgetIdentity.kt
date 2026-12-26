package mobi.giza.compose.identity

import mobi.giza.compose.repository.NostrRepository

/**
 * Takes an identity off the device: the credential out of the file, its preference
 * files deleted, its metadata hidden, its account rows gone -- in that order, so a
 * failure partway leaves the credential on disk rather than an identity the selector
 * lists but nothing can open. The caller then re-lists and clears the active identity.
 *
 * Lifted out of `NostrSecretViewModel.forgetKey`, where it was written for an nsec, so
 * that the two exits a read-only identity has -- sign out, and *use a different key* on
 * the not-found screen -- run the same sequence rather than a copy of it. The first step
 * is the same call for both credential kinds since the credentials file; only a profile
 * made from a recovery phrase is refused, because the phrase would derive the key again
 * and this does not remove phrases. There is no wallet behind one any more
 * (docs/giza-wallet-removal.md), so removing the phrase as well is now only a question
 * of how strongly to confirm it -- not yet asked.
 *
 * The two writers are injected as functions so the sequence can be pinned in a test
 * without a key store, as the nsec view model's already is.
 */
object ForgetIdentity {

    sealed interface Outcome {
        /** The device no longer holds anything for the identity. */
        data object Forgotten : Outcome

        /** A profile made from a recovery phrase: the phrase derives its key, and this does not remove phrases. */
        data object PhraseAttached : Outcome

        /** The credentials file could not be read; nothing was changed. */
        data object CannotForget : Outcome
    }

    suspend fun forget(
        identity: Identity,
        nostrRepository: NostrRepository,
        forgetNostrCredential: suspend (Identity) -> IdentityWriter.ForgetNostrCredentialResult,
        hideIdentityMetadata: suspend (Identity) -> Unit,
    ): Outcome = when (forgetNostrCredential(identity)) {
        is IdentityWriter.ForgetNostrCredentialResult.Forgotten -> {
            hideIdentityMetadata(identity)
            // The kind 0 that made it a local account, and anything queued that can now
            // never be signed. Published events and the profile cache stay.
            nostrRepository.forgetLocalAccount(identity.nostrPublicKey)
            Outcome.Forgotten
        }
        is IdentityWriter.ForgetNostrCredentialResult.PhraseAttached -> Outcome.PhraseAttached
        is IdentityWriter.ForgetNostrCredentialResult.CannotLoadKeys -> Outcome.CannotForget
    }
}
