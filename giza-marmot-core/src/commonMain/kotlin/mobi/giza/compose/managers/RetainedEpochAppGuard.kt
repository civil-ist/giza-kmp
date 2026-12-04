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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.extensions.exporterSecret

/**
 * Guards [MarmotInboundProcessor.processGroupEvent] against unverified retained-epoch
 * `APPLICATION` decryption, including across same-epoch convergence branch switches.
 *
 * `MlsGroupManager.tryDecryptWithRetainedEpoch` in `marmot-kmp` decrypts prior-epoch (or
 * retained losing-branch) `PRIVATE_MESSAGE` `APPLICATION` frames using only symmetric
 * `RetainedEpochSecrets` without verifying the sender's `FramedContentTBS` signature.
 * Furthermore, `MarmotInboundProcessor.processGroupEvent` calls `convergence.settleIfDue`
 * before decryption, which can install a same-epoch winning branch B and retain losing
 * branch A between a pre-inbound probe and post-inbound author binding.
 *
 * Until upstream `mls-kmp`/`marmot-kmp` snapshots the past group context and leaf
 * signature keys and verifies the complete `FramedContentTBS` on retained epochs, this
 * guard enforces:
 * 1. Per-group serialization across settlement, canonical snapshot/probe, inbound
 *    processing, and post-inbound canonical-context verification.
 * 2. Due convergence passes are settled via [MarmotInboundProcessor.settleDueConvergence]
 *    *before* snapshotting canonical state so both losing-branch rejections and
 *    winning-branch verifications run against the post-settlement canonical group.
 * 3. Outer layers that only open with a retained exporter secret and carry an
 *    `APPLICATION` private message are rejected before reaching `MarmotInboundProcessor`.
 * 4. Outer layers that open with the canonical exporter secret and carry an `APPLICATION`
 *    private message must match the canonical epoch and pass a non-mutating
 *    `MlsGroup.decrypt` probe (verifying `FramedContentTBS` and capturing the verified
 *    `senderLeafIndex`) before reaching `MarmotInboundProcessor`.
 * 5. Post-inbound, any `ApplicationMessage` result must match the exact probed canonical
 *    group context (`epoch`, `exporterSecret`, `treeHash`, `confirmedTranscriptHash`) and
 *    probed `senderLeafIndex`. If canonical state swapped at the same epoch between probe
 *    and inbound (e.g., an external or clock-boundary settlement), the guard fails closed
 *    so a retained-branch decrypt can never be author-bound against a different tree.
 * 6. `COMMIT`, `PROPOSAL`, and convergence candidate-branch events (which
 *    `MarmotConvergenceEngine` decrypts via full `MlsGroup.decrypt`) continue unaffected.
 */
object RetainedEpochAppGuard {
    const val REJECTION_REASON =
        "Prior-epoch application messages are disabled pending sender signature verification"

    private const val MAX_CACHED_GROUP_LOCKS = 1024

    private val lockTableMutex = Mutex()
    private val groupLocks = LinkedHashMap<String, Mutex>()

