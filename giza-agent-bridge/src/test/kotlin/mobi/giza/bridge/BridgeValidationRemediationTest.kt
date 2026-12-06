package mobi.giza.bridge

import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.Log as QuartzLog
import com.vitorpamplona.quartz.utils.LogLevel
import com.vitorpamplona.quartz.utils.LogSink
import com.vitorpamplona.quartz.utils.TimeUtils
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mobi.giza.compose.extensions.QuartzLogRedaction

/**
 * Targeted regression tests for PR 2 bridge validation remediation:
 * - H1: Pre-tombstone approval snapshot resurrection & pre-subscription legacy outbox purge
 * - M1: Legacy coordinator DKG/FROST proposal & signer-set crash recovery migration
 * - M5: Disappearing messages (NIP-40 expiration & MLS retention) enforced and purged in history
 * - M6: History-only state owner binding & standalone identity quarantine
 * - M7: Per-room sharded JSONL O(1) appends & serialized JSON byte cap
 * - Low-1: Standalone bridge QuartzLogRedaction & quiet parsing on malformed decrypted payloads
 */
class BridgeValidationRemediationTest {

    private class NoopTransport : BridgeNostrTransport {
        val subscriptionUpdates = CopyOnWriteArrayList<String>()
        val published = CopyOnWriteArrayList<Event>()
        var onSubscriptionUpdated: (() -> Unit)? = null

        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit
        override suspend fun publish(
            event: Event,
            relays: Collection<String>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
        ): Int {
            published += event
            return 1
        }

        override suspend fun publishWithOutcome(
            event: Event,
            relays: Collection<String>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
        ): BridgePublishOutcome {
            published += event
            return BridgePublishOutcome(
                acceptedCount = 1,
                relayResults = relays.map { BridgeRelayPublishResult(it, BridgeRelayPublishStatus.ACCEPTED) },
            )
        }

        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
            onReconnect: (suspend () -> Unit)?,
            onEvent: suspend (Event) -> Unit,
        ) {
            subscriptionUpdates += subscriptionId
            onSubscriptionUpdated?.invoke()
        }

