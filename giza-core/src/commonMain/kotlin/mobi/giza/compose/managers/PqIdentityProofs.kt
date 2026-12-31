package mobi.giza.compose.managers

import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountIdentityProofV3
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountPqIdentity
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountPqSeedStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.crypto.mldsa.MlDsaKeyPair
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import mobi.giza.compose.PlatformLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.AccountPqSeed
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.nostr.MarmotProfile

/**
 * Where an account's ML-DSA-44 seed lives: the encrypted `AccountPqSeed` row. Fail-closed as
 * [AccountPqSeedStore] asks: a row that does not decrypt throws rather than reading as absent,
 * so a locked or damaged store never mints a second key for the account.
 */
internal class GizaPqSeedStore(private val database: GizaDatabase) : AccountPqSeedStore {
    override suspend fun load(account: HexKey): ByteArray? = database.accountPqSeedDao().get(account.lowercase())?.seed

    override suspend fun save(account: HexKey, seed: ByteArray) {
        database.accountPqSeedDao().upsert(AccountPqSeed(publicKey = account.lowercase(), seed = seed.copyOf()))
    }

    override suspend fun delete(account: HexKey) {
        database.accountPqSeedDao().delete(account.lowercase())
    }
}

/**
 * The `0x8011` account identity proof on this app's own KeyPackages and leaves
 * (docs/post-quantum-ciphersuites.md, Phase 1).
 *
 * Only a profile whose key is on this device carries one. The proof's classical half is a
 * kind 490 the account signs, once per leaf, since it covers that leaf's signature key; a NIP-46
 * signer would be asked for one per room on every refresh. Those profiles keep the `0x8009`
 * proof alone, as every peer before MDK 0.24 does, and still fit every group that does not
 * require `0x8011`.
 */
internal class PqIdentityProofs(database: GizaDatabase) {
    private val store = GizaPqSeedStore(database)
    private val lock = PlatformLock()
    private val identities = mutableMapOf<HexKey, AccountPqIdentity>()

    /** [account]'s post-quantum identity, one per account for this database. */
    fun identityFor(account: HexKey): AccountPqIdentity {
        val key = account.lowercase()
        return lock.withLock { identities.getOrPut(key) { AccountPqIdentity(store, key) } }
    }

    /** The ML-DSA keypair [signer]'s KeyPackages and leaves carry, or null for a signer that does not sign on this device. */
    suspend fun keyPairFor(signer: NostrSigner): MlDsaKeyPair? =
        if (carriesProof(signer)) identityFor(signer.pubKey).keyPair() else null

    /** The encoded `0x8011` proof over [mlsSignatureKey] in a group of [ciphersuite], or null as [keyPairFor] is. */
    suspend fun proofFor(signer: NostrSigner, ciphersuite: MlsCiphersuite, mlsSignatureKey: ByteArray): ByteArray? {
        val keyPair = keyPairFor(signer) ?: return null
        return AccountIdentityProofV3.create(signer, keyPair, ciphersuite, mlsSignatureKey).encode()
    }

    companion object {
        /** Whether [signer]'s leaves carry `0x8011`: only a key held on this device signs the kind 490 freely. */
        fun carriesProof(signer: NostrSigner): Boolean = signer is NostrSignerInternal

        /**
         * What this app's ordinary leaves can carry: [GIZA_ORDINARY_SUPPORTED_COMPONENTS] and the
         * `0x8014` wrap key every KeyPackage now has, since ordinary rooms take kind 442 Welcomes
         * (docs/post-quantum-ciphersuites.md, Phase 5). The agent bridge keeps the constant alone.
         */
        val ORDINARY_COMPONENTS: List<Int> = GIZA_ORDINARY_SUPPORTED_COMPONENTS + AppComponentIds.NOSTR_WELCOME_WRAP_KEY_V1

        /** What [signer]'s KeyPackages and leaves advertise: [ORDINARY_COMPONENTS], and `0x8011` with its proof. */
        fun advertisedComponents(signer: NostrSigner?): List<Int> =
            CurrentProfileGroupFactory.withPqAdvertisement(ORDINARY_COMPONENTS, signer != null && carriesProof(signer))

        /** The post-quantum suite this app runs, `0x0020` (docs/post-quantum-ciphersuites.md, Phase 3). */
        val PQ_SUITE: MlsCiphersuite = MlsCiphersuite.MLS_128_MLKEM768X25519_CHACHA20POLY1305_SHA384_MLDSA44

        /**
         * The suites [signer]'s KeyPackages and leaves list, `0x0001` first. `0x0020` only with the
         * `0x8011` proof: White Noise's post-quantum groups require it, so a package of that suite
         * without it could be added nowhere.
         */
        fun supportedCiphersuites(signer: NostrSigner?): List<Int> =
            if (signer != null && carriesProof(signer)) listOf(MlsCiphersuite.DEFAULT.id, PQ_SUITE.id) else listOf(MlsCiphersuite.DEFAULT.id)

        /** The suite of a stored package, or null when its bytes do not decode. */
        fun suiteOf(bundle: MarmotKeyPackageBundle): Int? =
            runCatching { KeyPackageUtils.decodeKeyPackage(bundle.tlsEncodedMarmotKeyPackage).cipherSuite }.getOrNull()

        /**
         * Whether [bundle] is a package of [suite] that advertises everything [signer]'s packages
         * now do: its components and every suite it runs. One from before `0x8011` or `0x0020`
         * falls short and is replaced.
         */
        fun isCurrentFor(bundle: MarmotKeyPackageBundle, suite: Int, signer: NostrSigner): Boolean = runCatching {
            val keyPackage = KeyPackageUtils.decodeKeyPackage(bundle.tlsEncodedMarmotKeyPackage)
            keyPackage.cipherSuite == suite &&
                AccountDevicesV1.advertised(keyPackage.leafNode.extensions).containsAll(advertisedComponents(signer)) &&
                keyPackage.leafNode.capabilities.ciphersuites.containsAll(supportedCiphersuites(signer))
        }.getOrDefault(false)

        /** Whether [active] holds a current-profile package of every suite [signer] runs, each current. */
        fun coversCurrentProfile(active: List<MarmotKeyPackageBundle>, signer: NostrSigner): Boolean =
            supportedCiphersuites(signer).all { suite ->
                active.any { it.profileOrLegacy == MarmotProfile.CURRENT && !it.consumed && !it.rotated && isCurrentFor(it, suite, signer) }
            }
    }
}
