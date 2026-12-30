# Two of the device's profiles in one group

**Agreed 2026-12-29: the split (D1), with slice 0 now.** Slice 0 is on `lib/welcome-other-profile`; slice 1 is built on `lib/sessions-per-profile` (schema 77); slices 2–5 are not built. The largest port in
[giza-library.md](./giza-library.md) Phase 9a (row 1), from Mantra, which built it at its schema
24 → 26. Written against `origin/giza` 9562ba1a (schema 74) and Mantra `mantra` 314eed6d.

## The problem

[multiple-profiles.md](./multiple-profiles.md) shipped the switcher, so a device can hold several
profiles. Its *Out of scope* names what follows: one of them can invite another into its own
group, and the database has room for one of them.

- **The room.** `ChatRoom`'s key is the group id, and `userPublicKey` says whose it is. A Welcome
  for a room another local profile holds is ignored without a word
  (`NostrDao.kt:1205`, "a room this device holds already ignores a welcome"). The invitee never
  joins, and the inviter's device thinks the invite landed. If the holder had *deleted* the room,
  `findChatRoomById` skips it and the upsert takes the row over, history and all.
- **The ceremonies and sessions.** Their ids are minted by the coordinator and travel on the wire,
  so two local participants share one row:
  - `DkgSession` (`@PrimaryKey id`). `ChillDkgRitualManager.kt:537` returns the first profile's row
    to the second, which then runs the ritual with the first one's host key and randomness, and
    ends holding its share. A founding ceremony runs in a NIP-17 room, where no Welcome guards
    anything. Mantra fixed this one (`3c8489ad`, its schema 22, later renumbered 24).
  - `FrostSigningSession`, `ShareRefreshSession`, `ShareRepairSession`, `InboxKeyCeremony`: the same
    shape, keyed by the wire id alone, each with a `userPublicKey` column that the key ignores.
    **Mantra did not fix these.**
- **The sender ratchet.** `MarmotSenderRatchet` is one row per room. It is per leaf. Two profiles
  sharing it could send two messages under one generation, which reuses an AEAD key and nonce.

## D1 — membership becomes a row; the room keeps its key

Two shapes were open:

| | re-key `ChatRoom` by `(id, userPublicKey)` | split out `ChatRoomMembership(chatRoomId, userPublicKey)` |
|---|---|---|
| named by | multiple-profiles.md, as "the real fix" | Mantra, which built it (`4cba5b9a`, `024e44c2`) |
| the 28 tables with a foreign key to `ChatRoom` | each gets a composite key and a rebuild | none change |
| group-wide data (`GroupSignedEvent`, `GroupKeyState`, `GroupInbox*`, `GroupDm*`, `Participant`, `MarmotRouting`) | copied per profile, or loses its cascade | stays one copy, which is what it is |
| `GroupSignedEvent`, keyed by its event hash | cannot carry an owner at all | needs none |
| Mantra's import (9e) | translated | lands as it is |

**Proposed: the split.** Of the 28 tables with a foreign key to a room, 21 carry no owner, and most
hold the group's work rather than a member's. A member's part of a room is a few columns, so that is what moves.

## D2 — what moves to the membership

| moves to `ChatRoomMembership` | stays on `ChatRoom` |
|---|---|
| `mlsGroupState` (still sealed, D5), `initialGiftWrapPayloadId`, `joinedGroupAt`, `leftGroupAt`, `chronicleRequestedAt`, `viewedAt`, `deletedAt`, `lastReadMessageId`, `notifications`, `disappearingNoticeShownAt`, `disappearingMessageSecs` | `id`, `subject`, `description`, `createdAt`, `updatedAt`, `savedAt`, `parentChatRoomId` (until the lineage port takes it), `blossomServerUrl` |

`ChatMessage.isUserMessage` is a reader's boolean on a row the group shares, so it flips between
profiles. It becomes `senderIdentity`, backfilled from the membership, as Mantra's 25 → 26 did.

## D3 — the sessions are a profile's

`DkgSession`, `FrostSigningSession`, `ShareRefreshSession`, `ShareRepairSession` and
`InboxKeyCeremony` are keyed `(id, userPublicKey)`. Their children follow: `DkgParticipantMessage`,
`KeyShareGeneration`, `FrostSigningItem`, `FrostSignerMessage` and the ceremony messages each gain the
owner in their key and a composite foreign key. Every DAO read by session id takes the profile. The
one exception, as in Mantra, is a public value that is the same on every row (a ceremony's
threshold key). `InboxKey` already carries the owner in its key; `StoredSecret` and `InboxSigning`
do not, and are listed under slice 1 as built.

## D4 — the crypto state is a membership's

`MarmotSenderRatchet` is keyed `(chatRoomId, userPublicKey)`. `MarmotRetainedEpochSecret` stays the
group's: an epoch's secrets are the same for every member. The engine's in-memory managers are keyed
by routing id, which holds while one profile's engine runs at a time, and a switch is a restart
(multiple-profiles.md, Phase 2). Slice 3 checks background sync before relying on that.

## D5 — the sealed state moves without being opened

`mlsGroupState` is sealed under the AAD `("ChatRoom", "mlsGroupState", room.id)`, and a SQL
migration cannot open it. Mantra never had to, because it stored the state in plain text. The
membership keeps the old AAD, label and all: it is still the room's state, bound to the room's id.
So no re-sealing pass is needed. A second profile's state goes under the same AAD. That is safe,
because the row's key keeps the two members' states apart, not the AAD; the AAD only stops a state
being moved to another room.

## Slices

Each slice is its own PR, its tests shown failing first. Schema numbers are the next free ones as
each lands.

