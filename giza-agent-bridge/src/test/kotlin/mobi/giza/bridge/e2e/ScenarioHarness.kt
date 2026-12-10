package mobi.giza.bridge.e2e

import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import com.vitorpamplona.mls.group.MlsGroup
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.routingId
import mobi.giza.bridge.KtorBridgeNostrTransport
import java.nio.file.Path
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One scenario's world: a relay fabric, a human signer, and the headless clients under test.
 *
 * Everything is deterministic and local -- a fresh temp state root per scenario, an
 * in-memory relay, and fixed keys generated up front so every client's allowlist can name
 * every other participant before any engine is built.
 */
class ScenarioContext(
    val root: Path,
    val scope: CoroutineScope,
    /** When set, clients speak to this real relay instead of the in-memory [bus]. */
    val liveRelayUrl: String? = null,
) {
    val bus = RelayBus()
    val human = NostrSignerInternal(TestIdentityPool.keys(1, offset = TestIdentityPool.HUMAN_INDEX).single())
    val clients = mutableListOf<TestClient>()
    private var nextClientIndex = 0

    private val relayUrl: String get() = liveRelayUrl ?: ClientTransport.DEFAULT_RELAY

    /** Creates [count] clients whose allowlists name the human and every peer. */
    fun newClients(count: Int, allowedGroups: Set<String> = emptySet()): List<TestClient> {
        val keys = TestIdentityPool.keys(count, offset = nextClientIndex)
        val allowedUsers = (keys.map { it.pubKey.toHexKey().lowercase() } + human.pubKey.lowercase()).toSet()
        return keys.map { key ->
            val name = "client-${nextClientIndex++}"
            val transport = if (liveRelayUrl == null) {
                ClientTransport(name, bus, scope)
            } else {
                KtorBridgeNostrTransport(scope)
            }
            TestClient(
                name = name,
                keyPair = key,
                transport = transport,
                relays = listOf(relayUrl),
                stateRoot = root.resolve("state"),
                allowedUsersHex = allowedUsers,
                allowedGroupsHex = allowedGroups,
            )
        }.also { clients += it }
    }

    /** Injects through the fabric, or publishes through a client on a live relay. */
    suspend fun deliver(event: Event): Int {
        if (liveRelayUrl == null) return bus.inject(event)
        clients.first().publish(event)
        return 1
    }

    /**
     * Creates a group owned by [human], brings up [count] clients that are allowlisted for it,
     * and has each join from the same Welcome -- the shared setup every scenario starts from.
     */
    suspend fun joinAll(count: Int): JoinedClients {
        val group = CurrentProfileGroupFactory.createGroup(
            signer = human,
            nostrGroupId = RandomInstance.bytes(32),
            relays = listOf(relayUrl),
            profile = GroupProfileV1(name = "E2E", description = ""),
        )
        val roomId = group.roomId().lowercase()
        val clients = newClients(count, allowedGroups = setOf(roomId))
        clients.forEach { it.start() }

        val keyPackages = clients.map { it.keyPackage() }
        val added = group.addMembers(keyPackages.map { it.tlsBytes() })
        keyPackages.forEachIndexed { index, keyPackage ->
            val matched = deliver(
                giftWrappedWelcome(
                    inviter = human,
                    recipientPubkey = clients[index].pubkeyHex,
                    welcomeBytes = checkNotNull(added.welcomeBytes),
                    keyPackageEventId = keyPackage.id,
                    relays = listOf(relayUrl),
                ),
            )
            check(matched >= 1) { "the Welcome for ${clients[index].name} matched no subscription" }
        }
        clients.forEach { client ->
            awaitUntil(description = "${client.name} joined the room") {
                client.engine.status().joinedRooms.isNotEmpty()
            }
        }
        return JoinedClients(clients, group, group.routingId().lowercase(), roomId)
    }

    /**
     * Adds [newClient] to [joined]'s group by publishing the commit at the prior epoch and the
     * Welcome addressed to the new member, then waiting for [awaitClients] to agree on the
     * member count. Pass a shorter [awaitClients] list when one peer is deliberately offline.
     */
    suspend fun addMember(
        joined: JoinedClients,
        newClient: TestClient,
        awaitClients: List<TestClient> = joined.clients + newClient,
    ): JoinedClients {
        newClient.start()
        val keyPackage = newClient.keyPackage()
        val expectedMembers = joined.clients.first().engine.status().joinedRooms.single().members + 1

        val added = joined.group.addMember(keyPackage.tlsBytes())
        deliver(
            NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        added.framedCommitBytes,
                        added.preCommitExporterSecret,
                    ),
                    nostrGroupId = joined.routingId,
                ),
            ),
        )
        deliver(
            giftWrappedWelcome(
                inviter = human,
                recipientPubkey = newClient.pubkeyHex,
                welcomeBytes = checkNotNull(added.welcomeBytes),
                keyPackageEventId = keyPackage.id,
                relays = listOf(relayUrl),
            ),
        )

        awaitClients.forEach { client ->
            awaitUntil(description = "${client.name} reached $expectedMembers members") {
                client.engine.status().joinedRooms.any { it.members == expectedMembers }
            }
        }
        return JoinedClients(joined.clients + newClient, joined.group, joined.routingId, joined.roomId)
    }

    /** Polls [condition] until it holds, or fails with [description] after [timeoutMs]. */
    suspend fun awaitUntil(
        timeoutMs: Long = 15_000,
        description: String = "condition",
        condition: suspend () -> Boolean,
    ) {
        val satisfied = withTimeoutOrNull(timeoutMs) {
            while (!condition()) delay(25)
            true
        }
        check(satisfied == true) { "Timed out after ${timeoutMs}ms waiting for: $description" }
    }

    suspend fun stopAll() {
        clients.forEach { runCatching { it.stop() } }
        clients.clear()
    }
}

