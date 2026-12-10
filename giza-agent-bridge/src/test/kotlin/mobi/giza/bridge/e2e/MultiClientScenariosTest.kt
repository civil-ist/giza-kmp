package mobi.giza.bridge.e2e

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * Multi-client scenarios over the [RelayBus]. Each client is the real
 * [mobi.giza.bridge.BridgeProfileEngine] with durable state on disk, so these exercise the
 * product runtime rather than a mock: MLS join, chat convergence, dedup, partition catch-up
 * and restart.
 */
class MultiClientScenariosTest {

    @Test
    fun threeClientsConvergeOnGroupChat() = runBlocking {
        val root = Files.createTempDirectory("giza-e2e-chat-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val scenario = ScenarioContext(root, scope)
            val joined = scenario.joinAll(3)
            val clients = joined.clients

            scenario.bus.inject(chatEvent(scenario.human, joined.group, joined.routingId, "hello from the human"))
            clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the human message") {
                    client.messageTexts().contains("hello from the human")
                }
            }

            clients[0].engine.sendMessage(joined.roomId, "reply from client-0")
            listOf(clients[1], clients[2]).forEach { client ->
                scenario.awaitUntil(description = "${client.name} received client-0's reply") {
                    client.messageTexts().contains("reply from client-0")
                }
            }
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun addingAMemberAdvancesEveryClient() = runBlocking {
        val root = Files.createTempDirectory("giza-e2e-add-member-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val scenario = ScenarioContext(root, scope)
            val joined = scenario.joinAll(2)
            val late = scenario.newClients(1, allowedGroups = setOf(joined.roomId)).single()
            val expanded = scenario.addMember(joined, late)

            scenario.deliver(chatEvent(scenario.human, expanded.group, expanded.routingId, "hello new member"))
            expanded.clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the post-add message") {
                    client.messageTexts().contains("hello new member")
                }
            }
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun duplicateRelayDeliveryIsAppliedOnce() = runBlocking {
        val root = Files.createTempDirectory("giza-e2e-dup-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val scenario = ScenarioContext(root, scope)
            val joined = scenario.joinAll(2)

            scenario.bus.fault.duplicateCopies = 3
            scenario.bus.inject(chatEvent(scenario.human, joined.group, joined.routingId, "delivered thrice"))

            scenario.awaitUntil(description = "both clients applied the message") {
                joined.clients.all { it.messageTexts().contains("delivered thrice") }
            }
            joined.clients.forEach { client ->
                assertEquals(
                    1,
                    client.messageTexts().count { it == "delivered thrice" },
                    "${client.name} must de-duplicate relay redelivery",
                )
            }
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun partitionedClientCatchesUpInOrderAfterHealing() = runBlocking {
        val root = Files.createTempDirectory("giza-e2e-partition-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val scenario = ScenarioContext(root, scope)
            val joined = scenario.joinAll(3)
            val cutOff = joined.clients[2]

            scenario.bus.partition(cutOff.name)
            scenario.bus.inject(chatEvent(scenario.human, joined.group, joined.routingId, "while you were away 1"))
            scenario.bus.inject(chatEvent(scenario.human, joined.group, joined.routingId, "while you were away 2"))

            scenario.awaitUntil(description = "connected clients saw both messages") {
                listOf(joined.clients[0], joined.clients[1]).all { client ->
                    client.messageTexts().containsAll(
                        listOf("while you were away 1", "while you were away 2"),
                    )
                }
            }
            assertTrue(cutOff.messageTexts().isEmpty(), "a partitioned client must not apply queued deliveries")
            assertTrue(scenario.bus.bufferedCount(cutOff.name) >= 2, "the relay must have queued both events")

            scenario.bus.heal(cutOff.name)
            scenario.awaitUntil(description = "partitioned client caught up") {
                cutOff.messageTexts().containsAll(
                    listOf("while you were away 1", "while you were away 2"),
                )
            }
            val caughtUp = cutOff.messageTexts().filter { it.startsWith("while you were away") }
            assertEquals(
                listOf("while you were away 1", "while you were away 2"),
                caughtUp,
                "catch-up must preserve relay order",
            )
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun restartReopensDurableStateAndKeepsReceiving() = runBlocking {
        val root = Files.createTempDirectory("giza-e2e-restart-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val scenario = ScenarioContext(root, scope)
            val joined = scenario.joinAll(2)
            val restarted = joined.clients[0]

            restarted.restart()
            assertEquals(
                1,
                restarted.engine.status().joinedRooms.size,
                "the room must survive an engine restart",
            )

            scenario.bus.inject(chatEvent(scenario.human, joined.group, joined.routingId, "after the restart"))
            scenario.awaitUntil(description = "restarted client received the message") {
                restarted.messageTexts().contains("after the restart")
            }
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }
}
