# Running MDK's eight account-devices vectors

Status: done. Background: Giza and MDK share the account-devices data model (`0x800d`, `0x800e`, `0x800f`) and
receiver rules, since marmot-kmp mirrors MDK's classifier. What blocked the vectors was the adapter, a global
supported-component list, and a missing remove-own-device operation.

## Outcome

Seven of the eight pass. `account-devices-own-device-removal-loses-to-admin-remove` diverges on a report only: the
admin's removal wins, as in MDK, but alice-phone reports no decisive rule. The losing commit removes alice-phone's own
leaf, and marmot-kmp builds no candidate branch for a commit that removes the local member, so only one branch is
ranked. Closing that is a marmot-kmp change. Every vector that passed before still passes, with clients that start
without `0x800d` and a shared virtual clock.

Where the build departed from the plan below:

- **Phase 1.** `MarmotManager` still gets marmot-kmp's default list, so a device-group engine keeps advertising
  `0x8014` on leaves it refreshes. That change alters what device-group KeyPackages carry, so it gets its own check.
- **Phase 2.**
  - A founding Add over the leaf limit fails closed, with the typed `AccountDeviceLimitException`, instead of quietly
    not requiring `0x800d`. That matches MDK and the existing tests.
  - The new exceptions subclass the types they replace (`IllegalStateException`, `IllegalArgumentException`), so
    callers that caught the old types still catch them.
  - The UI shows the exception's message, so no catalogue string was added.
- **Phases 3–4** landed as one commit. The adapter also needed MDK's `welcome` acknowledgement selection, and the
  creator's leaf minted with the creator's own components.
- **Phase 5.** The scenario clock is shared by every vector, not only `advance_time` ones. Nothing else moved.
- Merging #243 and #244 made `route-equivalence` runnable. It diverges on a convergence report after a restart, and
  is pinned that way without investigation.

## Goal

All eight `account-devices-*` scenario vectors in `giza-core/src/jvmTest/resources/marmot-vectors/scenarios/` pinned
`PASSES` in `MarmotScenarioVectorJvmTest`. Every one of them is `REFUSED` today. The 14 vectors that pass today must
keep passing.

The work is four PRs. Two are engine slices that are useful outside the vectors. Two are test-only slices that teach
the adapter the new steps.

| PR | Phase | Module | Flips |
|---|---|---|---|
| A | 1. Supported components belong to the engine | giza-core | none |
| B | 2. Account-devices operations and typed refusals | giza-core (+1 giza-ui call site) | none |
| C | 3–4. Adapter: topology, then the account-devices steps | giza-core jvmTest | 7 vectors |
| D | 5. Virtual convergence clock, `advance_time` | giza-core + jvmTest | `sibling-mutual-removal-race` |

**Non-goals.** These gaps are real, but no vector needs them:

- inviting every fresh device of an account (overlaps PQ plan Phase 0, which adds `dTag`/ciphersuite columns to
  `MarmotKeyPackage`);
- admitting bare same-account commits into governed rooms;
- automatic activation;
- siblings in the founding Add;
- cross-app device groups.

## Phase 0: Base the work on the right stack

