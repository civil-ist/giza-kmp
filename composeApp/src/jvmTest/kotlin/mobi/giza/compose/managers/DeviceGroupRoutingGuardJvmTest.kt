package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseNostrRepository

class DeviceGroupRoutingGuardJvmTest {
    private val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val signer = NostrSignerInternal(KeyPair())

    @AfterTest
    fun close() = db.close()

    @Test
    fun confirmedLinkWrapsRemainHiddenWithoutAnEngine() = runBlocking<Unit> {
        val owner = signer.pubKey
        val groupId = "a".repeat(64)
        DeviceGroupStores(db, owner).trust.save(
            DeviceGroupTrust(
                ownSlot = "b".repeat(64),
                trustedGroupId = "c".repeat(64),
                trustedNostrGroupId = groupId,
            ),
        )
        val hidden = DeviceGroupDelivery.wrapWelcome(
            welcomeBytes = byteArrayOf(1),
            recipientPubKey = owner,
            keyPackageEventId = "d".repeat(64),
            relays = listOf(NormalizedRelayUrl("ws://127.0.0.1:8080")),
            nostrGroupId = groupId,
            signer = signer,
        ).giftWrapEvent
        val ordinary = DeviceGroupDelivery.wrapWelcome(
            welcomeBytes = byteArrayOf(2),
            recipientPubKey = owner,
            keyPackageEventId = "e".repeat(64),
            relays = listOf(NormalizedRelayUrl("ws://127.0.0.1:8080")),
            nostrGroupId = "f".repeat(64),
            signer = signer,
        ).giftWrapEvent

        assertTrue(DeviceGroupRoutingGuard.isHiddenGroup(db, owner, groupId))
        assertFalse(DeviceGroupRoutingGuard.isHiddenGroup(db, owner, "f".repeat(64)))
        assertTrue(DeviceGroupRoutingGuard.isHiddenWrap(db, owner, hidden, signer))
        assertFalse(DeviceGroupRoutingGuard.isHiddenWrap(db, owner, ordinary, signer))
        val pairing = DeviceGroupDelivery.wrapPairing(
            PairingMessage.Request("1".repeat(64), "2".repeat(64), "3".repeat(64), "4".repeat(64)),
            signer,
        )
        assertTrue(DeviceGroupRoutingGuard.isHiddenWrap(db, owner, pairing, signer))
    }

    @Test
    fun missingActiveSignerDoesNotTreatAllWrapsAsHidden() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        db.marmotDeviceGroupStateDao().insertIfAbsent(MarmotDeviceGroupState(owner, "1".repeat(64)))

        val peerKeys = KeyPair()
        val peerSigner = NostrSignerInternal(peerKeys)
        val rumor = RumorAssembler.assembleRumor(
            pubKey = peerSigner.pubKey,
            ev = ChatMessageEvent.build(
                msg = "hello",
                to = listOf(PTag(owner)),
                createdAt = TimeUtils.now(),
            ),
        )
        val seal = SealEvent.create(event = rumor, encryptTo = owner, signer = peerSigner)
        val ordinaryWrap = GiftWrapEvent.create(seal, owner)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // activeIdentity is null -> signerOf(account) == null while hidden state exists
            val repo = DatabaseNostrRepository(db, scope, MutableStateFlow(null))
            repo.saveNostrEvent(
                nostrEvent = NostrEvent(
                    id = ordinaryWrap.id,
                    pubKey = ordinaryWrap.pubKey,
                    kind = ordinaryWrap.kind,
                    tags = ordinaryWrap.tags,
                    content = ordinaryWrap.content,
                    sig = ordinaryWrap.sig,
                    createdAt = Instant.fromEpochSeconds(ordinaryWrap.createdAt),
                ),
                relayURL = "wss://relay.invalid",
                synchronizationRelayURLs = listOf("wss://relay.invalid"),
                level = 0,
                activeKeyPair = account,
            )
            assertNotNull(db.nostrEventDao().getNostrEventById(ordinaryWrap.id))

            val groupId = "a".repeat(64)
            DeviceGroupStores(db, owner).trust.save(
                DeviceGroupTrust(
                    ownSlot = "b".repeat(64),
                    trustedGroupId = "c".repeat(64),
                    trustedNostrGroupId = groupId,
                ),
            )
            val localSigner = NostrSignerInternal(account)
            val pairingWrap = DeviceGroupDelivery.wrapPairing(
                PairingMessage.Request("1".repeat(64), "2".repeat(64), "3".repeat(64), "4".repeat(64)),
                localSigner,
            )
            val hiddenWelcomeWrap = DeviceGroupDelivery.wrapWelcome(
                welcomeBytes = byteArrayOf(9, 9, 9),
                recipientPubKey = owner,
                keyPackageEventId = "d".repeat(64),
                relays = listOf(NormalizedRelayUrl("ws://127.0.0.1:8080")),
                nostrGroupId = groupId,
                signer = localSigner,
            ).giftWrapEvent

            listOf(pairingWrap, hiddenWelcomeWrap).forEach { hiddenWrap ->
                repo.saveNostrEvent(
                    nostrEvent = NostrEvent(
                        id = hiddenWrap.id,
                        pubKey = hiddenWrap.pubKey,
                        kind = hiddenWrap.kind,
                        tags = hiddenWrap.tags,
                        content = hiddenWrap.content,
                        sig = hiddenWrap.sig,
                        createdAt = Instant.fromEpochSeconds(hiddenWrap.createdAt),
                    ),
                    relayURL = "wss://relay.invalid",
                    synchronizationRelayURLs = listOf("wss://relay.invalid"),
                    level = 0,
                    activeKeyPair = account,
                )
                assertNull(db.nostrEventDao().getNostrEventById(hiddenWrap.id))
            }
        } finally {
            scope.cancel()
        }
    }
}
