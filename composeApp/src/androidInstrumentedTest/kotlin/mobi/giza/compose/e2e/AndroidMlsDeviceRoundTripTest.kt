package mobi.giza.compose.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.routingId
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A real MLS create/add/message/decrypt round trip on the device: secp256k1 natives,
 * the marmot engine and the TLS codec all run on the actual phone rather than the host
 * JVM. This is the device actual the desktop harness cannot prove.
 */
@RunWith(AndroidJUnit4::class)
class AndroidMlsDeviceRoundTripTest {

    @Test
    fun createAddSendAndDecryptRoundTrip() = runBlocking {
        val alice = NostrSignerInternal(KeyPair())
        val bob = NostrSignerInternal(KeyPair())
        val bobKeyPackage = CurrentProfileGroupFactory.createKeyPackage(bob)

        val aliceGroup = CurrentProfileGroupFactory.createGroup(
            signer = alice,
            nostrGroupId = RandomInstance.bytes(32),
            relays = listOf("wss://relay.twentyone.ist"),
            profile = GroupProfileV1(name = "android-device", description = ""),
        )
        val added = aliceGroup.addMember(bobKeyPackage.keyPackage.toTlsBytes())
        val bobGroup = MlsGroup.processWelcome(
            checkNotNull(added.welcomeBytes),
            bobKeyPackage,
            MarmotGroupPolicy,
        )

        val ciphertext = encryptChat(aliceGroup, alice, "hello from the android device")
        val decrypted = decryptChat(bobGroup, ciphertext)
        assertEquals("hello from the android device", decrypted)

        // And the other direction, so both sides' key schedules are exercised.
        val reply = encryptChat(bobGroup, bob, "hello back from the android device")
        assertEquals("hello back from the android device", decryptChat(aliceGroup, reply))
    }

    private suspend fun encryptChat(
        group: MlsGroup,
        sender: NostrSignerInternal,
        text: String,
    ): GroupEvent {
        val rumor = RumorAssembler.assembleRumor(
            pubKey = sender.pubKey,
            ev = EventTemplate(
                createdAt = TimeUtils.now(),
                kind = ChatEvent.KIND,
                tags = emptyArray(),
                content = text,
            ),
        )
        val mlsBytes = group.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload())
        val encrypted = GroupEventEncryption.encrypt(mlsBytes, group.exporterSecret())
        return NostrSignerInternal(KeyPair()).sign(GroupEvent.build(encrypted, group.routingId()))
    }

    private fun decryptChat(group: MlsGroup, event: GroupEvent): String {
        val mlsBytes = GroupEventEncryption.decrypt(event.encryptedContent(), group.exporterSecret())
        val decrypted = group.decrypt(mlsBytes)
        return MarmotAppEvent.decodeOrNull(decrypted.content.decodeToString())!!.content
    }
}
