package mobi.giza.compose.mesh.engine

import mobi.giza.compose.PlatformContext

/** No radio yet. The JVM has no BLE API; a desktop driver is listed under "Later". */
actual fun platformMeshRadio(context: PlatformContext): MeshRadio? = null
