# NIP-17 inbox routing: talking across relays you don't share

Two people whose DM inbox relays (kind 10050) do not overlap must be able to talk, live and
after time offline, in a direct message or a NIP-17 group. Today that works mostly because every
copy of this library also writes to and reads from one shared default relay,
`wss://ephemeral.mantra.press`. Take that relay away, or put a non-Giza client on one end, and
mail can go somewhere nobody reads it.

This is the plan to make delivery depend on each person's announced inbox and not on that
coincidence. It is split into phases, each landing as its own small PR.

## The contract we follow

NIP-17 already solves non-overlapping relays: **the sender writes to the recipient's inbox, and
the recipient reads only their own.** A (inbox R1) and B (inbox R2) never need a relay in common:
A writes to R2, where B reads, and B writes to R1, where A reads.

So "a profile only reads its own inbox relay" is the contract, not the bug. The bug is
everything that stops the *sender* from knowing, and writing to, the recipient's current inbox.
Reading every peer's relays instead would cost a subscription per relay per member, and would
still miss mail sent to relays we never heard of. That stays a measured fallback (Phase 5), not
the fix.

## What was seen

On a moto g (civil.ist debug build, giza `49248155`), 2026-12-31, in a five-member NIP-17 room:

| | |
|---|---|
| The profile's own kind 10050 (published by Amethyst) | `relay.primal.net` only |
| Relays it reads gift wraps on | `ephemeral.mantra.press` (default) and `relay.primal.net` |
| Three of the four other members' kind 10050s | `relay.twentyone.ist` only |
| This profile's relay hint in the room | `relay.twentyone.ist`, a relay it never listed |
| Every inbound wrap in the room | first arrived on `ephemeral.mantra.press`, from the one member whose client also writes there |
| Inbound wraps from the three twentyone-only members | none |

The default relay is carrying the room on its own.

## Causes

### 1. A sender only finds a peer's inbox on our own default relay
- `DirectMessagePeerSync.requests` (`nostr/DirectMessagePeerSync.kt:65`) asks for a peer's
  10050 on `Relays.DefaultDMRelayList` only.
- `NostrDao.queueMissingDmRelayListSync` (`database/dao/NostrDao.kt:607`) asks on the relay the
  wrap happened to arrive on.
- `MemberProfileSync` asks for kind 0 alone, and only for members still showing as a
  placeholder. A member's 10050 rides along only if their kind 0 comes back at level 0 from a
  relay that also holds the 10050. A member whose name we already have is never asked for an
  inbox again.
- Nobody asks the indexers (`SignInSync.bootstrapRelays`) or the peer's own NIP-65 write relays.
  That is where an Amethyst, Damus or 0xchat user's 10050 lives.

### 2. With no known inbox, the wrap goes to the default relay alone
- `persistAndBroadcastGiftWrap` (`database/dao/NostrNip17Dao.kt:170`) routes to
  `unionWithDefaults(verified recipient 10050)`. With nothing stored, that is
  `ephemeral.mantra.press` alone, which no non-Giza client reads.
- Nothing marks the wrap as "inbox unknown", so the message shows as sent.

### 3. An inbox learned later never gets the wrap
- `sendAgain` (`database/repository/DatabaseChatRepository.kt:1659`) adds a recipient's
  newly announced relays, but only when the person taps *send again*.
- When a peer's 10050 arrives or changes, nothing re-delivers recent unexpired wraps to it.

### 4. A peer's inbox, once held, is never refreshed
- A 10050 is fetched only when missing. A peer who moves inbox keeps getting mail at the old one
  from us for as long as we keep their old list.

### 5. We announce our own inbox only on the default relay
- The notary publishes every non-kind-0 event to `DefaultDMRelayList`
  (`managers/NotaryEngine.kt:141`). Our 10050 never reaches our NIP-65 write relays or the
  indexers, which is where other clients look for it.

### 6. Relay hints are the relay a wrap came in on
- A room's participants get `relayHint = relayURL`, the relay the first wrap arrived on
  (`NostrDao.kt:1053` and `:3605`, both marked TODO). Rooms created here give every member the
  same hint (`NostrNip17Dao.kt:96`, `:149`).
- These hints go out again in rumor `p` tags. A client that routes by `p`-tag hint sends to a
  relay the recipient may not read. That is how this profile came to be hinted at
  `relay.twentyone.ist`.

