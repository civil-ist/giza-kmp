package mobi.giza.compose.ui.composable.widgets

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

@Composable
actual fun KeepOffScreenCaptures() {
    val activity = LocalContext.current.findActivity() ?: return
    DisposableEffect(activity) {
        SecureWindowCount.acquire(activity)
        onDispose { SecureWindowCount.release(activity) }
    }
}

/**
 * How many composables want the window secure. Counted, because two of them can overlap -- the
 * notes room leaving as another screen showing notes arrives -- and the first to leave must not
 * clear the flag from under the second.
 */
private object SecureWindowCount {
    private data class SecureWindowEntry(
        val count: Int,
        val hadSecureBefore: Boolean,
    )

    private val entries = mutableMapOf<Activity, SecureWindowEntry>()

    fun acquire(activity: Activity) {
        val current = entries[activity]
        if (current == null) {
            val alreadySecure = (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
            if (!alreadySecure) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            entries[activity] = SecureWindowEntry(count = 1, hadSecureBefore = alreadySecure)
        } else {
            entries[activity] = current.copy(count = current.count + 1)
        }
    }

    fun release(activity: Activity) {
        val current = entries[activity] ?: return
        val nextCount = current.count - 1
        if (nextCount <= 0) {
            entries.remove(activity)
            if (!current.hadSecureBefore) {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        } else {
            entries[activity] = current.copy(count = nextCount)
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
