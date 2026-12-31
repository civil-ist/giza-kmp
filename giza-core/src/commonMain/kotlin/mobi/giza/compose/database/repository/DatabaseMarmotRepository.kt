package mobi.giza.compose.database.repository

import com.vitorpamplona.crypto.xwing.XWing
import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.dao.DeliveryReceiptSendCancelledException
import mobi.giza.compose.database.dao.LinkPreviewAlreadySentException
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.model.UnsignedNostrEvent
import mobi.giza.compose.exceptions.MarmotMissingChatGroupException
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.PqIdentityProofs
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageSlots
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import mobi.giza.compose.nostr.DeliveryReceipt
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.repository.MarmotRepository

/**
 * Based on MlsGroupManager in quarts...
 */
class DatabaseMarmotRepository(
    val database: GizaDatabase,
    val scope: CoroutineScope,
    /** The `client` of every KeyPackage published: the host's (`GizaHost.keyPackageClientName`). */
    private val keyPackageClientName: String,
): MarmotRepository {
    private val logger = Logger.withTag(TAG)

    /**
     * Publish this identity's KeyPackages, one per profile in [profiles], and keep the
     * bundles that back them.
     *
     * The current-profile package is what a peer on Amethyst 1.15.2 or White Noise
     * can add to a group: a leaf carrying the account identity proof -- the account
     * key signing a kind-450 template, never published, that names the leaf's own
     * signature key -- and the KeyPackage framed in an MLSMessage. Only the account
     * signer can make that proof, and it has to be made before the leaf is built, so
     * this takes the [keyPair] and not the public key it used to.
     *
     * **It is the only profile published.** The legacy package -- a bare KeyPackage,
     * for builds that decode kind:30443 content that way -- was retired with the
     * rollout, docs/marmot-v2.md Phase 9. The current-profile leaf advertises `0xF2EE`,
     * so a legacy room this app is still in invites with it, and a [profiles] naming
     * the legacy one is refused rather than quietly ignored.
     *
     * Each profile has a slot whose d-tag is minted once and reused on every rotation,
     * so a replacement supersedes the previous event on relays instead of accumulating
     * beside it. A bundle from before slots were recorded has none and gets a fresh
     * one, once.
     */
    override suspend fun publishMarmotKeyPackageBundle(
        keyPair: KeyPair,
        profiles: Set<MarmotProfile>,
    ) {
        requireNotNull(keyPair.privKey) { "Publishing a key package needs an identity that can sign" }
        publishMarmotKeyPackageBundle(NostrSignerInternal(keyPair), profiles)
    }

    override suspend fun publishMarmotKeyPackageBundle(
        signer: NostrSigner,
        profiles: Set<MarmotProfile>,
    ) = publish(signer, profiles, mintPrimary = true)

    override suspend fun refillMarmotKeyPackageSlots(
        signer: NostrSigner,
        profiles: Set<MarmotProfile>,
    ) = publish(signer, profiles, mintPrimary = false)

    /**
     * [mintPrimary] mints the `0x0001` package even when its slot holds a current one, as a
     * rotation asks; every other slot is minted only when it has no current package.
     */
    private suspend fun publish(
        signer: NostrSigner,
        profiles: Set<MarmotProfile>,
        mintPrimary: Boolean,
    ) {
        require(signer.isWriteable()) { "Publishing a key package needs an identity that can sign" }
        require(profiles.all { it in MarmotProfile.PUBLISHED }) { "This app no longer publishes ${profiles - MarmotProfile.PUBLISHED} key packages" }
        val publicKey = signer.pubKey
        logger.d("publishMarmotKeyPackageBundle: $publicKey $profiles")

        val now = TimeUtils.now()

        if (MarmotProfile.CURRENT in profiles) {
            // With the `0x8011` proof beside `0x8009` when the account signs on this device
            // (docs/post-quantum-ciphersuites.md, Phase 1). A seed store that cannot answer throws:
            // nothing is minted rather than a package under a second key.
            val pqKeyPair = database.marmotEngine.pqProofs.keyPairFor(signer)
            val components = PqIdentityProofs.advertisedComponents(signer)
            val suites = PqIdentityProofs.supportedCiphersuites(signer)
            val existingForProfile = database.marmotKeyPackageBundleDao()
                .getAllMarmotKeyPackageBundles(publicKey)
                .filter { it.profileOrLegacy == MarmotProfile.CURRENT }
            // `0x0001` in the primary slot, minted once and reused; each further suite in the slot
            // derived from it, so an inviter pairs the two as one device (foundation/key-packages.md,
            // "Devices and publication slots"; docs/post-quantum-ciphersuites.md, Phase 3).
            val primary = existingForProfile
                .firstOrNull { it.dTag != null && PqIdentityProofs.suiteOf(it) == MlsCiphersuite.DEFAULT.id }?.dTag
                ?: KeyPackageUtils.generateRandomDTag()
            for (suiteId in suites) {
                val slot = if (suiteId == MlsCiphersuite.DEFAULT.id) primary else KeyPackageSlots.deriveSuiteSlotHex(primary, suiteId)
                val covered = existingForProfile.any {
                    it.dTag == slot && !it.consumed && !it.rotated && PqIdentityProofs.isCurrentFor(it, suiteId, signer)
                }
                if (covered && !(mintPrimary && suiteId == MlsCiphersuite.DEFAULT.id)) continue
                // A fresh X-Wing key for this package alone, so an inviter can send its Welcome as
                // kind 442 (nostr-welcome-wrap-key-v1.md; docs/post-quantum-ciphersuites.md, Phase 5).
                val wrapKey = XWing.generateKeyPair()
                val bundle = CurrentProfileGroupFactory.createKeyPackage(
                    signer = signer,
                    lastResort = true,
                    ciphersuite = checkNotNull(MlsCiphersuite.fromId(suiteId)),
                    supportedComponents = components,
                    joinsFromTreeReference = false,
                    welcomeWrapKey = wrapKey,
                    supportedCiphersuites = suites,
                    pqIdentity = pqKeyPair,
                ) { emptyList() }
                val latestSlotCreatedAt = existingForProfile
                    .filter { it.dTag == slot }
                    .maxOfOrNull { it.createdAt.epochSeconds }
                val createdAt = latestSlotCreatedAt?.let { maxOf(now, it + 1L) } ?: now
                val template = KeyPackageEvent.buildCurrentProfileFrom(
                    keyPackage = bundle.keyPackage,
                    dTagSlot = slot,
                    clientName = keyPackageClientName,
                    createdAt = createdAt,
                )
                queueKeyPackage(publicKey, template, bundle, MarmotProfile.CURRENT, slot, wrapPrivateKey = wrapKey.privateKey)
                wrapKey.privateKey.fill(0)
            }
        }
    }

    /**
     * Hands the notary the kind:30443 to sign and keeps the private half.
     *
     * The bundle's row is keyed on the event id the notary will produce, computed
     * here from the template, so a Welcome that names it by `e` tag finds it; the
     * refs inside the Welcome find it regardless -- see WelcomeBundleMatch.
     */
    private suspend fun queueKeyPackage(
        publicKey: HexKey,
        template: EventTemplate<KeyPackageEvent>,
        bundle: KeyPackageBundle,
        profile: MarmotProfile,
        dTag: String,
        wrapPrivateKey: ByteArray? = null,
    ) {
        database.unsignedNostrEventDao().upsert(
            UnsignedNostrEvent(
                pubKey = publicKey,
                kind = template.kind,
                tags = template.tags,
                createdAt = Instant.fromEpochSeconds(template.createdAt),
                content = template.content
            )
        )

        val id = EventHasher.hashId(
            pubKey = publicKey,
            createdAt = template.createdAt,
            kind = template.kind,
            tags = template.tags,
            content = template.content
        )
        logger.d("keyPackageEventId: $id (${profile.wireName}, slot $dTag)")

        // Persisted through GizaDatabase.marmotKeyPackageBundleDao(), which encrypts the
        // three private key columns at rest with XChaCha20-Poly1305 bound to (table, column, id)
        // under the platform-KeyStore-wrapped database DEK (see EncryptedDaos / DatabaseSecretCipher).
        database.marmotKeyPackageBundleDao().upsert(
            MarmotKeyPackageBundle(
                id = id,
                publicKey = publicKey,
                // Bare, whichever profile: the Welcome path and the ref matcher decode
                // through KeyPackageUtils.decodeKeyPackage, which reads either, and the
                // published event frames it itself when the profile calls for that.
                tlsEncodedMarmotKeyPackage = bundle.keyPackage.toTlsBytes(),
                ncryptsecInitPrivateKey = bundle.initPrivateKey.toHex(),
                ncryptsecEncryptionPrivateKey = bundle.encryptionPrivateKey.toHex(),
                ncryptsecSignaturePrivateKey = bundle.signaturePrivateKey.toHex(),
                profile = profile.wireName,
                dTag = dTag,
                ncryptsecWrapPrivateKey = wrapPrivateKey?.toHex(),
                createdAt = Instant.fromEpochSeconds(template.createdAt),
            )
        )
        database.marmotKeyPackageBundleDao().retireBundlesInSlot(
            publicKey = publicKey,
            dTag = dTag,
            keepId = id,
        )
    }

    override suspend fun rotateMarmotKeyPackageBundle(marmotKeyPackageBundle: MarmotKeyPackageBundle) {
        database.marmotKeyPackageBundleDao().upsert(
            marmotKeyPackageBundle.copy(
                rotated = true
            )
        )
    }

    override suspend fun observeMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> {
        return database.marmotKeyPackageBundleDao().observeAllMarmotKeyPackageBundles(publicKey)
    }

    override suspend fun getMarmotKeyPackageBundles(publicKey: HexKey): List<MarmotKeyPackageBundle> {
        return database.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(publicKey)
    }

    override suspend fun observeUnprocessedMarmotInnerEvents(publicKey: HexKey): Flow<List<MarmotInnerEvent>> {
        return database.marmotInnerEventDao().observeUnprocessedMarmotInnerEvents(publicKey)
    }

    override suspend fun observeActiveMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> {
        return database.marmotKeyPackageBundleDao().observeActiveMarmotKeyPackageBundles(publicKey)
    }

    /**
     * Both lookups used to be `?.let`, so a row for a room this device holds no MLS state
     * for returned quietly, having done nothing. Nothing marks such a row, so it stayed
     * queued and was handed back on the next pass, forever -- and while the queue was a
     * single row, forever meant every message queued behind it too. Saying so is the same
     * call `MarmotOutboundDao.inviteMemberToChatRoom` makes, for the same reason: there is
     * no group to encrypt to, and reporting success is a lie the sender acts on.
     */
    override suspend fun encryptAndSendMarmotInnerEvent(
        marmotInnerEvent: MarmotInnerEvent,
        nostrSignerSync: NostrSignerSync
    ) {
        encryptAndSendMarmotInnerEvent(marmotInnerEvent, NostrSignerInternal(nostrSignerSync.keyPair))
    }

    override suspend fun encryptAndSendMarmotInnerEvent(
        marmotInnerEvent: MarmotInnerEvent,
        signer: NostrSigner,
    ) {
        val localChatRoom = database.chatRoomDao().findChatRoomById(marmotInnerEvent.chatRoomId)
            ?: throw MarmotMissingChatGroupException(
                "Cannot send ${marmotInnerEvent.id}: no chat room ${marmotInnerEvent.chatRoomId}"
            )

        val mlsGroup = localChatRoom.chatRoom.toMlsGroup()
            ?: throw MarmotMissingChatGroupException(
                "Cannot send ${marmotInnerEvent.id}: ${marmotInnerEvent.chatRoomId} holds no MLS group state"
            )

        logger.d("mlsGroup: $mlsGroup")

        // Pre-wrap in-group 1-to-1 DMs OUTSIDE the Room @Transaction so a NIP-46 remote
        // signer call never holds a SQLite write lock across network/approval waits, and retry
        // once if a concurrent opt-out stripped a queued link preview before TX entry.
        try {
            database.marmotOutboundDao().sendWithLinkPreviewRetry(
                marmotInnerEvent = marmotInnerEvent,
                signer = signer,
            ) { candidate, preWrappedDirectMessage ->
                database.marmotOutboundDao().encryptAndSendMarmotInnerEvent(
                    localChatRoom = localChatRoom,
                    mlsGroup = mlsGroup,
                    marmotInnerEvent = candidate,
                    senderPublicKey = signer.pubKey,
                    preWrappedDirectMessage = preWrappedDirectMessage,
                )
            }
        } catch (_: LinkPreviewAlreadySentException) {
            return
        } catch (_: DeliveryReceiptSendCancelledException) {
            // The transaction rolled back before creating the outbound event. Remove any stale row
            // left by an old queue emission; a concurrent opt-out may already have deleted it.
            database.marmotInnerEventDao().deleteUnpublishedByIdAndPublicKeyAndKind(
                id = marmotInnerEvent.id,
                publicKey = signer.pubKey,
                kind = DeliveryReceipt.KIND,
            )
        }
    }

    override suspend fun retireSupersededKeyPackageBundles(publicKey: HexKey): Int =
        database.marmotKeyPackageBundleDao().retireSupersededBundles(publicKey)

    override suspend fun ensureActiveKeyPackageBroadcasts(
        publicKey: HexKey,
        targetRelays: List<String>,
    ): Int {
        retireSupersededKeyPackageBundles(publicKey)
        if (targetRelays.isEmpty()) return 0

        val activeBundles = database.marmotKeyPackageBundleDao()
            .getAllMarmotKeyPackageBundles(publicKey)
            .filter { !it.consumed && !it.rotated && it.profileOrLegacy in MarmotProfile.PUBLISHED }
        if (activeBundles.isEmpty()) return 0

        var totalEnqueued = 0
        for (bundle in activeBundles) {
            val signedEvent = database.nostrEventDao().getNostrEventById(bundle.id) ?: continue
            if (signedEvent.kind != KeyPackageEvent.KIND || !signedEvent.pubKey.equals(publicKey, ignoreCase = true)) {
                continue
            }
            totalEnqueued += database.nostrDao().enqueueMissingBroadcastRequests(
                nostrEventId = signedEvent.id,
                unsignedNostrEventId = null,
                targetRelays = targetRelays,
            )
        }
        return totalEnqueued
    }

    companion object {
        private const val TAG = "DatabaseMarmotRepository"
    }
}
