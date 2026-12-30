package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** No runtime prompt from here: the desktop has no mesh radio, so the screen is never shown. */
@Composable
actual fun rememberBluetoothPermission(): BluetoothPermission = remember {
    object : BluetoothPermission {
        override fun request(then: (Boolean) -> Unit) = then(true)
    }
}
