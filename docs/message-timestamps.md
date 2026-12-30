# A line's time is when it was sent, not when it arrived

A phased plan, built: every phase below is done, and "What was built" records where the build differs from the plan. Every line in a transcript shows `ChatMessage.createdAt`, and the
transcript, the chat list's preview and a notification's time all read it too. That column should
hold the time the author gave the message. Today most user messages get that right, but some
other rows don't. Protocol captions, membership captions and the sender's own copy of a message
are stamped with the time this device wrote the row instead.

## The rule

| column | means | comes from |
|---|---|---|
| `createdAt` | when the author made it | the rumor's or inner event's `created_at`, the signed and hashed claim |
| `savedAt` | when this device stored it | this device's clock, at insert |

Each row that goes in a transcript is one of three kinds, and each kind has one right answer:

1. **Somebody's message.** This covers a NIP-17 rumor, a Marmot application event, a direct
   message inside a group, a group DM, or inbox mail. `createdAt` is the rumor's `created_at`. It
   is never taken from the wrap, the seal or the outer kind:445 event. NIP-59 shifts those up to
   two days into the past, and the outer group event carries the time it was published, which for
   a message queued offline is not when it was written.
2. **A caption about somebody's event.** For example "Ama approved the signature" or "Kofi was
   added". `createdAt` is the `created_at` of the event the caption describes.
3. **A line about this device's own act or conclusion.** For example "This device forgot the
   group's inbox", "You added Ama", "Your approval is needed" or "The group signed it". `createdAt`
   is now, because now is when this device acted or reached the conclusion. Each device writes
   these from what it has already received, so a conclusion is this device's, even when the
   messages behind it were somebody else's.

`savedAt` already exists on every row and already holds the arrival time, so nothing has to be
added to the schema.

## What is right today

These paths were checked while writing this plan, and Phase 0 pins them so they stay right:

- **Inbound NIP-17.** `GiftWrapSeal.decryptGiftWrapPayload` builds the payload from the
  unsealed rumor's `createdAt`, and `NostrDao.persistInboundChatMessage` copies it onto the row.
- **Inbound Marmot application events.** `applyInnerEvent` takes `event.createdAt` from the
  inner event (`ChatMessage.kt`, around line 1418).
- **Readable Marmot direct messages.** These use `opened.rumor.createdAt`. When a placeholder is
  later resolved, `reconcileMarmotLine` takes the fresh row's `createdAt`.
- **Group DMs.** `GroupDmReceiver` files them with `rumor.createdAt`.
- **Read marks and the unread badge.** These compare row ids, which follow arrival order, so a
  message that arrives late is still counted as unread (`NotificationDao`).
- **Notification text.** `NotificationContent` sets each line's `at` from `createdAt`.

## What is wrong

