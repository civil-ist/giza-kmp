# Multi-client end-to-end harness

`giza-agent-bridge/src/test/kotlin/mobi/giza/bridge/e2e/` drives several **real**
`BridgeProfileEngine` instances against one relay, with durable state on disk. It is the
headless half of the real-device strategy: the same product runtime that runs on a phone,
minus the UI, so protocol and convergence bugs reproduce deterministically and in parallel
before any hardware is involved.

## Running

### In-memory (default, hermetic)

```bash
./gradlew :giza-agent-bridge:test --tests 'mobi.giza.bridge.e2e.*' \
  -x :lightning-kmp-app:lightning-kmp:bitcoin-kmp:secp256k1-kmp:native:buildSecp256k1LinuxArm64 \
  -x :lightning-kmp-app:lightning-kmp:bitcoin-kmp:secp256k1-kmp:jni:jvm:linux:copyJniArm64
```

The two exclusions skip the aarch64 native build, which a JVM-only run does not need and a
cross-compiler-less host cannot build.

### Against a disposable real relay

Get a wok 0.7.x binary (the relay runbook's `deploy/fetch-wok.sh` does this), then:

```bash
GIZA_E2E_WOK_BIN=/path/to/wok ./gradlew :giza-agent-bridge:test \
  --tests 'mobi.giza.bridge.e2e.LiveRelayScenariosTest' -x ...same exclusions...
```

`DisposableWokRelay` starts wok on an ephemeral loopback port with a temp LMDB directory,
open writes and no auth, and tears it down afterwards. No allowlist, no load on production.

### Against an existing relay

```bash
GIZA_E2E_RELAY=wss://relay.twentyone.ist ./gradlew :giza-agent-bridge:test \
  --tests 'mobi.giza.bridge.e2e.LiveRelayScenariosTest' -x ...same exclusions...
```

Only use this with the allowlisted identity pool below, and keep the volume low -- this is the
production/dogfood relay, not a load-test target.

## Identity pool and allowlisting

Random keys per live JVM run would mean a new npub every time, and a real relay must allowlist each
one before it may write. `TestIdentityPool` derives a fixed set from a constant seed instead,
so the npubs never change and are allowlisted once. **Test-only keys -- never use them for
anything holding value.** They are deterministically reproducible, so anyone can impersonate them.

The JVM scenario harness (in-memory and live) uses this pool. The mobile MLS facades described
below generate random identities and do not currently connect to a relay.

| # | hex pubkey | npub |
|---|---|---|
| 0 | `34dddf218eb9162975c132ae0315b899e7dc56a0c76d376e5f8e2a1a81dca2cf` | `npub1xnwa7gvwhytzjawpx2hqx9dcn8nac44qcaknwmjl3c4p4qwu5t8s56pqx7` |
| 1 | `21d219ac4a00dc78be58466909efbc03aa75a068de0a87c4b02dc9966755e14d` | `npub1y8fpntz2qrw830jcge5snmauqw48tgrgmc9g039s9hyeve64u9xsxkr84x` |
| 2 | `668c1645ddff4afaea47f92709bafc7870bfea14e32863fbb0040ce40b16cc8f` | `npub1v6xpv3wala9046j8lynsnwhu0pctl6s5uv5x87asqsxwgzckej8smf65nz` |
| 3 | `4c22004a590b643e14a06d195412e21273e6541a9e9e4cd1d4b35fd42cf5b061` | `npub1fs3qqjjepdjru99qd5v4gyhzzfe7v4q6n60ye5w5kd0agt84kpssw02xrg` |
| 4 | `de3a24b35ac42cb9a6141f0eea130fffd802ddde40333d994a539013e173d913` | `npub1mcazfv66csktnfs5ru8w5yc0llvq9hw7gqenmx222wgp8ctnmyfsw5e39t` |
| 5 | `29520f8f6798fb57c10e9bd3a44337c3db55682e79d875797bfe846c29ac2e1d` | `npub199fqlrm8nra40sgwn0f6gsehc0d426pw08v827tml6zxc2dv9cwsgxx4f4` |
| human (1000) | `e802b443a746ecb925cea2d522fd08bd8346ec71e5d4f3ab394b3569204e8637` | `npub1aqptgsa8gmktjfww5t2j9lgghkp5dmr3uh2082eefv6kjgzwscmshd6fcu` |

To allowlist on `relay.twentyone.ist` (owner approval required, hot-reload, no restart):

1. Add the hex keys to Tier-1 `allowed_pubkeys` in `~/Documents/relay.twentyone.ist/deploy/write-policy.json`.
2. Run `test_wok_write_policy.py`, then install to `/etc/wok/write-policy.json` per the relay runbook.

Reads of `kind:4/1059` are restricted to the involved pubkey, so a client reading its own
DMs must NIP-42 AUTH as itself -- the production transport already does.

## Pieces

- **`RelayBus`** -- the in-memory relay fabric. Routes each published event to every matching
  subscription and owns the fault knobs: `duplicateCopies`, `dropWhen`, and
  `partition`/`heal` (deliveries queue while cut off, then replay in arrival order).
- **`ClientTransport`** -- one client's connection to the bus. Delivery is asynchronous and
  ordered per client, so a handler never re-enters the publishing engine under its mutex.
- **`DisposableWokRelay`** -- a real wok relay on an ephemeral port, torn down on close.
- **`TestIdentityPool`** -- the fixed test identities above.
- **`TestClient`** -- a `BridgeProfileEngine` plus its inbox, active key package, and
  `restart()` (stop, release the state lock, reopen the same directory).
- **`ScenarioContext`** -- temp state root, human signer, `joinAll(count)`, `deliver(event)`
  (fabric inject or live publish), and `awaitUntil` polling with a descriptive timeout.
- **`MultiClientScenariosTest`** -- in-memory chat convergence, member addition,
  duplicate-delivery dedup, partition catch-up ordering, and durable restart.
- **`ProtocolMatrixScenariosTest`** -- five-client convergence, a 20-message exactly-once burst,
  cross-group isolation, dropped-delivery recovery, and relay-reject recovery.
- **`CeremonyScenariosTest`** -- three-client DKG and 2-of-3 FROST signing.
- **`GovernedGroupScenariosTest`** -- the in-memory governed-commit boundary: a bare commit is
  dropped and a room-signed `30373 -> 30370` commit is accepted.
- **`LiveRelayScenariosTest`** -- three-client convergence, thread roots, offline catch-up,
  offline commit replay, DKG + FROST, a 10-message burst, group isolation, durable restart,
  and restart mid-burst over a real relay.

> Relay replay is not chronological: wok sends stored events newest-first. Scenarios must not
> assume order for non-epoch-bound messages; assert complete, exactly-once delivery instead.
> MLS commits are epoch-bound, and the engine's skipped-key handling covers the gap.

## Adding a scenario

```kotlin
@Test
fun myScenario() = runBlocking {
    withScenario { scenario ->
        val joined = scenario.joinAll(3)
        // deliver events, drive clients, assert with scenario.awaitUntil { ... }
    }
}
```

`withScenario` stops clients and transports, cancels their scope, and deletes temporary state in
`finally`. Use the same helper for new in-memory scenarios rather than duplicating teardown.

Use `scenario.deliver(...)` instead of `scenario.bus.inject(...)` for a scenario that should
also run against a real relay; fault-injection scenarios stay on the in-memory bus.

## Where devices fit

The desktop fleet covers the combinatorial matrix: many clients, injected faults, durable
restarts, and real relay transport. Device tests cover platform runtime and UI behavior. They
do **not** currently replay the headless scenario vocabulary on a phone.

### Current mobile coverage

- `AndroidMlsDeviceRoundTripTest` and `IosMlsDeviceRoundTripTest` drive the real MLS runtime on
  Android and iOS. Each test creates two identities and two MLS groups in one process, then
  encrypts and decrypts directly between them. The relay URL in the group profile is metadata;
  these tests perform no publish, subscription, WebSocket, durable-restart, or relay-catch-up
  operation and do not use `TestIdentityPool`.
- `AndroidAppUiSmokeTest` launches the real `MainActivity` and checks that its Compose root
  exists. `iosAppUITests` launches the app-hosted iOS app and checks foreground state plus the
  presence of UI elements. Both are launch smokes, not assertions about a particular screen or
  user journey.
- `AndroidDeviceSecurityValidationTest` separately covers Android Keystore, database, and
  network-security behavior. It is not part of the two-class e2e smoke command below.

The facades exist only in test source sets. UI automation uses Compose UI test and XCUITest;
there is no exported, intent-, socket-, or deep-link-based debug control channel in the shipped
app.

### Android instrumented tests

Connect a device and make it visible with `adb devices`. From the repository root:

```bash
ANDROID_HOME=/path/to/Android/Sdk ./gradlew :composeApp:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=mobi.giza.compose.e2e.AndroidMlsDeviceRoundTripTest,mobi.giza.compose.e2e.AndroidAppUiSmokeTest \
  -x :lightning-kmp-app:lightning-kmp:bitcoin-kmp:secp256k1-kmp:jni:jvm:linux:copyJniArm64
```

Omit the `-Pandroid.testInstrumentationRunnerArguments.class=...` argument to run the complete
instrumented suite, including `AndroidDeviceSecurityValidationTest`.

### iOS simulator tests

On macOS, run the Kotlin/Native MLS test from the repository root:

```bash
./gradlew :composeApp:iosSimulatorArm64Test \
  --tests 'mobi.giza.compose.e2e.IosMlsDeviceRoundTripTest'
```

Run the app-hosted XCUITest against an available simulator (choose a destination shown by
`xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosAppUITests -showdestinations`):

```bash
xcodebuild test \
  -project iosApp/iosApp.xcodeproj \
  -scheme iosAppUITests \
  -destination 'platform=iOS Simulator,name=iPhone 17'
```

The Xcode project invokes `:composeApp:embedAndSignAppleFrameworkForXcode` as part of its build.
The shared UI-test scheme and target are already checked in; `iosApp/add-ui-test-target.rb` is
only needed when regenerating that project wiring and requires the `xcodeproj` Ruby gem.

### macOS desktop (JVM)

The desktop app is JVM-based; iOS simulator success does not cover its Darwin JNI library,
file-backed desktop keystore, AWT window/tray behavior, or jlinked DMG runtime. The current
automated lane supports macOS arm64 and runs from a configured checkout with JDK 21, CMake,
and the Android SDK paths described in the README.

Set `GIZA_E2E_WOK_BIN` to a checksum-verified wok 0.7.x macOS arm64 binary, then run:

```bash
GIZA_E2E_WOK_BIN=/path/to/wok bash docs/scripts/macos-desktop-smoke.sh
```

The script runs the full JVM suite, all 21 bridge scenarios (12 hermetic and nine live against
disposable local wok), and `createDistributable`/`packageDmg`. It verifies that the live class
executed nine tests with zero skips, checks the JUnit totals, and prints the DMG SHA-256.

For an interactive packaged-app smoke, install and open the DMG app in the desktop session.
Launching the executable directly over plain SSH is headless. To supply the dogfood relay, run
this inside the desktop `build` tmux session rather than through Finder:

```bash
GIZA_DM_RELAYS=wss://relay.twentyone.ist \
  "$HOME/Applications/Giza.app/Contents/MacOS/Giza"
```

Use only a test-only desktop profile for this lane. Intel macOS, universal app packaging,
Developer ID signing, and notarization are separate release concerns.

A physical-iPhone XCUITest additionally needs provisioning for the `xctrunner` bundle. That is
not configured by the simulator run. Device CI, production-relay allowlisting, and physical
iPhone signing are separate operational decisions, not prerequisites for the tests above.
