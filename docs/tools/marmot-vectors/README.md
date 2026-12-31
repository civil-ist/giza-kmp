# Marmot vectors

Conformance vectors from other Marmot implementations, run against this app's code in
`giza-core/src/commonTest/kotlin/mobi/giza/compose/nostr/vectors/`. They are the first test
material in the repository made by MDK, the engine White Noise is built on. Every other
interop test here pairs the app with marmot-kmp, which is Amethyst's library.

`generate.py` fetches each file at a pinned commit. The byte fixtures go verbatim into
`MarmotVectorFixtures.kt`, with the SHA-256 of their bytes: `commonTest` has no resource loading
that works on the JVM, Android and iOS alike, so they go in as Kotlin strings, and the 134 KB
Welcome is chunked because a JVM string constant holds at most 64 KB. MDK's 41 scenario vectors
go verbatim into `giza-core/src/jvmTest/resources/marmot-vectors/scenarios/`, with a `SHA256SUMS`
the loader checks.

```bash
python3 docs/tools/marmot-vectors/generate.py
```

Run it from the repository root. It needs the network, and nothing in `./gradlew check` runs it.

## What runs

| Fixture | From | Test | What the app does with it |
| --- | --- | --- | --- |
| `nostr-routing-v1-valid-state`, `-valid-update`, `-invalid-duplicate-relay` | MDK `cgka-conformance-simulator/vectors/byte-fixtures` | `NostrRoutingVectorTest` | decodes and re-encodes the `0x8004` component byte for byte, writes its dictionary entry, and refuses a relay named twice |
| `nostr-welcome-nip44-extended-length` | MDK, recorded from MDK's own Welcome wrap | `WelcomeWireVectorTest` | verifies the kind:1059, decrypts both NIP-44 layers through the 6-byte length prefix, and opens it with `DeviceGroupDelivery.unwrapWelcomeEnvelope` |
| `key-package-lifetime-rust` | marmot-ts, recorded from MDK | `KeyPackageVectorTest` | decodes a real MDK KeyPackage, verifies its signature and account identity proof, and draws the lifetime boundaries where MDK does |
| `key-package-tags-rust` | marmot-ts, recorded from MDK | `KeyPackageVectorTest` | reads every tag of MDK's kind:30443, and publishes the same tag set in the same id-list form |
| `safe-aad-rust` | marmot-ts, recorded from MDK | `KeyPackageVectorTest` | carries the same `safe_aad` entry in its own KeyPackage leaf |
| `media-v2-rust` | marmot-ts, recorded from MDK | `EncryptedMediaVectorTest` | parses MDK's `imeta` tag and writes it back identically, opens its ciphertext with `AttachmentCrypto`, and round-trips the media policy |

`MarmotVectorFixturesTest` checks that each embedded file still hashes to its recorded SHA-256.

The lifetime and tags fixtures are one publication: the tags' `i` is the KeyPackageRef of the
lifetime fixture's KeyPackage, and a test checks that. Their `app_components` disagree,
though. The leaf advertises `0x8009`, but the tag lists `0x8001`, `0x8003` to `0x8008` and
`0x800c`, without `0x8009`. MDK's tag builder takes the list from its caller, so this may come
from marmot-ts's recording harness rather than from what White Noise publishes. The tests
don't run that tag set through `KeyPackageUtils.isValid`. If they did, it would fail, because
quartz decides the current profile from `0x8009` in the tag.

White Noise does not publish that shape. On 2026-12-31, every kind:30443 that carried a
`whitenoise` or `White Noise Android` client tag on damus, primal and relay.nostr.net (257
events from 142 accounts, created 28 to 31 December) listed `0x8009` in its tag. All 257 passed
`KeyPackageUtils.isCryptographicallyValid`, the check `NostrDao` runs before it stores one. That
was a one-off probe. Real accounts' KeyPackages are not fixtures, so nothing here pins them.

## Scenario vectors