### 7. Moving our inbox drops mail already on its way
- The live subscription and the catch-up both follow `observeDmRelaysForPublicKey`
  (`DatabaseChatRepository.kt:959`; `LiveSubscriptionManager.kt:898`, `:630`). Change the 10050
  and the old relays close at once, while peers holding our old list keep writing there.

### 8. We cannot tell which relays delivered a wrap
- `NostrEventRelay` keeps the first relay an event arrived on (`NostrDao.kt:574` returns early
  for an event already held). Whether a peer's inbox also delivered is lost, which is why the
  evidence above stops at "first arrived on".

## The plan

### Phase 0: Make it measurable (1 PR)
Nothing below lands on intuition.
- **Record every arrival relay** for gift wraps (kind 1059), not just the first: one
  `NostrEventRelay` row per relay, written before the early return. Wraps only, so the table
  stays small.
- **Log the routing decision** per wrap at debug level: recipient, inbox *known / unknown /
  stale*, where the inbox came from, and the target relays.
- **A routing harness in `giza-core/src/testFixtures`**: two in-memory relays and two
  identities, with the default DM relay list injectable so a test can run with *no* shared
  default. It drives the real `persistAndBroadcastGiftWrap` → broadcast queue → live
  subscription path.
- **The failing test that defines done**: A's inbox is R1, B's is R2, there is no shared
  default, and each holds only the other's npub. A→B and B→A must each arrive live, and again
  after the receiver was offline. It fails today on cause 1. It stays red until Phase 2, then
  guards every phase after.

**Exit:** the harness and the red test merged (`@Ignore` with a pointer to this doc), plus
arrival relays recorded on a device.

**Done:** `NostrEventRelayDao.insertIfAbsent`, called for every relay that delivers a gift wrap
already held; the routing log line in `persistAndBroadcastGiftWrap`; `RelayNetwork` in
`giza-core/src/testFixtures` (a relay that is `down` stands in for an absent shared default);
`InboxRoutingJvmTest`, whose two no-shared-relay cases fail on cause 1 and are parked with
`@Ignore` until Phase 2.

### Phase 1: Find a peer's inbox wherever they announce it (2 PRs)
One place decides where to look: `InboxDiscovery` in `giza-core/nostr/`.
- **Where to look, in order:**
  1. the default DM relays
  2. the indexers (`SignInSync.bootstrapRelays`)
  3. the peer's NIP-65 write relays, one hop, found from the indexers' 10002
  4. the peer's relay hint in the room
  5. the relay their last wrap arrived on

  The filter is `kinds: [10050, 10002], authors: [peer]`.
- **Who to ask for:** every room member and DM peer without a verified 10050, decoupled from
  kind 0. A named member with no inbox is the common case it misses today.
- **Freshness:** re-ask for a peer's 10050 when it is older than a day, on room open and before
  a send. The newest verified event wins, as `DmRelayRouting.extractVerifiedEvent` already
  decides.
- **Callers move onto it:** `DirectMessagePeerSync.requests`,
  `NostrDao.queueMissingDmRelayListSync`, and a new `followMemberInboxes` beside
  `followUnresolvedMemberProfiles` in `LiveSubscriptionManager`.
- **Tests:** a peer whose 10050 is only on their outbox, or only on an indexer, is found. The
  10002 hop happens once and no further. A stale list is re-asked.

**Exit:** on the moto g, every PR Reviews member has a verified 10050 stored.

