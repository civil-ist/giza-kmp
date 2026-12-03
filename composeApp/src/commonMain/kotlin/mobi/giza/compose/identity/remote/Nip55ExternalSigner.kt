package mobi.giza.compose.identity.remote

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub

/**
 * Normalizes a public key returned by a NIP-55 Android signer (which may be either
 * a 64-char hex key or a bech32 `npub1…` string) into a validated lowercase 64-char hex key.
 */
internal fun normalizeNip55PubkeyHexOrNull(raw: String?): HexKey? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val candidate = if (trimmed.startsWith("npub1", ignoreCase = true)) {
        (Nip19Parser.uriToRoute(trimmed)?.entity as? NPub)?.hex?.lowercase()
    } else {
        trimmed.lowercase()
    }
    return candidate?.takeIf { RemoteSignerConfig.isValidPublicKey(it) }
}

/** Whether a NIP-55 same-device external signer app (e.g., Amber) is installed on this device. */
expect fun isNip55SignerAvailable(): Boolean

/**
 * Launches the installed NIP-55 external signer app for one-tap login and returns a
 * persisted-ready [RemoteSignerConfig] with [RemoteSignerKind.NIP55].
 */
expect suspend fun connectNip55Signer(): RemoteSignerConfig

/** Builds an active [NostrSigner] backed by a persisted NIP-55 [RemoteSignerConfig]. */
expect fun createNip55Signer(config: RemoteSignerConfig): NostrSigner

/** Detaches any foreground Activity launcher registration held by a NIP-55 [NostrSigner]. */
expect fun detachNip55Signer(signer: NostrSigner)
