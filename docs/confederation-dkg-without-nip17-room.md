# The confederation's key ceremony without its NIP-17 room

A report on one question: **can a confederation be formed without the NIP-17 room its key ceremony
runs in today**, with the ceremony's rounds carried between groups by their inboxes (NIP-4E, the
group-to-group messages the statements already use) and each group's admins coordinating in their
own group?

**Short answer: yes.** Nothing in the ceremony needs the room. The room is a transport and a place
to write lines, and every piece that would replace it has already been built for the
confederation's signing ([confederation-room-removal.md](./confederation-room-removal.md)): signed
events that anyone can carry, envelopes sealed to group inboxes, admins who take turns carrying them,
and a store of what was heard that does not depend on a room. The ceremony is a better fit for that
transport than signing was. Every person in the ceremony is an admin who reads their group's inbox,
so nothing has to be carried back into a room, and every step is rebuilt from stored messages, so the
extra hop costs time and never correctness.

There is one real obstacle, and it is size, not protocol. A round of dealings is far larger than
anything the bridge carries today. A whole group's dealings in one envelope do not fit under NIP-44's
plaintext limit, or a relay's event limit, once a confederation has more than about sixty roles. The
bridge has to learn to split envelopes by bytes, not by count.

What the question cannot mean is the groups doing the *cryptography* among themselves, with each
group's admins producing one combined contribution for the group. Upstream's DKG has every role deal
on its own, under its own host key, and every device needs every dealing whole. What a group's admins
can do together is move their group's messages. They cannot merge them. See *The constraint*, below.

Written against `24991e1c`, on 2026-11-23. **A report, since implemented** by [confederation-dkg-inboxes.md](./confederation-dkg-inboxes.md), Phases 0 to 8 but for the device run. Where the build chose differently it says so there; the budget is 26,000 bytes, not 32 KB. It proposes phases at
the end in the repository's usual shape, for the owner to take up or not. The phased plan that implements it
is [confederation-dkg-inboxes.md](./confederation-dkg-inboxes.md). Paths starting `K/` are
under `composeApp/src/commonMain/kotlin/mobi/giza/compose/`.

Read [confederation-without-coordinator.md](./confederation-without-coordinator.md) first, for the
ceremony as it runs now (D8 to D10), then
[confederation-room-removal.md](./confederation-room-removal.md), whose bridge this report reuses.
[group-inbox.md](./group-inbox.md) covers the inboxes.

---

## What the NIP-17 room does today

Traced through the code at `24991e1c`.

**The room is made on join.** `ConfederationRitualManager.join` calls
`createNip17ChatRoom(userPublicKey, plan.people − me, subject = name)`
(`K/managers/ConfederationRitualManager.kt:209-213`). Its id is derived from the set of people, so
every device makes the same room without anyone choosing it (coordinator-free D8). Before that,
`ensureProfiles` writes a placeholder profile for every stranger in the roster, because a NIP-17
room's members are foreign keys onto `Profile` (`:662-675`).

**It does five jobs:**

| job | where | what it really needs |
|---|---|---|
| sending a round | `broadcast` (`:595-626`) queues one `GiftWrapPayload` p-tagged to every other person; the NIP-17 pipeline wraps it once per person, to each person's own 10050 relays | a way to get one person's message to every other person, authenticated as theirs |
| receiving a round | `NostrDao`'s gift-wrap branch for `ConfederationRitualEvents.isRitualKind` makes or finds the room from the p-tags and calls `process` (`K/database/dao/NostrDao.kt:1095-1125`) | routing an inbound message to the manager |
| holding what came before joining | `replayStoredMessages` reads `GiftWrapPayload` by kind, **from any room** (`:629-639`) | a store of heard ceremony messages, keyed by ceremony |
| the transcript lines | `announce` writes started, failed and complete lines into the room (`:642-655`) | somewhere a person sees the ceremony move |
| saying what the room is for | `proposalOfRoom` (`:172-177`) feeds `keyCeremonyOfRoom`, the room's banner linking to the proposal (`K/database/repository/DatabaseChatRepository.kt:405-414`); confederation-profile.md D10 closes the room's composer once the ceremony ends | nothing, once there is no room |

