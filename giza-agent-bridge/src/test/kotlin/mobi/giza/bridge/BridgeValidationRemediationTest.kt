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
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
                    val stack = throwable?.stackTraceToString() ?: ""
                    captured += "$tag:$message:$stack"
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
            val agentSigner = NostrSignerInternal(agentKey)
            val malformedSealPayload = "{malformed-seal $secretSentinel"
            val encryptedMalformedSeal = senderSigner.nip44Encrypt(malformedSealPayload, agentHex)
            val wrap1 = senderSigner.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GiftWrapEvent.KIND,
                    tags = arrayOf(arrayOf("p", agentHex)),
                    content = encryptedMalformedSeal,
                ),
            )
            // Positively verify wrap1 is validly signed and decrypts to the malformed seal payload.
            assertEquals(malformedSealPayload, agentSigner.nip44Decrypt(wrap1.content, wrap1.pubKey))
            assertNull(engine.handleGiftWrap(wrap1))

            // Also exercise malformed inner rumor inside a validly signed kind:13 SealEvent.
            val malformedRumorPayload = "{malformed-rumor $secretSentinel"
            val encryptedMalformedRumor = senderSigner.nip44Encrypt(malformedRumorPayload, agentHex)
            val validSeal = senderSigner.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent.KIND,
                    tags = emptyArray(),
                    content = encryptedMalformedRumor,
                ),
            )
            val wrap2 = senderSigner.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GiftWrapEvent.KIND,
                    tags = arrayOf(arrayOf("p", agentHex)),
                    content = senderSigner.nip44Encrypt(validSeal.toJson(), agentHex),
                ),
            )
            assertEquals(malformedRumorPayload, agentSigner.nip44Decrypt(validSeal.content, validSeal.pubKey))
            assertNull(engine.handleGiftWrap(wrap2))

            // Also verify direct upstream Event.fromJsonOrNull warning + throwable cause are redacted.
            Event.fromJsonOrNull("{upstream-malformed $secretSentinel")
            QuartzLog.w(
                "Event",
                "Unable to parse event JSON: {\"content\":\"$secretSentinel\"}",
                IllegalArgumentException("cause with $secretSentinel"),
            )

            assertTrue(
                captured.none { it.contains(secretSentinel) },
                "Malformed decrypted plaintext leaked into Quartz logs/throwables: $captured",
            )
            assertTrue(
                captured.count { it.contains("Unable to parse event JSON: <redacted>") } >= 2,
                "QuartzLogRedaction must intercept upstream Event.fromJsonOrNull warnings and throwables",
            )
            engine.stop()
        } finally {
            QuartzLog.sink = originalSink
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun h1LegacyApprovalInvalidationRemainsFailClosedAcrossCrashBetweenPromptAndOutboxCleanup() = runBlocking {
        val dir = Files.createTempDirectory("giza-h1-crash-order-test")
        try {
            val agentKey = KeyPair()
            val agentHex = agentKey.pubKey.toHexKey()
            val roomId = "22".repeat(32)
            val promptId = "de".repeat(32)
            val now = TimeUtils.now()
            val futureExpiry = now + 3_600L

            val fakeGroupEvent = NostrSignerInternal(KeyPair()).sign(
                EventTemplate<Event>(
                    createdAt = now,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", roomId)),
                    content = "ciphertext-legacy-crash",
                ),
            )

            fun writeLegacyFiles() {
                val bridgeStateJson = buildJsonObject {
                    put("version", 1)
                    put("owner_pubkey", agentHex)
                    put(
                        "pendingPublishes",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("eventId", fakeGroupEvent.id)
                                    put("eventJson", fakeGroupEvent.toJson())
                                    put("relays", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("wss://relay.example.com")) })
                                    put("outbound_schema_version", 1)
                                    put(
                                        "approval_prompt",
                                        buildJsonObject {
                                            put("room_id", roomId)
                                            put("agent_pubkey", agentHex)
                                            put("request_id", "req-crash")
                                            put("prompt_event_id", promptId)
                                            put("command_hash", "ab".repeat(32))
                                            put("choices", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("once")) })
                                            put("created_at", now - 30)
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
                    put(
                        "approvalPrompts",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("room_id", roomId)
                                    put("agent_pubkey", agentHex)
                                    put("request_id", "req-crash")
                                    put("prompt_event_id", promptId)
                                    put("command_hash", "ab".repeat(32))
                                    put("choices", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("once")) })
                                    put("created_at", now - 30)
                                    put("expires_at", futureExpiry)
                                    put("settled", false)
                                },
                            )
                        },
                    )
                    put("settled_approval_tombstones", buildJsonObject {})
                    put("pendingInboundDeliveries", buildJsonArray {})
                }
                Files.writeString(dir.resolve("bridge-state.json"), bridgeStateJson.toString())
                Files.writeString(dir.resolve("inbound-delivery-state.json"), deliveryStateJson.toString())
            }

            // Case 1: crash BEFORE removing live prompt -> embedded legacy marker MUST still exist
            // on disk so the subsequent restart retries removal and strips the live prompt.
            writeLegacyFiles()
            var crashedBeforeRemoval = false
            try {
                BridgeMlsStateStore(
                    stateDir = dir,
                    ownerPubkey = agentHex,
                    onBeforeLegacyPromptRemovalForTest = { throw IllegalStateException("simulated crash before prompt removal") },
                )
            } catch (_: IllegalStateException) {
                crashedBeforeRemoval = true
            }
            assertTrue(crashedBeforeRemoval)
            val diskAfterCrash1 = Files.readString(dir.resolve("bridge-state.json"))
            assertTrue(
                diskAfterCrash1.contains(promptId),
                "Embedded legacy marker must survive crash before prompt removal so restart retries cleanup",
            )
            val recovered1 = BridgeMlsStateStore(stateDir = dir, ownerPubkey = agentHex)
            assertNull(
                recovered1.findActiveApprovalPrompt(roomId, agentHex, promptId, "req-crash", now),
                "Restart after pre-removal crash must strip the legacy live prompt",
            )
            assertNull(recovered1.pendingPublishes().single().approvalPrompt)

            // Case 2: crash AFTER removing live prompt and BEFORE clearing embedded marker ->
            // live prompt MUST ALREADY be gone on disk (fail closed), and restart clears the marker.
            writeLegacyFiles()
            var crashedBetweenSteps = false
            try {
                BridgeMlsStateStore(
                    stateDir = dir,
                    ownerPubkey = agentHex,
                    onBeforeClearLegacyEmbeddedPromptsForTest = { throw IllegalStateException("simulated crash between steps") },
                )
            } catch (_: IllegalStateException) {
                crashedBetweenSteps = true
            }
            assertTrue(crashedBetweenSteps)
            val deliveryAfterCrash2 = Files.readString(dir.resolve("inbound-delivery-state.json"))
            assertFalse(
                deliveryAfterCrash2.contains(promptId),
                "Live unsettled legacy prompt must already be removed from inbound-delivery-state.json before embedded marker is cleared",
            )
            val recovered2 = BridgeMlsStateStore(stateDir = dir, ownerPubkey = agentHex)
            assertNull(
                recovered2.findActiveApprovalPrompt(roomId, agentHex, promptId, "req-crash", now),
                "Restart after mid-cleanup crash must remain fail-closed",
            )
            assertNull(recovered2.pendingPublishes().single().approvalPrompt)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun m7JsonlHistoryAppendFsyncsShardAndDirectoryBeforeOutboxDeletion() = runBlocking {
        val dir = Files.createTempDirectory("giza-m7-fsync-order-test")
        val previousDirHook = BridgeDurableFiles.onDirectoryFsyncedForTest
        try {
            val agentKey = KeyPair()
            val agentHex = agentKey.pubKey.toHexKey()
            val senderHex = KeyPair().pubKey.toHexKey()
            val roomId = "33".repeat(32)
            val now = TimeUtils.now()
            val groupEv = NostrSignerInternal(KeyPair()).sign(
                EventTemplate<Event>(
                    createdAt = now,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", roomId)),
                    content = "ciphertext-history-order",
                ),
            )

            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "agent-fsync-order",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.example.com"),
                    allowedUsersHex = setOf(senderHex),
                    allowedGroupsHex = emptySet(),
                    stateDir = dir,
                ),
                transport = NoopTransport(),
                onInboundMessage = { true },
            )
            engine.stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = groupEv.id,
                    eventJson = groupEv.toJson(),
                    relays = listOf("wss://relay.example.com"),
                    isProtocolEvent = false,
                    outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                    historyMessage = BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "ef".repeat(32),
                        senderPubkey = agentHex,
                        createdAt = now,
                        text = "durable-order-message",
                    ),
                ),
            )

            val order = CopyOnWriteArrayList<String>()
            val normalizedStateDir = dir.normalize()
            val historyDir = dir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME).normalize()
            BridgeDurableFiles.onDirectoryFsyncedForTest = { syncedDir ->
                when (syncedDir.normalize()) {
                    normalizedStateDir -> order += "state-dir-fsync"
                    historyDir -> order += "history-dir-fsync"
                }
            }
            engine.historyStore.onAppendSyncedForTest = { _, dirFsynced ->
                order += "shard-synced:$dirFsynced"
            }
            engine.stateStore.onBridgeStateDirSynced = {
                order += "outbox-updated"
            }

            // First ever message on a fresh profile (no `message-history/` directory yet):
            // must fsync parent `stateDir` on directory creation, fsync `historyDir` for both
            // `meta.json` AND the new shard, and force the shard strictly before outbox removal.
            val accepted = engine.flushPendingPublishes()
            assertEquals(1, accepted)
            val stateDirFsyncIdx = order.indexOf("state-dir-fsync")
            val historyDirFsyncCount = order.count { it == "history-dir-fsync" }
            val lastHistoryDirFsyncIdx = order.lastIndexOf("history-dir-fsync")
            val shardSyncIdx = order.indexOf("shard-synced:true")
            val outboxUpdateIdx = order.indexOf("outbox-updated")
            assertTrue(stateDirFsyncIdx >= 0, "Creating message-history/ must fsync parent stateDir: $order")
            assertTrue(
                historyDirFsyncCount >= 2,
                "Expected historyDir fsync for both meta.json and new shard creation: $order",
            )
            assertTrue(shardSyncIdx >= 0, "JSONL append must force shard to disk: $order")
            assertTrue(outboxUpdateIdx >= 0, "Outbox must update after history persistence: $order")
            assertTrue(
                stateDirFsyncIdx < shardSyncIdx &&
                    lastHistoryDirFsyncIdx < outboxUpdateIdx &&
                    shardSyncIdx < outboxUpdateIdx,
                "Parent stateDir fsync, shard force, and historyDir fsync must all complete strictly before outbox removal: $order",
            )

            // Second room shard when meta.json ALREADY exists: proves new-shard creation itself
            // fsyncs `historyDir` (without relying on persistMeta()) before outbox removal.
            order.clear()
            val roomId2 = "34".repeat(32)
            val groupEv2 = NostrSignerInternal(KeyPair()).sign(
                EventTemplate<Event>(
                    createdAt = now + 1,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", roomId2)),
                    content = "ciphertext-history-order-2",
                ),
            )
            engine.stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = groupEv2.id,
                    eventJson = groupEv2.toJson(),
                    relays = listOf("wss://relay.example.com"),
                    isProtocolEvent = false,
                    outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                    historyMessage = BridgeStoredMessage(
                        roomId = roomId2,
                        routingId = roomId2,
                        isDm = false,
                        eventId = "f0".repeat(32),
                        senderPubkey = agentHex,
                        createdAt = now + 1,
                        text = "durable-order-message-room-2",
                    ),
                ),
            )
            order.clear()
            assertEquals(1, engine.flushPendingPublishes())
            val room2HistoryDirIdx = order.indexOf("history-dir-fsync")
            val room2ShardIdx = order.indexOf("shard-synced:true")
            val room2OutboxIdx = order.indexOf("outbox-updated")
            assertTrue(
                room2HistoryDirIdx >= 0 && room2ShardIdx >= 0 && room2OutboxIdx >= 0 &&
                    room2HistoryDirIdx < room2OutboxIdx && room2ShardIdx < room2OutboxIdx,
                "New shard creation with existing meta.json must independently fsync historyDir before outbox removal: $order",
            )
            engine.stop()
        } finally {
            BridgeDurableFiles.onDirectoryFsyncedForTest = previousDirHook
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun m5ExpiredOutboundDisappearingPlaintextIsPurgedFromOutboxDuringRelayOutage() = runBlocking {
        val dir = Files.createTempDirectory("giza-m5-outbox-expiry-test")
        try {
            val agentKey = KeyPair()
            val agentHex = agentKey.pubKey.toHexKey()
            val senderHex = KeyPair().pubKey.toHexKey()
            val roomId = "44".repeat(32)
            val now = TimeUtils.now()
            val expiredSecretText = "EPHEMERAL_OUTBOX_SECRET_SHOULD_VANISH_12345"
            val groupEv = NostrSignerInternal(KeyPair()).sign(
                EventTemplate<Event>(
                    createdAt = now - 120,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", roomId), arrayOf("expiration", (now - 10).toString())),
                    content = "ciphertext-expired-outbound",
                ),
            )

            // Seed bridge-state.json directly with a pending disappearing outbound chat row that
            // has already expired while relays are offline.
            val seedStore = BridgeMlsStateStore(stateDir = dir, ownerPubkey = agentHex)
            seedStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = groupEv.id,
                    eventJson = groupEv.toJson(),
                    relays = listOf("wss://relay.example.com"),
                    isProtocolEvent = false,
                    outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                    historyMessage = BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "99".repeat(32),
                        senderPubkey = agentHex,
                        createdAt = now - 120,
                        text = expiredSecretText,
                        expiresAt = now - 10,
                    ),
                ),
            )
            assertTrue(
                Files.readString(dir.resolve("bridge-state.json")).contains(expiredSecretText),
                "Precondition: expired plaintext is present in bridge-state.json before restart/flush",
            )

            // Offline transport that fails all publishes (ongoing relay outage).
            val offlineTransport = object : BridgeNostrTransport {
                override fun connectedRelayCount(): Int = 0
                override suspend fun ensureRelays(relays: Collection<String>) = Unit
                override suspend fun publish(
                    event: Event,
                    relays: Collection<String>,
                    signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
                ): Int = 0

                override suspend fun publishWithOutcome(
                    event: Event,
                    relays: Collection<String>,
                    signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
                ): BridgePublishOutcome = BridgePublishOutcome(
                    acceptedCount = 0,
                    relayResults = relays.map {
                        BridgeRelayPublishResult(it, BridgeRelayPublishStatus.RETRYABLE_FAILURE, "offline")
                    },
                )

                override suspend fun updateSubscription(
                    subscriptionId: String,
                    relays: Collection<String>,
                    filters: List<BridgeSubscriptionFilter>,
                    signer: com.vitorpamplona.quartz.nip01Core.signers.NostrSigner?,
                    onReconnect: (suspend () -> Unit)?,
                    onEvent: suspend (Event) -> Unit,
                ) = Unit

                override suspend fun close() = Unit
            }

            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "agent-outage-expiry",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.example.com"),
                    allowedUsersHex = setOf(senderHex),
                    allowedGroupsHex = emptySet(),
                    stateDir = dir,
                ),
                transport = offlineTransport,
                onInboundMessage = { true },
            )
            engine.prepareStart()
            engine.flushPendingPublishes()

            assertTrue(
                engine.stateStore.pendingPublishes().isEmpty(),
                "Expired disappearing chat row must be dropped from durable outbox even during relay outage",
            )
            assertFalse(
                Files.readString(dir.resolve("bridge-state.json")).contains(expiredSecretText),
                "Expired outbound plaintext must not remain in bridge-state.json on disk",
            )
            assertTrue(
                engine.historyStore.query(roomId = roomId, nowEpochSec = now).messages.isEmpty(),
            )

            // Also verify replay-time (in-process post-startup) purge inside flushPendingPublishes()
            // without a restart: enqueue an expired disappearing row into the live running engine
            // and confirm flushPendingPublishes() purges it during an ongoing relay outage.
            val replaySecretText = "REPLAY_TIME_EPHEMERAL_OUTBOX_SECRET_67890"
            val replayGroupEv = NostrSignerInternal(KeyPair()).sign(
                EventTemplate<Event>(
                    createdAt = now - 60,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", roomId), arrayOf("expiration", (now - 1).toString())),
                    content = "ciphertext-expired-replay-outbound",
                ),
            )
            engine.stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = replayGroupEv.id,
                    eventJson = replayGroupEv.toJson(),
                    relays = listOf("wss://relay.example.com"),
                    isProtocolEvent = false,
                    outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                    historyMessage = BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "98".repeat(32),
                        senderPubkey = agentHex,
                        createdAt = now - 60,
                        text = replaySecretText,
                        expiresAt = now - 1,
                    ),
                ),
            )
            assertTrue(
                Files.readString(dir.resolve("bridge-state.json")).contains(replaySecretText),
                "Precondition: replay-time expired plaintext exists on disk before flush",
            )
            engine.flushPendingPublishes()
            assertTrue(
                engine.stateStore.pendingPublishes().isEmpty(),
                "flushPendingPublishes() must drop replay-time expired disappearing rows during outage",
            )
            assertFalse(
                Files.readString(dir.resolve("bridge-state.json")).contains(replaySecretText),
                "Replay-time expired outbound plaintext must be purged from bridge-state.json on flush",
            )
            engine.stop()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun m5ResidualExpiredUndeliveredInboundChatIsPurgedBeforeIpcReplayAndAcrossRestartWhileKeepingDedupe() = runBlocking {
        val dir = Files.createTempDirectory("giza-m5-residual-inbound-expiry-test")
        try {
            val agentKey = KeyPair()
            val senderKey = KeyPair()
            val agentHex = agentKey.pubKey.toHexKey()
            val senderHex = senderKey.pubKey.toHexKey()
            val roomId = "44".repeat(32)
            val now = TimeUtils.now()
            val expiredText = "UNDELIVERED_DISAPPEARING_INBOUND_SECRET_77777"
            val liveText = "LIVE_DISAPPEARING_INBOUND_MESSAGE_88888"
            val expiredEventId = "e1".repeat(32)
            val liveEventId = "e2".repeat(32)

            val delivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            var subscriberOnline = false
            val engine = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "agent-inbound-expiry",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.example.com"),
                    allowedUsersHex = setOf(senderHex),
                    allowedGroupsHex = emptySet(),
                    stateDir = dir,
                ),
                transport = NoopTransport(),
                onInboundMessage = { msg ->
                    if (!subscriberOnline) {
                        false
                    } else {
                        delivered += msg
                        true
                    }
                },
            )

            // 1. Persist an already-expired undelivered chat delivery + a still-live chat delivery
            //    while no IPC subscriber is connected (simulating offline IPC client during TTL expiry).
            val expiredDelivery = BridgeInboundMessage(
                profile = "agent-inbound-expiry",
                roomId = roomId,
                routingId = roomId,
                isDm = false,
                eventId = expiredEventId,
                senderPubkey = senderHex,
                createdAt = now - 30L,
                text = expiredText,
                expiresAt = now - 1L,
            )
            val liveDelivery = BridgeInboundMessage(
                profile = "agent-inbound-expiry",
                roomId = roomId,
                routingId = roomId,
                isDm = false,
                eventId = liveEventId,
                senderPubkey = senderHex,
                createdAt = now - 5L,
                text = liveText,
                expiresAt = now + 600L,
            )
            assertFalse(
                expiredDelivery.toString().contains(expiredText),
                "BridgeInboundMessage.toString() must redact chat plaintext",
            )
            // Record at `now - 10` (while still unexpired) so expiredText is genuinely persisted on disk first,
            // then expires at `now - 1` before any IPC subscriber connects!
            engine.stateStore.recordInboundDelivery(expiredEventId, expiredDelivery, nowEpochSec = now - 10L)
            engine.stateStore.recordInboundDelivery(liveEventId, liveDelivery, nowEpochSec = now - 10L)
            assertTrue(
                Files.readString(dir.resolve("inbound-delivery-state.json")).contains(expiredText),
                "Precondition: disappearing inbound plaintext is persisted while unexpired",
            )

            // 2. When IPC subscriber reconnects at `now` and drains pending deliveries, expired plaintext is
            //    purged from disk WITHOUT delivering over IPC, while processedEventIds retains dedupe!
            subscriberOnline = true
            val count = engine.flushPendingInboundDeliveries()
            assertEquals(1, count, "Only non-expired inbound chat message may be delivered over IPC")
            assertEquals(listOf(liveEventId), delivered.map { it.eventId })
            assertTrue(delivered.none { it.text == expiredText })
            assertTrue(
                engine.stateStore.hasProcessedEvent(expiredEventId),
                "Purging expired inbound delivery must preserve processedEventIds deduplication",
            )
            assertFalse(
                Files.readString(dir.resolve("inbound-delivery-state.json")).contains(expiredText),
                "Expired inbound plaintext must be purged from inbound-delivery-state.json on disk",
            )

            // 3. Also verify cold-restart startup purge before any IPC subscriber connects.
            val restartExpiredId = "e3".repeat(32)
            val restartExpiredText = "COLD_RESTART_EXPIRED_INBOUND_SECRET_99999"
            engine.stateStore.recordInboundDelivery(
                restartExpiredId,
                expiredDelivery.copy(eventId = restartExpiredId, text = restartExpiredText, expiresAt = now - 5L),
                nowEpochSec = now - 20L,
            )
            assertTrue(
                Files.readString(dir.resolve("inbound-delivery-state.json")).contains(restartExpiredText),
                "Precondition: second disappearing inbound plaintext is on disk prior to cold restart",
            )
            engine.stop()

            val restartedDelivered = CopyOnWriteArrayList<BridgeInboundMessage>()
            val restarted = BridgeProfileEngine(
                config = BridgeProfileConfig(
                    name = "agent-inbound-expiry",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.example.com"),
                    allowedUsersHex = setOf(senderHex),
                    allowedGroupsHex = emptySet(),
                    stateDir = dir,
                ),
                transport = NoopTransport(),
                onInboundMessage = { msg ->
                    restartedDelivered += msg
                    true
                },
            )
            restarted.prepareStart()
            assertEquals(0, restarted.flushPendingInboundDeliveries())
            assertTrue(restartedDelivered.isEmpty())
            assertTrue(restarted.stateStore.hasProcessedEvent(restartExpiredId))
            assertFalse(
                Files.readString(dir.resolve("inbound-delivery-state.json")).contains(restartExpiredText),
                "Cold restart must purge expired inbound plaintext from disk immediately",
            )
            restarted.stop()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun historyStoreThrottlesExpiryCompactionUnderRapidShortTtlFloodAndFlushesCleanlyOnStop() {
        val dir = Files.createTempDirectory("giza-history-expiry-dos-test")
        try {
            val owner = "aa".repeat(32)
            val sender = "bb".repeat(32)
            val roomId = "cc".repeat(32)
            val store = BridgeMessageHistoryStore(
                stateDir = dir,
                maxRooms = 16,
                maxMessagesPerRoom = 500,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 60L,
            )

            val t0 = 1_700_000_000L
            // Seed 150 permanent messages so a full-shard rewrite would be expensive if triggered per message.
            for (i in 0 until 150) {
                assertTrue(
                    store.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "10${i.toString(16).padStart(4, '0')}".padEnd(64, '0'),
                            senderPubkey = sender,
                            createdAt = t0 + i,
                            text = "permanent-$i-" + "x".repeat(512),
                        ),
                        nowEpochSec = t0 + 200L,
                    ),
                )
            }
            val baseCompactions = store.compactionCountForTest

            // Now flood 40 rapid 1-second-TTL disappearing messages 1 second apart (within the 60s cooldown):
            // each arriving message sees the previous 1s-TTL message expired!
            val expiredCanaryPrefix = "EPHEMERAL_FLOOD_SECRET_"
            for (k in 0 until 40) {
                val now = t0 + 300L + k
                assertTrue(
                    store.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "20${k.toString(16).padStart(4, '0')}".padEnd(64, '0'),
                            senderPubkey = sender,
                            createdAt = now,
                            text = "$expiredCanaryPrefix$k",
                            expiresAt = now + 1L,
                        ),
                        nowEpochSec = now,
                    ),
                )
            }

            // First expiry compacted once; the remaining ~38 expiries inside the 60s window MUST NOT
            // rewrite and fsync the whole shard on every single message!
            val compactionsDuringFlood = store.compactionCountForTest - baseCompactions
            assertTrue(
                compactionsDuringFlood <= 1,
                "Expiry compaction must be throttled during cooldown window (expected <= 1, got $compactionsDuringFlood)",
            )

            // Queries immediately hide all expired entries in memory even while disk compaction is deferred.
            val afterFloodNow = t0 + 400L
            val visible = store.query(roomId = roomId, limit = 500, nowEpochSec = afterFloodNow).messages
            assertEquals(150, visible.size)
            assertTrue(visible.none { it.text.startsWith(expiredCanaryPrefix) })

            // Shutdown / explicit flushPendingCompactions scrubs all deferred expired entries from the .jsonl shard!
            store.flushPendingCompactions(nowEpochSec = afterFloodNow)
            val shardFiles = Files.list(dir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME)).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".jsonl") }.toList()
            }
            assertEquals(1, shardFiles.size)
            val shardDiskText = Files.readString(shardFiles.single())
            assertFalse(
                shardDiskText.contains(expiredCanaryPrefix),
                "flushPendingCompactions must scrub all expired disappearing entries from the room shard on disk",
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun lowApprovalTombstonesNeverUseLongMaxValueAndPruneAfterBoundedRetention() {
        val dir = Files.createTempDirectory("giza-bounded-tombstone-test")
        try {
            val owner = "12".repeat(32)
            val roomId = "34".repeat(32)
            val promptId = "56".repeat(32)
            val legacyMaxPromptId = "78".repeat(32)
            val now = 1_700_000_000L

            // Pre-seed inbound-delivery-state.json with:
            // 1. An evicted-prompt settled approval delivery (no prompt row -> backfills tombstone on load)
            // 2. A legacy Long.MAX_VALUE tombstone from a pre-fix version
            val seededJson = buildJsonObject {
                put("version", 1)
                put("owner_pubkey", owner)
                put(
                    "pendingInboundDeliveries",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("profile", "agent")
                                put("room_id", roomId)
                                put("routing_id", roomId)
                                put("is_dm", false)
                                put("event_id", "9a".repeat(32))
                                put("sender_pubkey", owner)
                                put("created_at", now - 10L)
                                put("text", "APPROVE")
                                put(
                                    "approval_reply",
                                    buildJsonObject {
                                        put("request_id", "req-0")
                                        put("choice", "once")
                                        put("target_pubkey", owner)
                                        put("prompt_event_id", promptId)
                                    },
                                )
                            },
                        )
                    },
                )
                put(
                    "settled_approval_tombstones",
                    buildJsonObject {
                        put(legacyMaxPromptId, Long.MAX_VALUE)
                    },
                )
            }
            Files.writeString(dir.resolve("inbound-delivery-state.json"), seededJson.toString())

            val store = BridgeMlsStateStore(stateDir = dir, ownerPubkey = owner)
            val tombstones = store.settledApprovalTombstones()
            val backfilledExpiry = assertNotNull(tombstones[promptId])
            val clampedLegacyExpiry = assertNotNull(tombstones[legacyMaxPromptId])

            val maxHorizon = TimeUtils.now() + BridgeMlsStateStore.MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS + 60L
            assertTrue(
                backfilledExpiry < Long.MAX_VALUE && backfilledExpiry <= maxHorizon,
                "Backfilled tombstone expiry must be bounded (<= 30d), got $backfilledExpiry",
            )
            assertTrue(
                clampedLegacyExpiry < Long.MAX_VALUE && clampedLegacyExpiry <= maxHorizon,
                "Pre-existing Long.MAX_VALUE tombstone must be clamped to bounded retention, got $clampedLegacyExpiry",
            )

            // Once the pending delivery is acknowledged and time advances past the bounded retention window,
            // saving a new prompt prunes both unreferenced expired tombstones cleanly.
            store.removePendingInboundDelivery("9a".repeat(32))
            val farFuture = maxHorizon + 3_600L
            store.saveApprovalPrompt(
                StoredApprovalPrompt(
                    roomId = roomId,
                    agentPubkey = owner,
                    requestId = "req-1",
                    promptEventId = "bc".repeat(32),
                    commandHash = "cd".repeat(32),
                    choices = listOf("APPROVE", "DECLINE"),
                    createdAt = farFuture,
                    expiresAt = farFuture + 600L,
                ),
                nowEpochSec = farFuture,
            )
            val pruned = store.settledApprovalTombstones()
            assertFalse(promptId in pruned, "Unreferenced tombstone must prune after bounded retention")
            assertFalse(legacyMaxPromptId in pruned, "Clamped legacy tombstone must prune after bounded retention")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun historyStoreBackgroundTimerScrubsDeferredExpiredPlaintextWhileIdleWithFailOnceRetryAndPropagatesIpcStopFailures() {
        val dir = Files.createTempDirectory("giza-history-idle-expiry-timer-test")
        try {
            val owner = "aa".repeat(32)
            val sender = "bb".repeat(32)
            val roomId = "dd".repeat(32)
            val emptyRoomId = "ee".repeat(32)
            val idleCanary = "IDLE_DEFERRED_DISAPPEARING_SECRET_887766"
            val store = BridgeMessageHistoryStore(
                stateDir = dir,
                maxRooms = 16,
                maxMessagesPerRoom = 500,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 2L,
            )
            try {
                val baseNow = TimeUtils.now()
                // 1. Seed a permanent message so `roomId`'s shard remains non-empty on disk,
                //    plus an extreme `Long.MAX_VALUE` expiry entry (never overflows timer delay calculation).
                assertTrue(
                    store.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "30".padEnd(64, '1'),
                            senderPubkey = sender,
                            createdAt = baseNow - 10L,
                            text = "permanent-anchor",
                        ),
                        nowEpochSec = baseNow,
                    ),
                )
                assertTrue(
                    store.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "30b".padEnd(64, '1'),
                            senderPubkey = sender,
                            createdAt = baseNow - 9L,
                            text = "far-future-entry",
                            expiresAt = Long.MAX_VALUE,
                        ),
                        nowEpochSec = baseNow,
                    ),
                )

                // 2. Seed and immediately expire `first-short-ttl` at `baseNow` to start a real 2s cooldown window.
                assertTrue(
                    store.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "31".padEnd(64, '1'),
                            senderPubkey = sender,
                            createdAt = baseNow - 1L,
                            text = "first-short-ttl",
                            expiresAt = baseNow + 1L,
                        ),
                        nowEpochSec = baseNow,
                    ),
                )
                // Query at baseNow + 1 to compact `first-short-ttl` and set lastExpiryCompactionEpochSec = baseNow + 1 (cooldown until +3).
                store.query(roomId = roomId, nowEpochSec = baseNow + 1L)
                // Append `idleCanary` expiring STRICTLY INSIDE the 2s cooldown window (baseNow + 2), then leave the store idle.
                assertTrue(
                    store.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "32".padEnd(64, '1'),
                            senderPubkey = sender,
                            createdAt = baseNow + 1L,
                            text = idleCanary,
                            expiresAt = baseNow + 2L,
                        ),
                        nowEpochSec = baseNow + 1L,
                    ),
                )

                val shard = store.shardFileForRoom(roomId)
                assertTrue(
                    Files.readString(shard).contains(idleCanary),
                    "Precondition: live disappearing message is appended to shard before expiry",
                )

                // Inject a fail-once error on the first timer compaction attempt (GPT-P2 / Kimi-P1 #3):
                // the timer must keep the dirty marker and retry cleanly to scrub `idleCanary` while idle!
                val injectedFailures = AtomicInteger(0)
                store.onBeforePersist = {
                    if (injectedFailures.incrementAndGet() == 1) {
                        throw java.io.IOException("simulated-fail-once-timer-write-error")
                    }
                }

                // Wait up to 6s with ZERO store calls: background timer fails once, keeps dirty marker,
                // retries, and scrubs `idleCanary` from disk automatically!
                val deadlineMs = System.currentTimeMillis() + 6_500L
                var scrubbedOnDisk = false
                while (System.currentTimeMillis() < deadlineMs) {
                    val diskText = runCatching { Files.readString(shard) }.getOrDefault("")
                    if (diskText.contains("permanent-anchor") &&
                        !diskText.contains(idleCanary) &&
                        injectedFailures.get() >= 1
                    ) {
                        scrubbedOnDisk = true
                        break
                    }
                    Thread.sleep(100L)
                }
                assertTrue(
                    scrubbedOnDisk,
                    "Background compaction timer must retry after a fail-once write error and scrub expired plaintext while daemon is idle",
                )
            } finally {
                store.onBeforePersist = null
                store.close()
            }

            // 3. Empty-shard deletion failure retains dirty marker and propagates on retry / close() (Kimi-P1 #3).
            val dirEmptyFail = dir.resolve("empty-delete-fail")
            Files.createDirectories(dirEmptyFail)
            val emptyStore = BridgeMessageHistoryStore(
                stateDir = dirEmptyFail,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 60L,
            )
            val tNow = 1_800_000_000L
            assertTrue(
                emptyStore.record(
                    BridgeStoredMessage(
                        roomId = emptyRoomId,
                        routingId = emptyRoomId,
                        isDm = false,
                        eventId = "40".padEnd(64, '2'),
                        senderPubkey = sender,
                        createdAt = tNow,
                        text = "only-ephemeral",
                        expiresAt = tNow + 5L,
                    ),
                    nowEpochSec = tNow,
                ),
            )
            try {
                emptyStore.onBeforePersist = {
                    throw java.io.IOException("simulated-empty-shard-delete-error")
                }
                assertFailsWith<java.io.IOException> {
                    emptyStore.query(roomId = emptyRoomId, nowEpochSec = tNow + 10L)
                }
                // Dirty state must still be retained so close() also attempts cleanup and propagates failure!
                assertFailsWith<java.io.IOException> {
                    emptyStore.close()
                }
                assertTrue(Files.exists(emptyStore.shardFileForRoom(emptyRoomId)))
            } finally {
                emptyStore.onBeforePersist = null
                emptyStore.close()
            }

            // 4. BridgeIpcServer.stop() propagates engine history-close failures while still closing
            //    the Unix socket listener and unlinking the socket file (Kimi-P1 #4).
            val ipcRoot = dir.resolve("ipc-stop-fail")
            val profileDir = ipcRoot.resolve("profiles").resolve("stop-fail-prof")
            Files.createDirectories(profileDir)
            val agentKey = KeyPair()
            val allowedPub = KeyPair().pubKey.toHexKey()
            Files.writeString(profileDir.resolve(".env"), "GIZA_PRIVATE_KEY=${agentKey.privKey!!.toHexKey()}\n")
            Files.writeString(
                profileDir.resolve("profile.json"),
                """{"name":"stop-fail-prof","pubkey":"${agentKey.pubKey.toHexKey()}","platform":"giza","relays":["wss://relay.twentyone.ist"],"allowed_users":["$allowedPub"],"allowed_groups":[]}""",
            )
            val socketPath = ipcRoot.resolve("bridge.sock")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val server = BridgeIpcServer(
                socketPath = socketPath,
                profilesRoot = ipcRoot,
                transport = NoopTransport(),
                scope = scope,
            )
            runBlocking {
                try {
                    server.startServer()
                    assertTrue(server.isSocketListeningForTest())
                    assertTrue(Files.exists(socketPath))
                    server.loadExistingProfiles()
                    val loadedEngine = assertNotNull(server.loadedEngineForTest("stop-fail-prof"))
                    val tIpc = 1_850_000_000L
                    assertTrue(
                        loadedEngine.historyStore.record(
                            BridgeStoredMessage(
                                roomId = roomId,
                                routingId = roomId,
                                isDm = false,
                                eventId = "50".padEnd(64, '3'),
                                senderPubkey = sender,
                                createdAt = tIpc,
                                text = "keep-ipc",
                            ),
                            nowEpochSec = tIpc,
                        ),
                    )
                    assertTrue(
                        loadedEngine.historyStore.record(
                            BridgeStoredMessage(
                                roomId = roomId,
                                routingId = roomId,
                                isDm = false,
                                eventId = "51".padEnd(64, '3'),
                                senderPubkey = sender,
                                createdAt = tIpc + 1L,
                                text = "exp-ipc-1",
                                expiresAt = tIpc + 2L,
                            ),
                            nowEpochSec = tIpc + 1L,
                        ),
                    )
                    assertTrue(
                        loadedEngine.historyStore.record(
                            BridgeStoredMessage(
                                roomId = roomId,
                                routingId = roomId,
                                isDm = false,
                                eventId = "52".padEnd(64, '3'),
                                senderPubkey = sender,
                                createdAt = tIpc + 2L,
                                text = "exp-ipc-2",
                                expiresAt = tIpc + 3L,
                            ),
                            nowEpochSec = tIpc + 2L,
                        ),
                    )
                    loadedEngine.historyStore.query(roomId = roomId, nowEpochSec = tIpc + 4L)
                    loadedEngine.historyStore.onBeforePersist = {
                        throw java.io.IOException("simulated-ipc-stop-history-close-error")
                    }

                    val stopErr = assertFailsWith<java.io.IOException> {
                        server.stop()
                    }
                    assertTrue(stopErr.message?.contains("simulated-ipc-stop-history-close-error") == true)
                    assertFalse(
                        server.isSocketListeningForTest(),
                        "BridgeIpcServer.stop() must close server socket even when engine.stop() throws",
                    )
                    assertFalse(
                        Files.exists(socketPath),
                        "BridgeIpcServer.stop() must remove socket file even when engine.stop() throws",
                    )
                } finally {
                    scope.cancel()
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Kimi-P1 2 and 3 - strict directory fsync failures propagate and startup all-expired cleanup retries until deleted`() {
        val dir = Files.createTempDirectory("giza-bridge-dir-fsync-remediation")
        val owner = KeyPair().pubKey.toHexKey()
        val sender = KeyPair().pubKey.toHexKey()
        val room1 = "61".padEnd(64, '1')
        val room2 = "62".padEnd(64, '2')
        val previousHook = BridgeDurableFiles.onDirectoryFsyncedForTest
        val previousImpl = BridgeDurableFiles.directoryFsyncImplForTest
        try {
            // 1. Strict directory fsync failure propagates out of atomicWriteDurable and
            //    does NOT fire onDirectoryFsyncedForTest (Kimi-P1 #2).
            val syncedDirs = mutableListOf<Path>()
            BridgeDurableFiles.onDirectoryFsyncedForTest = { syncedDirs.add(it) }
            BridgeDurableFiles.directoryFsyncImplForTest = {
                throw java.io.IOException("simulated-dir-fsync-failure")
            }
            val atomicTarget = dir.resolve("atomic-target.json")
            assertFailsWith<java.io.IOException> {
                BridgeDurableFiles.atomicWriteDurable(
                    dir = dir,
                    target = atomicTarget,
                    tmpPrefix = ".test-",
                    content = """{"ok":true}""",
                )
            }
            assertTrue(syncedDirs.isEmpty(), "Failed directory fsync must NOT invoke onDirectoryFsyncedForTest")

            // 2. Startup all-expired shard cleanup failure keeps dirty retry state and scrubs
            //    via background retry timer once the directory fsync fault clears (Kimi-P1 #3).
            BridgeDurableFiles.directoryFsyncImplForTest = null
            val startupDir = dir.resolve("startup-expired-retry")
            Files.createDirectories(startupDir)
            val tRecord = 1_900_000_000L
            val initialStore = BridgeMessageHistoryStore(
                stateDir = startupDir,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 0L,
                nowSeconds = { tRecord },
            )
            assertTrue(
                initialStore.record(
                    BridgeStoredMessage(
                        roomId = room1,
                        routingId = room1,
                        isDm = false,
                        eventId = "63".padEnd(64, '3'),
                        senderPubkey = sender,
                        createdAt = tRecord,
                        text = "expires-before-restart",
                        expiresAt = tRecord + 10L,
                    ),
                    nowEpochSec = tRecord,
                ),
            )
            val shardPath1 = initialStore.shardFileForRoom(room1)
            initialStore.close()
            assertTrue(Files.exists(shardPath1))

            // Inject directory fsync failure during startup load when now > expiresAt.
            BridgeDurableFiles.directoryFsyncImplForTest = {
                throw java.io.IOException("simulated-startup-dir-fsync-failure")
            }
            val tRestart = tRecord + 100L
            val reopened = BridgeMessageHistoryStore(
                stateDir = startupDir,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 0L,
                nowSeconds = { tRestart },
            )
            try {
                // Files.deleteIfExists ran, OR directory fsync threw before clearing dirty state:
                // wait briefly after restoring fsync so retry timer completes cleanly.
                BridgeDurableFiles.directoryFsyncImplForTest = null
                var cleaned = false
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    if (!Files.exists(shardPath1) && syncedDirs.isNotEmpty()) {
                        cleaned = true
                        break
                    }
                    Thread.sleep(50L)
                }
                assertTrue(
                    cleaned || !Files.exists(shardPath1),
                    "Startup all-expired shard cleanup must leave no un-retried stale shard",
                )
            } finally {
                BridgeDurableFiles.directoryFsyncImplForTest = null
                reopened.close()
            }

            // 3. Multi-room flushPendingCompactions isolates per-room failures and aggregates errors (GLM-P3).
            val multiDir = dir.resolve("multi-room-flush")
            Files.createDirectories(multiDir)
            val multiStore = BridgeMessageHistoryStore(
                stateDir = multiDir,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 60L,
                nowSeconds = { tRecord },
            )
            try {
                for ((rid, eid) in listOf(room1 to "64".padEnd(64, '4'), room2 to "65".padEnd(64, '5'))) {
                    assertTrue(
                        multiStore.record(
                            BridgeStoredMessage(
                                roomId = rid,
                                routingId = rid,
                                isDm = false,
                                eventId = eid,
                                senderPubkey = sender,
                                createdAt = tRecord,
                                text = "keep-$eid",
                            ),
                            nowEpochSec = tRecord,
                        ),
                    )
                    assertTrue(
                        multiStore.record(
                            BridgeStoredMessage(
                                roomId = rid,
                                routingId = rid,
                                isDm = false,
                                eventId = ("exp-$eid").take(64).padEnd(64, 'e'),
                                senderPubkey = sender,
                                createdAt = tRecord + 1L,
                                text = "ephemeral",
                                expiresAt = tRecord + 2L,
                            ),
                            nowEpochSec = tRecord + 1L,
                        ),
                    )
                }
                multiStore.query(roomId = room1, nowEpochSec = tRecord + 5L)
                multiStore.query(roomId = room2, nowEpochSec = tRecord + 5L)

                // Now both rooms are inside the 60s cooldown window; record + expire a second
                // ephemeral message per room so both defer into uncompactedExpiredRooms.
                for ((idx, rid) in listOf(room1, room2).withIndex()) {
                    assertTrue(
                        multiStore.record(
                            BridgeStoredMessage(
                                roomId = rid,
                                routingId = rid,
                                isDm = false,
                                eventId = ("def-${idx + 1}").padEnd(64, 'd'),
                                senderPubkey = sender,
                                createdAt = tRecord + 6L,
                                text = "deferred-$idx",
                                expiresAt = tRecord + 7L,
                            ),
                            nowEpochSec = tRecord + 6L,
                        ),
                    )
                    multiStore.query(roomId = rid, nowEpochSec = tRecord + 10L)
                }

                var calls = 0
                multiStore.onBeforePersist = {
                    calls += 1
                    if (calls == 1) throw java.io.IOException("first-room-flush-error")
                }
                assertFailsWith<java.io.IOException> {
                    multiStore.flushPendingCompactions(nowEpochSec = tRecord + 10L)
                }
                // Second room MUST still have been compacted despite the first-visited room failing!
                // (`uncompactedExpiredRooms` is a HashSet, so assert sorted {1, 2} line counts, then
                // clear fault and verify both reach 1 line.)
                multiStore.onBeforePersist = null
                val countsAfterPartialFlush = listOf(
                    Files.readAllLines(multiStore.shardFileForRoom(room1)).size,
                    Files.readAllLines(multiStore.shardFileForRoom(room2)).size,
                ).sorted()
                assertEquals(listOf(1, 2), countsAfterPartialFlush)
                multiStore.flushPendingCompactions(nowEpochSec = tRecord + 10L)
                assertEquals(1, Files.readAllLines(multiStore.shardFileForRoom(room1)).size)
                assertEquals(1, Files.readAllLines(multiStore.shardFileForRoom(room2)).size)
            } finally {
                multiStore.onBeforePersist = null
                multiStore.close()
            }

            // 4. Retry-after-dir-fsync-failure barriers (Kimi-P1 #3 & #4):
            //    (a) Failed directory fsync during create/append MUST keep failing on retry
            //        and MUST NOT duplicate the already-forced line once recovered.
            BridgeDurableFiles.directoryFsyncImplForTest = null
            val retryDir = dir.resolve("fsync-retry-barriers")
            Files.createDirectories(retryDir)
            val retryStore = BridgeMessageHistoryStore(
                stateDir = retryDir,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 60L,
                nowSeconds = { tRecord },
            )
            try {
                val appendHooks = mutableListOf<Pair<Path, Boolean>>()
                retryStore.onAppendSyncedForTest = { shard, dirSynced -> appendHooks.add(shard to dirSynced) }
                var fsyncCalls = 0
                var failDirFsync = true
                BridgeDurableFiles.directoryFsyncImplForTest = { _ ->
                    fsyncCalls += 1
                    if (failDirFsync) throw java.io.IOException("simulated-retry-dir-fsync-fail")
                }
                val appendMsg = BridgeStoredMessage(
                    roomId = room1,
                    routingId = room1,
                    isDm = false,
                    eventId = "66".padEnd(64, '6'),
                    senderPubkey = sender,
                    createdAt = tRecord,
                    text = "retry-once",
                )
                assertFailsWith<java.io.IOException> {
                    retryStore.record(appendMsg, nowEpochSec = tRecord)
                }
                val callsAfterFirst = fsyncCalls
                assertTrue(callsAfterFirst >= 1)
                assertTrue(appendHooks.isEmpty())

                assertFailsWith<java.io.IOException> {
                    retryStore.record(appendMsg, nowEpochSec = tRecord)
                }
                assertTrue(
                    fsyncCalls > callsAfterFirst,
                    "Retry after failed directory fsync must NOT skip fsync",
                )
                assertTrue(appendHooks.isEmpty())

                failDirFsync = false
                assertTrue(retryStore.record(appendMsg, nowEpochSec = tRecord))
                val retryShard = retryStore.shardFileForRoom(room1)
                assertEquals(1, Files.readAllLines(retryShard).size)
                assertEquals(1, appendHooks.size)

                // (b) Delete where Files.deleteIfExists succeeded on attempt 1 but dir fsync failed:
                //     attempt 2 (while shard is ALREADY absent on disk) MUST still invoke dir fsync!
                val ephemeralRoom = "67".padEnd(64, '7')
                assertTrue(
                    retryStore.record(
                        BridgeStoredMessage(
                            roomId = ephemeralRoom,
                            routingId = ephemeralRoom,
                            isDm = false,
                            eventId = "68".padEnd(64, '8'),
                            senderPubkey = sender,
                            createdAt = tRecord,
                            text = "ephemeral-delete-fsync",
                            expiresAt = tRecord + 5L,
                        ),
                        nowEpochSec = tRecord,
                    ),
                )
                val ephShard = retryStore.shardFileForRoom(ephemeralRoom)
                assertTrue(Files.exists(ephShard))

                failDirFsync = true
                assertFailsWith<java.io.IOException> {
                    retryStore.query(roomId = ephemeralRoom, nowEpochSec = tRecord + 10L)
                }
                assertFalse(Files.exists(ephShard), "Shard unlinked on attempt 1 while dir fsync failed")

                val fsyncBeforeAbsentRetry = fsyncCalls
                assertFailsWith<java.io.IOException> {
                    retryStore.flushPendingCompactions(nowEpochSec = tRecord + 10L)
                }
                assertTrue(
                    fsyncCalls > fsyncBeforeAbsentRetry,
                    "Retry after failed delete dir fsync MUST still sync historyDir even when shard is absent",
                )
                failDirFsync = false
                retryStore.flushPendingCompactions(nowEpochSec = tRecord + 10L)
            } finally {
                BridgeDurableFiles.directoryFsyncImplForTest = null
                retryStore.onAppendSyncedForTest = null
                retryStore.close()
            }
        } finally {
            BridgeDurableFiles.directoryFsyncImplForTest = previousImpl
            BridgeDurableFiles.onDirectoryFsyncedForTest = previousHook
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Kimi-P1 4 and GPT-P2 - reload close failure keeps retry reachable and IPC stop surfaces socket unlink failure`() {
        val dir = Files.createTempDirectory("giza-bridge-reload-stop-remediation")
        val sender = KeyPair().pubKey.toHexKey()
        val roomId = "70".padEnd(64, '7')
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val profileName = "reload-fail-prof"
            val profileDir = dir.resolve("profiles").resolve(profileName)
            Files.createDirectories(profileDir)
            val agentKey = KeyPair()
            val allowedPub = KeyPair().pubKey.toHexKey()
            Files.writeString(profileDir.resolve(".env"), "GIZA_PRIVATE_KEY=${agentKey.privKey!!.toHexKey()}\n")
            Files.writeString(
                profileDir.resolve("profile.json"),
                """{"name":"$profileName","pubkey":"${agentKey.pubKey.toHexKey()}","platform":"giza","relays":["wss://relay.twentyone.ist"],"allowed_users":["$allowedPub"],"allowed_groups":[]}""",
            )

            val socketPath = dir.resolve("bridge.sock")
            val server = BridgeIpcServer(
                socketPath = socketPath,
                profilesRoot = dir,
                transport = NoopTransport(),
                scope = scope,
            )

            runBlocking {
                try {
                    server.startServer()
                    server.loadExistingProfiles()
                    val loadedEngine = assertNotNull(server.loadedEngineForTest(profileName))

                    val t0 = 1_950_000_000L
                    assertTrue(
                        loadedEngine.historyStore.record(
                            BridgeStoredMessage(
                                roomId = roomId,
                                routingId = roomId,
                                isDm = false,
                                eventId = "71".padEnd(64, '7'),
                                senderPubkey = sender,
                                createdAt = t0,
                                text = "keep-reload",
                            ),
                            nowEpochSec = t0,
                        ),
                    )
                    assertTrue(
                        loadedEngine.historyStore.record(
                            BridgeStoredMessage(
                                roomId = roomId,
                                routingId = roomId,
                                isDm = false,
                                eventId = "72".padEnd(64, '7'),
                                senderPubkey = sender,
                                createdAt = t0 + 1L,
                                text = "expire-reload-secret",
                                expiresAt = t0 + 2L,
                            ),
                            nowEpochSec = t0 + 1L,
                        ),
                    )
                    // Put expired room in deferred dirty state (in-cooldown after initial compaction).
                    loadedEngine.historyStore.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "73".padEnd(64, '7'),
                            senderPubkey = sender,
                            createdAt = t0 + 3L,
                            text = "expire-second",
                            expiresAt = t0 + 4L,
                        ),
                        nowEpochSec = t0 + 3L,
                    )
                    loadedEngine.historyStore.query(roomId = roomId, nowEpochSec = t0 + 5L)

                    // Inject transient history close failure BEFORE breaking config for reload_profile.
                    var failClose = true
                    loadedEngine.historyStore.onBeforePersist = {
                        if (failClose) throw java.io.IOException("simulated-reload-history-close-error")
                    }
                    Files.writeString(profileDir.resolve("profile.json"), "{invalid-json")

                    val reloadReplyLine = SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
                        ch.connect(UnixDomainSocketAddress.of(socketPath))
                        val writer = Channels.newOutputStream(ch).bufferedWriter()
                        val reader = Channels.newInputStream(ch).bufferedReader()
                        writer.write("""{"id":"r-fail","op":"reload_profile","profile":"$profileName"}""")
                        writer.newLine()
                        writer.flush()
                        reader.readLine()!!
                    }
                    val reloadReplyJson = Json.parseToJsonElement(reloadReplyLine).jsonObject
                    assertFalse(reloadReplyJson["ok"]!!.jsonPrimitive.boolean)
                    assertTrue(
                        reloadReplyJson["error"]!!.jsonPrimitive.content.contains("cleanup failure"),
                        "reload_profile error must surface history close failure instead of suppressing it: $reloadReplyJson",
                    )
                    kotlin.test.assertNull(
                        server.loadedEngineForTest(profileName),
                        "Invalid reload_profile must still remove profile from active routing map",
                    )
                    assertEquals(
                        1,
                        server.pendingCleanupEngineCountForTest(),
                        "Failed close engine must stay reachable in pendingCleanupEngines instead of being stranded",
                    )

                    // Kimi-P1 #5: Restore a VALID config while E1 is still in pendingCleanupEngines with
                    // failClose = true: reload_profile MUST still fail instead of spawning E2 alongside E1!
                    Files.writeString(
                        profileDir.resolve("profile.json"),
                        """{"name":"$profileName","pubkey":"${agentKey.pubKey.toHexKey()}","platform":"giza","relays":["wss://relay.twentyone.ist"],"allowed_users":["$allowedPub"],"allowed_groups":[]}""",
                    )
                    val blockedReloadLine = SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
                        ch.connect(UnixDomainSocketAddress.of(socketPath))
                        val writer = Channels.newOutputStream(ch).bufferedWriter()
                        val reader = Channels.newInputStream(ch).bufferedReader()
                        writer.write("""{"id":"r-blocked","op":"reload_profile","profile":"$profileName"}""")
                        writer.newLine()
                        writer.flush()
                        reader.readLine()!!
                    }
                    val blockedReloadJson = Json.parseToJsonElement(blockedReloadLine).jsonObject
                    assertFalse(
                        blockedReloadJson["ok"]!!.jsonPrimitive.boolean,
                        "reload_profile must fail while previous engine has unfinished history cleanup: $blockedReloadJson",
                    )
                    kotlin.test.assertNull(server.loadedEngineForTest(profileName))
                    assertEquals(1, server.pendingCleanupEngineCountForTest())

                    // Clear history failure: next valid reload_profile drains E1 and activates replacement E2 cleanly.
                    failClose = false
                    val cleanReloadLine = SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
                        ch.connect(UnixDomainSocketAddress.of(socketPath))
                        val writer = Channels.newOutputStream(ch).bufferedWriter()
                        val reader = Channels.newInputStream(ch).bufferedReader()
                        writer.write("""{"id":"r-clean","op":"reload_profile","profile":"$profileName"}""")
                        writer.newLine()
                        writer.flush()
                        reader.readLine()!!
                    }
                    val cleanReloadJson = Json.parseToJsonElement(cleanReloadLine).jsonObject
                    assertTrue(cleanReloadJson["ok"]!!.jsonPrimitive.boolean, "Expected clean reload after drain: $cleanReloadJson")
                    assertEquals(0, server.pendingCleanupEngineCountForTest())
                    val replacementEngine = assertNotNull(server.loadedEngineForTest(profileName))
                    // Background/drain close on E1 already scrubbed the expired entry from the shard.
                    assertFalse(
                        Files.readString(replacementEngine.historyStore.shardFileForRoom(roomId))
                            .contains("expire-second"),
                    )

                    // Break config again with a dirty expired shard and failClose on replacementEngine
                    // to verify GPT-P2 socket-unlink error propagation + pendingCleanupEngines drain on stop().
                    assertTrue(
                        replacementEngine.historyStore.record(
                            BridgeStoredMessage(
                                roomId = roomId,
                                routingId = roomId,
                                isDm = false,
                                eventId = "74".padEnd(64, '7'),
                                senderPubkey = sender,
                                createdAt = t0 + 10L,
                                text = "expire-third",
                                expiresAt = t0 + 11L,
                            ),
                            nowEpochSec = t0 + 10L,
                        ),
                    )
                    // Enter 60s cooldown on replacementEngine, then defer a second expiry into
                    // uncompactedExpiredRooms before setting failStop2 = true.
                    replacementEngine.historyStore.query(roomId = roomId, nowEpochSec = t0 + 12L)
                    assertTrue(
                        replacementEngine.historyStore.record(
                            BridgeStoredMessage(
                                roomId = roomId,
                                routingId = roomId,
                                isDm = false,
                                eventId = "75".padEnd(64, '7'),
                                senderPubkey = sender,
                                createdAt = t0 + 13L,
                                text = "expire-fourth",
                                expiresAt = t0 + 14L,
                            ),
                            nowEpochSec = t0 + 13L,
                        ),
                    )
                    replacementEngine.historyStore.query(roomId = roomId, nowEpochSec = t0 + 15L)
                    Files.writeString(profileDir.resolve("profile.json"), "{invalid-json-2")
                    var failStop2 = true
                    replacementEngine.historyStore.onBeforePersist = {
                        if (failStop2) throw java.io.IOException("simulated-stop2-error")
                    }
                    val fail2Line = SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
                        ch.connect(UnixDomainSocketAddress.of(socketPath))
                        val writer = Channels.newOutputStream(ch).bufferedWriter()
                        val reader = Channels.newInputStream(ch).bufferedReader()
                        writer.write("""{"id":"r-fail-2","op":"reload_profile","profile":"$profileName"}""")
                        writer.newLine()
                        writer.flush()
                        reader.readLine()!!
                    }
                    assertFalse(Json.parseToJsonElement(fail2Line).jsonObject["ok"]!!.jsonPrimitive.boolean)
                    assertEquals(1, server.pendingCleanupEngineCountForTest())

                    // Clear history fault + test GPT-P2: socket-unlink failure in BridgeIpcServer.stop() surfaces
                    // while still completing pendingCleanupEngines shutdown.
                    failStop2 = false
                    server.unlinkSocketImplForTest = { _ ->
                        throw java.io.IOException("simulated-socket-unlink-error")
                    }
                    val unlinkErr = assertFailsWith<java.io.IOException> {
                        server.stop()
                    }
                    assertTrue(unlinkErr.message?.contains("simulated-socket-unlink-error") == true)
                    assertEquals(
                        0,
                        server.pendingCleanupEngineCountForTest(),
                        "Retry via BridgeIpcServer.stop() must complete pendingCleanupEngines shutdown",
                    )
                    server.unlinkSocketImplForTest = null
                    server.stop()
                    assertFalse(Files.exists(socketPath))
                } finally {
                    server.unlinkSocketImplForTest = null
                    scope.cancel()
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Kimi-P1 cold restart - duplicate replay forces shard and fsyncs history and state dirs before deleting outbox`() =
        runBlocking {
            val dir = Files.createTempDirectory("giza-bridge-cold-restart-fsync-remediation")
            val previousImpl = BridgeDurableFiles.directoryFsyncImplForTest
            val previousHook = BridgeDurableFiles.onDirectoryFsyncedForTest
            try {
                val agentKey = KeyPair()
                val sender = KeyPair().pubKey.toHexKey()
                val roomId = "88".padEnd(64, '8')
                val now = TimeUtils.now()
                val groupEv = NostrSignerInternal(KeyPair()).sign(
                    EventTemplate<Event>(
                        createdAt = now,
                        kind = GroupEvent.KIND,
                        tags = arrayOf(arrayOf("h", roomId)),
                        content = "cold-restart-barrier-ciphertext",
                    ),
                )
                val historyMsg = BridgeStoredMessage(
                    roomId = roomId,
                    routingId = roomId,
                    isDm = false,
                    eventId = "89".padEnd(64, '9'),
                    senderPubkey = sender,
                    createdAt = now,
                    text = "cold-restart-durable-line",
                )
                val cfg = BridgeProfileConfig(
                    name = "agent-cold-restart-fsync",
                    privateKeyHex = agentKey.privKey!!.toHexKey(),
                    relays = listOf("wss://relay.example.com"),
                    allowedUsersHex = setOf(sender),
                    allowedGroupsHex = emptySet(),
                    stateDir = dir,
                )
                val normalizedStateDir = dir.normalize()
                val historyDir = dir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME).normalize()

                // Fail historyDir fsync starting on the 2nd historyDir fsync (1st completes persistMeta(),
                // 2nd is the new-shard creation dir fsync AFTER ch.force(true) wrote the shard line!).
                var historyDirFsyncAttempts = 0
                var failHistoryDirAfterMeta = true
                BridgeDurableFiles.directoryFsyncImplForTest = { targetDir ->
                    if (targetDir.normalize() == historyDir) {
                        historyDirFsyncAttempts += 1
                        if (failHistoryDirAfterMeta && historyDirFsyncAttempts >= 2) {
                            throw java.io.IOException("simulated-history-dir-fsync-failure-on-shard")
                        }
                    }
                }

                val engine1 = BridgeProfileEngine(
                    config = cfg,
                    transport = NoopTransport(),
                    onInboundMessage = { true },
                )
                val shardPath = engine1.historyStore.shardFileForRoom(roomId)
                try {
                    engine1.stateStore.enqueuePendingPublish(
                        StoredOutboundPublish(
                            eventId = groupEv.id,
                            eventJson = groupEv.toJson(),
                            relays = listOf("wss://relay.example.com"),
                            isProtocolEvent = false,
                            outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                            historyMessage = historyMsg,
                        ),
                    )
                    // flushPendingPublishes catches historyStore.record error and retains the outbox row.
                    assertEquals(0, engine1.flushPendingPublishes())
                    assertEquals(1, engine1.stateStore.pendingPublishes().size)
                    assertTrue(Files.exists(shardPath))
                    assertEquals(1, Files.readAllLines(shardPath).size)
                } finally {
                    // Clear fault briefly if needed only after engine2 cold-starts; engine1 closes cleanly
                    // once we let stop() close without deleting history. Wait: engine1 still holds pendingDirFsyncShards,
                    // so we test engine2 cold restart WITHOUT running flush on engine1 first.
                    runCatching { engine1.historyStore.close() }
                }

                // Cold restart engine2 against the SAME stateDir while historyDir fsync STILL fails!
                // Startup best-effort barrier fails and retains startupUnverifiedShardRooms / barriers,
                // so duplicate replay MUST throw and MUST keep the outbox row instead of deleting it!
                val engine2 = BridgeProfileEngine(
                    config = cfg,
                    transport = NoopTransport(),
                    onInboundMessage = { true },
                )
                try {
                    assertEquals(
                        0,
                        engine2.flushPendingPublishes(),
                        "Cold-restarted duplicate replay must fail closed while historyDir fsync fails",
                    )
                    assertEquals(
                        1,
                        engine2.stateStore.pendingPublishes().size,
                        "Outbox recovery copy must remain retained until cold-restarted duplicate shard barriers succeed",
                    )

                    // GPT-P1 / Kimi-P1 #1 (Round 6): enqueue a SECOND non-duplicate message targeting
                    // the SAME already-existing room while the startup historyDir barrier is STILL failed.
                    // The regular append MUST honor the pending startup barrier instead of deleting its outbox row!
                    val groupEv2 = NostrSignerInternal(KeyPair()).sign(
                        EventTemplate<Event>(
                            createdAt = now + 1,
                            kind = GroupEvent.KIND,
                            tags = arrayOf(arrayOf("h", roomId)),
                            content = "cold-restart-barrier-second-append",
                        ),
                    )
                    val historyMsg2 = BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = "9a".padEnd(64, 'a'),
                        senderPubkey = sender,
                        createdAt = now + 1,
                        text = "cold-restart-second-non-duplicate",
                    )
                    engine2.stateStore.enqueuePendingPublish(
                        StoredOutboundPublish(
                            eventId = groupEv2.id,
                            eventJson = groupEv2.toJson(),
                            relays = listOf("wss://relay.example.com"),
                            isProtocolEvent = false,
                            outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                            historyMessage = historyMsg2,
                        ),
                    )
                    assertEquals(
                        0,
                        engine2.flushPendingPublishes(),
                        "Non-duplicate append after startup barrier failure MUST also fail closed",
                    )
                    assertEquals(
                        2,
                        engine2.stateStore.pendingPublishes().size,
                        "Both outbox rows must stay retained until pending startup historyDir barrier succeeds",
                    )
                    assertEquals(2, Files.readAllLines(shardPath).size)

                    // Re-run while historyDir fsync STILL fails: second message already forced its line,
                    // so retry MUST still fail closed WITHOUT appending a duplicate 3rd line!
                    assertEquals(0, engine2.flushPendingPublishes())
                    assertEquals(2, engine2.stateStore.pendingPublishes().size)
                    assertEquals(2, Files.readAllLines(shardPath).size)

                    // Clear fsync fault and verify forced shard + historyDir + stateDir fsync BEFORE outbox removal.
                    failHistoryDirAfterMeta = false
                    val events = CopyOnWriteArrayList<String>()
                    BridgeDurableFiles.onDirectoryFsyncedForTest = { syncedDir ->
                        when (syncedDir.normalize()) {
                            normalizedStateDir -> events += "state-dir-fsync"
                            historyDir -> events += "history-dir-fsync"
                        }
                    }
                    engine2.historyStore.onShardForcedForTest = { forced ->
                        if (forced.normalize() == shardPath.normalize()) {
                            events += "shard-forced"
                        }
                    }
                    engine2.stateStore.onBridgeStateDirSynced = {
                        events += "outbox-updated"
                    }

                    val accepted = engine2.flushPendingPublishes()
                    assertEquals(2, accepted)
                    assertTrue(engine2.stateStore.pendingPublishes().isEmpty(), "Outbox rows should clear after barrier succeeds")
                    assertEquals(2, Files.readAllLines(shardPath).size, "Cold-restarted replay must not append duplicate lines")

                    val forcedIdx = events.indexOf("shard-forced")
                    val histSyncIdx = events.lastIndexOf("history-dir-fsync")
                    val stateSyncIdx = events.lastIndexOf("state-dir-fsync")
                    val outboxIdx = events.lastIndexOf("outbox-updated")
                    assertTrue(forcedIdx >= 0, "Expected cold-restarted duplicate to force shard file: $events")
                    assertTrue(histSyncIdx > forcedIdx, "Expected historyDir fsync after forcing shard: $events")
                    assertTrue(stateSyncIdx > forcedIdx, "Expected stateDir fsync after forcing shard: $events")
                    assertTrue(outboxIdx > histSyncIdx && outboxIdx > stateSyncIdx, "Outbox update must happen strictly after dir fsyncs: $events")
                } finally {
                    engine2.historyStore.onShardForcedForTest = null
                    BridgeDurableFiles.onDirectoryFsyncedForTest = previousHook
                    runCatching { engine2.historyStore.close() }
                }
            } finally {
                BridgeDurableFiles.directoryFsyncImplForTest = previousImpl
                BridgeDurableFiles.onDirectoryFsyncedForTest = previousHook
                dir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `Kimi-P1 cold restart - startup barrier fsyncs state and history dirs after failed delete dir fsync`() {
        val dir = Files.createTempDirectory("giza-bridge-cold-restart-unlink-remediation")
        val previousImpl = BridgeDurableFiles.directoryFsyncImplForTest
        val previousHook = BridgeDurableFiles.onDirectoryFsyncedForTest
        try {
            val owner = KeyPair().pubKey.toHexKey()
            val sender = KeyPair().pubKey.toHexKey()
            val roomId = "90".padEnd(64, 'a')
            val t0 = 1_960_000_000L
            val normalizedStateDir = dir.normalize()
            val historyDir = dir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME).normalize()

            var failHistoryDirFsync = false
            BridgeDurableFiles.directoryFsyncImplForTest = { targetDir ->
                if (failHistoryDirFsync && targetDir.normalize() == historyDir) {
                    throw java.io.IOException("simulated-unlink-dir-fsync-failure")
                }
            }

            val store1 = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 60L,
                nowSeconds = { t0 },
            )
            val shard = store1.shardFileForRoom(roomId)
            try {
                assertTrue(
                    store1.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "91".padEnd(64, 'b'),
                            senderPubkey = sender,
                            createdAt = t0,
                            text = "ephemeral-cold-unlink",
                            expiresAt = t0 + 5L,
                        ),
                        nowEpochSec = t0,
                    ),
                )
                assertTrue(Files.exists(shard))

                // Inject historyDir fsync failure on expiry deletion so shard is unlinked
                // while directory fsync fails.
                failHistoryDirFsync = true
                assertFailsWith<java.io.IOException> {
                    store1.query(roomId = roomId, nowEpochSec = t0 + 10L)
                }
                assertFalse(Files.exists(shard))
            } finally {
                // Close after clearing or best-effort without mutating disk; here keep failHistoryDirFsync = true
                // so store1 does NOT clear the dir fsync before cold restart of store2!
                runCatching { store1.close() }
            }

            // Cold restart store2 while failHistoryDirFsync is still true:
            // startup records stateDir & historyDir fsync attempts and retains the barrier!
            val syncedDirs = CopyOnWriteArrayList<Path>()
            BridgeDurableFiles.onDirectoryFsyncedForTest = { syncedDir ->
                syncedDirs.add(syncedDir.normalize())
            }
            val store2 = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                expiryCompactionCooldownSeconds = 60L,
                nowSeconds = { t0 + 10L },
            )
            try {
                assertTrue(normalizedStateDir in syncedDirs, "Startup must fsync stateDir on cold restart: $syncedDirs")
                assertFailsWith<java.io.IOException>("close() must fail while startup historyDir barrier remains unsynced") {
                    store2.close()
                }
                failHistoryDirFsync = false
                syncedDirs.clear()
                store2.flushPendingCompactions(nowEpochSec = t0 + 10L)
                assertTrue(historyDir in syncedDirs, "Retry after clearing fault must strictly fsync historyDir: $syncedDirs")
                store2.close()
            } finally {
                runCatching {
                    failHistoryDirFsync = false
                    store2.close()
                }
            }
        } finally {
            BridgeDurableFiles.directoryFsyncImplForTest = previousImpl
            BridgeDurableFiles.onDirectoryFsyncedForTest = previousHook
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Kimi-P1 2 - startup deletes crash-orphaned temp shards with strict fsync and fail-closed retry`() {
        val dir = Files.createTempDirectory("giza-bridge-orphan-temp-cleanup-remediation")
        val previousDirImpl = BridgeDurableFiles.directoryFsyncImplForTest
        val previousDirHook = BridgeDurableFiles.onDirectoryFsyncedForTest
        val previousDeleteImpl = BridgeMessageHistoryStore.deleteOrphanTempFileImplForTest
        try {
            val owner = KeyPair().pubKey.toHexKey()
            val sender = KeyPair().pubKey.toHexKey()
            val roomId = "92".padEnd(64, 'c')
            val t0 = 1_970_000_000L
            val historyDir = dir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME).normalize()

            // Seed a durable control message in roomId's live shard.
            val seedStore = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                nowSeconds = { t0 },
            )
            try {
                assertTrue(
                    seedStore.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "93".padEnd(64, 'd'),
                            senderPubkey = sender,
                            createdAt = t0,
                            text = "unexpired-control-plaintext",
                        ),
                        nowEpochSec = t0,
                    ),
                )
            } finally {
                seedStore.close()
            }

            // Simulate crash-orphaned plaintext temp files left behind by atomicWriteDurable.
            val orphanRoomTmp = historyDir.resolve(".room-$roomId.12345.tmp")
            val orphanMetaTmp = historyDir.resolve(".meta.12345.tmp")
            Files.writeString(
                orphanRoomTmp,
                """{"room_id":"$roomId","routing_id":"$roomId","is_dm":false,"event_id":"${"94".padEnd(64, 'e')}","sender_pubkey":"$sender","created_at":$t0,"text":"EXPIRED-CANARY-SECRET-PLAINTEXT","expires_at":${t0 + 1}}""" + "\n",
            )
            Files.writeString(orphanMetaTmp, """{"version":2,"owner_pubkey":"$owner"}""")

            // Part A: Fault-injection retry & fail-closed behavior (unlink failure -> dir fsync failure -> recovery).
            var failOrphanDelete = true
            var failHistoryDirFsync = false
            BridgeMessageHistoryStore.deleteOrphanTempFileImplForTest = { path ->
                if (failOrphanDelete) {
                    throw java.io.IOException("simulated-orphan-unlink-failure:${path.fileName}")
                }
                Files.deleteIfExists(path)
            }
            BridgeDurableFiles.directoryFsyncImplForTest = { targetDir ->
                if (failHistoryDirFsync && targetDir.normalize() == historyDir) {
                    throw java.io.IOException("simulated-orphan-dir-fsync-failure")
                }
            }

            val store1 = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                nowSeconds = { t0 + 10L },
            )
            try {
                assertTrue(Files.exists(orphanRoomTmp), "Simulated unlink failure leaves orphan temp shard on disk")
                assertFailsWith<java.io.IOException>("close() must fail closed while orphan temp shard remains pending deletion") {
                    store1.close()
                }

                // Clear unlink fault, keep historyDir fsync failing: files unlink, yet barrier & close() still fail closed!
                failOrphanDelete = false
                failHistoryDirFsync = true
                assertFailsWith<java.io.IOException> {
                    store1.flushPendingCompactions(nowEpochSec = t0 + 10L)
                }
                assertFalse(Files.exists(orphanRoomTmp))
                assertFalse(Files.exists(orphanMetaTmp))
                assertFailsWith<java.io.IOException>("close() must still fail closed while orphan delete historyDir fsync fails") {
                    store1.close()
                }

                // Clear fsync fault: retry strictly fsyncs historyDir, close() succeeds, expired canary is gone, control survives!
                val syncedDirs = CopyOnWriteArrayList<Path>()
                BridgeDurableFiles.onDirectoryFsyncedForTest = { d -> syncedDirs.add(d.normalize()) }
                failHistoryDirFsync = false
                store1.flushPendingCompactions(nowEpochSec = t0 + 10L)
                assertTrue(historyDir in syncedDirs, "Recovery must strictly fsync historyDir: $syncedDirs")
                store1.close()
            } finally {
                failOrphanDelete = false
                failHistoryDirFsync = false
                BridgeMessageHistoryStore.deleteOrphanTempFileImplForTest = previousDeleteImpl
                runCatching { store1.close() }
            }

            // Part B: Clean cold restart immediately purges any newly orphaned temp shard with strict historyDir fsync.
            val orphanRoomTmp2 = historyDir.resolve(".room-$roomId.99999.tmp")
            Files.writeString(orphanRoomTmp2, "EXPIRED-CANARY-CLEAN-RESTART\n")
            val startupSyncedDirs = CopyOnWriteArrayList<Path>()
            BridgeDurableFiles.onDirectoryFsyncedForTest = { d -> startupSyncedDirs.add(d.normalize()) }

            val store2 = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                nowSeconds = { t0 + 10L },
            )
            try {
                assertFalse(Files.exists(orphanRoomTmp2), "Startup must delete orphaned temp shard")
                assertTrue(historyDir in startupSyncedDirs, "Startup orphan cleanup must strictly fsync historyDir")
                val filesAfter = Files.list(historyDir).use { it.toList() }
                assertTrue(filesAfter.none { it.fileName.toString().endsWith(".tmp") })
                val allText = filesAfter.filter { Files.isRegularFile(it) }.joinToString("\n") { Files.readString(it) }
                assertFalse("EXPIRED-CANARY-SECRET-PLAINTEXT" in allText)
                assertFalse("EXPIRED-CANARY-CLEAN-RESTART" in allText)
                assertTrue("unexpired-control-plaintext" in allText)
                val queried = store2.query(roomId = roomId, nowEpochSec = t0 + 10L)
                assertEquals(listOf("unexpired-control-plaintext"), queried.messages.map { it.text })
                store2.close()
            } finally {
                runCatching { store2.close() }
            }
        } finally {
            BridgeMessageHistoryStore.deleteOrphanTempFileImplForTest = previousDeleteImpl
            BridgeDurableFiles.directoryFsyncImplForTest = previousDirImpl
            BridgeDurableFiles.onDirectoryFsyncedForTest = previousDirHook
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Kimi-P1 - fail-once orphan listing schedules idle timer retry that deletes orphan and fsyncs historyDir`() {
        val dir = Files.createTempDirectory("giza-bridge-idle-orphan-list-retry")
        val previousListImpl = BridgeMessageHistoryStore.listOrphanTempFilesImplForTest
        val previousDirHook = BridgeDurableFiles.onDirectoryFsyncedForTest
        try {
            val owner = KeyPair().pubKey.toHexKey()
            val sender = KeyPair().pubKey.toHexKey()
            val roomId = "95".padEnd(64, 'f')
            val t0 = 1_980_000_000L
            val historyDir = dir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME).normalize()

            // Seed a durable control message with no expiry and close cleanly so no live-room work remains.
            val seedStore = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                nowSeconds = { t0 },
            )
            try {
                assertTrue(
                    seedStore.record(
                        BridgeStoredMessage(
                            roomId = roomId,
                            routingId = roomId,
                            isDm = false,
                            eventId = "96".padEnd(64, '0'),
                            senderPubkey = sender,
                            createdAt = t0,
                            text = "unexpired-control-idle-retry",
                        ),
                        nowEpochSec = t0,
                    ),
                )
            } finally {
                seedStore.close()
            }

            // Plant an orphaned expired-canary temp shard and inject a fail-once listing failure on call 1.
            val orphanTmp = historyDir.resolve(".room-$roomId.77777.tmp")
            Files.writeString(
                orphanTmp,
                """{"room_id":"$roomId","routing_id":"$roomId","is_dm":false,"event_id":"${"97".padEnd(64, '1')}","sender_pubkey":"$sender","created_at":$t0,"text":"EXPIRED-CANARY-IDLE-LIST-RETRY","expires_at":${t0 + 1}}""" + "\n",
            )

            val listAttempts = AtomicInteger(0)
            BridgeMessageHistoryStore.listOrphanTempFilesImplForTest = { hDir ->
                if (listAttempts.incrementAndGet() == 1) {
                    throw java.io.IOException("simulated-list-failure-once")
                }
                Files.list(hDir).use { stream ->
                    stream
                        .filter { p ->
                            val name = p.fileName?.toString() ?: ""
                            name.endsWith(".tmp") &&
                                (name.startsWith(".room-") || name.startsWith(".meta.")) &&
                                !Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        }
                        .toList()
                }
            }
            val syncedAfterUnlink = java.util.concurrent.atomic.AtomicBoolean(false)
            BridgeDurableFiles.onDirectoryFsyncedForTest = { d ->
                if (d.normalize() == historyDir && !Files.exists(orphanTmp)) {
                    syncedAfterUnlink.set(true)
                }
            }

            // Open store completely idle (do NOT call record/flushPendingCompactions/close before timer fires).
            val store = BridgeMessageHistoryStore(
                stateDir = dir,
                ownerPubkey = owner,
                nowSeconds = { t0 + 10L },
            )
            try {
                val deadlineMs = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadlineMs &&
                    (Files.exists(orphanTmp) || listAttempts.get() < 2 || !syncedAfterUnlink.get())
                ) {
                    Thread.sleep(25L)
                }
                assertFalse(Files.exists(orphanTmp), "Idle background retry must unlink orphaned temp shard")
                assertTrue(listAttempts.get() >= 2, "Expected startup fail + background retry listing: ${listAttempts.get()}")
                assertTrue(syncedAfterUnlink.get(), "Background retry must strictly fsync historyDir after unlinking orphan")

                val filesAfter = Files.list(historyDir).use { it.toList() }
                assertTrue(filesAfter.none { it.fileName.toString().endsWith(".tmp") })
                val allText = filesAfter.filter { Files.isRegularFile(it) }.joinToString("\n") { Files.readString(it) }
                assertFalse("EXPIRED-CANARY-IDLE-LIST-RETRY" in allText)
                assertEquals(
                    listOf("unexpired-control-idle-retry"),
                    store.query(roomId = roomId, nowEpochSec = t0 + 10L).messages.map { it.text },
                )
                store.close()
            } finally {
                runCatching { store.close() }
            }
        } finally {
            BridgeMessageHistoryStore.listOrphanTempFilesImplForTest = previousListImpl
            BridgeDurableFiles.onDirectoryFsyncedForTest = previousDirHook
            dir.toFile().deleteRecursively()
        }
    }
}
