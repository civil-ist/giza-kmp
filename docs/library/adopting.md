# Adopting the Giza library

How an app -- civil.ist, Curare, Mantra -- builds on giza-kmp instead of carrying its own copy
([giza-library.md](../giza-library.md), Phases 6-9). Written at `giza-library` Phase 6.

## Which route

| route | state | when |
|---|---|---|
| **Submodule and composite build** (D12) | works today | now: Phase 7 (civil.ist) and every host until publishing works |
| **Published artifacts**, `mobi.giza:giza-core` and `mobi.giza:giza-ui` | configured, not usable | after Phase 1 and a libtorrent-kmp release |

Publishing is configured in all three library modules: group `mobi.giza`, version `giza.version`
from `gradle.properties`, a repository from `-Pgiza.publish.url`. `publishToMavenLocal` works. But a
published `giza-core` asks its consumer for `fr.acinq.phoenix:library:1.0.0` and
`ac.cinema.libtorrent:libtorrent-kmp:0.1.0`, which exist only as composite builds inside giza-kmp. So
nobody can resolve it until Phase 1 removes the first and libtorrent-kmp is published. Where it is
published is the owners' choice (Q2).

## The submodule route

### 1. The build

```bash
git submodule add https://github.com/civil-ist/giza-kmp.git giza-kmp
```

```bash
git submodule update --init --recursive
```

In the host's `settings.gradle.kts`, the Magpie block giza-kmp's own settings has, unchanged: quartz,
marmot-kmp, mls-kmp and crypto-kmp resolve only through it. Copy `gradle/magpie.lock` from the
submodule, and update it whenever the submodule moves. Then the library, by substitution:

```kotlin
includeBuild("giza-kmp") {
    dependencySubstitution {
        substitute(module("mobi.giza:giza-core")).using(project(":giza-core"))
        substitute(module("mobi.giza:giza-ui")).using(project(":giza-ui"))
    }
}
```

The `lightning-kmp-app` and `libtorrent-kmp` composites come along with it. The first build compiles
libtorrent's natives, OpenSSL and Boost from source for every Android ABI, which takes a while.

The toolchain is the library's, not the host's: Kotlin, Compose Multiplatform and AGP at giza-kmp's
catalogue versions (2.5.0, 1.12.2, 9.5.1 at the time of writing), a Java 21 Gradle daemon, and quartz,
marmot, mls and crypto at the versions it pins `strictly`. A klib built by one Kotlin does not link
under an older one (constraint 5).

### 2. Who the app is

```kotlin
val CivilistHost = GizaHost(
    appName = "civil.ist",
    clientTag = "civil.ist",          // the standalone app's UserAgent.CLIENT_NAME
    keyPackageClientName = "civilist",
    remoteSignerClientName = "civil.ist",
    remoteSignerClientUrl = "https://civil.ist",
    // The directory the standalone app already used. Renaming it strands every install.
    desktopDataDirName = "civilist",
)
```

A host whose standalone releases respelled one of the library's internal on-disk names with its own
brand passes the old spellings as `legacyNames = HostLegacyNames(…)`, so an upgraded install keeps
honouring them: `desktopProfileLockFileNames` are locked beside `.giza-profile.lock` (pass
`host.legacyNames` to `DesktopProfileLock.acquire`), `walScrubMarkerOwners` and
`revokedLinkPreviewOwners` are read beside the library's `aux.db` markers, and
`androidBackgroundPreferences` carries the stay-connected choice over once. civil.ist 0.1.0's are
`.civilist-profile.lock`, `__civilist_wal_scrub__`, `__civilist_revoked_link_preview__` and
`civilist_background`. Giza's are empty, and so are those of a host that never respelled any.

`desktopDataDirName` is load-bearing. civil.ist's is `civilist`, Mantra's `mantra`, and Curare's
`curated`, which is also Bennu's: that clash is older than the library, and Curare's host keeps the name.

### 3. The launchers

Each platform builds one `GizaRuntime` per process, as `composeApp` does:

```kotlin
GizaRuntime.getOrCreate {
    GizaRuntime(
        gizaGlobal = GizaGlobal(platformContext),
        phoenixGlobal = phoenixGlobal,          // until Phase 1
        host = CivilistHost,
        presentation = ComposePresentationServices,
        extensions = GizaExtensions(/* the host's kinds, if any */),
    )
}
```

And it draws the screens:

```kotlin
GizaApp(navController, runtime, ui = GizaUiExtensions(colorSchemes = CivilistColorSchemes))
```

