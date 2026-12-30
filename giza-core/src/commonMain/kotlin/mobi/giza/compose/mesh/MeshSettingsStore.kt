package mobi.giza.compose.mesh

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.MeshPreferences

/**
 * An identity's nearby-messaging preferences (docs/bluetooth-mesh.md, Phase 7). No row reads as every
 * default, which is off. Each change is one upsert; [MeshRuntime] watches the row and restarts itself.
 */
class MeshSettingsStore(private val database: GizaDatabase) {
    fun observe(userPublicKey: HexKey): Flow<MeshPreferences> =
        database.meshPreferencesDao().observe(userPublicKey).map { it ?: MeshPreferences(userPublicKey) }

    suspend fun get(userPublicKey: HexKey): MeshPreferences =
        database.meshPreferencesDao().get(userPublicKey) ?: MeshPreferences(userPublicKey)

    private suspend fun update(userPublicKey: HexKey, change: (MeshPreferences) -> MeshPreferences) =
        database.meshPreferencesDao().upsert(change(get(userPublicKey)))

    suspend fun setEnabled(userPublicKey: HexKey, enabled: Boolean) = update(userPublicKey) { it.copy(enabled = enabled) }

    /** [MeshPreferences.VISIBLE_TO_CONTACTS] or [MeshPreferences.VISIBLE_TO_ANYONE] (D13). */
    suspend fun setVisibility(userPublicKey: HexKey, visibility: String) {
        require(visibility == MeshPreferences.VISIBLE_TO_CONTACTS || visibility == MeshPreferences.VISIBLE_TO_ANYONE)
        update(userPublicKey) { it.copy(visibility = visibility) }
    }

    suspend fun setGateway(userPublicKey: HexKey, gateway: Boolean) = update(userPublicKey) { it.copy(gateway = gateway) }

    suspend fun setBitchatChat(userPublicKey: HexKey, on: Boolean) = update(userPublicKey) { it.copy(bitchatChat = on) }

    /** A blank name goes back to the random label. At most 24 bytes, so the signed announce stays uncompressed (D2). */
    suspend fun setNearbyName(userPublicKey: HexKey, name: String?) {
        val trimmed = name?.trim()?.takeIf { it.isNotEmpty() }
        require(trimmed == null || trimmed.encodeToByteArray().size <= MAX_NEARBY_NAME_BYTES) { "a nearby name is at most $MAX_NEARBY_NAME_BYTES bytes" }
        update(userPublicKey) { it.copy(nearbyName = trimmed) }
    }

    companion object {
        const val MAX_NEARBY_NAME_BYTES: Int = 24
    }
}
