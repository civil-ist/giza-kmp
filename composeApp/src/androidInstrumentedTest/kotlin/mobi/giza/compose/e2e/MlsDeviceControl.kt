package mobi.giza.compose.e2e

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.routingId

/**
 * In-process control surface over the real MLS runtime for the Android device suite.
 *
 * It exists only in the test APK -- there is no exported component, intent, socket or deep
 * link in the shipped app, so it adds no attack surface. The iOS suite carries the same
 * facade so the two adapters drive identical operations against their platform actuals.
 */
class MlsDeviceControl {

    /** A snapshot of the runtime state a scenario asserts on. */
    data class State(
        val roomId: String,
        val routingId: String,
        val epoch: Long,
        val members: Int,
    )

    private val owner = NostrSignerInternal(KeyPair())
    private val peer = NostrSignerInternal(KeyPair())

    private lateinit var ownerGroup: MlsGroup
    private lateinit var peerGroup: MlsGroup
    private val peerInbox = mutableListOf<String>()

    suspend fun createGroup(name: String) {
        ownerGroup = CurrentProfileGroupFactory.createGroup(
            signer = owner,
            nostrGroupId = RandomInstance.bytes(32),
            relays = listOf("wss://relay.twentyone.ist"),
            profile = GroupProfileV1(name = name, description = ""),
        )
    }

    suspend fun addPeer() {
        val peerKeyPackage = CurrentProfileGroupFactory.createKeyPackage(peer)
        val added = ownerGroup.addMember(peerKeyPackage.keyPackage.toTlsBytes())
        peerGroup = MlsGroup.processWelcome(
            added.welcomeBytes!!,
            peerKeyPackage,
            MarmotGroupPolicy,
        )
    }

    suspend fun sendFromOwner(text: String) {
        peerInbox += decrypt(peerGroup, encrypt(ownerGroup, owner, text))
    }

    suspend fun sendFromPeer(text: String): String = decrypt(ownerGroup, encrypt(peerGroup, peer, text))

    fun peerInbox(): List<String> = peerInbox.toList()

    fun state(): State = State(
        roomId = ownerGroup.roomId().lowercase(),
        routingId = ownerGroup.routingId().lowercase(),
        epoch = ownerGroup.epoch,
        members = ownerGroup.members().size,
    )

    private suspend fun encrypt(group: MlsGroup, sender: NostrSignerInternal, text: String): GroupEvent {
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

    private fun decrypt(group: MlsGroup, event: GroupEvent): String {
        val mlsBytes = GroupEventEncryption.decrypt(event.encryptedContent(), group.exporterSecret())
        val decrypted = group.decrypt(mlsBytes)
        return MarmotAppEvent.decodeOrNull(decrypted.content.decodeToString())!!.content
    }
}
