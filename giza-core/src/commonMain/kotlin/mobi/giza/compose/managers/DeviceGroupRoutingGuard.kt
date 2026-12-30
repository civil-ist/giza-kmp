package mobi.giza.compose.managers

import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupLinkJoinPolicy
import com.vitorpamplona.marmot.features.devicePairing.ConfirmedLink
import com.vitorpamplona.marmot.groups.currentNostrGroupId
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageBundleStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageRotationManager
import com.vitorpamplona.marmot.mip02Welcome.MarmotPqWelcomeV1
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import mobi.giza.compose.database.GizaDatabase

internal enum class DeviceGroupRouteOutcome {
    NOT_HIDDEN,
    CONSUMED,
    DEFER_RETRY,
}

/** Read-only hidden-traffic classification while an owner-scoped engine is absent or retired. */
object DeviceGroupRoutingGuard {
    sealed interface HiddenWrapClassification {
        data object NotHidden : HiddenWrapClassification
        data object Hidden : HiddenWrapClassification
        data class PendingInboundLinkWelcome(
            val keyPackageRef: String,
            val expiresAt: Long,
        ) : HiddenWrapClassification
    }

    suspend fun hasHiddenState(database: GizaDatabase, owner: String): Boolean =
        database.marmotDeviceGroupStateDao().listGroups(owner).isNotEmpty() || DeviceGroupStores(database, owner).trust.load() != null

    suspend fun isHiddenGroup(database: GizaDatabase, owner: String, groupId: String): Boolean {
        if (database.marmotDeviceGroupStateDao().get(owner, groupId) != null) return true
        val trust = DeviceGroupStores(database, owner).trust.load() ?: return false
        return groupId == trust.trustedNostrGroupId ||
            groupId == trust.move?.nostrGroupId ||
            groupId == trust.movedFrom?.nostrGroupId
    }

    internal fun isValidPendingLinkWelcome(
        welcomeBytes: ByteArray,
        bundle: KeyPackageBundle,
        link: ConfirmedLink,
    ): Boolean = runCatching {
        val joined = MlsGroup.processWelcome(welcomeBytes, bundle, DeviceGroupLinkJoinPolicy(link))
        joined.groupId.toHexKey() == link.deviceGroupId && joined.currentNostrGroupId() != null
    }.getOrDefault(false)

    private suspend fun restoreReadOnlyRotation(stores: DeviceGroupStores): KeyPackageRotationManager? {
        // Read-only view: KeyPackageRotationManager pruning/migration during classification must never write to Room.
        val readOnlyStore = object : KeyPackageBundleStore {
            override suspend fun load(): ByteArray? = stores.keyPackageRotation.load()
            override suspend fun save(snapshot: ByteArray) = Unit
            override suspend fun delete() = Unit
        }
        val rotation = KeyPackageRotationManager(readOnlyStore)
        return if (runCatching { rotation.restoreFromStore() }.isSuccess) rotation else null
    }

    internal sealed interface HiddenWrapInspectionResult {
        data class Classified(
            val classification: HiddenWrapClassification,
            val ordinarySeal: com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent? = null,
            val ordinaryRumor: com.vitorpamplona.quartz.nip01Core.core.Event? = null,
        ) : HiddenWrapInspectionResult

        data class DeferSignerFailure(
            val kind: RemoteSignerFailureKind,
            val cause: Throwable,
        ) : HiddenWrapInspectionResult
    }

