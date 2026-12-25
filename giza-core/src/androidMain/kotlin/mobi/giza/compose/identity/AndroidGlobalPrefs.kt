package mobi.giza.compose.identity

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import fr.acinq.phoenix.utils.preferences.GlobalPrefs

/**
 * This datastore persists preferences across node ids. The name, `globalprefs`, is the file every
 * install already has, and must not change.
 */
val Context.globalPrefs: DataStore<Preferences> by preferencesDataStore(name = "globalprefs")

/**
 * The one `GlobalPrefs` of the process, on Android.
 *
 * It used to live on `GizaApplication`, which the engine reached by casting the application
 * context. A library cannot know its host's `Application` class (docs/giza-library.md, Phase 2),
 * so the engine asks this instead. DataStore refuses a second instance over the same file, so
 * there is exactly one, built on first use.
 */
object AndroidGlobalPrefs {
    @Volatile
    private var instance: GlobalPrefs? = null

    fun of(context: Context): GlobalPrefs =
        instance ?: synchronized(this) {
            instance ?: GlobalPrefs(context.applicationContext.globalPrefs).also { instance = it }
        }
}
