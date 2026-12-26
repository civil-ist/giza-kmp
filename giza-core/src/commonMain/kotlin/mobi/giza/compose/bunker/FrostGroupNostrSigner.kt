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
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 * - Caps concurrent in-flight external FROST sessions globally ([maxConcurrentSessions])
 *   and per normalized requester ([maxConcurrentSessionsPerClient]) so one paired client
 *   cannot monopolize the group's approval queue.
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
    private val maxConcurrentSessionsPerClient: Int = DEFAULT_MAX_CONCURRENT_SESSIONS_PER_CLIENT,
    private val resolveRequester: (suspend (createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String) -> HexKey?)? = null,
    private val isStillAuthorized: suspend (requesterPubKey: HexKey?) -> Boolean = { true },
    private val nowEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
    private val abortExternalSigning: suspend (sessionId: String, reason: String) -> Unit = { _, _ -> },
    private val authorizeSignedResponse: suspend (requesterPubKey: HexKey?) -> Unit = {},
    private val discardResponseCorrelation: suspend (callerJob: Job?) -> Unit = {},
    private val onSessionCreated: ((sessionId: String, kind: Int) -> Unit)? = null,
    private val onSessionFinished: ((sessionId: String, succeeded: Boolean) -> Unit)? = null,
) : NostrSigner(groupSigningPubKey) {

    private val logger = Logger.withTag(TAG)
    private val slotMutex = Mutex()
    private var inFlightSessions = 0
    private val inFlightSessionsByClient = mutableMapOf<HexKey, Int>()
    private val activeSessionRequesters = mutableMapOf<String, HexKey?>()

    override fun isWriteable(): Boolean = true

    override fun hasForegroundSupport(): Boolean = false

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Event> sign(
        createdAt: Long,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ): T {
        val callerJob = coroutineContext[Job]
        var requesterPubKey: HexKey? = null
        var normalizedRequester: HexKey? = null
        val acquired = try {
            requesterPubKey = resolveRequester?.invoke(createdAt, kind, tags, content)
            normalizedRequester = requesterPubKey?.lowercase()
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

            slotMutex.withLock {
                val clientInFlight = normalizedRequester?.let { inFlightSessionsByClient[it] } ?: 0
                if (inFlightSessions >= maxConcurrentSessions) {
                    false
                } else if (normalizedRequester != null && clientInFlight >= maxConcurrentSessionsPerClient) {
                    throw SigningRejectedException(
                        "Too many concurrent signing requests pending for this client " +
                            "(limit $maxConcurrentSessionsPerClient)",
                    )
                } else {
                    inFlightSessions++
                    if (normalizedRequester != null) {
                        inFlightSessionsByClient[normalizedRequester] = clientInFlight + 1
                    }
                    true
                }
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) { discardResponseCorrelation(callerJob) }
            throw e
        }
        if (!acquired) {
            withContext(NonCancellable) { discardResponseCorrelation(callerJob) }
            throw SigningRejectedException(
                "Too many concurrent signing requests pending for this group (limit $maxConcurrentSessions)",
            )
        }

        var sessionId: String? = null
        var abortReason = "External bunker request ended before signing completed"
        var returnedSignedEvent = false
        var finishNotified = false
        fun finish(succeeded: Boolean) {
            val id = sessionId ?: return
            if (!finishNotified) {
                finishNotified = true
                onSessionFinished?.invoke(id, succeeded)
            }
        }
        try {
            // Proposal persists the random session id before returning it. Do not let stop/revoke
            // strand an actionable row in that gap; register the id, then fail it below.
            val session = withContext(NonCancellable) {
                proposeExternalSigning(createdAt, kind, tags, content)
            } ?: throw SigningRejectedException("Could not open FROST signing session for this group")
            sessionId = session.id
            slotMutex.withLock { activeSessionRequesters[session.id] = normalizedRequester }
            if (!isStillAuthorized(requesterPubKey)) {
                abortReason = "Group bunker authorization was revoked before signing"
                throw SigningRejectedException(abortReason)
            }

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
                abortReason = "Timed out waiting for group quorum to approve kind $kind"
                throw SigningRejectedException(abortReason)
            }

            if (terminal.stage != FrostSigningStage.COMPLETE) {
                throw SigningRejectedException(terminal.failureReason ?: "Group declined signing request")
            }

            // Re-check authorization after the multi-minute quorum await: if the requesting
            // client was revoked or the bunker was stopped while admins were deciding, do not
            // release the signed event back over NIP-46.
            if (!isStillAuthorized(requesterPubKey)) {
                abortReason = "Group bunker authorization was revoked during signing"
                throw SigningRejectedException(abortReason)
            }

            val signed = loadSignedEvent(session.id)
                ?: throw SigningRejectedException("Completed FROST session produced no signed event")

            if (!signed.pubKey.equals(pubKey, ignoreCase = true) || !signed.verify()) {
                throw SigningRejectedException("Signed event failed group key or signature verification")
            }
            if (!isStillAuthorized(requesterPubKey)) {
                abortReason = "Group bunker authorization was revoked before signed response release"
                throw SigningRejectedException(abortReason)
            }
            authorizeSignedResponse(requesterPubKey)

            returnedSignedEvent = true
            finish(true)
            return signed as T
        } finally {
            withContext(NonCancellable) {
                val id = sessionId
                if (id != null && !returnedSignedEvent) {
                    try {
                        abortExternalSigning(id, abortReason)
                    } catch (e: Throwable) {
                        logger.e("Failed to abort external FROST session ${id.take(12)}", e)
                    }
                }
                finish(false)
                if (!returnedSignedEvent) {
                    try {
                        discardResponseCorrelation(callerJob)
                    } catch (e: Throwable) {
                        logger.e("Failed to discard group bunker response correlation", e)
                    }
                }
                slotMutex.withLock {
                    if (id != null) activeSessionRequesters.remove(id)
                    if (inFlightSessions > 0) inFlightSessions--
                    if (normalizedRequester != null) {
                        val remaining = (inFlightSessionsByClient[normalizedRequester] ?: 1) - 1
                        if (remaining > 0) {
                            inFlightSessionsByClient[normalizedRequester] = remaining
                        } else {
                            inFlightSessionsByClient.remove(normalizedRequester)
                        }
                    }
                }
            }
            if (sessionId == null) {
                logger.d("Released concurrency slot before FROST session opened")
            }
        }
    }

    suspend fun abortClient(requesterPubKey: HexKey) {
        abortMatching(requesterPubKey.lowercase(), "NIP-46 client authorization was revoked")
    }

    suspend fun abortAll() {
        abortMatching(null, "Group bunker stopped or revoked all clients")
    }

    private suspend fun abortMatching(requesterPubKey: HexKey?, reason: String) = withContext(NonCancellable) {
        val ids = slotMutex.withLock {
            activeSessionRequesters
                .filterValues { requesterPubKey == null || it == requesterPubKey }
                .keys
                .toList()
        }
        for (id in ids) {
            try {
                abortExternalSigning(id, reason)
            } catch (e: Throwable) {
                logger.e("Failed to abort external FROST session ${id.take(12)}", e)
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
        const val DEFAULT_MAX_CONCURRENT_SESSIONS_PER_CLIENT = 2
        private const val UNSUPPORTED_ECDH =
            "Threshold group bunker is signing-only; ECDH encryption/decryption is intentionally disabled"
    }
}