**And it is tied into storage.** `ConfederationCeremony.chatRoomId` is a foreign key onto `ChatRoom`
with `ON DELETE CASCADE` (`K/database/model/ConfederationCeremony.kt:28`). `resumeRunning`, `abandon`
and `join` look the room up and return **silently** without it (`:193`, `:249`, `:257`), which is
the same failure confederation-room-removal.md found in signing: take the room away and nothing fails
out loud.

**Only the transport is NIP-17's.** `advance` is a pure function of `ConfederationCeremonyMessage`
rows (`:350-492`), and `record` takes any `Event` with a pubkey it can trust (`:294-341`). The
cryptography never sees the room. Only `broadcast`, `replayStoredMessages`, `announce`, the room
lookups and the foreign key do.

### What the rounds carry, and who may read them

| kind | from | content | secret? |
|---|---|---|---|
| 30381 | each person | a host public key per role, a 32-byte seed contribution, the attestation, the statement ids it was built from | no |
| 30382 | each person | per role: a `DealerRecord`, signed by the role's host key, and the evaluation vector, one `ciphertext32` for every role | **the vector is**, but it is already encrypted: each entry is padded by an ECDH between the dealer's ephemeral key and the recipient's **host key** (upstream §6.2, §7.1) |
| 30384 | each person | per role: an authorization of the genesis, plus the hash of the broadcast this device computed | no |
| 30385 | each person | per role: an acknowledgment | no |
| 30387 | anyone in the roster | failure or abandonment, with a reason | no |

Every person's message is **the same bytes for every recipient**. The NIP-17 room sends one rumor
gift-wrapped `P` times. It does not send `P` different messages. So the room's encryption is not what
keeps the shares secret. The host-key pads do that, and they work over any channel. All the room adds
is that only the roster's people see the round at all, plus an author for each message (the seal,
signed by the person's nostr key). That author is what binds a host key to a person in the 30381.

---

## The constraint: the groups can carry, not combine

The user's framing has each group's admins "coordinate with each other in their own respective
groups". It is worth being exact about what that can and cannot mean, because the signing work ran
into the same wall (confederation-room-removal.md, *The constraint that shapes the plan*).

Upstream's nested DKG (§7) has **every role deal individually**:

- each role draws its own random polynomials and publishes a `DealerRecord` with its outer and inner
  commitments, a proof of possession, an ephemeral nonce, the digest of its evaluation vector, and a
  BIP340 signature by **its own host key**;
- the broadcast (`coordinatorStep1`, which every device now runs itself) lists **one record per role
  in roster order** and sums the vectors;
- each role checks every record's signature and every digest before it authorizes anything.

So a group cannot pre-combine its admins' dealings and send one. The ciphertexts would add up
(they are homomorphic), but every dealer's `evaluation_digest` and `record_signature` cover that
dealer's own vector, so a pre-summed vector verifies against nobody's record. A group dealing as one
entity, with its existing FROST shares running a threshold dealer, would be a new protocol upstream.
It is not a transport choice (*Appendix*).

What a group's admins *can* do together is what they do for signing: gather their group's messages
in the group's own room and carry them across as one batch per group, so that a round costs one
envelope per group instead of one per person.

Sending each round as the **group's** sealed word, with a seal signed by the group's FROST quorum the
way statements are, is possible and not worth it. It would put `t_g` approvals behind every round of
every group, four rounds deep, to sign values that each person already signs as themselves. And the
host key it would vouch for belongs to a person, not to the group. The coordinator-free plan rejected
the same thing for the coordinator's messages (*The two questions*).

---

## Three ways to move a round

