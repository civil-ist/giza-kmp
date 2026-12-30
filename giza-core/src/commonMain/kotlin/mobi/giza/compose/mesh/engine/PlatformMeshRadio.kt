package mobi.giza.compose.mesh.engine

import mobi.giza.compose.PlatformContext

/**
 * This platform's Bluetooth radio for the mesh (docs/bluetooth-mesh.md, D9), or null where there is
 * none: the desktop, whose JVM has no BLE API, and every platform until its driver lands (Phases 5
 * and 6). Null means the app offers no nearby messaging, not that it fails; the settings section is
 * then absent. That is the absence of a driver, not a flag.
 */
expect fun platformMeshRadio(context: PlatformContext): MeshRadio?
