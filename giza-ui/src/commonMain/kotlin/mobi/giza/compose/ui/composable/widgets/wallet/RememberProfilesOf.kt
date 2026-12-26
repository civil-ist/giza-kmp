package mobi.giza.compose.ui.composable.widgets.wallet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.observeProfilesOf
import mobi.giza.compose.ui.view.state.StorageIntegrityFailure
import mobi.giza.compose.ui.view.state.classifyStorageIntegrityFailure

/**
 * The nostr profiles of [publicKeys], for a screen that has no view model to hold them
 * -- the startup screen, whose own state machine is the wallet's. The switcher gets the
 * same map from `ProfilesViewModel`; both draw `WalletsSelector`, and both lists should
 * look the same.
 */
@Composable
fun rememberProfilesOf(
    publicKeys: Collection<HexKey>,
    nostrRepository: NostrRepository,
    onStorageIntegrityError: ((StorageIntegrityFailure) -> Unit)? = null,
): State<Map<HexKey, Profile?>> {
    val keys = publicKeys.toSet()
    return produceState<Map<HexKey, Profile?>>(initialValue = emptyMap(), keys, nostrRepository) {
        try {
            nostrRepository.observeProfilesOf(keys).collect { value = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val failure = classifyStorageIntegrityFailure(e) ?: throw e
            if (onStorageIntegrityError != null) {
                onStorageIntegrityError(failure)
            } else {
                throw e
            }
        }
    }
}