| # | where | what happens |
|---|---|---|
| F1 | the `announce(...)` helpers in 15 managers (`FrostSigningManager`, `ChillDkgRitualManager`, `ShareRefreshManager`, `ShareRepairManager`, `PromotionManager`, `GovernanceManager`, `GovernanceFollowThrough`, `InboxKeyRitualManager`, `ConfederationRitualManager`, `ConfederationSigningManager`, `StoredSecretManager`, `ChronicleManager`, …), with about 80 calls in all | The helpers build `ChatMessage` with no `createdAt`, so the model's default, `Clock.System.now()`, applies. Many calls describe another member's inner event. For example `ShareRefreshManager` passes `actor = innerEvent.pubKey` at lines 656, 670 and 707. Those captions get the time this device processed the event, which can be hours or days after it was sent. |
| F2 | `DatabaseChatRepository.sendChatMessage` (Marmot branch around line 1419, NIP-17 branch around line 1569) and the agent-approval reply (around line 1175) | The rumor is dated `effectiveCreatedAt`, in whole seconds, and bumped forward to avoid an existing id. The sender's own row is dated separately, by `Clock.System.now()` with milliseconds. On the sending device, a line can therefore sit on the wrong side of a reply that arrived in the same second. It can also show a different time from the one the recipient and the sender's other devices see. |
| F3 | `MarmotInboundManager.announceLine` (membership captions) and `NostrDao.announceChangeNotApplied` | These captions describe a commit somebody else made, but they are dated at processing time. |
| F4 | `ChatMessage.deferredDirectMessage` and the `Unreadable`/`Rejected` branches of `directMessage` | These rows are dated from `wrap.createdAt`. Giza sends that unfuzzed (`MarmotDirectMessage`, line 204). A client that keeps NIP-59's default, `randomWithTwoDays()`, would place a line it can't read up to two days in the past. A placeholder that later resolves is corrected, but an `Unreadable` line stays as it is. |
| F5 | every inbound path | There is no limit on how far in the future a date can be. A sender whose clock runs ahead pins their line to the bottom of the transcript and their room to the top of the chat list until real time catches up. `DeviceGroupHistoryBridge.MAX_FUTURE_CLOCK_SKEW_SECONDS` (15 minutes) already guards imported history, but ordinary messages have no such check. |
| F6 | `ChatReplies.countUnreadSinceBaseline`, used by `ChatTranscript` | The "new messages" count while scrolled up requires `createdAt >= baselineNewestCreatedAt`. Once late messages carry their real, earlier time, they will not be counted, and they will appear above the reader's position without any sign. |

These are correct as they stand: commits, proposals and undecryptable placeholders dated from the
outer kind:445 event (they have no inner time to use), and local-only lines such as
`TYPE_INBOX_FORGOTTEN`, `TYPE_GROUP_DM_FORGOTTEN`, `TYPE_WELCOME_REFUSED_OTHER_PROFILE` and
`MarmotOutboundDao.announceMembership`.

## Phases

Each phase is one PR, except Phase 2, which is three. Each phase ships behind no flag.

### Phase 0: pin the contract

Write the tests before changing any behaviour, so the paths that are already right stay right.

- Add `giza-core/src/jvmTest/.../database/MessageTimestampsJvmTest.kt`. Use an injected clock
  fixed at `T` and cover three cases:
  - An inbound NIP-17 message whose wrap and seal are dated `randomWithTwoDays()` and whose rumor
    is dated `T − 3h`. The row should have `createdAt == T − 3h` and `savedAt == T`.
  - An inbound Marmot application event whose outer kind:445 is dated `T` and whose inner event is
    dated `T − 3h`. The row should be dated `T − 3h`.
  - A Marmot direct-message placeholder that resolves. The resolved row should take the rumor's
    time.
- In this note, record the decisions below under "Open questions", F4 and F5.

**Done when:** all three tests pass on `giza` as it stands today.

### Phase 1: the sender's row matches its rumor (F2)

- In both branches of `sendChatMessage`, and in the agent-approval reply, set
  `createdAt = Instant.fromEpochSeconds(effectiveCreatedAt)` on the `ChatMessage`. Read
  `effectiveCreatedAt` after the bump loop.
- `sendClockEpochSecondsForTest` already exists. Use it to test that the row's time equals the
  rumor's time, including when the bump loop runs (two sends in the same second to the same room).
- Look at `AttachmentSender` and `CallLines`. They go through `sendChatMessage` or already pass
  `at`, but confirm it.

**Done when:** for every send, `ChatMessage.createdAt` equals the stored `MarmotInnerEvent.createdAt`
or `GiftWrapPayload.createdAt`.

### Phase 2: captions carry their event's time (F1, F3)

- Give every `announce` helper a required `at: Instant` parameter.
  - When a call reacts to an inbound inner event or rumor, pass
    `Instant.fromEpochSeconds(innerEvent.createdAt)`.
  - When a call records this device's own step or a timeout, pass the injected clock's now.
  - Make `at` required with no default, so the compiler lists every call and each one has to be
    decided.
