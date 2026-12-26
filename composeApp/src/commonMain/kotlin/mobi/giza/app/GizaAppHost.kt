package mobi.giza.app

import mobi.giza.compose.GizaHost

/**
 * Giza's own identity, for the launchers to hand the runtime (docs/giza-library.md, Phase 3).
 *
 * This is app code, not library code: the one place in `commonMain` allowed to name Giza. Every
 * value here was a constant somewhere in the engine before Phase 3 and is unchanged, so nothing
 * on the wire or on disk moves.
 */
val GizaAppHost = GizaHost(
    appName = "Giza",
    clientTag = "Giza",
    keyPackageClientName = "giza",
    remoteSignerClientName = "Giza",
    remoteSignerClientUrl = "https://giza.mobi",
    // docs/giza-rebrand.md, Phase 2: must differ from Bennu's `curated`, and must never change.
    desktopDataDirName = "giza",
)
