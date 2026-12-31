package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.group.RetainedEpochSecrets
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.MarmotConvergenceWindow
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
import mobi.giza.compose.database.model.MarmotSenderRatchet
import mobi.giza.compose.extensions.toHex

/**
 * quartz's group state store over the app's own tables.
 *
 * The library keys a group by its `nostr_group_id` -- the routing address -- and the
 * app keys a room by its id, so every call here resolves the address through
 * `MarmotRouting` first (a room with no row is its own address). The state itself is
 * `ChatRoom.mlsGroupState`, the same hex the app has always written there; the
 * retained epochs are `MarmotRetainedEpochSecret` rows, one per epoch, which until
 * this store were written by the outbound path and read back by nothing -- every
 * epoch the inbound path retained was a map in an `object`, gone at the next launch.
 * The sender ratchet is a `MarmotSenderRatchet` row, one per room, and is the one
 * thing here that is written on the send path instead of the full state.
 *
 * A save for a room that does not exist yet is dropped with a log rather than
 * creating one: the room row is what carries the state when a room is made, and
 * the manager takes the group over once the row is there.
 *
 * Encryption at rest is enforced transparently by the DAO layer (`EncryptedChatRoomDao`,
 * `EncryptedMarmotRetainedEpochSecretDao`, `EncryptedMarmotSenderRatchetDao`) using
 * XChaCha20-Poly1305 under the platform-KeyStore-wrapped database DEK.
 *
 * See docs/marmot-v2.md, Phase 5.
 */
/** Raised when a persisted sender-ratchet row fails TLS decoding and cannot be safely applied. */
internal class MalformedSenderRatchetException(
    val routingId: String,
) : IllegalArgumentException("Malformed sender ratchet record for $routingId")

/** Raised when a persisted ChatRoom.mlsGroupState blob is non-hex or undecodable legacy TLS state. */
internal class UnreadableMlsGroupStateException(
    val routingId: String,
    cause: Throwable,
) : IllegalArgumentException("Unreadable MLS group state record for $routingId", cause)

interface EngineMlsGroupStateStore : MlsGroupStateStore {
    suspend fun save(nostrGroupId: String, state: ByteArray, advanceRollbackEpoch: Boolean)
}

