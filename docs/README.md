# Giza docs

Notes on the parts of this app whose behaviour is not recoverable by reading the
code alone — where the reasoning lives in a protocol, a failure mode that is
silent, or a decision that looked arbitrary and was not.

Most of them were written while the app was Bennu, before the fork, and they say so where it
matters: a decision taken in Bennu was taken in Bennu. Source paths in them point at
`mobi/giza`. Strings spelled `bennu/…` in their formulas were derivation tags the fork kept on
purpose ([giza-rebrand.md](./giza-rebrand.md)); every one was a wallet's, and they appear only in
the [retired](./retired/) notes now.

| document | covers |
|---|---|
| [shared-key-ceremony.md](./shared-key-ceremony.md) | ChillDKG over NIP-17: the rounds, the approval gates, the chat transcript keyed by `dkgSessionId` with legacy timestamp fallback, participant ordering, and the distinction between a recovery primitive and a production restore flow |
| [shared-key-derivation.md](./shared-key-derivation.md) | deriving further keys from the group's threshold key with FROST tweaks — why not BIP32, why no chain code, the ordered `Derived.tweaks` output, the decimal `m/…` parser with unsigned-32-bit and hardened-path checks, and the one rule that must not be broken |
| [subgroups.md](./subgroups.md) | a group making another group — the four ceremonies, the parent's signature, fresh child keys, and the current two-admin minimum with `2..2` at the smallest size. The parent-identity description hint was not built: late joiners without key state receive no parent link; skipped-key persistence is closed |
| [confederation-without-coordinator.md](./confederation-without-coordinator.md) | a confederation nobody coordinates, always on in all builds after PR #155 retired `ExperimentalFeatures`: proposals and answers travel as NIP-17 messages between NIP-4E inboxes, every admin recomputes the outcome, and kind:10044 is required while kind:10050 is optional with default-DM-relay fallback. Covers roster anti-substitution, the twelve-group cap, and coordinator-free DKG derivation |
| [confederation-profile.md](./confederation-profile.md) | a formed confederation's profile decided by its groups: quorum-sealed statements and vouchers, strict `created_at < expiresAt` answers and `now >= expiresAt` expiry, availability only for live seats with openable shares, `(created_at, id)` profile supersession, and a ten-minute stage-activity timeout with one-minute sweeps |
| [confederation-room-removal.md](./confederation-room-removal.md) | taking away the confederation's own Marmot room: proposal-based signing replaces direct per-person approval; admins carry signed events between group rooms and inboxes in one or more envelopes capped at 26,000 bytes and 256 events. Covers live-seat/share availability, post relay scope, retries, and dropping legacy rooms |
| [confederation-dkg-without-nip17-room.md](./confederation-dkg-without-nip17-room.md) | a report, since implemented by the plan below: whether a confederation can be formed without the NIP-17 room its key ceremony runs in, with the rounds carried between the groups' inboxes and each group's admins coordinating in their own room. Finds that it can, over the bridge signing already uses, since every person in the ceremony is an admin who reads their group's inbox and every step is rebuilt from stored messages. Covers why a group can carry its admins' dealings but never combine them, the three ways to move a round and what each costs, the size of a dealings round against NIP-44's and a relay's limits, the fallback when a group's carriers are away, and a founders' chat that shares the ceremony room's id |
| [confederation-dkg-inboxes.md](./confederation-dkg-inboxes.md) | the confederation's key ceremony over group rooms and inboxes: signed inner events carry session/proposal/attempt tags, outer 30379 envelopes have their own transport tags, and `MAX_CARRIED_BYTES` caps carried content at 26,000 bytes. Covers proposal-scoped carrying, the inbox-key join, schema 54, and removal of legacy ceremony rooms |
| [confederation-proposals.md](./confederation-proposals.md) | everything a formed confederation signs decided by its groups: profile, post, and charter changes use 9435 statements; 30390 binds the exact change with a `change` tag or unambiguous voucher inference; live members with openable shares answer automatically after `T` groups vouch. Covers equal-time supersession and ten-minute stage timeouts |
| [confederation-upstream.md](./confederation-upstream.md) | the distributed confederation API, built and merged through the pinned submodule chain: stateless round steps and device storage, local nsec rederivation versus a remote signer's encrypted device-local seed in `remote-signers.dat`, and Prefractal as an all-groups-must-sign path |
| [confederation-auto-join.md](./confederation-auto-join.md) | the confederation's key ceremony joining itself: signed acceptances already authorize every rostered admin, first attempts and legacy unapproved ceremonies join automatically, retries begin only from another roster member's signed attempt, and a join mutex prevents duplicate host-key messages |
| [automatic-key-ceremony.md](./automatic-key-ceremony.md) | joining is the only approval: a phased plan, built but for its device session, that makes a key ceremony run by itself after a member joins. Covers why contributing and confirming were never decisions a person could add to, the resume sweep that replaces the tap, the coordinator's follow-up steps and the one key state a device can sign without asking, and why abandon stays |
| [frost-batch-signing.md](./frost-batch-signing.md) | signing several events in one ceremony — why one nonce can never cover two messages, current governance/Group-DM/inbox callers, and the intentional atomic promotion-plus-key-state batch exception |
| [frost-session-resend.md](./frost-session-resend.md) | asking the members who never got a signing proposal to look again, built with coordinator staging and cooldown — stage-dependent `membersOwing`, per-row and visibly filtered/paced bulk controls, and bounded automatic unresolved-event replay before the manual fallback |
| [frost-share-refresh.md](./frost-share-refresh.md) | giving every member a new share of the same group key, phased and built (always on in all builds after PR #155 retired `ExperimentalFeatures`) — why enrollment cannot rotate a share, the zero-sum refresh that can, the actual `refresh_session`/`refresh_recipients`/`refresh_withheld` tags, encrypted secret columns and disabled Android backups, and re-enrollment as repair |
| [rotate-shares-single-approval.md](./rotate-shares-single-approval.md) | taking part is the only approval: a phased plan, built but for its device session, that makes a share rotation run by itself after a member agrees to take part. Covers the asks a recipient used to get, why storing the new share needs no second decision, and why the subsequent key-state card cannot be abandoned, names no waiters, and dates from the signing session's creation |
| [rotation-waits-for-key-state.md](./rotation-waits-for-key-state.md) | holding **Rotate shares** until the preceding generation's key state is signed: the built proposer-side `rotationHold`/`rotationPending` gate, the owed-state re-ask through `proposeOwedKeyState`, and the remaining device-validation caveat |
| [marmot-membership.md](./marmot-membership.md) | how members join an MLS group: bounded automatic replay after epoch advancement, governed proposal → quorum signature → carried commit → relay acknowledgement, manager-backed current-profile state and pending-commit gates, visible missing-package outcomes, and default relays only on the deferred Welcome path |
| [marmot-direct-messages.md](./marmot-direct-messages.md) | a one-to-one message inside a group as a stock NIP-59 gift wrap — what its MIP-03 carve-out costs, why the sender cannot read their own, and the one query that would broadcast it |
| [delivery-receipts.md](./delivery-receipts.md) | sending, sent and delivered under each message you send: Phases 0–5 built and JVM-tested, plus Phase 7's opt-out-by-member Marmot kind-30430 delivery receipts, batched per device and stored in Room v68. NIP-17 inline replies and NIP-25 reactions can confirm delivery through `e`/`q` evidence; NIP-09 retracts reactions, standalone NIP-17 uses `giftWrapPayloadId`, and Marmot/in-group DMs use `marmotInnerEventId`. Manual device/relay validation remains outstanding |
| [marmot-delivery-receipt-proposal.md](./marmot-delivery-receipt-proposal.md) | the issue to file on Marmot behind delivery-receipts.md's Phase 7, drafted and not filed, and due a revision now that Giza counts receipts as witnesses: an optional, batched receipt app event citing inner ids, with its sending and receiving rules, its N² cost and presence leak, why a receipt never counts as a convergence witness and why that makes every member's support a requirement, and the questions left for the maintainers |
| [chat-wire.md](./chat-wire.md) | the current Marmot kind-9 and standalone-NIP-17 chat formats: thread `root` and quote `reply` tags, orphan behavior, NIP-27 content plus `p` tags, NIP-25 kind-7 reactions and NIP-09 kind-5 retractions, Room v64/v65 storage, protocol-id columns, expiry deletion, and delivery-evidence interaction |
| [link-previews.md](./link-previews.md) | a card under a chat message that links to a web page, after Signal: a phased plan, built but for its device run, with iOS sending and full-size images left as decisions. The sender's device fetches the page and puts the preview inside the encrypted rumor as one tag, so a recipient never touches the link. Covers why the recipient never fetches, the tag and the 12 KiB inline thumbnail that stand in for an attachment Giza cannot send yet, the checks a receiver makes before showing a card, why generating is on by default as in Signal although there is no proxy to hide the sender's IP, and the one notice that says so, and why iOS can show previews but not make them |
| [mls-skipped-keys.md](./mls-skipped-keys.md) | why a group event that arrives a moment late was dropped for good, which flows triggered it, the fix as it landed in mls-kmp, and the one word of the diagnosis that was wrong |
| [long-running-sync.md](./long-running-sync.md) | long-lived subscriptions governed by visibility plus lifecycle keepers: core 1059/445 plus group-DM/confederation/inbox filters, ordered bounded inbound queues, retained routing ids and room relays, conditional reconnects, and implemented NIP-42 AUTH with replay and fast initial retries |
| [notifications-and-background-sync.md](./notifications-and-background-sync.md) | notifications and bounded background sync, always on in all builds after PR #155 retired `ExperimentalFeatures`. Desktop posts are deliberately generic because withdrawal is unreliable; stored-secret recovery and agent approvals are needs-you, with agent-request reasons as a content exception. Built/JVM-tested does not mean every platform is device-validated |
| [disappearing-messages.md](./disappearing-messages.md) | every NIP-17 message Giza sends expires, a day by default: personal policy, protocol floors, explicit 9435–9437 seven-day classification, pre-dispatch expiry of 30379/30398 CARRIED envelopes, duplicate inbox-wrap blanking, reaction deletion, and durable replay fences. Group DM signed seals are scrubbed and live sessions failed; verified physical erasure is scoped to ready Group DM jobs rather than every row deletion |
| [p2p-media-webtorrent.md](./p2p-media-webtorrent.md) | pictures and files in chat over WebTorrent: a phased plan, built to Phase 8 (the screens), with Phase 9's device runs and Phase 0's device and relay checks open, and an alternative to the Holepunch plan. A file is encrypted as Marmot's encrypted media specifies and seeded as a torrent of its ciphertext over WebRTC, under a new `webtorrent-v1` locator, with no public tracker and no DHT. The engine is libtorrent 2.1 through libtorrent-kmp, taken as a submodule and included build the way lightning-kmp-app is, and an in-app tracker on loopback relays its WebRTC offers to members only, as gift wraps over Nostr whose outer event is ephemeral, so relays forward them and keep nothing. A Blossom copy is optional, chosen per chat by each person, and doubles as the torrent's web seed. Covers why WebRTC rather than plain BitTorrent, why a group's policy must allow the new locator kind, kind 15 for NIP-17 rooms, why a file lasts exactly as long as its message, the work libtorrent-kmp needs first (libtorrent 2.1, a Windows build), and how it compares with Holepunch |
| [notes-to-self.md](./notes-to-self.md) | a private place each profile writes to itself, kept on every device it signs in on: a phased plan, built but for its device run and the lock (Giza has no app lock to ask for yet), and not behind a flag. A note to self is a NIP-17 message to your own key, in the room that already exists by accident. Covers why it is not kind 30078 or a Marmot group of devices, filing your own messages from another device by rumor id (in every room, not just notes), why notes do not disappear by default without syncing a setting, which relays keep them and how honest the screen is about that, a tick that means "saved", deleting by a kind 5 to yourself, notes stored on the device like any other chat, the lock and screen capture, and why a disappearing message from someone else cannot be saved into notes |
| [thread-screen.md](./thread-screen.md) | a message thread as a screen of its own, built in four phases; device checks and the notification tap remain. Back from a thread returns to the room's messages where the reader left them instead of leaving the room. Covers why the thread is a level of the room screen rather than a `NavHost` route (the shared view model, the detail pane), choosing side by side from the window breakpoint, saving the open thread and its draft, the back handler on every platform, keeping the transcript's place, and opening a room at a thread |
| [storage-security.md](./storage-security.md) | the current storage contract: orthogonal Room migrations through v68 and GZE2→GZE3, exact encrypted columns, XChaCha20-Poly1305 envelope and AAD row bindings, rollback anchors, the two-stage Group DM scrub ledger, stored-secret generation-CAS WAL cleanup, FROST publication markers, and verified checkpoint→VACUUM→checkpoint behavior |
| [nsec-sign-in.md](./nsec-sign-in.md) | signing in with an existing nostr key — the local-key flow and sign-in machine, plus the implemented NIP-46 `bunker://`/`nostrconnect://` and Android NIP-55 alternatives, unified `Identity.signer`, and encrypted device host-key seed |
| [npub-sign-in.md](./npub-sign-in.md) | signing in with only a public key — why read-only preview differs from a NIP-46/NIP-55 identity with `Identity.signer`, and the current `PhraseAttached` forget result |
| [multiple-profiles.md](./multiple-profiles.md) | several profiles on one device — credentials and switching, including NIP-46/NIP-55 identities whose remote subscriptions and encrypted device host-key seeds remain distinct from personal signing keys |
| [recovery-code-v3.md](./recovery-code-v3.md) | backing a new profile with a nine-block v3 recovery code instead of twelve words — built, phases 1–8. Covers why the code's 32-byte key is BIP39 entropy so that every code is also a 24-word NIP-06 phrase, why its words go in `seed.dat` and the code in a file of its own, why a typo is suggested and never applied, and why restoring ships before generating |
| [jvm-target.md](./jvm-target.md) | what desktop support cost, phased — why the native chain was already done, why an empty source set in our phoenix fork was the real blocker, and why DAO tests need none of it |
| [npub-profile-preview.md](./npub-profile-preview.md) | showing the person before a direct message is started from a pasted npub — a screen keyed by public key, what "found" means when a row can be a placeholder, and the current five-kind sync covering metadata, key package, 10050, NIP-65 relays, and the NIP-4E 10044 announcement |
| [material-design-conformance.md](./material-design-conformance.md) | what the M3 foundations require, with all nine phases built and decisions enforced through theme and audit guardrails. The final metrics are a dated Phase-8 snapshot; current counters come from `docs/scripts/m3-audit.sh` |
| [marmot-v2.md](./marmot-v2.md) | bringing the group layer onto the Marmot current profile after the quartz 1.15.2 bump — the nine rules that reach this app, room id versus routing id, nine phases from reading both profiles to publishing before applying, the rollout that retired the legacy KeyPackage slot, and skipped-key persistence now closed with prior-epoch verification still a separate boundary |
| [marmot-kmp.md](./marmot-kmp.md) | moving the group layer off quartz's engine and onto marmot-kmp, mls-kmp and crypto-kmp — the migration phases, group-state preservation, save behavior, and schema history, with the current **marmot 3.8.0 / quartz 2.38.0** cohort recorded in the supersession addendum |
| [marmot-core.md](./marmot-core.md) | the shared `giza-marmot-core` boundary used by `composeApp` and `giza-agent-bridge`: `GovernanceGate` and event/signature verification, `KeyedRoomPathParser`, `MarmotRoomIdentity`, `RetainedEpochAppGuard`, and the rule for which code belongs in the shared module |
| [agent-bridge-and-hermes.md](./agent-bridge-and-hermes.md) | operating `giza-agent-bridge` and Hermes provisioning: daemon CLI, JSON-lines Unix-socket IPC, profile reload, process locks and atomic durable state, relay bounds, governance/FROST approvals, the e2e relationship, NIP-98 provisioning, and always-on Hermes provisioning |
| [e2e-harness.md](./e2e-harness.md) | the multi-client end-to-end harness for real `BridgeProfileEngine` instances: hermetic in-memory scenarios, disposable or existing relay lanes, durable restarts, DKG/FROST and governed commits, and the macOS desktop smoke script |
| [quartz-mls-marmot-update.md](./quartz-mls-marmot-update.md) | the Magpie distribution update and living lock procedure: the current cohort is **marmot 3.8.0 / quartz 2.38.0 / MLS 1.7.0 / crypto 2.2.0**, with `magpie.frozenLock=true`. Earlier availability findings and phase results remain dated |
| [submodule-update-runbook.md](./submodule-update-runbook.md) | the living bottom-up submodule update procedure: clean worktrees, exact reviewed child commits, recursive initialization, native/platform builds, Magpie lock coherence, in-place upgrade validation, and separate built/JVM-tested versus device-validated evidence |
| [giza-wallet-removal.md](./giza-wallet-removal.md) | taking every wallet out of Giza, phased and built but for moving off the wallet library (7b). Covers why a Giza member declines a Bennu peer's wallet proposal instead of ignoring or signing it, why the wallet's kinds are retired rather than freed, why a recovery phrase stays as a key backup that has to derive the same npub and id byte for byte, and why the threshold crypto keeps the build tied to the wallet library until the last phase |
| [group-nostr-profile-and-posts.md](./group-nostr-profile-and-posts.md) | the group's nostr profile and posts ported from Curare: peer kind:0/1 handling, no relay-list port, no `NostrEvent` row from broadcast, and the later broadcast allowlist expansion to confederation 9430–9434 and inbox 10044/10050 |
| [group-inbox.md](./group-inbox.md) | NIP-4E on a group's npub (always on): threshold-1 inbox ceremonies require two admins initially unless a live inbox exists, 10044 announcements have canonical replay/refusal rules, signed replies carry bounded expiry, and recovery is capped at 512 rows/8 MiB per room, 4,096/64 MiB globally, and seven days. Covers threshold-ECDH/confederation routing, exact keys/tags, seal fallback, and manifest-secret resend requirements |
| [group-threshold-ecdh.md](./group-threshold-ecdh.md) | stock NIP-17 direct messages at a group's npub through threshold ECDH (always on): DLEQ proofs bind purpose, v2 partials carry `ref`/`have` with purpose-specific evidence and v1 dropped, proposers must be current admins, recipients are unique, and signed rumors carry bounded expiry. Covers relay fallback, conditional background sweeps, and the NIP-4E comparison |
| [group-stored-secrets.md](./group-stored-secrets.md) | storing an existing secret by trusted dealer (always on): deterministic dealing is blinded at deal time with `z` and `-z`, secret ids use `mantra/stored-secret/id/v1`, records commit to the opened deal hash, recovery fails after `n − t + 1` declines, and proposing as a stored nsec requires its share. Covers actual tags/statements, schema 62→63, memory limits, and admin-change enrollment/rotation still unbuilt |
| [group-nip46-bunker.md](./group-nip46-bunker.md) | a keyed group as a NIP-46 server and a person using a remote signer: separate transport keys, kind-24133 NIP-44 RPC, the group's `m/9420/0/0` `user-pubkey`, explicit quorum approval, fail-closed policy, pairing rotation/revocation, request/ceremony bounds, public `wss://` relays, unflagged controls, and NIP-46/NIP-55 login with encrypted device host-key seeds |
| [giza-app-icon.md](./giza-app-icon.md) | the sphinx icon on iOS, desktop and in the app, phased and built but for the checks on a mac, a phone and Windows — one master SVG and one generator for every raster, why the iOS light icon must carry no alpha channel, why its dark icon is transparent and its tinted one grayscale, the desktop installers and window that show Java's icon today, and why the mark's cutouts need no fill rule |
| [member-admin-promotion.md](./member-admin-promotion.md) | making a member an admin and back, built but for direct keyed-room admin leave, promotion with a share and demotion with a refresh (enrollment and share refresh are always on in all builds after PR #155 retired `ExperimentalFeatures`): every admin holds a share, every non-exempt commit needs the group's threshold signature, and a new room keeps `max(2, t)` admins subject to any higher persisted governance-marker floor. Covers the commit inside the group's signature, why only a non-admin member's own leave stays exempt, built step-down, and why a removed admin comes back as an admin when re-invited today |
| [admin-change-rotation.md](./admin-change-rotation.md) | an admin change carries its rotation with it: a phased plan, built but for its device session, in which the rotation that follows removing an admin, and the one before a first promotion, asks nobody, because the group's signature on the change already decided who is withheld, and in which admin changes and rotations take turns. Covers the five ways the two overlap today, a removed admin who keeps a live share among them, and the one check a device makes to take part unasked |
| [giza-library.md](./giza-library.md) | a phased plan, not started, to make giza-kmp the library that Giza, civil.ist, Curare and Mantra build on. Covers `giza-core` / `giza-ui` and a thin app, a `GizaHost` in place of renaming, registering kinds rather than forking, the kind-band collision with Mantra's NIP-30303, a one-time import for the two Bennu-lineage databases, porting each app's fixes into giza-kmp before it adopts, and the GPL question |
| [library/adopting.md](./library/adopting.md) | how a host app builds on giza-kmp: the submodule route that works today, `GizaHost`, the launchers, host kinds, screens and colours, what an Android host must keep (backups off), the canary job, and why published artifacts wait for Phase 1 |
| [giza-rebrand.md](./giza-rebrand.md) | forking Bennu as Giza under `mobi.giza` — what carries the name, what must not be renamed and why, why the desktop data directory changes first, and how the fork keeps merging from Bennu |
| [robust-group-admins.md](./robust-group-admins.md) | making every founding member of a robust group an admin of its room, on every device -- phased and built. Covers why the ceremony's participants are the founding set, why the description's derivation path rather than local `GroupKeyState` marks a keyed room, the Welcome that flags no admins, and finishing an invite that partly failed |
| [remove-convenient-groups.md](./remove-convenient-groups.md) | every group a member makes is robust -- phased and built, with the original three-person floor since lowered to two. Covers why a one-to-one chat is not a group yet takes no new members, the quorum rules that outlive `ChatRoomType`, and why a Bennu peer's convenient group is still joined |
| [group-name-braces.md](./group-name-braces.md) | a group's name is drawn as `{name}` and a confederation's as `{{name}}`, both stored bare. Built, phases 0-6, but for its device run. Why a confederation's signed name is never normalised, because two checks compare it byte for byte. Also: a phased plan, proposed and not built. Covers why the mark is cosmetic and not data, the split into `bare` for storage and `display` for drawing, every read of a room's subject sorted into drawn or logic, why braces are drawn first and storage changed after, the v55 migration that strips the old `&`, what Bennu and older Giza see once the bare name goes on the wire, the subgroup field framed in braces, and why a stored sentence carries the braces while no name column does, all three decided by the owner |

## Experimental feature defaults

`ExperimentalFeatures` has been retired: all previously flagged features (`shareRefresh`, `storedSecrets`, `confederation`, `groupDirectMessages`, `groupInbox`, `backgroundSync`, `hermesProfiles`) are always on in all builds. In-flight multi-device sync remains opt-in per profile via `DeviceGroupOptInStore`.

Start with the ceremony if you are new to this area; the Marmot notes all assume it.
Read the skipped-keys note before debugging any "the other device never got it"
report — it is silent, and it looks like every other kind of delivery failure. The
resend note is the manual recovery for it on a signing session, after the bounded
automatic unresolved-event replay described in its current addendum. The
sync note stands alone, and the dead-code inventory reads as a follow-up to it. The
batch-signing note is a phased plan that has been built: read it after the
derivation note, whose one rule is the same one it is built around. The member
chronicle note is a phased plan that has been built and now carries nothing --
the document kinds it was for are gone -- and its current addendum distinguishes
what a chronicle itself cannot give from the shares experimental enrollment and
repair can give. The
jvm-target note is unrelated to all of them: it is a build and packaging story.
The subgroups note is a phased plan that has been built; it assumes both
shared-key notes and reads as the ceremony's second half — what a group does
once it has a key, and what it can say about a group that does not yet.
The Material Design note's nine phases are built, and it is the
only one about what the app looks like rather than what it does; read the
jvm-target note first if you want to know why its adaptive-layout phase exists.
The nsec sign-in note is a phased plan that has been built; it inherits the
key-storage decision from the jvm-target note and drives the navigation state
machine `NavigationViewModel.processLocalAccount` implements, so read it with the
code open, and read its table of where the build chose differently first.
The npub sign-in note is a phased plan that has been built, and reads as that
plan's out-of-scope note answered: it takes the `Identity` type and the sign-in
machine as given and asks what an identity with no secret is for, before it asks
how to build one; read its table of where the build chose differently first.
The multiple-profiles note is a phased plan that has been built, and reads as the
third of the sign-in notes: it asks what happens when the device holds two
identities, and its first phase changes one rule the other two share — a seed's
key becomes a credential like any other — so read it with `StoredIdentity.merge`,
`SovereignWalletViewModel.switchToIdentity` and the startup screen open, and read
its table of where the build chose differently first.
The npub profile preview note is a phased plan that has been built, and is the
smallest of the plans: it changes the entrance to the direct-message flow and
nothing past it, so read it with `StartDirectMessageToNpubOrNip05Dialog` and
`ChatRoomMessagingViewModel.initiateNewChat` open, its four decisions before its
four phases, and its table of where the build chose differently first.
The Marmot v2 note is a phased plan that has been built, and is the largest of
them: it assumes the membership and derivation notes, takes the quartz 1.15.2 bump
as its Phase 0, and is ordered so that the phases that reach other clients come
before the ones that make the app's forks settle the way theirs do; read its table
of nine rules and its two constraints before any phase, and its table of where the
build chose differently before any of the code -- its first row, that a room's
profile picks its pipeline, is the shape of everything that follows, and its last
is the one fork the library cannot yet settle.
The marmot-kmp note is a phased plan that has been built, phases 0 to 9, and reads
as the Marmot v2 note's Phase 0 come round again: quartz took the engine out, so
the version the v2 work was built on is the last one that has it. Read the v2 note
first — this plan happens entirely on the current-profile side of its first row —
and read this one's two constraints before any phase: the group state already on
devices is what decides whether the move can ship at all, and Phase 4 is where it
is measured rather than argued. Phases 8 and 9 were not in the plan as written and
are the pair to read if you are changing when a group is saved or what the database
holds: 8 is where a sent message stopped rewriting the whole state, where the
ordering that decision hangs on is spelled out, and where the skipped-keys note's
diagnosis is corrected; 9 is the schema change 8 made necessary, opened from a
database at the version the app ships. What they do not claim is in the status note:
no manual upgrade of a profile with rooms that have real histories has been done, and
that is still the last check before a release.
The quartz-mls-marmot-update note is that plan's D2 come due, and is built but for a
mac and a release. Phases 0 to 5a and the Linux half of 6 and 7 are done. mls-kmp 1.4.0
(5b) waits for a release, Phase 6's iOS lock lines and the freeze wait for a mac, and
Phase 8 is the manual checks. Read it after the marmot-kmp note. Its headline is that the
code barely moved and the distribution did: the libraries are on Nostr + Blossom through
Magpie, and `gradle/magpie.lock` is now as much a part of the build as the catalogue.
Read its "What Magpie is" before touching either. Its Phase 3 has the one correction worth
knowing before reading a library's commit log as its release: mls-kmp drafted an epoch-0
repair and removed it before 1.3.1 shipped.
The ceremony-creation note is a phased plan that has been built. It reads as
the subgroups note's Phase 10 followed through to the screens: read it after
that phase, and its table of findings before any phase. Its second half
removes the nip30303 documents and leaves the member chronicle built but
carrying no kinds, so read it before building on the chronicle note.

The member-admin-promotion note is a phased plan built but for a keyed room's admin
leaving; its share work (Phases 8 and 9) is behind the experimental enrollment. It reads as
the Marmot v2 note's Phase 7 finished, and as the share-refresh note put to work: a
promotion is an enrollment and a demotion is a refresh. Read its three rules and its
headline before any phase. Its headline is the one idea the keyed-room half stands
on -- the commit travels inside the group's signature -- and its ship order says which
half can go out before enrollment leaves experimental.

The wallet-removal note is a phased plan that has been built but for its Phase 7b.
It is how Giza came to keep no wallet: read its constraints and its decisions
before any phase, and its table of where the build chose differently before the
code. It reads as the rebrand note's D1 and D2 tested: one network shared with
Bennu, whose members still bring wallets into rooms Giza is in.

## Retired

The following documents are historical records rather than living specifications. Their
dated phase results are preserved, including any unfinished device-validation caveats.

| document | covers |
|---|---|
| [confederation.md](./retired/confederation.md) | a group made of groups: a phased plan, built behind a flag that is off in release but for its device run and the room's governance. Agreeing to form (Part A), the key ceremony and room (Part B), and the confederation signing its profile, posts and charter (Part C). Groups with a public nostr profile propose, accept or reject a confederation in public, an acceptance carries the group's admins sealed to the coordinator in a way every signer recomputes, and the confederation's DKG and Marmot room follow. Covers why the public events are regular kinds, why nothing can be encrypted from or to a group's npub, how the coordinator is kept from substituting a roster, and why everything after the agreement waits on upstream publishing the distributed rounds. Its coordinator and its public statements have since been replaced (confederation-without-coordinator.md) |
| [confederation-submodule-update.md](./retired/confederation-submodule-update.md) | the dated submodule update that carried bitcoin-kmp's distributed confederation API through secp256k1-kmp, lightning-kmp and lightning-kmp-app into Giza, with the bottom-up build and validation record |
| [ceremony-creation.md](./retired/ceremony-creation.md) | one place to start a key ceremony — how joining a subgroup's ceremony opened a second one for the parent room, the screen that showed a ceremony and offered to start one in the same button, and the removal of the nip30303 documents, whose kinds collided with the ceremony's, leaving the member chronicle with nothing to carry and nothing to say |
| [nip17-multiple-ceremonies.md](./retired/nip17-multiple-ceremonies.md) | the same people making more than one group: a phased plan, built except for its device run. A second group over the same members used to land in the first one's NIP-17 room, find its finished ceremony and hand that back; now each group is its own named ceremony in that room, and the room's details list them. Covers why the NIP-17 room is where a group's ceremony is held rather than the group, the fold that blocks a second ceremony and the one that should replace it, why a second ceremony must carry its own name, why the room is not renamed, why one host key per member across ceremonies needs a test before anything relies on it, and the half-dozen reads of "the room's ceremony" that pick the newest |
| [member-chronicle.md](./retired/member-chronicle.md) | handing a member added after the work was done the group's signed record — why its document events are no longer on the wire, why the room's id is enough to verify them, and why experimental enrollment and automatic replay now cover gaps the chronicle itself does not |
| [dead-code.md](./retired/dead-code.md) | code in the sync and relay stack that nothing calls, why each piece is still there, and which of it is a bug rather than a leftover |
| [dependency-update.md](./retired/dependency-update.md) | moving everything else in the catalogue to its newest stable release, phased and built but for a mac, devices and pushing the submodule branches — why the libraries go first and need no newer Kotlin, why AGP and Kotlin can only move down the whole submodule chain at once, the material3 alpha that was built for an older Compose than the app's, and what has to keep opening on a device afterwards |
| [submodule-refresh.md](./retired/submodule-refresh.md) | the dated bottom-up refresh that carried reduced v2 FROST enrollment through the nested secp256k1-kmp, bitcoin-kmp, lightning-kmp and app chain; reusable worktree, branch, build, and fast-forward procedure with its point-in-time hashes retained as history |
| [member-row-actions.md](./retired/member-row-actions.md) | every member row but your own offers every action that applies to that member, and an action you can't take now opens a screen saying what stands in the way and what would change it — phased and built. Covers the twelve reasons an action is refused today, why an unavailable item is marked rather than disabled, and why the explanation screen recomputes its reason instead of carrying it |
| [group-name-prefix.md](./retired/group-name-prefix.md) | a group's name starts with `&` rather than `#`: a phased plan, built, and superseded by group-name-braces.md, which draws the mark instead of storing it. Covers why `#` collides with hashtags in this app, the one idempotent rule that accepts both marks and writes `&`, why rooms that already exist are renamed on each device rather than by a commit their quorum would have to sign, the v52 migration, why a certified name is normalised where it is shown but left verbatim where somebody is asked to sign it, and why `&` goes on the wire too, where Bennu peers see it, which the owner decided |
| [remove-founding-admins-card.md](./retired/remove-founding-admins-card.md) | taking out the "Founding members aren't admins" card, its repair and the Welcome line behind it -- phased and built. Covers why a founder missing from the policy stopped meaning a fault once admins could be demoted, why the check cannot be taught the difference, and why the retired caption type stays |

[retired/](./retired/) holds the notes on Bennu's wallets -- the group's on-chain
wallet, its guardians and the subgroup wallet policy, members' guarded wallets, the
standalone Electrum client and the group Lightning wallet with its remediation
plans. Giza removed all of them ([giza-wallet-removal.md](./giza-wallet-removal.md)).
They are kept because they are the only account of what a Bennu member in a shared
group is doing, and of the kinds Giza now declines.
