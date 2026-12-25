package mobi.giza.compose.ui.platform

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import mobi.giza.compose.notifications.*

@Composable
actual fun rememberNotificationPermission(): NotificationPermission {
    val context = LocalContext.current
    fun granted(): Boolean = AndroidNotifier(context.applicationContext).canPost()

    var isGranted by remember { mutableStateOf(granted()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result ->
        isGranted = result && granted()
    }

    return remember(isGranted, launcher) {
        object : NotificationPermission {
            override val granted: Boolean = isGranted

            override fun request() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    isGranted = granted()
                }
            }
        }
    }
}
