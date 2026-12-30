package mobi.giza.compose.nostr.media

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The line between a member's removal and what this device does with them about a torrent.
 * docs/p2p-media-webtorrent.md, D4.
 *
 * An effect is something that cannot be taken back: a wrap carrying this device's network
 * addresses on its way to someone, or someone's signal handed to libtorrent. Each runs through
 * [admit], with the person it concerns.
 *
 * [changing] wraps the moment the MLS engine applies a commit: whoever the commit removes is
 * withdrawn before the engine moves the group, and the room's members are read back from the
 * group once it has. [membersAre] is told a room's members wherever a commit's change is written
 * to the database. From that moment nobody who left is admitted, and any of their effects
 * already running is cancelled. It returns only once those effects have finished, so once it has
 * returned no effect for someone removed is still in progress. An effect admitted before a removal
 * is cut short by it, where it has not already finished; one that would come after never starts.
 *
 * A room this process has not seen a commit for has no entry. Then the database's roster, which
 * the caller checks before [admit], is all there is to go by. An entry is only ever stricter than
 * that roster: a member must be in both.
 */
class MembershipFence {
    private val lock = Mutex()
    private val members = mutableMapOf<String, Set<HexKey>>()

    private val _changes = MutableSharedFlow<MembershipChange>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Each withdrawal and each settled roster, as it happens: what a call follows to drop someone
     * removed from its room at once (docs/p2p-group-calls.md, G5). A listener that falls behind
     * loses the oldest; the next roster corrects it.
     */
    val changes: SharedFlow<MembershipChange> = _changes.asSharedFlow()

    /** Monotonic token identifying each active [changing] invocation so overlaps never clobber one another. */
    private var nextWithdrawalToken = 0L

    /** Active in-flight [changing] withdrawals per room; never cleared by [membersAre]. */
    private val activeWithdrawals = mutableMapOf<String, MutableMap<Long, Set<HexKey>>>()

    /**
     * Members kept withdrawn after [changing] entered `apply()` but `settled()` failed/returned null.
     * Cleared by a subsequent authoritative [membersAre] or successful [changing] settle.
     */
    private val unsettledWithdrawn = mutableMapOf<String, Set<HexKey>>()
    private val running = mutableSetOf<Running>()

    private class Running(val chatRoomId: String, val key: HexKey, val job: Job)

    private fun isWithdrawnLocked(chatRoomId: String, lowered: HexKey): Boolean =
        activeWithdrawals[chatRoomId]?.values?.any { lowered in it } == true ||
            unsettledWithdrawn[chatRoomId]?.contains(lowered) == true

    /**
     * Runs [effect] for [key] in [chatRoomId] unless they are known to have left, or leave while
     * it runs. Null when it did not run, or was cut short by their removal.
     */
    suspend fun <T> admit(chatRoomId: String, key: HexKey, effect: suspend () -> T): T? = coroutineScope {
        val lowered = key.lowercase()
        val job = async(start = CoroutineStart.LAZY) { effect() }
        val entry = Running(chatRoomId, lowered, job)
        val admitted = lock.withLock {
            val known = members[chatRoomId]
            val out = isWithdrawnLocked(chatRoomId, lowered)
            (!out && (known == null || lowered in known)).also { if (it) running += entry }
        }
        if (!admitted) {
            job.cancel()
            return@coroutineScope null
        }
        try {
            job.await()
        } catch (e: CancellationException) {
            // The caller's own cancellation goes on up; the effect's, by a removal, is a null.
            currentCoroutineContext().ensureActive()
            null
        } finally {
            withContext(NonCancellable) { lock.withLock { running -= entry } }
        }
    }

    /**
     * [chatRoomId]'s members are now [current]. Anyone not among them is admitted no more, and
     * whatever was running for them is cancelled and waited for before this returns.
     * Active in-flight [changing] withdrawals are preserved until their own invocation settles.
     */
    suspend fun membersAre(chatRoomId: String, current: Collection<HexKey>) {
        val now = current.map { it.lowercase() }.toSet()
        val leaving = lock.withLock {
            members[chatRoomId] = now
            unsettledWithdrawn.remove(chatRoomId)
            running.filter { it.chatRoomId == chatRoomId && it.key !in now }
        }
        _changes.tryEmit(MembershipChange.Members(chatRoomId, now))
        leaving.forEach { it.job.cancel() }
        leaving.forEach { it.job.join() }
    }

    /**
     * Runs [apply], the engine applying a commit that touches [leaving] in [chatRoomId]. They are
     * withdrawn first: nothing for them is admitted from here, and what is running for them is
     * cancelled and waited for. Once [apply] is done, whether it applied the commit or refused it,
     * the room's members are [settled] as the group now has them. Null from [settled] leaves
     * them withdrawn if [apply] was entered, the safe side; cancellation before [apply] starts
     * does not permanently strand the withdrawal.
     */
    suspend fun <T> changing(
        chatRoomId: String,
        leaving: Collection<HexKey>,
        settled: suspend () -> Collection<HexKey>?,
        apply: suspend () -> T,
    ): T {
        if (leaving.isEmpty()) return apply()
        val lowered = leaving.map { it.lowercase() }.toSet()
        val (token, stopping) = lock.withLock {
            val token = ++nextWithdrawalToken
            activeWithdrawals.getOrPut(chatRoomId) { mutableMapOf() }[token] = lowered
            token to running.filter { it.chatRoomId == chatRoomId && it.key in lowered }
        }
        _changes.tryEmit(MembershipChange.Leaving(chatRoomId, lowered))
        var applyEntered = false
        try {
            stopping.forEach { it.job.cancel() }
            stopping.forEach { it.job.join() }
            applyEntered = true
            return apply()
        } finally {
            withContext(NonCancellable) {
                val settledMembers = runCatching { settled() }.getOrNull()?.map { it.lowercase() }?.toSet()
                val extraLeaving = lock.withLock {
                    activeWithdrawals[chatRoomId]?.let { roomWithdrawals ->
                        roomWithdrawals.remove(token)
                        if (roomWithdrawals.isEmpty()) activeWithdrawals.remove(chatRoomId)
                    }
                    when {
                        settledMembers != null -> {
                            members[chatRoomId] = settledMembers
                            unsettledWithdrawn.remove(chatRoomId)
                            running.filter { it.chatRoomId == chatRoomId && it.key !in settledMembers }
                        }
                        applyEntered -> {
                            unsettledWithdrawn[chatRoomId] = unsettledWithdrawn[chatRoomId].orEmpty() + lowered
                            emptyList()
                        }
                        else -> emptyList()
                    }
                }
                settledMembers?.let { _changes.tryEmit(MembershipChange.Members(chatRoomId, it)) }
                extraLeaving.forEach { it.job.cancel() }
                extraLeaving.forEach { it.job.join() }
            }
        }
    }

    companion object {
        /** The process's fence: commits are applied once per process, whichever identity runs. */
        val shared = MembershipFence()
    }
}

/** What [MembershipFence.changes] reports. */
sealed interface MembershipChange {
    val chatRoomId: String

    /** [keys] are being removed from [chatRoomId]: nothing more for them, from now. */
    data class Leaving(override val chatRoomId: String, val keys: Set<HexKey>) : MembershipChange

    /** [chatRoomId]'s members are now [keys]. */
    data class Members(override val chatRoomId: String, val keys: Set<HexKey>) : MembershipChange
}
