package mobi.giza.bridge.e2e

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The protocol matrix's fault and scale cases over the in-memory fabric: many clients,
 * one dropped delivery recovered by redelivery, and a relay that refuses writes until it
 * recovers. Faults a real relay cannot be asked to produce on demand live here.
 */
class ProtocolMatrixScenariosTest {

    @Test
    fun fiveClientsConvergeOnOneMessage() = runBlocking {
        withScenario { scenario ->
            val joined = scenario.joinAll(5)
            scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, "broadcast"))

            joined.clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the broadcast") {
                    client.messageTexts().contains("broadcast")
                }
            }

            joined.clients[0].engine.sendMessage(joined.roomId, "from one of five")
            joined.clients.drop(1).forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the peer message") {
                    client.messageTexts().contains("from one of five")
                }
            }
        }
    }

    @Test
    fun droppedDeliveryIsRecoveredByRedelivery() = runBlocking {
        withScenario { scenario ->
            val joined = scenario.joinAll(2)
            val target = joined.clients[1]

            val dropped = AtomicBoolean(false)
            scenario.bus.fault.dropWhen = { owner, _ ->
                owner == target.name && dropped.compareAndSet(false, true)
            }

            val message = chatEvent(scenario.human, joined.group, joined.routingId, "flaky delivery")
            scenario.deliver(message)
            scenario.awaitUntil(description = "the other client received it") {
                joined.clients[0].messageTexts().contains("flaky delivery")
            }
            assertTrue(
                target.messageTexts().none { it == "flaky delivery" },
                "the dropped delivery must not have been applied",
            )

            scenario.deliver(message)
            scenario.awaitUntil(description = "redelivery reached the client") {
                target.messageTexts().contains("flaky delivery")
            }
            assertTrue(
                target.messageTexts().count { it == "flaky delivery" } == 1,
                "redelivery must be applied exactly once",
            )
        }
    }

    @Test
    fun burstOfMessagesConvergesExactlyOnce() = runBlocking {
        withScenario { scenario ->
            val joined = scenario.joinAll(3)
            val texts = (1..20).map { "burst-$it" }
            texts.forEach { text ->
                scenario.deliver(chatEvent(scenario.human, joined.group, joined.routingId, text))
            }

            joined.clients.forEach { client ->
                scenario.awaitUntil(timeoutMs = 30_000, description = "${client.name} received the whole burst") {
                    client.messageTexts().containsAll(texts)
                }
                texts.forEach { text ->
                    assertEquals(1, client.messageTexts().count { it == text }, "${client.name} applied $text twice")
                }
            }
        }
    }

    @Test
    fun messagesDoNotCrossBetweenGroups() = runBlocking {
        withScenario { scenario ->
            val first = scenario.joinAll(2)
            val second = scenario.joinAll(2)

            scenario.deliver(chatEvent(scenario.human, first.group, first.routingId, "only group one"))
            first.clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the group-one message") {
                    client.messageTexts().contains("only group one")
                }
            }

            scenario.deliver(chatEvent(scenario.human, second.group, second.routingId, "only group two"))
            second.clients.forEach { client ->
                scenario.awaitUntil(description = "${client.name} received the later group-two message") {
                    client.messageTexts().contains("only group two")
                }
                assertTrue(
                    client.messageTexts().none { it == "only group one" },
                    "${client.name} must not receive another group's message",
                )
            }
        }
    }

    @Test
    fun sendFailsClosedWhileRelayRejectsThenSucceedsAfterRecovery() = runBlocking {
        withScenario { scenario ->
            val joined = scenario.joinAll(2)
            val sender = joined.clients[0]
            val peer = joined.clients[1]

            scenario.bus.fault.rejectPublishesWhen = { owner, _ -> owner == sender.name }
            assertFailsWith<IllegalStateException> {
                sender.engine.sendMessage(joined.roomId, "rejected message")
            }

            scenario.bus.fault.rejectPublishesWhen = { _, _ -> false }
            sender.engine.sendMessage(joined.roomId, "after recovery")
            scenario.awaitUntil(description = "the peer received the post-recovery message") {
                peer.messageTexts().contains("after recovery")
            }
        }
    }
}
