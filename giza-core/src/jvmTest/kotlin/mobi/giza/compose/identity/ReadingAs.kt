package mobi.giza.compose.identity

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.XonlyPublicKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okio.Path.Companion.toPath

/**
 * An active identity of [publicKey], read-only, for a repository under test to read as.
 *
 * The signing and ceremony repositories read the active profile's rows, since a session is one row
 * per profile taking part (docs/two-profiles-in-one-group.md, D3), and read nothing with nobody
 * signed in. Its preferences live in a temporary directory removed when the JVM exits.
 */
fun readingAs(publicKey: HexKey): StateFlow<Identity?> {
    val directory = createTempDirectory("giza-reading-as").toFile().apply { deleteOnExit() }
    fun store(name: String) = PreferenceDataStoreFactory.createWithPath {
        directory.resolve(name).apply { deleteOnExit() }.path.toPath()
    }
    return MutableStateFlow(
        Identity.readOnly(
            id = XonlyPublicKey(ByteVector32(publicKey)).toWalletId(),
            nostrPublicKey = publicKey,
            userPrefs = UserPrefs(store("user.preferences_pb")),
            internalPrefs = InternalPrefs(store("internal.preferences_pb")),
        ),
    )
}
