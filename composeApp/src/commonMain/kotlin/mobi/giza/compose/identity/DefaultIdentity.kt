package mobi.giza.compose.identity

import co.touchlab.kermit.Logger
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.data.DecryptNostrCredentialsResult
import fr.acinq.phoenix.data.DecryptSeedResult
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.managers.DataStoreManager
import fr.acinq.phoenix.managers.NostrCredentialManager
import fr.acinq.phoenix.managers.RecoveryCodeManager
import fr.acinq.phoenix.data.DecryptRecoveryCodesResult
import kotlinx.coroutines.flow.first
import mobi.giza.compose.extensions.getGlobalPrefs
import mobi.giza.compose.identity.remote.HostKeySeedStore

import mobi.giza.compose.ui.view.model.loadAndDecryptSeed

/**
 * The profile that opens on launch, read with no screen and no view model: what a background
 * sync runs as. docs/notifications-and-background-sync.md, D6 and Phase 9.
 *
 * The reading half of `SovereignWalletViewModel.listIdentities`, without its two writes -- the
 * migration of an old key file and the repair of a seed's missing credential. Both belong to a
 * launch somebody is watching; a background job that rewrote a credentials file nobody could see
 * fail would be the wrong place for either. A seed whose credential is missing is still found, by
 * the derivation the repair would have written.
 *
 * Null for anything but a signing profile: none chosen, its files unreadable, or a public key
 * only -- which can open no gift wrap and so has nothing to sync for.
 */
object DefaultIdentity {
    private val logger = Logger.withTag("DefaultIdentity")

    suspend fun load(phoenixGlobal: PhoenixGlobal): Identity? {
        val defaultId = getGlobalPrefs(phoenixGlobal).getDefaultWallet.first() as? WalletId ?: return null

        val wallets = when (val result = loadAndDecryptSeed(phoenixGlobal)) {
            is DecryptSeedResult.Success -> result.userWalletsMap
            is DecryptSeedResult.Failure.SeedFileNotFound -> emptyMap()
            else -> {
                logger.w { "Seed file unreadable in the background: $result" }
                emptyMap()
            }
        }
        val credentials = when (val result = NostrCredentialManager.loadAndDecrypt(phoenixGlobal)) {
            is DecryptNostrCredentialsResult.Success -> result.credentials
            is DecryptNostrCredentialsResult.Failure.FileNotFound -> emptyMap()
            else -> {
                logger.w { "Credentials unreadable in the background: $result" }
                emptyMap()
            }
        }

        val codes = when (val result = RecoveryCodeManager.loadAndDecrypt(phoenixGlobal)) {
            is DecryptRecoveryCodesResult.Success -> StoredIdentity.parseCodes(result.codes)
            else -> emptyMap()
        }

        val stored = StoredIdentity.merge(wallets, credentials, codes)[defaultId]
            ?: wallets[defaultId]?.let { StoredIdentity.mnemonic(it) }
            ?: return null

        val hostSeeds = HostKeySeedStore.loadAndDecrypt(phoenixGlobal)
        val dataStoreManager = DataStoreManager(ctx = phoenixGlobal.ctx, chain = PROFILE_CHAIN)
        return when (stored) {
            is StoredIdentity.Mnemonic -> Identity.signing(
                id = stored.id,
                kind = IdentityKind.Mnemonic,
                nostrPrivateKey = stored.privateKey,
                userPrefs = dataStoreManager.loadUserPrefsForWallet(stored.id),
                internalPrefs = dataStoreManager.loadInternalPrefsForWallet(stored.id),
                hostKeySeed = hostSeeds[stored.nostrPublicKey],
            )
            is StoredIdentity.RecoveryCode -> Identity.signing(
                id = stored.id,
                kind = IdentityKind.RecoveryCode,
                nostrPrivateKey = stored.privateKey,
                userPrefs = dataStoreManager.loadUserPrefsForWallet(stored.id),
                internalPrefs = dataStoreManager.loadInternalPrefsForWallet(stored.id),
                hostKeySeed = hostSeeds[stored.nostrPublicKey],
            )
            is StoredIdentity.NostrSecret -> Identity.signing(
                id = stored.id,
                kind = IdentityKind.NostrSecret,
                nostrPrivateKey = stored.privateKey,
                userPrefs = dataStoreManager.loadUserPrefsForWallet(stored.id),
                internalPrefs = dataStoreManager.loadInternalPrefsForWallet(stored.id),
                hostKeySeed = hostSeeds[stored.nostrPublicKey],
            )
            // Headless background sync skips remote-signer identities: Amber cannot be
            // prompted interactively while the app is off-screen.
            is StoredIdentity.RemoteSigner,
            is StoredIdentity.NostrPublic -> null
        }
    }
}
