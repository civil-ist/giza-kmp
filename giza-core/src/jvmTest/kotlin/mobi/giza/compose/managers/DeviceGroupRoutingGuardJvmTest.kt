package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.crypto.xwing.XWing
import com.vitorpamplona.marmot.MarmotWelcomeSender
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.NostrWelcomeWrapKeyV1
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.devicePairing.ConfirmedLink
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageRotationManager
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.mip02Welcome.WelcomeGiftWrap
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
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
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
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
            scope.cancelAndJoin()
        }
    }

    @Test
    fun kind442WelcomeTargetingLinkOrPendingRefIsHiddenWithoutMutatingRotationStore() = runBlocking<Unit> {
        val owner = signer.pubKey
        val stores = DeviceGroupStores(db, owner)
        val rotation = KeyPackageRotationManager(stores.keyPackageRotation, CurrentProfileGroupFactory.DEVICE_GROUP_SUPPORTED_COMPONENTS)
        val linkBundle = rotation.generateCurrentProfileKeyPackage(signer)
        rotation.recordPublishedEventId(KeyPackageUtils.PRIMARY_SLOT, "2".repeat(64))
        val linkRefHex = linkBundle.keyPackage.reference().toHexKey()
        val otherBundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = signer,
            lastResort = true,
            ciphersuite = MlsCiphersuite.DEFAULT,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
            joinsFromTreeReference = false,
            welcomeWrapKey = XWing.generateKeyPair(),
        ) { emptyList() }
        val inviter = NostrSignerInternal(KeyPair())
        val group = CurrentProfileGroupFactory.createGroup(
            signer = inviter,
            nostrGroupId = ByteArray(32) { 0x33 },
            relays = listOf("ws://127.0.0.1:8080"),
            supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
        )
        val linkWelcomeBytes = checkNotNull(group.addMember(linkBundle.keyPackage.toTlsBytes()).welcomeBytes)
        val otherWelcomeBytes = checkNotNull(group.addMember(otherBundle.keyPackage.toTlsBytes()).welcomeBytes)

        val hiddenPqWrap = WelcomeGiftWrap.wrapPqForRecipient(
            mlsWelcome = linkWelcomeBytes,
            wrapKey = (NostrWelcomeWrapKeyV1.presenceIn(linkBundle.keyPackage) as NostrWelcomeWrapKeyV1.Presence.Present).key,
            keyPackageRef = linkBundle.keyPackage.reference(),
            recipientPubKey = owner,
        )
        val unrelatedPqWrap = WelcomeGiftWrap.wrapPqForRecipient(
            mlsWelcome = otherWelcomeBytes,
            wrapKey = (NostrWelcomeWrapKeyV1.presenceIn(otherBundle.keyPackage) as NostrWelcomeWrapKeyV1.Presence.Present).key,
            keyPackageRef = otherBundle.keyPackage.reference(),
            recipientPubKey = owner,
        )

        stores.trust.save(
            DeviceGroupTrust(
                ownSlot = "b".repeat(64),
                pendingLink = DeviceGroupTrust.PendingLink(
                    link = ConfirmedLink(
                        sessionId = "1".repeat(64),
                        keyPackageEventId = "2".repeat(64),
                        keyPackageRef = linkRefHex,
                        deviceGroupId = "3".repeat(32),
                        welcomeSenderKey = "4".repeat(64),
                        existingDeviceSlot = "5".repeat(64),
                    ),
                    waitUntil = TimeUtils.now() + 600,
                ),
            ),
        )

        val snapshotBefore = assertNotNull(stores.keyPackageRotation.load())
        assertTrue(DeviceGroupRoutingGuard.isHiddenWrap(db, owner, hiddenPqWrap, signer))
        assertFalse(DeviceGroupRoutingGuard.isHiddenWrap(db, owner, unrelatedPqWrap, signer))
        val snapshotAfter = assertNotNull(stores.keyPackageRotation.load())
        assertTrue(snapshotBefore.contentEquals(snapshotAfter), "Routing guard must be strictly read-only")

        // Move destination reference also matches read-only hidden classification without mutating storage.
        stores.trust.save(
            DeviceGroupTrust(
                ownSlot = "b".repeat(64),
                trustedGroupId = "4".repeat(32),
                trustedNostrGroupId = "5".repeat(64),
                move = DeviceGroupTrust.Move(
                    groupId = "3".repeat(32),
                    nostrGroupId = "6".repeat(64),
                    tagSigningSeed = "7".repeat(64),
                    linkedKeyPackageRef = linkRefHex,
                ),
            ),
        )
        assertTrue(DeviceGroupRoutingGuard.isHiddenWrap(db, owner, hiddenPqWrap, signer))
        assertFalse(DeviceGroupRoutingGuard.isHiddenWrap(db, owner, unrelatedPqWrap, signer))

        // Corrupt rotation snapshot fails closed to NotHidden / false without crashing or overwriting the blob.
        val corruptBytes = byteArrayOf(0x00, 0x05, 0x01)
        db.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, "key_package_rotation", corruptBytes))
        assertEquals(
            DeviceGroupRoutingGuard.HiddenWrapClassification.NotHidden,
            DeviceGroupRoutingGuard.classifyHiddenWrap(db, owner, hiddenPqWrap, signer),
        )
        assertFalse(DeviceGroupRoutingGuard.isHiddenWrap(db, owner, hiddenPqWrap, signer))
        assertTrue(corruptBytes.contentEquals(assertNotNull(stores.keyPackageRotation.load())))
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun absentEngineKind442PendingLinkWelcomeDefersToStoreAndJoinsOnRestore() = runBlocking<Unit> {
        val account = KeyPair()
        val accountSigner = NostrSignerInternal(account)
        val owner = account.pubKey.toHexKey()
        val relay = NormalizedRelayUrl("wss://relay.invalid")
        val dbA = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ackedA = mutableListOf<Event>()
            val storesA = DeviceGroupStores(dbA, owner)
            val engineA = MarmotEngine(
                database = dbA,
                deviceStores = storesA,
                managerFactory = { store, obligations ->
                    MarmotManager(
                        signer = accountSigner,
                        store = store,
                        messageStore = null,
                        keyPackageStore = storesA.keyPackageRotation,
                        publisher = MarmotPublisher { event, _ ->
                            ackedA += event
                            true
                        },
                        publishObligationStore = obligations,
                        deviceGroupConfig = storesA.config(listOf(relay.url)),
                    )
                },
            )
            engineA.ensureRestored()

            val ackedB = mutableListOf<Event>()
            val storesB = DeviceGroupStores(db, owner)
            val engineB = MarmotEngine(
                database = db,
                deviceStores = storesB,
                managerFactory = { store, obligations ->
                    MarmotManager(
                        signer = accountSigner,
                        store = store,
                        messageStore = null,
                        keyPackageStore = storesB.keyPackageRotation,
                        publisher = MarmotPublisher { event, _ ->
                            ackedB += event
                            true
                        },
                        publishObligationStore = obligations,
                        deviceGroupConfig = storesB.config(listOf(relay.url)),
                    )
                },
            )
            engineB.ensureRestored()

            val routerA = assertNotNull(engineA.deviceGroupRouter)
            val routerB = assertNotNull(engineB.deviceGroupRouter)
            val sessionId = routerB.startPairing()
            val linkKpEvent = ackedB.filterIsInstance<KeyPackageEvent>().last()
            val linkKeyPackage = KeyPackageUtils.decodeKeyPackage(Base64.decode(linkKpEvent.content))

            val profileEventId = owner.take(32).padEnd(64, 'c')
            dbA.nostrEventDao().upsert(
                NostrEvent(id = profileEventId, pubKey = owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
            )
            dbA.profileDao().upsert(Profile(publicKey = owner, userName = "dev", nostrEventId = profileEventId))
            dbA.nostrEventDao().upsert(
                NostrEvent(
                    id = linkKpEvent.id,
                    pubKey = linkKpEvent.pubKey,
                    kind = linkKpEvent.kind,
                    tags = linkKpEvent.tags,
                    content = linkKpEvent.content,
                    sig = linkKpEvent.sig,
                    createdAt = Instant.fromEpochSeconds(linkKpEvent.createdAt),
                ),
            )
            dbA.marmotKeyPackageDao().upsert(
                MarmotKeyPackage(id = linkKpEvent.id, publicKey = owner, tlsEncodedMarmotKeyPackage = Base64.decode(linkKpEvent.content)),
            )

            assertTrue(routerA.onGiftWrap(ackedB.last { it is GiftWrapEvent } as GiftWrapEvent))
            assertTrue(routerB.onGiftWrap(ackedA.last { it is GiftWrapEvent } as GiftWrapEvent))
            assertTrue(routerA.onGiftWrap(ackedB.last { it is GiftWrapEvent } as GiftWrapEvent))
            assertTrue(routerA.confirmExistingDevice(sessionId))
            assertTrue(routerB.onGiftWrap(ackedA.last { it is GiftWrapEvent } as GiftWrapEvent))
            assertTrue(routerB.confirmNewDevice())
            assertTrue(routerA.onGiftWrap(ackedB.last { it is GiftWrapEvent } as GiftWrapEvent))

            val a444Wrap = ackedA.last { it is GiftWrapEvent } as GiftWrapEvent
            val inner444 = assertNotNull(DeviceGroupDelivery.unwrapWelcome(a444Wrap, accountSigner))
            val groupId = assertNotNull(engineA.manager!!.deviceGroups!!.deviceGroupNostrId())
            val pqWrap = MarmotWelcomeSender(accountSigner).wrapWelcomeBytes(
                welcomeBytes = Base64.decode(inner444.welcomeBase64()),
                recipientPubKey = owner,
                keyPackageEventId = linkKpEvent.id,
                relays = listOf(relay),
                nostrGroupId = groupId,
                keyPackage = linkKeyPackage,
            ).giftWrapEvent

            // Retire B so no owner engine is mounted when the kind-442 link Welcome arrives.
            engineB.cancelForWipe()
            assertEquals(null, db.deviceGroupOwner)

            val syncReq = SynchronizeNostrEventRequest(
                id = "absent-engine-pq-welcome",
                relayURL = relay.url,
                synchronizationFilters = emptyArray(),
                purpose = "test-absent-engine",
                level = 0,
            )
            db.synchronizeNostrEventRequestDao().insert(listOf(syncReq))
            val repo = DatabaseNostrRepository(db, scope, MutableStateFlow(null))
            repo.saveNostrEvent(
                nostrEvent = NostrEvent(
                    id = pqWrap.id,
                    pubKey = pqWrap.pubKey,
                    kind = pqWrap.kind,
                    tags = pqWrap.tags,
                    content = pqWrap.content,
                    sig = pqWrap.sig,
                    createdAt = Instant.fromEpochSeconds(pqWrap.createdAt),
                ),
                synchronizeNostrEventRequest = syncReq,
                synchronizationRelayURLs = listOf(relay.url),
                activeKeyPair = account,
            )

            assertNull(db.nostrEventDao().getNostrEventById(pqWrap.id))
            assertEquals("processed", db.synchronizeNostrEventRequestDao().getAll().single { it.id == syncReq.id }.status)
            assertEquals(listOf(pqWrap.id), DeviceGroupStores(db, owner).loadPendingInboundLinkWelcomes().map { it.eventId })

            // Install fresh owner engine and restore: must join automatically, complete first commit, and clear deferred copy.
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = Any(),
                factory = { database ->
                    var isActive: () -> Boolean = { true }
                    val freshStores = DeviceGroupStores(database, owner) { isActive() }
                    MarmotEngine(
                        database = database,
                        deviceStores = freshStores,
                        managerFactory = { store, obligations ->
                            MarmotManager(
                                signer = accountSigner,
                                store = store,
                                messageStore = null,
                                keyPackageStore = freshStores.keyPackageRotation,
                                publisher = MarmotPublisher { _, _ -> true },
                                publishObligationStore = obligations,
                                deviceGroupConfig = freshStores.config(listOf(relay.url)),
                            )
                        },
                    ).also { created -> isActive = { created.isActive } }
                },
            )
            db.marmotEngine.ensureRestored()

            val restoredRouter = assertNotNull(db.marmotEngine.deviceGroupRouter)
            assertTrue(restoredRouter.state.value.isLinked)
            assertFalse(assertNotNull(db.marmotEngine.manager?.deviceGroups).firstCommitDue())
            assertTrue(DeviceGroupStores(db, owner).loadPendingInboundLinkWelcomes().isEmpty())
            assertTrue(db.chatRoomDao().getChatRoomListByUserPublicKey(owner).isEmpty())
        } finally {
            scope.cancelAndJoin()
            dbA.close()
        }
    }
}
