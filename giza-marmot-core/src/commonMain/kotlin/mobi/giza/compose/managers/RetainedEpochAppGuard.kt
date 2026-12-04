package mobi.giza.compose.managers

import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.MarmotInboundProcessor
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.WireFormat
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.schedule.StaleGenerationException
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.extensions.exporterSecret

/**
 * Guards [MarmotInboundProcessor.processGroupEvent] against unverified retained-epoch
 * `APPLICATION` decryption, including across same-epoch convergence branch switches
 * and concurrent epoch advances.
 *
 * `MlsGroupManager.tryDecryptWithRetainedEpoch` in `marmot-kmp` decrypts prior-epoch (or
 * retained losing-branch) `PRIVATE_MESSAGE` `APPLICATION` frames using only symmetric
 * `RetainedEpochSecrets` without verifying the sender's `FramedContentTBS` signature.
 * Furthermore, `MarmotInboundProcessor.processGroupEvent` calls `convergence.settleIfDue`
 * before decryption, which can install a winning branch B and retain losing branch A
 * between a pre-inbound probe and post-inbound author binding.
 *
 * Until upstream `mls-kmp`/`marmot-kmp` snapshots the past group context and leaf
 * signature keys and verifies the complete `FramedContentTBS` on retained epochs, this
 * guard enforces:
 * 1. Reference-counted per-group serialization across settlement, canonical snapshot/probe,
 *    inbound processing, and post-inbound canonical-context verification.
 * 2. Due convergence passes are settled via [MarmotInboundProcessor.settleDueConvergence]
 *    *before* snapshotting canonical state (failing closed on non-cancellation settlement
 *    errors) so both losing-branch rejections and winning-branch verifications run against
 *    the post-settlement canonical group.
 * 3. Outer layers that only open with a retained exporter secret and carry an
 *    `APPLICATION` private message are rejected before reaching `MarmotInboundProcessor`.
 * 4. Outer layers that open with the canonical exporter secret and carry an `APPLICATION`
 *    private message must match the canonical epoch and pass a non-mutating
 *    `MlsGroup.decrypt` probe (verifying `FramedContentTBS` and capturing the verified
 *    `senderLeafIndex`) before reaching `MarmotInboundProcessor`.
 * 5. Post-inbound, **every** `ApplicationMessage` result must have been verified by the
 *    pre-inbound probe (`probedSenderLeafIndex != null`) against the exact same live
 *    canonical group context (`epoch`, `exporterSecret`, `treeHash`,
 *    `confirmedTranscriptHash`) and matching `senderLeafIndex`. Any unprobed or
 *    context-changed `ApplicationMessage` fails closed — eliminating both same-epoch
 *    convergence swaps and mixed-outer/retained-inner concurrent advance attacks.
 * 6. `COMMIT`, `PROPOSAL`, and convergence candidate-branch events (which
 *    `MarmotConvergenceEngine` decrypts via full `MlsGroup.decrypt`) continue unaffected.
 */
object RetainedEpochAppGuard {
    const val REJECTION_REASON =
        "Prior-epoch application messages are disabled pending sender signature verification"

    private class GroupLockEntry(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
    )

    private val lockTableMutex = Mutex()
    private val groupLocks = LinkedHashMap<String, GroupLockEntry>()

