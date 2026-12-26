package mobi.giza.compose.identity.remote

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.client.INostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.reqs.SubscriptionListener
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerClientMetadata
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponse
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectURI
import com.vitorpamplona.quartz.nip46RemoteSigner.signer.NostrSignerRemote
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.PrivateKey
import mobi.giza.compose.nostr.RelayUrlSecurity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Active handle for a client-initiated `nostrconnect://` QR pairing session.
 *
 * The caller displays [uri] as a QR code and awaits [awaitPaired]; cancelling or navigating
 * away calls [cancel] to tear down the pairing subscription on the bunker relays.
 */
class NostrConnectPairing(
    val uri: String,
    val relays: List<String>,
    val awaitPaired: suspend () -> RemoteSignerConfig,
    val cancel: () -> Unit,
)

internal class NostrConnectPairingException(message: String) : IllegalStateException(message)

internal class NostrConnectPairingValidator(
    private val clientPublicKey: HexKey,
    private val clientSigner: NostrSignerInternal,
    private val secret: String,
) {
    val remoteSignerPublicKey = CompletableDeferred<HexKey>()

    suspend fun onEvent(event: Event) {
        if (remoteSignerPublicKey.isCompleted || event.kind != NostrConnectEvent.KIND) return
        if (!runCatching { event.verify() }.getOrDefault(false)) return

        val connectEvent = event as? NostrConnectEvent ?: NostrConnectEvent(
            id = event.id,
            pubKey = event.pubKey,
            createdAt = event.createdAt,
            tags = event.tags,
            content = event.content,
            sig = event.sig,
        )
        if (connectEvent.recipientPubKey() != clientPublicKey) return

        val decrypted = runCatching { connectEvent.decryptMessage(clientSigner) }.getOrNull()
        if (decrypted !is BunkerResponse) return
        // During client-initiated QR pairing the remote signer's pubkey is not yet authenticated,
        // so any relay or third party knowing clientPublicKey can send a signed error response.
        // Ignore errors from unidentified signers; only a response proving knowledge of the
        // pairing secret settles pairing.
        if (decrypted.error != null) return
        if (decrypted.result == secret) {
            remoteSignerPublicKey.complete(event.pubKey.lowercase())
        }
    }
}

/**
 * Owns the dedicated NIP-46 [NostrClient] and builds [NostrSignerRemote] instances for both
 * pairing (`bunker://` URI or `nostrconnect://` QR) and ongoing active-identity signing.
 *
 * Keeping NIP-46 traffic on its own [NostrClient] keeps bunker relays completely isolated
 * from Giza's DM/outbox [mobi.giza.compose.network.relays.RelaysSocketManager] pool.
 */