    private suspend fun groupMutex(groupId: String): Mutex {
        val key = groupId.lowercase()
        return lockTableMutex.withLock {
            if (groupLocks.size >= MAX_CACHED_GROUP_LOCKS && key !in groupLocks) {
                val iterator = groupLocks.entries.iterator()
                while (iterator.hasNext() && groupLocks.size >= MAX_CACHED_GROUP_LOCKS) {
                    if (!iterator.next().value.isLocked) {
                        iterator.remove()
                    }
                }
            }
            groupLocks.getOrPut(key) { Mutex() }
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

        return groupMutex(groupId).withLock {
            // Settle any due convergence branch switches BEFORE snapshotting canonical
            // state so our probe binds to the exact post-settlement canonical group context.
            inbound.settleDueConvergence()

            val snapshot = snapshotGroup(groupManager, groupId)
                ?: return@withLock inbound.processGroupEvent(groupEvent)

            val encryptedContent = groupEvent.encryptedContent()
            var probedSenderLeafIndex: Int? = null

            val currentOuterBytes = runCatching {
                GroupEventEncryption.decrypt(encryptedContent, snapshot.exporterSecret)
            }.getOrNull()

            if (currentOuterBytes != null) {
                val privApp = decodePrivateApplicationOrNull(currentOuterBytes)
                if (privApp != null) {
                    if (privApp.epoch != snapshot.epoch) {
                        return@withLock GroupEventResult.Error(groupId, REJECTION_REASON)
                    }

                    val probeResult = runCatching {
                        MlsGroup.restore(snapshot.state, MarmotGroupPolicy).decrypt(currentOuterBytes)
                    }

                    if (probeResult.isSuccess) {
                        probedSenderLeafIndex = probeResult.getOrThrow().senderLeafIndex
                    } else {
                        val failure = probeResult.exceptionOrNull()
                        if (failure !is StaleGenerationException) {
                            return@withLock GroupEventResult.Error(groupId, REJECTION_REASON)
                        }
                        // A consumed generation is expected when a previously processed
                        // current-epoch event is redelivered. Only pass through to let
                        // inbound's dedup table answer Duplicate if no retained epoch
                        // shares the current exporter secret (which could only happen
                        // from a crash-stale retained row).
                        val hasMatchingRetainedKey = groupManager.retainedExporterSecrets(groupId)
                            .any { it.contentEquals(snapshot.exporterSecret) }
                        if (hasMatchingRetainedKey) {
                            return@withLock GroupEventResult.Error(groupId, REJECTION_REASON)
                        }
                    }
                }
            } else {
                for (retainedKey in groupManager.retainedExporterSecrets(groupId)) {
                    val retainedOuterBytes = runCatching {
                        GroupEventEncryption.decrypt(encryptedContent, retainedKey)
                    }.getOrNull() ?: continue

                    if (decodePrivateApplicationOrNull(retainedOuterBytes) != null) {
                        return@withLock GroupEventResult.Error(groupId, REJECTION_REASON)
                    }
                    break
                }
            }

            val result = inbound.processGroupEvent(groupEvent)

            if (result is GroupEventResult.ApplicationMessage) {
                val postSnapshot = snapshotGroup(groupManager, result.groupId)
                    ?: return@withLock GroupEventResult.Error(result.groupId, REJECTION_REASON)

                if (probedSenderLeafIndex != null) {
                    val sameCanonicalContext =
                        postSnapshot.sameContextAs(snapshot) &&
                            result.epoch == snapshot.epoch &&
                            result.senderLeafIndex == probedSenderLeafIndex
                    if (!sameCanonicalContext) {
                        return@withLock GroupEventResult.Error(result.groupId, REJECTION_REASON)
                    }
                } else {
                    // Without a pre-inbound probe match, only permit a strictly newer epoch
                    // committed out-of-band concurrently whose outer layer and inner epoch
                    // match the live post-inbound canonical state and share no retained key.
                    val postOuterBytes = if (postSnapshot.epoch > snapshot.epoch && result.epoch == postSnapshot.epoch) {
                        runCatching {
                            GroupEventEncryption.decrypt(encryptedContent, postSnapshot.exporterSecret)
                        }.getOrNull()
                    } else {
                        null
                    }
                    val postPrivApp = postOuterBytes?.let { decodePrivateApplicationOrNull(it) }
                    val hasMatchingRetainedPostKey = groupManager.retainedExporterSecrets(result.groupId)
                        .any { it.contentEquals(postSnapshot.exporterSecret) }
                    val verifiedConcurrentAdvance =
                        postSnapshot.epoch > snapshot.epoch &&
                            result.epoch == postSnapshot.epoch &&
                            postPrivApp != null &&
                            postPrivApp.epoch == postSnapshot.epoch &&
                            !hasMatchingRetainedPostKey
                    if (!verifiedConcurrentAdvance) {
                        return@withLock GroupEventResult.Error(result.groupId, REJECTION_REASON)
                    }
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
