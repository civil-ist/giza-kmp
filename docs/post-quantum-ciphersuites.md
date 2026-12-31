# Post-quantum ciphersuites

A plan for running Giza's groups on MLS ciphersuite `0x0020`, the hybrid post-quantum suite that
Marmot recommends and that MDK, the engine White Noise runs on, now turns on by default. Giza has to
interoperate with MDK on that suite.

Written against `ec19100a9` on 2026-12-31, on top of the scenario vectors
([tools/marmot-vectors/README.md](./tools/marmot-vectors/README.md)). Sources are pinned:
the Marmot spec at [`2f213a42`][spec], MDK at [`6116c08a`][mdk] (the vectors' pin), and quartz
2.38.0, marmot-kmp 3.8.0, mls-kmp 1.7.0 and crypto-kmp 2.2.0 (`gradle/libs.versions.toml`). **This
is a plan, built through Phase 5 on `claude/post-quantum-plan-2a3183`, one commit per phase:
P0, P1, P3, P4 and P5.** P2 (tree by reference) was moved later, because MDK inlines trees up to
1 MiB. P6–P8 (ReInit) wait on an upstream marmot-kmp release. [What was built](#what-was-built)
lists each phase and where it departs from the plan.

[spec]: https://github.com/marmot-protocol/marmot/tree/2f213a42850c67d60b731e7b6a6c2161bdc13956
[mdk]: https://github.com/marmot-protocol/mdk/tree/6116c08a7b86fcf4a6efb01096529144136029de

## Goal

- Giza joins, founds and messages in `0x0020` groups, and every leaf it writes carries the
  `0x8011` hybrid identity proof.
- A White Noise account and a Giza account can be put in one group in either direction, and the
  suite that group ends up on follows Marmot's rules on both sides.
- Existing `0x0001` groups move to `0x0020` by Marmot's ReInit, whether the upgrade is started by
  Giza or by an MDK admin.
- MDK's two PQ scenario vectors pass against Giza, and the adapter refuses nothing on PQ grounds.

## Non-goals

- **Pure post-quantum suites** (`0x0021` and `0x0022`). Marmot has not registered them, and they
  must not go on the wire until it does ([registries.md, "Ciphersuites"][reg-cs]).
- **Device groups on `0x0020`**, and the kind 478 seed transfer between linked devices. That is a
  follow-on once ordinary rooms work. `DeviceGroupRouter` already passes the suites through, so the
  plan doesn't block it.
- **A post-quantum Nostr identity.** The account stays a secp256k1 `npub`. `0x8011` binds an
  ML-DSA-44 key to it, which is as far as Marmot goes.
- **NIP-17 and NIP-44 traffic outside MLS**, such as the gift wraps of DMs and protocol rounds.
  Kind 442 only protects Welcomes.
- **Downgrade.** Once a group is on `0x0020` it stays there, because Marmot's anti-downgrade rule
  forbids a ReInit back to `0x0001` ([reinit.md, "Allowed ciphersuite transitions"][reinit-allowed]).

## What is being added

| Code point | What it is | Status in Marmot | Source |
|---|---|---|---|
| `0x0020` | `MLS_128_MLKEM768X25519_CHACHA20POLY1305_SHA384_MLDSA44`: X-Wing KEM (HPKE `0x647a`, ML-KEM-768 + X25519), ChaCha20-Poly1305, SHA-384 (`Nh` = 48), ML-DSA-44 leaf signatures (`0x0904`) | RECOMMENDED, provisional | `draft-ietf-mls-pq-ciphersuites-08`, [registries.md:88][reg-cs] |
| `0x8011` | `marmot.member.account-identity-proof.v3`: a 3,836-byte leaf component with a kind 490 secp256k1 proof plus an account-level ML-DSA-44 key and signature | draft | [account-identity-proof-v3.md][aip3] |
| `0x8014` | `marmot.transport.nostr.welcome-wrap-key.v1`: a per-KeyPackage X-Wing key (1,220 bytes), so the Welcome travels as kind 442 `MarmotPqWelcomeV1` | draft, never required | [nostr-welcome-wrap-key-v1.md][wrap] |
| `0x8010` | `marmot.group.reinit.v1`: the predecessor binding on a reinitialised group, and the leaf proof in ReInit offers (kinds 462/463) | draft | [group-reinit-v1.md][reinit-c], [reinit.md][reinit] |
| `0xf2e1` | Ratchet tree by reference: a capability marker, with the tree delivered as a Blossom blob | registered | [ratchet-tree-reference.md][rtr] |

**Why `0x0020`, and only it.** It is the only post-quantum suite Marmot registers. Marmot ranks it
above `0x0001` when choosing a suite for a new group ([registries.md:90][reg-cs]). MDK operates it
by default (`operated_ciphersuites`, [config.rs:240][mdk-config]), and it is the only suite in
which MDK's vectors expect `is_post_quantum`. It is a hybrid: a group stays as safe as X25519 and
Ed25519-class security if ML-KEM or ML-DSA turns out weak. The code point is provisional. If IANA
assigns a different one, Marmot registers the new value rather than reusing `0x0020`. Giza follows
whatever registry pin its libraries carry.

`0xf2e1` is in this table because of size (see [Risks](#risks)). A `0x0020` Welcome that carries the
tree inline passes relays' 64 KiB limit at about three members. In practice, PQ groups larger than
that need the tree by reference.

## Where things stand

### Marmot and MDK

- **Advertising.** Every leaf, in KeyPackages and in groups, lists *all* the suites the client
  supports in `capabilities.ciphersuites`. A receiver must not reject a leaf that lists only its
  own suite ([mls-protocol.md:43][mls-adv]).
- **Publishing.** A device's `0x0001` KeyPackage stays in its primary slot `d_primary`. Each further
  suite goes in a deterministic secondary slot, `SHA-256("marmot-kp-slot-suite" ‖ d_primary ‖
  u16_be(cs))`. The primary KeyPackage must list that suite, so an inviter can pair the two slots
  as one logical device ([key-packages.md:87][kp-slots]).
- **Founding.** The creator picks the highest-preference suite in which every selected invitee
  device has a fresh, compatible KeyPackage, and falls back to `0x0001` otherwise. A group never
  mixes suites, so an invitee without the chosen suite is left out of the founding Add. A
  one-member founding picks `0x0001` ([group-setup.md:72][setup], [key-packages.md:230][kp-select]).
- **Adding to an existing group.** The KeyPackage has to be in the group's suite. An account with
  no KeyPackage in that suite cannot be added, however fresh its other KeyPackages are.
- **Upgrading.** Only a non-device group can move, and only by ReInit. It needs every leaf to
  advertise the new suite *and* `0x8010`. No leaf can be skipped: an unready member has to be
  removed first ([reinit.md:21][reinit-allowed]).
- **Requiring the v3 proof.** Every group requires `0x8009`, `0x8011` or both. A creator whose
  invitees all carry v3 should require `{0x8011}` alone. A group that already requires `0x8009`
  can have `0x8011` turned on later ([account-identity-proof-v3.md:215][aip3-req]).
- **MDK's defaults.** `MarmotAppConfig` sets `supported_ciphersuites` to `[0x0001, 0x0020]` and
  `reinit_auto_upgrade_tiers` to `all()` ([config.rs:240–256, 325][mdk-config]). So a White Noise
  admin device upgrades every group it administers on its own, once every leaf is ready. The engine
  ranks suites by `ciphersuite_security_rank` ([engine.rs:1070][mdk-pref]), and the crypto is
  OpenMLS at a pinned commit with libcrux ML-KEM and RustCrypto `ml-dsa` (workspace
  `Cargo.toml:51–124`). MDK has shipped these defaults since 0.24.0 (mdk#4310, 2026-12-14).

**The two refused vectors**
(`giza-core/src/jvmTest/resources/marmot-vectors/scenarios/pq-*.v1.json`):

| Vector | What it does | What it expects |
|---|---|---|
| `pq-native-founding-and-messaging` | Three clients are configured with `ciphersuite: 32, supported: [1, 32]`, and with ReInit, the wrap key and v3 all on. Alice founds with Bob and Carol, they message, Bob does a `self_update`, and Carol messages again. | All three at epoch 2 on `0x0020`, with `is_post_quantum`. The group requires `[0x8011]`, and every leaf advertises at least `[0x8010, 0x8011, 0x8014]`. |
| `pq-reinit-0x0001-to-0x0020-convergence` | The same clients, but configured with `ciphersuite: 1`, so they found on `0x0001`. Then `exchange_reinit_offers`, `prepare_reinit_commit`, `advance_time`, `complete_reinit`, a `self_update`, and a message. | All three on `0x0020` at epoch 2. The new group requires `[0x8010, 0x8011]`. |

`configure_client_capabilities` sets a client's primary suite, its suite list and its three
feature flags, then restarts the client ([subject.rs:1860][sim-subject]).
`observe_group_ciphersuite` reports the group's suite, whether it is PQ, the required components,
and the *intersection* of the components every leaf advertises ([subject.rs:2403][sim-observe]).
The oracle checks the expected lists as subsets of what it observed ([vector.rs:626][sim-oracle]).
Two details matter for the adapter. First, `ciphersuite` is the suite `create_group` uses, not a
preference, which is how the ReInit vector founds on `0x0001` even though every client supports
`0x0020`. Second, both vectors are also refused today on `self_update`, and the ReInit vector on
`advance_time` too (`ScenarioCapabilities.kt:22–29`).

### The libraries

Most of the work is already upstream:

| Library (pin) | Has | Lacks |
|---|---|---|
| crypto-kmp 2.2.0 | `MlKem768`, `MlDsa44`, `XWing`, `ChaCha20Poly1305`, `Sha384` and HPKE on every target. JVM and Android use JCA when the platform has it and pure Kotlin otherwise. iOS is pure Kotlin, because CryptoKit's ML-KEM is Swift-only (`MlDsa44.nonJvm.kt`). | Nothing for `0x0020`. Speed on a phone is unmeasured. |
| mls-kmp 1.7.0 | `MlsCipherSuite.SUPPORTED = [Suite0001, Suite0020]`, with every length derived from the suite, `KeySchedule.mlsExporter(…, suite)`, and the ReInit primitives (`MlsGroup.proposeReInit`, `MlsGroup.reinit`, `MlsGroup.kt:1035–1087`). The group state serialises its suite. | Nothing for `0x0020`. |
| marmot-kmp 3.8.0 | `MlsCiphersuite` with `0x0020`. `MarmotManager.supportedCiphersuites` (default `[0x0001]`) and `foundingCiphersuite`. `KeyPackageSlots.deriveSuiteSlot`, plus `KeyPackageUtils.logicalDevices` and `foundingCiphersuite` (`KeyPackageUtils.kt:422–442`). `AccountPqIdentity` with a fail-closed `AccountPqSeedStore`, `AccountIdentityProofV3`, `PeerPqKeyPins`, and `0x8011` activation in existing groups (`pqActivationBlocker`). `NostrWelcomeWrapKeyV1`, `MarmotPqWelcomeV1` and kind 442 sending. `RatchetTreeBlobs`. | **The Marmot ReInit flow:** no `0x8010` in `AppComponentIds`, no kind 462/463, no phase 1 or phase 2. A group whose `reInitPending` is set only stops sending (`MarmotManager.isReInitialized`). **An injectable clock** for convergence, which `advance_time` needs. |
| quartz 2.38.0 | The kind 30443 tags, including `mls_ciphersuite`, which `isCryptographicallyValid` checks against the KeyPackage itself. | Nothing known. |

**Upstream releases needed:** one marmot-kmp release with ReInit and a clock seam (Phase 6). The
rest is wiring in giza-kmp.

### Giza

Giza turns none of this on. Every suite decision is fixed in a handful of places:

| Where | Today | What `0x0020` needs |
|---|---|---|
| `MarmotGroupFactory.kt:164` | `ciphersuite = MlsCiphersuite.DEFAULT` | The suite comes from the founding choice |
| `MarmotGroupFactory.leafFits` (`:245`) | Refuses a KeyPackage whose suite differs from the group's, which is right | Unchanged. It's the callers that pick the wrong KeyPackage. |
| `DatabaseMarmotRepository.kt:88` | `CurrentProfileGroupFactory.createKeyPackage` with no suites, no PQ key and no wrap key, in one slot per profile | Primary and secondary slots, `[1, 32]` advertised, a v3 proof, and a wrap key |
| `MlsGroupProfile.kt:17` (giza-marmot-core) and `MarmotGroupCreation.kt:181` | `GIZA_ORDINARY_SUPPORTED_COMPONENTS` drops `0x8014`, "before full ordinary-room kind-442 intake is wired" | Drop the exclusion once kind 442 works in ordinary rooms |
| `MarmotEngine` / `MarmotManager` | `supportedCiphersuites` and `pqIdentity` are never set (grep: no assignment) | Both set when the engine is built |
| `MarmotKeyPackage` (peer cache) | `id, publicKey, bytes, profile, createdAt`, with no suite and no `d` tag | `ciphersuite` and `dTag` columns, to choose by suite and pair slots |
| `DatabaseChatRepository.kt:983` → `MarmotKeyPackageDao` | The newest KeyPackage per account and profile, whatever its suite | Choose within the group's suite |
| `MarmotKeyPackageBundle` (own) | Three private keys, `profile` and `dTag`, with no suite | A `ciphersuite` column and an encrypted wrap private key |
| `MediaSecrets.kt:25`, `MarmotInboundManager.kt:968` | `KeySchedule.mlsExporter(secret, label, ctx, 32)`, whose overload hard-codes `0x0001` | Pass the group's suite |
| `DeviceGroupDelivery.kt:168`, `DeviceGroupRoutingGuard` | Open kind 442, for device links only | The same intake for ordinary Welcomes |
| `ScenarioCapabilities.kt:22, 26` | Refuses `configure_client_capabilities` and `observe_group_ciphersuite` | Carried out, as the phases below say |

**Three problems that exist today, before any PQ work:**

1. **Invites to White Noise accounts fail at random.** An MDK device publishes a `0x0020` KeyPackage
   into its secondary slot, with startup jitter. `NostrDao` (`:823`) stores it, because it is
   valid. When it is the newer of the two, `getMarmotKeyPackageForPublicKeyAndProfile` returns it,
   and `requireLeafFits` refuses with "…is from an older Marmot profile…; ask them to update"
   (`MarmotOutboundDao.kt:1319`). Whether an invite works depends on which slot was published last.
2. **Late messages and media in a `0x0020` group would not open.**
   `retainedExporterSecrets` and `MediaSecrets.fromExporterSecret` derive with SHA-256. This is
   harmless until Giza joins a `0x0020` group, and wrong from then on.
3. **No ratchet tree by reference.** Giza doesn't advertise or handle `0xf2e1`. A PQ Welcome to
   Giza has to carry the tree inline, and past about three members that is too big for relays.

## Interop matrix

"Giza" means Giza at the phase named, and "WN" means White Noise on MDK's defaults.

| Case | Today | After |
|---|---|---|
| **WN founds a group with a Giza invitee** | Giza has only `0x0001`, so WN founds on `0x0001`. That is correct. | **P3:** Giza has a `0x0020` KeyPackage, so WN founds on `0x0020` and Giza joins over kind 444. **P5:** over kind 442. |
| **WN adds Giza to an existing `0x0020` group** | No compatible KeyPackage, so WN refuses the add. The Giza user is told nothing. | **P3:** added and joins. Inline tree until **P2** lands, then by reference. |
| **Giza invites a WN account** | Fails whenever WN's newest KeyPackage is its `0x0020` one (problem 1) | **P0:** picks the KeyPackage in the group's suite. **P4:** Giza founds on `0x0020` when every invitee has it. |
| **A mixed-capability founding** (WN, current Giza, and an older Giza or Amethyst) | `0x0001` | **P4:** `0x0001`, because one invitee lacks `0x0020`. The founding falls back rather than leaving anyone out. |
| **Adding a classical-only member to a PQ group** | n/a | Refused, with a reason that names the suite. The member must update, or the group stays without them. No mixed groups. |
| **A PQ KeyPackage seen by an older Giza** | Stored, and sometimes picked for a `0x0001` invite, which is problem 1 | A Giza before P0 still trips problem 1, and any Giza from P0 on skips it outside `0x0020` groups. The `0x0001` KeyPackage in the primary slot (which now also lists `0x0020`, and carries `0x8011` and `0x8014`) still validates on an older Giza: an unknown component is opaque and an extra suite is allowed. |
| **A WN admin auto-upgrades a `0x0001` group with Giza members** | Blocked, harmlessly: Giza's leaves list neither `0x0020` nor `0x8010` | Blocked until **P7**, because Giza advertises `0x0020` from P3 but `0x8010` only from P7. From then on, Giza follows the ReInit. |
| **A Giza leaf in a group that requires `{0x8011}` only** | n/a | From **P1**, Giza's leaves carry a valid v3 proof, so an MDK admin's `0x8011` activation succeeds rather than stranding Giza |

## Decisions

### D1. The policy decides the suite, and there is no preference

The founding suite follows Marmot's preference order over the suites every invitee supports. The
suites Giza supports are a capability fixed per build, like `GIZA_ORDINARY_SUPPORTED_COMPONENTS`,
not a setting. CLAUDE.md forbids a build flag, and a "classical only" preference would buy nothing
a user can see: `0x0020` is a hybrid, so turning it off never makes a group safer. If one is ever
wanted, it would be a normal user preference that changes only the founding preference, never what
Giza advertises. Raise that only if devices turn out too slow (Phase 0 measures this).

### D2. The ML-DSA seed comes from the recovery phrase where there is one

Marmot lets the seed be "an independent one-way sibling from a seed with at least 256 bits of
entropy (such as a 24-word mnemonic)" ([account-identity-proof-v3.md:101][aip3-keys]). A profile
backed by a phrase derives `ξ` from `PhraseKeys`' entropy under a new tag such as
`mantra/pq-identity/v1`. That tag is a hash input: written once, pinned in `ForkCompatibilityTest`,
and never renamed. Such a profile gets its PQ key back on restore, so peers' `PeerPqKeyPins` see no
key change. A profile with an nsec, an npub or a NIP-46 signer and no phrase draws a random seed,
which lives in the same protected store as `seed.dat` ([storage-security.md](./storage-security.md))
and never in a backup, as Marmot requires. Both go behind marmot-kmp's fail-closed
`AccountPqSeedStore`.

### D3. The adapter follows Giza's fixed build

`configure_client_capabilities` is carried out when every field it sets matches what this build
does: its `supported_ciphersuites` equal Giza's, and `reinit_supported`,
`welcome_wrap_key_supported` and `account_identity_proof_v3_supported` equal what Giza ships. It
also has to come before the client's first action, since there is no relaunch seam. Otherwise the
step is refused with the field that differs, as `set_account_devices_support` already is. The
step's `ciphersuite` becomes an explicit founding-suite argument to `MarmotGroupFactory.create`:
a plain parameter, not a flag, which the app's own caller fills from D1.

### D4. Each capability is advertised only once Giza can do what it promises

Each advertisement invites a peer to act, so its order is fixed:

1. `0x8011` (P1): an MDK admin may then turn on `{0x8011}`, and Giza's leaves have to be valid.
2. `0xf2e1` (P2): an inviter may then send the tree by reference.
3. `0x0020` (P3): inviters may then found PQ groups with Giza and add it to them. That is safe
   without ReInit, because readiness also needs `0x8010`.
4. `0x8014` (P5): inviters then send kind 442.
5. `0x8010` (P7): WN admins then upgrade groups Giza is in, so following a ReInit has to work first.

### D5. Fall back to `0x0001` when the Welcome would not fit

Until P2 is everywhere, a founding whose invitees cannot all take the tree by reference, and
whose inline Welcome would pass the relays' limit, uses `0x0001`. MDK does the same before a
ReInit's phase 2. The fallback is measured on the complete kind 1059, as Marmot says
([nostr.md:322][nostr-size]).

## Phases

Each phase is one PR to `giza`, unless it says it is an upstream release. The vectors stay pinned
in `MarmotScenarioVectorJvmTest`, so every phase that moves one updates its pin and the refusal
reason. The adapter files are shared with the group-rename and re-add sessions running now, so a
phase that touches `ScenarioCapabilities` rebases on whatever of theirs has landed.

### Phase 0: choose by suite, derive by suite, measure (giza-kmp)

- **Scope.** Add `ciphersuite` and `dTag` to `MarmotKeyPackage`, filled at intake in `NostrDao` from
  the decoded KeyPackage and the event's `d` tag. Choose an invitee's KeyPackage with
  `KeyPackageUtils.logicalDevices` within the group's suite (`DatabaseChatRepository`,
  `MarmotGroupCreation.keyPackagesFor`, `MarmotOutboundDao`'s invite path). Make
  `retainedExporterSecrets` and `MediaSecrets` take the suite: from the live group, and for a
  retained epoch from a new `ciphersuite` column on the retained-secret row, defaulting to 1.
  Add a measurement test for the sizes of a `0x0020` KeyPackage, kind 1059 Welcome and kind 445
  commit, and the JVM timings of KeyPackage minting and Welcome processing.
- **Depends on** nothing.
- **Tests.** `KeyPackageSelectionJvmTest`: an account with a newer `0x0020` and an older `0x0001`
  KeyPackage is invited to a `0x0001` group with the `0x0001` one. An exporter test pins the
  `0x0001` output, unchanged, and a `0x0020` output against mls-kmp's suite. No vector flips.
- **Rollout.** A Room migration adds three nullable columns. Existing peer rows are backfilled by
  decoding `tlsEncodedMarmotKeyPackage`, with a null `dTag` for rows from before the column, and a
  row that fails to decode is dropped and refetched. Nothing is republished.
- **Size:** S (~400 lines).

### Phase 1: the account's post-quantum identity, `0x8011` (giza-kmp)

- **Scope.** Add a `GizaPqSeedStore : AccountPqSeedStore`, built as D2 says, and set
  `MarmotManager.pqIdentity` where the engine is built. `DatabaseMarmotRepository` mints KeyPackages
  with the PQ key pair, so a `0x0001` KeyPackage carries `0x8009` and `0x8011`. Leaves in existing
  rooms gain `0x8011` through the exempt self-update that already adds a missing component
  (`MarmotOutboundDao.kt:1327`). New rooms whose invitees all carry v3 require `{0x8011}`. Remote
  signers are asked to sign kind 490, which is a local template that is never published.
- **Depends on** P0, for the suite-aware choice.
- **Tests.** `ForkCompatibilityTest` pins the derived ML-DSA public key for a fixture phrase. Seed
  store tests cover the fail-closed path (a locked store mints nothing) and the round trip.
  `KeyPackageVectorTest` decodes MDK's v3 KeyPackage fixture, if `generate.py` gains one, and
  Giza's own validates under `isCryptographicallyValid`. A jvmTest checks that a Giza leaf survives
  an MDK-style `{0x8011}` activation. No vector flips.
- **Rollout.** The primary slot is republished, because its capabilities changed. Nothing moves in
  existing groups until the leaf refresh runs, which is lazy and per room, as it is for
  `0x800d`. Nothing changes in the database: phrase profiles hold no seed, and the others store one
  in the key store.
- **Size:** M (~700 lines).

### Phase 2: the ratchet tree by reference, `0xf2e1` (giza-kmp)

- **Scope.** Joining: advertise `0xf2e1` in KeyPackages, fetch the tree blob from Blossom with the
  Blossom client the media path already has, check it against the Welcome's hash, then join.
  Sending: put the tree in a Blossom blob when the inline Welcome would pass the limit and every
  joiner advertises `0xf2e1`, which is marmot-kmp's `RatchetTreeBlobs`.
- **Depends on** P0, for the size measurements.
- **Tests.** A jvmTest joins from a reference and refuses a blob whose hash differs. A size test
  sends a seven-member `0x0001` group's Welcome by reference. No vector flips.
- **Rollout.** The primary slot is republished. No database change: blobs are fetched, used and
  dropped.
- **Size:** M (~600 lines).

### Phase 3: `0x0020` KeyPackages, and joining `0x0020` groups (giza-kmp)

- **Scope.** Set `supportedCiphersuites = [0x0001, 0x0020]`. Keep publishing `0x0001` into the
  existing primary `dTag`, which now lists `[1, 32]`, and publish `0x0020` into
  `KeyPackageSlots.deriveSuiteSlot(d_primary, 0x0020)`. Rotate, delete on sign-out and handle
  Welcome consumption per slot. Add a `ciphersuite` column to `MarmotKeyPackageBundle`, so a
  Welcome finds its bundle in either slot (`WelcomeBundleMatch` is already ref-based and
  length-agnostic). Audit Welcome intake and group state for any `0x0001` assumption: none were
  found beyond P0's, but anything holding Ed25519 or 32-byte hash sizes fails a `0x0020` jvmTest.
- **Depends on** P1 (WN founders all carry v3, so their groups require `{0x8011}` and a leaf without
  it can't be added) and P2 (a PQ Welcome needs a reference past
  three members).
- **Tests.** A jvmTest pair: an MDK-shaped inviter adds Giza to a `0x0020` group over kind 444,
  then both exchange messages, media and a late message from a retained epoch. Slot derivation
  checks against Marmot's vector (`065cc2a7…` for `0x11`×32). KeyPackage publication checks that
  the primary lists `0x0020` and that the secondary pairs with it under `logicalDevices`.
- **Rollout.** One new kind 30443 per device, about 19 KB (see [Risks](#risks)), plus the
  republished primary. Existing groups are untouched. A Room migration adds the bundle's suite
  column, with null meaning `0x0001`.
- **Size:** M–L (~900 lines).

### Phase 4: founding on `0x0020`, and the first adapter steps (giza-kmp)

- **Scope.** `MarmotGroupCreation.create` / `createFor` choose the suite with
  `KeyPackageUtils.foundingCiphersuite` over the invitees' current KeyPackages, apply D5, and pass
  the suite to `MarmotGroupFactory.create`, which gains a `ciphersuite` parameter. A one-member
  founding stays on `0x0001`. In the adapter: carry out `configure_client_capabilities` under D3 and
  `observe_group_ciphersuite` from `MlsGroup.cipherSuite`, `MlsCipherSuite.isPostQuantum`, the
  required components and the leaf intersection. Also add `self_update` as an app operation (a
  leaf refresh with a new encryption key, gated like any commit) and remove it from
  `unsupportedSteps`.
- **Depends on** P3.
- **Tests.** Founding unit tests: all `0x0020`, one invitee classical (falls back), and a Welcome
  over the limit with no `0xf2e1` (falls back). The adapter refuses a configure step whose flags
  differ, naming the field. A Giza-authored jvmTest runs `pq-native-founding-and-messaging` with
  its flags rewritten to this build's and its leaf expectation reduced to `[0x8011]`, so the path
  is exercised now. **Vectors:** both stay REFUSED, now only on the wrap-key and ReInit flags (and
  `advance_time` for the ReInit vector). The pins' reason strings move.
- **Rollout.** New rooms only. No migration and no republish.
- **Size:** M (~700 lines).

### Phase 5: `0x8014` and kind 442 in ordinary rooms (giza-kmp)

- **Scope.** Store each KeyPackage's wrap private key in `MarmotKeyPackageBundle`, encrypted
  through `EncryptedDaos` like the other three private keys. Route an ordinary kind 1059 whose
  rumor is kind 442 through `MarmotPqWelcomeV1.tryOpen` against the retained wrap keys, reusing
  the device-link path in `DeviceGroupRoutingGuard`. Send kind 442 to `0x8014` KeyPackages. Drop
  the `0x8014` exclusion from `GIZA_ORDINARY_SUPPORTED_COMPONENTS`, from `MarmotGroupCreation.kt:181`
  and from the agent bridge.
- **Depends on** P3. It is independent of P4.
- **Tests.** A kind 442 round trip between two Giza clients. MDK's kind 442 fixture, added to
  `generate.py`, opens with a pinned wrap key. A tampered `hpke_info` fails closed. A 444 still
  arrives for a KeyPackage without `0x8014`. `DisappearingMessagesTest` already classes kind 442.
- **Rollout.** Both slots are republished. A Room migration adds the wrap-key column, and a row
  from before it has no wrap key and gets only kind 444. Wrap keys are deleted when their bundle is
  consumed or rotated.
- **Size:** M (~600 lines).

### Phase 6: the upstream ReInit release (marmot-kmp, then a pin bump)

- **Scope (marmot-kmp).** The Marmot ReInit flow on top of mls-kmp's primitives: `0x8010`
  (reinit origin and leaf proof), kind 462 requests and kind 463 offers, phase 1 (ReInit Commit
  plus resumption PSK), phase 2 (the `G_new` founding, with Welcomes as kind 442 `delivery_kind = 2`
  or `i`-tagged 444), readiness and anti-downgrade checks, and refusal in device groups (already
  present). Also an injectable clock for convergence and publish-gate timing, so `advance_time` has
  a seam. Release it, then move it in `libs.versions.toml` and `gradle/magpie.lock` together
  ([quartz-mls-marmot-update.md](./quartz-mls-marmot-update.md)).
- **Depends on** nothing in Giza. It can start in parallel with P0.
- **Tests.** Upstream: MDK's ReInit byte fixtures, if any, plus the spec's vectors. Giza's pin-bump
  PR: the full check, with no behaviour change.
- **Size:** L upstream, S for the pin bump.

### Phase 7: following a ReInit (giza-kmp)

- **Scope.** Advertise `0x8010`. Answer a kind 462 with a kind 463 offer, which is a single-use
  `0x0020` KeyPackage with the `0x8010` leaf proof. Process the phase 1 commit, then join `G_new`
  from its Welcome. Carry the room across: the `ChatRoom` keeps its id, the routing table gains
  `G_new`'s `h` and keeps `G_old`'s, `G_old`'s retained epochs stay readable for late messages, and
  disappearing-message and governance state follow. In the adapter, carry out `advance_time` on the
  new clock, and `exchange_reinit_offers` as a peer.
- **Depends on** P3, P5 and P6.
- **Tests.** A jvmTest in which an MDK-shaped admin upgrades a three-member group that has Giza in
  it, and messages, media and admin policy continue. **Vectors:** `pq-native-founding-and-messaging`
  **passes** (Giza now advertises `0x8010`, `0x8011` and `0x8014`).
- **Rollout.** This is what moves existing groups: WN admins start upgrading rooms with Giza in
  them once Giza advertises `0x8010`. Nothing is migrated ahead of time. A Room migration adds a
  predecessor column on the routing row so the old group stays addressable.
- **Size:** L (~1,200 lines).

### Phase 8: starting a ReInit (giza-kmp)

- **Scope.** An admin's device upgrades a room it administers when every leaf is ready, as MDK
  does, paced and retried. For keyed rooms, the ReInit goes through `GovernanceGate` like any
  other change. In the adapter, carry out `prepare_reinit_commit` and `complete_reinit`. The
  screens show the room's encryption state ("Quantum-safe", after MDK's wording), which is not a
  control.
- **Depends on** P7.
- **Tests.** Readiness: an unready leaf blocks, and a device group refuses. Anti-downgrade.
  Governance gating. **Vectors:** `pq-reinit-0x0001-to-0x0020-convergence` **passes**, and nothing
  in `ScenarioCapabilities` refuses on PQ grounds.
- **Rollout.** Giza now upgrades its own rooms. A room with a classical-only member stays on
  `0x0001` until that member updates or leaves, and the room says why.
- **Size:** M (~800 lines).

### Order

```
P0 ──► P1 ──► P3 ──► P4
               └─► P5 ──► P7 ──► P8
P6 (upstream, from day one) ─────┘
P2 (after P5: only Welcomes over 1 MiB need it)
```

## Risks

- **Size on relays.** These figures are estimated from the field sizes and need confirming in P0.
  A `0x0020` KeyPackage is about 14 KB raw (X-Wing keys of 1,216 bytes ×2, an ML-DSA key of 1,312,
  two signatures of 2,420, the 3,836-byte `0x8011` and the 1,220-byte `0x8014`), or about 19 KB as
  a kind 30443. The `0x0001` KeyPackage grows from about 0.5 KB to 5.5 KB with `0x8011` and
  `0x8014`. A `0x0020` leaf in the tree is about 9 KB. A Welcome is base64-encoded three times
  inside its gift wrap (×2.4), so an inline tree passes 64 KiB at about three members.
  **Corrected while building:** 64 KiB is not the limit that matters. MDK sends the tree inline up to
  1 MiB of gift-wrapped event (`RatchetTreeSendPolicy.INLINE_THRESHOLD_BYTES`, after MDK's own
  constant), Marmot asks group and inbox relays to take 2 MiB events, and White Noise holds a
  by-reference invite for the user's consent unless the blob is on its own servers. So P2 is not a
  prerequisite for P3. It moves after P5, and D5's fallback applies only past 1 MiB. The Bluetooth mesh carries at most
  60 KB per event (`GizaPayload.kt:90`), so a PQ Welcome or a large commit will not cross it.
- **Speed on phones.** Android and iOS run ML-DSA and ML-KEM in pure Kotlin. Joining an
  `n`-member group verifies about `2n` ML-DSA signatures (the leaf plus `0x8011`), and minting a
  KeyPackage signs three times. P0 measures this on the JVM, and a device run before P3 ships
  measures it on a mid-range Android and an iPhone. If it is slow, the fix is upstream
  (crypto-kmp: a platform backend or SIMD), not a toggle.
- **iOS.** It is covered by crypto-kmp's Kotlin code. CryptoKit's ML-KEM and ML-DSA are Swift-only,
  so a native backend would need a Swift shim. iOS still waits on a Mac build for other reasons, so
  check PQ there first when it runs.
- **A provisional code point.** If IANA moves `0x0020`, Marmot registers the new number and groups
  already on `0x0020` keep it. Giza follows the libraries' registry. There is nothing to migrate.
- **Remote signers.** P1 asks a NIP-46 signer to sign kind 490, which some signers will prompt for
  or refuse. A profile whose signer refuses gets no v3 proof and keeps `{0x8009}` groups. It cannot
  join `{0x8011}`-only groups, and the screen should say so.
- **A lost seed** for a profile without a phrase means a new PQ key. Peers' pins then flag a key
  change, as Marmot intends. D2 avoids this for every profile that has a phrase.

## Open questions

1. **What MDK does when an invitee lacks `0xf2e1` and the inline tree doesn't fit.** Does it fall
   back to `0x0001` at founding, or send a Welcome the relays reject? This decides how urgent P2 is.
   Ask upstream, or test it once P3 runs against a WN build.
2. **The tag for D2's derivation.** `mantra/pq-identity/v1`, or a name Bennu would also adopt? It
   is permanent once shipped, and a Bennu fork that later derives differently would show a
   different key for the same phrase.
3. **Whether ReInit should be offered upstream to MDK's conformance work** as Giza's own vectors,
   once P7 and P8 run.
4. **Whether anyone needs a preference after D1.** Only if P0's device numbers show joining a
   large PQ group is too slow on low-end phones, and then only for the founding choice.

[reg-cs]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/foundation/registries.md#L81
[mls-adv]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/foundation/mls-protocol.md#L43
[kp-slots]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/foundation/key-packages.md#L87
[kp-select]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/foundation/key-packages.md#L230
[setup]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/protocol-core/group-setup.md#L72
[reinit]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/protocol-core/reinit.md
[reinit-allowed]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/protocol-core/reinit.md#L21
[reinit-c]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/app-components/group-reinit-v1.md
[aip3]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/app-components/account-identity-proof-v3.md
[aip3-keys]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/app-components/account-identity-proof-v3.md#L99
[aip3-req]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/app-components/account-identity-proof-v3.md#L215
[wrap]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/app-components/nostr-welcome-wrap-key-v1.md
[rtr]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/features/ratchet-tree-reference.md
[nostr-size]: https://github.com/marmot-protocol/marmot/blob/2f213a42850c67d60b731e7b6a6c2161bdc13956/transports/nostr.md#L322
[mdk-config]: https://github.com/marmot-protocol/mdk/blob/6116c08a7b86fcf4a6efb01096529144136029de/crates/marmot-app/src/config.rs#L240
[mdk-pref]: https://github.com/marmot-protocol/mdk/blob/6116c08a7b86fcf4a6efb01096529144136029de/crates/cgka-engine/src/engine.rs#L1070
[sim-subject]: https://github.com/marmot-protocol/mdk/blob/6116c08a7b86fcf4a6efb01096529144136029de/crates/cgka-conformance-simulator/src/subject.rs#L1860
[sim-observe]: https://github.com/marmot-protocol/mdk/blob/6116c08a7b86fcf4a6efb01096529144136029de/crates/cgka-conformance-simulator/src/subject.rs#L2403
[sim-oracle]: https://github.com/marmot-protocol/mdk/blob/6116c08a7b86fcf4a6efb01096529144136029de/crates/cgka-conformance-simulator/src/vector.rs#L626

## What was built

Each phase ran the full CLAUDE.md check (`giza-core`, `giza-ui` and `composeApp` JVM tests, the
Android compiles and `giza-agent-bridge:test`), green before its commit. No device run has been made.

**What is left:** P2 (join from, then send by, a referenced tree); sending kind 442; deriving the
ML-DSA seed from the phrase (D2, which waits on the tag name); periodic self-updates;
device-group managers' `pqIdentity`; founding direct messages on `0x0020`; the upstream ReInit
release (P6) and P7–P8 on top of it; and device runs for speed on Android and iOS.

### Phase 0

- `MarmotKeyPackage` gains `ciphersuite` and `dTag` (Room v80, an auto-migration). `NostrDao`
  fills them at intake. A row from before the column is decoded by `ciphersuiteOrDecoded()`,
  never assumed to be `0x0001`, so no backfill runs.
- `ChatRepository` gains suite-taking `get`/`observeMarmotKeyPackageForPublicKey`.
  `DatabaseChatRepository` searches a peer's 40 newest packages for one of the room's suite, and
  its suite-less calls mean `0x0001`, the only suite this app's rooms run so far. The add-member
  screen passes the room's own suite. `keyPackagesFor` (founding) keeps `0x0001` until P4.
- `MediaSecrets.fromExporterSecret` and `MarmotInboundManager.retainedExporterSecrets` take the
  group's suite. **Departure:** the retained epoch's suite comes from the live group (a group
  keeps its suite for life) rather than from a new column. P7 revisits this, since `G_old`
  outlives its routing after a ReInit.
- **Not built:** the size and timing measurements move to P3, where Giza first mints `0x0020`.
- `KeyPackageSuiteSelectionJvmTest`: the older `0x0001` package wins for a `0x0001` room over a
  newer `0x0020` one, a pre-column row is decoded, and the media secret follows the suite.

### Phase 1

- `AccountPqSeed` (Room v81) keeps each account's 32-byte ML-DSA seed, encrypted at rest by
  `EncryptedAccountPqSeedDao` like every other secret column. `GizaPqSeedStore` puts it behind
  marmot-kmp's fail-closed `AccountPqSeedStore`, and `PqIdentityProofs`, on `MarmotEngine`, holds
  one `AccountPqIdentity` per account.
- KeyPackages (`DatabaseMarmotRepository`), founded rooms (`MarmotGroupFactory`, through
  `MarmotGroupCreation` and the direct-message path) and leaf refreshes, both ungoverned
  (`MarmotOutboundDao`) and governed (`GovernanceManager`), carry `0x8011` beside `0x8009`. The
  engine's ordinary `MlsGroupManager` counts `0x8011` as supported, so the existing refresh pump
  adds it to every room's leaf, one commit per room. The proof is made outside the state
  transition, and staging checks that the leaf still holds the key it covers.
- The notary's "has every required component" check now asks for what the signer advertises, so
  an existing package without `0x8011` is replaced once.
- **Departure (D2):** the seed is drawn at random for every profile, phrase profiles included. Deriving
  it from the phrase needs a permanent derivation tag (open question 2), which is the user's call.
  Until then a phrase restore draws a new seed, and peers' pins see a key change.
- **Departure (remote signers):** only a profile whose key is on this device carries `0x8011`. A NIP-46
  signer would be asked for a kind 490 per room on every refresh. Those profiles keep `{0x8009}`,
  which fits every group that does not require `0x8011`.
- **Unchanged:** new rooms still require `{0x8009}` only. marmot-kmp's `NewGroupPqSelection.DEFAULT`
  is `KEEP_V2` because White Noise before MDK 0.24 publishes no `0x8011`. Device-group (opt-in)
  managers don't get `pqIdentity` yet. The agent bridge keeps `{0x8009}`.
- `PqIdentityProofsJvmTest`: the seed is encrypted and stable, a published package carries a
  verifying `0x8011`, an old package is replaced, and a room's leaf gains the proof, which the
  peer accepts.


### Phase 3

- An account carrying `0x8011` publishes a `0x0020` KeyPackage into
  `KeyPackageSlots.deriveSuiteSlotHex(primary, 0x0020)`, and every package it publishes lists
  `[0x0001, 0x0020]`. A NIP-46 profile, which has no `0x8011`, keeps `[0x0001]` alone, because White
  Noise's PQ groups require the proof.
- A bundle's suite is decoded from its stored KeyPackage (`PqIdentityProofs.suiteOf`), so no schema
  change was needed. The primary slot is the `0x0001` bundle's.
- `publishMarmotKeyPackageBundle` still always mints the primary, as a rotation asks, and mints a
  further suite only when its slot has no current package. The new `refillMarmotKeyPackageSlots`,
  which the notary now calls, mints only uncovered slots, so a consumed `0x0020` package refills
  its own slot and leaves the primary alone. The notary's coverage check
  (`PqIdentityProofs.coversCurrentProfile`) wants a current package of each suite.
- Founded rooms list both suites, and the engine's ordinary manager sets `supportedCiphersuites`
  from the bound signer, so the refresh pump also refreshes a leaf that lacks `0x0020` (one commit
  per room, folded into the `0x8011` refresh when both are due).
- The DKG `dkg_kp` pin names the primary package. Keyed rooms are founded on `0x0001`.
- **Measured:** the kind:30443 content is 5,752 bytes for `0x0001` (with `0x8011`) and 16,900 for
  `0x0020`, both without `0x8014`. The estimates, which included `0x8014`, were about 7.5 KB and
  19 KB.
- `PqSuiteJoinJvmTest`: the slot derivation, the primary listing `0x0020`, a verifying `0x8011`
  under `0x0020`, refill behaviour, and Giza joining a `0x0020` group an MDK-shaped inviter founds
  (same epoch and exporter secret, and its leaf proven under `0x0020`). Tests that encoded "one
  KeyPackage" now look at the primary slot through the `primarySuite()` and `primaryKeyPackage()`
  fixtures.
- **Not built:** sending or receiving application messages across the `0x0020` group in a test.
  The shared exporter secret covers the outer layer, and MLS framing is mls-kmp's.

### Phase 4

- `MarmotGroupFactory.create` takes the founding `ciphersuite`. `MarmotGroupCreation` founds on
  `0x0020` when the creator carries `0x8011` and every invitee has a `0x0020` package in the slot
  paired with its chosen `0x0001` one (`pairedPostQuantumPackages`). Otherwise it founds on `0x0001`,
  and a one-member room always does. Keyed rooms' DKG pins name the primary package, and the pair is
  found from its slot, so pinned founding goes post-quantum too.
- Both founding Adds pass `requirePqIdentity = MarmotGroupFactory.foundingRequiresPqIdentity(…)`. A
  `0x0020` group whose creator and invitees all carry `0x8011` requires `{0x8011}`, and a `0x0001`
  group keeps `{0x8009}`.
- **Bug found while building, and fixed:** `GovernanceGate` (giza-marmot-core) checked every staged
  commit's transcript hash and confirmation tag with `MlsCryptoProvider`, which is SHA-256, and
  opened private messages with mls-kmp's suite-less overloads, which are `0x0001`'s. Every commit in
  a `0x0020` group would have been refused. All of them now run the group's suite, and Giza's
  sources compile with none of mls-kmp's "0x0001 whatever the group's suite" deprecations.
- `selfUpdate` is now an operation: `refreshOwnLeafCapabilities(force = true)`, and the governed
  path's `prepareExemptLeafRefreshCommit(force = true)`. Nothing schedules it yet. MDK self-updates
  periodically, and doing the same is a follow-up.
- **Adapter:** `configure_client_capabilities` is carried out when it matches this build (suites
  `[1, 32]`, v3 on, ReInit and wrap key off) and sets the client's founding suite. Otherwise it is
  refused, naming each field that differs. `observe_group_ciphersuite` fills the trace's
  `CiphersuiteObservation`. `self_update` runs the new operation. `acknowledge_outbound` accepts
  `selection: welcome`. Scenario clients publish both packages and refill a consumed slot.
- **Vectors:** all 41 pins hold. The two PQ vectors are refused only for `reinit_supported=true` and
  `welcome_wrap_key_supported=true`. `PqNativeScenarioJvmTest` runs `pq-native-founding-and-messaging`
  with those two flags off and the leaf expectation narrowed to `0x8011`, and it **passes**: a
  `0x0020` group requiring `{0x8011}`, epoch 2, the payloads, exact equivalence and bidirectional
  decryptability on all three clients.
- **Not built:** the D5 size fallback (MDK inlines up to 1 MiB, so no realistic founding reaches it),
  and founding direct messages on `0x0020`. A DM's package is chosen on the screen, and it stays
  `0x0001`.

### Phase 5

- Every KeyPackage, of either suite, carries a fresh X-Wing `0x8014` wrap key. Its private half
  is stored in `MarmotKeyPackageBundle.ncryptsecWrapPrivateKey` (Room v82), encrypted like the other
  three private keys. `PqIdentityProofs.ORDINARY_COMPONENTS` adds `0x8014` to
  `GIZA_ORDINARY_SUPPORTED_COMPONENTS` for this app's packages, founded leaves and the refresh pump.
  The constant itself, and so the agent bridge, are unchanged.
- **Receive:** an ordinary kind 1059 whose rumor is kind 442 goes through `PqWelcomeIntake`. It tries
  each stored package's wrap key, checks the plaintext, and reads the inviter from the Welcome's
  GroupInfo signer, since a 442's author is a throwaway key. The result joins through the same
  `NostrDao` block as a kind 444. A 442 that names its tree by reference is ignored until P2.
- **Not built: send.** Giza still sends kind 444 to a package with `0x8014`. Its outbound Welcome is
  a `GiftWrapPayload` the notary seals with the account key, and a 442 needs a throwaway seal key
  and an HPKE envelope that pipeline can't express. MDK's default `WelcomeReceivePolicy.Transitional`
  accepts 444, so interop holds. Doing it properly means sealing outside the notary and is a
  follow-up.
- **Vectors:** the adapter's `welcome_wrap_key_supported` is now true. The two PQ vectors are refused
  for `reinit_supported` alone, and the narrowed native vector passes with `0x8011` and `0x8014`
  expected on every leaf.
- `PqWelcomeIntakeJvmTest`: wrap keys on every package and encrypted at rest; a kind 442 to Giza's
  `0x0020` package joins the group with the same secrets; the same envelope for another account
  joins nothing. `MarmotGroupCreationJvmTest`'s "exclude `0x8014`" test is inverted.
