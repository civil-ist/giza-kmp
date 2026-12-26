package mobi.giza.compose

import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes

actual class PlatformContext(
    val applicationContext: Context,
    /**
     * The host's status-bar icon, for the notifications the engine posts: a monochrome drawable
     * from the host app's own resources (docs/giza-library.md, Phase 3). The engine has no `R`
     * of the host's to read it from.
     */
    @param:DrawableRes @get:DrawableRes val notificationIcon: Int,
) {
    init {
        AppVersion.context = applicationContext.applicationContext
    }

    /** The host's name as its launcher shows it: the title of the engine's notifications. */
    val appLabel: String
        get() = applicationContext.applicationInfo.loadLabel(applicationContext.packageManager).toString()

    /**
     * An intent that opens the host app where it starts, for a notification to carry. The engine
     * cannot name the host's activity, so it asks the package manager for the launcher's.
     */
    fun launchIntent(): Intent =
        applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(applicationContext.packageName)
}