`giza-core/src/jvmTest/kotlin/mobi/giza/compose/nostr/vectors/scenario/` runs MDK's portable
scenario vectors (Scenario IR v2 and v3) against the app. `MarmotScenarioVectorJvmTest` has one
case per vector, and each is pinned to what it does today. A change in either direction fails:
a vector that breaks, and one that starts passing and should have its pin moved.

**What a client is.** Every scenario client is a whole Giza app: an in-memory `GizaDatabase`,
its repositories and its `MarmotEngine`. Nothing runs in the background, so the adapter takes
each step a worker would take, using the calls the workers make:

| Step | Call |
| --- | --- |
| a queued message is sent | `encryptAndSendMarmotInnerEvent` |
| a Welcome is sealed | `sealGiftWrapPayload` |
| a relay OK or refusal arrives | `broadcastProcessed`, which installs or drops a commit |
| inbound traffic arrives | `storeNostrEvent` |

`ScenarioRelayBus` is MDK's packet bus (`src/bus.rs`) for Nostr events. It keeps one queue,
fans each event out to everyone but its sender, delivers a Welcome only to its recipient,
treats a partition as an allowlist, and resolves fault selectors against the queue. A Welcome
goes to the client that published the KeyPackage it consumed, or else to every device of the
recipient account. At each
tick, an open convergence pass is closed with `MarmotEngine.resolveConvergenceNow`, the app's
own early settle. Every client's engine reads one scenario clock (`MarmotEngine`'s
`convergenceClock`), as MDK's harness shares one convergence clock, and only `advance_time` moves
it. marmot-kmp states that closing a pass early changes when its batch resolves,
never what it resolves to.

**Mapping choices** (each is written at its step in `GizaScenarioRunner`):

- A group is minted by `MarmotGroupFactory` and filed the way the app files a group another
  client made. That gives an ordinary room governed by its admins' commits, with no threshold
  key behind it.
- The invitees go in one founding Add, which installs at once. Its Welcomes are sealed
  straight away, as MDK publishes a founding's Welcomes before any acknowledgement.
- When a vector names no admins, the admins are the creator plus any invitee that later takes
  an admin-gated step. This follows `scenario_initial_admins` in scenario.rs.
- `restart_client` relaunches the client's engine over its database
  (`GizaDatabase.relaunchMarmotEngine`) with new repositories, as an app restart would. The
  next engine restores itself from the rows through `ensureRestored`, the recovery a cold start
  runs. As in MDK's `HarnessClient::restart`, the bus and the client's inbox survive, and its
  unobserved event window is dropped. A commit no relay acknowledged stays a publication, because
  Giza keeps its obligation on disk and a relay's OK can still install it.
- Each client's account key is the one MDK's harness gives that label
  (`deterministic_nostr_keys(pad32(label))`). Same-depth branches are separated by
  `tip_committer`, the smaller key, so a vector that names the surviving branch holds only on
  MDK's keys. With random ones, `fork-recovery-incident` passed half the time.
- A topology's devices of one account share its key, which MDK seeds from the account label.
  Members are reported by account, and `member_count` counts leaves, one per device.
- Clients start without `0x800d`, as MDK's harness clients do. `set_account_devices_support`
  relaunches the client's engine with or without it (`MarmotEngine.ordinarySupportedComponents`)
  and republishes its KeyPackage if that no longer says what the build supports, as the notary
  would. The `self_update` after it is the one self-update Giza makes: the refresh that adds a
  missing component (`refreshOwnLeafCapabilities`). Any other `self_update` is refused.
- `require_account_devices` is `activateAccountDevices`. A blocker is
  `account_devices_activation_refused`, and an Add over the 20-leaf limit is
  `account_devices_leaf_limit_exceeded`; both are typed in the app, not matched on text.
- `remove_own_account_devices` is `removeOwnAccountDevices`, one same-account commit. A device
  is named by its own leaf's signature key, as MDK names it.
- `acknowledge_outbound` with `selection: "welcome"` acknowledges a founding's publication, which
  in Giza is its Welcomes and no commit.
