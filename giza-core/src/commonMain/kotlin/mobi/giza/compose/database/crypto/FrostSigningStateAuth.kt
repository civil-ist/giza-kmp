package mobi.giza.compose.database.crypto

import fr.acinq.bitcoin.crypto.Digest
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import okio.Buffer

/**
 * Authenticates the complete clear-field protocol state of a [FrostSigningSession] together with
 * its ordered [FrostSigningItem] batch under the database DEK (H2).
 *
 * Prevents an attacker with SQLite write access (but without the DEK) from:
 * - substituting `aggregatedNonce`, `signerIds`, `eventId`, `unsignedEventJson`, `derivationPath`,
 *   `generation`, `threshold`, `participantCount`, `signerId`, or `subject`;
 * - forging `signApprovedAt`, clearing `signDeclinedAt`, or rolling `stage` / `ownPartialSignedAt`
 *   back to force a second partial signature under the same nonce;
 * - clearing `stateAuthMac` to `NULL` (mandatory non-null in schema v57+);
 * - deleting or reordering `FrostSigningItem` rows.
 */
internal object FrostSigningStateAuth {
    private const val MAC_DOMAIN = "giza-frost-signing-state-v1"
    const val WIPED_NONCE_SENTINEL: String = ""

    data class SessionAuthView(
        val id: String,
        val chatRoomId: String,
        val coordinatorPublicKey: String,
        val userPublicKey: String,
        val dkgSessionId: String,
        val threshold: Int,
        val participantCount: Int,
        val signerId: Int,
        val derivationPath: String?,
        val generation: Int?,
        val subjectName: String,
        val stageName: String,
        val signerIds: String?,
        val signApprovedAtEpochSec: Long?,
        val signDeclinedAtEpochSec: Long?,
        val ownPartialSignedAtEpochSec: Long?,
    ) {
        companion object {
            fun from(session: FrostSigningSession): SessionAuthView = SessionAuthView(
                id = session.id,
                chatRoomId = session.chatRoomId,
                coordinatorPublicKey = session.coordinatorPublicKey,
                userPublicKey = session.userPublicKey,
                dkgSessionId = session.dkgSessionId,
                threshold = session.threshold,
                participantCount = session.participantCount,
                signerId = session.signerId,
                derivationPath = session.derivationPath,
                generation = session.generation,
                subjectName = session.subject.name,
                stageName = session.stage.name,
                signerIds = session.signerIds,
                signApprovedAtEpochSec = session.signApprovedAt?.epochSeconds,
                signDeclinedAtEpochSec = session.signDeclinedAt?.epochSeconds,
                ownPartialSignedAtEpochSec = session.ownPartialSignedAt?.epochSeconds,
            )
        }
    }

    data class ItemAuthView(
        val itemIndex: Int,
        val eventId: String,
        val unsignedEventJson: String,
        val aggregatedNonce: String?,
        val signature: String?,
        val nonceConsumed: Boolean,
    ) {
        companion object {
            fun from(item: FrostSigningItem): ItemAuthView = ItemAuthView(
                itemIndex = item.itemIndex,
                eventId = item.eventId,
                unsignedEventJson = item.unsignedEventJson,
                aggregatedNonce = item.aggregatedNonce,
                signature = item.signature,
                nonceConsumed = item.nonceRandom.isEmpty(),
            )
        }
    }

    fun computeMac(
        cipher: DatabaseSecretCipher,
        session: FrostSigningSession,
        items: List<FrostSigningItem>,
    ): String = computeMac(
        cipher = cipher,
        session = SessionAuthView.from(session),
        items = items.map(ItemAuthView::from),
    )

    fun computeMac(
        cipher: DatabaseSecretCipher,
        session: SessionAuthView,
        items: List<ItemAuthView>,
    ): String = cipher.computeMacHex(MAC_DOMAIN, canonicalPayload(session, items))

    fun verifyOrThrow(
        cipher: DatabaseSecretCipher,
        session: FrostSigningSession,
        items: List<FrostSigningItem>,
    ) {
        val provided = session.stateAuthMac
        if (provided.isNullOrEmpty() ||
            !cipher.verifyMacHex(
                domain = MAC_DOMAIN,
                payload = canonicalPayload(SessionAuthView.from(session), items.map(ItemAuthView::from)),
                providedHex = provided,
            )
        ) {
            throw DatabaseSecretDecryptionException(
                "FROST signing session state authentication failed",
            )
        }
    }

    private fun canonicalPayload(
        session: SessionAuthView,
        items: List<ItemAuthView>,
    ): ByteArray {
        val sortedItems = items.sortedBy { it.itemIndex }
        val buf = Buffer()
        buf.writeLenString(session.id)
        buf.writeLenString(session.chatRoomId)
        buf.writeLenString(session.coordinatorPublicKey)
        buf.writeLenString(session.userPublicKey)
        buf.writeLenString(session.dkgSessionId)
        buf.writeInt(session.threshold)
        buf.writeInt(session.participantCount)
        buf.writeInt(session.signerId)
        buf.writeNullableString(session.derivationPath)
        buf.writeNullableInt(session.generation)
        buf.writeLenString(session.subjectName)
        buf.writeLenString(session.stageName)
        buf.writeNullableString(session.signerIds)
        buf.writeNullableLong(session.signApprovedAtEpochSec)
        buf.writeNullableLong(session.signDeclinedAtEpochSec)
        buf.writeNullableLong(session.ownPartialSignedAtEpochSec)
        buf.writeInt(sortedItems.size)
        for (item in sortedItems) {
            buf.writeInt(item.itemIndex)
            buf.writeLenString(item.eventId)
            val jsonHash = Digest.sha256().hash(item.unsignedEventJson.encodeToByteArray())
            buf.writeInt(jsonHash.size)
            buf.write(jsonHash)
            buf.writeNullableString(item.aggregatedNonce)
            buf.writeNullableString(item.signature)
            buf.writeByte(if (item.nonceConsumed) 1 else 0)
        }
        return buf.readByteArray()
    }

    private fun Buffer.writeLenString(value: String) {
        val bytes = value.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    private fun Buffer.writeNullableString(value: String?) {
        if (value == null) {
            writeByte(0)
        } else {
            writeByte(1)
            writeLenString(value)
        }
    }

    private fun Buffer.writeNullableInt(value: Int?) {
        if (value == null) {
            writeByte(0)
        } else {
            writeByte(1)
            writeInt(value)
        }
    }

    private fun Buffer.writeNullableLong(value: Long?) {
        if (value == null) {
            writeByte(0)
        } else {
            writeByte(1)
            writeLong(value)
        }
    }
}
