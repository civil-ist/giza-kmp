package mobi.giza.bridge

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.nostr.ProtocolLifetimes

internal object BridgeProtocolExpiry {
    const val TAG = "expiration"

    fun lifetimeFloor(kind: Kind): Long? = when {
        BridgeFrostProtocol.isDkgKind(kind) -> ProtocolLifetimes.CEREMONY_FLOOR
        BridgeFrostProtocol.isFrostKind(kind) -> ProtocolLifetimes.SIGNING_FLOOR
        else -> null
    }

    fun stamp(kind: Kind, createdAt: Long, tags: Array<Array<String>>): Array<Array<String>> {
        val floor = lifetimeFloor(kind) ?: return tags
        val unstamped = tags.filterNot { it.firstOrNull() == TAG }.toTypedArray()
        return unstamped + arrayOf(arrayOf(TAG, (createdAt + floor).toString()))
    }

    fun isAcceptable(rumor: Event, now: Long): Boolean {
        if (lifetimeFloor(rumor.kind) == null) return true
        val expirationTags = rumor.tags.filter { it.firstOrNull() == TAG }
        if (expirationTags.size != 1 || expirationTags.single().size != 2) return false
        val expiresAt = expirationTags.single()[1].toLongOrNull() ?: return false
        return expiresAt > rumor.createdAt && now < expiresAt
    }
}