    private suspend inline fun <T> withGroupLock(groupId: String, block: () -> T): T {
        val key = groupId.lowercase()
        val entry = lockTableMutex.withLock {
            val existing = groupLocks.getOrPut(key) { GroupLockEntry() }
            existing.waiters += 1
            existing
        }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            lockTableMutex.withLock {
                entry.waiters -= 1
                if (entry.waiters == 0 && groupLocks[key] === entry) {
                    groupLocks.remove(key)
                }
            }
        }
    }

    private class GroupSnapshot(
        val epoch: Long,
        val exporterSecret: ByteArray,
        val treeHash: ByteArray,
        val confirmedTranscriptHash: ByteArray,
        val state: MlsGroupState,
    ) {
        fun sameContextAs(other: GroupSnapshot): Boolean =
            epoch == other.epoch &&
                exporterSecret.contentEquals(other.exporterSecret) &&
                treeHash.contentEquals(other.treeHash) &&
                confirmedTranscriptHash.contentEquals(other.confirmedTranscriptHash)
    }

    private suspend fun snapshotGroup(
        groupManager: MlsGroupManager,
        groupId: String,
    ): GroupSnapshot? = groupManager.readGroup(groupId) { group ->
        val state = group.saveState()
        GroupSnapshot(
            epoch = group.epoch,
            exporterSecret = group.exporterSecret(),
            treeHash = state.groupContext.treeHash,
            confirmedTranscriptHash = state.groupContext.confirmedTranscriptHash,
            state = state,
        )
    }

    suspend fun processGroupEventVerified(
        groupManager: MlsGroupManager,
        inbound: MarmotInboundProcessor,
        groupEvent: GroupEvent,
    ): GroupEventResult {
        val groupId = groupEvent.groupId()
            ?: return inbound.processGroupEvent(groupEvent)

        return withGroupLock(groupId) {
            // Settle any due convergence branch switches BEFORE snapshotting canonical
            // state so our probe binds to the exact post-settlement canonical group context.
            try {
                inbound.settleDueConvergence()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return@withGroupLock GroupEventResult.Error(groupId, REJECTION_REASON)
            }

            val snapshot = snapshotGroup(groupManager, groupId)
                ?: return@withGroupLock inbound.processGroupEvent(groupEvent)

            val encryptedContent = groupEvent.encryptedContent()
            var probedSenderLeafIndex: Int? = null

            val currentOuterBytes = runCatching {
                GroupEventEncryption.decrypt(encryptedContent, snapshot.exporterSecret)
            }.getOrNull()

            if (currentOuterBytes != null) {
                val privApp = decodePrivateApplicationOrNull(currentOuterBytes)
                if (privApp != null) {
                    if (privApp.epoch != snapshot.epoch) {
                        return@withGroupLock GroupEventResult.Error(groupId, REJECTION_REASON)
                    }

                    val probeResult = runCatching {
                        MlsGroup.restore(snapshot.state, MarmotGroupPolicy).decrypt(currentOuterBytes)
                    }

                    if (probeResult.isSuccess) {
                        probedSenderLeafIndex = probeResult.getOrThrow().senderLeafIndex
                    } else {
                        val failure = probeResult.exceptionOrNull()
                        if (failure !is StaleGenerationException) {
                            return@withGroupLock GroupEventResult.Error(groupId, REJECTION_REASON)
                        }
                        // A consumed generation is expected when a previously processed
                        // current-epoch event is redelivered. Only pass through to let
                        // inbound's dedup table answer Duplicate if no retained epoch
                        // shares the current exporter secret (which could only happen
                        // from a crash-stale retained row).
                        val hasMatchingRetainedKey = groupManager.retainedExporterSecrets(groupId)
                            .any { it.contentEquals(snapshot.exporterSecret) }
                        if (hasMatchingRetainedKey) {
                            return@withGroupLock GroupEventResult.Error(groupId, REJECTION_REASON)
                        }
                    }
                }
            } else {
                for (retainedKey in groupManager.retainedExporterSecrets(groupId)) {
                    val retainedOuterBytes = runCatching {
                        GroupEventEncryption.decrypt(encryptedContent, retainedKey)
                    }.getOrNull() ?: continue

                    if (decodePrivateApplicationOrNull(retainedOuterBytes) != null) {
                        return@withGroupLock GroupEventResult.Error(groupId, REJECTION_REASON)
                    }
                    break
                }
            }

            val result = inbound.processGroupEvent(groupEvent)

            if (result is GroupEventResult.ApplicationMessage) {
                val postSnapshot = snapshotGroup(groupManager, result.groupId)
                    ?: return@withGroupLock GroupEventResult.Error(result.groupId, REJECTION_REASON)

                // Fail closed unless the pre-inbound FramedContentTBS signature probe
                // verified this exact ApplicationMessage against the same canonical group
                // context that remains active post-inbound.
                val verifiedSameCanonicalContext =
                    probedSenderLeafIndex != null &&
                        postSnapshot.sameContextAs(snapshot) &&
                        result.epoch == snapshot.epoch &&
                        result.senderLeafIndex == probedSenderLeafIndex
                if (!verifiedSameCanonicalContext) {
                    return@withGroupLock GroupEventResult.Error(result.groupId, REJECTION_REASON)
                }
            }

            result
        }
    }

    internal fun decodePrivateApplicationOrNull(mlsBytes: ByteArray): PrivateMessage? =
        runCatching {
            val mlsMessage = MlsMessage.decodeTls(TlsReader(mlsBytes))
            if (mlsMessage.wireFormat != WireFormat.PRIVATE_MESSAGE) return null
            val privMsg = PrivateMessage.decodeTls(TlsReader(mlsMessage.payload))
            if (privMsg.contentType == ContentType.APPLICATION) privMsg else null
        }.getOrNull()
}
