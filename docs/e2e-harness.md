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

Random keys per run would mean a new npub every time, and a real relay must allowlist each
one before it may write. `TestIdentityPool` derives a fixed set from a constant seed instead,
so the npubs never change and are allowlisted once. **Test-only keys -- never use them for
anything holding value.**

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
- **`MultiClientScenariosTest`** -- in-memory chat convergence, duplicate-delivery dedup,
  partition catch-up ordering, durable restart.
- **`LiveRelayScenariosTest`** -- three-client convergence, thread roots, offline catch-up on
  restart, and durable room restart over a real relay.

> Relay replay is not chronological: wok sends stored events newest-first. Scenarios must not
> assume order for non-epoch-bound messages; assert complete, exactly-once delivery instead.
> MLS commits are epoch-bound, and the engine's skipped-key handling covers the gap.

## Adding a scenario

```kotlin
@Test
fun myScenario() = runBlocking {
    val root = Files.createTempDirectory("giza-e2e-")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    try {
        val scenario = ScenarioContext(root, scope)
        val joined = scenario.joinAll(3)
        // deliver events, drive clients, assert with scenario.awaitUntil { ... }
    } finally {
        scope.cancel()
        root.toFile().deleteRecursively()
    }
}
```

Use `scenario.deliver(...)` instead of `scenario.bus.inject(...)` for a scenario that should
also run against a real relay; fault-injection scenarios stay on the in-memory bus.

## Where devices fit

The desktop fleet covers the combinatorial matrix (many clients, faults, restarts). The one
Android device and one iPhone are reserved for what only they can prove -- Keystore/Keychain,
real storage permissions, lifecycle and process death, notifications, touch/keyboard UI.
Those run as tagged instrumented suites (Android `androidInstrumentedTest`, iOS `iosTest`)
driven by the same scenario vocabulary. On device, `relay.twentyone.ist` is the relay, which
is exactly why the identity pool is fixed and allowlisted.

**Current blocker:** the harness drives `BridgeProfileEngine`, which lives in the JVM-only
`giza-agent-bridge`; the mobile app has no equivalent debug control surface, so the same
scenarios cannot yet run inside `composeApp` on a phone. The adapter work is therefore: add a
debug-gated control channel to the app (create identity, join, send, approve, dump state),
then an `AndroidDriver`/`IosDriver` behind it. The Android device also has to be attached --
it was not in the session that added this harness.
