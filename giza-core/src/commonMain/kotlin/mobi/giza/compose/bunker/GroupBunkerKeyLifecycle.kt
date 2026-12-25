package mobi.giza.compose.bunker

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Coordinates key/share retirement and revocation against active NIP-46 bunker gates so an
 * external response cannot be authorized, signed, or published after retirement begins, and any
 * already-entered publication finishes leaving the gate before retirement wipes local state.
 *
 * Callers of [withKeyRevoked] must invoke it outside any Room write transaction because closing
 * a registered [GroupBunkerResponseGate] awaits zero active in-flight relay publications.
 */
internal object GroupBunkerKeyLifecycle {
    private data class Handle(
        val gate: GroupBunkerResponseGate,
        val epoch: Long,
        val onRevoked: () -> Unit,
    )

    private data class KeyState(
        val epoch: Long = 0L,
        val revokingCount: Int = 0,
        val handles: List<Handle> = emptyList(),
    )

    class Registration internal constructor(
        private val bunkerKey: String,
        private val epoch: Long,
        private val gate: GroupBunkerResponseGate,
    ) {
        fun isKeyAlive(): Boolean {
            val entry = state.value[bunkerKey] ?: return false
            return entry.revokingCount == 0 &&
                entry.epoch == epoch &&
                entry.handles.any { it.gate === gate }
        }

        fun unregister() {
            state.update { map ->
                val current = map[bunkerKey] ?: return@update map
                val remaining = current.handles.filterNot { it.gate === gate }
                if (remaining.size == current.handles.size) return@update map
                if (remaining.isEmpty() && current.revokingCount == 0) {
                    map - bunkerKey
                } else {
                    map + (bunkerKey to current.copy(handles = remaining))
                }
            }
        }
    }

    private val state = MutableStateFlow<Map<String, KeyState>>(emptyMap())

    internal var beforeRevocationCasForTest: (() -> Unit)? = null

    fun register(
        bunkerKey: String,
        gate: GroupBunkerResponseGate,
        onRevoked: () -> Unit,
    ): Registration? {
        var registration: Registration? = null
        state.update { map ->
            val current = map[bunkerKey] ?: KeyState()
            if (current.revokingCount > 0) {
                registration = null
                return@update map
            }
            val cleaned = current.handles.filterNot { it.gate === gate }
            val next = current.copy(
                handles = cleaned + Handle(gate = gate, epoch = current.epoch, onRevoked = onRevoked),
            )
            registration = Registration(bunkerKey = bunkerKey, epoch = current.epoch, gate = gate)
            map + (bunkerKey to next)
        }
        return registration
    }

    suspend fun <T> withKeyRevoked(
        chatRoomId: String,
        signAs: String? = null,
        block: suspend () -> T,
    ): T = withKeysRevoked(listOf(GroupBunkerManager.bunkerKey(chatRoomId, signAs)), block)

    suspend fun <T> withKeysRevoked(
        bunkerKeys: Collection<String>,
        block: suspend () -> T,
    ): T {
        val keys = bunkerKeys.distinct().sorted()
        if (keys.isEmpty()) return block()
        val detached: List<Handle>
        while (true) {
            val map = state.value
            val detachedForAttempt = ArrayList<Handle>()
            var updated = map
            for (key in keys) {
                val current = updated[key] ?: KeyState()
                detachedForAttempt.addAll(current.handles)
                val next = KeyState(
                    epoch = current.epoch + 1L,
                    revokingCount = current.revokingCount + 1,
                    handles = emptyList(),
                )
                updated = updated + (key to next)
            }
            beforeRevocationCasForTest?.invoke()
            if (state.compareAndSet(map, updated)) {
                detached = detachedForAttempt
                break
            }
        }
        return try {
            for (handle in detached) {
                withContext(NonCancellable) {
                    handle.gate.close()
                }
                runCatching { handle.onRevoked() }
            }
            block()
        } finally {
            withContext(NonCancellable) {
                state.update { map ->
                    var updated = map
                    for (key in keys) {
                        val current = updated[key] ?: continue
                        val nextCount = (current.revokingCount - 1).coerceAtLeast(0)
                        updated = if (nextCount == 0 && current.handles.isEmpty()) {
                            updated - key
                        } else {
                            updated + (key to current.copy(revokingCount = nextCount))
                        }
                    }
                    updated
                }
            }
        }
    }
}
