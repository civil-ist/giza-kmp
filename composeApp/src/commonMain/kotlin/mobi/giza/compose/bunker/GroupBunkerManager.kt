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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.remote.KtorWebsocketBuilder
import mobi.giza.compose.network.RemoteMediaPolicy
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
) {
    /** Redacts the pairing secret in [bunkerUri] so accidental logging never leaks it. */
    override fun toString(): String =
        "ActiveGroupBunker(chatRoomId=${chatRoomId.take(12)}…, transportPublicKey=${transportPublicKey.take(12)}…, " +
            "bunkerUri=<redacted>, relays=$relays, pairedClientCount=$pairedClientCount, " +
            "pendingSessions=${pendingSessionIds.size}, lastStatus=$lastStatus)"
}

/**
 * Manages live NIP-46 bunker listeners for keyed Giza groups.
 *
 * Each running group bunker generates an isolated local transport keypair for NIP-44
 * `kind:24133` RPC wrapping while advertising the group's FROST derived signing key
 * (`m/9420/0/0`) as the NIP-46 `user-pubkey`. Incoming `sign_event` requests open real
 * FROST signing sessions that require explicit `t-of-n` admin approval inside Giza.
 *
 * Hardening controls (aligned with Regent's NIP-46 security review):
 * - Single-use rotating pairing secret rebuilt into `ActiveGroupBunker.bunkerUri` after each
 *   new client pairing; already-paired clients keep reconnecting via `"ack"`.
 * - Bounded request queue (`MAX_QUEUE`), bounded concurrent dispatch (`MAX_CONCURRENT_HANDLES`),
 *   freshness window (`MAX_REQUEST_AGE_SECONDS`), and bounded in-flight FROST ceremonies.
 * - Post-quorum revocation check before returning signed events over NIP-46.
 * - Strict `wss://` public-host relay validation (with explicit opt-in for local tests).
 */
