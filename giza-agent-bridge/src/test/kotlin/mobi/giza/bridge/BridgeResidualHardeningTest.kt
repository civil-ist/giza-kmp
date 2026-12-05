package mobi.giza.bridge

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.routingId

@OptIn(ExperimentalEncodingApi::class)
class BridgeResidualHardeningTest {

    private class ScriptedTransport : BridgeNostrTransport {
        val published = CopyOnWriteArrayList<Pair<Event, List<String>>>()
        var publishHandler: suspend (Event, List<String>) -> BridgePublishOutcome = { _, relays ->
            val list = relays.toList()
            BridgePublishOutcome(
                acceptedCount = list.size,
                relayResults = list.map { BridgeRelayPublishResult(it, BridgeRelayPublishStatus.ACCEPTED) },
            )
        }

        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit

        override suspend fun publish(event: Event, relays: Collection<String>, signer: NostrSigner?): Int =
            publishWithOutcome(event, relays, signer).acceptedCount

        override suspend fun publishWithOutcome(
            event: Event,
            relays: Collection<String>,
            signer: NostrSigner?,
        ): BridgePublishOutcome {
            val targetList = relays.toList()
            published += event to targetList
            return publishHandler(event, targetList)
        }

        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: NostrSigner?,
            onReconnect: (suspend () -> Unit)?,
            onEvent: suspend (Event) -> Unit,
        ) = Unit

