package mobi.giza.bridge.e2e

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import mobi.giza.compose.extensions.parseEventQuietlyOrNull
import mobi.giza.bridge.BridgeInboundMessage
import mobi.giza.bridge.BridgeFrostNotification
import mobi.giza.bridge.BridgeNostrTransport
import mobi.giza.bridge.BridgeProfileConfig
import mobi.giza.bridge.BridgeProfileEngine
import mobi.giza.bridge.BridgeProfileStatus

/**
 * A headless Giza client: the production [BridgeProfileEngine] over its own durable state
 * directory and its own transport connection (an in-memory [ClientTransport] or a real
 * [mobi.giza.bridge.KtorBridgeNostrTransport]).
 *
 * [restart] stops the engine, releases its state lock, and opens a fresh engine over the
 * same directory and key -- the closest a JVM harness gets to killing and relaunching the
 * app on a device, and the one operation that proves state survives a process boundary.
 */
class TestClient(
    val name: String,
    val keyPair: KeyPair,
    private val transport: BridgeNostrTransport,
    private val relays: List<String>,
    private val stateRoot: Path,
    private val allowedUsersHex: Set<String>,
    private val allowedGroupsHex: Set<String> = emptySet(),
) {
    val inbox: CopyOnWriteArrayList<BridgeInboundMessage> = CopyOnWriteArrayList()
    val frostNotes: CopyOnWriteArrayList<BridgeFrostNotification> = CopyOnWriteArrayList()

    var engine: BridgeProfileEngine = buildEngine()
        private set

    private var running = false

    val pubkeyHex: String get() = engine.pubkeyHex

    private fun buildEngine(): BridgeProfileEngine = BridgeProfileEngine(
        config = BridgeProfileConfig(
            name = name,
            privateKeyHex = keyPair.privKey!!.toHexKey(),
            relays = relays,
            allowedUsersHex = allowedUsersHex,
            allowedGroupsHex = allowedGroupsHex,
            requireMention = false,
            stateDir = stateRoot.resolve(name),
        ),
        transport = transport,
        onInboundMessage = { message ->
            inbox += message
            true
        },
        onFrostNotification = { note -> frostNotes += note },
    )

    suspend fun start(): BridgeProfileStatus {
        // A partial start still owns resources that teardown must stop.
        running = true
        return engine.start()
    }

    /** Stops the engine but keeps the transport connected, so a restart resubscribes. */
    suspend fun goOffline() {
        if (running) {
            engine.stop()
            running = false
        }
    }

    suspend fun stop() {
        try {
            goOffline()
        } finally {
            transport.close()
        }
    }

    suspend fun restart(): BridgeProfileStatus {
        goOffline()
        engine = buildEngine()
        return start()
    }

    /** Publishes an already-signed event through this client's connection. */
    suspend fun publish(event: Event) {
        transport.publish(event, relays, signer = engine.signer)
    }

    suspend fun keyPackage(): KeyPackageEvent {
        val raw = engine.stateStore.activeBundle()?.signedEventJson
            ?: error("$name has no active key package")
        return parseEventQuietlyOrNull(raw) as? KeyPackageEvent
            ?: error("$name's active key package did not parse")
    }

    fun messageTexts(): List<String> = inbox.map { it.text }

    fun messagesFrom(senderPubkeyHex: String): List<BridgeInboundMessage> =
        inbox.filter { it.senderPubkey.equals(senderPubkeyHex, ignoreCase = true) }
}
