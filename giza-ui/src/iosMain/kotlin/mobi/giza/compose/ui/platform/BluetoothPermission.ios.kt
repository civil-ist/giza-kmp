package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** No runtime prompt from here: iOS asks the first time CoreBluetooth starts. */
@Composable
actual fun rememberBluetoothPermission(): BluetoothPermission = remember {
    object : BluetoothPermission {
        override fun request(then: (Boolean) -> Unit) = then(true)
    }
}
