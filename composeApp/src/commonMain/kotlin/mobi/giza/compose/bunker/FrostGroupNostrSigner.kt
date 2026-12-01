package mobi.giza.compose.bunker

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.exceptions.SigningRejectedException

/**
 * [NostrSigner] implementation whose [pubKey] is a Giza group's FROST derived signing key
 * (`m/9420/0/0`) and whose [sign] method opens a real FROST threshold signing ceremony
 * without auto-approving the host admin.
 *
 * All ECDH / encryption / zap-decryption / PSBT methods fail closed with
 * [UnsupportedOperationException] — the bunker is strictly signing-only.
 */
class FrostGroupNostrSigner(
    groupSigningPubKey: HexKey,
    private val proposeExternalSigning: suspend (
        createdAt: Long,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ) -> FrostSigningSession?,
    private val observeSession: (sessionId: String) -> Flow<FrostSigningSession?>,
    private val loadSignedEvent: suspend (sessionId: String) -> Event?,
    private val signingTimeout: Duration = 5.minutes,
    private val onSessionCreated: ((sessionId: String, kind: Int) -> Unit)? = null,
    private val onSessionFinished: ((sessionId: String, succeeded: Boolean) -> Unit)? = null,
) : NostrSigner(groupSigningPubKey) {

    private val logger = Logger.withTag(TAG)

    override fun isWriteable(): Boolean = true

    override fun hasForegroundSupport(): Boolean = false

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Event> sign(
        createdAt: Long,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ): T {
        when (val decision = GroupBunkerPolicy.validate(kind = kind, tags = tags, content = content)) {
            is GroupBunkerPolicy.Decision.Allowed -> Unit
            is GroupBunkerPolicy.Decision.Refused -> throw SigningRejectedException(decision.reason)
        }

        val session = proposeExternalSigning(createdAt, kind, tags, content)
            ?: throw SigningRejectedException("Could not open FROST signing session for this group")

        onSessionCreated?.invoke(session.id, kind)
        logger.i("Group bunker opened FROST session ${session.id.take(12)} for kind $kind")

        val terminal = try {
            withTimeout(signingTimeout) {
                observeSession(session.id)
                    .filterNotNull()
                    .first {
                        it.stage == FrostSigningStage.COMPLETE || it.stage == FrostSigningStage.FAILED
                    }
            }
        } catch (_: TimeoutCancellationException) {
            onSessionFinished?.invoke(session.id, false)
            throw SigningRejectedException("Timed out waiting for group quorum to approve kind $kind")
        }

        if (terminal.stage != FrostSigningStage.COMPLETE) {
            onSessionFinished?.invoke(session.id, false)
            throw SigningRejectedException(terminal.failureReason ?: "Group declined signing request")
        }

        val signed = loadSignedEvent(session.id)
            ?: run {
                onSessionFinished?.invoke(session.id, false)
                throw SigningRejectedException("Completed FROST session produced no signed event")
            }

        if (!signed.pubKey.equals(pubKey, ignoreCase = true) || !signed.verify()) {
            onSessionFinished?.invoke(session.id, false)
            throw SigningRejectedException("Signed event failed group key or signature verification")
        }

        onSessionFinished?.invoke(session.id, true)
        return signed as T
    }

    override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String =
        throw UnsupportedOperationException(UNSUPPORTED_ECDH)

    override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String =
        throw UnsupportedOperationException(UNSUPPORTED_ECDH)

    override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String =
        throw UnsupportedOperationException(UNSUPPORTED_ECDH)

    override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String =
        throw UnsupportedOperationException(UNSUPPORTED_ECDH)

    override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent =
        throw UnsupportedOperationException(UNSUPPORTED_ECDH)

    override suspend fun deriveKey(nonce: HexKey): HexKey =
        throw UnsupportedOperationException("Threshold group bunker does not support key derivation")

    override suspend fun signPsbt(psbt: String): String =
        throw UnsupportedOperationException("Threshold group bunker does not sign Bitcoin PSBTs")

    companion object {
        private const val TAG = "FrostGroupNostrSigner"
        private const val UNSUPPORTED_ECDH =
            "Threshold group bunker is signing-only; ECDH encryption/decryption is intentionally disabled"
    }
}
