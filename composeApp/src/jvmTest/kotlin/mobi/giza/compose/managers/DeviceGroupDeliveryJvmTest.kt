package mobi.giza.compose.managers

import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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
}
