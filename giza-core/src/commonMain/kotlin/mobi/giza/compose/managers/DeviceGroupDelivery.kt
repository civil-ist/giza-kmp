package mobi.giza.compose.managers

import com.vitorpamplona.marmot.MarmotInboundProcessor
import com.vitorpamplona.marmot.WelcomeDelivery
import com.vitorpamplona.marmot.features.devicePairing.MarmotDevicePairingKinds
import com.vitorpamplona.marmot.features.devicePairing.PairingDelivery
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.features.devicePairing.PairingMessageException
import com.vitorpamplona.marmot.mip02Welcome.MarmotPqWelcomeV1
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip40Expiration.expiration
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.Rumor
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.nostr.DisappearingMessages

internal enum class RemoteSignerFailureKind {
    TIMED_OUT,
    REJECTED,
    UNAVAILABLE,
}

/** NIP-17 delivery with Giza's mandatory expiry on both rumor and wrap. */
object DeviceGroupDelivery {
    internal const val DEFAULT_SIGNER_INTERACTIVE_TIMEOUT_MS: Long = 30_000L
    internal const val DEFAULT_SIGNER_BACKGROUND_TIMEOUT_MS: Long = 15_000L

    sealed interface UnwrappedWelcome {
        data class Legacy(val welcome: WelcomeEvent) : UnwrappedWelcome
        data class Pq(val rumor: Event) : UnwrappedWelcome
    }

    internal sealed interface GiftWrapInspection {
        data class Pairing(val received: PairingDelivery.Received) : GiftWrapInspection
        data class Welcome(val envelope: UnwrappedWelcome) : GiftWrapInspection
        data class Ordinary(val seal: SealEvent, val rumor: Event) : GiftWrapInspection
        data object NotForUsOrInvalid : GiftWrapInspection
        data class SignerFailed(val kind: RemoteSignerFailureKind, val cause: Throwable) : GiftWrapInspection
    }

    internal fun classifyRemoteSignerFailure(throwable: Throwable?): RemoteSignerFailureKind? {
        var current = throwable
        var steps = 0
        while (current != null && steps < 32) {
            when (current) {
                is SignerExceptions.TimedOutException -> return RemoteSignerFailureKind.TIMED_OUT
                is SignerExceptions.ManuallyUnauthorizedException,
                is SignerExceptions.AutomaticallyUnauthorizedException,
                is SignerExceptions.RunningOnBackgroundWithoutAutomaticPermissionException,
                is SignerExceptions.ReadOnlyException,
                is SignerExceptions.UnauthorizedDecryptionException,
                is SignerExceptions.UnsupportedMethodException,
                -> return RemoteSignerFailureKind.REJECTED
                is SignerExceptions.NothingToDecrypt -> return null
                is SignerExceptions.SignerNotFoundException,
                is SignerExceptions.CouldNotPerformException,
                is SignerExceptions,
                -> return RemoteSignerFailureKind.UNAVAILABLE
            }
            val next = current.cause
            if (next === current) break
            current = next
            steps++
        }
        return null
    }

    /**
     * Runs a signer call under a bounded timeout and converts our own [TimeoutCancellationException]
     * into [SignerExceptions.TimedOutException] while still propagating true parent cancellation.
     */
    internal suspend fun <T> withSignerTimeout(
        timeoutMs: Long,
        operation: String,
        block: suspend () -> T,
    ): T {
        if (timeoutMs <= 0L) return block()
        return try {
            withTimeout(timeoutMs) { block() }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw SignerExceptions.TimedOutException(
                "Remote signer timed out during $operation after ${timeoutMs}ms",
                e,
            )
        }
    }

