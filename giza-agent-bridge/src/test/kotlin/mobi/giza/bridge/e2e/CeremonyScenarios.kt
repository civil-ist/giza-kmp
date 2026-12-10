package mobi.giza.bridge.e2e

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import mobi.giza.bridge.BridgeDkgStage
import mobi.giza.bridge.BridgeFrostStage
import mobi.giza.bridge.BridgeFrostTransportKind

/**
 * Runs a full ChillDKG + 2-of-3 FROST ceremony across three fresh clients, then asserts the
 * aggregated signature verifies. Backend-agnostic: the clients' transport decides whether
 * this is the in-memory fabric or a real relay.
 */
suspend fun ScenarioContext.runDkgAndFrostCeremony(timeoutMs: Long = 90_000) {
    val clients = newClients(3)
    clients.forEach { it.start() }

    val panel = clients.map { it.pubkeyHex }.toSet()
    val ceremonyRoom = panel.sorted().joinToString(":")

    val dkg = clients[0].engine.proposeDkg(
        transportKind = BridgeFrostTransportKind.NIP17,
        chatRoomId = ceremonyRoom,
        threshold = 2,
        participantPubkeys = panel,
        subject = "e2e-panel",
    )
    awaitUntil(timeoutMs, "peers were offered the DKG") {
        clients.drop(1).all { it.engine.frostStore.getDkg(dkg.id)?.stage == BridgeDkgStage.AWAITING_APPROVAL }
    }

    clients[1].engine.approveDkg(dkg.id)
    clients[2].engine.approveDkg(dkg.id)
    awaitUntil(timeoutMs, "all agents completed the DKG") {
        clients.all { it.engine.frostStore.getDkg(dkg.id)?.stage == BridgeDkgStage.COMPLETE }
    }

    val completed = clients[0].engine.frostStore.getDkg(dkg.id)!!
    clients.drop(1).forEach { client ->
        assertEquals(completed.thresholdPublicKey, client.engine.frostStore.getDkg(dkg.id)!!.thresholdPublicKey)
        assertEquals(completed.derivedRoomId, client.engine.frostStore.getDkg(dkg.id)!!.derivedRoomId)
    }

    val content = """{"repo":"civil-ist/giza-kmp","pr":7,"head_sha":"ad02807b","verdict":"approve"}"""
    val session = clients[0].engine.proposeFrostSigning(
        transportKind = BridgeFrostTransportKind.NIP17,
        chatRoomId = ceremonyRoom,
        dkgSessionId = dkg.id,
        kind = 31980,
        tags = arrayOf(
            arrayOf("d", "civil-ist/giza-kmp#7:ad02807b"),
            arrayOf("verdict", "approve"),
        ),
        content = content,
    )
    awaitUntil(timeoutMs, "peers were asked to sign") {
        clients.drop(1).all { it.engine.frostStore.getFrost(session.id)?.stage == BridgeFrostStage.AWAITING_APPROVAL }
    }

    clients[2].engine.declineFrostSigning(session.id, "missing edge-case coverage")
    clients[1].engine.approveFrostSigning(session.id)

    awaitUntil(timeoutMs, "2-of-3 signature completed") {
        clients.take(2).all { it.engine.frostStore.getFrost(session.id)?.stage == BridgeFrostStage.COMPLETE }
    }
    val signed = Event.fromJson(clients[0].engine.frostStore.getFrost(session.id)!!.signedEventsJson.single())
    assertEquals(31980, signed.kind)
    assertEquals(content, signed.content)
    assertTrue(signed.verify(), "the aggregated FROST signature must verify as a normal Nostr event")
    awaitUntil(timeoutMs, "signer recorded the completion note") {
        clients[1].frostNotes.any { it.type == "frost_signed" && it.sessionId == session.id }
    }
}

/** A scenario world in a temp directory, torn down afterwards. */
suspend fun withScenario(block: suspend (ScenarioContext) -> Unit) {
    val root = Files.createTempDirectory("giza-e2e-")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var scenario: ScenarioContext? = null
    try {
        val activeScenario = ScenarioContext(root, scope)
        scenario = activeScenario
        block(activeScenario)
    } finally {
        withContext(NonCancellable) { scenario?.stopAll() }
        scope.cancel()
        root.toFile().deleteRecursively()
    }
}
