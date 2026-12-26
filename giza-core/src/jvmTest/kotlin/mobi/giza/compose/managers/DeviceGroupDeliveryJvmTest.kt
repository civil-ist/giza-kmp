package mobi.giza.compose.managers

import com.vitorpamplona.crypto.xwing.XWing
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.NostrWelcomeWrapKeyV1
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.mip02Welcome.MarmotPqWelcomeV1
import com.vitorpamplona.marmot.mip02Welcome.WelcomeGiftWrap
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.Rumor
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.nostr.DisappearingMessages

class DeviceGroupDeliveryJvmTest {
    private val signer = NostrSignerInternal(KeyPair())
    private val now = 1_800_000_000L

    @Test
    fun pairingExpiryIsPartOfTheRumorIdAndWrap() = runBlocking<Unit> {
        val request = PairingMessage.Request("a".repeat(64), "b".repeat(64), "c".repeat(64), "d".repeat(64))
        val wrap = DeviceGroupDelivery.wrapPairing(request, signer, now)
        val seal = assertNotNull(wrap.unwrapOrNull(signer) as? SealEvent)
        val rumor = assertNotNull(seal.unsealOrNull(signer))
        val expectedExpiry = now + DisappearingMessages.DAY

        assertEquals(expectedExpiry, DisappearingMessages.expirationOf(rumor.tags, rumor.createdAt))
        assertEquals(
            EventHasher.hashId(signer.pubKey, now, request.kind, rumor.tags, rumor.content),
            rumor.id,
        )
        assertNotNull(DisappearingMessages.expirationOf(wrap.tags, wrap.createdAt))
    }

