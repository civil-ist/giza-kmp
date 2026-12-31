package mobi.giza.compose.managers

import mobi.giza.compose.database.keyPackageSuite
import mobi.giza.compose.database.primarySuite
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages
import com.vitorpamplona.marmot.features.devicePairing.CancelReason
import com.vitorpamplona.marmot.features.devicePairing.MarmotDevicePairingKinds
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip01Core.signers.eventTemplate
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.Rumor
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.IdentityTransitionCoordinator
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.dao.currentProfileKeyPackageEventFor
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.frost.OwnCommitEvent
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupRemoteSignerJvmTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val databases = mutableListOf<GizaDatabase>()
    private val devices = mutableListOf<TestDevice>()
    private val scopes = mutableListOf<CoroutineScope>()

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        for (d in devices) {
            try {
                d.engine.awaitDrained()
            } catch (_: Throwable) {
            }
        }
        for (scope in scopes) {
            scope.cancel()
        }
        for (db in databases) {
            try {
                db.close()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Injectable fake NIP-46 remote [NostrSigner] delegating crypto to an isolated [NostrSignerInternal]
     * while allowing tests to simulate async latency, hanging RPCs, timeouts, offline errors, and
     * explicit user rejections without exposing raw private-key bytes to the device.
     */
    private class FakeRemoteNostrSigner(
        private val delegate: NostrSignerInternal,
    ) : NostrSigner(delegate.pubKey) {
        enum class Op {
            SIGN,
            NIP44_ENCRYPT,
            NIP44_DECRYPT,
        }

        val signCount = AtomicInteger(0)
        val nip44EncryptCount = AtomicInteger(0)
        val nip44DecryptCount = AtomicInteger(0)
        val totalCalls: Int
            get() = signCount.get() + nip44EncryptCount.get() + nip44DecryptCount.get()

        @Volatile
        var delayMs: Long = 0L

        @Volatile
        var beforeCall: (suspend (Op, Int?) -> Unit)? = null

        @Volatile
        var errorProvider: ((Op, Int?) -> Throwable?)? = null

        @Volatile
        var signOverride: (suspend (Long, Int, Array<Array<String>>, String) -> Event?)? = null

        @Volatile
        var nip44DecryptOverride: (suspend (String, HexKey, NostrSignerInternal) -> String?)? = null

        fun resetCounts() {
            signCount.set(0)
            nip44EncryptCount.set(0)
            nip44DecryptCount.set(0)
        }

        fun failAllWith(error: Throwable) {
            errorProvider = { _, _ -> error }
        }

        fun failOnly(op: Op, kind: Int? = null, error: Throwable) {
            errorProvider = { currentOp, currentKind ->
                if (currentOp == op && (kind == null || currentKind == kind)) error else null
            }
        }

        fun recover() {
            errorProvider = null
            beforeCall = null
            signOverride = null
            nip44DecryptOverride = null
            delayMs = 0L
        }

        override fun isWriteable(): Boolean = true
        override fun hasForegroundSupport(): Boolean = true

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T : Event> sign(
            createdAt: Long,
            kind: Int,
            tags: Array<Array<String>>,
            content: String,
        ): T {
            signCount.incrementAndGet()
            beforeCall?.invoke(Op.SIGN, kind)
            if (delayMs > 0L) delay(delayMs)
            errorProvider?.invoke(Op.SIGN, kind)?.let { throw it }
            signOverride?.invoke(createdAt, kind, tags, content)?.let { return it as T }
            return delegate.sign(createdAt, kind, tags, content)
        }

        override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String =
            delegate.nip04Encrypt(plaintext, toPublicKey)

        override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String =
            delegate.nip04Decrypt(ciphertext, fromPublicKey)

        override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String {
            nip44EncryptCount.incrementAndGet()
            beforeCall?.invoke(Op.NIP44_ENCRYPT, null)
            if (delayMs > 0L) delay(delayMs)
            errorProvider?.invoke(Op.NIP44_ENCRYPT, null)?.let { throw it }
            return delegate.nip44Encrypt(plaintext, toPublicKey)
        }

        override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String {
            nip44DecryptCount.incrementAndGet()
            beforeCall?.invoke(Op.NIP44_DECRYPT, null)
            if (delayMs > 0L) delay(delayMs)
            errorProvider?.invoke(Op.NIP44_DECRYPT, null)?.let { throw it }
            nip44DecryptOverride?.invoke(ciphertext, fromPublicKey, delegate)?.let { return it }
            return delegate.nip44Decrypt(ciphertext, fromPublicKey)
        }

        override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent =
            delegate.decryptZapEvent(event)

        override suspend fun deriveKey(nonce: HexKey): HexKey =
            delegate.deriveKey(nonce)

        override suspend fun signPsbt(psbtHex: String): String =
            delegate.signPsbt(psbtHex)
    }

    private inner class TestDevice(
        val accountKeys: KeyPair,
        val isRemoteSigner: Boolean,
        var now: Long = TimeUtils.now(),
        defaultLabel: () -> String = { if (isRemoteSigner) "Amber Phone" else "Local Desktop" },
        existingDb: GizaDatabase? = null,
    ) {
        val db: GizaDatabase = existingDb ?: getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        val owner: HexKey = accountKeys.pubKey.toHexKey()
        val remoteSigner: FakeRemoteNostrSigner? = if (isRemoteSigner) {
            FakeRemoteNostrSigner(NostrSignerInternal(accountKeys))
        } else {
            null
        }
        val signer: NostrSigner = remoteSigner ?: NostrSignerInternal(accountKeys)

        /** Public-only KeyPair when running as NIP-46 remote signer (privKey strictly null). */
        val deviceKeyPair: KeyPair = if (isRemoteSigner) {
            KeyPair(privKey = null, pubKey = accountKeys.pubKey)
        } else {
            accountKeys
        }

        var allowAck = true
        var allowAckFilter: ((Event) -> Boolean)? = null
        private val eventsLock = Any()
        val acked = mutableListOf<Event>()
        val attempts = mutableListOf<Event>()

        fun ackedSlice(fromCursor: Int): List<Event> = synchronized(eventsLock) {
            if (fromCursor >= acked.size) emptyList() else acked.subList(fromCursor, acked.size).toList()
        }

        lateinit var manager: MarmotManager
            private set
        private var selfEngine: MarmotEngine? = null
        private var isEngineActive: () -> Boolean = { selfEngine?.isActive ?: true }
        val stores = DeviceGroupStores(db, owner) { isEngineActive() }
        val messageStore = GizaHistoryMessageStore(db, owner, stores) { now }
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }

        private fun buildEngine(dbInstance: GizaDatabase): MarmotEngine = MarmotEngine(
            database = dbInstance,
            scope = engineScope,
            deviceStores = stores,
            managerFactory = { store, obligations ->
                MarmotManager(
                    signer = signer,
                    store = store,
                    messageStore = messageStore,
                    keyPackageStore = stores.keyPackageRotation,
                    publisher = MarmotPublisher { event, _ ->
                        synchronized(eventsLock) { attempts += event }
                        val shouldAck = allowAckFilter?.invoke(event) ?: allowAck
                        if (!shouldAck) {
                            false
                        } else {
                            synchronized(eventsLock) { acked += event }
                            true
                        }
                    },
                    publishObligationStore = obligations,
                    deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                ).also { manager = it }
            },
        ).also { selfEngine = it }

        val engine: MarmotEngine = run {
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = stores,
                factory = { dbInstance -> buildEngine(dbInstance) },
            )
            db.marmotEngine
        }

        val router = DeviceGroupRouter(engine, db, engine.manager!!.publisher, stores, defaultLabel) { now }
        val groups get() = manager.deviceGroups!!
        val marmotRepo = DatabaseMarmotRepository(
            db,
            engineScope,
            keyPackageClientName = TestHost.keyPackageClientName,
        )

        init {
            devices += this
        }
    }

    private fun newPrefs(name: String): Pair<UserPrefs, InternalPrefs> {
        val dir = tempFolder.newFolder("prefs-$name")
        val u = PreferenceDataStoreFactory.createWithPath { dir.resolve("user.preferences_pb").path.toPath() }
        val i = PreferenceDataStoreFactory.createWithPath { dir.resolve("internal.preferences_pb").path.toPath() }
        return UserPrefs(u) to InternalPrefs(i)
    }

    private suspend fun recordPublishedKeyPackage(target: TestDevice, event: KeyPackageEvent) {
        MarmotStandIn.seedProfile(target.db, target.owner, "Owner")
        target.db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id,
                pubKey = event.pubKey,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                sig = event.sig,
                createdAt = Instant.fromEpochSeconds(event.createdAt),
            ),
        )
        val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(event.content)).toTlsBytes()
        target.db.marmotKeyPackageDao().upsert(
            MarmotKeyPackage(
                id = event.id,
                publicKey = event.pubKey,
                tlsEncodedMarmotKeyPackage = kpBytes,
                profile = MarmotProfile.CURRENT.wireName,
            ),
        )
    }

    private suspend fun pairDevicesOverSas(a: TestDevice, b: TestDevice, label: String = "Linked Device") {
        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        assertTrue(a.router.confirmExistingDevice(sessionId, label))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(a.router.state.value.isLinked)
        assertTrue(b.router.state.value.isLinked)
    }

    private suspend fun drainDeviceGroupEventsBetween(from: TestDevice, fromCursor: Int, to: TestDevice): Int {
        val slice = from.ackedSlice(fromCursor)
        val dgId = to.groups.deviceGroupNostrId()
        for (ev in slice.filterIsInstance<GroupEvent>()) {
            if (dgId != null && ev.groupId()?.equals(dgId, ignoreCase = true) == true) {
                to.router.onGroupEvent(ev)
            }
        }
        return fromCursor + slice.size
    }

    private suspend fun seedPeerProfileAndCurrentKeyPackage(
        targetDb: GizaDatabase,
        peerKeys: KeyPair,
        name: String = "Peer",
    ): MarmotKeyPackage {
        val peerHex = peerKeys.pubKey.toHexKey()
        val profileEventId = peerHex.take(32).padEnd(64, 'd')
        targetDb.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = peerHex,
                kind = 0,
                tags = emptyArray(),
                content = """{"name":"$name"}""",
                sig = "0".repeat(128),
            ),
        )
        targetDb.profileDao().upsert(
            Profile(publicKey = peerHex, displayName = name, userName = name, nostrEventId = profileEventId),
        )
        val (kpEvent, _) = currentProfileKeyPackageEventFor(peerKeys)
        targetDb.nostrEventDao().upsert(
            NostrEvent(
                id = kpEvent.id,
                pubKey = kpEvent.pubKey,
                kind = kpEvent.kind,
                tags = kpEvent.tags,
                content = kpEvent.content,
                sig = kpEvent.sig,
                createdAt = Instant.fromEpochSeconds(kpEvent.createdAt),
            ),
        )
        val raw = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
        val kpRow = MarmotKeyPackage(
            id = kpEvent.id,
            publicKey = peerHex,
            tlsEncodedMarmotKeyPackage = raw,
            profile = MarmotProfile.CURRENT.wireName,
        )
        targetDb.marmotKeyPackageDao().upsert(kpRow)
        return kpRow
    }

    /**
     * Invites [device] (including NIP-46 remote-signer devices with `deviceKeyPair.privKey == null`)
     * into a governed `AccountDevicesV1` room founded by [dana], exercising the full async
     * `NostrSigner` KeyPackage publish and remote-signer Welcome pre-open pipeline.
     */
    private suspend fun createGovernedRoomForRemoteOrLocalDevice(
        device: TestDevice,
        dana: MarmotStandIn,
        roomKey: KeyPair = KeyPair(),
    ): Pair<HexKey, HexKey> {
        val roomId = roomKey.pubKey.toHexKey()
        MarmotStandIn.seedProfile(device.db, device.owner, "Owner")
        MarmotStandIn.seedProfile(device.db, dana.hex, "Dana")

        val keyed = MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId)
        val routingId = dana.createGroup("keyed", GovernanceMarker.describe(keyed, minimumAdmins = 1))
        dana.commitLocally(routingId) {
            val activation = dana.manager.stageRequireAccountDevices(routingId)
            dana.manager.installState(routingId, activation.pendingState)
            activation.result
        }

        // Publish current-profile KeyPackage via the device's NostrSigner (never touching raw nsec).
        device.marmotRepo.publishMarmotKeyPackageBundle(device.signer, setOf(MarmotProfile.CURRENT))
        val unsigned = device.db.unsignedNostrEventDao().getAllUnprocessedUnsignedNostrEvents()
            .last { it.kind == KeyPackageEvent.KIND && it.pubKey == device.owner && it.keyPackageSuite() == com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite.DEFAULT.id }
        val signedKp: KeyPackageEvent = device.signer.sign(
            createdAt = unsigned.createdAt.epochSeconds,
            kind = unsigned.kind,
            tags = unsigned.tags,
            content = unsigned.content,
        )
        val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(signedKp.content)).toTlsBytes()
        val staged = dana.manager.stageAddMember(routingId, kpBytes)
        dana.manager.installState(routingId, staged.pendingState)
        val welcomeBytes = checkNotNull(staged.result.welcomeBytes)
        val welcomeDelivery = DeviceGroupDelivery.wrapWelcome(
            welcomeBytes = welcomeBytes,
            recipientPubKey = device.owner,
            keyPackageEventId = signedKp.id,
            relays = Relays.DefaultDMRelayList,
            nostrGroupId = routingId,
            signer = NostrSignerInternal(dana.keyPair),
        )
        val wrap = welcomeDelivery.giftWrapEvent
        val identityFlow = MutableStateFlow<Identity?>(
            if (device.isRemoteSigner) {
                val (uPrefs, iPrefs) = newPrefs("gov-${device.owner.take(6)}")
                val priv = PrivateKey(ByteVector32(checkNotNull(KeyPair().privKey)))
                Identity.remoteSigner(
                    id = priv.publicKey().xOnly().toWalletId(),
                    config = RemoteSignerConfig(
                        userPublicKey = device.owner,
                        remoteSignerPublicKey = device.owner,
                        relays = listOf("wss://relay.invalid"),
                        clientPrivateKey = priv,
                        hostKeySeed = ByteArray(32) { 7 },
                    ),
                    signer = device.signer,
                    userPrefs = uPrefs,
                    internalPrefs = iPrefs,
                )
            } else {
                val (uPrefs, iPrefs) = newPrefs("gov-local-${device.owner.take(6)}")
                val priv = PrivateKey(ByteVector32(checkNotNull(device.accountKeys.privKey)))
                Identity.signing(
                    id = priv.publicKey().xOnly().toWalletId(),
                    kind = IdentityKind.NostrSecret,
                    nostrPrivateKey = priv,
                    userPrefs = uPrefs,
                    internalPrefs = iPrefs,
                )
            },
        )
        val nostrRepo = DatabaseNostrRepository(
            database = device.db,
            scope = device.engineScope,
            activeIdentity = identityFlow,
        )
        nostrRepo.saveNostrEvent(
            nostrEvent = NostrEvent(
                id = wrap.id,
                pubKey = wrap.pubKey,
                kind = wrap.kind,
                tags = wrap.tags,
                content = wrap.content,
                sig = wrap.sig,
                createdAt = Instant.fromEpochSeconds(wrap.createdAt),
            ),
            relayURL = Relays.DefaultDMRelayList.first().url,
            synchronizationRelayURLs = Relays.DefaultDMRelayList.map { it.url },
            level = 0,
            activeKeyPair = device.deviceKeyPair,
        )

        val live = assertNotNull(device.engine.groupFor(routingId))
        assertTrue(GovernanceGate.isGoverned(live))
        assertTrue(AccountDevicesV1.isRequired(live.view().extensions))
        return roomId to routingId
    }

    private suspend fun seedWireMessage(
        device: TestDevice,
        chatRoomId: HexKey,
        routingId: HexKey,
        content: String,
        createdAt: Long,
    ) {
        val rumor = RumorAssembler.assembleRumor<Event>(
            device.owner,
            eventTemplate<Event>(ChatEvent.KIND, content, createdAt) {},
        )
        val epoch = device.engine.groupFor(routingId)!!.epoch
        val outerId = EventHasher.hashId(
            device.owner,
            createdAt,
            GroupEvent.KIND,
            arrayOf(arrayOf("h", routingId)),
            rumor.id,
        )
        device.db.nostrEventDao().upsert(
            NostrEvent(
                id = outerId,
                pubKey = device.owner,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", routingId)),
                content = "enc",
                sig = "0".repeat(128),
                createdAt = Instant.fromEpochSeconds(createdAt),
            ),
        )
        device.db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = outerId,
                userPublicKey = device.owner,
                publicKey = device.owner,
                encryptedContent = "enc",
                chatRoomId = chatRoomId,
                createdAt = Instant.fromEpochSeconds(createdAt),
                expiresAt = null,
                signature = "0".repeat(128),
            ),
        )
        device.db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = rumor.id,
                publicKey = rumor.pubKey,
                chatRoomId = chatRoomId,
                kind = rumor.kind,
                tags = rumor.tags,
                content = rumor.content,
                marmotGroupEventId = outerId,
                directMessageRecipientPublicKey = null,
                createdAt = Instant.fromEpochSeconds(createdAt),
                deletedAt = null,
            ),
        )
        device.db.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = device.owner,
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = outerId,
                marmotInnerEventId = rumor.id,
                chatRoomId = chatRoomId,
                content = content,
                messageType = ChatMessage.TYPE_MESSAGE,
                expiresAt = null,
                createdAt = Instant.fromEpochSeconds(createdAt),
                deletedAt = null,
            ),
        )
        device.stores.recordHistoryEventMeta(
            nostrGroupId = routingId,
            eventId = rumor.id,
            epoch = epoch,
            expiresAt = null,
        )
    }

    @Test
    fun remoteSignerOptInPreservesPerDeviceHostKeySeedAndRejectsReadOnlyProfile() {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        val account = KeyPair()
        val pubHex = account.pubKey.toHexKey()
        val clientPriv = PrivateKey(ByteVector32(checkNotNull(KeyPair().privKey)))
        val hostSeed = ByteArray(32) { (it + 11).toByte() }
        val (u1, i1) = newPrefs("remote-optin")
        val (u2, i2) = newPrefs("readonly-optin")

        val fakeSigner = FakeRemoteNostrSigner(NostrSignerInternal(account))
        val remoteIdentity = Identity.remoteSigner(
            id = PrivateKey(ByteVector32(checkNotNull(account.privKey))).publicKey().xOnly().toWalletId(),
            config = RemoteSignerConfig(
                userPublicKey = pubHex,
                remoteSignerPublicKey = pubHex,
                relays = listOf("wss://relay.invalid"),
                clientPrivateKey = clientPriv,
                hostKeySeed = hostSeed,
            ),
            signer = fakeSigner,
            userPrefs = u1,
            internalPrefs = i1,
        )
        val readOnlyIdentity = Identity.readOnly(
            id = remoteIdentity.id,
            nostrPublicKey = pubHex,
            userPrefs = u2,
            internalPrefs = i2,
        )

        assertTrue(remoteIdentity.supportsDeviceGroups)
        assertFalse(remoteIdentity.hasLocalSecret)
        assertNull(remoteIdentity.nostrPrivateKey)
        assertNull(remoteIdentity.toKeyPair().privKey)
        assertTrue(hostSeed.contentEquals(remoteIdentity.hostKeySeed))
        assertFalse(readOnlyIdentity.supportsDeviceGroups)

        val activeIdentity = MutableStateFlow<Identity?>(null)
        val persistedOptIns = linkedSetOf<String>()
        val coordinator = IdentityTransitionCoordinator(
            activeIdentity = activeIdentity,
            databaseProvider = { db },
            loadInitialOptIns = { persistedOptIns.toSet() },
            persistOptIn = { pk, enabled -> if (enabled) persistedOptIns += pk else persistedOptIns -= pk },
            engineFactory = { owner, identity, database ->
                val stores = DeviceGroupStores(database, owner) { true }
                val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
                MarmotEngine(
                    database = database,
                    scope = engineScope,
                    deviceStores = stores,
                    managerFactory = { store, obligations ->
                        MarmotManager(
                            signer = checkNotNull(identity.signer),
                            store = store,
                            messageStore = null,
                            keyPackageStore = stores.keyPackageRotation,
                            publisher = MarmotPublisher { _, _ -> true },
                            publishObligationStore = obligations,
                            deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                        )
                    },
                )
            },
        )

        // Read-only NostrPublic identity is strictly rejected on opt-in and never gets a router.
        coordinator.transitionActiveIdentity(readOnlyIdentity)
        assertFailsWith<IllegalStateException> {
            coordinator.setDeviceGroupOptIn(pubHex, enabled = true)
        }
        assertNull(coordinator.activeDeviceGroupRouter.value)

        // Switching to RemoteSigner allows opt-in and activates DeviceGroupRouter using remoteSigner.
        coordinator.transitionActiveIdentity(remoteIdentity)
        coordinator.setDeviceGroupOptIn(pubHex, enabled = true)
        val router = assertNotNull(coordinator.activeDeviceGroupRouter.value)
        assertEquals(pubHex, router.state.value.ownerPublicKey)

        // Switching back to read-only retires the device-group router even though pubHex is opted in.
        coordinator.transitionActiveIdentity(readOnlyIdentity)
        assertNull(coordinator.activeDeviceGroupRouter.value)
    }

    @Test
    fun nip46ProfilePairsWithLocalNsecAndSecondNip46DeviceAndSyncsUngovernedAndGovernedRoomsAndChat() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val dana = MarmotStandIn()

        // Device A: NIP-46 remote signer (privKey == null), with async latency.
        // Device B: Local nsec device.
        // Device C: Second NIP-46 remote signer (privKey == null), with async latency.
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber Phone A" })
        val b = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local Desktop B" })
        val c = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Regent Laptop C" })
        a.remoteSigner!!.delayMs = 5L
        c.remoteSigner!!.delayMs = 5L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        c.engine.ensureRestored()

        assertNull(a.deviceKeyPair.privKey)
        assertNull(c.deviceKeyPair.privKey)

        // 1. Pair NIP-46 Device A with local-nsec Device B, then add second NIP-46 Device C.
        pairDevicesOverSas(a, b, label = "Local Desktop B")
        assertTrue(a.remoteSigner.signCount.get() > 0, "Expected remote signer A to sign leaf proof & seals")
        assertTrue(a.remoteSigner.nip44DecryptCount.get() > 0, "Expected remote signer A to decrypt pairing wraps")

        val aCursorBeforeC = a.acked.size
        pairDevicesOverSas(a, c, label = "Regent Laptop C")
        // Forward C's Add commit + first commit in device group to B so all 3 devices share the roster.
        drainDeviceGroupEventsBetween(a, aCursorBeforeC, b)
        val cFirstCommit = c.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(b.router.onGroupEvent(cFirstCommit))
        assertEquals(2, a.router.state.value.otherDevices.size)
        assertEquals(2, c.router.state.value.otherDevices.size)

        // Capture cursors BEFORE creating rooms so background room-sync pumps can never skip an emitted event.
        var aCursor = a.acked.size
        var bCursor = b.acked.size
        var cCursor = c.acked.size

        // 2. Create an ungoverned AccountDevicesV1 room on NIP-46 Device A (privKey == null!).
        MarmotStandIn.seedProfile(a.db, a.owner, "Owner")
        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "Peer")
        val ungovernedRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "NIP-46 Ungoverned Room",
            creator = a.deviceKeyPair,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
            signer = a.signer,
        )
        val ungovernedRoutingId = a.db.marmotRoutingDao().findByChatRoomId(ungovernedRoomId).single().routingId
        assertTrue(AccountDevicesV1.isRequired(a.engine.groupFor(ungovernedRoutingId)!!.view().extensions))
        seedWireMessage(a, ungovernedRoomId, ungovernedRoutingId, "Pre-link NIP-46 ungoverned message", a.now - 10)

        // 3. Join a governed (AccountDevicesV1) room on NIP-46 Device A via remote-signer KeyPackage + Welcome.
        val (govRoomId, govRoutingId) = createGovernedRoomForRemoteOrLocalDevice(a, dana)
        seedWireMessage(a, govRoomId, govRoutingId, "Pre-link NIP-46 governed message", a.now - 8)

        // 4. Drive multi-device room sync across A (NIP-46), B (local), and C (NIP-46).
        // Always consume monotonically from aCursor/bCursor/cCursor so background pumps never hide events.
        val dgId = a.groups.deviceGroupNostrId()!!

        suspend fun drainAEvents() {
            val slice = a.ackedSlice(aCursor)
            aCursor += slice.size
            val eventsFromA = slice.filterIsInstance<GroupEvent>()
            for (ev in eventsFromA) {
                val gid = ev.groupId() ?: continue
                if (gid.equals(govRoutingId, ignoreCase = true)) {
                    val epochBefore = dana.manager.getGroup(govRoutingId)!!.epoch
                    val appMsg = dana.inbound.processGroupEvent(ev) as GroupEventResult.ApplicationMessage
                    val innerEnvelope = assertNotNull(appMsg.innerEvent)
                    assertEquals(OwnCommitEvent.KIND, innerEnvelope.kind)
                    val admitted = GovernanceGate.admit(dana.manager.getGroup(govRoutingId)!!, govRoomId, innerEnvelope).getOrThrow()
                    dana.inbound.processGroupEvent(admitted)
                    assertEquals(epochBefore + 1, dana.manager.getGroup(govRoutingId)!!.epoch)
                }
            }
            for (ev in eventsFromA) {
                val gid = ev.groupId() ?: continue
                if (gid.equals(dgId, ignoreCase = true)) {
                    b.router.onGroupEvent(ev)
                    c.router.onGroupEvent(ev)
                }
            }
            for (ev in eventsFromA) {
                val gid = ev.groupId() ?: continue
                when {
                    gid.equals(ungovernedRoutingId, ignoreCase = true) -> {
                        for (sibling in listOf(b, c)) {
                            if (sibling.engine.groupManager.getGroup(ungovernedRoutingId) != null) {
                                sibling.engine.processGroupEvent(ev)
                            }
                        }
                    }
                    gid.equals(govRoutingId, ignoreCase = true) -> {
                        for (sibling in listOf(b, c)) {
                            val group = sibling.engine.groupManager.getGroup(govRoutingId) ?: continue
                            val app = sibling.engine.processGroupEvent(ev) as? GroupEventResult.ApplicationMessage
                            val inner = app?.innerEvent
                            if (inner?.kind == OwnCommitEvent.KIND) {
                                val admitted = GovernanceGate.admit(group, govRoomId, inner).getOrNull()
                                if (admitted != null) {
                                    sibling.engine.processGroupEvent(admitted)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Round 1: A requests KPs, sends inventory, and retags own leaf; B and C respond with 0x8009 private KPs.
        a.router.syncRooms()
        drainAEvents()
        b.router.syncRooms()
        c.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)
        cCursor = drainDeviceGroupEventsBetween(c, cCursor, a)

        // Rounds 2..5: A admits both siblings (B and C) to both ungoverned & governed rooms and delivers history.
        repeat(4) {
            a.now += 1
            a.router.syncRooms()
            a.router.syncHistory()
            drainAEvents()
            b.router.syncHistory()
            c.router.syncHistory()
            bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)
            cCursor = drainDeviceGroupEventsBetween(c, cCursor, a)
        }

        // Verify both B (local) and C (second NIP-46) joined BOTH rooms & imported history.
        for (sibling in listOf(b, c)) {
            assertTrue(assertNotNull(sibling.engine.groupManager.getGroup(ungovernedRoutingId)).isLocalMember())
            assertTrue(assertNotNull(sibling.engine.groupManager.getGroup(govRoutingId)).isLocalMember())
            val ungovRoom = sibling.db.chatRoomDao().getChatRoomListByUserPublicKey(sibling.owner)
                .single { it.routingId.equals(ungovernedRoutingId, ignoreCase = true) }
            val govRoom = sibling.db.chatRoomDao().getChatRoomListByUserPublicKey(sibling.owner)
                .single { it.routingId.equals(govRoutingId, ignoreCase = true) }
            assertTrue(
                sibling.db.chatMessageDao().getChatMessagesByChatRoomId(ungovRoom.chatRoom.id)
                    .any { it.chatMessage.content == "Pre-link NIP-46 ungoverned message" },
            )
            assertTrue(
                sibling.db.chatMessageDao().getChatMessagesByChatRoomId(govRoom.chatRoom.id)
                    .any { it.chatMessage.content == "Pre-link NIP-46 governed message" },
            )
        }

        // 5. Verify live chat messages decrypt on A (NIP-46), B (local), and C (NIP-46) in the governed room.
        val liveRumor = RumorAssembler.assembleRumor<Event>(
            dana.hex,
            eventTemplate<Event>(ChatEvent.KIND, "Hello NIP-46 multi-device governed chat!", a.now + 5) {},
        )
        val liveEvent = dana.outbound.buildGroupEvent(govRoutingId, liveRumor).signedEvent
        for (dev in listOf(a, b, c)) {
            val res = dev.engine.inbound.processGroupEvent(liveEvent) as GroupEventResult.ApplicationMessage
            assertEquals("Hello NIP-46 multi-device governed chat!", assertNotNull(res.innerEvent).content)
        }
    }

    @Test
    fun remoteSignerTimeoutAndRejectionDuringPairingWrapRetainsWorkWithBackoffAndRecovers() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Regent B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        // Use tight test timeouts & deterministic backoff windows.
        a.router.signerInteractiveTimeoutMs = 80L
        a.router.signerBackgroundTimeoutMs = 80L
        a.router.signerRetryInitialBackoffSecs = 10L
        a.router.signerRejectionCooldownSecs = 30L
        b.router.signerInteractiveTimeoutMs = 80L
        b.router.signerBackgroundTimeoutMs = 80L
        b.router.signerRetryInitialBackoffSecs = 10L
        b.router.signerRejectionCooldownSecs = 30L

        // 1. startPairing() timeout (hanging signer) converts cleanly to TimedOutException & keeps state Idle.
        b.remoteSigner!!.beforeCall = { _, _ -> delay(500L) }
        assertFailsWith<SignerExceptions.TimedOutException> { b.router.startPairing() }
        assertEquals(NewDevicePairingPhase.Idle, b.router.state.value.newDevicePairing)
        assertNull(b.groups.deviceGroupNostrId())

        // 2. startPairing() user rejection fails closed cleanly & keeps state Idle.
        b.remoteSigner.recover()
        b.remoteSigner.failAllWith(SignerExceptions.ManuallyUnauthorizedException("User rejected"))
        assertFailsWith<SignerExceptions.ManuallyUnauthorizedException> { b.router.startPairing() }
        assertEquals(NewDevicePairingPhase.Idle, b.router.state.value.newDevicePairing)

        // Recover B -> startPairing() succeeds cleanly.
        b.remoteSigner.recover()
        val sessionId = b.router.startPairing()
        val kpEvent = b.acked.filterIsInstance<KeyPackageEvent>().last()
        recordPublishedKeyPackage(a, kpEvent)
        val requestWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // 3. On A, REQUEST decrypts fine, then ANSWER wrap is rejected by user -> retained with cooldown!
        a.remoteSigner!!.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = SealEvent.KIND,
            error = SignerExceptions.ManuallyUnauthorizedException("Rejected seal"),
        )
        assertTrue(a.router.onGiftWrap(requestWrap))
        assertEquals(RemoteSignerFailureKind.REJECTED, a.router.lastSignerFailureKindForTest)
        assertTrue(a.acked.none { it is GiftWrapEvent }, "Rejected ANSWER must not have been published")

        // Immediate tick during rejection cooldown must NOT spam the remote signer.
        val callsDuringCooldownBefore = a.remoteSigner.totalCalls
        a.now += 5L
        a.router.tick()
        assertEquals(callsDuringCooldownBefore, a.remoteSigner.totalCalls, "tick() during rejection cooldown must not call signer")

        // Advance clock past rejection cooldown & recover A -> tick() wraps & publishes the retained ANSWER!
        a.remoteSigner.recover()
        a.now += 35L
        a.router.tick()
        val answerWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // Deliver ANSWER to B -> B sends REVEAL -> A receives REVEAL.
        assertTrue(b.router.onGiftWrap(answerWrap))
        val revealWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(a.router.onGiftWrap(revealWrap))

        // 4. Existing confirm -> B receives -> B's CONFIRM_NEW wrap times out, retains message, recovers on retry.
        assertTrue(a.router.confirmExistingDevice(sessionId, "Regent B"))
        val confirmExistingWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(confirmExistingWrap))

        b.remoteSigner.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = SealEvent.KIND,
            error = SignerExceptions.TimedOutException("Bunker offline"),
        )
        assertFailsWith<SignerExceptions.TimedOutException> { b.router.confirmNewDevice() }
        val waitingPhase = b.router.state.value.newDevicePairing as NewDevicePairingPhase.WaitingForWelcome
        assertTrue(waitingPhase.confirmPendingAck, "Failed CONFIRM_NEW wrap must stay marked pending")

        b.remoteSigner.recover()
        assertTrue(b.router.confirmNewDevice())
        val confirmNewWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // 5. On A, CONFIRM_NEW triggers approve() -> Welcome wrap is rejected -> Add commit MUST NOT apply!
        val ackedWrapsBeforeApprove = a.acked.count { it is GiftWrapEvent }
        a.remoteSigner.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = SealEvent.KIND,
            error = SignerExceptions.ManuallyUnauthorizedException("Rejected welcome seal"),
        )
        assertTrue(a.router.onGiftWrap(confirmNewWrap))
        val stagedGroupId = assertNotNull(a.groups.deviceGroupNostrId())
        assertEquals(0L, a.manager.groupManager.getGroup(stagedGroupId)?.epoch, "Failed Welcome wrap must NOT advance MLS epoch")
        assertEquals(1, a.groups.roster()?.devices?.size, "Failed Welcome wrap must NOT add the new device to roster")
        assertTrue(a.router.state.value.otherDevices.isEmpty(), "Failed Welcome wrap must NOT expose new device in UI roster")
        assertFalse(
            a.router.state.value.incomingRequests.single().state is IncomingLinkRequestState.WaitingForFirstCommit,
            "Failed Welcome wrap must NOT advance prompt to WaitingForFirstCommit",
        )
        assertEquals(ackedWrapsBeforeApprove, a.acked.count { it is GiftWrapEvent }, "Failed Welcome wrap must not publish")

        // Immediate tick during cooldown must NOT spam signer.
        val approveCallsBefore = a.remoteSigner.totalCalls
        a.now += 5L
        a.router.tick()
        assertEquals(approveCallsBefore, a.remoteSigner.totalCalls, "approve retry must respect rejection cooldown")
        assertEquals(0L, a.manager.groupManager.getGroup(stagedGroupId)?.epoch)
        assertEquals(1, a.groups.roster()?.devices?.size)

        // Advance past cooldown + recover signer -> tick() applies staged commit & publishes Welcome!
        a.remoteSigner.recover()
        a.now += 35L
        a.router.tick()
        val groupId = assertNotNull(a.groups.deviceGroupNostrId())
        assertEquals(1L, a.manager.groupManager.getGroup(groupId)?.epoch)
        assertEquals(2, a.groups.roster()?.devices?.size)
        assertTrue(a.router.state.value.incomingRequests.single().state is IncomingLinkRequestState.WaitingForFirstCommit)
        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // Deliver Welcome to B -> first commit -> A processes -> both linked!
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        assertEquals(groupId, b.groups.deviceGroupNostrId())
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(a.router.state.value.isLinked)
        assertTrue(b.router.state.value.isLinked)
    }

    @Test
    fun remoteSignerFailureDuringWelcomeUnwrapDefersWithoutDroppingAndRecoversWithBackoff() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        b.router.signerBackgroundTimeoutMs = 80L
        b.router.signerRetryInitialBackoffSecs = 10L
        b.router.signerRejectionCooldownSecs = 30L

        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId, "Amber B"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // 1. Live onGiftWrapOutcome while B's signer times out -> MUST return DEFER_RETRY (never NOT_HIDDEN).
        b.remoteSigner!!.failAllWith(SignerExceptions.TimedOutException("Signer offline"))
        assertEquals(DeviceGroupRouteOutcome.DEFER_RETRY, b.router.onGiftWrapOutcome(welcomeWrap))
        assertNull(b.groups.deviceGroupNostrId(), "MLS state must remain untouched on unwrap timeout")
        assertNotNull(b.groups.trust().pendingLink, "pendingLink must stay intact")

        // Immediate retry during backoff returns DEFER_RETRY without calling the remote signer.
        val callsAfterFirstFail = b.remoteSigner.totalCalls
        b.now += 2L
        assertEquals(DeviceGroupRouteOutcome.DEFER_RETRY, b.router.onGiftWrapOutcome(welcomeWrap))
        assertEquals(callsAfterFirstFail, b.remoteSigner.totalCalls, "Backoff must suppress immediate unwrap retry")

        // 2. Also verify durably retained PendingInboundLinkWelcome survives user rejection on flush/tick!
        val pendingLink = assertNotNull(b.groups.trust().pendingLink)
        b.stores.savePendingInboundLinkWelcome(
            PendingInboundLinkWelcome(
                eventId = welcomeWrap.id,
                keyPackageRef = pendingLink.link.keyPackageRef,
                expiresAt = pendingLink.waitUntil,
                eventJson = welcomeWrap.toJson(),
            ),
        )
        b.now += 15L // past first timeout backoff
        b.remoteSigner.failAllWith(SignerExceptions.ManuallyUnauthorizedException("User tapped reject"))
        b.router.flushPendingInboundLinkWelcomes()
        assertEquals(
            1,
            b.stores.loadPendingInboundLinkWelcomes().size,
            "Rejected Welcome unwrap MUST retain PendingInboundLinkWelcome instead of deleting it",
        )
        assertNull(b.groups.deviceGroupNostrId())

        // Immediate tick during rejection cooldown must NOT call signer again.
        val callsAfterReject = b.remoteSigner.totalCalls
        b.now += 5L
        b.router.tick()
        assertEquals(callsAfterReject, b.remoteSigner.totalCalls, "Rejection cooldown must prevent popup spam")
        assertEquals(1, b.stores.loadPendingInboundLinkWelcomes().size)

        // Advance past cooldown & recover signer -> flush/tick unwraps, joins, and clears pending row!
        b.remoteSigner.recover()
        b.now += 35L
        b.router.tick()
        assertEquals(a.groups.deviceGroupNostrId(), b.groups.deviceGroupNostrId())
        assertTrue(b.stores.loadPendingInboundLinkWelcomes().isEmpty())
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(b.router.state.value.isLinked)
    }

    @Test
    fun remoteSignerFailureDuringSiblingKeyPackageIssuanceLeavesMlsStateIntactAndRecoversWithBackoff() = runBlocking<Unit> {
        val account = KeyPair()
        val dana = MarmotStandIn()
        val a = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        b.router.signerBackgroundTimeoutMs = 80L
        b.router.signerRetryInitialBackoffSecs = 10L
        b.router.signerRejectionCooldownSecs = 30L

        pairDevicesOverSas(a, b, label = "Amber B")
        val (govRoomId, govRoutingId) = createGovernedRoomForRemoteOrLocalDevice(a, dana)

        var aCursor = a.acked.size
        // A requests private KeyPackages from B (kind:462) and retags own leaf.
        a.router.syncRooms()
        a.ackedSlice(aCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(govRoutingId, ignoreCase = true) == true }
            .forEach { retagCarrier ->
                val msg = dana.inbound.processGroupEvent(retagCarrier) as GroupEventResult.ApplicationMessage
                val inner = assertNotNull(msg.innerEvent)
                val innerCommit = GovernanceGate.admit(dana.manager.getGroup(govRoutingId)!!, govRoomId, inner).getOrThrow()
                dana.inbound.processGroupEvent(innerCommit)
            }

        // B's remote signer rejects kind:450 leaf proof signing when A's PRIVATE_KEY_PACKAGE_REQUEST arrives!
        val bDgId = assertNotNull(b.groups.deviceGroupNostrId())
        val bEpochBefore = b.engine.groupManager.getGroup(bDgId)!!.epoch
        val bIssuedBefore = b.stores.privateKeyPackages.load()?.issued.orEmpty().size
        b.remoteSigner!!.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = 450,
            error = SignerExceptions.ManuallyUnauthorizedException("Rejected 0x8009 proof"),
        )
        aCursor = drainDeviceGroupEventsBetween(a, aCursor, b)

        // Verify MLS epoch & PrivateKeyPackages are intact, continuation is retained, and no KeyPackage handoff was sent.
        assertEquals(bEpochBefore, b.engine.groupManager.getGroup(bDgId)!!.epoch)
        assertEquals(bIssuedBefore, b.stores.privateKeyPackages.load()?.issued.orEmpty().size)
        assertTrue(
            b.stores.loadPendingAppEvents().isNotEmpty(),
            "Failed PRIVATE_KEY_PACKAGE_REQUEST must stay retained in PendingAppEvents",
        )

        // Immediate tick & syncRooms during rejection cooldown must NOT spam B's remote signer.
        val callsDuringCooldown = b.remoteSigner.totalCalls
        b.now += 5L
        b.router.tick()
        b.router.syncRooms()
        assertEquals(callsDuringCooldown, b.remoteSigner.totalCalls, "Backoff must suppress repeated kind:450 prompts")

        // Advance past cooldown & recover B's signer -> B issues private KeyPackages -> A adds B to governed room!
        val bCursorBeforeRecover = b.acked.size
        b.remoteSigner.recover()
        b.now += 35L
        b.router.tick()
        b.router.syncRooms()
        assertTrue(b.stores.loadPendingAppEvents().isEmpty(), "Pending KP request should drain once signer recovers")
        assertTrue(b.stores.privateKeyPackages.load()?.issued.orEmpty().isNotEmpty())

        drainDeviceGroupEventsBetween(b, bCursorBeforeRecover, a)
        a.now += 1L
        val aBeforeAdd = a.acked.size
        a.router.syncRooms()
        a.ackedSlice(aBeforeAdd).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(govRoutingId, ignoreCase = true) == true }
            .forEach { carrier ->
                val appMsg = dana.inbound.processGroupEvent(carrier) as GroupEventResult.ApplicationMessage
                val inner = assertNotNull(appMsg.innerEvent)
                assertEquals(OwnCommitEvent.KIND, inner.kind)
                val admitted = GovernanceGate.admit(dana.manager.getGroup(govRoutingId)!!, govRoomId, inner).getOrThrow()
                dana.inbound.processGroupEvent(admitted)
            }
        drainDeviceGroupEventsBetween(a, aBeforeAdd, b)
        b.router.syncRooms()

        val bGroup = assertNotNull(b.engine.groupManager.getGroup(govRoutingId))
        assertTrue(bGroup.isLocalMember())
    }

    @Test
    fun routerMutexIsNotHeldDuringSlowRemoteSignerCallsAndSinglePassUnwrapAvoidsDuplicateRpcs() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Slow Amber" })
        b.engine.ensureRestored()
        b.router.signerInteractiveTimeoutMs = 5_000L
        b.router.signerBackgroundTimeoutMs = 5_000L

        // 1. Block remote signer inside startPairing(); concurrent refresh() MUST NOT deadlock on router.mutex!
        val enteredSign = CompletableDeferred<Unit>()
        val releaseSign = CompletableDeferred<Unit>()
        b.remoteSigner!!.beforeCall = { op, _ ->
            if (op == FakeRemoteNostrSigner.Op.SIGN && !enteredSign.isCompleted) {
                enteredSign.complete(Unit)
                releaseSign.await()
            }
        }
        val startJob = async(Dispatchers.Default) { b.router.startPairing() }
        withTimeout(2_000L) { enteredSign.await() }
        val refreshSucceeded = withTimeout(1_000L) { b.router.refresh() }
        assertTrue(refreshSucceeded, "router.refresh() must complete while startPairing awaits remote signer")
        releaseSign.complete(Unit)
        withTimeout(2_000L) { startJob.await() }

        // 2. Single-pass unwrap via DatabaseNostrRepository: ordinary NIP-17 DM calls nip44Decrypt at most 2 times!
        b.remoteSigner.recover()
        b.remoteSigner.resetCounts()
        val dmRumor = RumorAssembler.assembleRumor<Event>(
            peer.pubKey.toHexKey(),
            EventTemplate(
                createdAt = b.now,
                kind = ChatEvent.KIND,
                tags = arrayOf(arrayOf("p", b.owner)),
                content = "Ordinary NIP-17 DM",
            ),
        )
        val dmSeal = SealEvent.create(
            rumor = Rumor.create(dmRumor),
            encryptTo = b.owner,
            signer = NostrSignerInternal(peer),
        )
        val dmWrap = GiftWrapEvent.create(
            event = dmSeal,
            recipientPubKey = b.owner,
            createdAt = b.now,
        )

        val (uPrefs, iPrefs) = newPrefs("single-pass")
        val clientPriv = PrivateKey(ByteVector32(checkNotNull(KeyPair().privKey)))
        val identityFlow = MutableStateFlow<Identity?>(
            Identity.remoteSigner(
                id = PrivateKey(ByteVector32(checkNotNull(account.privKey))).publicKey().xOnly().toWalletId(),
                config = RemoteSignerConfig(
                    userPublicKey = b.owner,
                    remoteSignerPublicKey = b.owner,
                    relays = listOf("wss://relay.invalid"),
                    clientPrivateKey = clientPriv,
                    hostKeySeed = ByteArray(32) { 3 },
                ),
                signer = b.signer,
                userPrefs = uPrefs,
                internalPrefs = iPrefs,
            ),
        )
        val nostrRepo = DatabaseNostrRepository(
            database = b.db,
            scope = b.engineScope,
            activeIdentity = identityFlow,
        )
        MarmotStandIn.seedProfile(b.db, b.owner, "Owner")
        MarmotStandIn.seedProfile(b.db, peer.pubKey.toHexKey(), "Peer")

        nostrRepo.saveNostrEvent(
            nostrEvent = NostrEvent(
                id = dmWrap.id,
                pubKey = dmWrap.pubKey,
                kind = dmWrap.kind,
                tags = dmWrap.tags,
                content = dmWrap.content,
                sig = dmWrap.sig,
                createdAt = Instant.fromEpochSeconds(dmWrap.createdAt),
            ),
            relayURL = "wss://relay.invalid",
            synchronizationRelayURLs = listOf("wss://relay.invalid"),
            level = 0,
            activeKeyPair = b.deviceKeyPair,
        )
        assertEquals(
            2,
            b.remoteSigner.nip44DecryptCount.get(),
            "Ordinary gift wrap on NIP-46 profile must decrypt outer wrap + inner seal ONCE (2 RPCs total, not 4 or 6)",
        )
    }

    @Test
    fun remoteSignedSealMismatchFailsClosedBeforeWrapPublishOrMlsMutation() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Regent B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        val internalSigner = NostrSignerInternal(account)

        // 1. Altered SealEvent content, tags, or createdAt during wrapPairing must fail closed.
        val sampleRequest = PairingMessage.Request(
            sessionId = "1".repeat(64),
            keyPackageEventId = "2".repeat(64),
            keyPackageRef = "3".repeat(64),
            commitment = "4".repeat(64),
        )
        // Altered content (validly signed kind:13 by same pubkey, wrong ciphertext).
        b.remoteSigner!!.signOverride = { createdAt, kind, tags, _ ->
            if (kind == SealEvent.KIND) {
                internalSigner.sign<SealEvent>(createdAt, kind, tags, internalSigner.nip44Encrypt("{\"wrong\":true}", account.pubKey.toHexKey()))
            } else {
                null
            }
        }
        assertFailsWith<SignerExceptions.CouldNotPerformException> {
            DeviceGroupDelivery.wrapPairing(sampleRequest, b.signer, b.now)
        }
        // Altered tags.
        b.remoteSigner.signOverride = { createdAt, kind, _, content ->
            if (kind == SealEvent.KIND) {
                internalSigner.sign<SealEvent>(createdAt, kind, arrayOf(arrayOf("t", "tampered")), content)
            } else {
                null
            }
        }
        assertFailsWith<SignerExceptions.CouldNotPerformException> {
            DeviceGroupDelivery.wrapPairing(sampleRequest, b.signer, b.now)
        }
        // Altered createdAt.
        b.remoteSigner.signOverride = { createdAt, kind, tags, content ->
            if (kind == SealEvent.KIND) {
                internalSigner.sign<SealEvent>(createdAt + 7L, kind, tags, content)
            } else {
                null
            }
        }
        assertFailsWith<SignerExceptions.CouldNotPerformException> {
            DeviceGroupDelivery.wrapPairing(sampleRequest, b.signer, b.now)
        }
        b.remoteSigner.recover()

        // 2. Altered SealEvent during approvePendingLink (wrapWelcome) must NOT advance MLS epoch/roster or publish.
        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId, "Regent B"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        val confirmNewWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        val ackedWrapsBefore = a.acked.count { it is GiftWrapEvent }
        a.remoteSigner!!.signOverride = { createdAt, kind, tags, _ ->
            if (kind == SealEvent.KIND) {
                internalSigner.sign<SealEvent>(createdAt, kind, tags, internalSigner.nip44Encrypt("{\"tampered\":1}", account.pubKey.toHexKey()))
            } else {
                null
            }
        }
        assertTrue(a.router.onGiftWrap(confirmNewWrap))
        val stagedGroupId = assertNotNull(a.groups.deviceGroupNostrId())
        assertEquals(0L, a.manager.groupManager.getGroup(stagedGroupId)?.epoch, "Tampered seal must NOT advance MLS epoch")
        assertEquals(1, a.groups.roster()?.devices?.size, "Tampered seal must NOT mutate device roster")
        assertEquals(ackedWrapsBefore, a.acked.count { it is GiftWrapEvent }, "Tampered seal must NOT publish Welcome")
    }

    @Test
    fun pendingInboundLinkWelcomeReplayRetainsDurableCopyOnMalformedOrWrongPlaintextAndRecovers() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        b.router.signerBackgroundTimeoutMs = 80L
        b.router.signerRetryInitialBackoffSecs = 10L
        b.router.signerRejectionCooldownSecs = 30L

        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId, "Amber B"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        val pendingLink = assertNotNull(b.groups.trust().pendingLink)
        b.stores.savePendingInboundLinkWelcome(
            PendingInboundLinkWelcome(
                eventId = welcomeWrap.id,
                keyPackageRef = pendingLink.link.keyPackageRef,
                expiresAt = pendingLink.waitUntil,
                eventJson = welcomeWrap.toJson(),
            ),
        )

        // 1. Remote signer returns corrupted plaintext on outer/inner decrypt -> NotForUsOrInvalid -> MUST RETAIN row!
        b.remoteSigner!!.nip44DecryptOverride = { _, _, _ -> "not-valid-event-json" }
        b.router.flushPendingInboundLinkWelcomes()
        assertEquals(
            1,
            b.stores.loadPendingInboundLinkWelcomes().size,
            "Malformed plaintext during replay must retain PendingInboundLinkWelcome instead of deleting it",
        )
        assertNull(b.groups.deviceGroupNostrId())

        // 2. Remote signer returns an ordinary chat rumor plaintext on inner unseal -> Ordinary -> MUST RETAIN row!
        b.now += 15L
        var decryptCall = 0
        val wrongOrdinaryRumor = RumorAssembler.assembleRumor<Event>(
            b.owner,
            eventTemplate<Event>(ChatEvent.KIND, "wrong plaintext", b.now) {},
        )
        b.remoteSigner.nip44DecryptOverride = { ciphertext, fromPubKey, delegate ->
            decryptCall++
            if (decryptCall == 1) {
                delegate.nip44Decrypt(ciphertext, fromPubKey)
            } else {
                wrongOrdinaryRumor.toJson()
            }
        }
        b.router.flushPendingInboundLinkWelcomes()
        assertEquals(
            1,
            b.stores.loadPendingInboundLinkWelcomes().size,
            "Wrong ordinary plaintext during replay must retain PendingInboundLinkWelcome instead of deleting it",
        )
        assertNull(b.groups.deviceGroupNostrId())

        // 3. Signer recovers & backoff elapses -> replay ingests the retained Welcome and links B cleanly!
        b.remoteSigner.recover()
        b.now += 60L
        b.router.tick()
        assertEquals(a.groups.deviceGroupNostrId(), b.groups.deviceGroupNostrId())
        assertTrue(b.stores.loadPendingInboundLinkWelcomes().isEmpty())
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(b.router.state.value.isLinked)
    }

    @Test
    fun autonomousRemoteSignerRetryPumpRecoversWithoutUiManualTickOrRedelivery() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        a.engine.remoteSignerRetryDelayOverrideMsForTest = 25L
        a.router.signerRetryInitialBackoffSecs = 10L
        a.router.signerRejectionCooldownSecs = 30L

        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        val requestWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // Reject A's ANSWER wrap -> enters backoff and arms the engine-scoped autonomous retry pump.
        a.remoteSigner!!.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = SealEvent.KIND,
            error = SignerExceptions.ManuallyUnauthorizedException("Rejected answer"),
        )
        assertTrue(a.router.onGiftWrap(requestWrap))
        assertTrue(a.acked.none { it is GiftWrapEvent })

        // Recover A and advance clock past rejection cooldown with ZERO DevicesViewModel,
        // ZERO manual tick() calls, and ZERO redelivery of requestWrap.
        a.remoteSigner.recover()
        a.now += 35L
        withTimeout(3_000L) {
            while (a.acked.none { it is GiftWrapEvent }) {
                delay(20L)
            }
        }
        val answerWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(answerWrap))
        assertTrue(b.router.state.value.newDevicePairing is NewDevicePairingPhase.Comparing)
        assertEquals(sessionId, (b.router.state.value.newDevicePairing as NewDevicePairingPhase.Comparing).sessionId)
    }

    @Test
    fun hungSignerDuringDeferredKeyPackageRefreshAndSiblingRequestsNeverBlocksStateTransitionMutex() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Local B")

        a.router.signerBackgroundTimeoutMs = 250L
        a.router.signerRetryInitialBackoffSecs = 10L
        val bSlot = b.groups.trust().ownSlot

        // Persist a deferred PendingKeyPackageRequest directly into DeviceGroupWork (outbox-full deferral case).
        val existingWork = a.stores.work.load() ?: DeviceGroupWork()
        val deferredReq = DeviceGroupWork.PendingKeyPackageRequest(
            senderSlot = bSlot,
            requestEventId = "9".repeat(64),
            want = 1,
            ciphersuite = MlsCiphersuite.DEFAULT.id,
            requestedAt = a.now,
        )
        a.stores.work.save(
            existingWork.withDeferredOutbox(
                pendingKeyPackageRequests = listOf(deferredReq),
                rewindBroadcastPending = existingWork.rewindBroadcastPending,
                broadcastRequestPending = existingWork.broadcastRequestPending,
            ),
        )

        val enteredSign = CompletableDeferred<Unit>()
        val releaseSign = CompletableDeferred<Unit>()
        a.remoteSigner!!.beforeCall = { op, kind ->
            if (op == FakeRemoteNostrSigner.Op.SIGN && kind == 450) {
                enteredSign.complete(Unit)
                releaseSign.await()
            }
        }

        val refreshJob = async(Dispatchers.Default) { a.router.refresh() }
        withTimeout(2_000L) { enteredSign.await() }

        // While kind:450 signing is actively hung during refresh(), BOTH engine.withStateTransition
        // (stateTransitionMutex) AND router.mutex MUST stay completely free!
        val transitionRan = withTimeout(150L) {
            a.engine.withStateTransition { "unblocked" }
        }
        assertEquals("unblocked", transitionRan, "stateTransitionMutex must NOT be held across remote-signer waits")
        val routerReadUnblocked = withTimeout(150L) {
            a.router.hasTrustedDeviceGroup()
        }
        assertTrue(routerReadUnblocked, "DeviceGroupRouter.mutex must NOT be held across remote-signer waits")

        // Let the bounded signer timeout expire cleanly; deferred work must remain durably persisted!
        assertTrue(refreshJob.await())
        releaseSign.complete(Unit)
        assertEquals(
            1,
            a.stores.work.load()?.pendingKeyPackageRequests?.size,
            "Timed-out deferred KeyPackage request must stay persisted in DeviceGroupWork",
        )

        // Recover signer + advance past backoff -> refresh() drains deferred request & publishes kind:460 hand-off!
        a.remoteSigner.recover()
        a.now += 15L
        val aAckedBefore = a.acked.size
        assertTrue(a.router.refresh())
        assertTrue(
            a.stores.work.load()?.pendingKeyPackageRequests.orEmpty().isEmpty(),
            "Recovered refresh() must drain deferred KeyPackage request",
        )
        assertTrue(
            a.ackedSlice(aAckedBefore).any { it is GroupEvent },
            "Drained deferred KeyPackage request must publish kind:460 hand-off",
        )
    }

    @Test
    fun malformedSelfSealedPairingWrapDoesNotThrowAndOrdinaryDmDoesNotClearRejectionCooldown() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        a.router.signerRejectionCooldownSecs = 30L

        // 1. Self-sealed kind:452 pairing wrap with unsupported version / malformed JSON must NOT throw PairingMessageException.
        val malformedRumor = RumorAssembler.assembleRumor<Event>(
            a.owner,
            EventTemplate(createdAt = a.now, kind = MarmotDevicePairingKinds.REQUEST, tags = emptyArray(), content = "{\"v\":99,\"bad\":true}"),
        )
        val selfSigner = NostrSignerInternal(account)
        val badSeal = SealEvent.create(rumor = Rumor.create(malformedRumor), encryptTo = a.owner, signer = selfSigner)
        val badWrap = GiftWrapEvent.create(event = badSeal, recipientPubKey = a.owner)
        val inspection = DeviceGroupDelivery.unwrapGiftWrapSinglePass(badWrap, a.signer)
        assertEquals(DeviceGroupDelivery.GiftWrapInspection.NotForUsOrInvalid, inspection)
        assertEquals(DeviceGroupRouteOutcome.NOT_HIDDEN, a.router.onGiftWrapOutcome(badWrap))

        // 2. NothingToDecrypt is NOT a remote-signer outage failure.
        assertNull(DeviceGroupDelivery.classifyRemoteSignerFailure(SignerExceptions.NothingToDecrypt()))

        // 3. Rejection cooldown on ANSWER must NOT be cleared by an unrelated ordinary NIP-17 DM unwrapping cleanly.
        b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        val requestWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        a.remoteSigner!!.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = SealEvent.KIND,
            error = SignerExceptions.ManuallyUnauthorizedException("User rejected ANSWER"),
        )
        assertTrue(a.router.onGiftWrap(requestWrap))
        assertTrue(a.acked.none { it is GiftWrapEvent })

        // Deliver an unrelated ordinary NIP-17 DM to A (decrypts cleanly!).
        val dmRumor = RumorAssembler.assembleRumor<Event>(
            peer.pubKey.toHexKey(),
            eventTemplate<Event>(ChatEvent.KIND, "Unrelated DM during rejection cooldown", a.now) {},
        )
        val dmSeal = SealEvent.create(rumor = Rumor.create(dmRumor), encryptTo = a.owner, signer = NostrSignerInternal(peer))
        val dmWrap = GiftWrapEvent.create(event = dmSeal, recipientPubKey = a.owner)
        assertEquals(DeviceGroupRouteOutcome.NOT_HIDDEN, a.router.onGiftWrapOutcome(dmWrap))

        // Immediate tick() during cooldown MUST still suppress ANSWER signer call (cooldown NOT wiped by DM!).
        val signCallsBefore = a.remoteSigner.signCount.get()
        a.now += 5L
        a.router.tick()
        assertEquals(
            signCallsBefore,
            a.remoteSigner.signCount.get(),
            "Ordinary NIP-17 DM unwrap must NOT clear unrelated background rejection cooldown",
        )
    }

    @Test
    fun preRestartDeferredKeyPackageRequestAndWorkSaveFailureNeverBlockStartOrEraseRequests() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Local B")

        val bSlot = b.groups.trust().ownSlot
        val existingWork = a.stores.work.load() ?: DeviceGroupWork()
        val deferredReq = DeviceGroupWork.PendingKeyPackageRequest(
            senderSlot = bSlot,
            requestEventId = "8".repeat(64),
            want = 1,
            ciphersuite = MlsCiphersuite.DEFAULT.id,
            requestedAt = a.now,
        )
        a.stores.work.save(
            existingWork.withDeferredOutbox(
                pendingKeyPackageRequests = listOf(deferredReq),
                rewindBroadcastPending = existingWork.rewindBroadcastPending,
                broadcastRequestPending = existingWork.broadcastRequestPending,
            ),
        )
        // Retire engine A before restarting on the same database with a hung remote signer.
        a.engine.awaitDrained()

        val aRestarted = TestDevice(
            accountKeys = account,
            isRemoteSigner = true,
            now = a.now + 5L,
            defaultLabel = { "Amber A" },
            existingDb = a.db,
        )
        aRestarted.router.signerBackgroundTimeoutMs = 200L
        aRestarted.router.signerRetryInitialBackoffSecs = 10L

        val kind450DuringStart = AtomicInteger(0)
        aRestarted.remoteSigner!!.beforeCall = { op, kind ->
            if (op == FakeRemoteNostrSigner.Op.SIGN && kind == 450) {
                kind450DuringStart.incrementAndGet()
                CompletableDeferred<Unit>().await()
            }
        }

        // ensureRestored() -> deviceGroups.start() MUST NOT load pendingKeyPackageRequests into RAM
        // or invoke kind:450 signing under locks!
        withTimeout(2_000L) {
            aRestarted.engine.ensureRestored()
        }
        assertEquals(
            0,
            kind450DuringStart.get(),
            "deviceGroups.start() must NEVER invoke kind:450 remote signing under locks",
        )

        // Simulate a marmotWork.save() failure followed by flushPendingWorkSaveIfNeeded() —
        // persisted pendingKeyPackageRequests MUST survive intact!
        var failOnce = true
        aRestarted.stores.beforeWorkSaveHookForTest = {
            if (failOnce) {
                failOnce = false
                throw IllegalStateException("simulated transient work save failure")
            }
        }
        val marmotSnapshot = aRestarted.stores.marmotWork.load() ?: DeviceGroupWork()
        assertTrue(marmotSnapshot.pendingKeyPackageRequests.isEmpty(), "marmotWork.load() must hide deferred KP requests")
        assertFailsWith<IllegalStateException> {
            aRestarted.stores.marmotWork.save(marmotSnapshot)
        }
        aRestarted.stores.beforeWorkSaveHookForTest = null
        aRestarted.stores.flushPendingWorkSaveIfNeeded()
        assertEquals(
            listOf(deferredReq),
            aRestarted.stores.work.load()?.pendingKeyPackageRequests,
            "flushPendingWorkSaveIfNeeded() must preserve persisted pendingKeyPackageRequests",
        )

        // Recover signer -> refresh() drains the persisted request cleanly outside locks.
        aRestarted.remoteSigner.recover()
        val ackedBefore = aRestarted.acked.size
        assertTrue(aRestarted.router.refresh())
        assertTrue(
            aRestarted.stores.work.load()?.pendingKeyPackageRequests.orEmpty().isEmpty(),
            "Recovered refresh() must drain persisted pre-restart deferred KeyPackage request",
        )
        assertTrue(
            aRestarted.ackedSlice(ackedBefore).any { it is GroupEvent },
            "Drained pre-restart deferred request must publish kind:460 hand-off",
        )
    }

    @Test
    fun approvePendingLinkSignsWelcomeExactlyOnceOutsideLocksAndApplyStagedNeverCallsSigner() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val revealWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(a.router.onGiftWrap(revealWrap))
        assertTrue(a.router.confirmExistingDevice(sessionId, "Local B"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        val confirmWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // During approvePendingLink (triggered by confirmWrap): Welcome wrap (1st kind:13)
        // must be the ONLY kind:13 sign. Any 2nd kind:13 sign (e.g. from applyStaged re-wrapping
        // Welcome under locks) hangs forever and would fail withTimeout!
        val sealSignsDuringApproval = AtomicInteger(0)
        a.remoteSigner!!.beforeCall = { op, kind ->
            if (op == FakeRemoteNostrSigner.Op.SIGN && kind == SealEvent.KIND) {
                val n = sealSignsDuringApproval.incrementAndGet()
                if (n > 1) {
                    CompletableDeferred<Unit>().await()
                }
            }
        }

        val aCursor = a.acked.size
        withTimeout(5_000L) {
            assertTrue(a.router.onGiftWrap(confirmWrap))
        }
        assertEquals(
            1,
            sealSignsDuringApproval.get(),
            "approvePendingLink must sign the Welcome exactly once outside locks (never re-wrap inside applyStaged)",
        )
        val wraps = a.ackedSlice(aCursor).filterIsInstance<GiftWrapEvent>()
        assertEquals(1, wraps.size, "Expected single Welcome GiftWrap")
        assertTrue(b.router.onGiftWrap(wraps.single()))
        assertTrue(b.router.hasTrustedDeviceGroup(), "B must join the device group using the single prebuilt verified Welcome")
    }

    @Test
    fun keyPackageRequestMintsFreshPackagesPreservesPartialProgressOnTimeoutAndCommitsAtomically() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = false, defaultLabel = { "Local B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Local B")

        a.router.signerBackgroundTimeoutMs = 500L
        a.router.signerRetryInitialBackoffSecs = 10L
        val bSlot = b.groups.trust().ownSlot

        // Ensure A already has unexpired issued KPs for B (via top-up), then capture their refs.
        a.router.tick()
        val initialIssuedRefs = (a.stores.privateKeyPackages.load()?.issued ?: emptyList())
            .filter { it.toSlot == bSlot }
            .map { it.ref }
            .toSet()

        // Enqueue a deferred request for 3 fresh KeyPackages from B.
        val reqId = "7".repeat(64)
        val existingWork = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(
            existingWork.withDeferredOutbox(
                pendingKeyPackageRequests = listOf(
                    DeviceGroupWork.PendingKeyPackageRequest(
                        senderSlot = bSlot,
                        requestEventId = reqId,
                        want = 3,
                        ciphersuite = MlsCiphersuite.DEFAULT.id,
                        requestedAt = a.now,
                    ),
                ),
                rewindBroadcastPending = existingWork.rewindBroadcastPending,
                broadcastRequestPending = existingWork.broadcastRequestPending,
            ),
        )

        // Allow the 1st kind:450 KP to mint cleanly, then fail the 2nd with a signer timeout.
        val kp450Calls = AtomicInteger(0)
        a.remoteSigner!!.errorProvider = { op, kind ->
            if (op == FakeRemoteNostrSigner.Op.SIGN && kind == 450 && kp450Calls.incrementAndGet() >= 2) {
                SignerExceptions.TimedOutException("bunker timed out on 2nd KP")
            } else {
                null
            }
        }

        val ackedBeforePartial = a.acked.size
        assertTrue(a.router.refresh())

        val afterPartialPkps = a.stores.privateKeyPackages.load() ?: PrivateKeyPackages()
        val newlyIssued1 = afterPartialPkps.issued.filter { it.toSlot == bSlot && it.ref !in initialIssuedRefs }
        assertEquals(
            1,
            newlyIssued1.size,
            "Partial progress must commit the 1 freshly minted KP instead of discarding it or reusing old issued KPs",
        )
        assertFalse(
            reqId in afterPartialPkps.answeredRequests,
            "Partially answered request must NOT be marked in answeredRequests yet",
        )
        val remainingReqs1 = a.stores.work.load()?.pendingKeyPackageRequests.orEmpty()
        assertEquals(1, remainingReqs1.size)
        assertEquals(2, remainingReqs1.single().want, "Remaining request want must be durably decremented from 3 to 2")
        assertTrue(
            a.ackedSlice(ackedBeforePartial).any { it is GroupEvent },
            "Partial progress must immediately flush kind:460 hand-off for the minted KP",
        )

        // Simulate atomic DB commit failure on retry -> answeredRequests & work must roll back cleanly.
        a.remoteSigner.recover()
        a.now += 15L
        var failCommitOnce = true
        a.stores.beforeCommitKeyPackageIssuanceHookForTest = {
            if (failCommitOnce) {
                failCommitOnce = false
                throw IllegalStateException("simulated atomic KP commit failure")
            }
        }
        assertFailsWith<IllegalStateException> {
            a.router.refresh()
        }
        a.stores.beforeCommitKeyPackageIssuanceHookForTest = null
        val afterFailedCommitPkps = a.stores.privateKeyPackages.load() ?: PrivateKeyPackages()
        assertFalse(
            reqId in afterFailedCommitPkps.answeredRequests,
            "Failed atomic commit must NOT leave reqId marked in answeredRequests",
        )
        assertEquals(
            2,
            a.stores.work.load()?.pendingKeyPackageRequests?.singleOrNull()?.want,
            "Failed atomic commit must leave remaining want=2 durable for retry",
        )

        // Now retry cleanly -> remaining 2 fresh KPs are minted, committed, and marked answered.
        val ackedBeforeFinish = a.acked.size
        assertTrue(a.router.refresh())
        val finalPkps = a.stores.privateKeyPackages.load() ?: PrivateKeyPackages()
        val allNewRefs = finalPkps.issued.filter { it.toSlot == bSlot && it.ref !in initialIssuedRefs }.map { it.ref }.toSet()
        assertEquals(3, allNewRefs.size, "All 3 requested KeyPackages must be freshly minted with distinct refs")
        assertTrue(reqId in finalPkps.answeredRequests, "Completed request must be marked in answeredRequests")
        assertTrue(
            a.stores.work.load()?.pendingKeyPackageRequests.orEmpty().isEmpty(),
            "Completed deferred request must be removed from DeviceGroupWork",
        )
        assertTrue(
            a.ackedSlice(ackedBeforeFinish).any { it is GroupEvent },
            "Final retry must publish kind:460 hand-off for remaining 2 KPs",
        )
    }

    @Test
    fun unexpectedPairingPlaintextOnRetainedWelcomeReplayRetainsWelcomeAndRetryPumpDoesNotExitWithUnackedWrap() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Regent B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        a.router.signerRetryInitialBackoffSecs = 10L
        b.router.signerRetryInitialBackoffSecs = 10L

        // Part 1: Failed pairing wrap publish (ack = false) after signing MUST keep retry pump alive.
        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        val requestWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        a.allowAck = false
        assertTrue(a.router.onGiftWrap(requestWrap))
        assertTrue(a.acked.none { it is GiftWrapEvent }, "Publish was un-acked")
        val retryDelayWhileUnacked = a.router.runRemoteSignerRetryPass()
        assertNotNull(
            retryDelayWhileUnacked,
            "runRemoteSignerRetryPass() must NOT return null while pendingPairingWraps retains an un-acked wrap",
        )
        assertTrue(retryDelayWhileUnacked > 0L)

        a.allowAck = true
        val retryDelayAfterAck = a.router.runRemoteSignerRetryPass()
        assertNull(retryDelayAfterAck, "Retry pass should return null once un-acked wrap publishes and no deferred work remains")
        assertTrue(a.acked.any { it is GiftWrapEvent }, "Retained pairing wrap must publish once relay acks")

        // Complete SAS and approval so A emits the link Welcome.
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId, "Regent B"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        val aCursor = a.acked.size
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val welcomeWrap = a.ackedSlice(aCursor).filterIsInstance<GiftWrapEvent>().last()

        // Part 2: Save the link Welcome into PendingInboundLinkWelcome, then simulate a remote signer
        // returning an unexpected Pairing Cancel plaintext during replay — must NOT delete the Welcome
        // or cancel the active pairing session!
        val pendingLink = assertNotNull(b.groups.trust().pendingLink)
        b.stores.savePendingInboundLinkWelcome(
            PendingInboundLinkWelcome(
                eventId = welcomeWrap.id,
                keyPackageRef = pendingLink.link.keyPackageRef,
                expiresAt = pendingLink.waitUntil,
                eventJson = welcomeWrap.toJson(),
            ),
        )
        val bogusCancel = PairingMessage.Cancel(sessionId, CancelReason.USER)
        val bogusCancelRumor = RumorAssembler.assembleRumor<Event>(
            b.owner,
            EventTemplate(createdAt = b.now, kind = bogusCancel.kind, tags = emptyArray(), content = bogusCancel.content()),
        )
        val selfSigner = NostrSignerInternal(account)
        val bogusSeal = SealEvent.create(rumor = Rumor.create(bogusCancelRumor), encryptTo = b.owner, signer = selfSigner)
        var decryptStage = 0
        b.remoteSigner!!.nip44DecryptOverride = { _, _, _ ->
            decryptStage += 1
            if (decryptStage % 2 == 1) bogusSeal.toJson() else bogusCancelRumor.toJson()
        }

        b.router.tick()
        assertEquals(
            1,
            b.stores.loadPendingInboundLinkWelcomes().size,
            "Unexpected Pairing plaintext during PendingInboundLinkWelcome replay must retain the Welcome row",
        )
        assertTrue(
            b.router.state.value.newDevicePairing is NewDevicePairingPhase.WaitingForWelcome,
            "Unexpected Pairing Cancel plaintext during Welcome replay must NOT cancel the pairing session",
        )

        // Recover B's signer and advance past backoff -> retained Welcome replays cleanly and links B!
        b.remoteSigner.recover()
        b.now += 15L
        b.router.tick()
        assertTrue(b.router.hasTrustedDeviceGroup(), "B must link once signer returns the genuine Welcome")
        assertTrue(b.stores.loadPendingInboundLinkWelcomes().isEmpty())
    }

    @Test
    fun signVerifiedSealRejectsTamperedFieldsAndMismatchedExpectedPubKey() = runBlocking<Unit> {
        val account = KeyPair()
        val other = KeyPair()
        val realSigner = NostrSignerInternal(account)
        val fake = FakeRemoteNostrSigner(realSigner)
        val now = TimeUtils.now()
        val payload = realSigner.nip44Encrypt("hello-confederation", account.pubKey.toHexKey())

        // Valid seal passes.
        val validSeal = DeviceGroupDelivery.signVerifiedSeal(
            createdAt = now,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = payload,
            signer = fake,
            expectedPubKey = account.pubKey.toHexKey(),
        )
        assertTrue(validSeal.verify())

        // Mismatched expectedPubKey fails closed.
        assertFailsWith<SignerExceptions.CouldNotPerformException> {
            DeviceGroupDelivery.signVerifiedSeal(
                createdAt = now,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = payload,
                signer = fake,
                expectedPubKey = other.pubKey.toHexKey(),
            )
        }

        // Tampered createdAt fails closed.
        fake.signOverride = { createdAt, kind, tags, content ->
            realSigner.sign<SealEvent>(createdAt + 1L, kind, tags, content)
        }
        assertFailsWith<SignerExceptions.CouldNotPerformException> {
            DeviceGroupDelivery.signVerifiedSeal(
                createdAt = now,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = payload,
                signer = fake,
            )
        }

        // Tampered tags fail closed.
        fake.signOverride = { createdAt, kind, _, content ->
            realSigner.sign<SealEvent>(createdAt, kind, arrayOf(arrayOf("p", other.pubKey.toHexKey())), content)
        }
        assertFailsWith<SignerExceptions.CouldNotPerformException> {
            DeviceGroupDelivery.signVerifiedSeal(
                createdAt = now,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = payload,
                signer = fake,
            )
        }

        // Tampered content fails closed.
        fake.signOverride = { createdAt, kind, tags, _ ->
            realSigner.sign<SealEvent>(createdAt, kind, tags, "tampered-ciphertext")
        }
        assertFailsWith<SignerExceptions.CouldNotPerformException> {
            DeviceGroupDelivery.signVerifiedSeal(
                createdAt = now,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = payload,
                signer = fake,
            )
        }
    }

    @Test
    fun pendingPairingApprovalAndConfirmNewSurviveColdRestartAndDbFailureDefersSourceWrap() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Regent B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        // Drive SAS handshake up to B emitting CONFIRM_NEW.
        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId, "Regent B"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        val confirmWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // 1. If persisting PendingPairingApproval fails, onGiftWrapOutcome MUST return DEFER_RETRY
        //    (never acknowledge the source wrap as CONSUMED).
        var failSaveOnce = true
        a.stores.beforePendingPairingContinuationSaveForTest = {
            if (failSaveOnce) {
                failSaveOnce = false
                throw IllegalStateException("simulated transient DB write failure")
            }
        }
        assertEquals(
            DeviceGroupRouteOutcome.DEFER_RETRY,
            a.router.onGiftWrapOutcome(confirmWrap),
            "Failed durable PendingApproval write must defer source wrap acknowledgement",
        )
        assertTrue(a.stores.loadPendingPairingApprovals().isEmpty())
        a.stores.beforePendingPairingContinuationSaveForTest = null

        // 2. Redeliver CONFIRM_NEW while A's remote signer rejects Welcome wrap -> durable
        //    PendingApproval is persisted on disk while MLS stays untouched!
        a.remoteSigner!!.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = SealEvent.KIND,
            error = SignerExceptions.ManuallyUnauthorizedException("User rejected Welcome"),
        )
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGiftWrapOutcome(confirmWrap))
        val stagedGroupId = assertNotNull(a.groups.deviceGroupNostrId())
        assertEquals(
            0L,
            a.manager.groupManager.getGroup(stagedGroupId)?.epoch,
            "Failed Welcome wrap must NOT advance MLS epoch",
        )
        assertEquals(
            1,
            a.groups.roster()?.devices?.size,
            "Failed Welcome wrap must NOT add the new device to roster",
        )
        assertTrue(
            a.router.state.value.otherDevices.isEmpty(),
            "Failed Welcome wrap must NOT expose new device in UI roster",
        )
        assertNull(
            a.groups.roster()?.device(b.groups.trust().ownSlot),
            "New device must NOT be added to roster before Welcome signing succeeds",
        )
        val persistedApprovals = a.stores.loadPendingPairingApprovals()
        assertEquals(1, persistedApprovals.size, "PendingApproval + validated publication must be durably persisted")
        assertEquals("Regent B", persistedApprovals.single().approvedLabel)

        // 3. Cold engine restart on A (wipes all RAM pairing maps, publications, ExistingDevicePairing).
        a.engine.awaitDrained()
        val aRestarted = TestDevice(
            accountKeys = account,
            isRemoteSigner = true,
            now = a.now + 20L,
            defaultLabel = { "Amber A" },
            existingDb = a.db,
        )
        aRestarted.engine.ensureRestored()
        // Preflight recovery validates the encrypted pending_pairing_approvals blob cleanly.
        aRestarted.stores.preflightRecovery(allowCanonicalizationWrite = false)
        assertTrue(
            aRestarted.router.restorePendingPairingContinuationsForRestore(),
            "Cold restart must restore durable PendingApproval from encrypted blob",
        )

        val aCursor = aRestarted.acked.size
        aRestarted.router.tick()
        assertTrue(
            aRestarted.stores.loadPendingPairingApprovals().isEmpty(),
            "Durable PendingApproval must be removed only after staged commit + durable Welcome hand-off",
        )
        val welcomeWrap = aRestarted.ackedSlice(aCursor).filterIsInstance<GiftWrapEvent>().last()
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(aRestarted.router.onGroupEvent(firstCommit))
        assertTrue(aRestarted.router.state.value.isLinked)
        assertTrue(b.router.state.value.isLinked)
        assertEquals(
            "Regent B",
            aRestarted.groups.roster()?.device(b.groups.trust().ownSlot)?.label,
            "Restored PendingApproval must preserve the user-approved device label across restart",
        )

        // 4. Cold engine restart on a new NIP-46 device C after CONFIRM_NEW signer rejection ->
        //    persisted CONFIRM_NEW outbound continuation survives restart, publishes, and links C!
        val c = TestDevice(account, isRemoteSigner = true, now = aRestarted.now + 10L, defaultLabel = { "Amber C" })
        c.engine.ensureRestored()
        val cSessionId = c.router.startPairing()
        recordPublishedKeyPackage(aRestarted, c.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(aRestarted.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(c.router.onGiftWrap(aRestarted.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(aRestarted.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(aRestarted.router.confirmExistingDevice(cSessionId, "Amber C"))
        assertTrue(c.router.onGiftWrap(aRestarted.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        c.remoteSigner!!.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = SealEvent.KIND,
            error = SignerExceptions.TimedOutException("bunker offline during CONFIRM_NEW"),
        )
        assertFailsWith<SignerExceptions.TimedOutException> {
            c.router.confirmNewDevice()
        }
        assertEquals(
            1,
            c.stores.loadPendingPairingOutbound().size,
            "CONFIRM_NEW must be durably persisted in PENDING_PAIRING_OUTBOUND",
        )

        c.engine.awaitDrained()
        val cRestarted = TestDevice(
            accountKeys = account,
            isRemoteSigner = true,
            now = c.now + 20L,
            defaultLabel = { "Amber C" },
            existingDb = c.db,
        )
        cRestarted.engine.ensureRestored()
        assertTrue(
            cRestarted.router.restorePendingPairingContinuationsForRestore(),
            "Cold restart on new device must restore durable CONFIRM_NEW outbound continuation",
        )
        val cCursor = cRestarted.acked.size
        cRestarted.router.tick()
        assertTrue(
            cRestarted.stores.loadPendingPairingOutbound().isEmpty(),
            "Persisted CONFIRM_NEW must be removed after relay acknowledgement",
        )
        val cConfirmWrap = cRestarted.ackedSlice(cCursor).filterIsInstance<GiftWrapEvent>().last()
        val aCursor2 = aRestarted.acked.size
        assertTrue(aRestarted.router.onGiftWrap(cConfirmWrap))
        val cWelcomeWrap = aRestarted.ackedSlice(aCursor2).filterIsInstance<GiftWrapEvent>().last()
        assertTrue(cRestarted.router.onGiftWrap(cWelcomeWrap))
        val cFirstCommit = cRestarted.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(aRestarted.router.onGroupEvent(cFirstCommit))
        assertTrue(cRestarted.router.state.value.isLinked)
    }

    @Test
    fun shardedPairingContinuationsQuarantineCorruptEntryEnforceCapacityBackpressureAndRetainOnWelcomeFailure() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Regent B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        // 1. Pre-Linked SAS (REQUEST / ANSWER / REVEAL / CONFIRM_EXISTING) must NOT persist
        //    ephemeral frames into pending_pairing_outbound:* shards.
        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.stores.loadPendingPairingOutbound().isEmpty(), "ANSWER must not persist to pending_pairing_outbound")
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.stores.loadPendingPairingOutbound().isEmpty(), "REVEAL must not persist to pending_pairing_outbound")
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId, "Regent B"))
        assertTrue(a.stores.loadPendingPairingOutbound().isEmpty(), "CONFIRM_EXISTING must not persist to pending_pairing_outbound")
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        val confirmWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // 2. Capacity backpressure: filling pending_pairing_approval:* to MAX (8) causes incoming
        //    CONFIRM_NEW to fail closed with DEFER_RETRY without evicting any existing live approval!
        val fillerSessions = (1..DeviceGroupStores.MAX_PENDING_PAIRING_APPROVALS).map { i ->
            i.toString().padStart(64, 'a')
        }
        fillerSessions.forEach { sid ->
            a.stores.savePendingPairingApproval(
                PersistedPendingPairingApproval(
                    sessionId = sid,
                    keyPackageEventId = sid,
                    keyPackageRef = sid,
                    deviceGroupId = "",
                    welcomeSenderKey = a.owner,
                    existingDeviceSlot = a.groups.trust().ownSlot,
                    keyPackageBytes = byteArrayOf(1, 2, 3),
                    newDeviceSlot = sid,
                    approvedLabel = "Filler $sid",
                    expiresAt = a.now + 300L,
                ),
            )
        }
        assertEquals(DeviceGroupStores.MAX_PENDING_PAIRING_APPROVALS, a.stores.loadPendingPairingApprovals().size)
        assertEquals(
            DeviceGroupRouteOutcome.DEFER_RETRY,
            a.router.onGiftWrapOutcome(confirmWrap),
            "Full pending_pairing_approval queue must fail closed with DEFER_RETRY instead of evicting live work",
        )
        assertEquals(
            fillerSessions.toSet(),
            a.stores.loadPendingPairingApprovals().map { it.sessionId }.toSet(),
            "Existing durable approvals must NEVER be truncated when capacity is exceeded",
        )

        // 3. Per-entry sharded quarantine in preflightRecovery: one corrupt approval shard and one
        //    corrupt outbound shard must be quarantined without blocking restore of valid shards!
        val corruptApprovalName = DeviceGroupStores.pendingPairingApprovalBlobName("f".repeat(64))
        val corruptOutboundName = DeviceGroupStores.pendingPairingOutboundBlobName("e".repeat(64), "CONFIRM_NEW")
        val validOutboundSession = "d".repeat(64)
        val validConfirmMsg = PairingMessage.Confirm(
            sessionId = validOutboundSession,
            fromExistingDevice = false,
            deviceGroup = null,
            signatureKey = null,
            mac = "42".repeat(32),
        )
        a.stores.savePendingPairingOutbound(
            PersistedPendingPairingOutbound(
                sessionId = validOutboundSession,
                phaseName = "CONFIRM_NEW",
                messageKind = validConfirmMsg.kind,
                messageContent = validConfirmMsg.content(),
                wrapEventJson = null,
                expiresAt = a.now + 300L,
            ),
        )
        a.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(a.owner, corruptApprovalName, byteArrayOf(0x00, 0x7f, 0x01)),
        )
        a.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(a.owner, corruptOutboundName, byteArrayOf(0x00, 0x7f, 0x02)),
        )

        a.stores.preflightRecovery(allowCanonicalizationWrite = true)
        assertNull(
            a.db.marmotDeviceGroupBlobDao().get(a.owner, corruptApprovalName),
            "Malformed approval shard must be quarantined during preflightRecovery",
        )
        assertNull(
            a.db.marmotDeviceGroupBlobDao().get(a.owner, corruptOutboundName),
            "Malformed outbound shard must be quarantined during preflightRecovery",
        )
        assertEquals(
            fillerSessions.toSet(),
            a.stores.loadPendingPairingApprovals().map { it.sessionId }.toSet(),
            "Valid approval shards must survive quarantine of one malformed shard",
        )
        assertEquals(
            listOf(validOutboundSession),
            a.stores.loadPendingPairingOutbound().map { it.sessionId },
            "Valid outbound shard must survive quarantine of one malformed shard",
        )

        // Outbound capacity backpressure (16 max) also fails closed without truncating existing entries.
        val extraOutboundSessions = (1 until DeviceGroupStores.MAX_PENDING_PAIRING_OUTBOUND).map { i ->
            i.toString().padStart(64, 'c')
        }
        extraOutboundSessions.forEach { sid ->
            val msg = PairingMessage.Confirm(
                sessionId = sid,
                fromExistingDevice = false,
                deviceGroup = null,
                signatureKey = null,
                mac = "11".repeat(32),
            )
            a.stores.savePendingPairingOutbound(
                PersistedPendingPairingOutbound(
                    sessionId = sid,
                    phaseName = "CONFIRM_NEW",
                    messageKind = msg.kind,
                    messageContent = msg.content(),
                    wrapEventJson = null,
                    expiresAt = a.now + 300L,
                ),
            )
        }
        val overflowSession = "b".repeat(64)
        val overflowMsg = PairingMessage.Confirm(
            sessionId = overflowSession,
            fromExistingDevice = false,
            deviceGroup = null,
            signatureKey = null,
            mac = "22".repeat(32),
        )
        assertFailsWith<PendingPairingCapacityExceededException> {
            a.stores.savePendingPairingOutbound(
                PersistedPendingPairingOutbound(
                    sessionId = overflowSession,
                    phaseName = "CONFIRM_NEW",
                    messageKind = overflowMsg.kind,
                    messageContent = overflowMsg.content(),
                    wrapEventJson = null,
                    expiresAt = a.now + 300L,
                ),
            )
        }
        assertEquals(DeviceGroupStores.MAX_PENDING_PAIRING_OUTBOUND, a.stores.loadPendingPairingOutbound().size)
        assertTrue(validOutboundSession in a.stores.loadPendingPairingOutbound().map { it.sessionId })

        // Free capacity for real sessionId & test Finding #2 (savePendingLinkWelcome failure).
        fillerSessions.forEach { a.stores.removePendingPairingApproval(it) }
        a.stores.clearPendingPairingOutbound()
        assertTrue(a.stores.loadPendingPairingApprovals().isEmpty())
        assertTrue(a.stores.loadPendingPairingOutbound().isEmpty())

        var failWelcomeSaveOnce = true
        a.stores.beforePendingLinkWelcomeSaveHookForTest = {
            if (failWelcomeSaveOnce) {
                failWelcomeSaveOnce = false
                throw IllegalStateException("simulated transient PendingLinkWelcome DB write failure")
            }
        }
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGiftWrapOutcome(confirmWrap))
        a.stores.beforePendingLinkWelcomeSaveHookForTest = null
        assertEquals(
            listOf(sessionId),
            a.stores.loadPendingPairingApprovals().map { it.sessionId },
            "savePendingLinkWelcome failure must RETAIN durable PendingApproval for retry",
        )
        assertFalse(
            a.router.state.value.incomingRequests.any {
                it.sessionId == sessionId && it.state is IncomingLinkRequestState.Ended
            },
            "savePendingLinkWelcome failure must NOT mark prompt LINK_FAILED",
        )
        assertNull(
            a.groups.roster()?.device(b.groups.trust().ownSlot),
            "New device must NOT be added to roster before Welcome is durably saved",
        )

        // Next tick retries cleanly, persists PendingLinkWelcome, applies staged commit, and links B!
        val aCursor = a.acked.size
        a.router.tick()
        assertTrue(a.stores.loadPendingPairingApprovals().isEmpty())
        val welcomeWrap = a.ackedSlice(aCursor).filterIsInstance<GiftWrapEvent>().last()
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(a.router.state.value.isLinked)
        assertTrue(b.router.state.value.isLinked)

        // 4. completeLocalUnlink scrubs ALL pending_pairing_approval:* and pending_pairing_outbound:* shards.
        a.stores.savePendingPairingApproval(
            PersistedPendingPairingApproval(
                sessionId = fillerSessions.first(),
                keyPackageEventId = fillerSessions.first(),
                keyPackageRef = fillerSessions.first(),
                deviceGroupId = "",
                welcomeSenderKey = a.owner,
                existingDeviceSlot = a.groups.trust().ownSlot,
                keyPackageBytes = byteArrayOf(1, 2, 3),
                newDeviceSlot = fillerSessions.first(),
                approvedLabel = "ToScrub",
                expiresAt = a.now + 300L,
            ),
        )
        a.stores.savePendingPairingOutbound(
            PersistedPendingPairingOutbound(
                sessionId = validOutboundSession,
                phaseName = "CONFIRM_NEW",
                messageKind = validConfirmMsg.kind,
                messageContent = validConfirmMsg.content(),
                wrapEventJson = null,
                expiresAt = a.now + 300L,
            ),
        )
        assertTrue(a.router.completeLocalUnlink())
        assertTrue(a.stores.loadPendingPairingApprovals().isEmpty(), "completeLocalUnlink must scrub all approval shards")
        assertTrue(a.stores.loadPendingPairingOutbound().isEmpty(), "completeLocalUnlink must scrub all outbound shards")
    }

    @Test
    fun aeadCorruptShardQuarantineUnconfirmedAddCommitAndTransientStagingFailureRecoverCleanly() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Regent B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        // 1. Raw AEAD-corrupt ciphertext shard (bypassing encryption via rawMarmotDeviceGroupBlobDao):
        //    per-shard decryption isolates the AEAD failure in loaders, preflightRecovery, and unlink scrubbing.
        val validSession = "1".repeat(64)
        val aeadCorruptApprovalName = DeviceGroupStores.pendingPairingApprovalBlobName("9".repeat(64))
        val aeadCorruptOutboundName = DeviceGroupStores.pendingPairingOutboundBlobName("8".repeat(64), "CONFIRM_NEW")
        val validConfirmMsg = PairingMessage.Confirm(
            sessionId = validSession,
            fromExistingDevice = false,
            deviceGroup = null,
            signatureKey = null,
            mac = "55".repeat(32),
        )
        a.stores.savePendingPairingApproval(
            PersistedPendingPairingApproval(
                sessionId = validSession,
                keyPackageEventId = validSession,
                keyPackageRef = validSession,
                deviceGroupId = "",
                welcomeSenderKey = a.owner,
                existingDeviceSlot = a.groups.trust().ownSlot,
                keyPackageBytes = byteArrayOf(7, 8, 9),
                newDeviceSlot = validSession,
                approvedLabel = "Valid Sibling",
                expiresAt = a.now + 300L,
            ),
        )
        a.stores.savePendingPairingOutbound(
            PersistedPendingPairingOutbound(
                sessionId = validSession,
                phaseName = "CONFIRM_NEW",
                messageKind = validConfirmMsg.kind,
                messageContent = validConfirmMsg.content(),
                wrapEventJson = null,
                expiresAt = a.now + 300L,
            ),
        )
        // Write raw invalid AEAD ciphertext directly to SQLite (bypassing EncryptedMarmotDeviceGroupBlobDao).
        val rawCorruptCiphertext = byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte(), 0x01, 0x02, 0x03)
        a.db.rawMarmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(a.owner, aeadCorruptApprovalName, rawCorruptCiphertext))
        a.db.rawMarmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(a.owner, aeadCorruptOutboundName, rawCorruptCiphertext))

        // Loaders skip only the AEAD-corrupt rows and return valid siblings intact.
        assertEquals(listOf(validSession), a.stores.loadPendingPairingApprovals().map { it.sessionId })
        assertEquals(listOf(validSession), a.stores.loadPendingPairingOutbound().map { it.sessionId })

        // preflightRecovery quarantines ONLY the AEAD-corrupt rows without aborting restore of valid siblings.
        a.stores.preflightRecovery(allowCanonicalizationWrite = true)
        assertNull(a.db.rawMarmotDeviceGroupBlobDao().get(a.owner, aeadCorruptApprovalName))
        assertNull(a.db.rawMarmotDeviceGroupBlobDao().get(a.owner, aeadCorruptOutboundName))
        assertEquals(listOf(validSession), a.stores.loadPendingPairingApprovals().map { it.sessionId })
        assertEquals(listOf(validSession), a.stores.loadPendingPairingOutbound().map { it.sessionId })

        // Re-inject raw AEAD-corrupt shards and prove raw deletion/unlink scrubbing succeeds without AEAD errors.
        a.db.rawMarmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(a.owner, aeadCorruptApprovalName, rawCorruptCiphertext))
        a.db.rawMarmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(a.owner, aeadCorruptOutboundName, rawCorruptCiphertext))
        a.stores.clearPendingPairingApprovals()
        a.stores.clearPendingPairingOutbound()
        assertNull(a.db.rawMarmotDeviceGroupBlobDao().get(a.owner, aeadCorruptApprovalName))
        assertNull(a.db.rawMarmotDeviceGroupBlobDao().get(a.owner, aeadCorruptOutboundName))
        assertTrue(a.stores.loadPendingPairingApprovals().isEmpty())
        assertTrue(a.stores.loadPendingPairingOutbound().isEmpty())

        // 2. Transient SQLite failure during groups.approve (saveTrust) retains PendingApproval for retry!
        val sessionIdB = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionIdB, "Regent B"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        val confirmWrapB = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        var failTrustSaveOnce = true
        a.stores.beforeTrustSaveHookForTest = {
            if (failTrustSaveOnce) {
                failTrustSaveOnce = false
                throw IllegalStateException("simulated transient SQLITE_BUSY in saveTrust")
            }
        }
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGiftWrapOutcome(confirmWrapB))
        a.stores.beforeTrustSaveHookForTest = null
        assertEquals(
            listOf(sessionIdB),
            a.stores.loadPendingPairingApprovals().map { it.sessionId },
            "Transient staging DB failure in groups.approve must RETAIN durable PendingApproval for retry",
        )
        assertFalse(
            a.router.state.value.incomingRequests.any {
                it.sessionId == sessionIdB && it.state is IncomingLinkRequestState.Ended
            },
            "Transient staging DB failure must NOT mark prompt LINK_FAILED",
        )

        // Next tick retries staging cleanly, links B, and brings A+B to linked state.
        val aCursorB = a.acked.size
        a.router.tick()
        assertTrue(a.stores.loadPendingPairingApprovals().isEmpty())
        val welcomeWrapB = a.ackedSlice(aCursorB).filterIsInstance<GiftWrapEvent>().last()
        assertTrue(b.router.onGiftWrap(welcomeWrapB))
        val firstCommitB = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommitB))
        assertTrue(a.router.state.value.isLinked)
        assertTrue(b.router.state.value.isLinked)

        // 3. Non-founding Add commit with un-acked relay (PublishOutcome.UNKNOWN -> applied.event == null):
        //    must RETAIN PendingLinkWelcome and staged context, retry the existing obligation, and flush
        //    the durable Welcome once the Add commit becomes visible — with zero duplicate signer calls!
        val c = TestDevice(account, isRemoteSigner = true, now = a.now + 10L, defaultLabel = { "Amber C" })
        c.engine.ensureRestored()
        val sessionIdC = c.router.startPairing()
        recordPublishedKeyPackage(a, c.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(c.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionIdC, "Amber C"))
        assertTrue(c.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(c.router.confirmNewDevice())
        val confirmWrapC = c.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // Relay drops acks when A tries to publish the non-founding Add commit for C.
        a.allowAck = false
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGiftWrapOutcome(confirmWrapC))
        assertEquals(
            1,
            a.stores.loadPendingLinkWelcomes().size,
            "Unconfirmed Add commit (PublishOutcome.UNKNOWN) must NOT delete durable PendingLinkWelcome",
        )
        assertEquals(
            listOf(sessionIdC),
            a.stores.loadPendingPairingApprovals().map { it.sessionId },
            "Unconfirmed Add commit must retain PendingApproval until commit becomes visible",
        )

        // Relay recovers: tick() retries the existing publish obligation, installs C into roster,
        // and flushes the retained PendingLinkWelcome WITHOUT re-prompting the remote signer!
        val signerSignCallsBeforeRecovery = a.remoteSigner!!.signCount.get()
        val aCursorC = a.acked.size
        a.allowAck = true
        a.router.tick()
        assertEquals(
            signerSignCallsBeforeRecovery,
            a.remoteSigner!!.signCount.get(),
            "Recovering from PublishOutcome.UNKNOWN must reuse the retained Welcome without re-signing",
        )
        assertNotNull(
            a.groups.roster()?.device(c.groups.trust().ownSlot),
            "Retried publish obligation must install new device C into roster",
        )
        assertTrue(a.stores.loadPendingPairingApprovals().isEmpty())
        assertTrue(a.stores.loadPendingLinkWelcomes().isEmpty())
        val welcomeWrapC = a.ackedSlice(aCursorC).filterIsInstance<GiftWrapEvent>().last()
        assertTrue(c.router.onGiftWrap(welcomeWrapC))
        val firstCommitC = c.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommitC))
        assertTrue(c.router.state.value.isLinked)

        // Unlink with a raw AEAD-corrupt shard present also scrubs cleanly without throwing.
        a.db.rawMarmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(a.owner, aeadCorruptApprovalName, rawCorruptCiphertext))
        assertTrue(a.router.completeLocalUnlink())
        assertNull(a.db.rawMarmotDeviceGroupBlobDao().get(a.owner, aeadCorruptApprovalName))
    }

    @Test
    fun approvalSingleFlightStaleWelcomeRestartAndUnresolvedExpiryAndUnackedWelcomeRetry() = runBlocking<Unit> {
        val account = KeyPair()
        val a = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Amber A" })
        val b = TestDevice(account, isRemoteSigner = true, defaultLabel = { "Regent B" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        // 1. Latch-controlled per-session single-flight: concurrent onGiftWrap + tick() +
        //    runRemoteSignerRetryPass() while Welcome signing is in flight must invoke signer ONCE.
        val sessionIdB = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionIdB, "Regent B"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        val confirmWrapB = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        val signEntered = CompletableDeferred<Unit>()
        val allowSignProceed = CompletableDeferred<Unit>()
        val welcomeSealSignCalls = AtomicInteger(0)
        a.remoteSigner!!.beforeCall = { op, kind ->
            if (op == FakeRemoteNostrSigner.Op.SIGN && kind == SealEvent.KIND) {
                welcomeSealSignCalls.incrementAndGet()
                signEntered.complete(Unit)
                allowSignProceed.await()
            }
        }

        val aCursorB = a.acked.size
        val ingressJob = async(Dispatchers.Default) {
            a.router.onGiftWrapOutcome(confirmWrapB)
        }
        withTimeout(5_000L) { signEntered.await() }
        // Concurrent tick() and retry pass while first approval is mid-signer-RPC must NOT double-sign.
        val tickJob = async(Dispatchers.Default) { a.router.tick() }
        val retryJob = async(Dispatchers.Default) { a.router.runRemoteSignerRetryPass() }
        delay(50L)
        assertEquals(
            1,
            welcomeSealSignCalls.get(),
            "Per-session single-flight must prevent concurrent tick/retry from double-signing Welcome",
        )
        allowSignProceed.complete(Unit)
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, ingressJob.await())
        tickJob.await()
        retryJob.await()
        a.remoteSigner!!.recover()
        assertEquals(1, welcomeSealSignCalls.get(), "Welcome must be signed exactly once across concurrent callers")
        val publishedWelcomesB = a.ackedSlice(aCursorB).filterIsInstance<GiftWrapEvent>()
        assertEquals(1, publishedWelcomesB.size, "Exactly one link Welcome must be published")
        assertTrue(b.router.onGiftWrap(publishedWelcomesB.single()))
        val firstCommitB = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommitB))
        assertTrue(a.router.state.value.isLinked)
        assertTrue(b.router.state.value.isLinked)

        // 2. Unresolved PublishOutcome.UNKNOWN defers TTL expiry (even past +400s), AND unacknowledged
        //    Welcome after roster recovery stays armed in runRemoteSignerRetryPass() and restore!
        val c = TestDevice(account, isRemoteSigner = true, now = a.now + 10L, defaultLabel = { "Amber C" })
        c.engine.ensureRestored()
        val sessionIdC = c.router.startPairing()
        recordPublishedKeyPackage(a, c.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(c.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionIdC, "Amber C"))
        assertTrue(c.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(c.router.confirmNewDevice())
        val confirmWrapC = c.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        a.allowAck = false
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGiftWrapOutcome(confirmWrapC))
        val persistedApprovalC = a.stores.loadPendingPairingApprovals().single()
        val persistedWelcomeC = a.stores.loadPendingLinkWelcomes().single()
        assertEquals(
            persistedWelcomeC.eventId,
            persistedApprovalC.pendingWelcomeEventId,
            "Durable PendingApproval shard must persist its bound pendingWelcomeEventId",
        )

        // Advance past the 300s approval TTL while the Add publish obligation is still UNKNOWN:
        // neither approval nor PendingLinkWelcome may be expired!
        a.now += 400L
        a.router.tick()
        assertEquals(
            1,
            a.stores.loadPendingPairingApprovals().size,
            "Unresolved PublishOutcome.UNKNOWN must defer PendingApproval TTL expiry",
        )
        assertEquals(
            1,
            a.stores.loadPendingLinkWelcomes().size,
            "Unresolved PublishOutcome.UNKNOWN must defer PendingLinkWelcome expiry",
        )

        // Now allow ONLY GroupEvent (Add commit) to ack while dropping GiftWrapEvent (Welcome) acks:
        // roster installs C, approval completes, PendingLinkWelcome remains un-acked, and retry pump stays armed!
        a.allowAck = true
        a.allowAckFilter = { event -> event !is GiftWrapEvent }
        a.router.tick()
        assertNotNull(a.groups.roster()?.device(c.groups.trust().ownSlot))
        assertTrue(a.stores.loadPendingPairingApprovals().isEmpty())
        assertEquals(
            1,
            a.stores.loadPendingLinkWelcomes().size,
            "Unacknowledged Welcome must stay persisted after roster recovery",
        )
        val retryDelayWithUnackedWelcome = a.router.runRemoteSignerRetryPass()
        assertNotNull(
            retryDelayWithUnackedWelcome,
            "runRemoteSignerRetryPass() must stay armed while PendingLinkWelcome is unacknowledged",
        )

        // Cold restart while PendingLinkWelcome is still un-acked: restorePendingPairingContinuationsForRestore()
        // must return true so MarmotEngine arms the retry pump!
        a.engine.awaitDrained()
        val aRestarted = TestDevice(
            accountKeys = account,
            isRemoteSigner = true,
            now = a.now + 5L,
            defaultLabel = { "Amber A" },
            existingDb = a.db,
        )
        aRestarted.allowAck = false
        aRestarted.engine.ensureRestored()
        assertTrue(
            aRestarted.router.restorePendingPairingContinuationsForRestore(),
            "Startup restore must detect unacknowledged PendingLinkWelcome",
        )
        val aRestartedCursor = aRestarted.acked.size
        aRestarted.allowAck = true
        val delayAfterWelcomeAck = aRestarted.router.runRemoteSignerRetryPass()
        assertNull(delayAfterWelcomeAck, "Retry pump should go idle once Welcome is acknowledged")
        assertTrue(aRestarted.stores.loadPendingLinkWelcomes().isEmpty())
        val welcomeWrapC = aRestarted.ackedSlice(aRestartedCursor).filterIsInstance<GiftWrapEvent>().single()
        assertTrue(c.router.onGiftWrap(welcomeWrapC))
        val firstCommitC = c.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(aRestarted.router.onGroupEvent(firstCommitC))
        assertTrue(c.router.state.value.isLinked)

        // 3. Cold restart after savePendingLinkWelcome BEFORE applyStaged (no pending obligation,
        //    not in roster): stale bound W1 MUST be scrubbed before restaging C2/W2 so only W2 flushes!
        val d = TestDevice(account, isRemoteSigner = true, now = aRestarted.now + 10L, defaultLabel = { "Amber D" })
        d.engine.ensureRestored()
        val sessionIdD = d.router.startPairing()
        recordPublishedKeyPackage(aRestarted, d.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(aRestarted.router.onGiftWrap(d.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(d.router.onGiftWrap(aRestarted.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(aRestarted.router.onGiftWrap(d.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(aRestarted.router.confirmExistingDevice(sessionIdD, "Amber D"))
        assertTrue(d.router.onGiftWrap(aRestarted.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(d.router.confirmNewDevice())
        val confirmWrapD = d.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // Simulate signer failing on first attempt so PendingApproval is persisted cleanly, then inject
        // a stale bound PendingLinkWelcome W1 (modeling crash right after savePendingLinkWelcome before applyStaged).
        aRestarted.remoteSigner!!.failOnly(
            op = FakeRemoteNostrSigner.Op.SIGN,
            kind = SealEvent.KIND,
            error = SignerExceptions.TimedOutException("simulated crash window"),
        )
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, aRestarted.router.onGiftWrapOutcome(confirmWrapD))
        val approvalD = aRestarted.stores.loadPendingPairingApprovals().single()
        val groupId = assertNotNull(aRestarted.groups.deviceGroupNostrId())
        val epochBeforeD = assertNotNull(aRestarted.manager.groupManager.getGroup(groupId)?.epoch)
        val staleWelcomeW1Id = "7".repeat(64)
        aRestarted.stores.savePendingLinkWelcome(
            PendingLinkWelcome(
                eventId = staleWelcomeW1Id,
                nostrGroupId = groupId,
                minEpoch = epochBeforeD + 1L,
                relays = listOf("wss://relay.invalid"),
                expiresAt = aRestarted.now + 300L,
                eventJson = confirmWrapD.toJson(),
            ),
        )
        aRestarted.stores.savePendingPairingApproval(approvalD.copy(pendingWelcomeEventId = staleWelcomeW1Id))

        aRestarted.engine.awaitDrained()
        val aRestarted2 = TestDevice(
            accountKeys = account,
            isRemoteSigner = true,
            now = aRestarted.now + 20L,
            defaultLabel = { "Amber A" },
            existingDb = a.db,
        )
        aRestarted2.engine.ensureRestored()
        assertTrue(aRestarted2.router.restorePendingPairingContinuationsForRestore())
        val aCursorD = aRestarted2.acked.size
        aRestarted2.router.tick()
        val publishedWelcomesD = aRestarted2.ackedSlice(aCursorD).filterIsInstance<GiftWrapEvent>()
        assertEquals(
            1,
            publishedWelcomesD.size,
            "Cold restart after pre-applyStaged crash must scrub stale W1 and publish ONLY fresh W2",
        )
        assertFalse(
            publishedWelcomesD.any { it.id == staleWelcomeW1Id },
            "Stale unbound Welcome W1 must never be published after restaging",
        )
        assertTrue(d.router.onGiftWrap(publishedWelcomesD.single()))
        val firstCommitD = d.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(aRestarted2.router.onGroupEvent(firstCommitD))
        assertTrue(d.router.state.value.isLinked)
    }
}
