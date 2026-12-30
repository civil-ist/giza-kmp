package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable

/** Asking the platform for Bluetooth, for nearby messaging (docs/bluetooth-mesh.md, D11). */
interface BluetoothPermission {
    /** Asks where the platform asks at runtime; [then] hears whether it was granted. */
    fun request(then: (Boolean) -> Unit)
}

@Composable
expect fun rememberBluetoothPermission(): BluetoothPermission