class RemoteSignerPool(
    /** What a signer shows when this app pairs with it: the host's name and URL ([clientMetadataOf]). */
    private val clientMetadata: BunkerClientMetadata,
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

    /**
     * Builds a ready-to-use [NostrSignerRemote] for an already-paired [config].
     * Caller owns calling [NostrSignerRemote.openSubscription] on activation and
     * [NostrSignerRemote.closeSubscription] on deactivation/switch.
     */
    fun createSigner(
        config: RemoteSignerConfig,
        onRelaysSwitched: ((Set<NormalizedRelayUrl>) -> Unit)? = null,
    ): NostrSignerRemote {
        require(config.signerKind == RemoteSignerKind.NIP46) {
            "RemoteSignerPool only creates NIP-46 signers (got ${config.signerKind})"
        }
        val clientPrivateKey = requireNotNull(config.clientPrivateKey) {
            "NIP-46 remote signer requires a client private key"
        }
        if (!client.isActive()) client.connect()
        val clientKeyPair = KeyPair(privKey = clientPrivateKey.value.toByteArray())
        val normalizedRelays = config.relays.mapNotNull { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it) }.toSet()
        require(normalizedRelays.isNotEmpty()) { "Remote signer has no valid secure relay URLs" }

        return NostrSignerRemote(
            signer = NostrSignerInternal(clientKeyPair),
            remotePubkey = config.remoteSignerPublicKey,
            relays = normalizedRelays,
            client = client,
            permissions = DEFAULT_PERMISSIONS,
            secret = config.secret,
            clientMetadata = clientMetadata,
            onRelaysSwitched = onRelaysSwitched,
        ).apply {
            bindUserPubkey(config.userPublicKey)
        }
    }

    /**
     * Pairs via a `bunker://` URI pasted by the user: connects to the bunker relay(s),
     * performs the NIP-46 `connect` handshake, queries `get_public_key`, and returns a
     * persisted-ready [RemoteSignerConfig] with a fresh local client key and device host seed.
     */
    suspend fun connectBunkerUri(rawUri: String): RemoteSignerConfig {
        val parsed = NostrConnectURI.parseBunker(rawUri.trim())
            ?: throw IllegalArgumentException("Not a valid bunker:// connection URI")
        val allowedRelays = parsed.relays.mapNotNull { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it.url) }.toSet()
        require(allowedRelays.isNotEmpty()) { "The bunker:// URI must include at least one secure wss:// relay" }

        if (!client.isActive()) client.connect()
        val clientKeyPair = KeyPair()
        val clientPrivateKey = PrivateKey(requireNotNull(clientKeyPair.privKey))
        val hostKeySeed = RandomInstance.bytes(32)

        val signer = NostrSignerRemote(
            signer = NostrSignerInternal(clientKeyPair),
            remotePubkey = parsed.remoteSignerPubKey.lowercase(),
            relays = allowedRelays,
            client = client,
            permissions = DEFAULT_PERMISSIONS,
            secret = parsed.secret,
            clientMetadata = clientMetadata,
        )

        signer.openSubscription()
        return try {
            withTimeout(CONNECT_TIMEOUT) {
                logger.i { "Connecting to bunker ${parsed.remoteSignerPubKey.take(8)} over ${allowedRelays.map { it.url }}" }
                signer.connect()
                val userPubKey = signer.getPublicKey().lowercase()
                require(RemoteSignerConfig.isValidPublicKey(userPubKey)) {
                    "Remote signer returned an invalid public key"
                }
                RemoteSignerConfig(
                    userPublicKey = userPubKey,
                    remoteSignerPublicKey = parsed.remoteSignerPubKey.lowercase(),
                    relays = allowedRelays.map { it.url },
                    clientPrivateKey = clientPrivateKey,
                    hostKeySeed = hostKeySeed,
                    secret = parsed.secret,
                )
            }
        } finally {
            signer.closeSubscription()
        }
    }

    /**
     * Starts a client-initiated `nostrconnect://` QR pairing session (Amber "Scan QR" flow).
     *
     * Subscribes to kind:24133 events tagged `#p = clientPubKey` on [relays], waits for the
     * remote signer's encrypted connect response echoing [secret], then calls
     * `get_public_key` to resolve the user's actual `npub`.
     */
    fun startNostrConnectPairing(
        relays: List<String> = DEFAULT_PAIRING_RELAYS,
        timeout: Duration = QR_PAIRING_TIMEOUT,
    ): NostrConnectPairing {
        val normalizedRelays = relays.mapNotNull { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it) }.distinct()
        require(normalizedRelays.isNotEmpty()) { "At least one valid secure wss:// pairing relay is required" }

        if (!client.isActive()) client.connect()
        val clientKeyPair = KeyPair()
        val clientPrivateKey = PrivateKey(requireNotNull(clientKeyPair.privKey))
        val clientPubKeyHex = clientKeyPair.pubKey.toHexKey()
        val clientSigner = NostrSignerInternal(clientKeyPair)
        val hostKeySeed = RandomInstance.bytes(32)
        val secret = RandomInstance.bytes(16).toHexKey()

        val uri = NostrConnectURI.buildNostrConnect(
            clientPubKey = clientPubKeyHex,
            relays = normalizedRelays,
            secret = secret,
            perms = DEFAULT_PERMISSIONS,
            name = clientMetadata.name,
            url = clientMetadata.url,
        )

        val subId = "nip46-pair-${RandomInstance.bytes(6).toHexKey()}"
        val validator = NostrConnectPairingValidator(clientPubKeyHex, clientSigner, secret)

        val filter = Filter(
            kinds = listOf(NostrConnectEvent.KIND),
            tags = mapOf("p" to listOf(clientPubKeyHex)),
            since = TimeUtils.now() - 120,
        )
        val filtersByRelay = normalizedRelays.associateWith { listOf(filter) }

        val listener = object : SubscriptionListener {
            override suspend fun onEvent(
                event: Event,
                isLive: Boolean,
                relay: NormalizedRelayUrl,
                forFilters: List<Filter>?,
            ) {
                validator.onEvent(event)
            }
        }

        client.subscribe(subId = subId, filters = filtersByRelay, listener = listener)

        val cancel: () -> Unit = {
            client.unsubscribe(subId)
            validator.remoteSignerPublicKey.cancel()
        }

        val awaitPaired: suspend () -> RemoteSignerConfig = {
            try {
                val remoteSignerPubKey = withTimeout(timeout) { validator.remoteSignerPublicKey.await() }
                client.unsubscribe(subId)

                val signer = NostrSignerRemote(
                    signer = clientSigner,
                    remotePubkey = remoteSignerPubKey,
                    relays = normalizedRelays.toSet(),
                    client = client,
                    permissions = DEFAULT_PERMISSIONS,
                    secret = secret,
                    clientMetadata = clientMetadata,
                )
                signer.openSubscription()
                try {
                    val userPubKey = withTimeout(CONNECT_TIMEOUT) {
                        signer.getPublicKey().lowercase()
                    }
                    require(RemoteSignerConfig.isValidPublicKey(userPubKey)) {
                        "Remote signer returned an invalid public key"
                    }
                    RemoteSignerConfig(
                        userPublicKey = userPubKey,
                        remoteSignerPublicKey = remoteSignerPubKey,
                        relays = normalizedRelays.map { it.url },
                        clientPrivateKey = clientPrivateKey,
                        hostKeySeed = hostKeySeed,
                        secret = secret,
                    )
                } finally {
                    signer.closeSubscription()
                }
            } finally {
                client.unsubscribe(subId)
            }
        }

        return NostrConnectPairing(
            uri = uri,
            relays = normalizedRelays.map { it.url },
            awaitPaired = awaitPaired,
            cancel = cancel,
        )
    }

    companion object {
        private const val TAG = "RemoteSignerPool"
        /** The NIP-46 client metadata a host's [mobi.giza.compose.GizaHost] gives. */
        fun clientMetadataOf(host: mobi.giza.compose.GizaHost) = BunkerClientMetadata(
            name = host.remoteSignerClientName,
            url = host.remoteSignerClientUrl,
        )

        /** Default relays offered for `nostrconnect://` QR pairing. */
        val DEFAULT_PAIRING_RELAYS: List<String> = listOf(
            "wss://relay.twentyone.ist",
            "wss://bucket.coracle.social",
        )

        /**
         * Canonical Nostr event kinds Giza signs with the user's personal identity key.
         * Shared by both NIP-46 (`DEFAULT_PERMISSIONS`) and Android NIP-55 (`Nip55AndroidBridge`)
         * so external signers such as Amber pre-approve the exact same set of operations without drift.
         */
        val DEFAULT_SIGNED_EVENT_KINDS: List<Int> = listOf(
            0,      // MetadataEvent (profile)
            3,      // ContactListEvent (follows)
            13,     // SealEvent (NIP-17 / NIP-59 seal)
            450,    // Marmot / group event kind
            10002,  // AdvertisedRelayListEvent (NIP-65)
            10044,  // EncryptionKeyListEvent (inbox announcement)
            10050,  // DmRelayListEvent (NIP-17 DM relays)
            10051,  // KeyPackageRelayListEvent (Marmot KeyPackage relays)
            22242,  // RelayAuthEvent (NIP-42 relay AUTH)
            27235,  // HTTPAuthEvent (NIP-98 HTTP auth)
            30443,  // KeyPackageEvent (Marmot current-profile KeyPackage)
            // Confederation DKG ceremony (ConfederationRitualEvents.SIGNED)
            30381,
            30382,
            30384,
            30385,
            30387,
            // Confederation threshold signing (ConfederationSigningEvents.SIGNED)
            30390,
            30391,
            30392,
            30393,
            30394,
            30395,
            30399,
            // NIP-AC voice calls: offer, answer, ICE candidate, hangup, reject, renegotiate
            // (docs/p2p-voice-calls.md). Each candidate is signed, so a prompt per kind would ring
            // a dozen times a call.
            25050,
            25051,
            25052,
            25053,
            25054,
            25055,
        )

        /**
         * NIP-46 permissions requested up front so Amber can remember approval cleanly
         * instead of prompting on every event kind.
         */
        val DEFAULT_PERMISSIONS: String = (
            DEFAULT_SIGNED_EVENT_KINDS.map { "sign_event:$it" } +
                listOf("nip44_encrypt", "nip44_decrypt")
            ).joinToString(",")

        private val CONNECT_TIMEOUT = 65.seconds
        private val QR_PAIRING_TIMEOUT = 3.minutes
    }
}