class GroupBunkerManager(
    private val chatRepository: ChatRepository,
    private val frostSigningRepository: FrostSigningRepository,
    private val activeUserPublicKeyProvider: () -> HexKey?,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val allowInsecureRelaysForTest: Boolean = false,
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

    private data class RunningBunker(
        val job: Job,
        val authorizer: GroupBunkerAuthorizer,
        val active: ActiveGroupBunker,
    )

    private val runningBunkers = MutableStateFlow<Map<String, RunningBunker>>(emptyMap())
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
        runningBunkers.value[chatRoomId]?.let { existing ->
            return Result.success(existing.active)
        }

        val userPublicKey = activeUserPublicKeyProvider()
            ?: return Result.failure(IllegalStateException("No active signing identity"))

        if (!frostSigningRepository.canSign(chatRoomId)) {
            return Result.failure(IllegalStateException("This group has no active FROST key to sign with"))
        }

        val normalizedRelays = validateBunkerRelays(
            relayUrls = relayUrls,
            allowInsecureForTest = allowInsecureRelaysForTest,
        ).getOrElse { return Result.failure(it) }
        val relayUrlStrings = normalizedRelays.map { it.url }

        val transportKeyPair = KeyPair()
        val transportSigner = NostrSignerInternal(transportKeyPair)
        val transportPubKey = transportKeyPair.pubKey.toHexKey()
        val initialSecret = RandomInstance.bytes(16).toHex()
        val bunkerUri = buildBunkerUri(
            transportPubKey = transportPubKey,
            relays = relayUrlStrings,
            secret = initialSecret,
        )

        lateinit var authorizer: GroupBunkerAuthorizer
        authorizer = GroupBunkerAuthorizer(
            initialSecret = initialSecret,
            onSecretRotated = { freshSecret ->
                val rotatedUri = buildBunkerUri(
                    transportPubKey = transportPubKey,
                    relays = relayUrlStrings,
                    secret = freshSecret,
                )
                updateBunker(chatRoomId, authorizer) { current ->
                    current.copy(bunkerUri = rotatedUri)
                }
            },
        )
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
            resolveRequester = { createdAt, kind, tags, content ->
                authorizer.consumePendingSignClient(
                    createdAt = createdAt,
                    kind = kind,
                    tags = tags,
                    content = content,
                )
            },
            isStillAuthorized = { requesterPubKey ->
                runningBunkers.value[chatRoomId]?.authorizer === authorizer &&
                    activeUserPublicKeyProvider() == userPublicKey &&
                    requesterPubKey != null &&
                    authorizer.isPaired(requesterPubKey)
            },
            onSessionCreated = { sessionId, kind ->
                updateBunker(chatRoomId, authorizer) { current ->
                    current.copy(
                        pendingSessionIds = current.pendingSessionIds + sessionId,
                        lastStatus = "Awaiting quorum approval for kind $kind",
                    )
                }
            },
            onSessionFinished = { sessionId, succeeded ->
                updateBunker(chatRoomId, authorizer) { current ->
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
            maxQueue = MAX_QUEUE,
            maxRequestAgeSeconds = MAX_REQUEST_AGE_SECONDS,
            maxConcurrentHandles = MAX_CONCURRENT_HANDLES,
            onServiced = { request, clientPubKey, _ ->
                val safeMethod = BunkerSanitizer.cleanBound(request.method, 32).ifEmpty { "request" }
                val safeClient = BunkerSanitizer.cleanBound(clientPubKey, 12)
                logger.i("Group bunker serviced '$safeMethod' from $safeClient for room ${chatRoomId.take(12)}")
                updateBunker(chatRoomId, authorizer) { current ->
                    current.copy(lastStatus = "Handled $safeMethod from ${safeClient.take(8)}…")
                }
            },
            onRequestSeenOn = { eventId, relay ->
                logger.d("Group bunker saw kind:24133 ${eventId.take(12)} on ${relay.url}")
            },
            onListening = { activeRelays ->
                logger.i("Group bunker listening on ${activeRelays.joinToString { it.url }}")
                updateBunker(chatRoomId, authorizer) { current ->
                    current.copy(lastStatus = "Listening on ${activeRelays.size} relay(s)")
                }
            },
        )

        val initial = ActiveGroupBunker(
            chatRoomId = chatRoomId,
            groupSigningPubKey = chatRoomId,
            transportPublicKey = transportPubKey,
            bunkerUri = bunkerUri,
            relays = relayUrlStrings,
            lastStatus = "Listening for NIP-46 clients",
        )

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val pairedJob = launch {
                authorizer.pairedClients.collect { paired ->
                    updateBunker(chatRoomId, authorizer) { current ->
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
                updateBunker(chatRoomId, authorizer) { it.copy(lastStatus = "Stopped: ${e.message ?: "error"}") }
            } finally {
                pairedJob.cancel()
                val afterCleanup = runningBunkers.updateAndGet { map ->
                    if (map[chatRoomId]?.authorizer === authorizer) map - chatRoomId else map
                }
                _activeBunkers.value = afterCleanup.mapValues { it.value.active }
            }
        }
        val candidate = RunningBunker(job = job, authorizer = authorizer, active = initial)
        val afterInsert = runningBunkers.updateAndGet { map ->
            if (chatRoomId in map) map else map + (chatRoomId to candidate)
        }
        val winner = afterInsert[chatRoomId]
        if (winner?.authorizer !== authorizer) {
            job.cancel()
            return Result.success(winner?.active ?: initial)
        }
        _activeBunkers.value = afterInsert.mapValues { it.value.active }
        job.start()
        logger.i("Started group NIP-46 bunker for room ${chatRoomId.take(12)} on ${normalizedRelays.size} relay(s)")
        return Result.success(initial)
    }

    suspend fun revokeAllClients(chatRoomId: String) {
        val entry = runningBunkers.value[chatRoomId] ?: return
        entry.authorizer.revokeAll()
        updateBunker(chatRoomId, entry.authorizer) { current ->
            current.copy(lastStatus = "Revoked all connected clients")
        }
    }

    fun stopBunker(chatRoomId: String) {
        var removed: RunningBunker? = null
        val after = runningBunkers.updateAndGet { map ->
            removed = map[chatRoomId]
            if (removed == null) map else map - chatRoomId
        }
        _activeBunkers.value = after.mapValues { it.value.active }
        removed?.job?.cancel()
        if (removed != null) {
            logger.i("Stopped group NIP-46 bunker for room ${chatRoomId.take(12)}")
        }
    }

    fun stopAll() {
        val previous = runningBunkers.getAndUpdate { emptyMap() }
        _activeBunkers.value = emptyMap()
        previous.values.forEach { it.job.cancel() }
    }

    private fun updateBunker(
        chatRoomId: String,
        expectedAuthorizer: GroupBunkerAuthorizer,
        transform: (ActiveGroupBunker) -> ActiveGroupBunker,
    ) {
        val after = runningBunkers.updateAndGet { map ->
            val current = map[chatRoomId]
            if (current == null || current.authorizer !== expectedAuthorizer) {
                map
            } else {
                map + (chatRoomId to current.copy(active = transform(current.active)))
            }
        }
        _activeBunkers.value = after.mapValues { it.value.active }
    }

    companion object {
        private const val TAG = "GroupBunkerManager"

        const val MAX_BUNKER_RELAYS = 5
        const val MAX_QUEUE = 64
        const val MAX_CONCURRENT_HANDLES = 16
        const val MAX_REQUEST_AGE_SECONDS = 60L

        val DEFAULT_BUNKER_RELAYS: List<String> = listOf(
            "wss://relay.twentyone.ist",
            Relays.ephemeral.url,
            Relays.ditto.url,
        ).distinct()

        /**
         * Validates and normalizes NIP-46 bunker relay URLs.
         *
         * Unless [allowInsecureForTest] is true:
         * - Refuses plaintext `ws://` relays.
         * - Caps the list at [MAX_BUNKER_RELAYS].
         * - Refuses `localhost`, `.local`, and non-public literal IPv4/IPv6 addresses so
         *   the bunker cannot be pointed at local-network or cloud-metadata endpoints.
         */
        fun validateBunkerRelays(
            relayUrls: List<String>,
            allowInsecureForTest: Boolean = false,
        ): Result<Set<NormalizedRelayUrl>> {
            if (relayUrls.size > MAX_BUNKER_RELAYS) {
                return Result.failure(
                    IllegalArgumentException("At most $MAX_BUNKER_RELAYS bunker relays are allowed"),
                )
            }
            val normalized = linkedSetOf<NormalizedRelayUrl>()
            for (raw in relayUrls) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                if (!allowInsecureForTest && !trimmed.startsWith("wss://", ignoreCase = true)) {
                    return Result.failure(
                        IllegalArgumentException("Refusing non-wss bunker relay: $trimmed"),
                    )
                }
                val parsed = RelayUrlNormalizer.normalizeOrNull(trimmed)
                    ?: return Result.failure(
                        IllegalArgumentException("Invalid bunker relay URL: $trimmed"),
                    )
                if (!allowInsecureForTest) {
                    if (!parsed.url.startsWith("wss://", ignoreCase = true)) {
                        return Result.failure(
                            IllegalArgumentException("Refusing non-wss bunker relay: ${parsed.url}"),
                        )
                    }
                    val host = extractHost(parsed.url)
                        ?: return Result.failure(
                            IllegalArgumentException("Bunker relay URL has no host: ${parsed.url}"),
                        )
                    if (!isPublicRelayHost(host)) {
                        return Result.failure(
                            IllegalArgumentException("Refusing non-public bunker relay host: $host"),
                        )
                    }
                }
                normalized += parsed
            }
            if (normalized.isEmpty()) {
                return Result.failure(
                    IllegalArgumentException("At least one valid wss:// bunker relay is required"),
                )
            }
            return Result.success(normalized)
        }

        internal fun extractHost(normalizedUrl: String): String? {
            val withoutScheme = normalizedUrl.substringAfter("://", missingDelimiterValue = "")
            if (withoutScheme.isEmpty()) return null
            val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            // Reject embedded userinfo (`user@host`) as SSRF defense in depth.
            if ('@' in authority) return null
            return if (authority.startsWith("[")) {
                val end = authority.indexOf(']')
                if (end <= 1) null else authority.substring(1, end).lowercase()
            } else {
                authority.substringBefore(':').lowercase().takeIf { it.isNotEmpty() }
            }
        }

        internal fun isPublicRelayHost(rawHost: String): Boolean =
            !RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(rawHost)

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