/** The world after [ScenarioContext.joinAll]: clients that share [group] at one epoch. */
data class JoinedClients(
    val clients: List<TestClient>,
    val group: MlsGroup,
    val routingId: String,
    val roomId: String,
)

@OptIn(ExperimentalEncodingApi::class)
fun KeyPackageEvent.tlsBytes(): ByteArray =
    KeyPackageUtils.decodeKeyPackage(Base64.decode(content)).toTlsBytes()

/** Builds the NIP-59 gift-wrapped Welcome a real relay would deliver for [welcomeBytes]. */
@OptIn(ExperimentalEncodingApi::class)
suspend fun giftWrappedWelcome(
    inviter: NostrSignerInternal,
    recipientPubkey: HexKey,
    welcomeBytes: ByteArray,
    keyPackageEventId: HexKey,
    relays: List<String>,
): GiftWrapEvent {
    val rumor = RumorAssembler.assembleRumor(
        pubKey = inviter.pubKey,
        ev = WelcomeEvent.build(
            welcomeBase64 = Base64.encode(welcomeBytes),
            keyPackageEventId = keyPackageEventId,
            relays = relays.map { RelayUrlNormalizer.normalize(it) },
            createdAt = TimeUtils.now(),
        ),
    )
    val seal = SealEvent.create(event = rumor, encryptTo = recipientPubkey, signer = inviter)
    return GiftWrapEvent.create(seal, recipientPubkey)
}

/** Encrypts a chat rumor into the kind:445 group event the app publishes. */
suspend fun chatEvent(
    sender: NostrSignerInternal,
    group: MlsGroup,
    routingId: HexKey,
    text: String,
    tags: Array<Array<String>> = emptyArray(),
): GroupEvent {
    val rumor = RumorAssembler.assembleRumor(
        pubKey = sender.pubKey,
        ev = EventTemplate<Event>(
            createdAt = TimeUtils.now(),
            kind = ChatEvent.KIND,
            tags = tags,
            content = text,
        ),
    )
    val payload = MarmotAppEvent.fromEvent(rumor).encodeToPayload()
    val mlsBytes = group.encrypt(payload)
    val encrypted = GroupEventEncryption.encrypt(mlsBytes, group.exporterSecret())
    return NostrSignerInternal(KeyPair()).sign(GroupEvent.build(encrypted, routingId))
}
