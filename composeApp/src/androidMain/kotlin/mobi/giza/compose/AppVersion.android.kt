package mobi.giza.compose

import android.content.Context
import android.content.pm.PackageInfo
import androidx.core.content.pm.PackageInfoCompat

/**
 * The host app's version, from its own package (docs/giza-library.md, Phase 3). It used to be the
 * app's `BuildConfig`, which a library cannot see: the version that matters is the app's, not the
 * library's. [PlatformContext] hands over the context as it is built, before anything reads this.
 */
actual object AppVersion {
    @Volatile
    internal var context: Context? = null

    private val info: PackageInfo?
        get() = context?.let { it.packageManager.getPackageInfo(it.packageName, 0) }

    actual val versionName: String
        get() = info?.versionName.orEmpty()
    actual val versionCode: String
        get() = info?.let { PackageInfoCompat.getLongVersionCode(it).toString() }.orEmpty()
}