No code. These must be merged into `test/marmot-scenario-vectors` (civil-ist/giza-kmp#239) first, or the work stacked
on them:

- **civil-ist/giza-kmp#243, engine relaunch.** `GizaDatabase.relaunchMarmotEngine()` and
  `GizaScenarioClient.restart()`. MDK's `set_account_devices_support` is "change the option, then restart"
  (`cgka-conformance-simulator/src/subject.rs:1810-1817`). Without a relaunch seam, Giza cannot copy it.
- **civil-ist/giza-kmp#244, MDK harness identities.** `mdkIdentity(label)`.
  - `activation-loses-to-unsupported-invite` and `-wins-over-` are both decided by `tip_committer`, which compares
    account keys. They pass only with MDK's keys (bob `793d…` < alice `f528…`).
  - Under a topology, MDK seeds the key from the **account** label, not the device label (`subject.rs:1062-1070`).
  - #244 also edits `MarmotOutboundDao`, `MarmotEngine`, `MarmotInboundManager` and `ChatRepository`. PRs A, B and D
    touch the same files, so rebase onto it rather than across it.

## Phase 1: Supported components belong to the engine (PR A)

**Why.** `GIZA_ORDINARY_SUPPORTED_COMPONENTS` is a global constant read at 13 sites. Five vectors need a client that
starts without `0x800d` and gains it after a restart: `activation` (bob), `activation-needs-support` (carol),
`-loses-`/`-wins-over-` (bob, and carol, who never gains it), and `leaf-limit-boundary` (alice). A client seeded with
an older KeyPackage is not enough: Giza upgrades its own leaf on join whenever the leaf misses a supported component
(`NostrDao.kt:1381-1389` → `MarmotEngine.kt:1655`).

**Framing.** The list is the set of components *this host* advertises, which an injected engine dependency should
carry, like the engine's scope. It is not a feature flag. Production passes the default; a library host can pass more.
This keeps within CLAUDE.md's "no feature flags" and "no mutable global test overrides" rules.

**Changes.**

1. `MarmotEngine(…, supportedComponents: List<Int> = GIZA_ORDINARY_SUPPORTED_COMPONENTS)`.
   - Use it for the fallback `MlsGroupManager` and `KeyPackageRotationManager` (`MarmotEngine.kt:207-210`).
   - Expose it as `val supportedComponents`. When a `MarmotManager` exists, the value is the manager's list.
2. Pass the same list into `MarmotManager(supportedComponents = …)` in `GizaRuntime.kt:148-176`.
   - marmot-kmp appends `0x800e`/`0x800f` itself (`client/MarmotManager.kt:237-238`).
   - This also ends the side effect where opting into device groups advertises `0x8014`. Pin it with a test.
3. Replace each constant read with `database.marmotEngine.supportedComponents`:
   - `DatabaseMarmotRepository.kt:90` (KeyPackage creation)
   - `MarmotOutboundDao.kt:162`
   - `MarmotGroupCreation.kt:180`
   - `MarmotGroupFactory.kt:84, 114, 193` (default parameters become explicit arguments at call sites)
   - `NostrDao.kt:1387` (rearm-on-join)
   - `NotaryEngine.kt:74`: `hasRequiredOrdinaryComponents(bytes, supported)`
   - `GovernanceManager.kt` near line 728 (exempt leaf refresh)
   - `MarmotEngine.kt` near line 1613 (refresh pump)
   - the remaining constant reads (`grep -rn GIZA_ORDINARY_SUPPORTED_COMPONENTS giza-core/src/commonMain`).
   - The constant stays as the default and keeps its kdoc.
4. On relaunch, nothing new is needed: `prepareMarmotEngineForIdentity(…, factory)` (`GizaDatabase.kt:1053`) already
   keeps the factory, and the factory captures the list.

**Tests (`giza-core/src/jvmTest`).** Extend `LeafCapabilityRefreshJvmTest`:

- An engine built without `0x800d` publishes a KeyPackage without it.
- That engine never stages a leaf refresh in a group that lacks it.
- After a relaunch with the full list, the refresh adds `0x800d`, and `hasRequiredOrdinaryComponents` reports the old
  KeyPackage as stale.

Plus one `GizaRuntime`-level test that a device-group-opted-in manager does not advertise `0x8014`.

**Size.** M, about 200–300 lines. Watch for `api/jvm/giza-core.api` and `api/android/giza-core.api` changes on the
new public parameter.

## Phase 2: Account-devices operations and typed refusals (PR B)

**Why.** Three steps need an engine answer that is not a parsed string, plus one operation Giza does not have:

- `remove_own_account_devices` (3 vectors): no Giza operation exists.
- `expect_require_account_devices_error` → `account_devices_activation_refused`.
- `expect_invite_members_error` → `account_devices_leaf_limit_exceeded`.

**Changes.**

1. **Typed activation refusal.**
   - `activateAccountDevicesTx` (`MarmotOutboundDao.kt:1412-1475`) throws
     `AccountDevicesActivationRefusedException(blocker: MarmotGroupFactory.AccountDevicesBlocker)`, built from
     `MarmotGroupFactory.accountDevicesActivationBlocker(group)` (`:206-222`).
   - Today it throws `IllegalStateException("Cannot enable multi-device support: $blocker")` from marmot-kmp's string.
   - The existing `require(group.isLocalAdmin())` becomes a typed `NotGroupAdmin` refusal.
   - `ChatRoomDetailViewModel.kt:508` maps the blocker to a catalogue string. Sentence case, no `.dp`, per CLAUDE.md.
2. **Leaf-limit preflight.**
   - Applies where the group requires `0x800d`: `requireLeafFits` and the invite path (`MarmotOutboundDao.kt`
     `inviteMember` and `addMembersToChatRoomTx`), and the founding Add when `foundingRequiresAccountDevices` is true.
   - Count the invitee account's current leaves plus the leaves this commit adds. Over
     `AccountDevicesV1.MAX_LEAVES_PER_ACCOUNT`, throw `AccountDeviceLimitException(account)` before staging.
   - Today the failure surfaces as marmot-kmp's `IllegalStateException` from `validateResultingState`.
3. **`removeOwnAccountDevices(localChatRoom, leafIndices)`**, on `ChatRepository` → `DatabaseChatRepository` →
   `MarmotOutboundDao`.
   - Fail-closed checks, all on the live canonical state:
     - current profile, not left, not disbanded;
     - `AccountDevicesV1.isRequired`;
     - `leafIndices` non-empty, every index a current leaf whose identity is the room's `userPublicKey`, none of them
       `group.leafIndex`.
     - These are account-devices-v1.md's sender rules (:171-177).
   - Ungoverned: `publishGatedCommit { m, id -> m.stageRemoveOwnAccountDevices(id, leafIndices) }`. marmot-kmp
     stages it by value with the pool left out (`groups/MlsGroupManager.kt:733-736`), which is what makes it
     `SAME_ACCOUNT`.
   - Governed: `GovernanceManager.prepareAccountInternalDeviceCommit` with the Removes, as
     `DeviceGroupRouter.kt:4125` already does.
   - Plus a read: `ownAccountLeaves(localChatRoom)`, returning each other own leaf's index, signature key and, when a
     device group is held, its `DeviceTagV1` claim. The adapter uses it, and a later per-room "remove this device"
     action can too.
   - Leave `DeviceGroupRouter.removeOwnRemovedDevicesInRoom` alone in this PR. Folding it onto the new operation is a
     follow-up.
4. **Caption for a device removed by its sibling.** `MarmotInboundManager.kt:355` says "You were removed from the
   group" even when the account keeps a leaf. Say "This device was removed from the group" instead
   (device-group.md:1158-1160).

**Tests.** A new `AccountDevicesOperationsJvmTest` with two in-memory databases on **one** key pair plus a third
account.

- In a group that requires `0x800d`, device B removes device A:
  - the third account applies it and classifies it `SAME_ACCOUNT`;
  - A marks the room left, with the new caption;
  - B and the third account end exactly equivalent.
- Refusals: a group without `0x800d`, removing your own leaf, another account's leaf, an empty list.
- Activation refusal blockers: a member not advertising `0x800d`, a leaf carrying `0x800d` data, the account limit.
- The leaf-limit invite refusal.
- The governed path is admitted through `OwnCommitEvent` (`GovernanceGate.kt:589-600`).

This test is also the spike for the two-installs-one-npub risks below. Write it first.

**Size.** M, about 300–400 lines including tests.

## Phase 3: Adapter topology and account-aware observation (PR C, part 1)

All changes are in `giza-core/src/jvmTest/kotlin/mobi/giza/compose/nostr/vectors/scenario/`.

1. **Parse the topology.** `ScenarioVector` reads `scenario.topology` (`accounts[]`; `devices[]` with
   `client`/`account`). Drop the refusal at `ScenarioCapabilities.kt:63`. A vector without a topology maps each client
   to an account of the same name.
2. **One key per account.** `GizaScenarioClient(label, account, keyPair = mdkIdentity(account))`.
   - Each device keeps its own in-memory database and its own random KeyPackage `d` slot.
   - The runner keeps `deviceOf(label)` and `accountOf(hex)`.
   - `byKey` (`GizaScenarioRunner.kt:25, 46`) becomes an account map. `labelOf` returns the account label for
     `added`/`removed`/`admin` outputs (e.g. `removed_members: ["bob"]`).
3. **Route Welcomes to the device that owns the KeyPackage.**
   - The runner records each KeyPackage event id against the client that published it (`fetchKeyPackage`).
   - `sealWelcomes` resolves the recipient from the Welcome payload's `e` tag (`WelcomeEvent.keyPackageEventId()`).
   - Fall back to every device of the account. A device with no matching bundle ignores it cleanly
     (`NostrDao.kt:1180-1184`).
   - `InFlight.recipient` becomes a set.
4. **`member_count` counts leaves.** `group.members().size`, not `currentMemberIdentities().size`
   (`GizaScenarioClient.observe`). The vectors expect leaves: `activation` expects 3 with two alice devices, and
   `leaf-limit-boundary` expects 21. Vectors with one device per account see no change.
5. **Clients start as MDK's harness does: without `0x800d`.**
   - MDK clients advertise it only after `set_account_devices_support(true)`
     (`cgka-conformance-simulator/src/client.rs:1872-1882`).
   - Build each client's engine through `prepareMarmotEngineForIdentity` with a factory over a mutable per-client list
     (Phase 1).
   - Run the full suite. If any of the 14 passing vectors regresses, scope "off" to vectors that contain a
     `set_account_devices_support` step, and record why in the README.
6. **Check during this phase: a Welcome to your own npub.** `sealGiftWrapPayload` wraps a Welcome only to a
   participant who published the consumed KeyPackage (`DatabaseChatRepository.kt:1761-1786`). The creator inviting a
   sibling (`activation`, `own-device-removal`) needs the creator's own Participant row to exist. If it doesn't, fix
   it in the founding path, not the adapter.

## Phase 4: The account-devices steps (PR C, part 2)

| Step / outcome | Mapping | Notes |
|---|---|---|
| `set_account_devices_support` | Set the client's list (with or without `0x800d`), then `restart()` (#243), then republish the KeyPackage if the newest bundle fails `hasRequiredOrdinaryComponents(…, list)` | The republish is what the notary does in the app. Without it, `founding` fetches KeyPackages without `0x800d`, and the group will not require it. In `founding`, `own-device-removal` and `sibling-race`, every flip is to `true` before the first step, which is a no-op restart |
| `self_update` | Allowed only when the own leaf misses a supported component, i.e. right after a support flip: `publishing(pending) { marmotOutboundDao.refreshOwnLeafCapabilities(room, relays) }` | Preflight: accept `self_update` only when an earlier `set_account_devices_support(true)` names the same client; otherwise keep today's refusal. Set `leafCapabilityRefreshBaseDelayMsForTest` very high so the background pump cannot race the step, as the settler is today. PQ plan edits this entry too; expect a rebase |
| `require_account_devices` | `publishing(pending) { chat.activateAccountDevices(room) }` | Ungoverned room, so it publishes the gated commit (`MarmotOutboundDao.kt:1468-1474`) |
| `expect_require_account_devices_error` | `AccountDevicesActivationRefusedException` → `account_devices_activation_refused`; `NotGroupAdmin` → `not_group_admin` | Typed (Phase 2), no string matching |
| `remove_own_account_devices` | For each named device, find the leaf whose signature key equals that device's own leaf key, as MDK names devices by leaf signature key (`client.rs:3054-3086`); then `publishing(pending) { chat.removeOwnAccountDevices(room, leaves) }` | Uses `ownAccountLeaves` (Phase 2) |
| `expect_invite_members_error` | Add `AccountDeviceLimitException` → `account_devices_leaf_limit_exceeded` | `leaf-limit-boundary` step 41 |
| outcome `no_pending_work_except_retained_join_commit` | `no_pending_work` for that client, tolerating at most the one commit carol joined at, if Giza still files it as deferred inbound | MDK-specific retention (`ScenarioCapabilities.kt:41`). Decide the exact tolerance on the first run of `-loses-`, and say so in the README |

Then:

- Remove the five entries at `ScenarioCapabilities.kt:18-21` and `:41`.
- Pin seven vectors `PASSES` in `EXPECTED` (`MarmotScenarioVectorJvmTest.kt:83-`).
- Update `docs/tools/marmot-vectors/README.md`: the Account devices row (:93) and the Pass/Refused counts.

**What each vector exercises once it runs:**

- `founding`: two KeyPackages of one account in one founding Add, then a sibling same-account Remove.
- `own-device-removal-loses-to-admin-remove`: an admin Remove (privileged) beats a same-account Remove (ordinary) by
  `tip_priority` (`groups/MarmotCommitClass.kt:58-60`).
- `activation` and `-needs-support`: activation is blocked, then allowed once the last leaf refreshes.
- `-loses-` / `-wins-over-unsupported-invite`: activation races an invite of a client without `0x800d`, decided by
  `tip_committer`. This needs #244's keys.
- `leaf-limit-boundary`: 22 clients, 21 leaves of one account, activation refused at 21 and allowed at 20, then an
  invite refused at the limit.

**Size.** C as a whole is M, about 400 lines of test code.

## Phase 5: Virtual convergence clock and `advance_time` (PR D)

**Why.** `sibling-mutual-removal-race` steps 13–14 advance time 5 s so the pass closes on its own. MDK drives every
client from one shared convergence clock (`subject.rs`, `.convergence_clock(…)`). The adapter refuses `advance_time`
because marmot-kmp's passes read a monotonic real clock (`ScenarioCapabilities.kt:27`).

**What the code already allows.** `MarmotConvergenceEngine(groupManager, policy, monotonicNowMs)` takes the clock
(`protocolCore/MarmotConvergenceEngine.kt:127-132`). `MarmotInboundProcessor(…, convergence = …)` takes the engine
(`MarmotInboundProcessor.kt:270-274`). Both are public in 3.8.0, so no marmot-kmp release is needed for engines without
a `MarmotManager`, which covers every scenario client.

**Changes.**

1. `MarmotEngine(…, monotonicNowMs: () -> Long = defaultMonotonic)`, passed into the fallback
   `MarmotInboundProcessor` (`MarmotEngine.kt:208-211`). The manager path keeps marmot-kmp's own clock. A
   `MarmotManager` clock parameter is an upstream follow-up that no vector needs.
2. Adapter: one `ScenarioClock` shared by every client's factory. `advance_time(delta_ms)` adds to it. Leave `tick`'s
   forced settle (`resolveConvergenceNow`) as it is, so no passing vector changes behaviour. `await_quiescence` stays
   refused unless it comes cheaply.
3. Pin `sibling-mutual-removal-race` `PASSES`. Its outcome is `convergence_decision` with `tip_digest` and
   `selected_tip_epoch: 2`, observed on alice only.

**Tests.** A `MarmotEngine` jvmTest showing that a pass closes when the injected clock passes `maxConvergencePassMs`
(5,000 ms, `ConvergencePolicy.kt:71`) and not before, using `runTest`-style virtual time and no `delay`.

**Size.** M, about 150 lines. PQ plan also edits `advance_time`; whoever lands second rebases.

## Order and parallelism

```
#243, #244 ──► A ──► D
           └─► B ──► C (needs A and B)
```

- A and B touch different regions of `MarmotOutboundDao` and can be built in parallel.
- C waits for both.
- D follows A, because both change `MarmotEngine`'s constructor. D does not need C to merge, but flips its pin only
  once C has added topology.

## Risks to retire early

1. **Two installs of one npub without a device group.**
   - Look for any inbound shortcut on "authored by me": gift-wrap seals from self, `isUserMessage`, and
     `MarmotStandIn.seedProfile` called twice for one key.
   - The Phase 2 test is the spike. Run it before writing the adapter.
2. **The own-npub Welcome participant row** (Phase 3, item 6).
3. **Flipping the adapter's default to "no `0x800d`"** (Phase 3, item 5) could move a passing vector. Run the whole
   suite on that commit alone.
4. **`leaf-limit-boundary` cost.**
   - 22 in-memory databases and a 22-leaf founding.
   - Welcome routing by KeyPackage (Phase 3, item 3) keeps it to 21 Welcome deliveries instead of 441.
   - Measure the test time. If it is slow, tag the test rather than skip it.
5. **Retained-join-commit tolerance in `-loses-`.** Decide it from evidence on the first run, not up front.

## Done when

- `./gradlew :giza-core:jvmTest --tests '*MarmotScenarioVectorJvmTest*'` shows the 8 account-devices vectors passing
  and the 14 earlier passes unchanged.
- `ScenarioVectorPinsJvmTest` is green.
- The README counts match.
- `./gradlew check` passes: `layer-audit`, `m3-audit` for the one catalogue string, and the brand and wallet audits.