        override suspend fun removeSubscription(subscriptionId: String) = Unit
        override suspend fun close() = Unit
    }

    private fun KeyPackageEvent.decodedKeyPackageTlsBytes(): ByteArray =
        KeyPackageUtils.decodeKeyPackage(Base64.decode(content)).toTlsBytes()

    private suspend fun encryptGroupMessage(group: MlsGroup, rumor: Event): GroupEvent =
        NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(
                encryptedContentBase64 = GroupEventEncryption.encrypt(
                    group.encrypt(MarmotAppEvent.fromEvent(rumor).encodeToPayload()),
                    group.exporterSecret(),
                ),
                nostrGroupId = group.routingId(),
            ),
        )

    private suspend fun buildGiftWrappedWelcome(
        inviter: NostrSignerInternal,
        recipientPubkey: HexKey,
        welcomeBytes: ByteArray,
        keyPackageEventId: HexKey,
        relays: List<String>,
    ): GiftWrapEvent {
        val now = TimeUtils.now()
        val rumor = RumorAssembler.assembleRumor(
            pubKey = inviter.pubKey.lowercase(),
            ev = EventTemplate<Event>(
                createdAt = now,
                kind = WelcomeEvent.KIND,
                tags = arrayOf(
                    arrayOf("e", keyPackageEventId),
                    arrayOf("relays") + relays.toTypedArray(),
                ),
                content = Base64.encode(welcomeBytes),
            ),
        )
        val seal = SealEvent.create(event = rumor, encryptTo = recipientPubkey, signer = inviter)
        return GiftWrapEvent.create(seal, recipientPubkey)
    }

    /**
     * R1: Settled command approvals must never be reopened after prompt-history eviction,
     * cold restart reconciliation, or in-process flush of a remaining pending relay — even if
     * a crash prevented clearing the embedded `approvalPrompt` on the outbound row.
     */
    @Test
    fun `settled command approval cannot be reopened after history eviction, restart, and remaining-relay flush`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-r1-tombstone-")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val relay1 = "wss://relay1.civil.ist"
            val relay2 = "wss://relay2.civil.ist"
            val config = BridgeProfileConfig(
                name = "r1-agent",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay1, relay2),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )

            val transport1 = ScriptedTransport()
            val delivered1 = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine1 = BridgeProfileEngine(
                config = config,
                transport = transport1,
                onInboundMessage = { delivered1 += it; true },
            )
            val kp = assertNotNull(engine1.ensureActiveKeyPackage())
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay1, relay2),
                profile = GroupProfileV1(name = "R1 Room", description = ""),
            )
            val add = kemalGroup.addMember(kp.decodedKeyPackageTlsBytes())
            val roomId = kemalGroup.roomId().lowercase()
            assertNotNull(
                engine1.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = kemal,
                        recipientPubkey = engine1.pubkeyHex,
                        welcomeBytes = add.welcomeBytes!!,
                        keyPackageEventId = kp.id,
                        relays = listOf(relay1, relay2),
                    ),
                ),
            )

            // 1. Send approval prompt to [relay1, relay2]: relay1 accepts, relay2 times out so the
            //    outbound row stays in `pendingPublishes` for relay2.
            transport1.publishHandler = { _, targets ->
                BridgePublishOutcome(
                    acceptedCount = if (relay1 in targets) 1 else 0,
                    timedOutCount = if (relay2 in targets) 1 else 0,
                    relayResults = targets.map { r ->
                        if (r == relay1) {
                            BridgeRelayPublishResult(r, BridgeRelayPublishStatus.ACCEPTED)
                        } else {
                            BridgeRelayPublishResult(r, BridgeRelayPublishStatus.AMBIGUOUS, "ok-timeout")
                        }
                    },
                )
            }
            val now = TimeUtils.now()
            val farExpiry = now + 3600L
            val sentPrompt = engine1.sendMessageWithReceipt(
                roomId = roomId,
                text = "Approve deploy?",
                approval = BridgeApprovalPrompt(
                    requestId = "req-r1-once",
                    command = "deploy prod",
                    reason = "release",
                    choices = listOf("once", "deny"),
                    expiresAt = farExpiry,
                ),
            )
            val originalPendingRow = engine1.stateStore.pendingPublishes().single { it.eventId == sentPrompt.groupEvent.id }
            assertEquals(listOf(relay2), originalPendingRow.relays)
            val originalEmbeddedPrompt = assertNotNull(originalPendingRow.approvalPrompt)

            // 2. Human settles the prompt once -> settled delivery recorded + tombstone persisted
            //    + embedded recovery copy stripped from pending outbound row.
            val firstReplyRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = now + 1,
                    kind = ChatEvent.KIND,
                    tags = arrayOf(
                        arrayOf("e", sentPrompt.rumorId, "", "reply"),
                        arrayOf("p", engine1.pubkeyHex),
                        arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, "req-r1-once", "once"),
                    ),
                    content = "once",
                ),
            )
            engine1.handleGroupEvent(encryptGroupMessage(kemalGroup, firstReplyRumor))
            assertEquals(1, delivered1.count { it.approvalReply?.requestId == "req-r1-once" })
            assertTrue(engine1.stateStore.isApprovalPromptSettled(sentPrompt.rumorId))
            assertNull(
                engine1.stateStore.pendingPublishes().single { it.eventId == sentPrompt.groupEvent.id }.approvalPrompt,
                "Settlement must strip embedded recovery prompt from pending outbound row",
            )

            // 3. Simulate worst-case crash where bridge-state.json still retained the embedded
            //    unsettled prompt on the pending relay2 row, then evict the settled prompt from
            //    the 512-entry `approvalPrompts` window with 515 newer settled prompts.
            engine1.stateStore.enqueuePendingPublish(originalPendingRow.copy(approvalPrompt = originalEmbeddedPrompt))
            for (i in 1..515) {
                val fillerPrompt = StoredApprovalPrompt(
                    roomId = roomId,
                    agentPubkey = engine1.pubkeyHex,
                    requestId = "req-filler-$i",
                    promptEventId = i.toString(16).padStart(64, '0'),
                    commandHash = BridgeProfileEngine.sha256Hex("cmd-$i"),
                    choices = listOf("once", "deny"),
                    createdAt = now,
                    expiresAt = now + 120L,
                    settled = true,
                    settledBy = kemalHex,
                    settledChoice = "once",
                    settledEventId = (i + 10_000).toString(16).padStart(64, '0'),
                )
                engine1.stateStore.saveApprovalPrompt(fillerPrompt, nowEpochSec = now + 2)
            }
            assertTrue(
                engine1.stateStore.approvalPrompts().none { it.promptEventId.equals(sentPrompt.rumorId, ignoreCase = true) },
                "Settled prompt must have been evicted from the bounded 512-entry prompt window",
            )
            assertTrue(
                sentPrompt.rumorId.lowercase() in engine1.stateStore.settledApprovalTombstones(),
                "Unexpired settlement tombstone must survive prompt-window eviction",
            )

            // 4. Cold-restart engine: startup reconciliation MUST NOT resurrect the settled prompt
            //    (and must strip the stale embedded copy).
            val transport2 = ScriptedTransport()
            val delivered2 = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine2 = BridgeProfileEngine(
                config = config,
                transport = transport2,
                onInboundMessage = { delivered2 += it; true },
            )
            assertTrue(
                engine2.stateStore.approvalPrompts().none { it.promptEventId.equals(sentPrompt.rumorId, ignoreCase = true) },
                "Restart reconciliation must NEVER resurrect a tombstoned settled prompt",
            )
            assertTrue(engine2.stateStore.isApprovalPromptSettled(sentPrompt.rumorId))

            // Also re-inject embedded prompt in-process before flush to verify flush-time
            // `ensureApprovalPromptPersisted` refuses resurrection too.
            engine2.stateStore.enqueuePendingPublish(originalPendingRow.copy(approvalPrompt = originalEmbeddedPrompt))
            assertEquals(1, engine2.flushPendingPublishes(), "Remaining relay2 publish should drain cleanly")
            assertTrue(engine2.stateStore.pendingPublishes().isEmpty())
            assertTrue(
                engine2.stateStore.approvalPrompts().none { it.promptEventId.equals(sentPrompt.rumorId, ignoreCase = true) },
                "Flush-time prompt reconciliation must NEVER resurrect a tombstoned settled prompt",
            )

            // 5. Attempt a second decision reply while the original prompt expiry is still valid -> MUST be rejected!
            val secondReplyRumor = RumorAssembler.assembleRumor(
                pubKey = kemalHex,
                ev = EventTemplate(
                    createdAt = now + 5,
                    kind = ChatEvent.KIND,
                    tags = arrayOf(
                        arrayOf("e", sentPrompt.rumorId, "", "reply"),
                        arrayOf("p", engine2.pubkeyHex),
                        arrayOf(BridgeProfileEngine.APPROVAL_REPLY_TAG_NAME, "req-r1-once", "deny"),
                    ),
                    content = "deny",
                ),
            )
            engine2.handleGroupEvent(encryptGroupMessage(kemalGroup, secondReplyRumor))
            assertTrue(
                delivered2.none { it.approvalReply?.requestId == "req-r1-once" },
                "Second decision reply for already-settled prompt must be rejected after eviction + restart + flush",
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * R2: Rotating `GIZA_PRIVATE_KEY` on reload must quarantine old-identity state instead of
     * republishing the old identity's KeyPackage, must publish a fresh KeyPackage authored by
     * the new identity, and must accept new Welcomes addressed to the new identity.
     */
    @Test
    fun `key-rotation reload quarantines old-identity state, publishes new identity KeyPackage, and accepts invites`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-r2-rotation-")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val oldKey = KeyPair()
            val newKey = KeyPair()
            val relay = "wss://relay.twentyone.ist"

            val oldConfig = BridgeProfileConfig(
                name = "rot-agent",
                privateKeyHex = oldKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )
            val oldTransport = ScriptedTransport()
            val oldEngine = BridgeProfileEngine(
                config = oldConfig,
                transport = oldTransport,
                onInboundMessage = { true },
            )
            val (oldStatus, oldStartupEvents) = oldEngine.prepareStart()
            oldEngine.publishEvents(oldStartupEvents)
            val oldKpEvent = assertNotNull(oldStartupEvents.singleOrNull { it.kind == KeyPackageEvent.KIND })
            assertEquals(oldEngine.pubkeyHex, oldKpEvent.pubKey.lowercase())
            assertTrue(oldStatus.keyPackageValid)
            // Persist a history entry + frost file under old identity to verify full sibling quarantine.
            oldEngine.historyStore.record(
                BridgeStoredMessage(
                    roomId = "11".repeat(32),
                    routingId = "22".repeat(32),
                    isDm = true,
                    eventId = "33".repeat(32),
                    senderPubkey = kemalHex,
                    createdAt = TimeUtils.now(),
                    text = "old identity message",
                ),
            )
            oldEngine.frostStore.saveDkg(
                StoredDkgSession(
                    id = "44".repeat(32),
                    transport = BridgeFrostTransportKind.NIP17,
                    chatRoomId = "old-room",
                    coordinatorPubkey = oldEngine.pubkeyHex,
                    threshold = 2,
                    participants = listOf(oldEngine.pubkeyHex, kemalHex).sorted(),
                    hostPublicKey = oldEngine.frostEngine.hostPublicKeyHex,
                    round1Random = "55".repeat(32),
                    round2AuxRandom = "66".repeat(32),
                    approved = true,
                    stage = BridgeDkgStage.COLLECTING_HOST_KEYS,
                ),
            )
            oldEngine.stop()

            // Reload same stateDir with rotated GIZA_PRIVATE_KEY.
            val newConfig = oldConfig.copy(privateKeyHex = newKey.privKey!!.toHexKey())
            val newTransport = ScriptedTransport()
            val newEngine = BridgeProfileEngine(
                config = newConfig,
                transport = newTransport,
                onInboundMessage = { true },
            )
            val quarantineDir = assertNotNull(
                newEngine.stateStore.quarantinedIdentityDir,
                "Old-identity state must be quarantined on key rotation",
            )
            assertTrue(Files.isDirectory(quarantineDir))
            assertTrue(Files.isRegularFile(quarantineDir.resolve("bridge-state.json")))
            assertTrue(Files.isRegularFile(quarantineDir.resolve("frost-state.json")))
            assertTrue(Files.isRegularFile(quarantineDir.resolve("message-history.json")))
            assertTrue(newEngine.frostStore.allDkg().isEmpty(), "Old-identity DKG sessions must not leak into new identity")
            assertTrue(
                newEngine.historyStore.query("11".repeat(32), limit = 10).messages.isEmpty(),
                "Old-identity history must not leak into new identity",
            )

            // Startup publishes ONLY a fresh KeyPackage authored & signed by the NEW identity.
            val (newStatus, newStartupEvents) = newEngine.prepareStart()
            newEngine.publishEvents(newStartupEvents)
            val newKpEvents = newStartupEvents.filter { it.kind == KeyPackageEvent.KIND }
            assertEquals(1, newKpEvents.size)
            val newKp = newKpEvents.single()
            assertEquals(newEngine.pubkeyHex, newKp.pubKey.lowercase())
            assertTrue(newKp.verify())
            assertTrue(newKp.id != oldKpEvent.id, "Must not republish old identity KeyPackage event")
            assertTrue(newStatus.keyPackageValid)
            assertTrue(
                newTransport.published.none { it.first.id == oldKpEvent.id },
                "Old identity KeyPackage must NEVER be published after key rotation",
            )
            assertTrue(
                newEngine.stateStore.allBundles().all { it.matchesOwner(newEngine.pubkeyHex) },
                "Every active bundle must match new identity",
            )

            // Verify invite acceptance works cleanly using the new identity's published KeyPackage.
            val typedNewKp = KeyPackageEvent(
                id = newKp.id,
                pubKey = newKp.pubKey,
                createdAt = newKp.createdAt,
                tags = newKp.tags,
                content = newKp.content,
                sig = newKp.sig,
            )
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Post-Rotation DM", description = ""),
            )
            val addNew = kemalGroup.addMember(typedNewKp.decodedKeyPackageTlsBytes())
            val joined = assertNotNull(
                newEngine.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = kemal,
                        recipientPubkey = newEngine.pubkeyHex,
                        welcomeBytes = addNew.welcomeBytes!!,
                        keyPackageEventId = typedNewKp.id,
                        relays = listOf(relay),
                    ),
                ),
                "Rotated profile must accept Welcomes created with its new KeyPackage",
            )
            assertEquals(kemalGroup.roomId().lowercase(), joined.roomId)

            // Also verify defense-in-depth if a foreign-authored bundle is injected directly into
            // a live store (without rotating the directory): ensureActiveKeyPackage strips it and
            // mints a valid current-identity bundle instead of republishing the foreign bundle.
            val foreignSigner = NostrSignerInternal(KeyPair())
            val foreignBundle = CurrentProfileGroupFactory.createKeyPackage(foreignSigner)
            val foreignEvent: KeyPackageEvent = foreignSigner.sign(
                KeyPackageEvent.buildCurrentProfileFrom(
                    keyPackage = foreignBundle.keyPackage,
                    dTagSlot = KeyPackageUtils.generateRandomDTag(),
                    clientName = "foreign-test",
                    createdAt = TimeUtils.now(),
                ),
            )
            newEngine.stateStore.saveBundle(
                StoredKeyPackageBundle(
                    eventId = foreignEvent.id,
                    dTag = "foreign-slot",
                    keyPackageTlsHex = foreignBundle.keyPackage.toTlsBytes().toHexKey(),
                    initPrivateKeyHex = foreignBundle.initPrivateKey.toHexKey(),
                    encryptionPrivateKeyHex = foreignBundle.encryptionPrivateKey.toHexKey(),
                    signaturePrivateKeyHex = foreignBundle.signaturePrivateKey.toHexKey(),
                    createdAt = TimeUtils.now(),
                    consumed = false,
                    signedEventJson = foreignEvent.toJson(),
                ),
            )
            newTransport.published.clear()
            newEngine.ensureActiveKeyPackage()
            assertEquals(1, newTransport.published.size)
            assertEquals(newEngine.pubkeyHex, newTransport.published.single().first.pubKey.lowercase())
            assertTrue(newTransport.published.none { it.first.id == foreignEvent.id })
            assertTrue(newEngine.stateStore.allBundles().none { it.eventId == foreignEvent.id })

            // Also verify legacy pre-upgrade bridge-state.json lacking `owner_pubkey` still detects
            // old identity from its persisted KeyPackage bundle and quarantines on rotation.
            val legacyDir = Files.createTempDirectory("giza-bridge-r2-legacy-")
            try {
                val legacyOldKey = KeyPair()
                val legacyOldSigner = NostrSignerInternal(legacyOldKey)
                val legacyOldBundle = CurrentProfileGroupFactory.createKeyPackage(legacyOldSigner)
                val legacyOldEvent: KeyPackageEvent = legacyOldSigner.sign(
                    KeyPackageEvent.buildCurrentProfileFrom(
                        keyPackage = legacyOldBundle.keyPackage,
                        dTagSlot = KeyPackageUtils.generateRandomDTag(),
                        clientName = "legacy-bridge",
                        createdAt = TimeUtils.now(),
                    ),
                )
                // Write a legacy store without `ownerPubkey` passed to constructor.
                val legacyRawStore = BridgeMlsStateStore(legacyDir)
                legacyRawStore.saveBundle(
                    StoredKeyPackageBundle(
                        eventId = legacyOldEvent.id,
                        dTag = "legacy-slot",
                        keyPackageTlsHex = legacyOldBundle.keyPackage.toTlsBytes().toHexKey(),
                        initPrivateKeyHex = legacyOldBundle.initPrivateKey.toHexKey(),
                        encryptionPrivateKeyHex = legacyOldBundle.encryptionPrivateKey.toHexKey(),
                        signaturePrivateKeyHex = legacyOldBundle.signaturePrivateKey.toHexKey(),
                        createdAt = TimeUtils.now(),
                        consumed = false,
                        signedEventJson = legacyOldEvent.toJson(),
                    ),
                )
                val legacyRotatedTransport = ScriptedTransport()
                val legacyRotatedEngine = BridgeProfileEngine(
                    config = oldConfig.copy(
                        privateKeyHex = KeyPair().privKey!!.toHexKey(),
                        stateDir = legacyDir,
                    ),
                    transport = legacyRotatedTransport,
                    onInboundMessage = { true },
                )
                assertNotNull(
                    legacyRotatedEngine.stateStore.quarantinedIdentityDir,
                    "Legacy pre-upgrade state without owner_pubkey must still be quarantined on rotation",
                )
                val (_, rotatedEvents) = legacyRotatedEngine.prepareStart()
                val rotatedKp = assertNotNull(rotatedEvents.singleOrNull { it.kind == KeyPackageEvent.KIND })
                assertEquals(legacyRotatedEngine.pubkeyHex, rotatedKp.pubKey.lowercase())
                assertTrue(rotatedKp.id != legacyOldEvent.id)
            } finally {
                legacyDir.toFile().deleteRecursively()
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * R4: Stopping/reloading an engine right after durable approval/outbox commit and before
     * publication must wait for the entire send lifecycle to exit AND prevent the stopped engine
     * from deleting or mutating the shared state loaded by the replacement engine.
     */
    @Test
    fun `approval send stopped after durable commit before publish never mutates replacement engine state`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-r4-reload-fence-")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val relay = "wss://relay.twentyone.ist"
            val config = BridgeProfileConfig(
                name = "r4-agent",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )

            val transport1 = ScriptedTransport()
            val engine1 = BridgeProfileEngine(
                config = config,
                transport = transport1,
                onInboundMessage = { true },
            )
            val kp = assertNotNull(engine1.ensureActiveKeyPackage())
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "R4 Room", description = ""),
            )
            val add = kemalGroup.addMember(kp.decodedKeyPackageTlsBytes())
            val roomId = kemalGroup.roomId().lowercase()
            assertNotNull(
                engine1.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = kemal,
                        recipientPubkey = engine1.pubkeyHex,
                        welcomeBytes = add.welcomeBytes!!,
                        keyPackageEventId = kp.id,
                        relays = listOf(relay),
                    ),
                ),
            )
            transport1.published.clear()

            val postCommitReached = CompletableDeferred<Unit>()
            engine1.afterSendCommitBeforePublishForTest = {
                postCommitReached.complete(Unit)
                // Suspend strictly between durable commit and publish until stop() cancels us.
                CompletableDeferred<Unit>().await()
            }

            val sendOutcome = CompletableDeferred<Result<BridgeSentMessage>>()
            val sendJob = launch(Dispatchers.IO) {
                sendOutcome.complete(
                    runCatching {
                        engine1.sendMessageWithReceipt(
                            roomId = roomId,
                            text = "Approve R4?",
                            approval = BridgeApprovalPrompt(
                                requestId = "req-r4-fence",
                                command = "run-check",
                                reason = "ops",
                                choices = listOf("once", "deny"),
                                expiresAt = TimeUtils.now() + 600L,
                            ),
                        )
                    },
                )
            }

            withTimeout(5_000L) { postCommitReached.await() }
            // Stop while engine1 is deterministically paused between durable commit and publish.
            withTimeout(5_000L) { engine1.stop() }
            withTimeout(5_000L) { sendJob.join() }
            assertTrue(
                withTimeout(5_000L) { sendOutcome.await() }.isFailure,
                "Stopped send must fail instead of succeeding",
            )
            assertEquals(0, transport1.published.size, "Stopped engine must not publish after stop()")

            // Replacement engine loads the exact same directory AFTER stop() returned and must see
            // the intact durable outbox row + approval prompt (never deleted by the stopped engine).
            val transport2 = ScriptedTransport()
            val delivered2 = CopyOnWriteArrayList<BridgeInboundMessage>()
            val engine2 = BridgeProfileEngine(
                config = config,
                transport = transport2,
                onInboundMessage = { delivered2 += it; true },
            )
            assertEquals(1, engine2.stateStore.pendingPublishes().size, "Durable outbox row must survive stop/reload")
            val prompt = assertNotNull(
                engine2.stateStore.approvalPrompts().singleOrNull { it.requestId == "req-r4-fence" },
                "Durable approval prompt must survive stop/reload",
            )
            assertFalse(prompt.settled)
            assertEquals(1, engine2.flushPendingPublishes())
            assertEquals(1, transport2.published.size)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * R5: Resuming persisted DKG/FROST ceremonies after reload must reapply current allowlist and
     * identity authorization — never emitting rounds to revoked peers or advancing sessions
     * belonging to a rotated identity.
     */
    @Test
    fun `ceremony resume enforces reload allowlist revocation and current-key identity`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-r5-ceremony-auth-")
        try {
            val peerRevoked = NostrSignerInternal(KeyPair())
            val peerAllowed = NostrSignerInternal(KeyPair())
            val revokedHex = peerRevoked.pubKey.lowercase()
            val allowedHex = peerAllowed.pubKey.lowercase()
            val agentKey = KeyPair()
            val relay = "wss://relay.twentyone.ist"

            val initialConfig = BridgeProfileConfig(
                name = "r5-agent",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(revokedHex, allowedHex),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )

            // 1. Create an approved DKG session with `peerRevoked` whose host-key broadcast is
            //    deferred by protocol outbox capacity = 1, PLUS queue a pending NIP-17 gift wrap
            //    addressed to `peerRevoked`.
            val transport1 = ScriptedTransport()
            transport1.publishHandler = { _, targets ->
                BridgePublishOutcome(
                    acceptedCount = 0,
                    relayResults = targets.map {
                        BridgeRelayPublishResult(it, BridgeRelayPublishStatus.RETRYABLE_FAILURE, "rate-limited")
                    },
                )
            }
            val engine1 = BridgeProfileEngine(
                config = initialConfig,
                transport = transport1,
                onInboundMessage = { true },
                maxPendingOutboundProtocol = 1,
            )
            val dkgSessionId = RandomInstance.bytes(32).toHexKey()
            val proposalRumor = RumorAssembler.assembleRumor(
                pubKey = revokedHex,
                ev = EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = BridgeFrostProtocol.DKG_PROPOSAL,
                    tags = BridgeFrostProtocol.assembleDkgTags(
                        sessionId = dkgSessionId,
                        recipients = listOf(engine1.pubkeyHex),
                        threshold = 2,
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (TimeUtils.now() + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = "",
                ),
            )
            val proposalWrap = GiftWrapEvent.create(
                SealEvent.create(event = proposalRumor, encryptTo = engine1.pubkeyHex, signer = peerRevoked),
                engine1.pubkeyHex,
            )
            engine1.handleGiftWrap(proposalWrap)
            assertNotNull(engine1.frostStore.getDkg(dkgSessionId))

            // Fill the single protocol outbox slot with a NIP-17 gift wrap addressed to `peerRevoked`.
            val wrapToRevoked = GiftWrapEvent.create(
                SealEvent.create(
                    event = RumorAssembler.assembleRumor(
                        pubKey = engine1.pubkeyHex,
                        ev = EventTemplate<Event>(TimeUtils.now(), BridgeFrostProtocol.DKG_HOST_KEY, emptyArray(), "queued"),
                    ),
                    encryptTo = revokedHex,
                    signer = engine1.signer,
                ),
                revokedHex,
            )
            engine1.stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = wrapToRevoked.id,
                    eventJson = wrapToRevoked.toJson(),
                    relays = listOf(relay),
                    isProtocolEvent = true,
                ),
            )

            // Approve the DKG while outbox is full -> approved=true, host key deferred!
            val deferredDkg = engine1.approveDkg(dkgSessionId)
            assertTrue(deferredDkg.approved)
            assertFalse(engine1.pubkeyHex in deferredDkg.hostKeys)

            // Also persist a completed DKG key + deferred approved FROST signing session involving
            // `peerRevoked` so we verify FROST resume + explicit approve/decline revocation too.
            val completedDkgId = RandomInstance.bytes(32).toHexKey()
            val revokedHostPub = BridgeFrostProtocol.deriveHostPublicKey(peerRevoked.keyPair.privKey!!).value.toByteArray().toHexKey()
            val agentHostPub = engine1.frostEngine.hostPublicKeyHex
            val participantsSorted = listOf(engine1.pubkeyHex, revokedHex).sorted()
            val syntheticCompleteDkg = StoredDkgSession(
                id = completedDkgId,
                transport = BridgeFrostTransportKind.NIP17,
                chatRoomId = participantsSorted.joinToString(":"),
                coordinatorPubkey = revokedHex,
                threshold = 2,
                participants = participantsSorted,
                hostPublicKey = agentHostPub,
                round1Random = "11".repeat(32),
                round2AuxRandom = "22".repeat(32),
                approved = true,
                stage = BridgeDkgStage.COMPLETE,
                hostKeys = mapOf(engine1.pubkeyHex to agentHostPub, revokedHex to revokedHostPub),
                thresholdPublicKey = agentHostPub,
                secretShare = agentKey.privKey!!.toHexKey(),
                publicShares = listOf(agentHostPub, revokedHostPub),
                derivedRoomId = "33".repeat(32),
            )
            val selfSignerId = assertNotNull(syntheticCompleteDkg.participantIds()[engine1.pubkeyHex])
            val deferredFrostId = RandomInstance.bytes(32).toHexKey()
            engine1.frostStore.saveDkg(syntheticCompleteDkg)
            engine1.frostStore.saveFrost(
                StoredFrostSession(
                    id = deferredFrostId,
                    transport = BridgeFrostTransportKind.NIP17,
                    chatRoomId = participantsSorted.joinToString(":"),
                    coordinatorPubkey = revokedHex,
                    dkgSessionId = completedDkgId,
                    threshold = 2,
                    participantCount = 2,
                    signerId = selfSignerId,
                    items = listOf(
                        StoredFrostItem(
                            eventId = "44".repeat(32),
                            unsignedEventJson = "{}",
                            nonceRandom = "55".repeat(32),
                        ),
                    ),
                    approved = true,
                    stage = BridgeFrostStage.COLLECTING_NONCES,
                ),
            )
            engine1.stop()

            // 2. Reload SAME identity with `peerRevoked` REMOVED from `allowedUsersHex`.
            val reloadedConfig = initialConfig.copy(allowedUsersHex = setOf(allowedHex))
            val transport2 = ScriptedTransport()
            val engine2 = BridgeProfileEngine(
                config = reloadedConfig,
                transport = transport2,
                onInboundMessage = { true },
                maxPendingOutboundProtocol = 1,
            )
            // Startup flush drops the queued wrap addressed to `peerRevoked` AND runs
            // `resumePendingCeremonies()` — which MUST NOT emit any DKG or FROST round to `peerRevoked`!
            assertEquals(0, engine2.flushPendingPublishes())
            assertTrue(
                transport2.published.isEmpty(),
                "Reloaded engine must neither deliver queued wraps nor emit resumed DKG/FROST rounds to revoked user",
            )
            assertTrue(engine2.stateStore.pendingPublishes().isEmpty(), "Queued wrap to revoked user must be dropped")
            assertFalse(
                engine2.pubkeyHex in assertNotNull(engine2.frostStore.getDkg(dkgSessionId)).hostKeys,
                "Revoked DKG session must not advance on resume",
            )
            assertTrue(
                assertNotNull(engine2.frostStore.getFrost(deferredFrostId)).nonces.isEmpty(),
                "Revoked FROST session must not emit nonces on resume",
            )
            // Explicit re-approval / decline of revoked sessions must also fail closed.
            assertFailsWith<IllegalStateException> {
                engine2.approveDkg(dkgSessionId)
            }
            assertFailsWith<IllegalStateException> {
                engine2.approveFrostSigning(deferredFrostId)
            }
            // Inbound NIP-17 DKG rumor from revoked user must also be dropped (even though they
            // appear in a persisted DKG session's participants!).
            val hostKeyFromRevoked = RumorAssembler.assembleRumor(
                pubKey = revokedHex,
                ev = EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = BridgeFrostProtocol.DKG_HOST_KEY,
                    tags = BridgeFrostProtocol.assembleDkgTags(
                        sessionId = dkgSessionId,
                        recipients = listOf(engine2.pubkeyHex),
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (TimeUtils.now() + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = BridgeFrostProtocol.deriveHostPublicKey(peerRevoked.keyPair.privKey!!).value.toByteArray().toHexKey(),
                ),
            )
            val revokedHostKeyWrap = GiftWrapEvent.create(
                SealEvent.create(event = hostKeyFromRevoked, encryptTo = engine2.pubkeyHex, signer = peerRevoked),
                engine2.pubkeyHex,
            )
            engine2.handleGiftWrap(revokedHostKeyWrap)
            assertFalse(
                revokedHex in assertNotNull(engine2.frostStore.getDkg(dkgSessionId)).hostKeys,
                "Inbound NIP-17 DKG rumor from revoked user must be rejected after reload",
            )

            // 3. Standalone BridgeFrostEngine identity guard: if a rotated identity opens a store
            //    containing an old identity's approved DKG session, resumePendingCeremonies()
            //    MUST NOT emit any rumors or advance the session.
            val rotatedKey = KeyPair()
            val emittedCount = AtomicInteger(0)
            val rawStore = BridgeFrostStore(tempDir)
            val rotatedFrostEngine = BridgeFrostEngine(
                profileName = "r5-rotated",
                pubkeyHex = rotatedKey.pubKey.toHexKey(),
                privateKeyBytes = rotatedKey.privKey!!,
                allowedUsersHex = setOf(revokedHex, allowedHex, agentKey.pubKey.toHexKey()),
                store = rawStore,
                sendRumor = { _, _, _, _, _, _ -> emittedCount.incrementAndGet() },
            )
            rotatedFrostEngine.resumePendingCeremonies()
            assertEquals(0, emittedCount.get(), "Rotated identity must never emit rounds for old-identity ceremonies")
            assertFailsWith<IllegalStateException> {
                rotatedFrostEngine.approveDkg(dkgSessionId)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