| # | slice | schema |
|---|---|---|
| 0 | **Refuse loudly, now.** A Welcome for a room another local profile holds, deleted or not, is refused, with a line in the holder's room naming the inviter, the invitee and the holder (Mantra's `679d5249`). Slice 4 replaces the refusal | none |
| 1 | **Built** (`lib/sessions-per-profile`, schema 77; 75 went to the read-path indexes and 76 to subgroup lineage). The sessions are a profile's (D3), with two-profiles-in-one-session tests for the founding ceremony, FROST signing and a share refresh; share repair and the inbox-key ceremony are keyed the same way but have no such test yet | +1 |
| 2 | The membership row (D1, D2, D5): one table rebuild with foreign keys off, through-Room migration tests on a real v74 file, and `ChatRoomDao` reads that hand back a member's state | +1 |
| 3 | The engine and screens read the membership: `RoomMlsGroupStateStore` by owner, the ratchet (D4), about 113 `findChatRoomById` callers and 65 `.mlsGroupState` reads | +1 |
| 4 | The second profile joins: the Welcome branch asks for this profile's membership, not whether the room exists, and `SiblingRoomMaterializer`'s two refusals do the same. First `StoredSecret` and `InboxSigning` take the owner (see slice 1 as built) | +1 |
| 5 | `senderIdentity` (D2) | +1 |

### Slice 1 as built

- **Keys.** The five sessions are `(id, userPublicKey)`. Their children, the key-share generations
  and rosters, `ConfederationSigning`, `ShareRefreshConfirmation` and `FrostSigningSessionLedger`
  carry the owner in their key; every child with a parent has a composite foreign key.
- **Reads.** Every DAO read by session or room names the owner. The exceptions name no state:
  `getCeremonyThresholdPublicKey` (public, the same on every row), and `getOwnersOf` /
  `getOwnersOfSession` / `getAwaitingBindingForKey`, for what the group decides as a whole -- a
  signed key state, a scrub, a binding, payload retention -- which each profile then applies to its
  own rows. `completedKey` and `canSign` take the asking profile, as in Mantra.
- **Who asks.** A repository reads and approves as its `activeIdentity`. Never as the key a host
  seed derives: a remote signer's seed is device-local, and a local identity that was once remote
  keeps it, so neither is the profile's key (`DkgApprovalAsTheProfileJvmTest`).
  Engine code holding a room and no profile uses the room's holder, `chatRoom.userPublicKey`,
  which is the profile while a room has one (slices 2–3 replace it with the membership).
- **Migration 76 → 77.** Backups by `CREATE TABLE ... AS SELECT` first, so no cascade can reach a
  row; each child takes its parent's owner, and one with no parent is dropped. A ledger row whose
  session was already gone keeps `''`, so it still diverges. Sealed secrets keep their AAD.
- **The ledger digest** stays over (`sessionId`, `stateAuthMac`), ordered by both, so a migrated
  file's epoch MAC still verifies; the cold-open check compares sessions and ledger owner included.
- **Not yet the profile's.** `StoredSecret` is keyed by its id alone, so a second profile in the
  same deal finds the first one's row and stores no share of its own, and an acknowledgement pairs
  the caller's holder row with the row owner's share. `InboxSigning` is keyed by its session alone.
  Sealed-secret AADs name a row by its old wire identity, without the owner. None of this is
  reachable while a room has one local profile; all of it must be the profile's before slice 4 lets a
  second one join.
- **Governance follow-through** runs as the active profile over every proposal on the phone. A
  rotation owed after an admin change is left for the room holder's own pass, since rotating as
  anyone else failed and marked it done for good, and the running-refresh count it waits on is
  that profile's.
- **Import.** `LegacyImportPlan.Default` is unchanged: no column changes meaning. A source whose
  session children carry no owner (every Bennu-family v74) has each take its imported parent's.

At slice 2, the import (#191) gains a line for `ChatRoomMembership` in `LegacyImportPlan.Default`.
Mantra's v26 then lands with its memberships, and Curare's single-owner rooms become one membership
each.

## Tests that prove it

- Two profiles on one device in one Marmot group: each sends, receives and advances an epoch, and no
  state crosses over.
- Two profiles in one founding ceremony (NIP-17): each ends holding its own share.
- Two profiles in one signing session: each contributes its own nonce, and neither reuses a ratchet
  generation.
- A v74 file with rooms, sessions and every child table, migrated through Room, then checked with
  foreign keys on: nothing cascaded away.
- One profile leaves; the other keeps its membership, history and state.

## Not in this plan

- A NIP-17 DM between two of the device's own profiles. Both sides derive the same room id from the
  same member set. The membership row makes it representable, but whether to allow it is a separate
  question.
- A database per identity ([multiple-profiles.md](./multiple-profiles.md), appendix). Still
  rejected.

## Built once already, on Giza's engine

Mantra's integration branch (`claude/giza-kmp-integration-plan-9ddbe1`, its `docs/giza-to-mantra.md`
Phase 2) moved Giza's marmot-kmp engine onto the membership row: `MembershipMlsGroupStateStore(database,
userPublicKey)` in place of `RoomMlsGroupStateStore`, with the `MarmotRouting` lookup unchanged; the
sender ratchet keyed `(chatRoomId, userPublicKey)`, where `SenderRatchetPersistenceJvmTest` gains a
two-profile case; and `policy = MarmotGroupPolicy` at `ChatRoomMembership.toMlsGroup`, which restores
every legacy room. Slices 2–3 start from that code, not from Mantra's `mantra` branch.

## Estimate

Mantra's version touched three migrations, and 26 files for the ceremony half alone. Giza has more
features over the same tables: confederations, inboxes, share refresh and stored secrets. Slices 1–3
are each a week or more; 0, 4 and 5 are days.
