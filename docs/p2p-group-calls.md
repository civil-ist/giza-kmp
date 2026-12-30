# Group calls, peer to peer

A plan to put the call button in every group chat. It builds on one-to-one voice calls
([p2p-voice-calls.md](./p2p-voice-calls.md)), which ship on Android and desktop. Group calls use
the same pieces: NIP-AC signalling in ephemeral gift wraps, libwebrtc behind `CallMediaEngine`,
STUN by default and no call server. The new part is NIP-AC's **full mesh**, where every person in
the call holds one WebRTC connection to every other person.

Written against `071f5950` on 2026-12-30. **Built through Phase 5, and Phase 7,** on
`claude/p2p-calls-group-chats-b0be55`, one commit per phase, on Android and desktop. No device run
has been made yet, and iOS still waits for its binding to compile on a Mac.
[What was built](#what-was-built) lists the code, where it departs from the plan, and what is
left: Phase 0's device checks, Phase 6's device runs, and G10. The defaults for the
[open questions](#open-questions) are the ones the plan is written on, and the ones built.

## Where things stand

The one-to-one stack was written with groups in mind, but it stops short of them in seven places:

| Where | What it does today | What a group call needs |
|---|---|---|
| `CallManager` (`calls/CallManager.kt`) | One `session` holds one `peer` and one `RtcPeer` | A call that holds a *leg* (one connection and its state) for each peer |
| `CallManager.onOfferLocked` | `if (offer.isGroup)`: logs and drops the offer | Rings for group offers, joins the mesh, handles G1–G9 |
| `CallManager.end` / `abandonLocked` | Calls `engine.dispose()` whenever a connection closes | Releases the microphone only when the call's last leg closes |
| `CallState.Active` | `peer: HexKey` | The room, the caller, and a state for each participant |
| `CallLines.peerOf` / `roomOf` | Accepts only an unnamed NIP-17 room of exactly two | Maps a room to the people a call can reach, and an offer back to its room |
| `GizaRuntime` `mayRing` (`GizaRuntime.kt:436`) | "Has a one-to-one room with the caller" | "A fellow member of this room, and the offer's people fit the room" |
| `CallButton(calls, peer)`, `CallScreen`, `CallRinger.nameOf` | One name, one person | A group's title, a participant grid, "Add person" |

Some parts need no changes:

- **The engines.** The Android and desktop engines already share one microphone track across a
  list of connections (`WebRtcSdkCallMediaEngine.kt:49`, `WebRtcJavaCallMediaEngine.kt:50`).
  libwebrtc's audio device mixes every remote track for playback.
- **Signalling.** `CallSignalWraps.sign` already takes several recipients, and `open` already
  parses several `p` tags. `CallSignal.groupMembers` and `isGroup` are already NIP-AC's
  definitions. `OutgoingCallSignal` already separates `recipients` (the `p` tags) from `wrapTo`
  (who gets a wrap). That split is exactly what NIP-AC's "per-peer SDP with group p-tags" needs.
- **Kinds and retention.** The calls use the same six NIP-AC kinds, so no new `classOf` entries are needed
  and there is no `KindRegistry` change. The one exception is the optional join notice in Phase 7.

## Which chats get a call

| Room | Call button | Who an offer reaches |
|---|---|---|
| One-to-one NIP-17 room | yes (built) | the other person |
| NIP-17 room of 3+, or a *named* room of two | **yes** | every other participant. NIP-17 defines the chat as that exact set |
| Marmot group of up to `MAX_MESH` people: robust, legacy convenient, subgroup, or a confederation's own room | **yes** | every other current member |
| Marmot group larger than `MAX_MESH` | **yes, through a picker** | up to `MAX_MESH − 1` members the caller chooses (G3) |
| Group DM conversation (NIP-17 at a group's npub, [group-threshold-ecdh.md](./group-threshold-ecdh.md)) | **no** | Nobody. No single device holds the group's key, so no device can sign or answer as the group. The admins can call each other in the group's own room |
| Notes to self | no | nobody |
| A room the user has left | no | nobody |

"All group chats" therefore means every room where people are on the other end. The Group DM
conversation is the one exception, and the screen says why: its app bar shows no button, the
same as notes to self.

## Decisions

### G1. NIP-AC's full mesh, exactly as nips#2301 describes it

Read from `vitorpamplona/nips@31c7a410` (`AC.md`, *Group Calls*):

- **`p` tags name every member** on every event except ICE candidates. Each candidate goes to
  one peer only.
- **Hangup and reject are signed once and wrapped to each member.** Offer, answer and renegotiate
  carry an SDP specific to one connection, so each is signed per peer and wrapped only to that
  peer. The `p` tags still name the whole group.
- **A callee's answer goes to every member and to the callee's own key.** For the other callees,
  that copy is the "I joined" signal. It also stops this person's other devices ringing (the
  multi-device rule, with no separate copy to self).
- **Callees connect to each other.** A callee that sees another callee's answer, while ringing or
  later, connects to that callee. Of the two, the one with the lower pubkey sends the offer. When
  a peer hangs up or its connection fails, only that leg closes. A person's call ends when their
  last leg closes.
- **Inviting someone mid-call** is an offer that lists every current member plus the invitee,
  wrapped to the invitee alone.

All of this is Giza-to-Giza and Giza-to-Amethyst compatible. The test vectors G1–G9 become cases
in `CallManagerJvmTest`, as S, R and B already are.

Signalling never goes through MLS, even in a Marmot group (D6 of the voice doc). The reasons are
interop, latency, and epoch changes that would strand an offer.

### G2. One call model; a one-to-one call is a group call with one leg

`CallManager` gets a `Call` (call id, room, caller, member set, and when it started) holding
`legs: Map<HexKey, Leg>`. Each leg has its own `RtcPeer`, its remote-description flag, its
pending candidates and its own state:

```
Leg: Inviting → Ringing(they) / Offered(us) → Connecting → Connected
                 ↘ Declined | Busy | NoAnswer | Left | Failed
```

The call's own state is computed from its legs. It is *Incoming* while this device rings. It is
*Offering* until any leg connects, *Connected* while any leg is connected, and *Ended* when no
leg is left that could connect. All of it stays under the one `mutex`, and publishing stays
outside it, as today.

A one-to-one call keeps working, unchanged in behaviour, as a call with one leg. There is then a
single state machine, and the S/R/B tests already passing are the regression net for the
refactor (Phase 1).

`CallState.Active` changes shape: `peer` becomes `caller` + `participants: Map<HexKey,
ParticipantState>` + `roomId`. This is a public API change for hosts (`Calls`), so it lands in a
single PR. A `peer` getter that is non-null only for one-to-one calls is kept for one release.

### G3. A mesh cap: `MAX_MESH = 8` people, the caller included

Audio in a mesh scales as *n − 1* Opus streams each way per device. Each stream carries roughly
40 kbit/s with overhead, so eight people means about 280 kbit/s up and the same down, and
7 encoders. That is fine on Wi-Fi and marginal on a weak mobile link. Every person signs and
wraps *n − 1* offers or answers.

Phase 0 measures this on a mid-range Android phone and may lower the cap to 6. The cap is a
constant in `giza-core`, not a setting.

- **A NIP-17 room above the cap** gets no button. Its offer would have to name everyone (NIP-17's
  chat is the full set), and an offer naming more than `MAX_MESH − 1` people is never rung (G5).
- **A Marmot group above the cap** opens a member picker, multi-select up to the cap. The
  offer's `p` tags name only the people chosen. That is legal NIP-AC, because the "group" of a
  call is its `p` set, not the room. Those who were not chosen can be added mid-call (G1, invite)
  or join on their own (Phase 7).

### G4. Which room a group offer belongs to

A NIP-AC offer names people, not a room. Giza resolves the room in this order:

1. **The room hint.** Giza adds one optional inner tag, `["room", <hash>]`, where the hash is
   SHA-256 over a fixed protocol prefix and the room id. Only members receive the inner event,
   and the hash says nothing to anyone who doesn't already know the room id. A reader that
   doesn't know the tag ignores it, so the hint costs no interop.
2. **Without a hint** (an Amethyst caller): the NIP-17 room whose participants are exactly
   `groupMembers`, if there is one.
3. **Otherwise,** the Marmot group in which every key in `groupMembers` is a current member. If
   more than one group fits, the one with the newest message wins.
4. **No room fits:** the offer is not rung.

That room is where the call screen takes its title, where membership is checked (G5), and where
the call line is written (G8).

### G5. Who may ring, and the checks against strangers

The D1 rule, "someone you chat with", becomes: **a group offer rings only when its room (G4)
exists, is not left, is not notes to self and is not a Group DM conversation, and every key in
`groupMembers` is a current member of it.** For a NIP-17 room, the keys must equal its
participants. For a Marmot room, they must be a subset of its members. The offer must also name
at most `MAX_MESH − 1` people. The *Nobody* setting still stops all ringing.

Checks inside a call, each one an adversarial test:

- **An answer or offer from a key outside the call's member set is ignored.** It does not create
  a leg. The one exception is a key that is a current member of the call's room, because that
  is how an invitee's answer reaches the others (G1). A stranger who copies a call id joins
  nothing.
- **Membership changes go through `MembershipFence`,** as file peer signals do
  (`NostrPeerSignalRelay`). When a commit removes a member, that member's leg closes. No more
  wraps go to them, and nothing they send is accepted. The fence is passed before the commit is
  written.
- **Group size is bounded.** An offer whose `p` set exceeds the cap, or repeats a key, is
  dropped before ringing.
- **Rate.** NIP-AC's "ignore duplicate offers from one pubkey in a short window" is applied per
  room, so a member cannot make a phone ring continuously.

### G6. Ringing in a group

- **A muted room** (`ChatRoom.notifications == muted`) still shows the call, but quietly: a
  notification with *Join* and *Decline*, with no ringtone, no full-screen intent and no
  Telecom ring.
- **A new user preference,** *Ring for group calls* (on by default), sits in Calls settings
  beside *Who can call you*. It is a normal preference stored in the `CallPreferences` row, not a
  flag. When it is off, a group call is shown quietly, as in a muted room.
- **Busy.** While in another call, a group offer gets NIP-AC's automatic `busy` reject, as a
  one-to-one offer does. The reject is wrapped to every member, so the grid shows "busy" for
  that person.
- **Two people start a call in the same room at once.** Each device that is *Offering* in room R
  and receives a group offer in R keeps the call whose caller has the lower pubkey. The other
  caller hangs up its own call and accepts the winning call automatically, because it was
  already trying to talk. A callee that has both calls keeps the winning one and drops the
  other. This rule is Giza-only, and NIP-AC readers just see one call end.
- **The callee's ringing timeout** stays 60 seconds. The caller's timeout runs per leg: a leg
  that doesn't answer closes and gets a hangup addressed to that one person. The call continues
  if any other leg connected.

### G7. The engine gets per-leg care, not a redesign

- **The microphone is shared.** `dispose()` is called only when the call's last leg closes. A
  leg that closes only calls `RtcPeer.close()`.
- **A short drop restarts ICE for that leg.** `RtcPeerListener` gets `onDisconnected()`, so a
  brief `disconnected` state triggers an ICE restart on that leg (renegotiate, 25055), while
  `failed` still closes it.
- **Who is talking.** `RtcPeer.audioLevel()` reads the inbound audio level from `getStats` about
  four times a second, for the speaking indicator.
- **Bitrate drops as the mesh grows.** With more than three legs, each sender's Opus bitrate is
  capped through `RtpSender` parameters (a target of 24 kbit/s), which keeps a mobile uplink
  usable.
- **iOS.** The same changes go into `IosWebRtcCallMediaEngine`, which is still uncompiled behind
  `-Pgiza.ios.webrtc=true`. That build is a dependency and not part of this plan.

### G8. The call line in a group

A group call leaves one local row of type `voiceCall` in the group's room, as one-to-one calls
do. It is never sent, and each device writes its own. `CallLines.Line` gets
`caller`, `participants` (who connected) and `group: Boolean`, all with defaults so lines
already stored still decode. The preview reads "Group call, 12:04", "Missed group call" or
"Group call, you didn't join".

Two fixes are needed for Marmot rooms:

- **Expiry.** Today a line is stamped through `DisappearingSettingsStore.stamp`, which applies
  the NIP-17 policy. In an MLS room, the line must expire under the group's
  `MlsGroup.retentionSeconds` instead, as the room's own messages do
  ([disappearing-messages.md](./disappearing-messages.md), D11).
- **Status and receipts.** The line is a local row with no `marmotGroupEventId` and
  `isUserMessage` possibly true. Phase 5 checks, with tests, that delivery receipts
  ([delivery-receipts.md](./delivery-receipts.md)), the chronicle, unread counts and the sweeper
  don't treat it as an unsent message or ask for its receipt.

### G9. Everyone in the call learns everyone's network addresses

In a mesh, each participant connects directly to every other participant, which may include
members of a large group the user never talks to. Each callee's answer, with its SDP, is also
wrapped to every member. The first-call notice (D4) gets a group variant, shown before this
device's first group call: "Everyone in a group call can see your network address." TURN, when
the person has set one, hides the address as it does for one-to-one calls.

### G10. Signing load with a remote signer

A group call signs one offer or answer per leg, plus one event per ICE candidate per leg. With a
NIP-46 or NIP-55 signer, a seven-leg call could mean around a hundred signing requests in a few
seconds. The kinds are already among those approved up front, so no prompt appears, but each
request is a round trip.

**Decision:** with a remote signer, a group leg's offer or answer waits up to 1.5 seconds for ICE
gathering. The candidates found by then travel inside the SDP, which is valid WebRTC and accepted
by every libwebrtc. Only later candidates trickle. With a local key, candidates trickle as they
do today. Phase 0 measures how many requests per second the bunker sustains.

## Open questions

1. **Joining a call that is already going (Phase 7).** NIP-AC only lets a member *invite*
   someone. If the call should be visible to members who weren't rung, or who declined, the
   proposed way is a Giza kind in a library band: a `call-presence` MLS application message
   (call id, who is in it), sent when the call starts and when it ends, and shown in the room as
   "Call in progress · Join". It applies only to Marmot rooms, because in a NIP-17 room it would
   be a stored written message to everyone. **Default: built, Marmot only, after Phase 6.**
   Amethyst won't see it, and nothing else depends on it.
2. **The cap.** Is it 8 or 6? The default is 8, and Phase 0's measurement decides.
3. **Should a NIP-17 room of two with a name ring as a group call or as a one-to-one call?** Today
   it shows no button (`CallLines.peerOf`). **Default:** a group call with one leg, so its offer
   carries the room hint and its line goes to the named room.
4. **Video.** It stays out of scope, as in the voice doc. A video mesh of 8 is impractical
   without a forwarding server (an SFU), which would be a decision of its own.

## Phases

Each phase is one PR against `giza`, small enough to review. Unless a phase says otherwise,
everything is in `giza-core` (engine) and `giza-ui` (screens), with no new module and no flag.
Tests run in `jvmTest` on `runTest` or an injected clock, never with real waiting.

### Phase 0: checks

1. **Interop with Amethyst.** Place a 3-way call from Amethyst with Giza as one callee, then from
   Giza. Confirm the callee-to-callee mesh forms in both directions, confirm Amethyst ignores the
   `room` tag, and see what Amethyst does with a mid-call invite.
2. **Mesh cost.** Run four desktop engines over loopback, then a 6-way call with two mid-range
   Android phones in it. Record CPU, battery over 10 minutes, and uplink at 24 and 32 kbit/s.
   This decides open question 2.
3. **Remote signer throughput.** Measure signed events per second through NIP-46 (a relay
   bunker) and NIP-55 (Amber), which sets G10's window.
4. **Telecom and CallKit.** Check that a self-managed Telecom call shows a group title and how
   Android Auto and Wear display it. CallKit is checked when the iOS binding first compiles.
5. **Relays.** Confirm that wraps reach members of a Marmot group who never published a 10050.
   `DmRelayWrapPublisher` falls back to Giza's default relays, and this check confirms that
   other clients (Amethyst, White Noise) listen there.

*Done when* each result is written into this document under the phase.

### Phase 1: a call with legs (refactor, no behaviour change)

- Introduce `Call` and `Leg` in `CallManager`, with one leg for every call. Move the session's
  fields (`rtc`, `remoteDescriptionSet`, `pendingCandidates`, `connectedAt`) onto `Leg`. Key
  `earlyCandidates` by `(sender, callId)`.
- `end()` closes every leg and disposes once. `abandonLocked` closes one leg, and disposes only
  when no other leg is left.
- `CallState.Active` gets `participants`, `caller` and `roomId`. The `peer` getter stays, so
  `giza-ui` and the ringers don't change in this PR.
- **Tests:** every existing `CallManagerJvmTest`, `CallPipelineJvmTest` and `CallRuntimeJvmTest`
  case passes unchanged. New: "dispose happens once, after the last leg".

### Phase 2: placing a group call, and the mesh

- `CallManager.startCall(target: CallTarget)` takes either `Direct(peer)` or
  `Group(roomId, members)`. A group call creates one leg per member, one offer per leg, signed
  per peer with every `p` tag and the `room` hint. Group hangups and rejects are signed once and
  wrapped to each member (G1).
- Callee side: accept creates the answer, wraps it to every member and to self, then works
  through the peers it discovered. The lower pubkey sends the offer. Callee-to-callee offers are
  accepted without ringing when the call id matches the call in progress.
- Partial disconnects and per-leg timeouts (G6). The call ends when its last leg closes. Glare in
  the same room (G6). Invite mid-call (G1).
- The engine changes from G7 (`onDisconnected`, the ICE restart on one leg, the bitrate cap) on
  Android and desktop, with `FakeCallMediaEngine` updated to match.
- **Tests:** G1–G9 as `CallManagerJvmTest` cases. A three-person and a four-person
  `CallPipelineJvmTest` through real wraps, including one person on two devices. Glare in the same
  room. An answer arriving before its offer, for a group call. The bitrate cap applied at four
  legs.
- Also a `WebRtcJavaLoopbackJvmTest` case where three real engines form a mesh over loopback and
  each one reports two connected legs.

### Phase 3: who may ring, and which room

- `CallTargets` replaces `CallLines.peerOf` and `roomOf`. `targetOf(room)` returns `Direct`,
  `Group`, `Picker` (a Marmot room above the cap) or `None`. `roomOf(signal)` applies G4. The
  room hint's hash is defined here.
- `mayRing` applies G5. `CallSignalReceiver` gets the size and duplicate checks before ringing.
- `MembershipFence` is wired into `NostrCallSignalSender` and `CallManager`. A removal closes that
  person's leg.
- `CallPreferences` gets `ringForGroupCalls`, in the next Room version (an auto-migration, as v73
  was; v79 as built). The muted-room and preference rule "shown quietly" (G6) is exposed as `CallState.Incoming.quiet`.
- **Tests (adversarial):** a stranger offering a group call with real members in its `p` tags; a
  removed member offering; a removed member's candidates mid-call; an offer naming more than
  `MAX_MESH − 1` people; a stranger answering with a copied call id; an offer that matches two
  groups; a muted room; the preference off; a Group DM conversation room; notes to self. All of
  them go in `CallSignalReceiverJvmTest` and in a new `CallTargetsJvmTest`, plus a migration
  test.

### Phase 4: ringing on each platform

- `CallRinger.follow` takes `titleOf(call)` in place of `nameOf(peer)`. A group's title comes
  from `ChatRoom.title` (braces included, [group-name-braces.md](./group-name-braces.md)), with
  the caller's name as the subtitle.
- `CallStrings` (from `PresentationServices`) gets `incomingGroup`, `ongoingGroup` and `join`.
- **Android:** `TelecomCallBridge` registers a group call with the group's title. When a call is
  quiet, it posts a notification with no ringtone and no full-screen intent. The `CallService`
  notification shows the participant count.
- **Desktop:** the alert sound only when the call isn't quiet.
- **iOS:** `IosCallRinger` gets the same title change, compiled only with the opt-in flag.
- **Tests:** `CallRuntimeJvmTest` for the quiet rule and the title, and `TelecomCallBridgeTest`
  for the group display name.

### Phase 5: screens and the call line

- **The call button in every room (`ChatRoomMessagingScreen`).** It comes from
  `CallTargets.targetOf(room)`. In a group room, *Picker* opens `GroupCallPickerSheet`, a
  multi-select of members up to the cap whose start button names the count.
- **Incoming call.** The group's title, "*Name* is calling", and "*n* others invited".
- **In-call screen.** One participant tile per person, showing the avatar, the name, the leg's
  state (ringing, connecting, busy, declined, couldn't reach, left) and a speaking ring driven by
  `audioLevel`. It has mute, speaker, *Add person* (members of the room not in the call) and
  hang up.
  The layout follows the window: a list below `Breakpoint.Medium`, a grid from there up, through
  `MaterialTheme.breakpoint`.
- **A banner in the room** while this device is in a call there, with *Return to call*.
- **The call line.** `CallLine` draws group lines from G8's new fields. Lines in an MLS room
  expire under the group's retention.
- **The group notice (G9),** shown before this device's first group call.
- **Settings.** *Ring for group calls* goes in `CallSettingsScreen`.
- Everything follows CLAUDE.md: spacing from the scale, colours from roles, catalogue strings in
  sentence case with format arguments, 48 dp targets, decided icon descriptions, motion from the
  scheme, and `readableContent()`. `./gradlew :composeApp:m3Audit` passes.
- **Tests:** `CallLinesJvmTest` for the group fields, older lines decoding, and MLS-retention
  expiry. A `jvmTest` showing that a group line in a Marmot room is never counted as unsent, is
  never asked for a receipt, and is swept at expiry. A `CallTargetsJvmTest` case for each room
  type in the table above.

### Phase 6: device runs

- Giza to Giza, three and four people across Android and desktop, in a NIP-17 room and in a
  Marmot group.
- A mixed call with Amethyst, using Phase 0's interop matrix.
- Someone removed from the group mid-call. One person on mobile data with carrier NAT, which
  shows the per-leg "couldn't reach" state.
- Five minutes with eight people, checking for dropped legs and running the ICE restart.

*Done when* the results are recorded here, and the cap is confirmed or lowered.

### Phase 7: joining a call already going (open question 1)

- A `call-presence` kind in the band `KindRegistry` reserves for the library
  ([kind-registry.md](./kind-registry.md)), sent as an MLS application message when a call starts
  and ends in a Marmot room. It gets a `classOf` entry with its reason (it follows the group's
  retention) and a row in `kind-registry.md`.
- The room banner shows "Call in progress · Join" for members not in the call. Joining sends an
  offer, with every current participant in the `p` tags, to each current participant. A
  participant accepts it as an invite from a current room member (G5).
- **Tests:** `KindRegistryJvmTest` and `DisappearingMessagesTest` pass. A late joiner connects to
  everyone. A presence notice from a non-member is ignored. A stale presence notice (from a call
  that ended) shows nothing.

## Risks

- **The NIP is open and may change.** nips#2301 is a draft. The group rules are the part most
  likely to move. Phase 0's interop run is the guard, and the vectors are pinned in tests by name.
- **Carrier NAT and STUN only.** In a mesh, one unreachable pair leaves those two unable to hear
  each other, while both still hear everyone else. The tile says so for each person. TURN remains
  the person's own setting (D4).
- **iOS.** Group calls on iOS wait for the iOS binding to compile on a Mac. Nothing here makes
  that harder.
- **Load at the cap.** If Phase 0 shows that eight people overload mid-range phones, the cap
  drops. The design doesn't change.

## What was built

One commit per phase, on `claude/p2p-calls-group-chats-b0be55`.

| Phase | Commit | Code | Tests |
|---|---|---|---|
| 1 | `d4c4cc3e` | `CallManager` holds a `Call` with a `Leg` per peer; the engine is disposed once, at the end. `CallState` gains `participants`, `roomId`, `group`; `CallRecord` gains `joined` | every S/R/B case unchanged, plus one dispose per call |
| 2 | `b1a3d348` | Group start, mesh, invite, partial disconnects, glare in a room, the `room` hint (`CallRooms.hintOf`), ICE restart, the bitrate cap. Engines report every reconnect and drops, and gain `createIceRestartOffer`, `setMaxBitrate`, `audioLevel` | `GroupCallManagerJvmTest` (G1–G9, G4–G7), three- and four-person `CallPipelineJvmTest`, three real libwebrtc engines meshing in `WebRtcJavaLoopbackJvmTest` |
| 3 | `95ad047f` | `CallTargets` (the button's option, an offer's room); the receiver's room, cap and rate checks; `MembershipFence` announces changes and fences group wraps; Room v79 (`ringForGroupCalls`, `groupNoticeSeen`) | `CallTargetsJvmTest`, `CallSignalReceiverJvmTest`, `CallMembershipJvmTest`, `GroupCallPreferenceMigrationJvmTest` |
| 4 | `acf16c6f` | `CallTitle` and `CallTitles`; Android's notification and Telecom take a group's name; quiet calls neither ring nor take the screen; desktop beeps only when ringing; iOS keeps a quiet call off CallKit | `CallTitlesJvmTest` |
| 5 | `561c40f3` | `CallButton` from `CallTargets`, `GroupCallPicker`, the participant list and grid with the speaking ring, `AddPersonSheet`, the group notice, *Ring for group calls*, group call lines under the group's retention | `CallLinesJvmTest`; the screens compiled and the M3 audit passes, no UI test |
| 7 | `76d152de` | Kind 30437 `CallPresence` (first built as 30436, which the Bluetooth mesh took first), `CallPresenceAnnouncer`, `CallPresenceStore`, `CallManager.joinCall`, the room's *Call in progress* banner | `CallPresenceJvmTest`, a late joiner in `CallPipelineJvmTest`, joining in `GroupCallManagerJvmTest` |

**Where it departs from the plan.**

- **The higher key offers too, after four seconds (G1).** NIP-AC has only the lower key offer.
  Followed to the letter, that deadlocks: an invitee never hears the members who answered before
  they were rung, and a member whose offer arrived after another's answer never hears that
  answer. Each would wait for an offer that cannot come. So the higher key waits
  `MESH_FALLBACK` for the lower key's offer and then offers itself. When two offers cross, the
  lower key's stands. An Amethyst peer still gets the NIP-AC order in the usual case.
- **A room hint that names none of this person's rooms rings nowhere (G4).** The plan fell back
  to matching by people. That could ring a call meant for another group in this one.
- **No "return to call" banner (Phase 5).** The call screen covers the app for as long as the call
  lasts, so there is nothing to return to. The banner built is Phase 7's *Call in progress*.
- **The group notice is remembered per identity, in `CallPreferences` (G9).** The plan read it
  off the call history, but a call line's content is encrypted at rest and cannot be searched.
- **An unreadable group state expires a call line under the NIP-17 day (G8).** That is the side
  where a line disappears, rather than one where it stays when the group meant it to go.
- **Quiet calls still register with Telecom (G6).** A self-managed call does not ring by itself.
  Registering it keeps routing and hold the same as for any other call. A quiet call's
  notification uses the system's own *Answer* label; *Join* is on the app's screen.
- **The ongoing notification shows the group's name, not a count (Phase 4).**
- **Presence is kept in memory (Phase 7).** A notice is worth hours at most, and the group's
  history brings recent ones back after a restart. Any member can send notices, so the store drops
  words past their age or dated ahead of the clock, and keeps a room's eight newest calls.
- **The rate limit is three new calls per caller in thirty seconds.** An offer for a call already
  counted, such as a member's mesh offer, is never held back.
- **The cap holds where legs are made, not only where calls are placed (G3).** Membership decides
  who may connect; the cap decides how many. A device holds at most `MAX_MESH − 1` legs however
  they arrive: a member's offer past the cap is told busy, to that member alone, and an answer or
  fallback past it opens nothing. Joining a call that already has `MAX_MESH − 1` others is refused
  rather than joining some of them. An offer naming more than `MAX_MESH` people is dropped even
  for a call under way.

**What is left.**

1. **Phase 0's checks, all of which need devices or other machines:** Amethyst interop, mesh cost
   on a phone, remote-signer throughput, Telecom on Auto and Wear, and relays. Only the loopback
   mesh ran here, in `WebRtcJavaLoopbackJvmTest`. The cap stays 8 until the phone measurement.
2. **G10 is not built.** Candidates trickle for a remote signer as for a local key. Bundling them
   into the SDP waits for Phase 0's measurement of how much a bunker can sign.
3. **Phase 6's device runs.**
4. **iOS:** the changes to `IosWebRtcCallMediaEngine` and `IosCallRinger` are written but, like
   the rest of that binding, have never been compiled.