class RoomMlsGroupStateStore(
    private val database: GizaDatabase,
    private val active: () -> Boolean = { true },
) : EngineMlsGroupStateStore {
    private val logger = Logger.withTag("RoomMlsGroupStateStore")

    private fun checkActive() = check(active()) { "The profile's Marmot engine has been retired" }

    private suspend fun chatRoomIdFor(nostrGroupId: String): String =
        database.marmotRoutingDao().chatRoomIdFor(nostrGroupId)

    override suspend fun save(nostrGroupId: String, state: ByteArray) {
        save(nostrGroupId, state, advanceRollbackEpoch = true)
    }

    /**
     * Saves serialized MLS group state for [nostrGroupId].
     *
     * When [advanceRollbackEpoch] is `true` (default — MLS epoch commits, group creation, welcomes),
     * atomically ratchets the monotonic `DatabaseStateEpoch` so restoring a pre-commit snapshot
     * fails closed (H3). Inbound `ApplicationMessage` skipped-key cache saves pass `false` so
     * high-volume inbound sync avoids unnecessary hardware key-slot churn.
     */
    override suspend fun save(nostrGroupId: String, state: ByteArray, advanceRollbackEpoch: Boolean) {
        checkActive()
        val chatRoomId = chatRoomIdFor(nostrGroupId)
        if (!database.chatRoomDao().exists(chatRoomId)) {
            logger.w("No room for $nostrGroupId; its state is not saved")
            return
        }
        val stateHex = state.toHex()
        if (advanceRollbackEpoch) {
            database.withMonotonicStateAdvance {
                database.chatRoomDao().updateMlsGroupState(chatRoomId, stateHex)
            }
        } else {
            database.chatRoomDao().updateMlsGroupState(chatRoomId, stateHex)
        }
    }

    override suspend fun load(nostrGroupId: String): ByteArray? {
        val scopedCtx = coroutineContext[RoutedMlsGroupStateStore.ScopedRestoreContext]
        return try {
            val stateHex = database.chatRoomDao().getMlsGroupState(chatRoomIdFor(nostrGroupId)) ?: return null
            val bytes = try {
                stateHex.hexToByteArray().also {
                    if (scopedCtx != null) {
                        MlsGroup.restore(MlsGroupState.decodeTls(it), MarmotGroupPolicy)
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                throw UnreadableMlsGroupStateException(nostrGroupId, t)
            }
            scopedCtx?.recordStateLoaded(nostrGroupId)
            bytes
        } catch (t: Throwable) {
            scopedCtx?.recordFailure(nostrGroupId, t)
            throw t
        }
    }

    override suspend fun delete(nostrGroupId: String) {
        checkActive()
        val inMemoryEvictionCtx = coroutineContext[RoutedMlsGroupStateStore.InMemoryEvictionContext]
        if (inMemoryEvictionCtx != null && inMemoryEvictionCtx.routingId.equals(nostrGroupId, ignoreCase = true)) {
            return
        }
        val chatRoomId = chatRoomIdFor(nostrGroupId)
        database.withMonotonicStateAdvance {
            database.chatRoomDao().updateMlsGroupState(chatRoomId, null)
            database.marmotRetainedEpochSecretDao().deleteForChatRoomId(chatRoomId)
            // A position is only meaningful inside the secret tree that derived it, and
            // that tree is what just went. The record would be refused on its binder
            // anyway; going now means no restore has to reason about it.
            database.marmotSenderRatchetDao().deleteForChatRoomId(chatRoomId)
            // The window is the private state of the epochs before this one: it goes with them.
            database.marmotConvergenceWindowDao().deleteForChatRoomId(chatRoomId)
        }
        database.scrubFreedPages()
    }

    override suspend fun listGroups(): List<String> {
        coroutineContext[RoutedMlsGroupStateStore.ScopedRestoreContext]?.groupIds?.let { return it.toList() }
        return database.chatRoomDao().getChatRoomIdsWithMlsState().map { chatRoomId ->
            database.marmotRoutingDao().activeRoutingIdFor(chatRoomId)
        }
    }

    override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) {
        checkActive()
        val chatRoomId = chatRoomIdFor(nostrGroupId)
        if (!database.chatRoomDao().exists(chatRoomId)) {
            logger.w("No room for $nostrGroupId; its retained epochs are not saved")
            return
        }
        val dao = database.marmotRetainedEpochSecretDao()
        // Decode all retained epoch secrets up front so a malformed TLS payload fails before
        // touching stored rows, then replace the whole window atomically inside a monotonic
        // state-epoch advance so crash interruption cannot leave a partial set and same-epoch
        // snapshot restores cannot silently drop or revert retained keys (H3).
        val decoded = retainedSecrets.map { bytes ->
            val retained = RetainedEpochSecrets.decodeTls(TlsReader(bytes))
            MarmotRetainedEpochSecret(
                chatRoomId = chatRoomId,
                epoch = retained.epoch,
                senderDataSecret = retained.senderDataSecret,
                encryptionSecret = retained.encryptionSecret,
                leafCount = retained.leafCount,
                exporterSecret = retained.exporterSecret,
            )
        }
        database.withMonotonicStateAdvance {
            // Replaced whole rather than merged: the manager's window is the truth and it
            // trims from the front, so a row it no longer lists has fallen out of it.
            dao.deleteForChatRoomId(chatRoomId)
            decoded.forEach { row ->
                dao.insert(row)
            }
        }
        database.scrubFreedPages()
    }

    override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> {
        val scopedCtx = coroutineContext[RoutedMlsGroupStateStore.ScopedRestoreContext]
        return try {
            val rows = database.marmotRetainedEpochSecretDao()
                .getMarmotRetainedEpochSecretForChatRoomId(chatRoomIdFor(nostrGroupId))
                .sortedBy { it.epoch }
                .map { row ->
                    val writer = TlsWriter()
                    RetainedEpochSecrets(
                        epoch = row.epoch,
                        senderDataSecret = row.senderDataSecret,
                        encryptionSecret = row.encryptionSecret,
                        leafCount = row.leafCount,
                        exporterSecret = row.exporterSecret,
                    ).encodeTls(writer)
                    writer.toByteArray()
                }
            scopedCtx?.recordRetainedLoaded(nostrGroupId, rows.size)
            rows
        } catch (t: Throwable) {
            scopedCtx?.recordFailure(nostrGroupId, t)
            throw t
        }
    }

    /**
     * The sender ratchet position as its own row, which is the whole point: a send
     * advances this leaf's entry in the secret tree and nothing else, so the
     * alternative is re-encoding the ratchet tree, the group context and every epoch
     * secret per message, growing with the group.
     *
     * Returns false for a room with no row, which sends the manager back to a full
     * [save] -- the one place that can create the state, and it drops a stateless
     * room with a log for the same reason. Returning false for an unreadable record
     * does the same: the interface's fallback is correct-but-slower, never
     * correct-but-lossy, so anything this cannot store honestly is declined rather
     * than reported saved.
     *
     * Durability is Room's, which is what [save] has always had: the suspend returns
     * when the write is in the write-ahead log. The interface asks for the write to
     * be durable before it returns because the ciphertext it describes is about to be
     * published, and that is the guarantee this inherits -- no stronger.
     */
    override suspend fun saveSenderRatchet(nostrGroupId: String, state: ByteArray): Boolean {
        checkActive()
        val chatRoomId = chatRoomIdFor(nostrGroupId)
        if (!database.chatRoomDao().exists(chatRoomId)) {
            logger.w("No room for $nostrGroupId; its sender ratchet is not saved")
            return false
        }
        val record = OwnSenderRatchet.decodeTlsOrNull(state)
        if (record == null) {
            logger.w("The sender ratchet record for $nostrGroupId did not decode; falling back to a full save")
            return false
        }
        database.withMonotonicStateAdvance {
            database.marmotSenderRatchetDao().upsert(
                MarmotSenderRatchet(
                    chatRoomId = chatRoomId,
                    epoch = record.epoch,
                    leafIndex = record.leafIndex,
                    applicationGeneration = record.applicationGeneration,
                    record = state,
                )
            )
        }
        return true
    }

    /**
     * The bytes as they were written. Null for a room that has not sent since its
     * last full save, which is every room the moment this table arrives.
     *
     * The manager applies what comes back on top of the restored state, and the
     * library accepts it only for the epoch, leaf and secret tree it was taken from,
     * and then only to move a chain forward. So a stale row is inert rather than
     * harmful -- but see `MarmotEngine.groupFor`, which has to apply it before the
     * manager adopts the group, because adopting persists and would otherwise write
     * the restored state's older position over this one.
     */
    override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? {
        val scopedCtx = coroutineContext[RoutedMlsGroupStateStore.ScopedRestoreContext]
        return try {
            val bytes = database.marmotSenderRatchetDao().forChatRoomId(chatRoomIdFor(nostrGroupId))?.record
            if (bytes != null) {
                if (OwnSenderRatchet.decodeTlsOrNull(bytes) == null) {
                    throw MalformedSenderRatchetException(nostrGroupId)
                }
            }
            scopedCtx?.recordRatchetLoaded(nostrGroupId)
            bytes
        } catch (t: Throwable) {
            scopedCtx?.recordFailure(nostrGroupId, t)
            throw t
        }
    }

    /**
     * The room's convergence window, durable, so a fork whose other half arrives after a restart
     * settles the way this process would have settled it (marmot-kmp's "restart equivalence").
     * Until this was a row, a restart left the engine holding only the tip: the competitor of the
     * Commit this device last applied authenticated against nothing retained, read as an echo, and
     * the device stayed on its own branch for good (docs/marmot-convergence-window.md).
     *
     * Written inside a monotonic state advance, as the device group's window and every other piece
     * of MLS secret state are, so restoring an older database copy cannot bring back an older
     * window beside a newer state. The library also checks on restore that the window ends at the
     * state the room restored to and drops it otherwise, so a window a crash left one Commit behind
     * costs only the fork it would have settled, never a wrong state.
     *
     * A record that does not decode is declined (false) rather than stored: convergence then works
     * within this process only, which is what the interface promises for a store that keeps nothing.
     */
    override suspend fun saveConvergenceWindow(nostrGroupId: String, window: ByteArray): Boolean {
        checkActive()
        val chatRoomId = chatRoomIdFor(nostrGroupId)
        if (!database.chatRoomDao().exists(chatRoomId)) {
            logger.w("No room for $nostrGroupId; its convergence window is not saved")
            return false
        }
        if (runCatching { DeviceGroupStores.validateConvergenceWindow(window) }.isFailure) {
            logger.w("The convergence window for $nostrGroupId did not decode; it is not saved")
            return false
        }
        database.withMonotonicStateAdvance {
            database.marmotConvergenceWindowDao().upsert(
                MarmotConvergenceWindow(chatRoomId = chatRoomId, record = window.copyOf()),
            )
        }
        return true
    }

    override suspend fun loadConvergenceWindow(nostrGroupId: String): ByteArray? =
        database.marmotConvergenceWindowDao().forChatRoomId(chatRoomIdFor(nostrGroupId))?.record
}