    /**
     * Single-pass gift-wrap inspection: decrypts the outer wrap and inner seal AT MOST ONCE,
     * skips wraps not addressed to [signer] with zero RPCs, and distinguishes remote-signer
     * failures (timeout / offline / user rejection) from non-decryptable or unrelated wraps.
     */
    internal suspend fun unwrapGiftWrapSinglePass(
        wrap: GiftWrapEvent,
        signer: NostrSigner,
        timeoutMs: Long = DEFAULT_SIGNER_BACKGROUND_TIMEOUT_MS,
    ): GiftWrapInspection {
        val addressedToUs = wrap.recipientKeys().any { it.equals(signer.pubKey, ignoreCase = true) }
        if (!addressedToUs) return GiftWrapInspection.NotForUsOrInvalid

        val outer = try {
            withSignerTimeout(timeoutMs, "unwrap gift wrap") {
                wrap.unwrapThrowing(signer)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val failureKind = classifyRemoteSignerFailure(t)
            return if (failureKind != null) {
                GiftWrapInspection.SignerFailed(failureKind, t)
            } else {
                GiftWrapInspection.NotForUsOrInvalid
            }
        }

        val seal = outer as? SealEvent ?: return GiftWrapInspection.NotForUsOrInvalid
        if (!seal.verify()) return GiftWrapInspection.NotForUsOrInvalid

        val unsealed = try {
            withSignerTimeout(timeoutMs, "unseal gift wrap") {
                seal.unsealRumorThrowing(signer)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val failureKind = classifyRemoteSignerFailure(t)
            return if (failureKind != null) {
                GiftWrapInspection.SignerFailed(failureKind, t)
            } else {
                GiftWrapInspection.NotForUsOrInvalid
            }
        }

        if (unsealed.pubKey != null && unsealed.pubKey != seal.pubKey) {
            return GiftWrapInspection.NotForUsOrInvalid
        }
        val rumor = seal.unsealed(unsealed)

        if (seal.pubKey == signer.pubKey &&
            rumor.pubKey == signer.pubKey &&
            MarmotDevicePairingKinds.isPairingKind(rumor.kind)
        ) {
            val message = try {
                PairingMessage.fromContent(rumor.kind, rumor.content)
            } catch (_: PairingMessageException) {
                return GiftWrapInspection.NotForUsOrInvalid
            }
            return GiftWrapInspection.Pairing(PairingDelivery.Received(message, rumor.createdAt))
        }

        if (rumor.kind == MarmotPqWelcomeV1.KIND) {
            val onlyUs =
                wrap.tags.size == 1 &&
                    wrap.tags[0].size >= 2 &&
                    wrap.tags[0][0] == "p" &&
                    wrap.tags[0][1] == signer.pubKey
            return if (onlyUs && seal.tags.isEmpty() && rumor.tags.isEmpty()) {
                GiftWrapInspection.Welcome(UnwrappedWelcome.Pq(rumor))
            } else {
                GiftWrapInspection.NotForUsOrInvalid
            }
        }

        if (MarmotInboundProcessor.isWelcomeEvent(rumor) && rumor is WelcomeEvent) {
            return GiftWrapInspection.Welcome(UnwrappedWelcome.Legacy(rumor))
        }

        return GiftWrapInspection.Ordinary(seal = seal, rumor = rumor)
    }

    internal suspend fun signVerifiedSeal(
        createdAt: Long,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
        signer: NostrSigner,
        expectedPubKey: HexKey = signer.pubKey,
    ): SealEvent {
        val template = EventTemplate<SealEvent>(
            createdAt = createdAt,
            kind = kind,
            tags = tags,
            content = content,
        )
        val seal: SealEvent = signer.sign(template)
        val tagsMatch = seal.tags.size == template.tags.size &&
            seal.tags.indices.all { i -> seal.tags[i].contentEquals(template.tags[i]) }
        val valid = seal.pubKey == signer.pubKey &&
            seal.pubKey == expectedPubKey &&
            seal.kind == template.kind &&
            seal.createdAt == template.createdAt &&
            seal.content == template.content &&
            tagsMatch &&
            seal.verify()
        if (!valid) {
            throw SignerExceptions.CouldNotPerformException(
                "Remote signer returned a SealEvent that did not match the requested template",
            )
        }
        return seal
    }

    private suspend fun createVerifiedSeal(
        rumor: Event,
        encryptTo: HexKey,
        signer: NostrSigner,
    ): SealEvent {
        val template = SealEvent.build(
            rumor = Rumor.create(rumor),
            encryptTo = encryptTo,
            signer = signer,
        )
        return signVerifiedSeal(
            createdAt = template.createdAt,
            kind = template.kind,
            tags = template.tags,
            content = template.content,
            signer = signer,
        )
    }

    suspend fun wrapPairing(
        message: PairingMessage,
        signer: NostrSigner,
        createdAt: Long = TimeUtils.now(),
    ): GiftWrapEvent {
        val tags = DisappearingMessages.stamp(message.kind, createdAt, DisappearingMessages.OFF, emptyArray())
        val expiry = DisappearingMessages.expirationOf(tags, createdAt)
        val rumor = RumorAssembler.assembleRumor<Event>(
            signer.pubKey,
            EventTemplate(createdAt = createdAt, kind = message.kind, tags = tags, content = message.content()),
        )
        val seal = createVerifiedSeal(rumor = rumor, encryptTo = signer.pubKey, signer = signer)
        return GiftWrapEvent.create(
            event = seal,
            recipientPubKey = signer.pubKey,
            expirationDelta = expiry?.let { it - createdAt },
            createdAt = TimeUtils.randomWithTwoDays(),
        )
    }

    suspend fun unwrapPairing(wrap: GiftWrapEvent, signer: NostrSigner): PairingDelivery.Received? =
        (unwrapGiftWrapSinglePass(wrap, signer, timeoutMs = 0L) as? GiftWrapInspection.Pairing)?.received

    suspend fun unwrapWelcome(wrap: GiftWrapEvent, signer: NostrSigner): WelcomeEvent? =
        (unwrapWelcomeEnvelope(wrap, signer) as? UnwrappedWelcome.Legacy)?.welcome

    suspend fun unwrapWelcomeEnvelope(wrap: GiftWrapEvent, signer: NostrSigner): UnwrappedWelcome? =
        (unwrapGiftWrapSinglePass(wrap, signer, timeoutMs = 0L) as? GiftWrapInspection.Welcome)?.envelope

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun wrapWelcome(
        welcomeBytes: ByteArray,
        recipientPubKey: HexKey,
        keyPackageEventId: HexKey,
        relays: List<NormalizedRelayUrl>,
        nostrGroupId: HexKey,
        signer: NostrSigner,
        createdAt: Long = TimeUtils.now(),
    ): WelcomeDelivery {
        val expiry = checkNotNull(DisappearingMessages.expiryFor(WelcomeEvent.KIND, createdAt, DisappearingMessages.OFF, emptyArray()))
        val template = WelcomeEvent.build(
            welcomeBase64 = Base64.encode(welcomeBytes),
            keyPackageEventId = keyPackageEventId,
            relays = relays,
            nostrGroupId = nostrGroupId,
            createdAt = createdAt,
        ) {
            expiration(expiry)
        }
        val welcome = RumorAssembler.assembleRumor(signer.pubKey, template)
        val seal = createVerifiedSeal(rumor = welcome, encryptTo = recipientPubKey, signer = signer)
        return WelcomeDelivery(
            giftWrapEvent = GiftWrapEvent.create(
                event = seal,
                recipientPubKey = recipientPubKey,
                expirationDelta = expiry - createdAt,
                createdAt = TimeUtils.randomWithTwoDays(),
            ),
            recipientPubKey = recipientPubKey,
        )
    }
}