`P` is the number of people in the roster, `N` the number of groups, `c` the number of envelopes a
group's round splits into (1 unless it is a dealings round of a large confederation; see *Size*).

| | **today**: the NIP-17 room | **A. direct to inboxes**: each person seals to every group's inbox | **B. the bridge**: each person writes into their group's room, and an admin carries the batch to every inbox |
|---|---|---|---|
| wraps per round | ≈ `P²` | `P × N` | `N² × c`, plus `P` MLS messages |
| 3 groups of 3 (`P` = 9) | 81 | 27 | 9, plus 9 MLS |
| 12 groups of 5 (`P` = 60) | 3,600 | 720 | 144 × c, plus 60 MLS |
| relays it touches | every person's own 10050 | every group's 10050 | every group's 10050, and each group's Marmot relays |
| who sees a round | the roster | the roster | the roster; and **each group's members** see their own group's admins' messages in their room |
| extra delay per round | none | none | one MLS leg, plus `k × 20 s` when the first carrier is away |
| new machinery | — | a person-to-inbox send (the bridge's `carryOut`, without the room) | the bridge, generalised to ceremonies |
| needs personal 10050s and stranger profiles | yes | no | no |
| one transport with signing | no | no | **yes** |

### Why A works for the ceremony when it did not for signing

confederation-room-removal.md D2 turned down "every message straight to every group's inbox, as a
person" for two reasons: the wraps, and **demoted founders**, whose devices lose the inbox key
(`GroupInboxManager.forgetIfNotAdmin`) and so could not read the rounds. The second reason does not
apply to the key ceremony. Its roster *is* the groups' admin lists, and `eligibility` refuses to join
if any group's admins have changed since it accepted (`:138-146`). So at the time of a ceremony,
**every person in it is a current admin** of each group they hold a seat in. A person can seal to
every inbox and read their own group's inbox.

### Why B is still the recommendation

- **It is one transport.** A formed confederation already depends on the bridge for everything it
  signs. Forming one through the same path means one set of carriers, turns, envelopes and tests,
  instead of the ceremony keeping a transport nothing else uses.
- **It is the user's design.** Each group's admins see one another's rounds in their own room, and
  one of them carries the group's part across.
- **It is the fewest wraps**: `N²` against A's `P × N`, which is a factor of the group size (five
  times fewer at five admins a group). A dealings round is the largest message the app sends, so
  that factor matters most where the bytes are.
- **The delay costs nothing here.** Signing had to cross while nonces sat in memory, so the bridge
  waits twenty seconds and not ten minutes. The ceremony persists everything: dealer seeds until they
  are dealt, every message as it arrives, every step re-derived on resume. A slow carrier makes a
  ceremony slower. It never makes one fail.
