package mobi.giza.compose.bunker

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.exceptions.SigningRejectedException

/**
 * [NostrSigner] implementation whose [pubKey] is a Giza group's FROST derived signing key
 * (`m/9420/0/0`) and whose [sign] method opens a real FROST threshold signing ceremony
 * without auto-approving the host admin.
 *
 * Security controls:
 * - Enforces [GroupBunkerPolicy.validate] including `created_at` drift bounds.
 * - Caps concurrent in-flight external FROST sessions ([maxConcurrentSessions]) so a
 *   paired client cannot flood the group's approval queue.
 * - Re-checks [isStillAuthorized] both before opening a ceremony and after quorum
 *   completion so revoking clients or stopping the bunker mid-ceremony fails closed
 *   instead of returning a signed event over NIP-46.
 * - All ECDH / encryption / zap-decryption / PSBT methods fail closed with
 *   [UnsupportedOperationException] — the bunker is strictly signing-only.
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
    private val maxConcurrentSessions: Int = DEFAULT_MAX_CONCURRENT_SESSIONS,
    private val resolveRequester: (suspend (createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String) -> HexKey?)? = null,
    private val isStillAuthorized: suspend (requesterPubKey: HexKey?) -> Boolean = { true },
    private val nowEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
    private val onSessionCreated: ((sessionId: String, kind: Int) -> Unit)? = null,
    private val onSessionFinished: ((sessionId: String, succeeded: Boolean) -> Unit)? = null,
) : NostrSigner(groupSigningPubKey) {

    private val logger = Logger.withTag(TAG)
    private val slotMutex = Mutex()
    private var inFlightSessions = 0

    override fun isWriteable(): Boolean = true

    override fun hasForegroundSupport(): Boolean = false

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Event> sign(
        createdAt: Long,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ): T {
        val requesterPubKey = resolveRequester?.invoke(createdAt, kind, tags, content)
        if (resolveRequester != null && requesterPubKey == null) {
            throw SigningRejectedException("Could not identify authorized NIP-46 requester for signing request")
        }
        if (!isStillAuthorized(requesterPubKey)) {
            throw SigningRejectedException("Group bunker is no longer authorized to sign")
        }

        when (
            val decision = GroupBunkerPolicy.validate(
                kind = kind,
                tags = tags,
                content = content,
                createdAt = createdAt,
                nowEpochSeconds = nowEpochSeconds(),
            )
        ) {
            is GroupBunkerPolicy.Decision.Allowed -> Unit
            is GroupBunkerPolicy.Decision.Refused -> throw SigningRejectedException(decision.reason)
        }

        val acquired = slotMutex.withLock {
            if (inFlightSessions >= maxConcurrentSessions) {
                false
            } else {
                inFlightSessions++
                true
            }
        }
        if (!acquired) {
            throw SigningRejectedException(
                "Too many concurrent signing requests pending for this group (limit $maxConcurrentSessions)",
            )
        }

        var sessionId: String? = null
        try {
            val session = proposeExternalSigning(createdAt, kind, tags, content)
                ?: throw SigningRejectedException("Could not open FROST signing session for this group")
            sessionId = session.id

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

            // Re-check authorization after the multi-minute quorum await: if the requesting
            // client was revoked or the bunker was stopped while admins were deciding, do not
            // release the signed event back over NIP-46.
            if (!isStillAuthorized(requesterPubKey)) {
                onSessionFinished?.invoke(session.id, false)
                throw SigningRejectedException("Group bunker authorization was revoked during signing")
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
        } finally {
            slotMutex.withLock {
                if (inFlightSessions > 0) inFlightSessions--
            }
            if (sessionId == null) {
                logger.d("Released concurrency slot before FROST session opened")
            }
        }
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
        const val DEFAULT_MAX_CONCURRENT_SESSIONS = 4
        private const val UNSUPPORTED_ECDH =
            "Threshold group bunker is signing-only; ECDH encryption/decryption is intentionally disabled"
    }
}
