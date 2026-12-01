package mobi.giza.compose.bunker

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.client.INostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.server.BunkerRequestProcessor
import com.vitorpamplona.quartz.nip46RemoteSigner.server.NostrConnectSignerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.remote.KtorWebsocketBuilder
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository

/** Live state of a running NIP-46 bunker for one keyed Giza group room. */
data class ActiveGroupBunker(
    val chatRoomId: String,
    val groupSigningPubKey: HexKey,
    val transportPublicKey: HexKey,
    val bunkerUri: String,
    val relays: List<String>,
    val pairedClientCount: Int = 0,
    val pendingSessionIds: Set<String> = emptySet(),
    val lastStatus: String? = null,
)

/**
 * Manages live NIP-46 bunker listeners for keyed Giza groups.
 *
 * Each running group bunker generates an isolated local transport keypair for NIP-44
 * `kind:24133` RPC wrapping while advertising the group's FROST derived signing key
 * (`m/9420/0/0`) as the NIP-46 `user-pubkey`. Incoming `sign_event` requests open real
 * FROST signing sessions that require explicit `t-of-n` admin approval inside Giza.
 */
class GroupBunkerManager(
    private val chatRepository: ChatRepository,
    private val frostSigningRepository: FrostSigningRepository,
    private val activeUserPublicKeyProvider: () -> HexKey?,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val clientFactory: () -> INostrClient = {
        NostrClient(
            KtorWebsocketBuilder(scope),
            scope,
        )
    },
) {
    private val logger = Logger.withTag(TAG)

    private val client: INostrClient by lazy {
        clientFactory().also { it.connect() }
    }

    private val jobs = mutableMapOf<String, Job>()
    private val _activeBunkers = MutableStateFlow<Map<String, ActiveGroupBunker>>(emptyMap())
    val activeBunkers: StateFlow<Map<String, ActiveGroupBunker>> = _activeBunkers.asStateFlow()

    /**
     * Starts a NIP-46 bunker listener for [chatRoomId] (whose room id is the group's
     * derived `m/9420/0/0` x-only signing pubkey). Idempotent if already running.
     */
    suspend fun startBunker(
        chatRoomId: String,
        relayUrls: List<String> = DEFAULT_BUNKER_RELAYS,
    ): Result<ActiveGroupBunker> {
        _activeBunkers.value[chatRoomId]?.let { existing ->
            return Result.success(existing)
        }

        val userPublicKey = activeUserPublicKeyProvider()
            ?: return Result.failure(IllegalStateException("No active signing identity"))

        if (!frostSigningRepository.canSign(chatRoomId)) {
            return Result.failure(IllegalStateException("This group has no active FROST key to sign with"))
        }

        val normalizedRelays: Set<NormalizedRelayUrl> = relayUrls
            .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }
            .toSet()
        if (normalizedRelays.isEmpty()) {
            return Result.failure(IllegalArgumentException("At least one valid wss:// bunker relay is required"))
        }

        val transportKeyPair = KeyPair()
        val transportSigner = NostrSignerInternal(transportKeyPair)
        val transportPubKey = transportKeyPair.pubKey.toHexKey()
        val pairingSecret = RandomInstance.bytes(16).toHex()
        val bunkerUri = buildBunkerUri(
            transportPubKey = transportPubKey,
            relays = normalizedRelays.map { it.url },
            secret = pairingSecret,
        )

        val authorizer = GroupBunkerAuthorizer(expectedSecret = pairingSecret)
        val groupSigner = FrostGroupNostrSigner(
            groupSigningPubKey = chatRoomId,
            proposeExternalSigning = { createdAt, kind, tags, content ->
                val latestRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
                    ?: return@FrostGroupNostrSigner null
                frostSigningRepository.proposeExternalSigning(
                    localChatRoom = latestRoom,
                    userPublicKey = userPublicKey,
                    kind = kind,
                    tags = tags,
                    content = content,
                    createdAt = createdAt,
                )
            },
            observeSession = { sessionId -> frostSigningRepository.observeSessionById(sessionId) },
            loadSignedEvent = { sessionId ->
                val items = frostSigningRepository.getItems(sessionId)
                frostSigningRepository.signedEvents(items).firstOrNull()
            },
            onSessionCreated = { sessionId, kind ->
                updateBunker(chatRoomId) { current ->
                    current.copy(
                        pendingSessionIds = current.pendingSessionIds + sessionId,
                        lastStatus = "Awaiting quorum approval for kind $kind",
                    )
                }
            },
            onSessionFinished = { sessionId, succeeded ->
                updateBunker(chatRoomId) { current ->
                    current.copy(
                        pendingSessionIds = current.pendingSessionIds - sessionId,
                        lastStatus = if (succeeded) "Signed and returned via NIP-46" else "Request declined or timed out",
                    )
                }
            },
        )

        val processor = BunkerRequestProcessor(
            signer = groupSigner,
            relays = { normalizedRelays },
            authorizer = authorizer,
        )
        val service = NostrConnectSignerService(
            client = client,
            transportSigner = transportSigner,
            processor = processor,
            relays = normalizedRelays,
            onServiced = { request, clientPubKey, _ ->
                val method = request.method
                logger.i("Group bunker serviced '$method' from ${clientPubKey.take(12)} for room ${chatRoomId.take(12)}")
                updateBunker(chatRoomId) { current ->
                    current.copy(lastStatus = "Handled $method from ${clientPubKey.take(8)}…")
                }
            },
            onRequestSeenOn = { eventId, relay ->
                logger.d("Group bunker saw kind:24133 ${eventId.take(12)} on ${relay.url}")
            },
            onListening = { activeRelays ->
                logger.i("Group bunker listening on ${activeRelays.joinToString { it.url }}")
                updateBunker(chatRoomId) { current ->
                    current.copy(lastStatus = "Listening on ${activeRelays.size} relay(s)")
                }
            },
        )

        val initial = ActiveGroupBunker(
            chatRoomId = chatRoomId,
            groupSigningPubKey = chatRoomId,
            transportPublicKey = transportPubKey,
            bunkerUri = bunkerUri,
            relays = normalizedRelays.map { it.url },
            lastStatus = "Listening for NIP-46 clients",
        )
        _activeBunkers.update { it + (chatRoomId to initial) }

        val job = scope.launch {
            val pairedJob = launch {
                authorizer.pairedClients.collect { paired ->
                    updateBunker(chatRoomId) { current ->
                        current.copy(pairedClientCount = paired.size)
                    }
                }
            }
            try {
                service.run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Group bunker for ${chatRoomId.take(12)} stopped with error: ${e.message}", e)
                updateBunker(chatRoomId) { it.copy(lastStatus = "Stopped: ${e.message ?: "error"}") }
            } finally {
                pairedJob.cancel()
                jobs.remove(chatRoomId)
                _activeBunkers.update { it - chatRoomId }
            }
        }
        jobs[chatRoomId] = job
        logger.i("Started group NIP-46 bunker for room ${chatRoomId.take(12)} on ${normalizedRelays.size} relay(s)")
        return Result.success(initial)
    }

    fun stopBunker(chatRoomId: String) {
        jobs.remove(chatRoomId)?.cancel()
        _activeBunkers.update { it - chatRoomId }
        logger.i("Stopped group NIP-46 bunker for room ${chatRoomId.take(12)}")
    }

    fun stopAll() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        _activeBunkers.value = emptyMap()
    }

    private fun updateBunker(chatRoomId: String, transform: (ActiveGroupBunker) -> ActiveGroupBunker) {
        _activeBunkers.update { map ->
            val current = map[chatRoomId] ?: return@update map
            map + (chatRoomId to transform(current))
        }
    }

    companion object {
        private const val TAG = "GroupBunkerManager"

        val DEFAULT_BUNKER_RELAYS: List<String> = listOf(
            "wss://relay.twentyone.ist",
            Relays.ephemeral.url,
            Relays.ditto.url,
        ).distinct()

        fun buildBunkerUri(
            transportPubKey: HexKey,
            relays: List<String>,
            secret: String,
        ): String {
            val params = buildList {
                relays.forEach { relay ->
                    add("relay=${percentEncode(relay)}")
                }
                if (secret.isNotBlank()) {
                    add("secret=${percentEncode(secret)}")
                }
            }
            return "bunker://$transportPubKey?${params.joinToString("&")}"
        }

        private fun percentEncode(value: String): String = buildString(value.length) {
            for (b in value.encodeToByteArray()) {
                val c = b.toInt() and 0xFF
                val unreserved = (c in 'A'.code..'Z'.code) ||
                    (c in 'a'.code..'z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
                if (unreserved) {
                    append(c.toChar())
                } else {
                    append('%')
                    append("0123456789ABCDEF"[c ushr 4])
                    append("0123456789ABCDEF"[c and 0x0F])
                }
            }
        }
    }
}
