package mobi.giza.compose

/**
 * Who the app is, as the host that builds it says (docs/giza-library.md, D3).
 *
 * The engine and the screens are shared by Giza, civil.ist, Curare and Mantra, so neither may name
 * an app. Everything a person reads as the app's name, and every display-only string the app puts
 * on the wire about itself, comes from here instead. What is *not* here is as deliberate: the
 * derivation tags, the agent-bridge tags and the at-rest crypto domains are protocol, and are the
 * library's to keep byte-identical across every host (docs/giza-rebrand.md, docs/kind-registry.md).
 *
 * Passed to [GizaRuntime], and through it to what needs it; never read from a global.
 */
data class GizaHost(
    /** The app's name as a person reads it: in sentences, notifications and the window title. */
    val appName: String,
    /**
     * The NIP-89 `client` tag on what the app publishes, and the Marmot device group's client
     * name. Display only: nothing on any side reads it for logic.
     */
    val clientTag: String,
    /** The `client` of a Marmot KeyPackage (kind 30443), lower case by Marmot's convention. */
    val keyPackageClientName: String,
    /** What a NIP-46 signer shows when this app asks to pair with it. */
    val remoteSignerClientName: String,
    /** The URL a NIP-46 signer shows beside [remoteSignerClientName]. */
    val remoteSignerClientUrl: String,
    /**
     * The desktop data directory's name. Load-bearing: an install's database, Marmot state and
     * keystore live in it, and renaming it strands them (see `PlatformContext.jvm.kt`). A host
     * adopting the library keeps the name its standalone app used.
     */
    val desktopDataDirName: String,
    /**
     * Optional host-specific environment / Info.plist key naming extra comma-separated DM relays
     * to merge alongside the library's defaults.
     */
    val dmRelayEnvVar: String? = null,
    /**
     * Optional comma-separated extra DM relays supplied directly by the host (for example from an
     * Android `BuildConfig` field).
     */
    val dmRelayOverrides: String? = null,
    /**
     * The on-disk names the host's own earlier releases used where the library now uses its own,
     * so an upgraded install keeps honouring them. Empty for a host that never respelled any.
     */
    val legacyNames: HostLegacyNames = HostLegacyNames.NONE,
)
