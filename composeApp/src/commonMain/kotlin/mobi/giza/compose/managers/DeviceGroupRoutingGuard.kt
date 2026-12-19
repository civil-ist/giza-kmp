package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import mobi.giza.compose.database.GizaDatabase

/** Read-only hidden-traffic classification while an owner-scoped engine is absent or retired. */
object DeviceGroupRoutingGuard {
    suspend fun hasHiddenState(database: GizaDatabase, owner: String): Boolean =
        database.marmotDeviceGroupStateDao().listGroups(owner).isNotEmpty() || DeviceGroupStores(database, owner).trust.load() != null

    suspend fun isHiddenGroup(database: GizaDatabase, owner: String, groupId: String): Boolean {
        if (database.marmotDeviceGroupStateDao().get(owner, groupId) != null) return true
        val trust = DeviceGroupStores(database, owner).trust.load() ?: return false
        return groupId == trust.trustedNostrGroupId ||
            groupId == trust.move?.nostrGroupId ||
            groupId == trust.movedFrom?.nostrGroupId
    }

    suspend fun isHiddenWrap(database: GizaDatabase, owner: String, wrap: GiftWrapEvent, signer: NostrSigner): Boolean {
        if (DeviceGroupDelivery.unwrapPairing(wrap, signer) != null) return true
        val welcome = DeviceGroupDelivery.unwrapWelcome(wrap, signer) ?: return false
        val groupId = welcome.nostrGroupId()
        if (groupId != null && isHiddenGroup(database, owner, groupId)) return true
        val trust = DeviceGroupStores(database, owner).trust.load() ?: return false
        if (trust.pendingLink?.link?.keyPackageEventId == welcome.keyPackageEventId()) return true
        return groupId != null && (
            groupId == trust.trustedNostrGroupId ||
                groupId == trust.move?.nostrGroupId ||
                groupId == trust.movedFrom?.nostrGroupId
            )
    }
}
