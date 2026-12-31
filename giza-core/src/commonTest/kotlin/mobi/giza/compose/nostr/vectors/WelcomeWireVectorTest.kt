package mobi.giza.compose.nostr.vectors

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import mobi.giza.compose.managers.DeviceGroupDelivery

/**
 * A Welcome gift wrap exactly as MDK puts it on a relay, large enough that both NIP-44 layers
 * take the extended six-byte length prefix (nostr-protocol/nips#1907): the seal's plaintext is
 * 65,536 bytes, the shortest that needs it, and the wrap's is longer.
 *
 * A White Noise inviter reaches that size from about 81 members for one invitee, so an
 * implementation that predates the prefix cannot join a large MDK group by Welcome at all.
 * The rumor's Welcome bytes are synthetic, so this covers unwrapping, not joining.
 */
class WelcomeWireVectorTest {
    private val root = MarmotVectorFixtures.WELCOME_NIP44_EXTENDED_LENGTH.root()
    private val expected = root.obj("expected").obj("fields")
    private val recipient = KeyPair(privKey = root.string("recipient_secret_key_hex").hexToByteArray())
    private val wrap = Event.fromJson(root.getValue("nostr_event").toString())

    @Test
    fun `the wrap verifies and is addressed to the recipient`() {
        assertIs<GiftWrapEvent>(wrap)
        assertTrue(wrap.verify(), "MDK's gift wrap does not verify")
        assertEquals(listOf(recipient.pubKey.toHexKey()), wrap.recipientKeys())
    }

    @Test
    fun `both layers decrypt through the extended length prefix`() {
        val nip44 = Nip44v2()
        val privateKey = recipient.privKey!!

        val sealJson = nip44.decrypt(wrap.content, privateKey, wrap.pubKey.hexToByteArray())
        assertEquals(expected.long("gift_wrap_plaintext_len"), sealJson.encodeToByteArray().size.toLong())

        val seal = Event.fromJson(sealJson)
        assertEquals(expected.string("seal_pubkey"), seal.pubKey)
        assertTrue(seal.verify(), "MDK's seal does not verify")

        val rumorJson = nip44.decrypt(seal.content, privateKey, seal.pubKey.hexToByteArray())
        assertEquals(expected.long("seal_plaintext_len"), rumorJson.encodeToByteArray().size.toLong())
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun `the app's Welcome intake opens it to MDK's Welcome`() = runTest {
        val envelope = DeviceGroupDelivery.unwrapWelcomeEnvelope(assertIs<GiftWrapEvent>(wrap), NostrSignerInternal(recipient))
        val welcome = assertIs<DeviceGroupDelivery.UnwrappedWelcome.Legacy>(envelope).welcome

        assertEquals(WelcomeEvent.KIND.toLong(), expected.long("rumor_kind"))
        assertEquals(expected.string("rumor_id"), welcome.id)
        assertEquals(expected.string("seal_pubkey"), welcome.pubKey)
        assertEquals(expected.string("key_package_event_id"), welcome.keyPackageEventId())
        assertEquals(
            expected.strings("relays").map { RelayUrlNormalizer.normalize(it) },
            welcome.allRelays(),
        )

        val welcomeBytes = Base64.decode(welcome.welcomeBase64())
        assertEquals(expected.long("welcome_len"), welcomeBytes.size.toLong())
        assertEquals(expected.string("welcome_sha256"), sha256(welcomeBytes).toHexKey())
    }
}
