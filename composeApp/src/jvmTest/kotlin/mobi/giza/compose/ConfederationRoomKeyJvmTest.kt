package mobi.giza.compose

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.crypto.confederation.Confederation
import fr.acinq.bitcoin.crypto.confederation.ConfederationTweak
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The premise of docs/confederation.md's D10: a confederation's room id is derived from its
 * key the way every keyed room's is, and the confederation can sign as that id.
 *
 * It can only if replaying [SharedKeyDerivation.Derived.tweaks] as [ConfederationTweak]s
 * lands on the same key the FROST [fr.acinq.bitcoin.crypto.frost.TweakCache] does. If this
 * test fails, the room-id decision changes before the ceremony can be built.
 */
class ConfederationRoomKeyJvmTest {

    private val dkg = ConfederationFixture.dkg

    /** The confederation key as the 33-byte form [SharedKeyDerivation] walks from: X has even Y. */
    private val thresholdPublicKey = "02" + dkg.keyState.publicKey.value.toHex()

    private val derived = SharedKeyDerivation.derive(thresholdPublicKey)

    private fun sign(message: ByteVector32, tweaks: List<ConfederationTweak>, attempt: Int) =
        Confederation.signLocal(
            dkg.keyState, dkg.shares, ConfederationFixture.hostSecrets, ConfederationFixture.selection,
            tweaks, ConfederationFixture.seed(0x7b, attempt), message, ConfederationFixture.nonces(0x7b + attempt),
        ).right!!

    private val roomTweaks = derived.tweaks.map { ConfederationTweak(it, isXonly = true) }

    @Test
    fun `the room path is three tweaks`() {
        assertEquals(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH.size, derived.tweaks.size)
    }

    @Test
    fun `a confederation signs as its room's id`() {
        val message = ConfederationFixture.seed(0x99, 2)
        val sig = sign(message, roomTweaks, 0)

        assertEquals(SharedKeyDerivation.marmotGroupId(thresholdPublicKey), derived.hex)
        assertTrue(Crypto.verifySignatureSchnorr(message, sig, derived.publicKey))
        assertFalse(Crypto.verifySignatureSchnorr(message, sig, dkg.keyState.publicKey))
    }

    @Test
    fun `an event the confederation signs verifies as its room's own statement`() {
        val roomId = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
        val createdAt = 1_790_000_000L
        val tags = arrayOf(arrayOf("alt", "a confederation's first words"))
        val content = "hello from a group of groups"
        val id = EventHasher.hashId(pubKey = roomId, createdAt = createdAt, kind = 1, tags = tags, content = content)
        val sig = sign(ByteVector32(id.hexToByteArray()), roomTweaks, 1)

        val event = Event(id, roomId, createdAt, 1, tags, content, sig.toHex())

        assertTrue(GroupKeyStateEvent.isSignedByRoom(event, roomId))
    }
}
