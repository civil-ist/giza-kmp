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

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun classifyHiddenWrap(
        database: GizaDatabase,
        owner: String,
        wrap: GiftWrapEvent,
        signer: NostrSigner,
        now: Long = TimeUtils.now(),
    ): HiddenWrapClassification {
        if (DeviceGroupDelivery.unwrapPairing(wrap, signer) != null) return HiddenWrapClassification.Hidden
        return when (val unwrapped = DeviceGroupDelivery.unwrapWelcomeEnvelope(wrap, signer)) {
            null -> HiddenWrapClassification.NotHidden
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
                    return if (bundle != null && welcomeBytes != null && isValidPendingLinkWelcome(welcomeBytes, bundle, pending.link)) {
                        HiddenWrapClassification.PendingInboundLinkWelcome(pending.link.keyPackageRef, pending.waitUntil)
                    } else {
                        HiddenWrapClassification.Hidden
                    }
                }
                val groupId = welcome.nostrGroupId()
                if (groupId != null && isHiddenGroup(database, owner, groupId)) return HiddenWrapClassification.Hidden
                if (trust != null && pending?.link?.keyPackageEventId == welcome.keyPackageEventId()) {
                    return HiddenWrapClassification.Hidden
                }
                val matchesTrust = trust != null && groupId != null && (
                    groupId == trust.trustedNostrGroupId ||
                        groupId == trust.move?.nostrGroupId ||
                        groupId == trust.movedFrom?.nostrGroupId
                    )
                if (matchesTrust) HiddenWrapClassification.Hidden else HiddenWrapClassification.NotHidden
            }
            is DeviceGroupDelivery.UnwrappedWelcome.Pq -> {
                val stores = DeviceGroupStores(database, owner)
                val trust = stores.trust.load() ?: return HiddenWrapClassification.NotHidden
                val expectedRefs = buildSet {
                    trust.pendingLink?.link?.keyPackageRef?.let(::add)
                    trust.linkedKeyPackageRef?.let(::add)
                    trust.move?.linkedKeyPackageRef?.let(::add)
                }
                if (expectedRefs.isEmpty()) return HiddenWrapClassification.NotHidden
                val rotation = restoreReadOnlyRotation(stores) ?: return HiddenWrapClassification.NotHidden
                val content = unwrapped.rumor.content
                val envelope = try {
                    val bytes = Base64.Default.decode(content)
                    require(Base64.Default.encode(bytes) == content)
                    MarmotPqWelcomeV1.parse(bytes)
                } catch (_: IllegalArgumentException) {
                    return HiddenWrapClassification.NotHidden
                }
                val recipientPubKey = runCatching { signer.pubKey.hexToByteArray() }.getOrNull()
                    ?.takeIf { it.size == 32 } ?: return HiddenWrapClassification.NotHidden
                val candidates = rotation.welcomeWrapCandidates()
                try {
                    for ((bundle, candidate) in candidates) {
                        val refHex = bundle.keyPackage.reference().toHexKey()
                        if (refHex !in expectedRefs) continue
                        val plain = MarmotPqWelcomeV1.tryOpen(envelope, recipientPubKey, candidate) ?: continue
                        try {
                            val pending = trust.pendingLink
                            if (pending != null && now < pending.waitUntil && refHex == pending.link.keyPackageRef) {
                                val payload = runCatching { MarmotPqWelcomeV1.decodePlain(plain) }.getOrNull()
                                if (payload != null && isValidPendingLinkWelcome(payload.mlsWelcome, bundle, pending.link)) {
                                    return HiddenWrapClassification.PendingInboundLinkWelcome(
                                        pending.link.keyPackageRef,
                                        pending.waitUntil,
                                    )
                                }
                            }
                            return HiddenWrapClassification.Hidden
                        } finally {
                            plain.fill(0)
                        }
                    }
                    HiddenWrapClassification.NotHidden
                } finally {
                    candidates.forEach { it.second.wrapPrivateKey.fill(0) }
                }
            }
        }
    }

    suspend fun isHiddenWrap(database: GizaDatabase, owner: String, wrap: GiftWrapEvent, signer: NostrSigner): Boolean =
        classifyHiddenWrap(database, owner, wrap, signer) != HiddenWrapClassification.NotHidden
}