    @Test
    fun welcomeExpiryIsPartOfTheRumorIdAndWrap() = runBlocking<Unit> {
        val welcome = DeviceGroupDelivery.wrapWelcome(
            welcomeBytes = byteArrayOf(1, 2, 3),
            recipientPubKey = signer.pubKey,
            keyPackageEventId = "e".repeat(64),
            relays = listOf(NormalizedRelayUrl("ws://127.0.0.1:8080")),
            nostrGroupId = "f".repeat(64),
            signer = signer,
            createdAt = now,
        )
        val seal = assertNotNull(welcome.giftWrapEvent.unwrapOrNull(signer) as? SealEvent)
        val unsealed = seal.unsealRumorThrowing(signer)
        val rumor = seal.unsealed(unsealed)
        val expectedExpiry = now + DisappearingMessages.CEREMONY_FLOOR

        assertEquals(expectedExpiry, DisappearingMessages.expirationOf(rumor.tags, rumor.createdAt))
        assertEquals(
            EventHasher.hashId(signer.pubKey, now, rumor.kind, rumor.tags, rumor.content),
            rumor.id,
        )
        assertNotNull(DisappearingMessages.expirationOf(welcome.giftWrapEvent.tags, welcome.giftWrapEvent.createdAt))
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun unwrapWelcomeEnvelopeAcceptsKind442AndRejectsUnexpectedTags() = runBlocking<Unit> {
        val inviter = NostrSignerInternal(KeyPair())
        val recipientWrapKey = XWing.generateKeyPair()
        val kpBundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = signer,
            lastResort = true,
            ciphersuite = MlsCiphersuite.DEFAULT,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
            joinsFromTreeReference = false,
            welcomeWrapKey = recipientWrapKey,
        ) { emptyList() }
        val group = CurrentProfileGroupFactory.createGroup(
            signer = inviter,
            nostrGroupId = ByteArray(32) { 0x11 },
            relays = listOf("ws://127.0.0.1:8080"),
        )
        val welcomeBytes = checkNotNull(group.addMember(kpBundle.keyPackage.toTlsBytes()).welcomeBytes)
        val wrapKey = (NostrWelcomeWrapKeyV1.presenceIn(kpBundle.keyPackage) as NostrWelcomeWrapKeyV1.Presence.Present).key
        val kpRef = kpBundle.keyPackage.reference()

        val validWrap = WelcomeGiftWrap.wrapPqForRecipient(
            mlsWelcome = welcomeBytes,
            wrapKey = wrapKey,
            keyPackageRef = kpRef,
            recipientPubKey = signer.pubKey,
        )
        val unwrapped = assertIs<DeviceGroupDelivery.UnwrappedWelcome.Pq>(
            DeviceGroupDelivery.unwrapWelcomeEnvelope(validWrap, signer),
        )
        assertEquals(MarmotPqWelcomeV1.KIND, unwrapped.rumor.kind)
        assertNull(DeviceGroupDelivery.unwrapWelcome(validWrap, signer))

        val envelope = MarmotPqWelcomeV1.seal(
            signer.pubKey.hexToByteArray(),
            wrapKey,
            kpRef,
            welcomeBytes,
        )
        val sealKey = NostrSignerSync(KeyPair())
        val conversationKey = Nip44.v2.computeConversationKey(sealKey.keyPair.privKey!!, signer.pubKey.hexToByteArray())

        // 1. Extra tag on outer kind-1059 wrap -> rejected.
        val validRumor = RumorAssembler.assembleRumor<Event>(
            pubKey = sealKey.pubKey,
            createdAt = TimeUtils.randomWithTwoDays(),
            kind = MarmotPqWelcomeV1.KIND,
            tags = emptyArray(),
            content = Base64.Default.encode(envelope),
        )
        val cleanSealContent = Nip44.v2.encrypt(Rumor.toJson(Rumor.create(validRumor)), conversationKey).encodePayload()
        val cleanSeal: SealEvent = sealKey.sign(TimeUtils.randomWithTwoDays(), SealEvent.KIND, emptyArray(), cleanSealContent)
        val outerKey = KeyPair()
        val outerConv = Nip44.v2.computeConversationKey(outerKey.privKey!!, signer.pubKey.hexToByteArray())
        val extraTagWrap = NostrSignerSync(outerKey).sign<GiftWrapEvent>(
            createdAt = TimeUtils.randomWithTwoDays(),
            kind = GiftWrapEvent.KIND,
            tags = arrayOf(arrayOf("p", signer.pubKey), arrayOf("extra", "1")),
            content = Nip44.v2.encrypt(cleanSeal.toJson(), outerConv).encodePayload(),
        )
        assertNull(DeviceGroupDelivery.unwrapWelcomeEnvelope(extraTagWrap, signer))

        // 2. Non-empty seal tags -> rejected.
        val dirtySeal: SealEvent = sealKey.sign(
            TimeUtils.randomWithTwoDays(),
            SealEvent.KIND,
            arrayOf(arrayOf("client", "giza")),
            cleanSealContent,
        )
        val dirtySealWrap = GiftWrapEvent.create(dirtySeal, signer.pubKey)
        assertNull(DeviceGroupDelivery.unwrapWelcomeEnvelope(dirtySealWrap, signer))

        // 3. Non-empty inner rumor tags -> rejected.
        val taggedRumor = RumorAssembler.assembleRumor<Event>(
            pubKey = sealKey.pubKey,
            createdAt = TimeUtils.randomWithTwoDays(),
            kind = MarmotPqWelcomeV1.KIND,
            tags = arrayOf(arrayOf("e", "a".repeat(64))),
            content = Base64.Default.encode(envelope),
        )
        val taggedRumorSealContent = Nip44.v2.encrypt(Rumor.toJson(Rumor.create(taggedRumor)), conversationKey).encodePayload()
        val taggedRumorSeal: SealEvent = sealKey.sign(TimeUtils.randomWithTwoDays(), SealEvent.KIND, emptyArray(), taggedRumorSealContent)
        val taggedRumorWrap = GiftWrapEvent.create(taggedRumorSeal, signer.pubKey)
        assertNull(DeviceGroupDelivery.unwrapWelcomeEnvelope(taggedRumorWrap, signer))
        conversationKey.fill(0)
    }
}