- **Android:** `PlatformContext(applicationContext, notificationIcon = R.drawable.ic_launcher_monochrome)`,
  built in the `Application`'s `onCreate`. The engine's receiver, foreground service, permissions and
  NIP-55 query merge in from giza-core's manifest. The host's manifest keeps the application and the
  activity, and **must keep backups off**: `android:allowBackup="false"` and data-extraction rules that
  exclude everything, because `aux.db` holds FROST shares and a copied share cannot be rotated away from
  (docs/frost-share-refresh.md, Phase 5).
- **Notification taps:** the activity hands its intent to `NotificationTaps.openedFrom(intent::getStringExtra)`
  in `onCreate` and `onNewIntent`, rather than reading the extras itself, so a room's tap and a
  reminder's both arrive (iOS's `notificationTapped` already does this).
- **iOS:** the host's framework exports `giza-core` and `giza-ui`, as `composeApp`'s does, because the
  Swift side calls `PlatformNotifier_iosKt`, `BackgroundSync_iosKt` and `NostrConnectDeepLinks_iosKt`.
  The background-task identifiers are the host's own, in its Info.plist and its Swift.
- **Desktop:** `PlatformContext(applicationDir = defaultAppDataDir(host.desktopDataDirName))`, with a
  `DesktopProfileLock` on it, as `mobi.giza.desktop.Main` does.

### 4. What the host adds

- **Kinds** go outside the library's bands ([kind-registry.md](../kind-registry.md)). `GizaExtensions`
  refuses one inside, except a retired wallet kind a host signs itself. A `HostKind` can carry a check
  the device runs before signing, an expiry class for wrapped events, the words a proposal of it is
  shown in (`describe`, in place of "Event of kind N"), and the room's line when the group's own
  signature on one arrives (`line`, a system line in the host's words; asked only for an event the
  group's key verifies), and whether the group says it publicly (`broadcast`: a member may send it
  from the broadcast screen, which sends nothing else it does not know is public, to relays the host
  names beside the group's own). Curare's curated lists use the last three.
- **Screens and items:** `GizaUiExtensions.destinations` adds the host's routes to the graph,
  `topLevelDestinations` adds items after Messages, Search and Profile, and `roomDetailRows` rows on a
  group's detail screen, under its posts (Curare's curated schemas and entries).
- **Profile rows:** `GizaUiExtensions.profileActions` adds rows to the active profile screen; a
  `HostProfileAction`'s `supportingText` is a line under its label: a `Flow<String?>` for the signed-in
  key, collected by the screen. One that throws shows the label alone and is logged.
- **Reminders:** `GizaExtensions(reminders = HostReminders)` declares daily notifications as a flow of
  `HostReminder`s -- a key (`[A-Za-z0-9._-]`, at most 64), the identity's key as 64 lowercase hex, a
  local time in whole minutes, a title and text from the host's strings, and a route key; anything else
  is refused when it is built. At most `HostReminders.MAX` (32) are scheduled, the first of a longer
  list. The runtime keeps each platform's schedule equal to the newest list: Android's inexact
  alarms on a channel of their own (`host_reminders`), restored after a reboot or a change of zone;
  iOS's repeating calendar triggers; the desktop's timers while it runs. A tap opens
  `GizaUiExtensions.notificationRoute(routeKey, key)` once that identity is the active one; a key it
  returns null for, or a route that throws, opens nothing. **The words are fixed text**,
  never what a person wrote: a reminder shows on a locked screen. `GizaApp` starts `runtime.reminders`;
  a host without the library's screens reads it itself.
- **Colours:** `GizaColorSchemes`, the six schemes and the brand pair. Spacing, type, shape and motion
  stay the library's (D14).
