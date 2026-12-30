# Giza as a library

A plan to turn giza-kmp from a standalone app into the library that Giza, civil.ist, Mantra and
Curare all build on. When a chat feature lands once, here — files over WebTorrent, a Marmot bump, a
FROST fix — every app gets it with a version bump. Today each app has to re-implement the commits.

Written against `a4bb0745` on 2026-12-25. Paths are under
`composeApp/src/commonMain/kotlin/mobi/giza/compose/` unless they say otherwise.

### Where the build stands

| phase | state |
|---|---|
| 0 | partly built. Baselines at `46806f18`: `:composeApp:jvmTest` 3,520 run, 0 failed, 4 skipped; `:giza-agent-bridge:test` 116 run, 0 failed, 9 skipped; `:giza-marmot-core:jvmTest` 72 run, 0 failed; `m3Audit`, `brandAudit` and `walletAudit` clean. The kind inventory is [kind-registry.md](./kind-registry.md). It found that Giza itself reuses 30330, and that Mantra's 30332 would be declined as a wallet proposal. **Not done:** the blob measurements and the interop matrix, which need real Curare and Mantra installs and a network; and Q1 and Q2, which are the owners' |
| 1 | **scoped, not built.** Measured after Phase 5: the classes Giza imports from `lightning-kmp-app` close over 194 files and 19,421 lines, because `PhoenixGlobal` builds Phoenix's app database and business layer, and they reach 109 lightning-kmp types (channels, payments, Electrum, `LocalKeyManager`). Vendoring them is not the job; rewriting the storage subset is. See [Phase 1 as measured](#phase-1-as-measured). It needs its own branch, and its last checks -- an Android install over a current build and an iOS build on a Mac -- cannot run where Phases 2-5 were built |
| 2 | built. `docs/scripts/layer-audit.sh` runs in `check` and CI at a budget of 0, and CLAUDE.md states the rule. The changes: types that repositories return move to `repository/model/`; the seed-storage expects move to `identity/`; `NotaryViewModel` and `SynchronizationViewModel` become `NotaryEngine` and `SynchronizationEngine` in `managers/`, no longer `ViewModel`s; the content parser moves to `text/content/`; the database models' composables become extensions under `ui/composable/widgets/rendering/` and come onto the spacing scale (a 3dp card inset is now 4dp); composables in engine packages move to `ui/platform/` and `ui/composable/notifications/`; the engine reaches its words and its picture decoder through a new `PresentationServices` that the launchers pass to `GizaRuntime`; and three Android casts to `GizaApplication` become `AndroidGlobalPrefs` and `GizaRuntime.current()`. `text/Sats.kt`, a wallet leftover used only by its own test, is gone. `jvmTest` 3,514 run, 0 failed, 4 skipped (the baseline less `SatsTest`'s 6); bridge 116, 0 failed; `m3Audit` numbers equal to Phase 0's. Android compiles. **The iOS actuals moved without an iOS build** |
| 3 | built. `GizaHost` carries the name, the `client` tags, the NIP-46 client metadata and the desktop data directory; `GizaRuntime` takes one, and Giza's is `mobi.giza.app.GizaAppHost`. `UserAgent`, `DatabaseMarmotRepository.CLIENT_NAME`, `RemoteSignerPool.CLIENT_METADATA` and `APP_DIR_NAME` are gone, and with them two repositories nothing constructed (`NostrNotaryRepository`, `NostrPublisherRepository`). The 39 catalogue sentences that said Giza take the name as an argument, from `appName()`, which `GizaApp` provides through `LocalGizaHost`. Refusals on the wire say "this device" instead of naming an app. `brand-audit.sh` fails on Giza in a library string or the catalogue. On Android the engine no longer names `MainActivity`, `R` or `BuildConfig`'s version: `PlatformContext` carries the host's notification icon, and the label, the launch intent and the version come from the host's package. `GizaHostJvmTest` pins each seam and Giza's own values. What did not need a seam, against the plan: notification channel ids, intent actions and WorkManager names are per-app on Android, and iOS's BGTask ids already live in the host's Swift. Found on the way: Curare's desktop directory is `curated`, the same as Bennu's, so its host has to keep that name, and the clash with Bennu predates this plan. `BackgroundSyncWorker` keeps its package, because WorkManager stores the class name. `jvmTest` 3,519 run, 0 failed, 4 skipped; bridge 116, 0 failed; Android compiles; all audits clean. One run hit an uncaught exception leaked into `InboxWireTest` from a test that deletes its `room-prep-post-join-cancel` directory under a live Room invalidation; it did not recur, and is older than this plan. **iOS actuals changed without an iOS build** |
| 4 | built, but for three items below. `giza-core` (the engine, 600 source files) and `giza-ui` (the screens, 400) are modules; `composeApp` keeps `GizaAppHost`, the launchers, the Android resources and manifest entries that are the app's, and the release configuration. Packages did not move. `Res` stays `mobi.giza.compose.resources`, now public, from `giza-ui`. Room's KSP and `schemas/` moved to `giza-core`, with the schema directory's name unchanged. What the split needed that the plan did not foresee: the desktop thumbnailer drew with Skia through Compose, so `giza-core` takes Skiko directly; the engine's Android components and permissions moved into `giza-core`'s own manifest, so a host gets them by merging; the DM-relay development knob is `giza-core`'s `BuildConfig`; a few `internal` declarations the screens use became public (the content parser, `SafeRemoteMediaHttpClient`, `DesktopProfileLock`); 27 smart casts across the module line became local values; tests of view models reach the engine's `…ForTest` hooks through Kotlin friend paths rather than by making them public; the fixtures both sides use live in `giza-core/src/testFixtures`; tests that read the source tree read every module through `SourceTree`, so a rule about the whole app cannot pass for code that moved out of view; `m3-audit.sh`'s colour exemptions stopped matching once a module path held a hyphen, and now grep from inside the UI folder. `jvmTest`: `giza-core` 2,753, `giza-ui` 753, `composeApp` 15, 0 failed (Phase 3's 3,519, plus 2 from splitting `FullTagTextJvmTest` out of the engine's bunker test); bridge 116; `m3Audit` numbers equal to Phase 0's; every audit clean; Android compiles, and a debug APK builds whose merged manifest carries the engine's receiver, service, permissions and NIP-55 query from `giza-core`. **Not done:** the `build-logic` convention plugin (the three modules repeat their KMP and Android setup); `explicitApi()` with a reviewed public surface; and moving the agent bridge onto `giza-core`. **The iOS framework now exports both modules without an iOS build** |
| 5 | built, but for chat lines. **Engine:** `KindRegistry` holds the library's bands as code, and `KindRegistryJvmTest` reads every kind constant in `giza-core`'s source and fails on one outside them; `GizaExtensions` takes a host's `HostKind`s, refusing one inside the bands unless it is a retired wallet kind; `UnclaimedProposalRefusal` replaces the wallet rule at the signing gate, so a host's check declines with its own reason and a host that claims a wallet kind signs it; `DisappearingMessages.classOf` takes a host kind's expiry; `GizaRuntime(extensions = …)` installs them. Each rule takes the extensions as a parameter, which is what its tests pass; `WalletDeclineJvmTest` drives a claimed kind and a host's check through the real arrival path. **Screens:** `GizaUiExtensions` carries the host's `GizaColorSchemes` (six schemes and the brand pair, which `GizaTheme` now takes), its own destinations, which `GizaNavHost` adds to the graph, and `HostTopLevelDestination`s, which the navigation suite draws after the library's three. `GizaUiExtensionsJvmTest` draws a host's primary and opens a host's top-level screen from the bar. **Not done:** `lines`, the chat rendering of a host kind, which needs the chat-message type pipeline opened and waits for Curare (Phase 8) to need it; `SeedAccess`, which belongs with Phase 1's storage; and an e2e run of a host kind signed 2-of-3 in the bridge harness. Found on the way: the kind registry first called 30350–30369 free, missing the retired Lightning band; Mantra's 17 kinds need a band of their own, and 30500–30599 is clear. `jvmTest`: `giza-core` 2,769, `giza-ui` 755, `composeApp` 15, 0 failed; audits clean, with the navigation floor at 3 against 2. A click on a navigation item cannot be driven in the desktop test harness (its `popUpTo … saveState` meets a lifecycle the harness has not started), so the host item's route is driven through the controller, as the library's own items' tests already were |
| 6 | built as far as it can go before Phase 1. `giza-marmot-core`, `giza-core` and `giza-ui` publish as `mobi.giza:*` at `giza.version` (0.1.0-SNAPSHOT), to a repository named by `-Pgiza.publish.url` and to Maven Local; `giza-marmot-core` was published locally as the check. Kotlin's ABI validation dumps each module's public surface to `api/`, and `checkKotlinAbi` runs in `check` and CI (D13). [library/adopting.md](./library/adopting.md) is the host checklist for the submodule route. **Blocked:** a published `giza-core` names `fr.acinq.phoenix:library:1.0.0` and `ac.cinema.libtorrent:libtorrent-kmp:0.1.0`, which exist only as composite builds, so nobody can resolve it until Phase 1 is done and libtorrent-kmp is published; and where it is published is Q2. The canary is the `host-canary-civilist` job in `ci.yml`: each PR builds civil.ist against its own checkout, and passes by skipping until civil.ist carries the `giza-kmp` submodule. The dumps hold about 17,000 lines for `giza-core`, because `explicitApi()` is still open |
| 7 | done in code in civil.ist's tree (civil-ist/civilist-kmp#13, green but for its quorum approval), on the seams of #171, #174 and #183 |
| 8 | **partly built.**<br>**8a:** everything is on `giza` (#172) except the invite screen's skip, which #172 counted as already in Giza and was not, and the test relay. Both are on `giza` too (#190), each test shown failing first. The test relay is a `wss://` name here, because Giza refuses cleartext to anything but loopback.<br>**8b:** nip30303 is gone from Curare (schema 25 → 26, ported from Bennu). Q4 is decided yes: Curare's round-1 and round-2 approval screens are gone, with Phases 1–4 of [automatic-key-ceremony.md](./automatic-key-ceremony.md) ported. Phases 5–7 (abandon, follow-through, a key state that signs itself) come with adoption. Group relay lists are in the library (civil-ist/giza-kmp#189).<br>**8c:** Kotlin 2.5.0, Compose 1.12.2 and AGP 9.5.1 are in Curare. AGP 9.5.1 needed Curare's `lightning-kmp-app` at the library's pin, which Q3 decided (a): 3ca351af descends from its e0d2b823 and only adds to the wallet library's API. The wallet library's own 173 tests pass there. quartz on the Magpie cohort was measured instead of ported: 156 import lines in 41 files break, all of them the `quartz.marmot` engine that adoption deletes.<br>**8d:** `GizaDatabase.importLegacy` and `LegacyImportLedger` are on `lib/legacy-import`. Curare's v26 is column for column a subset of v74, so the import matches by name. Secrets are sealed on insert, FROST nonces are retired, and unfinished sessions close. It is one transaction, so a failure leaves the old database in charge.<br>**Adoption is built, on a branch** (curated-kmp `claude/phase8-adopt-giza`): Curare's engine and its own screens are deleted, and its `composeApp` keeps the host, the curated lists, the Phoenix wallet and the one-time import. The lists needed three seams, each in its own commit on a stack over `giza`: `HostKind.describe` and `line`, `HostKind.broadcast`, and `GizaUiExtensions.roomDetailRows`. The fourth expected seam, proposing a host kind by paste, was not needed: the library signs any kind proposed from an editor, and the host's `check` declines on every device. The wallet reads its phrase through `SeedAccess`. Curare's `aux.db` and the library's share a name and a place, and in place the library's migrations fail on Curare's v26, so Curare moves its file aside before the runtime exists, then imports it.<br>**On `giza`:** the four library commits: `describe`, `line` and `broadcast` with #200 (e86c7adb), `roomDetailRows` with #201 (071f5950), `SeedAccess` with #202 (eff24930). Curare can pin a `giza` commit<br>**Checks:** see [Phase 8 checks](#phase-8-checks) |
| 9–10 | not started; each needs its host repository |

**Order as built.** Phase 1 runs after Phase 5, not first. It is the one phase with keystore
risk, and its last checks (an iOS build on a Mac, an Android install over a current build) cannot
run in the tree that does Phases 2–5. Nothing in Phases 2–5 needs it: the module split carries the
`lightning-kmp-app` composite into `giza-core` unchanged. Doing it after Phase 4 also means the
vendored storage lands in `giza-core` directly, rather than being moved twice. It must still be done
before Phase 7, because D9's duplicate-class problem appears only when a host links its own
`lightning-kmp-app`.

## Where the four apps stand

All four repositories share Bennu's root commit, `0652c6ad`. They are one codebase, forked three
times.

| | Giza | civil.ist | Curare | Mantra |
|---|---|---|---|---|
| repository | `giza.mobi/giza-kmp` | `civil.ist/civilist-kmp` | `databending/curated-kmp` | `exonumia.africa/mantra/mantra-kmp` |
| package | `mobi.giza.compose` | `ist.civil.compose` | `to.curare.compose` | `press.mantra.compose` |
| forked from | Bennu | Giza `c38186f6`, 2026-12-17 | Bennu `dddfa68b`, 2026-10-20 | Bennu `ba26c0b1`, 2026-09-09 |
| Giza commits it lacks | — | 306 | 1,162 | 1,280 |
| commits only it has | — | 10, all of them rebrand | 46 | 165 |
| Kotlin source | 335k lines | 254k | 142k | 130k |
| Room schema | 72 | 65, which is Giza's at the fork | 25, its own numbering | 26, its own numbering |
| quartz | 2.38.0 + marmot 3.8.0 + mls 1.7.0, via Magpie | 2.20.0, via Magpie | 1.15.2 from Maven Central, with the engine still inside it | 1.14.0 from Maven Central, with the engine still inside it |
| Kotlin / Compose MP | 2.5.0 / 1.12.2 | the same as Giza | 2.4.10 / 1.11.1 | 2.4.10 / 1.11.1 |
| wallet | none ([giza-wallet-removal.md](./giza-wallet-removal.md)) | none | one personal Phoenix wallet per seed | one personal Phoenix wallet per seed |
| what only it has | WebTorrent media, confederations, group inboxes, stored secrets, share refresh and repair, device groups, Hermes | its brand | curated lists (kinds 31888–31890, about 8.2k lines), group relay lists, a room-type choice, DKG round approval screens, the round-robin fixes F1–F8 | NIP-30303 documents: artifacts, chapters, dialects and translations (16 tables, about 25 screens). Two local profiles in one group. Subgroups with several parents |

### What following the others costs today

- **civil.ist** is a pure rebrand of Giza. It changed nothing about how the app works and still
  touched 1,412 files: `docs/scripts/civilist-rename.sh` renamed about 11.3k package references,
  1,581 `Res` imports and 19 classes. Carrying a Giza commit across needs a cherry-pick with
  `-X find-renames=30%` followed by the rename script. None has been carried yet, and the fork is
  already 306 commits behind.
- **Curare** writes its fixes up as contracts rather than commits.
  `docs/frost-round-robin-porting.md` takes 530 lines to describe how to port F1–F8 to Bennu and
  Mantra by hand, because the histories have drifted too far for a cherry-pick to apply. Giza
  lacks them too. For example, F1's signer-set check is missing from `isAwaitingApproval` in
  `FrostSigningManager.kt`, and F8's nullable `LocalBroadcastNostrEventRequest.nostrEvent` is still
  non-null.
- **Mantra** pulls from Curare with `docs/scripts/curated-replay.py`. Its `ceremony-creation.md`
  says Bennu's commits no longer replay at all: Bennu has quartz 1.15.2, Marmot v2 and FROST resend,
  and Mantra has none of them.

Each app pays for every shared fix, and the three Bennu-derived ones pay more with each month.

## What it becomes

```
giza-kmp
├── giza-marmot-core   exists: the governance and verification rules, quartz/marmot/mls/crypto as api
├── giza-core          new: the headless engine. Database, identity storage, relays, sync, the
│                      managers, MLS, DKG/FROST, media and WebTorrent, notification dispatch,
│                      GizaEngine. No Compose UI.
├── giza-ui            new: screens, view models, the navigation graph, the theme system, strings
├── giza-agent-bridge  exists: moves onto giza-core
└── composeApp         becomes the Giza app: launchers, colour schemes, icons, the app's name, release config

civilist-kmp, curated-kmp, mantra-kmp
└── composeApp         host: launchers, brand, and only the features that are theirs
                       (curated lists, NIP-30303 documents, a Phoenix wallet)
```

Two new modules, `giza-core` and `giza-ui`. CLAUDE.md allows a new module only when an external
consumer requires one, and three now do. The split follows the one line a consumer needs: the
engine without the screens. The agent bridge already proves that line is needed, because it wants
the engine without the screens, and today it keeps its own MLS, FROST and history stores beside
`giza-marmot-core` because there is no engine module to take them from. No module is cut per feature. A host that doesn't want confederations
leaves out their screens, and the engine still answers their protocol (D6).

## Constraints

### 1. One network, and the wire does not move

All four apps talk to each other's members. A library version must decide everything a mixed group
decides in the same way as the app it replaces. Concretely:

- The derivation tags (`mantra/shared-key/tweak/v1`, `mantra/chilldkg/host-key/v1`,
  `mantra/stored-secret/id/v1`) stay byte-identical. So do `MARMOT_ADMIN_GROUP_PATH`, the MLS
  exporter label and the kind numbers.
- `ForkCompatibilityTest` and `RecoveryCodeKeysTest` move into `giza-core` with their pins
  unchanged.

### 2. A seed opens the same profile it opened before

People already have Curare, Mantra and civil.ist installs. Adopting the library has to open those
installs:

- the same `seed.dat`, `nostr-credentials.dat` and keystore aliases;
- the same Room file, migrated;
- the MLS group state already stored, still working.

A profile that has to be restored loses its Marmot leaves. A share that cannot be read loses a
group its signer. Either one is a failure of this plan, not something to accept as a cost.

### 3. Room has one database per `@Database`

A Room database lists its entities at compile time. A library database therefore cannot grow a
host's tables. A host that needs tables for itself, such as Mantra's 16 `Mantra*` tables, keeps
its own database beside the library's (D4).

### 4. Compose resources do not merge

Unlike aapt, compose-resources gives the library its own `Res` and has no overlay. A host cannot
override one of the library's strings by redefining it. Anything a host must word differently has
to come in as a parameter: its name, its client tag, its relays.

### 5. Kotlin/Native klibs pin the toolchain

A klib built by Kotlin 2.5.0 against Compose MP 1.12.2 is not something a 2.4.10 / 1.11.1 build
can link. Hosts move in lockstep with the library's Kotlin and Compose versions. Curare and Mantra
are a minor version behind on both.

### 6. Giza is GPL-3.0

`LICENSE` is GPL-3.0. An app that links a GPL-3.0 library is a combined work under the GPL.
Curare and Mantra have no `LICENSE` file. The owners have to decide this before Phase 7, not
during it (Q1).

## Decisions

| # | decision | why |
|---|---|---|
| D1 | **The library lives in giza-kmp**, and the Giza app stays in it as its first consumer and reference host | the history, the 59 design notes, the audits and CI are here. A library with an app beside it in CI is tested the way it is used |
| D2 | **Packages do not move.** Files move between modules under their current `mobi.giza.compose…` packages. The exception is a type on the wrong side of the engine/screen line, such as a `ui.view.state` type that a repository returns. It moves to a package on the side it belongs to, because a `ui` package inside `giza-core` would defeat the layer audit. `Res` stays pinned at `mobi.giza.compose.resources` in `giza-ui`, and the app gets its own | a move and a rename in one commit cannot be reviewed. It would break every open branch and the Room schema directory, which is named after `mobi.giza.compose.database.GizaDatabase`. If a rename is wanted, it gets a separate plan |
| D3 | **No app's name in library code.** The host supplies its identity in a `GizaHost`: name, client tag, user agent, NIP-46 client name and URL, default relays, desktop data directory, notification channel names, background-task ids. Protocol and at-rest constants belong to the library and are never configurable: the derivation tags, `giza-approval*` and `giza-notice`, `giza-db-*` and `giza-aead-v1:`, the keystore aliases | civil.ist's Phase 4 is the list. It names the 34 strings and the display constants that differ between two brands of one app. It also names the constants it marked `// brand-exempt:`, because changing those breaks interop or at-rest data |
| D4 | **The library owns one Room database. Hosts never add entities to it.** A host keeps its own data in its own database and refers to library rows by id (event id, room id, profile key) | constraint 3. It also means a library migration never has to know about a host's schema |
| D5 | **Extension is by registration, not by fork.** A host registers handlers when it builds the engine. Anything it doesn't register falls to the library's default | the three hosts' own features are all the same shape: kinds the group signs, lines in the chat, screens |
| D6 | **The engine is whole in every host.** Protocol handling (confederations, inboxes, refusals, receipts, disappearing messages) is always on. A host decides only which screens it shows | a host without a confederation handler would drop rounds silently, which [WalletRefusal](#d7-the-refusal-policy) exists to prevent. It also follows the rule against feature flags: the choice is which composables a host calls, not a build flag |
| D7 | **The refusal policy generalises.** `WalletRefusal` becomes the library's answer to *any* proposal no registered handler claims. A host that claims a kind, as a wallet-carrying host may, takes it off that path | Giza must decline a wallet's proposal out loud. Curare and Mantra may want to sign one. The same engine has to do both |
| D8 | **Kinds come from a registry with reserved bands.** The library declares the bands it uses. A test fails when a host registers a kind inside one, or when two handlers claim one kind | Mantra's `ProjectEvent` is 30330, which is Giza's (and Curare's) FROST `DECLINE`. Its 30310–30312 already collide with DKG inside Mantra itself |
| D9 | **Identity storage is the library's.** The wallet-removal Phase 7b vendoring is finished as a rewrite under a library package, `mobi.giza.compose.identity.storage`, not under `fr.acinq.phoenix`. The file formats stay byte-identical. A host's wallet reads the seed through a library `SeedAccess` | a host that still links `lightning-kmp-app` for its Phoenix wallet would otherwise get two copies of `fr.acinq.phoenix.managers.SeedManager`, a duplicate-class failure. Two `SeedManager`s would also be two opinions about what one phrase means |
| D10 | **Upstream first.** Every app-only fix to shared code lands in giza-kmp as an ordinary PR *before* that app adopts the library. The port is judged against Giza's code, not merged from the other tree | otherwise adoption would remove the fix. Curare's F1–F8 and Mantra's profile and subgroup work are fixes Giza lacks today, whatever this plan does |
| D11 | **An adopting app imports its old database once. It does not migrate in place.** Curare's v25 and Mantra's v26 are separate numbering lines over the same names. No `Migration(25, …)` in the library can mean both | see Phase 8. civil.ist is the exception: its v65 *is* Giza's v65, so ordinary Room migrations carry it |
| D12 | **Composite build first, published artifacts second.** Hosts first take the library as a git submodule through `includeBuild`, as Giza takes `libtorrent-kmp` today. Once the API holds still across one adoption, it is published, with versions | a submodule lets the pilot change the library and the host in one sitting. Publishing spares hosts the native build: OpenSSL, Boost and libtorrent from source, and secp256k1 |
| D13 | **The public API is explicit and checked.** `explicitApi()` in `giza-core` and `giza-ui`, with a klib ABI dump committed and checked in `check` | three consumers make an accidental break expensive. The dump turns one into a reviewed diff |
| D14 | **The M3 rules belong to the library.** `m3-audit` runs on `giza-ui` with today's budgets. A host gets `MaterialTheme.spacing`, `extendedColors`, `breakpoint` and `motionScheme` from `GizaTheme`, and supplies only its six colour schemes. `ColorSchemeContrastTest` is published as a test fixture each host runs on its own schemes | civil.ist re-seeded the primary from `#2563EB` in six schemes, and nothing else in the theme changed. The tokens are shared and the colours are the brand |

### D7: the refusal policy

```kotlin
val engine = GizaEngine.build(platformContext, host) {
    claim(CuratedKinds.SUGGESTION, CuratedSuggestionHandler(hostDb))   // Curare signs these
    lines(CuratedLineRenderer)                                          // and draws them in the chat
}
// A kind no host claims, a wallet's for instance, is declined through UnclaimedProposalRefusal,
// with the reason the host's name fills in: "%1$s doesn't sign for wallets".
```

## The extension surface

The three hosts' own features are all one shape: the group signs some events, the chat shows them,
and a few screens edit them. So the surface is small, and each part has a host that needs it.

| seam | in the library | who needs it first |
|---|---|---|
| `GizaHost` | identity strings, storage names, relays, notification channels, background-task ids (D3) | civil.ist |
| `GizaEngine.build { … }` | replaces `GizaRuntime.getOrCreate`. One per process, as now ([notifications-and-background-sync.md](./notifications-and-background-sync.md), D4) | all |
| `claim(kind, handler)` | a host takes inbound events of a kind it owns, and proposals for it (D7, D8) | Curare: 31888–31890. Mantra: NIP-30303 |
| `GroupSignable` | a host asks its group to FROST-sign an event it built. `FrostSigningManager.proposeSigning` / `proposeSigningBatch` already do this for the library's own kinds | Curare: schemas, entries and relay lists. Mantra: documents |
| `lines(renderer)` | a chat line for an event a host owns, so it never shows as `unsupported` | Curare, Mantra |
| `NavGraphBuilder.gizaGraph(nav, host)` | the library's destinations, plus host destinations added beside them | all |
| `topLevelDestinations` | the navigation bar's items, the library's three by default | Mantra: projects. Curare: lists |
| `SeedAccess` | read-only access to a profile's seed, for a host wallet (D9) | Curare, Mantra |
| `GizaTheme(schemes = …)` | six colour schemes from the host. Everything else comes from the library (D14) | all |
| `GizaUiExtensions.qrLogo` | the mark in the middle of the app's QR codes (`HostQrLogo`), or none | civil.ist: its braces |

Nothing on this list is speculative. A seam that no host is waiting for waits until one is.

## Phases

Phases 1–6 change only giza-kmp, and run one after another. The upstream ports (the "a" step of
Phases 8 and 9) and the hosts' toolchain bumps can start as soon as Phase 0 is done, in parallel.
Sizes are relative: S is days, M is a week or two, L is several weeks.

### Phase 0 — baselines, decisions and the interop matrix · S

- Record the baselines: `jvmTest`, `:giza-agent-bridge:test`, `m3Audit`, `brand-audit` and
  `wallet-audit` counts in all four repositories.
- Answer Q1 (licence) and Q2 (where artifacts are published).
- Write down the kinds all four apps send in `docs/kind-registry.md`, with each collision found.
- **Measure what an old MLS group state does under mls-kmp 1.7.0.** Giza's quartz swap already
  measured a 1.15.2 blob six ways ([quartz-mls-marmot-update.md](./quartz-mls-marmot-update.md),
  Phase 4). Take that further: one real Curare blob (1.15.2) and one real Mantra blob (1.14.0),
  each opened, advanced one epoch and sent from. The answer decides whether Phase 9 imports a
  group or makes its owner rejoin.
- **Interop matrix.** For a group with a Giza-head member and a member on Curare's and Mantra's
  current builds, run a send, a commit, a DKG and a FROST signing. Every cell that fails is a
  reason those apps cannot keep running old builds alongside library builds, and so a forced
  upgrade.

*Done when:* the matrix and the two blob results are in this note, and Q1 and Q2 are answered.

### Phase 1 — off `lightning-kmp-app` · M

This is wallet-removal Phase 7b, under D9. `PhoenixGlobal`, `SeedManager`, `UserPrefs`,
`JvmKeyStore` and their friends are still 353 `fr.acinq.phoenix` imports, across 107 files. What they do moves into
`identity/storage/`:

- the keystore expects and their three actuals;
- the credentials and seed files;
- DataStore preferences, without the wallet keys;
- `AtomicFileWrite`.

The bitcoin-kmp `threshold` fork comes in as its own composite, with bitcoin-kmp's own
`secp256k1-kmp-jni-android` substitution.

- **Formats are pinned before the move.** Golden-file tests cover a `seed.dat`, a
  `nostr-credentials.dat` and a `*.preferences_pb` written by today's code. The move passes only
  if it reads all three unchanged.
- **Checks:** `./gradlew check`; an Android install over a current build where every profile
  opens; a desktop build opening a current data directory; **an iOS build on a Mac**, because the
  keychain code moves.

*Done when:* `grep -r 'fr.acinq.phoenix\|fr.acinq.lightning'` finds nothing, and the
`lightning-kmp-app` submodule is gone.

### Phase 1 as measured

What Giza uses, of all that: the seed file (`SeedManager`: read, write, `getDatadir`; `EncryptedSeed`
V2 single and multiple), the Nostr credentials and keys files, the recovery codes file, the keystore
expects with their three actuals (`KeystoreHelper`, `JvmKeyStore`, `KeyChainHelper`/`CCCipher`),
`DataStoreManager`'s preference paths, `GlobalPrefs` for the wallet list and its metadata, and eight
preference keys of `UserPrefs` (the seed-backup and seed-loss flags, the PIN and biometric lock and its
delay, and two wallet keys that should simply go). `PhoenixGlobal` is used only for its `ctx`.

The rewrite, in order, each step its own commit:

1. **Golden files first**, while `lightning-kmp-app` is still on the classpath: a `seed.dat` (single and
   multiple), a `nostr-credentials.dat`, a `recovery-codes.dat` and each `*.preferences_pb`, written by
   today's code under a fixed key, committed as test resources, with the profile id (`WalletId`) each
   seed names. `PhraseKeys` already derives that id with bitcoin-kmp alone and `ForkCompatibilityTest`
   pins it, so nothing of `LocalKeyManager` needs to come across.
2. **The storage package**, `mobi.giza.compose.identity.storage`: the formats re-implemented, not
   copied -- `EncryptedSeed` without Phoenix's `PinManager` migration, `SeedManager` deriving the id
   through `PhraseKeys`, the preference files with only the keys above, the keystore actuals moved
   verbatim (package changed, nothing else, because a keychain detail is where a mistake loses data).
   The golden files must read back unchanged, and files the new code writes must read in the old.
3. **The switch**: `PhoenixGlobal` gives way to Giza's own `PlatformContext`, the imports move, and the
   bitcoin-kmp `threshold` fork becomes its own composite build.
4. **Off the composite**: `lightning-kmp-app` leaves `settings.gradle.kts`, `.gitmodules` and the
   catalogue; `wallet-audit.sh` gains `fr.acinq.phoenix` as a forbidden import.

The checks stay as the plan has them: `./gradlew check`; an Android install over a current build
where every profile opens; a desktop build opening a current data directory; an iOS build on a Mac.

### Phase 2 — the engine stops reaching into the screens · M

This happens inside `composeApp`, with no new module. The layering has to hold before a module
boundary is drawn over it:

- 16 files outside `ui/` import from `ui/`, among them `GizaRuntime`, `DatabaseChatRepository`,
  `AdminGovernance`, `DefaultIdentity` and five `database/model/intermdiate` classes.
- 18 files outside `ui/` import Compose or `Res`, among them the notification texts and
  `nostr/media/ImageHints.kt`.
- `GizaRuntime` holds `NotaryViewModel` and `SynchronizationViewModel`, the two engines that are
  view models only by name. They become `NotaryEngine` and `SynchronizationEngine` in `managers/`.
- Notification text reaches the engine as resolved strings, through `NotificationResources`, and
  never as `Res` lookups.
- A new `docs/scripts/layer-audit.sh --check` in `check` fails when a non-UI package imports
  `ui`, `androidx.compose` or `mobi.giza.compose.resources`. Budget 0.

*Done when:* the layer audit passes, and `jvmTest` and `m3Audit` match Phase 0.

### Phase 3 — the host seams, still in one module · M

- Add `GizaHost` (D3), and pass Giza's own values from the launchers. Replace each hardcoded
  brand constant with it:
  - `UserAgent.APP_NAME` / `CLIENT_NAME`;
  - `DatabaseMarmotRepository.CLIENT_NAME`;
  - `RemoteSignerSession`'s client name and URL;
  - `APP_DIR_NAME` in `PlatformContext.jvm.kt`;
  - the notification channel and action prefixes;
  - the WorkManager unique names;
  - iOS's BGTask ids, through a Kotlin entry point that `iOSApp.swift` calls;
  - default relays.
- The 34 strings that name the app take it as `%1$s`. civil.ist's Phase 4 lists which they are.
- `brand-audit.sh` inverts for library code: no app name in a library string or display
  constant. The protocol constants stay, marked `// brand-exempt:` the way civil.ist marked them.
  `GizaHost` itself is allowed to name Giza.
- Replace `GizaRuntime.getOrCreate` with `GizaEngine.build(platformContext, host) { … }`. It still
  creates one engine per process and is still created by whatever owns the process.

*Done when:* changing `GizaHost` alone makes a debug build call itself something else, end to end:
the window title, the notifications, the `client` tag and the data directory. That is the civil.ist
rebrand done as configuration, and it is the test of this phase.

### Phase 4 — the module split · L

- **`giza-core`** gets `database/`, `repository/`, `identity/`, `network/`, `nostr/`,
  `managers/`, `bunker/`, `cryptography/`, `security/`, `hermes/`, `exceptions/`,
  `notifications/` (dispatch, not the permission composables) and `text/`, with their tests and
  the platform actuals. Room's KSP and `schemas/` move with it, and the directory keeps its name.
  The libtorrent composite becomes `giza-core`'s dependency.
- **`giza-ui`** gets `ui/`, `composeResources/` and the composable actuals: the scanner, the
  permissions, the theme's `dynamicColorScheme`, the scrollbar.
- **`composeApp`** keeps:
  - `MainActivity` and `GizaApplication`, `MainViewController`, `Main.kt`;
  - Giza's `GizaHost` and colour schemes;
  - its icons;
  - `applicationId`, signing, packaging and `desktop {}`.
- **`giza-agent-bridge`** depends on `giza-core`. Its `Bridge*Store` duplicates are retired where
  the core's stores fit, and kept where a daemon needs something different. Each one kept says
  why.
- Shared Gradle configuration moves into a `build-logic` included build: the targets, the iOS
  gate, the `-Xdisable-phases` LTO workaround, the secp256k1 unit-test swap and the JVM 21
  options. Three modules repeat it today. Four would be too many.
- D13: `explicitApi()` and the ABI dump. A first pass marks `internal` what no host needs, and the
  dump is reviewed as the library's first public API.

*Done when:* `composeApp` holds no code but the app's own, and all of these match Phase 0:
`:giza-core:jvmTest`, `:giza-ui:jvmTest`, `:giza-agent-bridge:test` and the audits.

### Phase 5 — the extension surface · M

Build the seams in [the table above](#the-extension-surface): `claim`, `GroupSignable`, `lines`,
`gizaGraph`, `topLevelDestinations`, `SeedAccess` and `GizaTheme(schemes)`. Also:

- `WalletRefusal` becomes `UnclaimedProposalRefusal` (D7). `RetiredKinds` stays, and is now the
  default list of kinds that are declined unless a host claims them.
- The kind registry (D8): the library's bands are declared in `giza-core`, and `KindRegistryTest`
  checks every handler a test host registers against them.
- `DisappearingMessages.classOf` takes a host kind's class at registration. A host kind that is
  sent in a wrap without one fails `DisappearingMessagesTest`'s rule the way a library kind does.
- A test host in `giza-ui`'s tests registers one kind, one line, one destination and one
  top-level item. Each seam is then proven by something that calls it.

*Done when:* the test host's kind is signed by a 2-of-3 group in the agent bridge's e2e harness,
renders as a line, and an unclaimed kind is declined with the host's name in the reason.

### Phase 6 — distribution · M

- Publishing: `maven-publish` for both modules and `giza-marmot-core`. That means the Android aar,
  the JVM jar and the iOS klibs. The klibs need a mac runner. libtorrent's natives are published
  too, so a host no longer builds them.
- Versions follow semver. quartz, marmot, mls and crypto stay `strictly` in the published metadata,
  so a host cannot move them by accident ([quartz-mls-marmot-update.md](./quartz-mls-marmot-update.md),
  D3). The Kotlin and Compose versions are published as a floor in the adoption guide
  (constraint 5).
- Hosts need the same Magpie block in their `settings.gradle.kts` to resolve the vitorpamplona
  groups. The adoption guide gives the block, and `gradle/magpie.lock` travels with each release.
- `docs/library/adopting.md` is the host checklist: `GizaHost`, the Magpie block, the launchers,
  the colour schemes, the host database, the CLAUDE.md a host copies.
- **Canary CI.** Each giza-kmp PR builds every adopted host against the PR's snapshot. A change
  that breaks a host fails here, not in the host's next bump.

*Done when:* a clean checkout of an empty KMP app resolves the published artifacts and opens the
chat list.

### Phase 7 — civil.ist adopts · M

civil.ist goes first because it costs least. It is a rename of Giza at schema 65, with no feature
of its own.

1. Pin the library in a submodule, as D12 says.
2. Delete everything in `composeApp` that the library now owns. That is all of it except
   `CivilistApplication` and the launchers, `CivilistHost`, the six blue schemes, the icons and
   the release configuration.
3. `CivilistHost` carries what civil.ist's Phases 2 and 4 changed: the desktop dir `civilist`, the
   client tag, the NIP-46 client URL `https://civil.ist`, and the notification and BGTask ids.
4. The database: civil.ist's `aux.db` at v65 is Giza's v65, so the library's Room migrations
   65 → 72+ apply as they are. The Room class name changes from `CivilistDatabase` back to the
   library's. Room does not read the class name, and the file name and the at-rest key aliases
   (`giza_db_*`) never changed.
5. civil.ist gains everything since `c38186f6`: WebTorrent media, marmot 3.8 and the rest.
6. `civilist-rename.sh` and the civilist-only copy of every audit are deleted. `brand-audit` in
   civil.ist now checks only its own code.

**Checks:** an Android install over civil.ist 0.1.0 where every profile opens and every group still
sends; the same on desktop over a `civilist` data directory; a civil.ist and a Giza member in one
group exchanging a file over WebTorrent.

*Done when:* civil.ist's `composeApp` is a few thousand lines, down from 254k, and the checks pass.

### Phase 8 — Curare adopts · L

**8a. Upstream (D10).** Port into giza-kmp, in `frost-round-robin-porting.md`'s order and as its
contracts describe:

- F8, F3, F1, F2 and F4;
- the four small fixes (relay-list notice, `nameIfUnnamed`, the chronicle that doesn't ask a NIP-17
  room for history, the broadcast-queue read);
- F6 and F7, if they still apply on desktop;
- F5 and resync with `GroupBackfill`;
- the test relay.

Each port lands with its tests. The tests go first and are shown failing. These are fixes Giza
needs regardless, so 8a can start right after Phase 0.

**8b. Decide what each Curare feature becomes:**

| feature | goes to | why |
|---|---|---|
| curated lists (31888–31890), 8.2k lines | stays in Curare, as a host feature on `claim`, `GroupSignable`, `lines` and host destinations | it is Curare's product |
| group relay lists | the library (**ported**, see D1 of [group-nostr-profile-and-posts.md](./group-nostr-profile-and-posts.md)) | any group with a key can sign its own relay lists. It fits beside [group-nostr-profile-and-posts.md](./group-nostr-profile-and-posts.md) |
| room type, convenient or robust | dropped, under [remove-convenient-groups.md](./remove-convenient-groups.md) | the library can still join, read and leave a convenient room. It will not make one |
| DKG round approval screens | dropped, under [automatic-key-ceremony.md](./automatic-key-ceremony.md) | joining is the only approval. Curare's owners agreed (Q4, decided 2026-12-27) |
| `nip30303` | deleted before adoption | it is dead code, and Curare's own `ceremony-creation.md` F13 already deletes it |
| the personal Phoenix wallet | stays in Curare, reading its seed through `SeedAccess` | D9. Curare's `lightning-kmp-app` is the library's pin (Q3, decided (a) 2026-12-27) |

**8c. Toolchain.** Move to Kotlin 2.5.0, Compose MP 1.12.2 and AGP 9.5.1, and move quartz 1.15.2
onto the Magpie cohort. Each is its own commit, before adoption.

**8d. The import (D11).** The app keeps its last database file for one release, and no Room class
for it: `openLegacyReadOnly` opens the file read-only, and on first launch `GizaDatabase.importLegacy`
reads it into the library's database, in this order:

1. profiles;
2. rooms, with their MLS state, taken through Phase 0's measured path;
3. memberships;
4. DKG sessions, shares and group key states;
5. FROST sessions;
6. signed events;
7. nostr events;
8. relays and settings.

What has no counterpart is dropped and counted. A resync from the relays (8a) refills history. The
import's transaction records itself, and the old file is deleted only by a later launch that has
opened and verified the library database (`LegacyImportLedger`), and recorded gone only once it is. An import that fails midway leaves the old database in charge, so the app either retries
or runs the old build.

**Checks:** an install over Curare's current build with a 2-of-3 and a 4-of-7 group; each group
still signs, and every list entry is still there; a mixed group of Curare-library, Curare-old and
Giza members, in each of Phase 0's matrix cells.

### Phase 8 checks

Curare's side, in full, is curated-kmp's `docs/giza-library-adoption.md`.

| check | state |
|---|---|
| 8a ports each land with a test that failed first | passed: `SkipInviteForNowJvmTest`, and `TestRelayJvmTest` against stubs. #172's own tests are on `giza` |
| an import carries profiles, rooms with MLS state, memberships, DKG, FROST, signed events, nostr events, relays | passed in `LegacyImportJvmTest`, read back through the library's DAOs and after a cold reopen of a file-backed database |
| what has no counterpart is dropped and counted | passed in `LegacyImportJvmTest`: a missing table, a missing column, a table outside the plan, orphans, a duplicate key and a missing required value, an enum name the library lacks, an oddly named host table, and secrets sealed under another key |
| secrets arrive sealed | passed in `LegacyImportJvmTest`: text (MLS state, DKG randomness and shares) and blobs (a sender ratchet, a device group's state, its keys lowercased), each opened through the library's DAOs |
| a failure midway leaves the old database in charge | passed: an injected failure leaves the library empty, and a retry succeeds. The source is opened read-only |
| the old file goes only after the import committed and a later launch opened and verified the library database | passed in `LegacyImportLedgerJvmTest`, on real files, and in Curare's `CurareLegacyImportJvmTest`, end to end on a v26 file built from Curare's exported schema: the first launch imports, the same process again does nothing, a later one retires |
| an import never merges into a library database in use | passed in `LegacyImportJvmTest`, and in Curare: a refused import keeps the old file |
| Curare's file never reaches the library's migrations | passed in `CurareLegacyImportJvmTest`: in place they fail on `payloadEventId`; moved aside, the library makes a fresh `aux.db`; a move cut short is finished, and two claimants to one name stop it |
| the curated lists through the library's own paths | passed in Curare's `CuratedListsJvmTest` (the room's line, the proposal's words, the relays, with real signatures) and the library's `HostKindLinesJvmTest`, `BroadcastGroupSignedEventViewModelJvmTest` and `GroupSignedWorkRowsJvmTest` |
| the wallet's phrase comes through the library | passed in `SeedAccessJvmTest` and Curare's `CurareWalletJvmTest`; the node itself is a fake there |
| Curare's own tests after each step | passed, 0 failed: 1,383 after nip30303, Kotlin 2.5.0 and Compose 1.12.2; on the library, 3 after the move, 153 after the lists, 158 after the wallet, 164 after the import, and 174 with Curare's colour-contrast test back, against the stack at 2608ba81, before #200's review fixes. Android compiles |
| the library on the seam stack | passed at 91976f1c, the tree #202 merged from (as eff24930, onto a `giza` that had moved on): `giza-core` 3,256 run (4 skipped), `giza-ui` 860, `composeApp` 15, 0 failed; `checkKotlinAbi`, the Android compiles, and the m3, layer, brand, wallet, magpie-lock and marmot-kmp-imports audits |
| an install over Curare 0.1.5 with a 2-of-3 and a 4-of-7 group, each still signing, every list entry still there, the wallet starting | **needs a device** |
| how long the one-time import holds the first launch on a real Curare database | **needs a device**: on Android it runs in `Application.onCreate` |
| a mixed group of Curare-library, Curare-old and Giza members, in each of Phase 0's matrix cells | **needs devices and the network**. Phase 0's matrix is not measured either |
| a real Curare MLS blob (quartz 1.15.2) opens, advances an epoch and sends under mls-kmp 1.7.0 after import | **needs a real Curare install** (Phase 0). The import keeps the blob byte for byte, sealed |
| iOS | **needs a Mac**: `openLegacyReadOnly`, and Curare's iOS launcher, move aside and wallet, are unbuilt on iOS |

### Phase 9 — Mantra adopts · L

Mantra is the furthest out. It is on quartz 1.14.0, keeps MLS state per membership, has a kind
collision, and has 165 commits of its own.

**9a. Upstream (D10).** Each of Mantra's shared-layer changes gets a decision, recorded in this
note. Porting is not the default:

| Mantra change | proposal |
|---|---|
| two local profiles in one group, membership as a row (schema 23, 25), refusing a welcome another profile holds | **port.** [multiple-profiles.md](./multiple-profiles.md) names this collision and calls keying a room by `(id, userPublicKey)` the real fix. Mantra built it. It is the largest port in the plan, a migration of every table that references a room, and it gets its own plan |
| subgroups with several parents, adoption, `subgroupFor` | port the several-parents model, and keep `subgroupFor` as Mantra's own tag through `claim`. **Lineage ported** (`lib/subgroup-lineage`, schema 76): a key state writes and reads every parent as paired, repeated `parent_group`/`birth_certificate` tags sorted by parent id, so an older build still reads a true first pair; `GroupKeyStateParent` holds them, `GroupKeyStateDao.replace` rewrites them with the state, and a rotation (`generationTemplate`) re-signs every pair instead of dropping all but one. `MIGRATION_75_76` copies each row's one parent and drops the two columns and `ChatRoom.parentChatRoomId`; a legacy import carries a pre-76 host's pair across. Adoption, acceptance and disavowal are the next slice |
| FROST proposal size, one transcript line per wave | compare with Giza's current code, and port what is still missing |
| DKG ritual rows per profile (schema 22) | very likely covered by Giza's multiple-profiles work. Confirm it |
| iOS Darwin engine, Room constructor without reflection | Giza has both |

**9a as decided** (2026-12-29, against `origin/giza` 9562ba1a at schema 74 and Mantra `mantra` 314eed6d):

| Mantra change | Giza today | decision | why |
|---|---|---|---|
| two local profiles in one group (Mantra's v24 → 26) | one `ChatRoom` row per group, so a Welcome for a room another profile holds is ignored without a word (`NostrDao`'s welcome branch) | **port, by its own plan: [two-profiles-in-one-group.md](./two-profiles-in-one-group.md)**, agreed 2026-12-29. Mantra did not re-key the room. It split a `ChatRoomMembership` row out of it, and Giza does the same. Slice 0, a loud refusal until then, now | 21 of the 28 tables with a foreign key to a room carry no owner, and most of them hold the group's work, so they need none. Mantra's import lands on the split as it is |
| DKG ritual rows per profile (Mantra's "schema 22", `3c8489ad`) | **not covered**: `DkgSession`'s key is the wire id alone, and `ChillDkgRitualManager` hands a second local participant the first one's row, host key, randomness and share | **port, as slice 1 of that plan**, widened: `FrostSigningSession`, `ShareRefreshSession`, `ShareRepairSession` and `InboxKeyCeremony` have the same flaw, which Mantra did not fix | the plan expected Giza's multiple-profiles work to cover it. It does not. That work made several profiles possible, not two in one session |
| subgroups with several parents, adoption | one parent, read from the first `parent_group` tag. Rotation (`generationTemplate`) rebuilds the key state from that one parent, so a Giza member rotating a two-parent child drops the other parents on every Mantra device | **port** the lineage (paired repeated tags on the key state, a `GroupKeyStateParent` table) as its own PR with a schema step; adoption, acceptance and disavowal after it | the rotation drop is data loss in a mixed group, so it lands before Mantra adopts. Old builds read the first pair, which is why Mantra wrote pairs |
| — (found on the way) | a group's certificate naming itself as its own subgroup is filed and listed, a gap Mantra also had and fixed | **ported**: `lib/subgroup-self-parent`, refused in `SubgroupBirthCertificateEvent.certifies`, which every reader goes through | a guard with no schema |
| `subgroupFor` | none | **stays Mantra's**, through a generic origin `(kind, id)` the library carries on a ritual and its birth certificate, without reading it. Not `claim` | `claim` is per kind, but `subgroupFor` is a tag on the library's own kinds (30329 and the ritual proposal), and it needs to be kept between the two steps |
| FROST proposal size (`dbc79406`) | a count cap (64), no byte cap | **ported**: `lib/frost-proposal-bytes`. Proposing is capped at the chronicle page's 48 KiB, measured as it travels (escaped); arrival at 64 KiB, the Marmot decoder's own bound | Mantra's 64 KiB raw is over the bound an MDK peer holds a payload to, which is why the chronicle went to 48. Arrival stays at the decoder's bound so that an older build's proposal that decoded is not refused, splitting the group |
| one transcript line per wave (`226653d2`) | one line per signed event, so a batch of posts files N identical lines | **ported**: `lib/frost-wave-lines`. A kind that repeats in a batch files no line of its own, and the session's completion line speaks for it | a library batch of one kind already shows it, and so will any host's |
| iOS Darwin engine (`e6c3c8a2`) | in `giza-core` since Curare's `b9140c6a`, and media goes through Darwin too | nothing to port | |
| Room constructor without reflection (`73b2c8ae`) | `@ConstructedBy(GizaDatabaseConstructor)` since `987df2c8` | nothing to port | |

**9c needs more seams than Curare's lists did**, and they come before Mantra adopts, each as its own
small library PR on the #200–#203 stack. Curare's lists are a projection of what the group signed,
read through `ChatRepository.groupSignedEvents`. Mantra's documents also have:

| need | why Curare did without it | proposed seam |
|---|---|---|
| member submissions: a member's unsigned `SubmissionEvent` with its payload, in the room for the group to take up | Curare's members only propose, through FROST | **built**, `lib/host-received`: `HostKind.received(event, room, sender)`, asked for a member's own event of a claimed kind, never the group's signature |
| a chronicle of the documents for a member who joins late | Curare has none | **built**, `lib/host-chronicle-kinds`: `GizaExtensions.chronicle`, host kinds in apply order, carried by `ChronicleKinds` |
| rows written as a signed document arrives, in `MantraDatabase` (D4) | Curare reads its rows straight off `GroupSignedEvent` | none, if Mantra projects its 16 tables from `groupSignedEvents` and the submissions; a change notice per room (`ChatRepository.observeGroupSignedEvents`) if reading on demand proves too slow |
| `subgroupFor` | — | the generic origin above |

**Mantra's integration branch.** `claude/giza-kmp-integration-plan-9ddbe1` in Mantra (its
`docs/giza-to-mantra.md`) replayed 479 of Giza's commits into Mantra, Phases 0–16, at its schema 52,
keeping the documents and the membership rows. It is neither merged nor released. What it settles here:

- 9c starts from its document code, which already speaks the engine's API, rather than from `mantra`'s;
- two profiles in one group: its `MembershipMlsGroupStateStore`, and the sender ratchet keyed
  `(chatRoomId, userPublicKey)` with a two-profile test, are slices 2–3 done once on Giza's engine;
- 9e: its fixture of a version-2 blob, which passes here too (below).

Its D1 (2026-12-22) put Mantra's project kinds at 30404–30406. That is inside the library's band
30370–30439, which no host can claim, so 9b's mapping stands: 30530–30532. 30404–30406 never left
development devices.

**9b. Kinds (D8).** NIP-30303 moves out of the library's bands, because 30330 is FROST's `DECLINE`
and 30310–30312 are DKG's, to a band of its own: 30500–30599 is clear of all four apps (docs/kind-registry.md). Mantra reads both the old and the new numbers for one release, and tells
an old event apart by its tags (`artifactId` against `dkg_session`), as its `ceremony-creation.md`
already plans. It writes only the new numbers. This is a protocol change to Mantra's own network,
and it can ship before adoption. It should, so that old clients have time to upgrade.

**9c. Mantra's documents become a host feature.** This covers NIP-30303's events and tags, the 16
tables in a `MantraDatabase` of Mantra's own (D4), the scaffolding managers, `text/` chunking and
the dialect catalogue. All of it goes through `claim`, `GroupSignable`, `lines` and host
destinations. `files/FilePicker` gives way to the library's filekit.

**9d. Toolchain**, as 8c, from quartz 1.14.0.

**9e. The import**, as 8d. Mantra's MLS state lives per `ChatRoomMembership`, so it lands in 9a's
model directly. If Phase 0 found that a 1.14.0 blob cannot be opened, the import keeps the room and
its history and marks the group for rejoin: a fresh KeyPackage and a re-invite by an admin. The
people affected are told before they update, not after.

**9f.** The personal Phoenix wallet works as in Curare.

**Checks:** as Phase 8. Add a Mantra project signed by a group before the update, which is still
readable after it, and a translation proposed after it, which signs under the new kind.

### Phase 9 checks

| check | state |
|---|---|
| each 9a row has a decision and a reason | passed: the table above |
| the multiple-profiles port has its own plan | written and agreed 2026-12-29: [two-profiles-in-one-group.md](./two-profiles-in-one-group.md), the split, with slice 0 now |
| each confirmed small port lands with a test that failed first | passed: `lib/frost-proposal-bytes` (two tests failed with the checks taken out; a control passed), `lib/frost-wave-lines` (3 lines where 0 were expected), `lib/subgroup-self-parent` (a self-certificate was filed) |
| the library after each port | passed on each branch: `giza-core` 3,116–3,119 run (4 skipped), `giza-ui` 835, `composeApp` 15, 0 failed; `checkKotlinAbi`, Android compiles, layer, brand and wallet audits |
| 9d: Kotlin 2.5.0, Compose MP 1.12.2, AGP 9.5.1 in Mantra, one commit each | passed on Mantra `claude/phase9-adopt-giza`: `jvmTest` 1,298 run, 0 failed after each (the baseline at 314eed6d is 1,298); Android compiles; m3-audit within budget; `lightning-kmp-app` at the library's 3ca351af, its library's 173 tests passing |
| 9d: quartz onto the Magpie cohort | measured, not ported, as in Curare: quartz 2.38.0 breaks 111 `quartz.marmot` import lines in 35 files, which adoption deletes; about 25 lines of event classes that moved artifacts (NIP-17 relay lists, NIP-59 seals, zaps, long-form, NIP-51, NIP-28); and three utilities now in crypto-kmp |
| 9b: the mapping | agreed 2026-12-29 (every kind up by 200, to 30500–30512 and 30530–30532) and committed on Mantra `claude/phase9b-kind-band` (96f598a2, Mantra's `docs/nip30303-kind-band.md`): 1,308 tests, 0 failed |
| 9c's library seams | built on a stack over #200–#203: `lib/host-chronicle-kinds`, `lib/host-received`. At its tip `giza-core` 3,137 run (4 skipped), `giza-ui` 841, `composeApp` 15, 0 failed; `checkKotlinAbi`, Android compiles, m3Audit, layer, brand and wallet audits. The generic subgroup origin is not built |
| 9e: a Mantra MLS state (quartz 1.14.0, version 2) under the library's mls-kmp 1.7.0 | passed in `MlsGroupStateCompatibilityTest` (`lib/mantra-v2-blob`), from Mantra's own fixture: it decodes, restores under `MarmotGroupPolicy` and re-saves, so the import keeps every group and marks none for rejoin. A real install's history **needs a device** |
| Mantra builds on the library | passed on Mantra `claude/phase9-adopt-giza`: giza-kmp pinned at 25292c56 (the seam stack); Mantra's engine and screens deleted; `MantraHost` keeps every on-wire and on-disk name. JVM and Android compile; `m3Audit` and `librarySyncAudit` pass |
| 9c: the documents as a host feature | passed: a `MantraDatabase` of Mantra's own (15 tables, `mantra-documents.db`, no foreign key to the library); the engine's apply arms reached through `HostKind.line` and `received`; 16 current and 10 old kinds claimed outside the library's bands, in chronicle order; then the helpers, the dialect catalogue and the fifteen screens as host destinations, with projects in the bar and filekit for uploads. `DocumentsJvmTest` drives `ChatMessage.applyInnerEvent` with Mantra's extensions (10 tests, all failing on the library alone). Mantra's `jvmTest` 293 run, 0 failed. The subgroup-origin UI waits on the generic origin seam. A chapter's limit is now the chronicle page (48 KiB, where Mantra had 64), so a forty-paragraph chapter fits 16 KiB |
| 9e: the import | passed in `MantraLegacyImportJvmTest` (7) on a v26 file from Mantra's schema with a real quartz 1.14.0 blob. Mantra's v26 is reshaped on a copy first: its `ChatRoomMembership` folded back onto `ChatRoom` (a second local profile's counted, not imported, until two-profiles slice 2), `isUserMessage` from `senderIdentity`, one parent of several, and an MLS state that will not open cleared so the group is rejoined with its history. The documents go to `MantraDatabase`. A real install **needs a device** |
| 9f: the wallet | passed in `MantraWalletJvmTest` (5): `MantraWallet` follows the active profile through `SeedAccess`, as Curare's |
| a Mantra project signed before the update is still readable after it | passed in `ProjectApplyJvmTest` on `claude/phase9b-kind-band` (a project signed under 30330 is still a project); **needs devices** across the update |
| a translation proposed after the update signs under the new kind | **needs devices**; the builders write only the new numbers (`DocumentKindsTest`) |
| everything Phase 8's checks needed a device or a Mac for | **needs a device**, as there |

### Phase 10 — steady state

- **Library first.** A fix to shared behaviour lands in giza-kmp. A host takes it by bumping the
  version. A host never patches library code in its own tree. A host that can't wait builds
  against a branch through the submodule and goes back to a release when the fix ships.
- **Releases.** A minor version is cut whenever a feature or fix lands, a patch for a fix to a
  release. Every release has a CHANGELOG entry saying what a host must do. A public API is
  removed only after one minor release under `@Deprecated`.
- **Schema.** The library's schema numbering is the only one. A host never ships a library
  migration, and the library never sees a host's schema.
- **Audits.**

  | where | runs |
  |---|---|
  | the library | m3, layer, brand (inverted), wallet, kind registry |
  | each host | m3 on its own UI; brand for its own name; the kind registry against its own handlers |
  | Curare and Mantra | `wallet-audit` does not run, because their wallets are host code. It still runs on the library, which they cannot change |

- **Bennu.** Following Bennu ([giza-rebrand.md](./giza-rebrand.md), Phase 9) now feeds all four
  apps at once. Cherry-pick into giza-kmp, re-run `giza-rename.sh`, release.

## Order

```
Phase 0 ─► 1 ─► 2 ─► 3 ─► 4 ─► 5 ─► 6 ─► 7 civil.ist ─► 8 Curare ─► 9 Mantra ─► 10
   │                                         ▲               ▲             ▲
   ├─► 8a Curare's fixes ported into giza-kmp ┘ (any time)    │             │
   ├─► 9a Mantra's changes ported (multi-profile has its own plan) ─────────┘
   ├─► 8c, 9d toolchain bumps in Curare and Mantra ───────────┘
   └─► 9b Mantra renumbers NIP-30303 and ships it ──────────────────────────┘
```

civil.ist could adopt from a submodule right after Phase 5, ahead of publishing. That turns Phase 6
into something learned from a real host rather than guessed.

## What this does not do

- It does not rename the library's packages (D2), and it does not merge the four repositories.
- It does not make an app's protocol differ from the library's. A host adds kinds. It never
  changes how a library kind is decided.
- It does not move a host's wallet into the library. Giza keeps no wallet, and neither does the
  library.
- It does not add feature flags. Hosts choose screens, not behaviour (D6).

## Risks and open questions

- **Q1, licence.** Under GPL-3.0, Curare and Mantra become GPL-3.0 combined works. This also bears
  on iOS App Store distribution. The options: accept it, or relicense the library, for which
  everyone who holds copyright in the Bennu history would have to agree. Owners decide in Phase 0.
- **Q2, where artifacts are published.** The options are a Maven repository (GitHub Packages under
  civil-ist, or self-hosted on code.sigidli.com), or Nostr and Blossom through Magpie the way
  vitorpamplona publishes. Magpie would need a releases key of the library's own, but the hosts
  already trust that resolver. Recommended: a Maven repository first, the simplest for three known
  consumers, and Magpie later if outside consumers appear.
- **Q3, one bitcoin-kmp.** The library, and the `lightning-kmp-app` of Curare and Mantra (pinned at
  `e0d2b823`; Giza's was `3ca351af`), must resolve one bitcoin-kmp `threshold` fork and one
  secp256k1-kmp with ChillDKG. A host's composite substitution can override the library's.
  `SeedAccess`'s tests should run in the host canary for exactly this reason.
  **Decided for Curare (2026-12-27): (a).** Curare's Phoenix wallet builds against the library's
  `lightning-kmp-app` (3ca351af, which descends from Curare's e0d2b823), so one bitcoin-kmp and one
  secp256k1-kmp resolve and Phase 1 does not have to come first. It is also what lets Curare take
  AGP 9.5.1, since its old pin applied 9.4.0.
- **Q4, product choices Curare and Mantra inherit.** Automatic key ceremonies, robust-only groups
  and refusing unclaimed proposals are Giza's choices. Under D6 they become every host's. Their
  owners should agree to each before 8b and 9a, not discover them after updating.
  **Decided for Curare (2026-12-27): yes.** Its DKG round-approval screens go, under
  [automatic-key-ceremony.md](./automatic-key-ceremony.md), and joining is the only approval.

- **Old MLS state.** Phase 0 settles it. If a 1.14.0 blob does not open, Mantra's people rejoin
  their groups, which is the cost constraint 2 exists to avoid. It has to be said to them
  beforehand.
- **Mixed versions during a rollout.** Curare and Mantra peers on old builds will share groups
  with library builds for weeks. Every failing cell in Phase 0's matrix is a forced update for that
  app.
- **API churn while three hosts adopt.** D13's dump makes every break visible. A submodule
  (D12) keeps a break cheap until publishing.
- **The Mac.** Phases 1, 3 and 4 change iOS actuals, and each needs an iOS build on a Mac before it
  is done. The rebrand and the wallet removal both left iOS unbuilt. This plan cannot.
- **Phase 4's size.** It moves about 1,500 files at once. It goes in by itself, with no behaviour
  change, after Phase 2's audit makes it mechanical. Every open branch should merge or rebase just
  before it lands.