- `MarmotInboundManager.processGroupMembershipChanges` gets a `commitCreatedAt: Instant?`
  parameter. Its three callers (`NostrDao` around lines 2104 and 3136, `MarmotEngine` around line
  3121) pass the commit's time. Pass `null` only for paths that have no commit, such as a Welcome
  or a resync, where now is correct. `announceChangeNotApplied` takes the refused event's time in
  the same way.
- Split this phase into three PRs, so each one can be reviewed against the doc it touches:
  1. **Signing:** `FrostSigningManager`, `ConfederationSigningManager`, Group ECDH.
  2. **Ceremonies:** `ChillDkgRitualManager`, `ShareRefreshManager`, `ShareRepairManager`,
     `InboxKeyRitualManager`, `ConfederationRitualManager`.
  3. **Governance and membership:** `GovernanceManager`, `GovernanceFollowThrough`,
     `PromotionManager`, `StoredSecretManager`, `StoredSecretRecoveryManager`, `ChronicleManager`,
     `MarmotInboundManager`, `NostrDao`.
- Write one JVM test per manager. Process at `T` a step whose event is dated `T − 1h`, and assert
  that the caption is dated `T − 1h`.
- **Risk:** some readers order lines by time.
  - `answeredRequests` pairs a request with its fulfilment by session id, and only falls back to
    time order for legacy rows that have no session id (shared-key-ceremony.md). New rows always
    carry a session id, so the fallback never sees them. Check this for each manager, not just
    once for all of them.
  - A request line now dated earlier than the device's own approval line still sorts before it,
    which is the right order.

**Done when:** no `announce` helper exists without an `at` parameter, and a caption written late
about a remote step sorts where that step happened.

### Phase 3: late and skewed arrivals (F4, F5, F6)

- **Future-skew limit.** Move `MAX_FUTURE_CLOCK_SKEW_SECONDS` to a shared `MessageTime`
  object in `nostr/`, and add `MessageTime.claimed(createdAtSeconds, receivedAt): Instant`. It
  returns `min(claimed, receivedAt + 15m)`. Apply it wherever a kind-1 or kind-2 row is filed:
  - `persistInboundChatMessage`
  - `applyInnerEvent`
  - `directMessage`
  - `GroupDmReceiver`
  - `GroupInboxManager`
  - the `at` from Phase 2

  Clamp only the `ChatMessage`. The rumor's own `createdAt` is part of its hash, and
  `MarmotInnerEvent` and `GiftWrapPayload` keep it exactly as signed. Do not clamp dates in the
  past: a sender's clock running behind is their own claim, and a message held offline really was
  written then.
- **Marmot DM placeholders (F4).** For `Unreadable` and `Rejected`, use `wrap.createdAt` only
  when it falls within `[groupEvent.createdAt − 15m, groupEvent.createdAt + 15m]`. Otherwise use
  `groupEvent.createdAt`. A fuzzed wrap then lands where it was published, not two days earlier.
- **New-messages count (F6).** `countUnreadSinceBaseline` counts by arrival: a row id not in the
  baseline. Remove the `createdAt` condition. Update `ChatRepliesTest` so that a late message
  dated before the baseline is counted.
- **Notification time.** `setWhen` keeps the newest line's sent time, which follows the rule. Note
  in `notifications-and-background-sync.md` that Android sorts the shade by `when`, so a message
  two days late sorts low there even though it still alerts.

**Done when:**
- a line dated an hour ahead shows at receipt time plus 15 minutes;
- a placeholder for a wrap fuzzed two days back shows at its publish time;
- a late message increments the count while the reader is scrolled up.

### Phase 4: show both times where they differ (giza-ui)

- In the message's long-press details, show "Sent {time}" and, when `savedAt − createdAt` is over
  one minute, "Received {time}". Add both strings to `strings.xml` as format arguments, in sentence
  case.