    @OptIn(ExperimentalEncodingApi::class)
    internal suspend fun inspectHiddenWrap(
        database: GizaDatabase,
        owner: String,
        wrap: GiftWrapEvent,
        signer: NostrSigner,
        now: Long = TimeUtils.now(),
        timeoutMs: Long = DeviceGroupDelivery.DEFAULT_SIGNER_BACKGROUND_TIMEOUT_MS,
    ): HiddenWrapInspectionResult {
        return when (val inspection = DeviceGroupDelivery.unwrapGiftWrapSinglePass(wrap, signer, timeoutMs)) {
            DeviceGroupDelivery.GiftWrapInspection.NotForUsOrInvalid ->
                HiddenWrapInspectionResult.Classified(HiddenWrapClassification.NotHidden)
            is DeviceGroupDelivery.GiftWrapInspection.Ordinary ->
                HiddenWrapInspectionResult.Classified(
                    classification = HiddenWrapClassification.NotHidden,
                    ordinarySeal = inspection.seal,
                    ordinaryRumor = inspection.rumor,
                )
            is DeviceGroupDelivery.GiftWrapInspection.SignerFailed ->
                HiddenWrapInspectionResult.DeferSignerFailure(inspection.kind, inspection.cause)
            is DeviceGroupDelivery.GiftWrapInspection.Pairing ->
                HiddenWrapInspectionResult.Classified(HiddenWrapClassification.Hidden)
            is DeviceGroupDelivery.GiftWrapInspection.Welcome ->
                HiddenWrapInspectionResult.Classified(
                    classifyUnwrappedWelcome(database, owner, inspection.envelope, signer.pubKey, now),
                )
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun classifyUnwrappedWelcome(
        database: GizaDatabase,
        owner: String,
        unwrapped: DeviceGroupDelivery.UnwrappedWelcome,
        signerPubKey: String,
        now: Long,
    ): HiddenWrapClassification = when (unwrapped) {
        is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> {
            val welcome = unwrapped.welcome
            val stores = DeviceGroupStores(database, owner)
            val trust = stores.trust.load()
            val pending = trust?.pendingLink
            if (pending != null && now < pending.waitUntil && welcome.keyPackageEventId() == pending.link.keyPackageEventId) {
                val bundle = restoreReadOnlyRotation(stores)
                    ?.let { rot ->
                        runCatching { pending.link.keyPackageRef.hexToByteArray() }.getOrNull()
                            ?.let { refBytes -> rot.findBundleByRef(refBytes) }
                    }
                val welcomeBytes = runCatching { Base64.decode(welcome.welcomeBase64()) }.getOrNull()
                if (bundle != null && welcomeBytes != null && isValidPendingLinkWelcome(welcomeBytes, bundle, pending.link)) {
                    HiddenWrapClassification.PendingInboundLinkWelcome(pending.link.keyPackageRef, pending.waitUntil)
                } else {
                    HiddenWrapClassification.Hidden
                }
            } else {
                val groupId = welcome.nostrGroupId()
                val matchesTrust = trust != null && groupId != null && (
                    groupId == trust.trustedNostrGroupId ||
                        groupId == trust.move?.nostrGroupId ||
                        groupId == trust.movedFrom?.nostrGroupId
                    )
                when {
                    groupId != null && isHiddenGroup(database, owner, groupId) -> HiddenWrapClassification.Hidden
                    trust != null && pending?.link?.keyPackageEventId == welcome.keyPackageEventId() ->
                        HiddenWrapClassification.Hidden
                    matchesTrust -> HiddenWrapClassification.Hidden
                    else -> HiddenWrapClassification.NotHidden
                }
            }
        }
        is DeviceGroupDelivery.UnwrappedWelcome.Pq -> {
            val stores = DeviceGroupStores(database, owner)
            val trust = stores.trust.load()
            val expectedRefs = if (trust == null) {
                emptySet()
            } else {
                buildSet {
                    trust.pendingLink?.link?.keyPackageRef?.let(::add)
                    trust.linkedKeyPackageRef?.let(::add)
                    trust.move?.linkedKeyPackageRef?.let(::add)
                }
            }
            if (trust == null || expectedRefs.isEmpty()) {
                HiddenWrapClassification.NotHidden
            } else {
                val rotation = restoreReadOnlyRotation(stores)
                val content = unwrapped.rumor.content
                val envelope = try {
                    val bytes = Base64.Default.decode(content)
                    require(Base64.Default.encode(bytes) == content)
                    MarmotPqWelcomeV1.parse(bytes)
                } catch (_: IllegalArgumentException) {
                    null
                }
                val recipientPubKey = runCatching { signerPubKey.hexToByteArray() }.getOrNull()
                    ?.takeIf { it.size == 32 }
                if (rotation == null || envelope == null || recipientPubKey == null) {
                    HiddenWrapClassification.NotHidden
                } else {
                    val candidates = rotation.welcomeWrapCandidates()
                    try {
                        var result: HiddenWrapClassification = HiddenWrapClassification.NotHidden
                        for ((bundle, candidate) in candidates) {
                            val refHex = bundle.keyPackage.reference().toHexKey()
                            if (refHex !in expectedRefs) continue
                            val plain = MarmotPqWelcomeV1.tryOpen(envelope, recipientPubKey, candidate) ?: continue
                            try {
                                val pending = trust.pendingLink
                                if (pending != null && now < pending.waitUntil && refHex == pending.link.keyPackageRef) {
                                    val payload = runCatching { MarmotPqWelcomeV1.decodePlain(plain) }.getOrNull()
                                    if (payload != null && isValidPendingLinkWelcome(payload.mlsWelcome, bundle, pending.link)) {
                                        result = HiddenWrapClassification.PendingInboundLinkWelcome(
                                            pending.link.keyPackageRef,
                                            pending.waitUntil,
                                        )
                                        break
                                    }
                                }
                                result = HiddenWrapClassification.Hidden
                                break
                            } finally {
                                plain.fill(0)
                            }
                        }
                        result
                    } finally {
                        candidates.forEach { it.second.wrapPrivateKey.fill(0) }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun classifyHiddenWrap(
        database: GizaDatabase,
        owner: String,
        wrap: GiftWrapEvent,
        signer: NostrSigner,
        now: Long = TimeUtils.now(),
    ): HiddenWrapClassification = when (val res = inspectHiddenWrap(database, owner, wrap, signer, now, timeoutMs = 0L)) {
        is HiddenWrapInspectionResult.Classified -> res.classification
        is HiddenWrapInspectionResult.DeferSignerFailure -> HiddenWrapClassification.NotHidden
    }

    suspend fun isHiddenWrap(database: GizaDatabase, owner: String, wrap: GiftWrapEvent, signer: NostrSigner): Boolean =
        classifyHiddenWrap(database, owner, wrap, signer) != HiddenWrapClassification.NotHidden
}
