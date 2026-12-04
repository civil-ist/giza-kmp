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
import mobi.giza.compose.extensions.exporterSecret

/**
 * Guards [MarmotInboundProcessor.processGroupEvent] against unverified retained-epoch
 * `APPLICATION` decryption.
 *
 * `MlsGroupManager.tryDecryptWithRetainedEpoch` in `marmot-kmp` decrypts prior-epoch (or
 * retained losing-branch) `PRIVATE_MESSAGE` `APPLICATION` frames using only symmetric
 * `RetainedEpochSecrets` without verifying the sender's `FramedContentTBS` signature.
 * Any holder of a retained epoch secret can therefore forge an `APPLICATION` message
 * claiming an arbitrary `senderLeafIndex` and matching inner `pubkey`.
 *
 * Until upstream `mls-kmp`/`marmot-kmp` snapshots the past group context and leaf
 * signature keys and verifies the complete `FramedContentTBS` on retained epochs, this
 * guard rejects any `PRIVATE_MESSAGE` `APPLICATION` frame that cannot be authenticated
 * against the live canonical [MlsGroup]:
 * - Outer layers that only open with a retained exporter secret and carry an `APPLICATION`
 *   private message are rejected before reaching `MarmotInboundProcessor`.
 * - Outer layers that open with the current exporter secret and carry an `APPLICATION`
 *   private message must match the current epoch and pass a non-mutating `MlsGroup.decrypt`
 *   probe (which verifies `FramedContentTBS`) before reaching `MarmotInboundProcessor`.
 * - Redelivered current-epoch events (`StaleGenerationException`) are still allowed to
 *   hit `MarmotInboundProcessor`'s dedup check so `GroupEventResult.Duplicate` is preserved,
 *   while any `ApplicationMessage` result not backed by a verified current-epoch decrypt is
 *   rejected fail-closed.
 * - `COMMIT`, `PROPOSAL`, and convergence candidate-branch events (which
 *   `MarmotConvergenceEngine` decrypts via full `MlsGroup.decrypt`) continue unaffected.
 */
object RetainedEpochAppGuard {
    const val REJECTION_REASON =
        "Prior-epoch application messages are disabled pending sender signature verification"

    private class GroupSnapshot(
        val epoch: Long,
        val exporterSecret: ByteArray,
        val state: MlsGroupState,
    )

    suspend fun processGroupEventVerified(
        groupManager: MlsGroupManager,
        inbound: MarmotInboundProcessor,
        groupEvent: GroupEvent,
    ): GroupEventResult {
        val groupId = groupEvent.groupId()
            ?: return inbound.processGroupEvent(groupEvent)

        val snapshot = groupManager.readGroup(groupId) { group ->
            GroupSnapshot(
                epoch = group.epoch,
                exporterSecret = group.exporterSecret(),
                state = group.saveState(),
            )
        } ?: return inbound.processGroupEvent(groupEvent)

        val encryptedContent = groupEvent.encryptedContent()
        var probeVerifiedCurrent = false

        val currentOuterBytes = runCatching {
            GroupEventEncryption.decrypt(encryptedContent, snapshot.exporterSecret)
        }.getOrNull()

        if (currentOuterBytes != null) {
            val privApp = decodePrivateApplicationOrNull(currentOuterBytes)
            if (privApp != null) {
                if (privApp.epoch != snapshot.epoch) {
                    return GroupEventResult.Error(groupId, REJECTION_REASON)
                }

                val probeResult = runCatching {
                    MlsGroup.restore(snapshot.state, MarmotGroupPolicy).decrypt(currentOuterBytes)
                }

                if (probeResult.isSuccess) {
                    probeVerifiedCurrent = true
                } else {
                    val failure = probeResult.exceptionOrNull()
                    if (failure !is StaleGenerationException) {
                        return GroupEventResult.Error(groupId, REJECTION_REASON)
                    }
                    // A consumed generation is expected when a previously processed
                    // current-epoch event is redelivered. Only pass through to let
                    // inbound's dedup table answer Duplicate if no retained epoch
                    // shares the current exporter secret (which could only happen
                    // from a crash-stale retained row).
                    val hasMatchingRetainedKey = groupManager.retainedExporterSecrets(groupId)
                        .any { it.contentEquals(snapshot.exporterSecret) }
                    if (hasMatchingRetainedKey) {
                        return GroupEventResult.Error(groupId, REJECTION_REASON)
                    }
                }
            }
        } else {
            for (retainedKey in groupManager.retainedExporterSecrets(groupId)) {
                val retainedOuterBytes = runCatching {
                    GroupEventEncryption.decrypt(encryptedContent, retainedKey)
                }.getOrNull() ?: continue

                if (decodePrivateApplicationOrNull(retainedOuterBytes) != null) {
                    return GroupEventResult.Error(groupId, REJECTION_REASON)
                }
                break
            }
        }

        val result = inbound.processGroupEvent(groupEvent)

        if (result is GroupEventResult.ApplicationMessage) {
            if (probeVerifiedCurrent) {
                if (result.epoch != snapshot.epoch) {
                    return GroupEventResult.Error(result.groupId, REJECTION_REASON)
                }
            } else {
                val liveEpoch = groupManager.readGroup(result.groupId) { it.epoch }
                val advancedConcurrently =
                    liveEpoch != null && result.epoch == liveEpoch && result.epoch > snapshot.epoch
                if (!advancedConcurrently) {
                    return GroupEventResult.Error(result.groupId, REJECTION_REASON)
                }
            }
        }

        return result
    }

    internal fun decodePrivateApplicationOrNull(mlsBytes: ByteArray): PrivateMessage? =
        runCatching {
            val mlsMessage = MlsMessage.decodeTls(TlsReader(mlsBytes))
            if (mlsMessage.wireFormat != WireFormat.PRIVATE_MESSAGE) return null
            val privMsg = PrivateMessage.decodeTls(TlsReader(mlsMessage.payload))
            if (privMsg.contentType == ContentType.APPLICATION) privMsg else null
        }.getOrNull()
}
