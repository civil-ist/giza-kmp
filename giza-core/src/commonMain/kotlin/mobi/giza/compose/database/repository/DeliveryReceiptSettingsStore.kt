package mobi.giza.compose.database.repository

import androidx.room3.withWriteTransaction
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.DeliveryReceiptSetting
import mobi.giza.compose.nostr.DeliveryReceipt

/**
 * Whether an identity sends and asks for delivery receipts (docs/delivery-receipts.md, R3). On until
 * the person turns it off. A group gets receipts only while every member asks (R2), so one member
 * with them off stops them for everyone there; on by default is what lets a group have them at all.
 */
class DeliveryReceiptSettingsStore(private val database: GizaDatabase) {

    suspend fun isEnabled(userPublicKey: HexKey): Boolean =
        database.deliveryReceiptDao().getEnabled(userPublicKey) ?: DEFAULT_ENABLED

    fun observeEnabled(userPublicKey: HexKey): Flow<Boolean> =
        database.deliveryReceiptDao().observeEnabled(userPublicKey).map { it ?: DEFAULT_ENABLED }

    /**
     * Turning receipts off also drops what is still owed. A receipt queued a moment before the
     * switch was turned off would otherwise still go out, which is not what the person chose.
     */
    suspend fun save(userPublicKey: HexKey, enabled: Boolean) {
        // The setting, queue revocation, and worker cancellation are one non-cancellable operation:
        // cancellation at Room's commit/resume boundary must not strand a registered publisher.
        withContext(NonCancellable) {
            database.withWriteTransaction {
                database.deliveryReceiptDao().upsertSetting(
                    DeliveryReceiptSetting(userPublicKey, enabled, Clock.System.now())
                )
                if (!enabled) {
                    database.deliveryReceiptDao().dropUnsent(userPublicKey)
                    database.marmotInnerEventDao().deleteUnpublishedByPublicKeyAndKind(
                        publicKey = userPublicKey,
                        kind = DeliveryReceipt.KIND,
                    )
                    database.broadcastNostrEventRequestDao().deleteUnfinishedByMarmotSenderAndKind(
                        publicKey = userPublicKey,
                        kind = DeliveryReceipt.KIND,
                    )
                }
            }
            if (!enabled) database.deliveryReceiptDispatchRegistry.cancelForSender(userPublicKey)
        }
    }

    companion object {
        /** What an identity with no row has chosen: a new one, and one from before this setting existed. */
        const val DEFAULT_ENABLED = true
    }
}