- **Equivocation becomes provable.** Today a person who sends two different dealings sends them in
  deniable NIP-17 seals, and the mismatch is caught only by the broadcast hash in the 30384 ("…
  received different dealings than this device did", `:438-441`), with no evidence that can be shown
  to anyone else. Under B every message is signed by its author, so two different messages for one
  round from one person are a transferable proof, and the screen can name that person and show it.

A is the right fallback (*D4*) and the right choice if the owner would rather not have members who
are not admins see their admins' ceremony messages (*D7*).

---

## Proposed decisions

### D1. The ceremony's rounds are signed events, carried

Every 30381, 30382, 30384, 30385 and 30387 is signed with its author's nostr key, as signing messages
have been since confederation-room-removal.md D3. It is never published. It names its ceremony,
proposal and attempt, as today, and drops its `p` tags, since it no longer goes to people.

`record` keeps its rules (one message per person per kind, one value per role, a failure only from
someone in the roster). It applies them to `event.pubKey` once the signature verifies. The 30381's
binding of host keys to a person now comes from that signature, not from a seal.

### D2. A role holder writes into their seat groups' rooms; admins carry, by the existing turns

As confederation-room-removal.md D2 and D4, unchanged in shape:

- **Out.** A person's round goes into the Marmot room of each group they hold a seat in, inside a
  ceremony envelope (D3). An admin of that group who holds its announced inbox key carries the waiting
  messages to every member group's inbox, its own included, at `k × 20 s` by their place among the
  group's admins. The group's own copy coming back through its inbox marks the messages crossed on
  every other admin's device.
- **In.** Not needed. Every seated person is an admin and reads the group's inbox, so the bridge's
  carry-in rule (`seated.all { it in admins }`, `K/managers/ConfederationBridge.kt:112`) already
  sends nothing.
- **Carriers need not have joined.** A carrier works from the *basis* (`basisFor(proposalId)`), which
  every admin of every group holds once the proposal is accepted (coordinator-free D7). It does not
  work from a ceremony row, which exists only after its owner joins. Today's
  `ConfederationSigningManager.held` keys the bridge on a formed confederation (`:88`, `:109`, `:163`),
  so the bridge needs a second scope: a running ceremony, keyed by its proposal.

A person in two groups writes into both rooms, and both groups' carriers may carry the same event.
Messages are filed with `OnConflictStrategy.IGNORE` by event id, so the second copy changes nothing,
as `ConfederationSharedSeatsSigningJvmTest` already shows for signing.

### D3. Its own envelope kind, for the ceremony's expiry

The ceremony and signing expire on different floors: `CEREMONY_FLOOR` is seven days ("a DKG round has
no resend"), and `SIGNING_FLOOR` is one day (`K/nostr/DisappearingMessages.kt:58-85`). `classOf` is a
function of the kind, so the ceremony needs **its own envelope kind**, a sibling of 30398, in
`CEREMONY_KINDS`. Phase 0 picks the number, as it picked 30398. 30380 and 30383 are retired and should
stay retired. 30386, 30388 and 30389 are named in confederation.md for things not built.

`ProtocolRetention` gets the rule `ConfederationSigningHeard` has: a heard ceremony message is
released once its ceremony is complete or failed on this device, or after the ceremony floor when
there is no ceremony here at all.

### D4. Envelopes split by bytes

The bridge caps an envelope at `MAX_CARRIED` = 256 **events** (`ConfederationBridge.kt:143`). A
signing round is small, so the cap was never reached. A dealings round is not small (*Size*). The
sweep has to fill envelopes up to a **byte** budget and send several when one would overflow. Phase 0
sets the budget. The arithmetic below puts it near 32 KB of carried events; measured, it is 26,000 bytes, because NIP-44 pads each layer in steps ([confederation-dkg-inboxes.md](./confederation-dkg-inboxes.md), Phase 0).

A single event larger than the budget cannot be carried at all. Such an event is one person's 30382
for several seats in a confederation near `MAX_ROLES`. It would also fail today, since a NIP-17 wrap
has the same limits. Phase 0 measures where that line is, and the propose screen should refuse a
roster past it, saying why, as it already refuses a thirteenth group.

**Fallback to A.** If a person's message has not crossed for their group after every admin's turn
has passed, the author's own device seals it directly to every inbox. The author is an admin and holds
the key. One person away then delays their group by a few turns and never stops the ceremony.

### D5. A store of heard ceremony messages, and no room

- `ConfederationCeremonyHeard`, the ceremony's twin of `ConfederationSigningHeard`: every ceremony
  message this device has heard by any path, signed, keyed by event id, with the ceremony id, kind and
  author. `replayStoredMessages` reads it instead of `GiftWrapPayload`.
- `ConfederationCeremony.chatRoomId` and its foreign key go. Nothing about a ceremony hangs off a room.
  `join`, `abandon` and `resumeRunning` stop looking one up, and a seat group whose room this device
  does not hold is said out loud, not returned from silently.
- `ensureProfiles` goes with the room. The ritual screen names people through
  `ConfederationManager.nameOf`, which does not need a placeholder row.

### D6. The lines go into each seat group's room, and the screens carry the rest

As confederation-room-removal.md D9: `announce` writes its started, failed and complete lines into
the room of each group the person holds a seat in, written by each device for itself, never sent. A
line opens `ConfederationRitualScreen`, which already has the join, the waits by name, **Try again**
and abandon, and needs no room. `keyCeremonyOfRoom`, `proposalOfRoom`, the `KeyCeremonyBanner` and
confederation-profile.md D10 (closing the room's composer) all go, since there is no room to describe.

The ritual screen gains one thing it never needed: for a group whose messages for the current round
have not crossed, "Waiting for an admin of Agora to send its messages on". Today a wait could only
be on a person.

### D7. Who sees the rounds

Under B, the members of a group who are not admins see their own admins' ceremony messages in their
group's room. They see host keys, a seed contribution, ids of statements, dealer records and
**ciphertexts padded to host keys they cannot open**, plus authorizations and acknowledgments. None of
it is secret, and none of it names another group's admins. The other groups' envelopes arrive only in
the inbox, which those members do not read. They already see, through their own group's signing
sessions, that their group accepted a confederation (coordinator-free D6).

What relays see gets better. Today every wrap p-tags a person, so a relay can watch the same sixty
npubs get bursts of gift wraps at the same moments, four times over. Under B the wraps go to the
groups' npubs, `N` of them.

If the owner would rather members who are not admins see nothing at all, A does that, at `P × N` wraps
a round.

### D8. A join needs this device to hold the group's inbox key

The ceremony now reads its rounds through the inbox. `eligibility` therefore adds
coordinator-free D6's first check: this device holds the announced inbox key of every group its owner
has a seat in ("This device can't read the groups' messages yet"). An admin promoted just before the
proposal, whose rotation has not reached their device, is told so instead of waiting forever.

### D9. The NIP-17 branch goes, and the rooms on devices are cleaned up carefully

The feature has never been on in a release, so there is no peer to stay compatible with. `NostrDao`'s
gift-wrap branch for ritual kinds is removed, and a ritual kind arriving in a gift wrap is dropped with
a warning.

**Careful with the migration.** A ceremony room's id is `deriveChatRoomId(people)`, the id of
**any** NIP-17 conversation among exactly those people. If the founders also have a plain group chat
among themselves, it is the same room. The migration must delete only the ceremony's
`GiftWrapPayload`s and lines. It may delete the `ChatRoom` row only when nothing written by a person
remains in it. confederation-room-removal.md did not have this problem: a confederation's Marmot room
id could only ever be the confederation's.

### D10. Behind both flags

`ExperimentalFeatures.confederation` and `ExperimentalFeatures.groupInbox`, as every confederation plan
since the coordinator went. The inbox is already a precondition for taking part (coordinator-free D5),
so this adds no requirement a group does not already meet.

---

## Size

The bridge's only real risk. Per role, a 30382 is hex-encoded, so twice:

```
DealerRecord  ≈ role id + 4 + 33·T + Σ_g (4 + 33·(t_g − 1)) + 64 (pop) + 33 (nonce) + 32 (digest) + 64 (sig)
vector        = 32 · R                            R = roles across every group
on the wire   ≈ 2 · (record + vector)
```

| confederation | roles `R` | one role's 30382 | one group's dealings round |
|---|---|---|---|
| 3 groups of 3, `t_g` 2, `T` 2 | 9 | ≈ 1.4 KB | ≈ 4 KB |
| 12 groups of 5, `t_g` 3, `T` 7 | 60 | ≈ 6.4 KB | ≈ 32 KB |
| 12 groups of 10, `t_g` 6, `T` 7 | 120 | ≈ 12.6 KB | ≈ 126 KB |

**The limits it meets:**

- **NIP-44 v2 encrypts at most 65,535 bytes of plaintext.** The seal encrypts the rumor and the wrap
  encrypts the seal, so the rumor is limited twice.
- **A relay's event limit**, commonly 64 KiB. Each layer of NIP-44 is base64, so a wrap is about
  1.8 × its rumor, and a rumor past about 36 KB makes a wrap a relay may refuse.
- **Marmot's decoder bound**, 64 KiB on a whole application payload (`MarmotJson.MAX_INPUT_BYTES`, as
  `ChronicleEvent.MAX_PAGE_BYTES` records). One person's 30382 into their group's room is at most a
  few roles' worth, well inside it.

So a group's dealings fit one envelope up to about sixty roles, and need splitting above that (D4).
The other rounds are small: a 30384 is 64 bytes of signature and a hash per role. At 120 roles, a
group's dealings take about four envelopes, which is still `N² × 4` = 576 wraps for the round, against
the NIP-17 room's 14,400.

**Today's path has the same ceiling for one person.** A person seated in three groups of a 120-role
confederation sends a 30382 of about 38 KB, whose NIP-17 wrap is over 64 KiB. That is not this
report's to fix, but Phase 0 should measure it on both paths. Hex to base64 would save a quarter on
either, at the cost of a wire change.

---

## Liveness

| failure | today | under B |
|---|---|---|
| a person is away | the ceremony waits on them by name | the same |
| an admin carrier is away | — | the next admin carries after 20 s; with every admin of a group away, the author's own device seals directly (D4) |
| a wrap is lost on a relay | nobody resends a NIP-17 ceremony wrap | the group's own copy coming back is the only receipt; a copy lost on *another* group's relays is not noticed. **The same gap as today**, moved from people's relays to groups' |
| a device restarts mid-round | every step is re-derived from stored messages | the same; and the carry turns are rows (`ConfederationCarry`), so they survive too |
| a group rotates its inbox mid-ceremony | — | a rotation means an admin change, which `eligibility` already refuses on; the old key keeps reading |

The lost-wrap gap deserves its own small plan in either world: a **Send again** on the ritual screen
that re-carries every heard message of the ceremony to the inbox of the group being waited on. It
would be the first resend a confederation ceremony has had (frost-session-resend.md is signing's).

---

## Phases, if the owner takes this up

One commit a phase in the repository's style (`feat: … (confederation-dkg-inboxes, Phase n)`). Each
leaves `jvmTest`, `m3Audit` and the brand and wallet audits green.

| phase | what | rough size |
|---|---|---|
| 0 | this report as a plan; checks: the envelope kind is free; the byte budget, measured by sealing and wrapping a 12 × 10 dealings round; the largest single 30382 on today's path and on B; the founders' plain chat sharing the ceremony room's id (D9) | scratch tests |
| 1 | `ConfederationCeremonyHeard`; `replayStoredMessages` reads it; `ProtocolRetention` and the sweeper; every message heard by the NIP-17 path is also filed there. The NIP-17 room still works | ~200 main, ~200 test, an auto-migration |
| 2 | every ritual message signed by its author (D1), still sent through the room; `record` verifies. `ConfederationCeremonyJvmTest` passes unchanged, plus a changed message and an outsider's dropped | ~150 main, ~150 test |
| 3 | the bridge's second scope: a ceremony by proposal, carriers from the basis; the ceremony envelope kind (D3); the byte-aware sweep (D4); `GroupInboxManager.open` and `NostrDao`'s MLS branch route the new envelope. Messages go into seat groups' rooms **as well as** the NIP-17 room | ~500 main, ~600 test |
| 4 | **the switch**: `join` makes no room; `broadcast` writes only into seat groups' rooms; the foreign key goes; the fallback to direct sealing; D8's join check. Tests on `ConfederationTestGroups` with real inboxes: nine devices form a key with no NIP-17 room anywhere; a carrier away; every admin of a group away and the authors' fallback; a person in two groups; a 120-role dealings round split and reassembled; an equivocating dealer named by two signed messages | ~400 main, ~700 test |
| 5 | the lines into seat groups' rooms; the ritual screen's group wait; the banner, `proposalOfRoom` and confederation-profile.md D10 go; strings in sentence case, none saying "inbox", "envelope" or "room" to a person | ~300 main, ~200 test |
| 6 | the NIP-17 branch removed; D9's careful migration; the record, *since* notes in coordinator-free D8 and confederation-profile.md D10, the README row; a device run of three groups of three forming a confederation with no NIP-17 room | ~150 main, ~250 test, a device session |

About 1,700 lines of main code and 2,100 of tests, less than the room removal, because the bridge,
envelopes, carry turns and heard-store pattern are reused rather than built.

---

## Risks

| risk | what to do |
|---|---|
| a dealings round does not fit, or the split is wrong | D4's byte budget measured in Phase 0; a test that splits and reassembles the largest round |
| one person's 30382 is too large for any single message | refuse the roster on the propose screen, saying why, at the size Phase 0 measures; it fails today as well |
| the migration deletes a real NIP-17 chat among the founders | D9: delete only the ceremony's payloads and lines; the room's row only when nothing else is in it; an upgrade test with a founders' chat in the same room |
| members who are not admins dislike seeing ceremony traffic | D7: nothing in it is secret; A if the owner decides otherwise |
| an admin carrier withholds | the next admin's turn, then the authors' own fallback (D4); a carrier cannot change a signed event |
| a wrap lost on another group's relays stalls a round | as today; **Send again** as a follow-up (*Liveness*) |
| the bridge becomes a single point of failure for both forming and signing | it already is for signing; the fallback makes the ceremony less dependent on it than signing is |

## What this does not change

- **The group's own key ceremony** still runs over NIP-17 ([shared-key-ceremony.md](./shared-key-ceremony.md)).
  There is no group yet, so there is no room or inbox to carry it.
- **The statements.** Proposal, acceptance, rejection and withdrawal stay group-sealed rumors between
  inboxes (coordinator-free D1 to D7).
- **The cryptography.** The same `ConfederationDkg` calls in the same order, the same seed, attestation,
  broadcast hash and attempts.
- **Every admin of every group must still join** (confederation.md D11).
- **Re-seating admins** after formation, which is still confederation.md Phase 15's unbuilt half.

---

## Appendix: considered and not chosen

| idea | why not |
|---|---|
| each group deals as one entity, its admins running a threshold dealer over their FROST shares | upstream's §7 has one signed `DealerRecord` per role and a broadcast listing every one; a group-level dealer is a new protocol in secp256k1-zkp, not a transport ([confederation-upstream.md](./confederation-upstream.md)) |
| a group pre-sums its admins' ciphertext vectors and sends one | the sum is valid arithmetic, but each dealer's `evaluation_digest` and host signature cover its own vector, so the pre-sum verifies against no record |
| every round as the group's own sealed statement, signed by its FROST quorum | `t_g` approvals per round per group, four rounds deep, to vouch for values each person already signs; and the host key it would vouch for is a person's |
| A (direct to inboxes) as the only path | it works, and is the fallback; but it costs a factor of the group size in wraps and keeps the ceremony on a transport nothing else uses |
| keep the NIP-17 room for the ceremony and use the bridge only for signing | it is the status quo: a room over the founders as people, which confederation-profile.md set out to stop, needing every founder's personal 10050 and placeholder profiles of strangers, at `P²` wraps a round |
| carry each round into every group's room too, so non-admin members see the whole ceremony | nobody who is not an admin takes part in the ceremony; it doubles the traffic for nothing |

## Checking the work, if built

```bash
./gradlew :composeApp:compileDebugKotlinAndroid :composeApp:jvmTest
```

```bash
./gradlew :composeApp:m3Audit
```

```bash
./gradlew check
```
