package mobi.giza.compose.identity.remote

import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner

actual fun isNip55SignerAvailable(): Boolean = false

actual suspend fun connectNip55Signer(): RemoteSignerConfig {
    throw UnsupportedOperationException("NIP-55 external signer is only available on Android")
}

actual fun createNip55Signer(config: RemoteSignerConfig): NostrSigner {
    throw UnsupportedOperationException("NIP-55 external signer is only available on Android")
}

actual fun detachNip55Signer(signer: NostrSigner) = Unit
