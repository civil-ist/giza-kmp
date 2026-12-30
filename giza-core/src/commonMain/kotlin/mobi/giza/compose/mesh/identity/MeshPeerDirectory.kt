package mobi.giza.compose.mesh.identity

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mobi.giza.compose.mesh.wire.MeshId

/** One verified binding: [npub] is reachable at [peerId] until [expiresAt]. */
data class BoundPeer(val npub: HexKey, val peerId: MeshId, val expiresAt: Long)

/**
 * Who is reachable over the mesh, by npub (D4): filled only from bindings that verified, emptied when
 * a peer is lost or a binding expires. One npub may be bound at several peers, since a person with a
 * device group has several devices.
 */
class MeshPeerDirectory {
    private val bound = MutableStateFlow<Map<HexKey, Set<BoundPeer>>>(emptyMap())

    val byNpub: StateFlow<Map<HexKey, Set<BoundPeer>>> = bound.asStateFlow()

    fun peersOf(npub: HexKey, nowSeconds: Long): Set<MeshId> =
        bound.value[npub].orEmpty().filter { it.expiresAt > nowSeconds }.map { it.peerId }.toSet()

    fun npubOf(peerId: MeshId, nowSeconds: Long): HexKey? =
        bound.value.values.flatten().firstOrNull { it.peerId == peerId && it.expiresAt > nowSeconds }?.npub

    fun bind(peer: BoundPeer) {
        bound.value = bound.value.toMutableMap().apply {
            put(peer.npub, getOrElse(peer.npub) { emptySet() }.filterNot { it.peerId == peer.peerId }.toSet() + peer)
        }
    }

    fun forget(peerId: MeshId) {
        bound.value = bound.value.mapValues { (_, peers) -> peers.filterNot { it.peerId == peerId }.toSet() }.filterValues { it.isNotEmpty() }
    }

    fun expire(nowSeconds: Long) {
        bound.value = bound.value.mapValues { (_, peers) -> peers.filter { it.expiresAt > nowSeconds }.toSet() }.filterValues { it.isNotEmpty() }
    }

    fun clear() {
        bound.value = emptyMap()
    }
}
