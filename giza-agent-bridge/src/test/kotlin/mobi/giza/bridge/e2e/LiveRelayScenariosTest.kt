package mobi.giza.bridge.e2e

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mobi.giza.bridge.BridgeRelayUrlPolicy
import org.junit.Assume.assumeTrue

/**
 * Scenarios over a real relay and the real WebSocket transport -- no in-memory fabric.
 *
 * Backend selection:
 * - `GIZA_E2E_RELAY=wss://...` -- use an existing relay (e.g. `relay.twentyone.ist`), provided
 *   every identity in [TestIdentityPool] is allowlisted there.
 * - `GIZA_E2E_WOK_BIN=/path/to/wok` -- start a disposable local wok relay instead.
 *
 * Skipped when neither is set, so an ordinary `./gradlew test` stays fast and hermetic.
 */
class LiveRelayScenariosTest {

    @Test
    fun threeClientsConvergeOnGroupChat() = runBlocking {
        withLiveScenario { scenario ->
            val joined = scenario.joinAll(3)

            scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, "hello from the human"))
            joined.clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the human message") {
                    client.messageTexts().contains("hello from the human")
                }
            }

            joined.clients[0].engine.sendMessage(joined.roomId, "reply from client-0")
            listOf(joined.clients[1], joined.clients[2]).forEach { client ->
                scenario.awaitUntil(description = "${client.name} received client-0's reply") {
                    client.messageTexts().contains("reply from client-0")
                }
            }
        }
    }

    @Test
    fun threadRootSurvivesTheRelay() = runBlocking {
        withLiveScenario { scenario ->
            val joined = scenario.joinAll(2)
            val reader = joined.clients[0]
            val humanHex = scenario.human.pubKey.lowercase()

            scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, "root message"))
            scenario.awaitUntil(description = "root message delivered") {
                reader.messageTexts().contains("root message")
            }
            val rootId = reader.messagesFrom(humanHex).first { it.text == "root message" }.eventId

            scenario.deliver(
                chatEvent(
                    scenario.human,
                    joined.group,
                    joined.routingId,
                    "threaded reply",
                    tags = arrayOf(arrayOf("e", rootId, "", "root")),
                ),
            )
            scenario.awaitUntil(description = "threaded reply delivered with its root") {
                reader.inbox.any { it.text == "threaded reply" && it.threadRootEventId == rootId }
            }
        }
    }

    @Test
    fun offlineClientCatchesUpExactlyOnceOnRestart() = runBlocking {
        withLiveScenario { scenario ->
            val joined = scenario.joinAll(2)
            val online = joined.clients[0]
            val offline = joined.clients[1]

            offline.goOffline()
            scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, "sent while offline 1"))
            scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, "sent while offline 2"))
            scenario.awaitUntil(description = "online client saw both messages") {
                online.messageTexts().containsAll(listOf("sent while offline 1", "sent while offline 2"))
            }

            offline.restart()
            scenario.awaitUntil(description = "offline client caught up after restart") {
                offline.messageTexts().containsAll(listOf("sent while offline 1", "sent while offline 2"))
            }
            // wok replays stored events newest-first, so chat catch-up is not chronological.
            // What must hold is that nothing is lost or applied twice; MLS commits are the
            // epoch-ordered case, and the engine's skipped-key handling covers the gap.
            assertEquals(
                listOf("sent while offline 1", "sent while offline 2").sorted(),
                offline.messageTexts().filter { it.startsWith("sent while offline") }.sorted(),
                "relay replay must deliver every message exactly once",
            )
        }
    }

    @Test
    fun offlineMemberCatchesUpOnCommitReplay() = runBlocking {
        withLiveScenario { scenario ->
            val joined = scenario.joinAll(2)
            val offline = joined.clients[1]
            offline.goOffline()

            val late = scenario.newClients(1, allowedGroups = setOf(joined.roomId)).single()
            val expanded = scenario.addMember(
                joined,
                late,
                awaitClients = joined.clients.filter { it !== offline } + late,
            )

            offline.restart()
            scenario.awaitUntil(description = "offline member caught up to the new epoch") {
                offline.engine.status().joinedRooms.any { it.members == expanded.clients.size + 1 }
            }

            scenario.deliver(chatEvent(scenario.human, expanded.group, expanded.routingId, "after catch-up"))
            expanded.clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the post-catch-up message") {
                    client.messageTexts().contains("after catch-up")
                }
            }
        }
    }

    @Test
    fun dkgAndFrostCeremonyOverTheRelay() = runBlocking {
        withLiveScenario { scenario ->
            scenario.runDkgAndFrostCeremony()
        }
    }

    @Test
    fun burstConvergesOverTheRelay() = runBlocking {
        withLiveScenario { scenario ->
            val joined = scenario.joinAll(3)
            val texts = (1..10).map { "live-burst-$it" }
            texts.forEach { text ->
                scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, text))
            }

            joined.clients.forEach { client ->
                scenario.awaitUntil(timeoutMs = 60_000, description = "${client.name} received the whole live burst") {
                    client.messageTexts().containsAll(texts)
                }
                texts.forEach { text ->
                    assertEquals(1, client.messageTexts().count { it == text }, "${client.name} applied $text twice")
                }
            }
        }
    }

    @Test
    fun groupsStayIsolatedOverTheRelay() = runBlocking {
        withLiveScenario { scenario ->
            val first = scenario.joinAll(2)
            val second = scenario.joinAll(2)

            scenario.deliver(chatEvent(scenario.human, first.group, first.routingId, "only group one live"))
            first.clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the group-one message") {
                    client.messageTexts().contains("only group one live")
                }
            }

            scenario.deliver(chatEvent(scenario.human, second.group, second.routingId, "only group two live"))
            second.clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the later group-two message") {
                    client.messageTexts().contains("only group two live")
                }
                assertTrue(
                    client.messageTexts().none { it == "only group one live" },
                    "${client.name} must not receive another group's message",
                )
            }
        }
    }

    @Test
    fun restartMidBurstCatchesUpExactlyOnce() = runBlocking {
        withLiveScenario { scenario ->
            val joined = scenario.joinAll(2)
            val online = joined.clients[0]
            val offline = joined.clients[1]

            offline.goOffline()
            val texts = (1..6).map { "mid-burst-$it" }
            texts.forEach { text ->
                scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, text))
            }
            scenario.awaitUntil(description = "online client received the burst") {
                online.messageTexts().containsAll(texts)
            }

            offline.restart()
            scenario.awaitUntil(timeoutMs = 60_000, description = "restarted client caught up") {
                offline.messageTexts().containsAll(texts)
            }
            texts.forEach { text ->
                assertEquals(1, offline.messageTexts().count { it == text }, "restart applied $text twice")
            }
        }
    }

    @Test
    fun restartPreservesTheJoinedRoom() = runBlocking {
        withLiveScenario { scenario ->
            val joined = scenario.joinAll(2)
            val restarted = joined.clients[0]

            restarted.restart()
            assertEquals(1, restarted.engine.status().joinedRooms.size, "the room must survive a restart")

            scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, "after the restart"))
            scenario.awaitUntil(description = "restarted client received the message") {
                restarted.messageTexts().contains("after the restart")
            }
        }
    }

    private suspend fun withLiveScenario(block: suspend (ScenarioContext) -> Unit) {
        val externalRelay = System.getenv("GIZA_E2E_RELAY")?.takeIf { it.isNotBlank() }
        val wokBinary = System.getenv("GIZA_E2E_WOK_BIN")?.takeIf { it.isNotBlank() }
        assumeTrue(
            "Set GIZA_E2E_RELAY (allowlisted identities) or GIZA_E2E_WOK_BIN (disposable wok) to run live scenarios",
            externalRelay != null || wokBinary != null,
        )

        val root = Files.createTempDirectory("giza-e2e-live-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var relay: DisposableWokRelay? = null
        var scenario: ScenarioContext? = null
        var loopbackOverride = false
        var scenarioFailure: Throwable? = null
        try {
            relay = if (externalRelay == null) DisposableWokRelay().also { it.start() } else null
            val relayUrl = externalRelay ?: relay!!.url
            loopbackOverride = relayUrl.startsWith("ws://")
            if (loopbackOverride) BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = true

            val activeScenario = ScenarioContext(root, scope, liveRelayUrl = relayUrl)
            scenario = activeScenario
            block(activeScenario)
        } catch (failure: Throwable) {
            scenarioFailure = failure
            throw failure
        } finally {
            if (scenarioFailure != null) relay?.preserveLog()
            withContext(NonCancellable) { scenario?.stopAll() }
            scope.cancel()
            try {
                relay?.close()
            } finally {
                root.toFile().deleteRecursively()
                if (loopbackOverride) BridgeRelayUrlPolicy.allowLoopbackCleartextOverride = null
            }
        }
    }
}
