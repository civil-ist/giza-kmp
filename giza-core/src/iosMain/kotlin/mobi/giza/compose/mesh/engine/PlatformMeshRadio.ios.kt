package mobi.giza.compose.mesh.engine

import mobi.giza.compose.PlatformContext

/** No radio yet. The CoreBluetooth driver is Phase 6. */
actual fun platformMeshRadio(context: PlatformContext): MeshRadio? = null