**Done:** `InboxDiscovery` (`nostr/InboxDiscovery.kt`): REQs to the defaults, the indexers and
hints, ids bucketed by day so repeats collapse, and `needsLookup` for missing or day-old lists.
`DirectMessagePeerSync.queue` (chat screen and profile preview), the missing-list path in
`NostrDao.queueMissingDmRelayListSync` (hinting the arrival relay and the room hint), the hop in
`NostrDao.followOutboxForInbox` (a peer's 10002 at level 0), and
`LiveSubscriptionManager.followMemberInboxes` over `ChatRepository.peersNeedingInboxLookup`.
Pinned in `InboxDiscoveryJvmTest`. The device check is still to do.

### Phase 2: Deliver to the inbox once it is known (2 PRs)
- **One routing function:** `DmRelayRouting.targetsFor(recipient)`, used by every wrap
  producer:
  - `NostrNip17Dao.persistAndBroadcastGiftWrap`
  - `DmRelayWrapPublisher.dmRelaysOf`
  - `MarmotOutboundDao.dmRelaysForUser`
  - `SiblingRoomMaterializer`
  - `KeyPackageByIdSync`

  Today each reads the 10050 itself, so a fix in one misses the rest.
- **An unknown inbox is a state, not a silent fallback.** The wrap still goes to the defaults
  at once. It is also marked `inboxUnknown` on its `ChatMessageRecipient`, and Phase 1's
  discovery is queued for that peer.
- **Automatic re-delivery:** when a peer's verified 10050 is stored or changes, queue that
  peer's unexpired wraps to the relays not yet tried. This generalises `sendAgain`'s
  fresh-relay logic into a reconciler that watches
  `nostrEventDao().observeAuthorsWithKind(10050, …)`.
  - It is bounded by each wrap's `expiration` (docs/disappearing-messages.md). An expired wrap is
    never re-sent.
  - It respects `isBroadcastEventRevoked`.
- **Message status:** a message with a recipient whose inbox is still unknown says *finding
  their inbox*, not *sent*. "Sent" means it reached their inbox.
- **Tests:** the Phase 0 test goes green. Plus: an inbox learned after the send gets the wrap,
  an expired wrap is not re-sent, and a changed inbox gets recent wraps.

**Exit:** the Phase 0 test passes with no shared default relay.

**Done:** `DmRelayRouting.targetsFor` (relays plus `inboxKnown`), used by
`persistAndBroadcastGiftWrap`, `DmRelayWrapPublisher.dmRelaysOf`, `MarmotOutboundDao` and
`sendAgain`. `InboxRedelivery` runs when a peer's 10050 is stored (`NostrDao`). It queues every
wrap sent to them within seven days, unexpired and unrevoked, to the relays not yet tried, and
links each new broadcast to its line. The Marmot member paths (`MarmotInboundManager`,
`SiblingRoomMaterializer`) ask through `InboxDiscovery` too. "Inbox unknown" is derived when
read, from the recipient having no verified list, not stored as a column. The status text moves
to Phase 6, where it is shown. `InboxRoutingJvmTest` is green with no shared default;
`InboxRedeliveryJvmTest` pins the rest.

### Phase 3: Announce our inbox where others look (1 PR)
- **Publish our 10050 widely.** It goes to:
  - the default DM relays
  - the relays in the 10050 itself
  - our NIP-65 write relays
  - the indexers that accept it (check each one's NIP-11 first)

  The change is in `NotaryEngine.publishRelaysFor`, for kind 10050, and the same for 10002.
- **Re-announce on start** if our newest 10050 is missing from our own write relays: one
  `REQ` per start, bounded.
- **Imported profiles:** a 10050 written by another client may leave out the relays this app
  reads by default. Settings offers to add them, as a normal preference with the list shown.
  It is never a silent rewrite of someone's inbox.

**Exit:** a stock Amethyst account finds this profile's 10050 and its DM arrives.

**Done:** `InboxPublishing.relaysFor`, used by `NotaryEngine.publishRelaysFor` for kinds 10050
and 10002. `InboxPublishing.ensureAnnounced`, run once per foreground through
`NostrRepository.ensureOwnListsAnnounced`, re-broadcasts the newest stored, signed list to each
relay it has not reached. That includes a list another client wrote for an imported key.
`InboxPublishingJvmTest` pins both.

**Dropped:** offering to add the default DM relays to an imported profile's 10050. Delivery
does not need it: senders using this library already write to the defaults plus the list, and
other clients write to the list, which this app reads. The device check against Amethyst is
still to do.

### Phase 4: Honest relay hints (1 PR)
- **A participant's hint is the first relay of their verified 10050**, or none. It is never the
  relay a wrap came in on. Set it when the room is made and update it when their 10050
  arrives. Our own hint is our own inbox.
- **Fix the three sites** (`NostrDao.kt:1053`, `:3605`; `NostrNip17Dao.kt:96`, `:149`). Old
  rows are corrected lazily, as each member's 10050 arrives; no migration.
- Rumor `p` tags then carry hints a hint-routing client can trust.

**Exit:** on the moto g, this profile's hint in PR Reviews is `relay.primal.net`.

**Done:** `DmRelayRouting.inboxHintFor`. A room built from an inbound wrap hints each member at
their inbox, else at the sender's own `p`-tag hint, never at the relay it arrived on. A room made
here hints each member at their inbox, else at the room's default hint (the first default DM
relay, where every wrap goes anyway). `ParticipantDao.updateRelayHint` corrects every room's
hint when anyone's 10050 is stored, our own included. `InboxHintsJvmTest` pins the hints and the
`p` tags they become.

### Phase 5: A reader's safety net, measured first (1 PR, maybe none)
The read side stays our own inbox plus the defaults, with two bounded additions:
- **Grace for a moved inbox (always).** When our 10050 drops a relay, keep reading `#p=us` there
  for seven days. That is longer than a wrap's two-day back-dating and the default one-day
  expiry. It needs a small `RetiredInboxRelay(relay, readUntil)` table, because the old
  replaceable event is overwritten.
- **Misrouted mail (only if Phase 0 shows it).** Some clients write to a `p`-tag hint or to
  their *own* relays. A one-off probe at startup asks each room member's inbox relays for
  `#p=us` wraps not already held. Only if the probe finds any does it become a standing, bounded
  subscription: at most N extra relays, closed when nothing has arrived for a week. This is the
  "read beyond our own inbox" option, kept to the cases where it is shown to recover mail.

**Exit:** moving this profile's inbox loses no wrap sent under the old list (harness test).

**Done:** the grace part. `RetiredInbox` derives the retired relays from our older inbox lists,
which the event table already keeps, so there is no `RetiredInboxRelay` table and no migration.
`ChatRepository.getRetiredInboxRelays` feeds the live gift-wrap subscription, the catch-up and
the manual refresh. Nothing sends to a retired relay. The live subscription picks a relay up
when our list changes; it is let go when the list changes again or at the next foreground.
`RetiredInboxJvmTest` pins both.

**Not built:** the misrouted-mail probe. It waits on Phase 0's arrival rows from a device showing
wraps for us landing on relays we don't read.

### Phase 6: Say who you can reach (1 PR)
- **Room info marks a member whose inbox is unknown or stale**, and when one was last found:
  "We haven't found where %1$s reads messages. They may not get yours." The string goes in the
  catalogue, in sentence case.
- **Message info lists the relays each recipient's wrap reached**, marking which were their
  inbox. Phase 0's arrival rows supply the inbound side.
- All of this is reached through the existing info sheets; no new top-level surface.

**Exit:** the PR Reviews room shows each member's inbox state on the moto g.

**Done:** `ChatRepository.peersWithoutInbox`. In a NIP-17 room, the room-info member row says
"We haven't found where %1$s reads messages. They may not get yours yet." Each recipient row in
the message info sheet says "We haven't found where they read messages. It goes there once we
do." This is Phase 2's "finding their inbox" status, shown where delivery is already explained.
Keyed rooms show neither, because their messages go to the room's relays. Pinned in
`MessageInfoSheetJvmTest` and `InboxDiscoveryJvmTest`. The sheet doesn't yet mark which relay
rows were a recipient's inbox. The device check is still to do.

## Order and size

| Phase | Depends on | PRs | Risk |
|---|---|---|---|
| 0 Measure | — | 1 | low |
| 1 Discover | 0 | 2 | low: reads only |
| 2 Deliver | 1 | 2 | medium: re-sends, bounded by expiry |
| 3 Announce | — | 1 | medium: publishes to more relays |
| 4 Hints | 1 | 1 | low |
| 5 Safety net | 0, 2 | 0–1 | low |
| 6 Show it | 1, 2 | 1 | low |

Phases 3 and 4 can run beside 1 and 2. The harness test must pass with no shared default
before 5 and 6 start.

## Open questions
- **Retention on `ephemeral.mantra.press`.** If it keeps wraps for less than a wrap's back-dating
  window, today's catch-up already loses mail for anyone relying on it alone. Check its NIP-11
  and measure before Phase 2.
- **Which indexers store 10050.** `purplepag.es` is believed to; confirm the rest before
  Phase 3 publishes there.
- **Auth-required inboxes** (`auth.nostr1.com` appeared in an older 10050 here). A wrap sent
  there needs NIP-42 AUTH as the sender. Confirm the broadcast path authenticates before
  counting such a relay as delivered.
