package mobi.giza.compose.repository

import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import mobi.giza.compose.nostr.MarmotProfile
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlinx.coroutines.flow.Flow

interface MarmotRepository {

    /**
     * Publish this identity's KeyPackages -- one per profile in [profiles], each
     * profile this app publishes by default -- and keep the bundles that back them. Needs a [keyPair] that can sign:
     * the current profile's leaf carries a proof only the account key can make.
     */
    suspend fun publishMarmotKeyPackageBundle(
        keyPair: KeyPair,
        profiles: Set<MarmotProfile> = MarmotProfile.PUBLISHED,
    )

    /** Suspending [NostrSigner] variant supporting both local keys and NIP-46 remote signers. */
    suspend fun publishMarmotKeyPackageBundle(
        signer: NostrSigner,
        profiles: Set<MarmotProfile> = MarmotProfile.PUBLISHED,
    ): Unit = throw UnsupportedOperationException("publishMarmotKeyPackageBundle(NostrSigner) not implemented")

    /**
     * Publish only the KeyPackages [profiles] lack: a slot with no current package, as when a
     * Welcome consumed the `0x0020` one and the primary is still good
     * (docs/post-quantum-ciphersuites.md, Phase 3). [publishMarmotKeyPackageBundle] always mints
     * the primary; this leaves a current one in place.
     */
    suspend fun refillMarmotKeyPackageSlots(
        signer: NostrSigner,
        profiles: Set<MarmotProfile>,
    ) = publishMarmotKeyPackageBundle(signer, profiles)

    suspend fun rotateMarmotKeyPackageBundle(marmotKeyPackageBundle: MarmotKeyPackageBundle)

    suspend fun observeMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>>

    suspend fun getMarmotKeyPackageBundles(publicKey: HexKey): List<MarmotKeyPackageBundle>

    /**
     * The whole outbound backlog for [publicKey], oldest first.
     *
     * See `MarmotInnerEventDao.observeUnprocessedMarmotInnerEvents` for why this is a
     * list: a row that cannot be sent used to be the entire queue. Callers work
     * through it in order, and a row that fails costs only itself.
     */
    suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>>

    /** The bundles still publishable for [publicKey]: neither consumed nor rotated, any profile. */
    suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>>

    suspend fun encryptAndSendMarmotInnerEvent(marmotInnerEvent: MarmotInnerEvent, nostrSignerSync: NostrSignerSync)

    /** Suspending [NostrSigner] variant supporting both local keys and NIP-46 remote signers. */
    suspend fun encryptAndSendMarmotInnerEvent(marmotInnerEvent: MarmotInnerEvent, signer: NostrSigner): Unit =
        throw UnsupportedOperationException("encryptAndSendMarmotInnerEvent(NostrSigner) not implemented")

    /**
     * Ensures every active, already-signed KeyPackage for [publicKey] has a broadcast request
     * targeting each relay in [targetRelays] (matched by normalized URL). Returns the number
     * of missing broadcast requests enqueued.
     */
    suspend fun ensureActiveKeyPackageBroadcasts(
        publicKey: HexKey,
        targetRelays: List<String>,
    ): Int = 0

    /**
     * Marks any unrotated `kind:30443` bundle that has already been superseded by a newer
     * bundle in the same `(publicKey, dTag)` addressable slot as `rotated = true`, returning
     * the number of rows retired.
     */
    suspend fun retireSupersededKeyPackageBundles(publicKey: HexKey): Int = 0

    companion object {
        val NO_OP_MARMOT_KEY_PACKAGE_BUNDLE = object: MarmotRepository {
            override suspend fun publishMarmotKeyPackageBundle(
                keyPair: KeyPair,
                profiles: Set<MarmotProfile>,
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun rotateMarmotKeyPackageBundle(marmotKeyPackageBundle: MarmotKeyPackageBundle) {
                TODO("Not yet implemented")
            }

            override suspend fun observeMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> {
                TODO("Not yet implemented")
            }

            override suspend fun getMarmotKeyPackageBundles(publicKey: HexKey): List<MarmotKeyPackageBundle> {
                return emptyList()
            }

            override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> {
                TODO("Not yet implemented")
            }

            override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> {
                TODO("Not yet implemented")
            }

            override suspend fun encryptAndSendMarmotInnerEvent(
                marmotInnerEvent: MarmotInnerEvent,
                nostrSignerSync: NostrSignerSync
            ) {
                TODO("Not yet implemented")
            }
        }
    }
}