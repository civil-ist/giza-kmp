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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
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
            engine1.releaseStateLockForCrashTest()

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
            assertTrue(Files.isDirectory(quarantineDir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME)))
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

    /**
     * PR #34 pr-gpt P1: Legacy `bridge-state.json` containing only MLS groups/rooms (no
     * `owner_pubkey`, no bundles, no prompts) must still detect old-identity ownership from the
     * group's own leaf (quarantining on rotation, stamping cleanly on same-identity upgrade), and
     * unproven legacy state with no verifiable owner must fail closed by quarantining.
     */
    @Test
    fun `legacy groups-only and unproven legacy state are quarantined on key rotation`(): Unit = runBlocking {
        val groupsOnlyDir = Files.createTempDirectory("giza-bridge-r2-groups-only-")
        val unprovenDir = Files.createTempDirectory("giza-bridge-r2-unproven-")
        try {
            val oldKey = KeyPair()
            val oldSigner = NostrSignerInternal(oldKey)
            val oldPub = oldSigner.pubKey.lowercase()
            val newKey = KeyPair()
            val newPub = newKey.pubKey.toHexKey().lowercase()
            val peer = NostrSignerInternal(KeyPair())
            val relay = "wss://relay.twentyone.ist"

            // 1. Build a real MLS group owned by `oldSigner` and persist a legacy `bridge-state.json`
            //    with ONLY `groups` and `rooms` (no `owner_pubkey`, no bundles, no prompts).
            val oldGroup = CurrentProfileGroupFactory.createGroup(
                signer = oldSigner,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Legacy Group", description = ""),
            )
            val routingId = oldGroup.routingId().lowercase()
            val roomId = oldGroup.roomId().lowercase()
            val rawLegacyStore = BridgeMlsStateStore(groupsOnlyDir)
            rawLegacyStore.save(routingId, oldGroup.saveState().encodeTls())
            rawLegacyStore.saveRoomMapping(StoredRoomMapping(routingId, roomId, isDm = false, relays = listOf(relay)))
            assertNull(rawLegacyStore.ownerPubkey())
            assertTrue(rawLegacyStore.allBundles().isEmpty())

            // 1a. Same-identity upgrade MUST preserve the group and stamp `owner_pubkey = oldPub`.
            val sameIdCopyDir = Files.createTempDirectory("giza-bridge-r2-groups-same-")
            try {
                Files.copy(groupsOnlyDir.resolve("bridge-state.json"), sameIdCopyDir.resolve("bridge-state.json"))
                val sameIdStore = BridgeMlsStateStore(sameIdCopyDir, ownerPubkey = oldPub)
                assertNull(sameIdStore.quarantinedIdentityDir, "Same-identity legacy groups-only upgrade must not quarantine")
                assertEquals(oldPub, sameIdStore.ownerPubkey())
                assertEquals(1, sameIdStore.allRooms().size)
            } finally {
                sameIdCopyDir.toFile().deleteRecursively()
            }

            // 1b. Rotated identity MUST detect `oldPub` from the MLS group leaf and quarantine!
            val rotatedConfig = BridgeProfileConfig(
                name = "rot-groups-only",
                privateKeyHex = newKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(peer.pubKey.lowercase()),
                allowedGroupsHex = emptySet(),
                stateDir = groupsOnlyDir,
            )
            val rotatedEngine = BridgeProfileEngine(
                config = rotatedConfig,
                transport = ScriptedTransport(),
                onInboundMessage = { true },
            )
            val qDir = assertNotNull(
                rotatedEngine.stateStore.quarantinedIdentityDir,
                "Groups-only legacy state must be quarantined on key rotation",
            )
            assertTrue(Files.isRegularFile(qDir.resolve("bridge-state.json")))
            assertEquals(newPub, rotatedEngine.stateStore.ownerPubkey())
            assertTrue(rotatedEngine.stateStore.allRooms().isEmpty(), "Old-identity rooms must not survive rotation")
            assertTrue(rotatedEngine.stateStore.listGroups().isEmpty(), "Old-identity MLS groups must not survive rotation")

            // 2. Unproven legacy state (rooms only, no owner_pubkey, no groups, no bundles) MUST fail closed.
            val unprovenRawStore = BridgeMlsStateStore(unprovenDir)
            unprovenRawStore.saveRoomMapping(
                StoredRoomMapping(routingId = "aa".repeat(32), roomId = "bb".repeat(32), isDm = true, relays = listOf(relay)),
            )
            val unprovenChecked = BridgeMlsStateStore(unprovenDir, ownerPubkey = newPub)
            assertNotNull(
                unprovenChecked.quarantinedIdentityDir,
                "Non-empty legacy state whose ownership cannot be proven must fail closed and quarantine",
            )
            assertTrue(unprovenChecked.allRooms().isEmpty())
            assertEquals(newPub, unprovenChecked.ownerPubkey())
        } finally {
            groupsOnlyDir.toFile().deleteRecursively()
            unprovenDir.toFile().deleteRecursively()
        }
    }

    /**
     * PR #34 pr-kimi P1 #1: Identity quarantine must be crash-resumable across EVERY interruption
     * prefix (after journal write, after moving owner-bearing files before `inbound-outbox.json`,
     * after moving `inbound-outbox.json`, after moving `frost-state.json`) so no surviving legacy
     * outbox/FROST/history file can ever be imported under the replacement identity.
     */
    @Test
    fun `identity quarantine is crash-resumable across every file-move interruption prefix`(): Unit = runBlocking {
        class SimulatedQuarantineCrash : Error("simulated crash during identity quarantine")

        val oldKey = KeyPair()
        val newKey = KeyPair()
        val kemal = NostrSignerInternal(KeyPair())
        val kemalHex = kemal.pubKey.lowercase()
        val relay = "wss://relay.twentyone.ist"
        val json = Json { ignoreUnknownKeys = true }

        val stages = listOf(
            "__journal__",
            "bridge-state.json",
            "inbound-delivery-state.json",
            "inbound-outbox.json",
            "frost-state.json",
        )
        for (crashStage in stages) {
            val tempDir = Files.createTempDirectory("giza-bridge-quarantine-crash-$crashStage-")
            try {
                // Seed a full old-identity directory including legacy `inbound-outbox.json` carrying
                // a settled approval delivery that must NEVER leak into the new identity.
                val oldConfig = BridgeProfileConfig(
                    name = "crash-rot-agent",
                    privateKeyHex = oldKey.privKey!!.toHexKey(),
                    relays = listOf(relay),
                    allowedUsersHex = setOf(kemalHex),
                    allowedGroupsHex = emptySet(),
                    stateDir = tempDir,
                )
                val oldEngine = BridgeProfileEngine(
                    config = oldConfig,
                    transport = ScriptedTransport(),
                    onInboundMessage = { true },
                )
                oldEngine.prepareStart()
                oldEngine.stateStore.markEventProcessed("11".repeat(32))
                oldEngine.frostStore.saveDkg(
                    StoredDkgSession(
                        id = "22".repeat(32),
                        transport = BridgeFrostTransportKind.NIP17,
                        chatRoomId = "old-room",
                        coordinatorPubkey = oldEngine.pubkeyHex,
                        threshold = 2,
                        participants = listOf(oldEngine.pubkeyHex, kemalHex).sorted(),
                        hostPublicKey = oldEngine.frostEngine.hostPublicKeyHex,
                        round1Random = "33".repeat(32),
                        round2AuxRandom = "44".repeat(32),
                        approved = true,
                        stage = BridgeDkgStage.COLLECTING_HOST_KEYS,
                    ),
                )
                oldEngine.historyStore.record(
                    BridgeStoredMessage(
                        roomId = "55".repeat(32),
                        routingId = "66".repeat(32),
                        isDm = true,
                        eventId = "77".repeat(32),
                        senderPubkey = kemalHex,
                        createdAt = TimeUtils.now(),
                        text = "old history",
                    ),
                )
                oldEngine.stop()

                // Write a surviving legacy `inbound-outbox.json` with an old approval delivery.
                val oldApprovalDelivery = BridgeInboundMessage(
                    profile = "crash-rot-agent",
                    roomId = "55".repeat(32),
                    routingId = "66".repeat(32),
                    isDm = true,
                    senderPubkey = kemalHex,
                    eventId = "88".repeat(32),
                    createdAt = TimeUtils.now(),
                    text = "once",
                    approvalReply = BridgeApprovalReply(
                        requestId = "req-old-approval",
                        choice = "once",
                        targetPubkey = oldEngine.pubkeyHex,
                        promptEventId = "99".repeat(32),
                        commandHash = "aa".repeat(32),
                    ),
                )
                Files.writeString(
                    tempDir.resolve("inbound-outbox.json"),
                    json.encodeToString(listOf(oldApprovalDelivery)),
                )

                val newPub = newKey.pubKey.toHexKey().lowercase()
                val siblingFiles = listOf(
                    tempDir.resolve("frost-state.json"),
                    tempDir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME),
                )

                // Simulate crash right at `crashStage` during quarantine.
                assertFailsWith<SimulatedQuarantineCrash> {
                    BridgeMlsStateStore(
                        stateDir = tempDir,
                        ownerPubkey = newPub,
                        quarantineSiblingStateFiles = siblingFiles,
                        onQuarantineProgressForTest = { stage, _ ->
                            if (stage == crashStage) throw SimulatedQuarantineCrash()
                        },
                    )
                }
                assertTrue(
                    Files.exists(tempDir.resolve(".identity-quarantine-journal.json")),
                    "Durable quarantine journal must still exist after crash at $crashStage",
                )

                // Cold restart with the replacement identity MUST resume quarantine before loading
                // or migrating `inbound-outbox.json`, leaving zero old-identity artifacts active.
                val newConfig = oldConfig.copy(privateKeyHex = newKey.privKey!!.toHexKey())
                val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
                val restarted = BridgeProfileEngine(
                    config = newConfig,
                    transport = ScriptedTransport(),
                    onInboundMessage = { delivered += it; true },
                )
                val qDir = assertNotNull(
                    restarted.stateStore.quarantinedIdentityDir,
                    "Restart after crash at $crashStage must report resumed quarantine directory",
                )
                assertFalse(
                    Files.exists(tempDir.resolve(".identity-quarantine-journal.json")),
                    "Journal must be cleared once resumed quarantine finishes (stage=$crashStage)",
                )
                for (expected in listOf(
                    "bridge-state.json",
                    "inbound-delivery-state.json",
                    "inbound-outbox.json",
                    "frost-state.json",
                )) {
                    assertTrue(
                        Files.isRegularFile(qDir.resolve(expected)),
                        "Expected $expected in quarantine dir after resuming crash at $crashStage",
                    )
                }
                assertTrue(
                    Files.isDirectory(qDir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME)),
                    "Expected ${BridgeMessageHistoryStore.HISTORY_DIR_NAME} in quarantine dir after resuming crash at $crashStage",
                )
                assertTrue(
                    restarted.stateStore.pendingInboundDeliveries().isEmpty(),
                    "Old inbound-outbox.json must NEVER be imported after crash at $crashStage",
                )
                assertEquals(0, restarted.flushPendingInboundDeliveries())
                assertTrue(delivered.isEmpty())
                assertTrue(restarted.frostStore.allDkg().isEmpty())
                assertTrue(restarted.historyStore.query("55".repeat(32), limit = 10).messages.isEmpty())
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }
    }

    /**
     * PR #34 pr-kimi P1 #2: Persisted MARMOT and NIP-17 ceremony messages in the outbound outbox
     * must be bound to their DKG/FROST session and revalidated against current identity, host key,
     * coordinator, and ALL participants before every replay — dropping rows even for still-allowed
     * recipients when another participant or the coordinator was revoked.
     */
    @Test
    fun `outbox replay drops persisted MARMOT and NIP-17 ceremony messages when any participant is revoked`(): Unit = runBlocking {
        val tempDirNip17 = Files.createTempDirectory("giza-bridge-outbox-ceremony-nip17-")
        val tempDirMarmot = Files.createTempDirectory("giza-bridge-outbox-ceremony-marmot-")
        try {
            val agentKey = KeyPair()
            val peerAllowed = NostrSignerInternal(KeyPair())
            val peerRevoked = NostrSignerInternal(KeyPair())
            val allowedHex = peerAllowed.pubKey.lowercase()
            val revokedHex = peerRevoked.pubKey.lowercase()
            val relay = "wss://relay.twentyone.ist"

            // Part A: 3-party NIP-17 DKG where `peerRevoked` is revoked on reload while `peerAllowed`
            // remains allowlisted -> BOTH queued NIP-17 gift wraps (including the one to `peerAllowed`)
            // MUST be dropped on flush!
            val nip17Config = BridgeProfileConfig(
                name = "nip17-outbox-agent",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(allowedHex, revokedHex),
                allowedGroupsHex = emptySet(),
                stateDir = tempDirNip17,
            )
            val failTransport1 = ScriptedTransport().apply {
                publishHandler = { _, targets ->
                    BridgePublishOutcome(
                        acceptedCount = 0,
                        relayResults = targets.map {
                            BridgeRelayPublishResult(it, BridgeRelayPublishStatus.RETRYABLE_FAILURE, "rate-limited")
                        },
                    )
                }
            }
            val engine1 = BridgeProfileEngine(
                config = nip17Config,
                transport = failTransport1,
                onInboundMessage = { true },
            )
            val dkgNip17 = engine1.proposeDkg(
                transportKind = BridgeFrostTransportKind.NIP17,
                chatRoomId = "nip17-3party",
                threshold = 2,
                participantPubkeys = setOf(allowedHex, revokedHex),
            )
            assertTrue(
                engine1.stateStore.pendingPublishes().any { it.ceremonyDkgSessionId == dkgNip17.id },
                "Queued NIP-17 ceremony rows must record ceremonyDkgSessionId",
            )
            // Verify at least one queued wrap targets the still-allowed peer.
            assertTrue(
                engine1.stateStore.pendingPublishes().any { row ->
                    Event.fromJsonOrNull(row.eventJson)?.tags?.any { it.size >= 2 && it[0] == "p" && it[1].equals(allowedHex, ignoreCase = true) } == true
                },
            )
            engine1.stop()

            val nip17ReloadedTransport = ScriptedTransport()
            val engine1Reloaded = BridgeProfileEngine(
                config = nip17Config.copy(allowedUsersHex = setOf(allowedHex)),
                transport = nip17ReloadedTransport,
                onInboundMessage = { true },
            )
            assertEquals(0, engine1Reloaded.flushPendingPublishes())
            assertTrue(
                nip17ReloadedTransport.published.isEmpty(),
                "Outbox replay must drop ALL queued NIP-17 ceremony wraps (even to still-allowed peers) once a participant is revoked",
            )
            assertTrue(engine1Reloaded.stateStore.pendingPublishes().isEmpty())

            // Part B: MARMOT group DKG proposal queued in outbox -> must be dropped on reload when a
            // participant in the ceremony is revoked!
            val marmotConfig = BridgeProfileConfig(
                name = "marmot-outbox-agent",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(allowedHex, revokedHex),
                allowedGroupsHex = emptySet(),
                stateDir = tempDirMarmot,
            )
            val marmotTransport1 = ScriptedTransport()
            val marmotEngine1 = BridgeProfileEngine(
                config = marmotConfig,
                transport = marmotTransport1,
                onInboundMessage = { true },
            )
            val kp = assertNotNull(marmotEngine1.ensureActiveKeyPackage())
            val group = CurrentProfileGroupFactory.createGroup(
                signer = peerAllowed,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Marmot Ceremony Room", description = ""),
            )
            val add = group.addMember(kp.decodedKeyPackageTlsBytes())
            val marmotRoomId = group.roomId().lowercase()
            assertNotNull(
                marmotEngine1.handleGiftWrap(
                    buildGiftWrappedWelcome(
                        inviter = peerAllowed,
                        recipientPubkey = marmotEngine1.pubkeyHex,
                        welcomeBytes = add.welcomeBytes!!,
                        keyPackageEventId = kp.id,
                        relays = listOf(relay),
                    ),
                ),
            )
            marmotEngine1.flushPendingPublishes()
            // Now force transient outage so the MARMOT DKG GroupEvent stays queued in outbox.
            marmotTransport1.publishHandler = { _, targets ->
                BridgePublishOutcome(
                    acceptedCount = 0,
                    relayResults = targets.map {
                        BridgeRelayPublishResult(it, BridgeRelayPublishStatus.RETRYABLE_FAILURE, "outage")
                    },
                )
            }
            val dkgMarmot = marmotEngine1.proposeDkg(
                transportKind = BridgeFrostTransportKind.MARMOT,
                chatRoomId = marmotRoomId,
                threshold = 2,
                participantPubkeys = setOf(allowedHex, revokedHex),
            )
            assertTrue(
                marmotEngine1.stateStore.pendingPublishes().any { it.ceremonyDkgSessionId == dkgMarmot.id },
                "Queued MARMOT ceremony GroupEvent must record ceremonyDkgSessionId",
            )
            marmotEngine1.stop()

            val marmotReloadedTransport = ScriptedTransport()
            val marmotEngineReloaded = BridgeProfileEngine(
                config = marmotConfig.copy(allowedUsersHex = setOf(allowedHex)),
                transport = marmotReloadedTransport,
                onInboundMessage = { true },
            )
            assertEquals(0, marmotEngineReloaded.flushPendingPublishes())
            assertTrue(
                marmotReloadedTransport.published.isEmpty(),
                "Outbox replay must drop queued MARMOT ceremony GroupEvents once a participant is revoked",
            )
            assertTrue(marmotEngineReloaded.stateStore.pendingPublishes().isEmpty())
        } finally {
            tempDirNip17.toFile().deleteRecursively()
            tempDirMarmot.toFile().deleteRecursively()
        }
    }

    /**
     * PR #34 pr-kimi P1 #3: Stashed pre-proposal DKG/FROST rumors (e.g. FAILURE or DECLINE) from
     * a sender who is later revoked must be dropped during backlog replay on an allowed proposal /
     * re-proposal so a revoked sender cannot terminally fail a session.
     */
    @Test
    fun `backlog replay drops stashed DKG and FROST failure or decline rumors from revoked senders`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-backlog-revoked-")
        try {
            val selfKey = KeyPair()
            val selfPub = selfKey.pubKey.toHexKey().lowercase()
            val peerAllowedKey = KeyPair()
            val peerAllowedPub = peerAllowedKey.pubKey.toHexKey().lowercase()
            val peerRevokedKey = KeyPair()
            val peerRevokedPub = peerRevokedKey.pubKey.toHexKey().lowercase()
            val now = TimeUtils.now()
            val roomId = listOf(selfPub, peerAllowedPub).sorted().joinToString(":")

            // 1. Pre-revocation: stash DKG_FAILURE and FROST_FAILURE/FROST_DECLINE rumors from
            //    `peerRevoked` into the persisted BridgeFrostStore.
            val dkgSessionId = RandomInstance.bytes(32).toHexKey()
            val frostSessionId = RandomInstance.bytes(32).toHexKey()
            val preStore = BridgeFrostStore(tempDir)
            val stashedDkgFailure = RumorAssembler.assembleRumor(
                pubKey = peerRevokedPub,
                ev = EventTemplate<Event>(
                    createdAt = now,
                    kind = BridgeFrostProtocol.DKG_FAILURE,
                    tags = BridgeFrostProtocol.assembleDkgTags(
                        sessionId = dkgSessionId,
                        recipients = listOf(selfPub, peerAllowedPub),
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (now + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = "malicious-revoked-abort",
                ),
            )
            assertTrue(
                preStore.stashPendingDkg(
                    dkgSessionId,
                    StoredPendingRumor(BridgeFrostTransportKind.NIP17, roomId, stashedDkgFailure.toJson(), receivedAt = now),
                ),
            )

            // Also persist a completed 2-party DKG between [self, peerAllowed] + stash FROST_FAILURE
            // and FROST_DECLINE from `peerRevoked` for `frostSessionId`.
            val completedDkgId = RandomInstance.bytes(32).toHexKey()
            val selfHostPub = BridgeFrostProtocol.deriveHostPublicKey(selfKey.privKey!!).value.toByteArray().toHexKey()
            val allowedHostPub = BridgeFrostProtocol.deriveHostPublicKey(peerAllowedKey.privKey!!).value.toByteArray().toHexKey()
            val completedDkg = StoredDkgSession(
                id = completedDkgId,
                transport = BridgeFrostTransportKind.NIP17,
                chatRoomId = roomId,
                coordinatorPubkey = peerAllowedPub,
                threshold = 2,
                participants = listOf(selfPub, peerAllowedPub).sorted(),
                hostPublicKey = selfHostPub,
                round1Random = "11".repeat(32),
                round2AuxRandom = "22".repeat(32),
                approved = true,
                stage = BridgeDkgStage.COMPLETE,
                hostKeys = mapOf(selfPub to selfHostPub, peerAllowedPub to allowedHostPub),
                thresholdPublicKey = selfHostPub,
                secretShare = selfKey.privKey!!.toHexKey(),
                publicShares = listOf(selfHostPub, allowedHostPub),
                derivedRoomId = "33".repeat(32),
            )
            preStore.saveDkg(completedDkg)
            val stashedFrostFailure = RumorAssembler.assembleRumor(
                pubKey = peerRevokedPub,
                ev = EventTemplate<Event>(
                    createdAt = now,
                    kind = BridgeFrostProtocol.FROST_FAILURE,
                    tags = BridgeFrostProtocol.assembleFrostTags(
                        sessionId = frostSessionId,
                        recipients = listOf(selfPub, peerAllowedPub),
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (now + BridgeProfileEngine.SIGNING_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = "revoked-frost-abort",
                ),
            )
            val stashedFrostDecline = RumorAssembler.assembleRumor(
                pubKey = peerRevokedPub,
                ev = EventTemplate<Event>(
                    createdAt = now,
                    kind = BridgeFrostProtocol.FROST_DECLINE,
                    tags = BridgeFrostProtocol.assembleFrostTags(
                        sessionId = frostSessionId,
                        recipients = listOf(selfPub, peerAllowedPub),
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (now + BridgeProfileEngine.SIGNING_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = "revoked-frost-decline",
                ),
            )
            assertTrue(
                preStore.stashPendingFrost(
                    frostSessionId,
                    StoredPendingRumor(BridgeFrostTransportKind.NIP17, roomId, stashedFrostFailure.toJson(), receivedAt = now),
                ),
            )
            assertTrue(
                preStore.stashPendingFrost(
                    frostSessionId,
                    StoredPendingRumor(BridgeFrostTransportKind.NIP17, roomId, stashedFrostDecline.toJson(), receivedAt = now),
                ),
            )

            // 2. Cold restart with `peerRevoked` REMOVED from `allowedUsersHex`.
            val postStore = BridgeFrostStore(tempDir, ownerPubkey = selfPub, ownerHostPubkey = selfHostPub)
            val frostEngine = BridgeFrostEngine(
                profileName = "backlog-test",
                pubkeyHex = selfPub,
                privateKeyBytes = selfKey.privKey!!,
                allowedUsersHex = setOf(peerAllowedPub),
                store = postStore,
                sendRumor = { _, _, _, _, _, _ -> },
                nowEpochSecProvider = { now + 5L },
            )

            // 2a. Deliver allowed DKG_PROPOSAL -> stashed DKG_FAILURE from revoked peer MUST be dropped!
            val dkgProposal = RumorAssembler.assembleRumor(
                pubKey = peerAllowedPub,
                ev = EventTemplate<Event>(
                    createdAt = now + 5L,
                    kind = BridgeFrostProtocol.DKG_PROPOSAL,
                    tags = BridgeFrostProtocol.assembleDkgTags(
                        sessionId = dkgSessionId,
                        recipients = listOf(selfPub),
                        threshold = 2,
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (now + 5L + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = "",
                ),
            )
            frostEngine.handleDkgRumor(BridgeFrostTransportKind.NIP17, roomId, dkgProposal)
            val dkgState = assertNotNull(postStore.getDkg(dkgSessionId))
            assertEquals(
                BridgeDkgStage.AWAITING_APPROVAL,
                dkgState.stage,
                "Stashed DKG_FAILURE from revoked sender must NOT fail the session during backlog replay",
            )

            // 2b. Deliver allowed FROST_PROPOSAL -> stashed FROST_FAILURE/DECLINE from revoked peer MUST be dropped!
            val groupPubKeyHex = BridgeFrostProtocol.deriveSharedKey(selfHostPub, BridgeFrostProtocol.MARMOT_ADMIN_GROUP_PATH).hex
            val unsigned = BridgeFrostProtocol.unsignedEventOf(
                groupPubKeyHex = groupPubKeyHex,
                kind = 31980,
                tags = arrayOf(arrayOf("d", "backlog-check")),
                content = "APPROVE",
                createdAt = now + 5L,
            )
            val frostProposal = RumorAssembler.assembleRumor(
                pubKey = peerAllowedPub,
                ev = EventTemplate<Event>(
                    createdAt = now + 5L,
                    kind = BridgeFrostProtocol.FROST_PROPOSAL,
                    tags = BridgeFrostProtocol.assembleFrostTags(
                        sessionId = frostSessionId,
                        recipients = listOf(selfPub),
                        dkgSessionId = completedDkgId,
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (now + 5L + BridgeProfileEngine.SIGNING_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = BridgeFrostProtocol.encodeProposal(listOf(unsigned)),
                ),
            )
            frostEngine.handleFrostRumor(BridgeFrostTransportKind.NIP17, roomId, frostProposal)
            val frostState = assertNotNull(postStore.getFrost(frostSessionId))
            assertEquals(
                BridgeFrostStage.AWAITING_APPROVAL,
                frostState.stage,
                "Stashed FROST_FAILURE/DECLINE from revoked sender must NOT fail the session during backlog replay",
            )
            assertTrue(frostState.declines.isEmpty())

            // 2c. Also verify a revoked-participant existing session refuses re-proposal backlog replay!
            val revokedSessionId = RandomInstance.bytes(32).toHexKey()
            postStore.saveDkg(
                StoredDkgSession(
                    id = revokedSessionId,
                    transport = BridgeFrostTransportKind.NIP17,
                    chatRoomId = roomId,
                    coordinatorPubkey = peerAllowedPub,
                    threshold = 2,
                    participants = listOf(selfPub, peerAllowedPub, peerRevokedPub).sorted(),
                    hostPublicKey = selfHostPub,
                    round1Random = "66".repeat(32),
                    round2AuxRandom = "77".repeat(32),
                    approved = false,
                    stage = BridgeDkgStage.AWAITING_APPROVAL,
                ),
            )
            val revokedReproposalFailure = RumorAssembler.assembleRumor(
                pubKey = peerRevokedPub,
                ev = EventTemplate<Event>(
                    createdAt = now,
                    kind = BridgeFrostProtocol.DKG_FAILURE,
                    tags = BridgeFrostProtocol.assembleDkgTags(
                        sessionId = revokedSessionId,
                        recipients = listOf(selfPub, peerAllowedPub),
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (now + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = "revoked-reproposal-abort",
                ),
            )
            postStore.stashPendingDkg(
                revokedSessionId,
                StoredPendingRumor(BridgeFrostTransportKind.NIP17, roomId, revokedReproposalFailure.toJson(), receivedAt = now),
            )
            val allowedReproposal = RumorAssembler.assembleRumor(
                pubKey = peerAllowedPub,
                ev = EventTemplate<Event>(
                    createdAt = now + 5L,
                    kind = BridgeFrostProtocol.DKG_PROPOSAL,
                    tags = BridgeFrostProtocol.assembleDkgTags(
                        sessionId = revokedSessionId,
                        recipients = listOf(selfPub, peerRevokedPub),
                        threshold = 2,
                    ) + arrayOf(
                        BridgeProfileEngine.EXPIRATION_TAG_NAME,
                        (now + 5L + BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS).toString(),
                    ),
                    content = "",
                ),
            )
            frostEngine.handleDkgRumor(BridgeFrostTransportKind.NIP17, roomId, allowedReproposal)
            assertEquals(
                BridgeDkgStage.AWAITING_APPROVAL,
                assertNotNull(postStore.getDkg(revokedSessionId)).stage,
                "Allowed re-proposal on a session with a revoked participant must NOT replay revoked FAILURE",
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * PR #34 round-2 pr-kimi P1 #1: Upgrade regression covering all three unbound legacy
     * ceremony-capable outbound row types — MARMOT ceremony GroupEvent, public FROST kind:31980,
     * and NIP-17 GiftWrapEvent addressed to a still-allowed recipient — verifying all three fail
     * closed (dropped without publishing) while ordinary chat GroupEvents still replay cleanly.
     */
    @Test
    fun `upgrade fails closed on unbound legacy MARMOT ceremony, public FROST, and NIP-17 outbound rows`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-legacy-unbound-ceremony-")
        try {
            val agentKey = KeyPair()
            val peerAllowed = NostrSignerInternal(KeyPair())
            val allowedHex = peerAllowed.pubKey.lowercase()
            val relay = "wss://relay.twentyone.ist"
            val config = BridgeProfileConfig(
                name = "unbound-legacy-agent",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(allowedHex),
                allowedGroupsHex = emptySet(),
                stateDir = tempDir,
            )

            val transport = ScriptedTransport()
            val engine = BridgeProfileEngine(
                config = config,
                transport = transport,
                onInboundMessage = { true },
            )

            // 1. Legacy unbound MARMOT ceremony GroupEvent (kind:445, isProtocolEvent=true, no ceremony IDs).
            val legacyMarmotCeremony = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = "ZmFrZS1tYXJtb3QtY2VyZW1vbnk=",
                    nostrGroupId = "aa".repeat(32),
                ),
            )
            // 2. Legacy unbound public FROST output (kind:31980, isProtocolEvent=true, no ceremony IDs).
            val legacyPublicFrost = NostrSignerInternal(KeyPair()).sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = 31980,
                    tags = arrayOf(arrayOf("d", "civil-ist/giza-kmp#34:legacy")),
                    content = "APPROVE",
                ),
            )
            // 3. Legacy unbound NIP-17 GiftWrapEvent addressed to a STILL-ALLOWED recipient (`allowedHex`).
            val legacyNip17WrapToAllowed = GiftWrapEvent.create(
                SealEvent.create(
                    event = RumorAssembler.assembleRumor(
                        pubKey = engine.pubkeyHex,
                        ev = EventTemplate<Event>(TimeUtils.now(), BridgeFrostProtocol.DKG_HOST_KEY, emptyArray(), "legacy-hk"),
                    ),
                    encryptTo = allowedHex,
                    signer = engine.signer,
                ),
                allowedHex,
            )
            // 4. Ordinary chat GroupEvent (kind:445, isProtocolEvent=false) MUST still replay cleanly.
            val ordinaryChat = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = "ZmFrZS1jaGF0",
                    nostrGroupId = "bb".repeat(32),
                ),
            )

            engine.stateStore.enqueuePendingPublishes(
                listOf(
                    StoredOutboundPublish(
                        eventId = legacyMarmotCeremony.id,
                        eventJson = legacyMarmotCeremony.toJson(),
                        relays = listOf(relay),
                        isProtocolEvent = true,
                    ),
                    StoredOutboundPublish(
                        eventId = legacyPublicFrost.id,
                        eventJson = legacyPublicFrost.toJson(),
                        relays = listOf(relay),
                        isProtocolEvent = true,
                    ),
                    StoredOutboundPublish(
                        eventId = legacyNip17WrapToAllowed.id,
                        eventJson = legacyNip17WrapToAllowed.toJson(),
                        relays = listOf(relay),
                        isProtocolEvent = true,
                    ),
                    StoredOutboundPublish(
                        eventId = ordinaryChat.id,
                        eventJson = ordinaryChat.toJson(),
                        relays = listOf(relay),
                        isProtocolEvent = false,
                        outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                    ),
                ),
            )
            assertEquals(4, engine.stateStore.pendingPublishes().size)

            // Flush must drop all three unbound legacy ceremony rows and publish ONLY ordinaryChat.
            assertEquals(1, engine.flushPendingPublishes())
            assertEquals(listOf(ordinaryChat.id), transport.published.map { it.first.id })
            assertTrue(engine.stateStore.pendingPublishes().isEmpty())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * PR #34 round-3 pr-kimi P1: Raw pre-`is_protocol_event` `bridge-state.json` rows omit
     * `is_protocol_event`, `ceremony_dkg_id`, `ceremony_frost_id`, and `outbound_schema_version`.
     * Even though `isProtocolEvent` deserializes to `false`, such unclassified legacy `kind:445`
     * rows MUST fail closed on flush so an oldest-format MARMOT ceremony ciphertext can never
     * bypass authorization, while post-upgrade ordinary chat rows (`outbound_schema_version = 2`)
     * survive restart and replay cleanly.
     */
    @Test
    fun `raw legacy bridge-state JSON omitting is_protocol_event and ceremony IDs fails closed while new chat replays`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-raw-legacy-445-")
        try {
            val kemal = NostrSignerInternal(KeyPair())
            val kemalHex = kemal.pubKey.lowercase()
            val agentKey = KeyPair()
            val relay = "wss://relay.twentyone.ist"
            val config = BridgeProfileConfig(
                name = "raw-legacy-445-agent",
                privateKeyHex = agentKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = emptySet(),
                requireMention = false,
                stateDir = tempDir,
            )

            // 1. Create a real room and queue a genuine post-upgrade ordinary chat GroupEvent
            //    (persisting `outbound_schema_version = 2` to `bridge-state.json`).
            val failingTransport = ScriptedTransport()
            val engine1 = BridgeProfileEngine(
                config = config,
                transport = failingTransport,
                onInboundMessage = { true },
            )
            val kp = assertNotNull(engine1.ensureActiveKeyPackage())
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(relay),
                profile = GroupProfileV1(name = "Raw Legacy Room", description = ""),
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
            failingTransport.published.clear()
            failingTransport.publishHandler = { _, relays ->
                BridgePublishOutcome(
                    acceptedCount = 0,
                    relayResults = relays.map { BridgeRelayPublishResult(it, BridgeRelayPublishStatus.RETRYABLE_FAILURE, "outage") },
                )
            }
            assertFailsWith<IllegalStateException> {
                engine1.sendMessageWithReceipt(roomId, "classified-chat-survives-restart")
            }
            val deferredChatEventId = engine1.stateStore.pendingPublishes().single().eventId
            engine1.stop()

            // 2. Patch `bridge-state.json` directly on disk to append an oldest-schema raw JSON
            //    `kind:445` row omitting `is_protocol_event`, `ceremony_dkg_id`, `ceremony_frost_id`,
            //    and `outbound_schema_version`.
            val legacyOldestMarmot = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = "b2xkZXN0LWxlZ2FjeS1tYXJtb3QtY2VyZW1vbnk=",
                    nostrGroupId = "cc".repeat(32),
                ),
            )
            val stateFile = tempDir.resolve("bridge-state.json")
            val parsedRoot = Json.parseToJsonElement(Files.readString(stateFile)).jsonObject
            val existingPending = parsedRoot["pendingPublishes"]!!.jsonArray
            assertEquals(1, existingPending.size)
            assertEquals(
                StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED.toString(),
                existingPending.single().jsonObject["outbound_schema_version"]?.toString(),
                "Newly persisted ordinary chat rows must stamp outbound_schema_version = 2",
            )
            val rawLegacyRow = buildJsonObject {
                put("eventId", legacyOldestMarmot.id)
                put("eventJson", legacyOldestMarmot.toJson())
                putJsonArray("relays") { add(JsonPrimitive(relay)) }
            }
            val patchedRoot = JsonObject(
                parsedRoot + ("pendingPublishes" to JsonArray(existingPending + rawLegacyRow)),
            )
            Files.writeString(stateFile, patchedRoot.toString())

            // 3. Reload a fresh engine on the same identity and flush: the raw legacy kind:445
            //    row MUST fail closed (dropped) while the classified ordinary chat row replays.
            val acceptingTransport = ScriptedTransport()
            val engine2 = BridgeProfileEngine(
                config = config,
                transport = acceptingTransport,
                onInboundMessage = { true },
            )
            assertNull(
                engine2.stateStore.quarantinedIdentityDir,
                "Same-owner bridge-state.json must load without identity quarantine",
            )
            val loadedPending = engine2.stateStore.pendingPublishes()
            assertEquals(2, loadedPending.size)
            val loadedLegacy = assertNotNull(loadedPending.singleOrNull { it.eventId == legacyOldestMarmot.id })
            assertFalse(loadedLegacy.isProtocolEvent, "Raw legacy row omits is_protocol_event and decodes false")
            assertEquals(StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_LEGACY, loadedLegacy.outboundSchemaVersion)
            val loadedChat = assertNotNull(loadedPending.singleOrNull { it.eventId == deferredChatEventId })
            assertFalse(loadedChat.isProtocolEvent)
            assertEquals(StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED, loadedChat.outboundSchemaVersion)

            assertEquals(1, engine2.flushPendingPublishes())
            assertEquals(listOf(deferredChatEventId), acceptingTransport.published.map { it.first.id })
            assertTrue(engine2.stateStore.pendingPublishes().isEmpty())
            engine2.stop()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * PR #34 round-2 pr-kimi P1 #2: `quarantineRoot` (`quarantined-identities/`) must be fsynced
     * immediately after creating `quarantineDir` and strictly BEFORE the first file rename so a
     * power loss cannot durably unlink a source file while losing the new quarantine directory.
     */
    @Test
    fun `quarantine fsyncs quarantineRoot before the first file rename`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("giza-bridge-quarantine-fsync-order-")
        try {
            val oldKey = KeyPair()
            val newKey = KeyPair()
            val kemalHex = KeyPair().pubKey.toHexKey().lowercase()
            val relay = "wss://relay.twentyone.ist"
            val oldConfig = BridgeProfileConfig(
                name = "fsync-order-agent",
                privateKeyHex = oldKey.privKey!!.toHexKey(),
                relays = listOf(relay),
                allowedUsersHex = setOf(kemalHex),
                allowedGroupsHex = emptySet(),
                stateDir = tempDir,
            )
            val oldEngine = BridgeProfileEngine(
                config = oldConfig,
                transport = ScriptedTransport(),
                onInboundMessage = { true },
            )
            oldEngine.prepareStart()
            oldEngine.stop()

            val events = CopyOnWriteArrayList<String>()
            val quarantineRoot = tempDir.resolve("quarantined-identities").normalize()
            BridgeDurableFiles.onDirectoryFsyncedForTest = { dir ->
                val norm = dir.normalize()
                if (norm == quarantineRoot) {
                    events += "fsync:quarantineRoot"
                } else if (norm.parent == quarantineRoot) {
                    events += "fsync:quarantineDir"
                }
            }
            try {
                val store = BridgeMlsStateStore(
                    stateDir = tempDir,
                    ownerPubkey = newKey.pubKey.toHexKey().lowercase(),
                    onQuarantineProgressForTest = { stage, _ ->
                        events += "progress:$stage"
                    },
                )
                assertNotNull(store.quarantinedIdentityDir)
            } finally {
                BridgeDurableFiles.onDirectoryFsyncedForTest = null
            }

            val journalIdx = events.indexOf("progress:__journal__")
            val rootFsyncIdx = events.indexOf("fsync:quarantineRoot")
            val firstMoveIdx = events.indexOfFirst { it.startsWith("progress:") && it != "progress:__journal__" }
            assertTrue(journalIdx >= 0, "Expected durable journal creation event ($events)")
            assertTrue(rootFsyncIdx > journalIdx, "quarantineRoot must be fsynced after journal creation ($events)")
            assertTrue(firstMoveIdx > rootFsyncIdx, "quarantineRoot MUST be fsynced BEFORE the first file rename ($events)")
        } finally {
            BridgeDurableFiles.onDirectoryFsyncedForTest = null
            tempDir.toFile().deleteRecursively()
        }
    }
}
