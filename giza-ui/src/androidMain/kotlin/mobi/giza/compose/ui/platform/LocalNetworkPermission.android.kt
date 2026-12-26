package mobi.giza.compose.ui.platform

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

private const val ANDROID_17_API_LEVEL = 37

@Composable
actual fun rememberLocalNetworkPermission(): LocalNetworkPermission {
    val context = LocalContext.current
    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < ANDROID_17_API_LEVEL ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    var isGranted by remember { mutableStateOf(hasPermission()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result ->
        isGranted = result && hasPermission()
    }

    return remember(isGranted, launcher) {
        object : LocalNetworkPermission {
            override val granted: Boolean = isGranted

            override fun request() {
                if (Build.VERSION.SDK_INT >= ANDROID_17_API_LEVEL && !hasPermission()) {
                    launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                } else {
                    isGranted = hasPermission()
                }
            }
        }
    }
}
