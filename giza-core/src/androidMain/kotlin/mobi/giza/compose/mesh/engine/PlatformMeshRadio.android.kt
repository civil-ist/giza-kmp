package mobi.giza.compose.mesh.engine

import android.content.pm.PackageManager
import mobi.giza.compose.PlatformContext

/** bitchat's GATT profile over Android's Bluetooth stack; null on a device with no BLE. */
actual fun platformMeshRadio(context: PlatformContext): MeshRadio? {
    val app = context.applicationContext
    if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return null
    return AndroidMeshRadio(app)
}