        override suspend fun close() = Unit
    }

    @Test
    fun h1PreTombstoneUpgradeDerivesTombstoneFromSettledDeliveryAndFailsClosedOnLegacyPrompts() = runBlocking {
        val dir = Files.createTempDirectory("giza-h1-upgrade-test")
        try {
            val agentKey = KeyPair()
            val agentHex = agentKey.pubKey.toHexKey()
            val senderHex = KeyPair().pubKey.toHexKey()
            val roomId = "11".repeat(32)
            val now = TimeUtils.now()
            val futureExpiry = now + 3_600L

            val promptEvictedWithDelivery = "aa".repeat(32)
            val promptLegacyUnproven = "bb".repeat(32)

            val fakeGroupEvent1 = NostrSignerInternal(KeyPair()).sign(
                EventTemplate<Event>(
                    createdAt = now,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", roomId)),
                    content = "ciphertext-1",
                ),
            )
            val fakeGroupEvent2 = NostrSignerInternal(KeyPair()).sign(
                EventTemplate<Event>(
                    createdAt = now,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", roomId)),
                    content = "ciphertext-2",
                ),
            )

            // Craft a pre-tombstone bridge-state.json + inbound-delivery-state.json:
            // 1) promptEvictedWithDelivery was settled and evicted from approvalPrompts, but its
            //    settled delivery remains in pendingInboundDeliveries AND its legacy schema=1
            //    pending publish still carries an unsettled embedded approvalPrompt.
            // 2) promptLegacyUnproven has NO settled delivery and NO tombstone, only a legacy
            //    schema=1 pending publish carrying an unsettled embedded approvalPrompt.
            val bridgeStateJson = buildJsonObject {
                put("version", 1)
                put("owner_pubkey", agentHex)
                put(
                    "pendingPublishes",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("eventId", fakeGroupEvent1.id)
                                put("eventJson", fakeGroupEvent1.toJson())
                                put("relays", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("wss://relay.example.com")) })
                                put("outbound_schema_version", 1)
                                put(
                                    "approval_prompt",
                                    buildJsonObject {
                                        put("room_id", roomId)
                                        put("agent_pubkey", agentHex)
                                        put("request_id", "req-evicted")
                                        put("prompt_event_id", promptEvictedWithDelivery)
                                        put("command_hash", "12".repeat(32))
                                        put("choices", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("once")) })
                                        put("created_at", now - 60)
                                        put("expires_at", futureExpiry)
                                        put("settled", false)
                                    },
                                )
                            },
                        )
                        add(
                            buildJsonObject {
                                put("eventId", fakeGroupEvent2.id)
                                put("eventJson", fakeGroupEvent2.toJson())
                                put("relays", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("wss://relay.example.com")) })
                                put("outbound_schema_version", 1)
                                put(
                                    "approval_prompt",
                                    buildJsonObject {
                                        put("room_id", roomId)
                                        put("agent_pubkey", agentHex)
                                        put("request_id", "req-legacy")
                                        put("prompt_event_id", promptLegacyUnproven)
                                        put("command_hash", "34".repeat(32))
                                        put("choices", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("once")) })
                                        put("created_at", now - 60)
                                        put("expires_at", futureExpiry)
                                        put("settled", false)
                                    },
                                )
                            },
                        )
                    },
                )
            }
            val deliveryStateJson = buildJsonObject {
                put("version", 1)
                put("owner_pubkey", agentHex)
                put("approvalPrompts", buildJsonArray {})
                put("settled_approval_tombstones", buildJsonObject {})
                put(
                    "pendingInboundDeliveries",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("profile", "agent-a")
                                put("room_id", roomId)
                                put("routing_id", roomId)
                                put("is_dm", false)
                                put("sender_pubkey", senderHex)
                                put("event_id", "cc".repeat(32))
                                put("created_at", now - 30)
                                put("text", "/approve req-evicted")
                                put(
                                    "approval_reply",
                                    buildJsonObject {
                                        put("request_id", "req-evicted")
                                        put("choice", "once")
                                        put("target_pubkey", agentHex)
                                        put("prompt_event_id", promptEvictedWithDelivery)
                                        put("command_hash", "12".repeat(32))
                                    },
                                )
                            },
                        )
                    },
                )
            }
            Files.writeString(dir.resolve("bridge-state.json"), bridgeStateJson.toString())
            Files.writeString(dir.resolve("inbound-delivery-state.json"), deliveryStateJson.toString())

            // Open upgraded engine and assert BOTH:
            // (a) BridgeMlsStateStore backfilled tombstone from pendingInboundDeliveries AND did NOT
            //     resurrect either legacy prompt;
            // (b) prepareStart() purges legacy schema=1 outbound rows BEFORE installing subscriptions.
            val transport = NoopTransport()
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "agent-a",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.example.com"),
                    allowedUsersHex = setOf(senderHex),
                    allowedGroupsHex = emptySet(),
                    stateDir = dir,
                ),
                transport = transport,
                onInboundMessage = { true },
            )
            assertTrue(
                engine.stateStore.isApprovalPromptSettled(promptEvictedWithDelivery),
                "Tombstone must be derived from settled delivery's approvalReply.promptEventId",
            )
            assertTrue(
                promptEvictedWithDelivery in engine.stateStore.settledApprovalTombstones(),
                "Durable tombstone map must record promptEventId from settled delivery",
            )
            assertNull(
                engine.stateStore.findActiveApprovalPrompt(roomId, agentHex, promptEvictedWithDelivery, "req-evicted", now),
                "Evicted pre-upgrade settled prompt must not be resurrected",
            )
            assertNull(
                engine.stateStore.findActiveApprovalPrompt(roomId, agentHex, promptLegacyUnproven, "req-legacy", now),
                "Legacy schema=1 embedded prompt whose settlement cannot be disproven must fail closed",
            )

            // Verify prepareStart() purges legacy unbound rows BEFORE updateSubscription() is called.
            var pendingAtSubscriptionTime = -1
            transport.onSubscriptionUpdated = {
                if (pendingAtSubscriptionTime == -1) {
                    pendingAtSubscriptionTime = engine.stateStore.pendingPublishes().size
                }
            }
            engine.prepareStart()
            assertEquals(
                0,
                pendingAtSubscriptionTime,
                "Legacy unclassified pending publishes must be purged before subscriptions open",
            )
            assertTrue(engine.stateStore.pendingPublishes().isEmpty())

            // Replay / fresh reply targeting either prompt must fail closed.
            val replayResult = engine.stateStore.trySettleAndRecordApprovalDelivery(
                roomId = roomId,
                agentPubkey = agentHex,
                requestId = "req-evicted",
                promptEventId = promptEvictedWithDelivery,
                choice = "once",
                deciderPubkey = senderHex,
                replyEventId = "dd".repeat(32),
                nowEpochSec = now,
                replyCreatedAt = now,
                buildDelivery = { error("Must not build second delivery for resurrected prompt") },
            )
            assertNull(replayResult)
            engine.stop()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun m1LegacyCoordinatorSnapshotsMissingBroadcastFlagsMigrateToUnsentOnUpgrade() {
        val dir = Files.createTempDirectory("giza-m1-frost-upgrade-test")
        try {
            val coordKey = KeyPair()
            val coordHex = coordKey.pubKey.toHexKey()
            val peerHex = KeyPair().pubKey.toHexKey()
            val hostHex = BridgeFrostProtocol.deriveHostPublicKey(coordKey.privKey!!).value.toByteArray().toHexKey()
            val roomId = "22".repeat(32)
            val dkgId = "dkg-legacy-1"
            val frostProposalId = "frost-legacy-proposal"
            val frostSignerSetId = "frost-legacy-signerset"

            // Legacy v1 frost-state.json omitting schema_version, proposal_sent, and signer_set_sent.
            val legacyFrostJson = buildJsonObject {
                put("owner_pubkey", coordHex)
                put(
                    "dkgSessions",
                    buildJsonObject {
                        put(
                            dkgId,
                            buildJsonObject {
                                put("id", dkgId)
                                put("transport", "MARMOT")
                                put("chat_room_id", roomId)
                                put("coordinator_pubkey", coordHex)
                                put("threshold", 2)
                                put(
                                    "participants",
                                    buildJsonArray {
                                        add(kotlinx.serialization.json.JsonPrimitive(coordHex))
                                        add(kotlinx.serialization.json.JsonPrimitive(peerHex))
                                    },
                                )
                                put("host_public_key", hostHex)
                                put("round1_random", "01".repeat(32))
                                put("round2_aux_random", "02".repeat(32))
                                put("approved", true)
                                put("stage", "COLLECTING_HOST_KEYS")
                                put("host_keys", buildJsonObject { put(coordHex, hostHex) })
                            },
                        )
                    },
                )
                put(
                    "frostSessions",
                    buildJsonObject {
                        put(
                            frostProposalId,
                            buildJsonObject {
                                put("id", frostProposalId)
                                put("transport", "MARMOT")
                                put("chat_room_id", roomId)
                                put("coordinator_pubkey", coordHex)
                                put("dkg_session_id", dkgId)
                                put("threshold", 2)
                                put("participant_count", 2)
                                put("signer_id", 0)
                                put("items", buildJsonArray {})
                                put("approved", true)
                                put("stage", "COLLECTING_NONCES")
                                put("nonces", buildJsonObject { put(coordHex, "aa".repeat(33)) })
                            },
                        )
                        put(
                            frostSignerSetId,
                            buildJsonObject {
                                put("id", frostSignerSetId)
                                put("transport", "MARMOT")
                                put("chat_room_id", roomId)
                                put("coordinator_pubkey", coordHex)
                                put("dkg_session_id", dkgId)
                                put("threshold", 2)
                                put("participant_count", 2)
                                put("signer_id", 0)
                                put("items", buildJsonArray {})
                                put("approved", true)
                                put("stage", "COLLECTING_PARTIALS")
                                put("signer_ids", buildJsonArray {
                                    add(kotlinx.serialization.json.JsonPrimitive(0))
                                    add(kotlinx.serialization.json.JsonPrimitive(1))
                                })
                                put("partials", buildJsonObject {})
                            },
                        )
                    },
                )
            }
            Files.writeString(dir.resolve("frost-state.json"), legacyFrostJson.toString())

            val store = BridgeFrostStore(
                stateDir = dir,
                ownerPubkey = coordHex,
                ownerHostPubkey = hostHex,
            )
            assertFalse(
                assertNotNull(store.getDkg(dkgId)).proposalSent,
                "Legacy DKG coordinator session with no peer host keys must migrate proposalSent=false",
            )
            assertFalse(
                assertNotNull(store.getFrost(frostProposalId)).proposalSent,
                "Legacy FROST coordinator session with no peer nonces must migrate proposalSent=false",
            )
            assertFalse(
                assertNotNull(store.getFrost(frostSignerSetId)).signerSetSent,
                "Legacy FROST coordinator session with signerIds and incomplete partials must migrate signerSetSent=false",
            )

            // Once coordinator marks them sent and reloads under v2, flags stay true.
            store.saveDkg(store.getDkg(dkgId)!!.copy(proposalSent = true))
            store.saveFrost(store.getFrost(frostProposalId)!!.copy(proposalSent = true))
            store.saveFrost(store.getFrost(frostSignerSetId)!!.copy(signerSetSent = true))
            val reloaded = BridgeFrostStore(stateDir = dir, ownerPubkey = coordHex, ownerHostPubkey = hostHex)
            assertTrue(reloaded.getDkg(dkgId)!!.proposalSent)
            assertTrue(reloaded.getFrost(frostProposalId)!!.proposalSent)
            assertTrue(reloaded.getFrost(frostSignerSetId)!!.signerSetSent)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun m5DisappearingMessagesExpireFromQueryAndArePurgedFromDiskAcrossRestart() {
        val dir = Files.createTempDirectory("giza-m5-expiry-test")
        try {
            val clock = AtomicLong(1_700_000_000L)
            val owner = "aa".repeat(32)
            val roomId = "33".repeat(32)
            val sender = "44".repeat(32)

            val store = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                nowSeconds = { clock.get() },
            )
            // Already-expired message is rejected on write.
            assertFalse(
                store.record(
                    BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "e1".repeat(32),
                        senderPubkey = sender,
                        createdAt = clock.get() - 100,
                        text = "already expired secret",
                        expiresAt = clock.get(),
                    ),
                ),
            )
            // Ephemeral message (expires in 60s) and persistent message (no expiry).
            assertTrue(
                store.record(
                    BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "e2".repeat(32),
                        senderPubkey = sender,
                        createdAt = clock.get(),
                        text = "ephemeral secret payload",
                        expiresAt = clock.get() + 60,
                    ),
                ),
            )
            assertTrue(
                store.record(
                    BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "e3".repeat(32),
                        senderPubkey = sender,
                        createdAt = clock.get() + 1,
                        text = "permanent message",
                        expiresAt = null,
                    ),
                ),
            )
            assertEquals(2, store.query(roomId).messages.size)

            // Advance clock past expiry: query must drop AND purge ephemeral plaintext from disk.
            clock.set(1_700_000_060L)
            val afterExpiry = store.query(roomId)
            assertEquals(listOf("e3".repeat(32)), afterExpiry.messages.map { it.eventId })
            val onDiskAfterQuery = Files.readString(store.shardFileForRoom(roomId))
            assertFalse(onDiskAfterQuery.contains("ephemeral secret payload"), "Expired plaintext must be purged from disk")

            // Also test load-time purging across restart when expiry elapses while offline.
            assertTrue(
                store.record(
                    BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "e4".repeat(32),
                        senderPubkey = sender,
                        createdAt = clock.get(),
                        text = "offline-expired secret",
                        expiresAt = clock.get() + 30,
                    ),
                ),
            )
            clock.set(1_700_000_120L)
            val restarted = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                nowSeconds = { clock.get() },
            )
            assertEquals(listOf("e3".repeat(32)), restarted.query(roomId).messages.map { it.eventId })
            val onDiskAfterRestart = Files.readString(restarted.shardFileForRoom(roomId))
            assertFalse(onDiskAfterRestart.contains("offline-expired secret"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun m6HistoryOnlyStateQuarantinesOnIdentityMismatchOrLegacyOwnerlessRestore() {
        val dir1 = Files.createTempDirectory("giza-m6-sharded-quarantine")
        val dir2 = Files.createTempDirectory("giza-m6-legacy-quarantine")
        try {
            val ownerA = "a1".repeat(32)
            val ownerB = "b2".repeat(32)
            val roomId = "55".repeat(32)
            val sender = "66".repeat(32)

            // Case 1: Sharded history-only state owned by A, opened by B with NO bridge-state.json.
            val storeA = BridgeMessageHistoryStore(stateDir = dir1, ownerPubkey = ownerA)
            assertTrue(
                storeA.record(
                    BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "f1".repeat(32),
                        senderPubkey = sender,
                        createdAt = 1_700_000_000L,
                        text = "identity A private history",
                    ),
                ),
            )
            val storeB = BridgeMessageHistoryStore(stateDir = dir1, ownerPubkey = ownerB)
            assertNotNull(storeB.quarantinedIdentityDir, "History-only mismatch must quarantine previous identity history")
            assertEquals(ownerB, storeB.ownerPubkey())
            assertTrue(storeB.query(roomId).messages.isEmpty(), "Identity B must not read Identity A history")
            assertTrue(
                Files.isDirectory(storeB.quarantinedIdentityDir!!.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME)),
                "Quarantined directory must contain moved message-history/",
            )

            // Case 2: Legacy ownerless message-history.json alone in stateDir fails closed under ownerB.
            val legacyJson = buildJsonObject {
                put("version", 1)
                put(
                    "rooms",
                    buildJsonObject {
                        put(
                            roomId,
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("room_id", roomId)
                                        put("routing_id", roomId)
                                        put("is_dm", false)
                                        put("event_id", "f2".repeat(32))
                                        put("sender_pubkey", sender)
                                        put("created_at", 1_700_000_000L)
                                        put("text", "legacy ownerless secret")
                                    },
                                )
                            },
                        )
                    },
                )
            }
            Files.writeString(dir2.resolve("message-history.json"), legacyJson.toString())
            val storeB2 = BridgeMessageHistoryStore(stateDir = dir2, ownerPubkey = ownerB)
            assertNotNull(storeB2.quarantinedIdentityDir, "Ownerless non-empty legacy message-history.json must quarantine")
            assertTrue(storeB2.query(roomId).messages.isEmpty())
            assertFalse(Files.exists(dir2.resolve("message-history.json")))
            assertTrue(Files.isRegularFile(storeB2.quarantinedIdentityDir!!.resolve("message-history.json")))
        } finally {
            dir1.toFile().deleteRecursively()
            dir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun m7PerRoomShardedAppendsStayO1AndBoundJsonEscapedRecordSize() {
        val dir = Files.createTempDirectory("giza-m7-write-amp-test")
        try {
            val owner = "77".repeat(32)
            val sender = "88".repeat(32)
            val store = BridgeMessageHistoryStore(
                stateDir = dir,
                maxRooms = 16,
                maxMessagesPerRoom = 100,
                ownerPubkey = owner,
            )
            // Populate 12 rooms x 50 large messages (~120 KiB/room, ~1.4 MiB total).
            val bigBody = "a".repeat(2_000)
            for (r in 0 until 12) {
                val roomId = r.toString(16).padStart(2, '0').repeat(32)
                for (m in 0 until 50) {
                    val eventId = "${r.toString(16).padStart(2, '0')}${m.toString(16).padStart(4, '0')}".padEnd(64, '0')
                    assertTrue(
                        store.record(
                            BridgeStoredMessage(
                                roomId = roomId,
                                routingId = roomId,
                                isDm = false,
                                eventId = eventId,
                                senderPubkey = sender,
                                createdAt = 1_700_000_000L + m,
                                text = bigBody,
                            ),
                        ),
                    )
                }
            }
            val compactionsBefore = store.compactionCountForTest
            val targetRoom = "00".repeat(32)
            // Append 1 short message to room 0: must write ONLY that single line (< 1 KiB), NOT ~1.4 MiB.
            assertTrue(
                store.record(
                    BridgeStoredMessage(
                        roomId = targetRoom,
                        routingId = targetRoom,
                        isDm = false,
                        eventId = "99".repeat(32),
                        senderPubkey = sender,
                        createdAt = 1_700_001_000L,
                        text = "single short message",
                    ),
                ),
            )
            assertEquals(compactionsBefore, store.compactionCountForTest, "Steady-state append must not trigger compaction")
            assertTrue(
                store.lastWriteBytesForTest < 1_024,
                "Steady-state append must be O(1) single-line write, got ${store.lastWriteBytesForTest} bytes",
            )

            // Pathological JSON escaping (8192 control chars would expand to ~49 KiB without JSON cap).
            val pathological = "\u0001".repeat(8_192)
            assertTrue(
                store.record(
                    BridgeStoredMessage(
                        roomId = targetRoom,
                        routingId = targetRoom,
                        isDm = false,
                        eventId = "9a".repeat(32),
                        senderPubkey = sender,
                        createdAt = 1_700_001_001L,
                        text = pathological,
                    ),
                ),
            )
            assertTrue(
                store.lastWriteBytesForTest <= BridgeMessageHistoryStore.MAX_STORED_RECORD_JSON_BYTES + 1,
                "JSON-escaped record must stay within MAX_STORED_RECORD_JSON_BYTES, got ${store.lastWriteBytesForTest}",
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun low1BridgeInstallsQuartzLogRedactionAndNeverLogsMalformedDecryptedPlaintext() = runBlocking {
        val dir = Files.createTempDirectory("giza-low1-log-redaction-test")
        val originalSink = QuartzLog.sink
        val captured = CopyOnWriteArrayList<String>()
        try {
            val agentKey = KeyPair()
            val senderKey = KeyPair()
            val agentHex = agentKey.pubKey.toHexKey()
            val senderHex = senderKey.pubKey.toHexKey()

            // Install capturing sink BEFORE engine init, then let engine wrap it with QuartzLogRedaction.
            QuartzLog.sink = object : LogSink {
                override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
                    captured += "$tag:$message:${throwable?.message ?: ""}"
                }
            }
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "agent-log-test",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.example.com"),
                    allowedUsersHex = setOf(senderHex),
                    allowedGroupsHex = emptySet(),
                    stateDir = dir,
                ),
                transport = NoopTransport(),
                onInboundMessage = { true },
            )

            val secretSentinel = "SUPER_SECRET_DECRYPTED_PLAINTEXT_SENTINEL_987654321"
            val senderSigner = NostrSignerInternal(senderKey)
            val encryptedMalformedSeal = senderSigner.nip44Encrypt("{malformed-seal $secretSentinel", agentHex)
            val wrap = senderSigner.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GiftWrapEvent.KIND,
                    tags = arrayOf(arrayOf("p", agentHex)),
                    content = encryptedMalformedSeal,
                ),
            )
            engine.handleRelayEvent(wrap)

            // Also verify direct upstream Event.fromJsonOrNull warning is redacted by QuartzLogRedaction.
            Event.fromJsonOrNull("{upstream-malformed $secretSentinel")

            assertTrue(
                captured.none { it.contains(secretSentinel) },
                "Malformed decrypted plaintext leaked into Quartz logs: $captured",
            )
            assertTrue(
                captured.any { it.contains("Unable to parse event JSON: <redacted>") },
                "QuartzLogRedaction must intercept upstream Event.fromJsonOrNull warnings",
            )
            engine.stop()
        } finally {
            QuartzLog.sink = originalSink
            dir.toFile().deleteRecursively()
        }
    }
}
