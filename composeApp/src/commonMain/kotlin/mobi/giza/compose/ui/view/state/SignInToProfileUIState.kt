package mobi.giza.compose.ui.view.state

import fr.acinq.phoenix.data.WalletId
import mobi.giza.compose.identity.CredentialProblem
import mobi.giza.compose.identity.SignInCredential

/**
 * The sign-in screen's four states. Problems with the *input* are not one of them: those
 * stay on the field as supporting text while the prompt is still showing. [Error] is for
 * what happens after the user has confirmed -- the write failed, or the key was already
 * here -- where there is no field to put the message under.
 */
sealed interface SignInToProfileUIState {
    /** The field, waiting for a recovery phrase, nsec, npub, or bunker:// URI. */
    data object InputPrompt : SignInToProfileUIState

    /** Performing the NIP-46 connect + get_public_key handshake for a pasted bunker:// URI. */
    data object Connecting : SignInToProfileUIState

    /** Showing a nostrconnect:// QR code and URI while awaiting approval from Amber / another signer. */
    data class RemoteConnectQr(val uri: String, val relays: List<String>) : SignInToProfileUIState

    /**
     * What was recognised, and the npub it signs as, before anything is written. This is
     * the step that catches a paste of the wrong key; for a recovery phrase it is where
     * the user learns which profile the words open. The secret itself is never shown.
     */
    data class Confirm(val credential: SignInCredential) : SignInToProfileUIState

    /** Writing the secret and planting the account. */
    data object Committing : SignInToProfileUIState

    /**
     * @param alreadyHere for [CredentialProblem.AlreadyOnThisDevice], the id the key is
     *   listed under: "already on this device" is a sentence with an obvious next step,
     *   and from inside the app the screen offers it.
     */
    data class Error(val problem: CredentialProblem, val alreadyHere: WalletId? = null) : SignInToProfileUIState
}