- `no_pending_work_except_retained_join_commit` allows at most the one commit MDK's joiner keeps
  and nothing else.
- MDK's `update_group_data` and `update_group_profile` are both `renameGroup`: one commit of
  the group profile (`0x8001`) through the publish gate. A field the step leaves out is kept.
  `race_group_profiles` and `race_invite_profile` are MDK app-runtime stimuli that no vector at
  this pin uses, and stay refused.
- A Giza room's description ends with a `Room id:` line. That line is how a joiner keys the
  room, so it is left out of the description an observation reports. An MDK client will show it.

**Results at this pin.**

| | Vectors |
| --- | --- |
| Pass (31) | `conversation`, `three-client-message-exchange`, `current-profile-required-set`, `invite-member`, `invite-publish-fail`, `drop-queued`, `queue-faults`, `delayed-past-epoch-app-message`, `latecomer-forward-secrecy`, `leaver-removal-secrecy`, `multigroup-isolation`, `partition-clear-leave`, `concurrent-invite-fork-recovery`, `membership-fork-recovery-incident`, `restart-delivery-faults` |
| | Account devices: `account-devices-founding`, `-activation`, `-activation-needs-support`, `-activation-loses-to-unsupported-invite`, `-activation-wins-over-unsupported-invite`, `-leaf-limit-boundary`, `-sibling-mutual-removal-race` |
| | Renames: `group-data-update`, `group-profile-update`, `group-data-fork-recovery`, `fork-recovery-incident`, `admin-handover`, `admin-policy-update`, `deferred-tick-catchup`, `incremental-growth`, `late-welcome-backfill` |
| Diverge (4) | `publish-fail`: Giza's founding Add installs at once (`PublishBeforeApplyJvmTest`). MDK rolls a founding no relay took back to the creator alone, at epoch 0. |
| | `readd-after-eviction`: a removed member who is invited back never rejoins. Its old room row stays, with `leftGroupAt` set, and the Welcome path ignores any room the device already holds (`NostrDao`, "Chat Room already exists"). |
| | `route-equivalence`: runs now that a client can restart and rename. After bob's restart, marmot-kmp reports no contested convergence pass, where MDK reports one settling at epoch 2. Not yet investigated. |
| | `account-devices-own-device-removal-loses-to-admin-remove`: the admin's removal wins, as in MDK. alice-phone reports no decisive rule because the losing commit removes its own leaf, and marmot-kmp builds no candidate branch for a commit that removes the local member, so only one branch is ranked. MDK ranks both and reports `tip_priority`. |
| Refused (6) | **Witness scores (3):** marmot-kmp's `ConvergenceResolution` gives the decisive rule (its wire names are MDK's) and the canonical epoch, so `convergence_decision` is compared on those. It does not expose `witness_quorum_met` or app-witness scores. |
| | **Ciphersuite (2):** Giza mints every group on `0x0001`, and has no operation that starts a ReInit. |
| | **Quiescence (1):** `cross-route-own-commit-recovery` awaits quiescence, which the adapter does not model yet; `advance_time` it does. |

`ScenarioCapabilities` refuses a whole vector before its first step, with every reason. A
vector is never run partway and passed on what it reached. `ScenarioVectorPinsJvmTest` runs
vectors whose expectations were altered, and checks that the run fails, so a pass is not
vacuous.

## Moving a pin

Change `MDK_COMMIT` or `MARMOT_TS_COMMIT`, rerun the script and read the diff. A fixture whose
expected fields moved is a protocol change to understand before accepting it. A new fixture
in either directory is a candidate to add to `FIXTURES` and to a test.

## What is not here

- **MDK's subject-pinned generated inputs** (`*.generated-input.json`). They are pinned to MDK
  as the subject, and are not scenario vectors.
- **A live MDK peer.** MDK's process orchestrator speaks a line-based JSON protocol
  (`marmot-convergence-node-v1`), but its node server wraps MDK's own app.
