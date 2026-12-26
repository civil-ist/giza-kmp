package mobi.giza.compose.managers

import com.vitorpamplona.marmot.MarmotInboundProcessor
import com.vitorpamplona.marmot.WelcomeDelivery
import com.vitorpamplona.marmot.features.devicePairing.PairingDelivery
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.mip02Welcome.MarmotPqWelcomeV1
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip40Expiration.expiration
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.Rumor
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import mobi.giza.compose.nostr.DisappearingMessages

/** NIP-17 delivery with Giza's mandatory expiry on both rumor and wrap. */
object DeviceGroupDelivery {
    sealed interface UnwrappedWelcome {
        data class Legacy(val welcome: WelcomeEvent) : UnwrappedWelcome
        data class Pq(val rumor: Event) : UnwrappedWelcome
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
        val seal = SealEvent.create(rumor = Rumor.create(rumor), encryptTo = signer.pubKey, signer = signer)
        return GiftWrapEvent.create(
            event = seal,
            recipientPubKey = signer.pubKey,
            expirationDelta = expiry?.let { it - createdAt },
            createdAt = TimeUtils.randomWithTwoDays(),
        )
    }

    suspend fun unwrapPairing(wrap: GiftWrapEvent, signer: NostrSigner): PairingDelivery.Received? =
        PairingDelivery.unwrap(wrap, signer)

    suspend fun unwrapWelcome(wrap: GiftWrapEvent, signer: NostrSigner): WelcomeEvent? =
        (unwrapWelcomeEnvelope(wrap, signer) as? UnwrappedWelcome.Legacy)?.welcome

    suspend fun unwrapWelcomeEnvelope(wrap: GiftWrapEvent, signer: NostrSigner): UnwrappedWelcome? {
        val seal = wrap.unwrapOrNull(signer) as? SealEvent ?: return null
        if (!seal.verify()) return null
        val unsealed = runCatching { seal.unsealRumorThrowing(signer) }.getOrNull() ?: return null
        if (unsealed.pubKey != null && unsealed.pubKey != seal.pubKey) return null
        val rumor = seal.unsealed(unsealed)
        if (rumor.kind == MarmotPqWelcomeV1.KIND) {
            val onlyUs =
                wrap.tags.size == 1 &&
                    wrap.tags[0].size >= 2 &&
                    wrap.tags[0][0] == "p" &&
                    wrap.tags[0][1] == signer.pubKey
            if (!onlyUs || seal.tags.isNotEmpty() || rumor.tags.isNotEmpty()) return null
            return UnwrappedWelcome.Pq(rumor)
        }
        return if (MarmotInboundProcessor.isWelcomeEvent(rumor) && rumor is WelcomeEvent) {
            UnwrappedWelcome.Legacy(rumor)
        } else {
            null
        }
    }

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
        val seal = SealEvent.create(rumor = Rumor.create(welcome), encryptTo = recipientPubKey, signer = signer)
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