- **QR mark:** `GizaUiExtensions.qrLogo` is the mark in the middle of every QR code, a `HostQrLogo`
  (a painter, and the colour behind it, the brand pair's by default). Null draws codes with none.
  Left alone, a host's codes carry the library's mark.
- **A wallet of its own** reads the phrase of the profile it runs as through `runtime.seedAccess`
  (`SeedAccess.phraseOf(identity)`), never through a `SeedManager` of its own (D9): the words for a
  phrase profile, `None` for any other or for a seed the device no longer holds, and `Unreadable`
  when the store would not open, which is never to be taken for no phrase. Curare's Phoenix wallet
  is the first.
- **Data of its own** goes in the host's own database. The library's database takes no host tables
  (D4). `GizaExtensions(lifecycle = HostLifecycleHooks)` keeps it in step with a forgotten profile
  or a wipe. `HostDatabaseKeyFiles` gives the host the at-rest primitives `aux.db`'s key is kept with
  -- the key-directory lock, the platform key store's AEAD, durable writes, no-follow reads -- so a
  host DEK is protected the same way without a copy of the code. The host seals under the library's
  wrapping key (`HostDatabaseKeyFiles.HOST_WRAPPING_KEY`) and keeps its DEK apart by a file name and an
  AAD domain of its own; a key name of its own, or a file named like the library's, is refused.
  civil.ist's register of assets is the first to use it.

### 5. Checks the host runs

- Its own `m3-audit` over its own UI, at the library's budgets.
- A brand audit for its own name. The library names no app (`brand-audit.sh`'s second rule), so a
  sentence of the library's that reads wrong in the host is a library bug, reported upstream.
- The library's tests run in giza-kmp's CI. A change there that breaks a host should fail before the
  host bumps the submodule, which is the canary below.

### 6. Data

A host whose database is Giza's lineage -- civil.ist, forked at Giza's schema 65 -- opens its existing
`aux.db` through the library's own migrations. A host on Bennu's numbering (Curare at 25, Mantra at 26)
cannot: those numbers mean other tables. It imports once (D11), through
`mobi.giza.compose.database.importing`:

```kotlin
val ledger = LegacyImportLedger(database)
when (ledger.onLaunch()) {                          // opens and verifies the library database; throws if it fails
    NOT_IMPORTED -> if (oldFile.exists()) openLegacyReadOnly(oldFile.path).use { old ->
        log(database.importLegacy(old))             // all or nothing; what came across, what was dropped and why
    }
    READY_TO_RETIRE -> ledger.retire(oldFile.path)  // false if a file survived: tried again next launch
    IMPORTED, RETIRED -> Unit
}
```

- Nothing is taken on the host's word. The import's own transaction writes a `LegacyImportRecord`, so
  an import is recorded exactly when it committed. `onLaunch` opens the library database -- its key,
  the state epoch, every FROST session against the ledger -- before it reads that record, and a
  database that fails the check throws there, before anything is deleted.
- The old file may go only in a launch after the import's, once that check has passed. `retire`
  deletes the main file first and touches nothing else while it survives, since a `-wal` can hold
  rows the main file lacks; then the `-wal`, `-shm` and `-journal`. Each is gone only when its
  directory reads and does not name it, or that directory is itself proven gone: an error deleting
  or looking is never taken for absence. It is recorded retired only then. A path that would reach
  any of the library database's own files -- main, `-wal`, `-shm`, `-journal`, however spelled -- is
  refused before anything is deleted.
- An import goes only into an empty library database: a row in any table but the library's own
  bookkeeping refuses it (`LegacyImportRefusedException`), and the old file stays. So the host imports
  first, before anything else writes to the library database.
- The old file is opened read-only and never written. A failure rolls the whole import back, so the
  old database stays in charge; the host retries, or keeps its old build.
- Tables and columns are matched by name, which holds for a Bennu-family schema: Curare's v26 is
  column for column a subset of v74, and every one of its 45 tables is in the plan. What the library
  has no table or column for, rows whose parent never came, rows its constraints refuse, and rows
  with an enum name the library lacks (which Room could not read back) are dropped and counted in
  the `LegacyImportReport`. A host table is only ever counted, whatever it is named.
- Secrets (MLS state, key-package private keys, DKG randomness and shares) are sealed under the
  library's key as they are inserted. One already sealed under another database's key is dropped.
- Every FROST nonce is retired, and a signing session that had not finished comes in failed: if an
  import fails and the old build signs on, a retry must not bring the same nonces. The group
  proposes again. Finished sessions are authenticated into the ledger.
- A table the library adds that a host's database could carry needs a line in
  `LegacyImportPlan.Default`, or it is dropped as `NOT_IN_PLAN`.

## The canary (Phase 6)

Once a host builds on the library, giza-kmp's CI builds that host against each PR, so a change
that breaks a host fails before the host bumps. `host-canary-civilist` in `ci.yml` is civil.ist's:
it checks out civil.ist's `civilist` branch, puts this PR's checkout in its `giza-kmp/` (with the
nested submodules), copies `gradle/magpie.lock` and `gradle/libs.versions.toml` across as a bump
would, and runs

```bash
./gradlew :composeApp:compileDebugKotlinAndroid :composeApp:jvmTest
```

there, which includes civil.ist's test that a v65 `aux.db` migrates through this PR's migrations.
Until civil.ist's default branch has the `giza-kmp` submodule, the job finds nothing to build and
passes. Curare and Mantra get a job of the same shape when they adopt.

## The public surface

`giza-marmot-core`, `giza-core` and `giza-ui` dump their public API to `api/` (D13), and `check` runs
`checkKotlinAbi`. A change to what a host can call shows up as a diff of the dump; after an intended
one, `./gradlew :giza-core:updateKotlinAbi` (or the module changed). The dumps are large -- about
17,000 lines for `giza-core` -- because nothing has been made `internal` yet (`explicitApi()` is Phase
4's open item). They come from Linux, so they hold the JVM and Android surfaces; a mac build adds the
iOS klibs, and its first `updateKotlinAbi` adds them to the reference.
