package mobi.giza.compose.bunker

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequest
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestConnect
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestGetPublicKey
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestGetRelays
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestLogout
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip04Decrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip04Encrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip44Decrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip44Encrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestPing
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSign
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSwitchRelays
import com.vitorpamplona.quartz.nip46RemoteSigner.server.BunkerRequestProcessor
import com.vitorpamplona.quartz.nip46RemoteSigner.server.Nip46ConnectDecision
import com.vitorpamplona.quartz.nip46RemoteSigner.server.Nip46RequestAuthorizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * NIP-46 request authorizer for a Giza FROST threshold group bunker.
 *
 * Security invariants:
 * - Fail-closed pairing: clients must present the bunker's pairing [expectedSecret] via
 *   constant-time comparison on `connect`.
 * - Signing-only surface: all NIP-04 and NIP-44 ECDH encrypt/decrypt requests are rejected
 *   unconditionally (no threshold ECDH).
 * - Internal protocol protection: `sign_event` requests must pass [GroupBunkerPolicy.validate]
 *   before a FROST signing proposal is even opened in the group room.
 */
class GroupBunkerAuthorizer(
    private val expectedSecret: String,
    private val maxPairedClients: Int = 8,
) : Nip46RequestAuthorizer {

    private val mutex = Mutex()
    private val _pairedClients = MutableStateFlow<Set<HexKey>>(emptySet())
    val pairedClients: StateFlow<Set<HexKey>> = _pairedClients.asStateFlow()

    override suspend fun isPaired(clientPubKey: HexKey): Boolean =
        clientPubKey.lowercase() in _pairedClients.value

    override suspend fun onConnect(
        clientPubKey: HexKey,
        request: BunkerRequestConnect,
    ): Nip46ConnectDecision = mutex.withLock {
        val normalized = clientPubKey.lowercase()
        val providedSecret = request.secret
        if (expectedSecret.isBlank() || providedSecret == null || !constantTimeEquals(expectedSecret, providedSecret)) {
            return Nip46ConnectDecision.Reject("Invalid or missing bunker pairing secret")
        }
        val current = _pairedClients.value
        if (normalized !in current && current.size >= maxPairedClients) {
            return Nip46ConnectDecision.Reject("Maximum connected clients reached for this group bunker")
        }
        _pairedClients.update { it + normalized }
        Nip46ConnectDecision.Accept(BunkerRequestProcessor.ACK)
    }

    override suspend fun authorize(
        clientPubKey: HexKey,
        request: BunkerRequest,
    ): Boolean {
        if (!isPaired(clientPubKey)) return false
        return when (request) {
            is BunkerRequestPing,
            is BunkerRequestGetPublicKey,
            is BunkerRequestGetRelays,
            is BunkerRequestSwitchRelays,
            is BunkerRequestLogout -> true

            is BunkerRequestSign ->
                GroupBunkerPolicy.validate(request.event) is GroupBunkerPolicy.Decision.Allowed

            // Threshold group bunker intentionally refuses all ECDH operations.
            is BunkerRequestNip04Encrypt,
            is BunkerRequestNip04Decrypt,
            is BunkerRequestNip44Encrypt,
            is BunkerRequestNip44Decrypt -> false

            else -> false
        }
    }

    override suspend fun onLogout(clientPubKey: HexKey) {
        val normalized = clientPubKey.lowercase()
        mutex.withLock {
            _pairedClients.update { it - normalized }
        }
    }

    suspend fun revokeAll() {
        mutex.withLock {
            _pairedClients.value = emptySet()
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val aBytes = a.encodeToByteArray()
        val bBytes = b.encodeToByteArray()
        val maxLen = maxOf(aBytes.size, bBytes.size)
        var diff = aBytes.size xor bBytes.size
        for (i in 0 until maxLen) {
            val ab = if (i < aBytes.size) aBytes[i].toInt() else 0
            val bb = if (i < bBytes.size) bBytes[i].toInt() else 0
            diff = diff or (ab xor bb)
        }
        return diff == 0
    }
}