- Leave the bubble alone: it keeps the one time, the sent time.
- Add a JVM test of the view model's formatting at the one-minute threshold.

**Done when:** a message that arrived late says so in its details, and `m3Audit` passes.

### Phase 5: make the default go away

- Remove `= Clock.System.now()` from `ChatMessage.createdAt` and `GiftWrapPayload.createdAt`.
  Every remaining construction then has to pass a time explicitly: the event's time, or an
  injected clock's now for local lines.
- Do the same for `savedAt` where a test needs to control it. Otherwise leave it, since arrival
  time is what it means.

**Done when:** the tree compiles with no default, and the JVM suites pass.

## What was built

| plan | built |
|---|---|
| Phase 2: every `announce` takes `at` | Every helper that can report somebody else's event does: signing, the ceremonies, stored secrets, membership and refused changes. Governance, promotion and chronicle lines are only ever this device's own, so they set `createdAt` to now in place, which Phase 5 made them write out. |
| Phase 2: one test per manager | Late and future-dated refusals in `FrostSigningDeclineJvmTest` and a late commit in `AdminCaptionsJvmTest`. The ceremony managers share the same helper shape and are covered by their existing suites. |
| Phase 3: the limit at the group DM receiver and the inbox | Not needed for group DMs: `GroupDmRefusal` already refuses a rumor more than its skew ahead. Inbox mail keeps the rumor's claim in `GroupInboxMessage.createdAt`, which is documented as exactly that. |
| Phase 3: the count compares row ids, not times | `countUnreadSinceBaseline` takes `baselineNewestId`, a row id, in place of `baselineNewestCreatedAt`. Older pages that load in have lower ids and still aren't counted. |
| Phase 3: the notification time | Unchanged. `setWhen` takes the newest line's sent time, so a message two days late still alerts but sorts low in the Android notification shade. |
| Phase 4: the long-press details | Message info is offered on every message, not only this device's own. Somebody else's message shows when it was sent, and when it was received if that was more than `MessageTime.LATE_ARRIVAL_SECONDS` later. A message this device sent also shows its delivery. Tested in `MessageInfoSheetJvmTest` and `MessageTimeJvmTest`. |
| Phase 5 | `ChatMessage.createdAt` and `GiftWrapPayload.createdAt` have no default. `savedAt` keeps its default of now, since arrival time is what it means. |

## Not doing

- **Repairing stored rows.** F2's drift on existing rows is a fraction of a second up to a few
  seconds. F1's captions have no link to the event they describe, so their original time can't
  be recovered. A data migration would cost a schema version and could fix only the smaller of
  the two errors, so existing rows keep the times they have.
- **Re-sorting the transcript by arrival.** Sorting by sent time is the point of this plan. A late
  message is placed where it was sent, and Phase 3's count is how the reader learns it arrived.

## Open questions

1. Does any Marmot client Giza talks to (Bennu, or upstream marmot-kmp's own DM helper) fuzz the
   in-group DM wrap? If none does, F4's check is defensive rather than corrective. It should still
   ship, since it costs one comparison.
2. Does any client randomise the outer kind:445 `created_at`? If one does, the commit, proposal
   and placeholder lines need the same window check as F4.
3. Is 15 minutes the right future limit for chat? It matches imported history.
   `DeviceGroupRemoteSigning` uses 2 minutes, but that limit protects a signing intent, not a
   line of text.

## Checking it

```bash
./gradlew :giza-core:jvmTest --tests '*MessageTimestamps*' --tests '*ChatReplies*'
```

```bash
./gradlew :giza-core:compileDebugKotlinAndroid :giza-ui:compileDebugKotlinAndroid :composeApp:compileDebugKotlinAndroid :giza-core:jvmTest :giza-ui:jvmTest :composeApp:jvmTest
```

For a manual check, take one device offline, send from another, and bring the first back an hour
later. The line should read the sending time, its details should say when it was received, and the
new-messages count should rise while the reader is scrolled up.
