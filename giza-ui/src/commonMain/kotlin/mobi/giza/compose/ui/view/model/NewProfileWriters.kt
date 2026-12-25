package mobi.giza.compose.ui.view.model

import com.vitorpamplona.crypto.random.RandomInstance

import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import mobi.giza.compose.identity.IdentityWriter
import mobi.giza.compose.identity.NewProfile
import mobi.giza.compose.identity.NewProfileWriter
import mobi.giza.compose.identity.StoredIdentity
import mobi.giza.compose.identity.recoverycode.RecoveryCode
import mobi.giza.compose.identity.recoverycode.RecoveryCodeKeys

/**
 * A profile with a backup to write down: a fresh nine-block recovery code, written with its
 * 24 words and its key by [IdentityWriter.writeRecoveryCode]. What Landing makes, since
 * docs/recovery-code-v3.md, Phase 7; before that it was twelve random words, and nothing in
 * the app makes words from random bytes any more.
 */
fun SovereignWalletViewModel.recoveryCodeProfileWriter(): NewProfileWriter = NewProfileWriter {
    val code = RecoveryCode.generate()
    when (val result = writeRecoveryCode(code)) {
        is IdentityWriter.WriteRecoveryCodeResult.Written ->
            Result.success(NewProfile(StoredIdentity.nostrPublicKeyOf(RecoveryCodeKeys.words(code)), result.id))
        is IdentityWriter.WriteRecoveryCodeResult.AlreadyExists -> Result.failure(IllegalStateException("a fresh code collided with one already here"))
        is IdentityWriter.WriteRecoveryCodeResult.CannotLoadKeys -> Result.failure(IllegalStateException("the key files could not be read"))
    }
}

/** A profile that is a key: thirty-two random bytes, written the way a pasted nsec is. */
fun SovereignWalletViewModel.bareKeyProfileWriter(): NewProfileWriter = NewProfileWriter {
    val key = PrivateKey(RandomInstance.bytes(32))
    when (val result = writeNostrKey(key)) {
        is IdentityWriter.WriteNostrCredentialResult.Written -> Result.success(NewProfile(key.nostrPublicKeyHex(), result.id))
        is IdentityWriter.WriteNostrCredentialResult.AlreadyExists -> Result.failure(IllegalStateException("a fresh key collided with one already here"))
        is IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys -> Result.failure(IllegalStateException("the credentials could not be read"))
    }
}
