# Android performance: chat list, room and thread

Opening the chat list, a room's messages or a thread on Android shows the loading animation for
longer than it should, and the animation sometimes stops. This is the plan to fix that, in phases
that each land as their own small PRs.

## What was measured

On a moto g 5G (2024), Android 15, running the `0.1.0-DEBUG` build on 2026-12-30:

| Measure | Value |
|---|---|
| Cold start, to the first frame (`am start -W`) | 3.3 s |
| Cold start, to a usable screen (screenshot polling) | about 6 s: "Decrypting…", then "Opening profile…" until about 5.6 s |
| Frame times (`dumpsys gfxinfo`) | p50 6 ms, p90 26 ms, p99 450 ms; single frames of 1.9 s and 2.25 s, all "slow UI thread" |
| Database | `aux.db` 65 MB, with 22 MB of WAL not yet checkpointed |
| Rows | 7 rooms and 6,420 messages, 6,342 of them in one agent room (3.4 MB of content, 4,122 `agentProgress` lines); 36,757 broadcast-request relation rows |

**The animation stops because the main thread is blocked.** The indicator animates on the UI
thread, so a frame that takes 2 s freezes it.

**SQL is not the bottleneck.** Every query behind these screens takes under 10 ms against a copy
of this database on desktop. The time goes into three things:
1. Mapping whole, unpaged results into objects, again on every write to any of a dozen tables.
2. Deriving display state from those objects in composition, on the main thread.
3. A wait on the MLS engine before the room may show at all.

All of this is several times slower in a debuggable build, and the release build is not much
better: it is unminified and has no baseline profile.

### After Phases 0–4, on the same phone and data (debug build, 2026-12-30)

| Measure | Before | After |
|---|---|---|
| Cold start, to the first frame | 3.3 s | 2.3–2.7 s (4 runs) |
| Cold start, to the first usable screen | about 6.0 s | 5.2–5.4 s (3 runs) |
| Chat list, after "Skip for now" | not measured | about 1.35 s |
| Agent room (6,583 rows), tap to messages | not measured; loaded every row | about 1.0–1.2 s on reopening, 2.6 s on the first open after an install; reads 25 channel lines |
| A thread (7 replies), tap to replies | not measured; animated down from its root | about 0.9 s, opened at the newest reply |
| Scrolling back through the agent room | not measured | p50 11 ms, p90 38 ms, p99 73 ms, worst 117 ms, across several page loads |
| Opening the room, frames | single frames of 1.9 s and 2.25 s over a session | worst 600 ms (p99), on the debug build |

The room and thread had no "before" timing that can be taken now: the database is at schema 75,
and the build before it cannot open it.

What remains:
- **The startup gates** (spinner, "Loading preferences…", "Opening profile…") still take about 3 s
  between the first frame and the first screen (Phase 4.3).
- **Threads were the bulk of the agent room.** Twenty channel lines carried a thousand replies;
  2.2 now leaves them out of the channel's read.
- **Opening a room still has frames of 350–600 ms** in the debug build. Measure on the benchmark
  build before going further.
- **The debug build logs every incoming relay frame** at debug level, which adds overhead during
  sync in debug only.

## Causes

### Startup, before the chat list can load
- **A fixed wait.** `delay(2_100.milliseconds) // Looking busy...` runs before any navigation off
  the loading route (`NavigationViewModel.kt:218`). It is about a third of the cold start.
- **The database opens on the main thread, during composition.**
  - `remember(runtime) { runtime.auxDatabaseManager.auxDatabase }` (`GizaNavHost.kt:235`) forces
    the lazy open.
  - The open includes a directory lock, a Keystore unwrap of the database key and anchor checks.
  - On every open, `onDatabaseOpen` scans every secret table with no limit
    (`validateNoMalformedEncryptedRows`, `DatabaseSecretMigration.kt:2120`). It also runs the
    plaintext and FROST checks and the rollback-guard MAC.
  - The lazy repositories and engines in `GizaRuntime` are first constructed on the main thread
    too (`GizaNavHost.kt:266-294`), and so is `transitionActiveIdentity(null)` in
    `SovereignWalletViewModel.init`.
  - This is the likeliest source of the 2 s frames.
- **The home screen waits on a second query first.** `HomeViewModel` must load the profile, with
  every followed profile through `Connection` (`ProfileDao.kt:44`), before the chat list view
  model is even created (`HomeScreen.kt:245`). It needs only the public key, which the route
  already has. `GizaNavHost` runs the same query and the unread counts a second time for itself.
- **A screen on every cold start.** The cold start lands on the invite screen ("Who will you be
  passing the aux to?"), and the chat list follows only after "Skip for now".
- **Sync competes for the single writer as soon as an identity is set.** `SynchronizationEngine`
  re-queues work and reopens the inbox (`SynchronizationEngine.kt:339-411`).

### Build
- **Release is not optimised.** `release` has `isMinifyEnabled = false` and there is no baseline
  profile (`composeApp/build.gradle.kts:223`). Compose depends on R8 and a profile more than most
  code does.
- **Every row recomposes on every emission.** `giza-core` has no Compose compiler and no stability
  config, so `ChatMessage`, `LocalChatMessage` and `LocalChatRoom` are unstable in `giza-ui`.
  Every emission makes new instances, so every visible row recomposes.

### Chat list
- **The list carries and decrypts the MLS state of every room.**
  - The query is `SELECT ChatRoom.*` (`ChatRoomDao.kt:24`), which includes `mlsGroupState`.
  - `EncryptedChatRoomDao.observeChatRoomListByUserPublicKey` (`EncryptedDaos.kt:419`) then
    decrypts each room's state on every emission. The list never reads that state.
- **It re-runs on every message in any room.** It also re-runs on every `UPDATE ChatRoom`, and
  `updateMlsGroupState` writes one per processed MLS message. During sync that is a flood.
- **Finding each room's last message sorts the room's whole history.** There are two correlated
  subqueries with no `(chatRoomId, createdAt)` index, so each builds a temporary B-tree.
- **Inbound messages that change nothing visible still re-run it.**
  `RoomMlsGroupStateStore.kt:81-95` saves MLS state even for skipped-key cache updates.
- **The view model adds work on top.** `ChatRoomListViewModel` combines the list with the unread
  counts. On every emission it then:
  - runs a mention regex and a bech32 decode on every last message
  - re-subscribes the mentioned-profiles flow with `flatMapLatest`
  - deep-compares the whole list, MLS strings included, when it assigns `mutableStateOf`
  
  It applies no `distinctUntilChanged`.
- **Each row redoes work on every recomposition, without `remember`.** That includes the preview
  text (the mention regex and bech32 again, call, approval and reply decoding), the title parts and
  the timestamp formatter. Every row also reads the whole UI state's `unread` map, so one count
  change recomposes every row.
- **The same query runs underneath the room screen**, which uses it for its participants
  (`ChatMessageListViewModel.kt:515`), while `ChatRoomListViewModel` keeps it running as well.

### Opening a room: two loads in sequence
- **Stage A, the room record.** It waits on:
  - `findChatRoomById`, then `pendingPromotion` (`ChatRoomMessagingViewModel.kt:49-73`).
  - `pendingPromotion` reaches `MarmotEngine.groupFor`, then `ensureRestored()`, which takes the
    writer connection, `restoreMutex` and possibly the state-transition lock. Otherwise it reaches
    `toMlsGroup()`, which rebuilds an MLS key schedule.
  - Three `findChatRoomById` calls each decrypt `mlsGroupState`.
  
  The chat list already held this `LocalChatRoom` and passed only its id.
- **Stage B, the messages.** It cannot start until stage A finishes.
  - `TRANSCRIPT` is `SELECT * … WHERE chatRoomId = ? ORDER BY createdAt DESC, id DESC`, with no
    limit (`ChatMessageDao.kt:43`).
  - Each message carries ten `@Relation`s: delivery receipts, delivery requests, recipients and
    link previews, including the `imageBytes` blobs.
  - Room invalidates whole tables, so any relay acknowledgement or profile sync in any room re-runs
    the entire history.
- **About ten more IO jobs start at the same time** in `ChatMessageListViewModel.initiate()`:
  synchronisation, ceremonies, history requests, signing resumption and a 2-second transfer poll.
  `MarkReadWhileVisible` writes `ChatRoom` on entry, which invalidates the chat list flow again.
- **Reactions and rumor aliases each load every gift-wrap payload in the room**, and SHA-256 every
  one of them on every emission (`DatabaseChatRepository.kt:568-600`).

### Rendering the transcript, on the main thread
- **The whole list is processed in composition on every emission:**
  - `ChatThreads.partitionTranscript` (regex per message) runs 2–3 times.
  - `AgentApprovals.resolveDecisions` (JSON decoding per message) runs twice.
  - `answeredRequests` and `settledRequests` are O(N×R) and are not remembered.
- **Several rows redo O(N) work on every emission:**
  - Each quoted reply scans the whole list (`ChatTranscript.kt:971`).
  - `participantFor` re-maps the participant list.
  - `reactionTalliesFor`, `nameFor` and the date format run per row with no `remember`.
    `toFormattedTimeAndDateString` builds a formatter on every call.
- **Rows are built expensively:**
  - Each row is a `BoxWithConstraints`, which is a subcomposition, only to read `maxWidth`.
  - There is no `contentType` across about ten kinds of row.
  - Every row holds a `DropdownMenu` and a hover source.
  - Every row reads list-wide state (`openMessageActionsFor`, `highlightedMessageId`,
    `transferProgress`), so a change to any of it recomposes every visible row.
- **Images are decoded on the main thread:** the link-preview bitmap (`LinkPreviewCard.kt:82`),
  ThumbHash, and a full re-read of each attachment file when its row enters the screen.

### Thread
- **A thread is never queried.** It is partitioned in Kotlin out of the full room transcript
  (`threadRootEventId` is indexed but unused), so it carries every cost above. It adds a
  `resolveDecisions` over the whole room, and an `animateScrollToItem` from the top to the bottom
  on every open and every reply (`ChatThreadPanel.kt:326`).

### Indexes missing (schema v74)
- `ChatMessage(chatRoomId, createdAt, id)`.
- `ChatMessage.marmotInnerEventId`, `giftWrapPayloadId` and `marmotGroupEventId`: foreign keys
  with `CASCADE`, used at ingestion.
- `chatMessageId` on all three `ChatMessage…Relation` tables, which have no index at all.
- `Participant(chatRoomId)`, `ChatRoom(userPublicKey)`, `MarmotInnerEvent(chatRoomId, kind)` and
  `GiftWrapPayload(chatRoomId, kind)`.

## The plan

### Phase 0 — Make it measurable (1 PR)
Nothing below should land on intuition alone.
- **A `benchmark` build type**: R8 on, `profileable`, not debuggable, debug-signed, its own
  application id suffix. Every measurement in this plan is taken on it, not on `debug`.
- **Trace sections** with `androidx.tracing`'s `trace("…")`, around:
  - the three loads (chat list first emission, stage A, transcript first emission)
  - `partitionTranscript` and `resolveDecisions`
  - the transcript's first frame
- **`reportFullyDrawn()`** when the chat list and the transcript first draw real rows.
- **`docs/scripts/perf-trace.sh`** records a Perfetto trace of three journeys on a connected phone
  and prints TTID, TTFD, the slow-frame count and the longest main-thread slice:
  1. cold start to the chat list
  2. opening the largest room
  3. opening a thread in it
- **A JVM test that counts transcript emissions** while a burst of relay acknowledgements lands
  in another room. It lands with Phase 2.4, which is what makes it pass.

**Done:** the `benchmark` build type, `traceSection` (`giza-core/…/diagnostics/PerfTrace.kt`)
around `partitionTranscript` and `resolveDecisions`, `ReportDrawnWhen` on the chat list, and
`docs/scripts/perf-trace.sh`.

**Exit:** a baseline table for those three journeys on this phone, filled in in this document.

### Phase 1 — Quick wins that change no behaviour (5 small PRs)
0. **Startup off the main thread, and the fixed wait gone.**
   - Delete the 2.1 s `delay` in `NavigationViewModel.observeProfile`.
   - Open `auxDatabase` on `Dispatchers.IO`, in a `produceState` or a view model, rather than in a
     `remember` during composition. The storage-integrity screen still shows on the result.
   - Touch the lazy runtime members off the main thread too.
   - Start the chat list query from the route's `activeUserPublicKey`, in parallel with the
     profile query, not after it.
1. **Release build.**
   - `isMinifyEnabled = true` and `isShrinkResources = true`, with keep rules for kotlinx
     serialization, quartz, JNA and native libraries, and Room.
   - A baseline profile generated from the Phase 0 journeys and shipped through
     `profileinstaller`.
   - Kermit's minimum severity set to `Warn` outside debug.
   - **Done:** R8 with names kept (`composeApp/proguard-rules.pro`), the native, protocol and
     database-model packages kept whole, and Kermit at `Warn` outside debug. The R8 benchmark build
     started on the phone in 1.3 s to its first frame and reached the landing screen with no
     missing-class errors. Sign-in, MLS and calls are **not yet smoke-tested** under R8: do that
     before the next release. An app-specific baseline profile needs a generator run over the
     Phase 0 journeys on a phone with data. Until then the profiles the libraries ship are
     installed by `profileinstaller`.
2. **Indexes.** One schema bump, 74 → 75, adds every index listed above, as a Room `AutoMigration`
   with a migration test. Cheap to do, and it also speeds up ingestion, which holds the writer
   lock that stage A waits on.
3. **A chat list that carries no secrets.**
   - **Done.** `observeChatRoomSummaryListByUserPublicKey` selects every room column but
     `mlsGroupState`, which reads `ChatRoom.MLS_STATE_ELIDED` (`""`) where there is state. So
     `mlsGroupState != null` still says "group" everywhere it is asked, and `toMlsGroup()` refuses a
     summary row.
   - The callers that only ask which rooms are groups, or read participants and ids, use it:
     - the chat list
     - the room's participants
     - the ceremony and member-action screens
     - notification read-sync, group DM inboxes
     - confederation ids and member-profile sync
   - `followGroupMembership` still reads the full rows, because it needs each room's announced
     relays.
   - `distinctUntilChanged()` follows the list's combine.
   - Dropped: skipping unchanged `updateMlsGroupState` writes. Those saves do change the state
     (the skipped-key cache), and a cached comparison could drop a needed one. The list no longer
     decrypts on them anyway.
   - Moved to Phase 3.1: the row model (mentions, preview, title and timestamp computed once) and
     per-row unread counts.
4. **Stage A stops waiting on the engine.**
   - **Done.** The room is `Loaded` right after `findChatRoomById`. Its promotion offer comes from
     `observePendingPromotion`, which now counts only this room's offers and acceptances, on the
     new `(chatRoomId, kind)` index, rather than every room's.
   - `ChatRoomOpensBeforePromotionJvmTest` holds the room open with an offer check that never
     finishes.
   - Not done: seeding the room from the chat list's row. The list's rows are now summaries without
     MLS state, and the room's view models restore the group from theirs, so the room still reads
     its own row once.

**Exit:** the room spinner appears only for the transcript query, and the chat list stops
re-running during an MLS sync.

### Phase 2 — The transcript pipeline (5–6 PRs; the largest gain)
1. **Page the transcript.** A keyset window on `(createdAt, id)`:
   - `observeLatest(chatRoomId, limit = 80)`, plus `loadBefore(cursor)` as the list nears its
     oldest row.
   - Implement it with `room-paging` if it fits KMP and `reverseLayout`; otherwise as a hand-made
     window flow.
   - Search, jump-to-reply and opening an old thread root then load around a target.
   - **Done.** `observeChatMessagesByChatRoomId(chatRoomId, limit)` reads the newest `limit`
     main-channel lines, every line since the oldest of them, and the whole of every thread those
     lines touch.
     - It counts main-channel lines, not rows. In the agent room only 20 of the 998 lines newer
       than its latest thread root are in the channel, so a window of rows was mostly thread
       replies, drawn as orphans with their roots outside it.
     - The view model starts at 25 (`TRANSCRIPT_PAGE`) and widens by a page when the reader comes
       within 15 items of the oldest. `Loaded.canLoadOlder` says when there is more.
     - On the phone's data, 20 channel lines are 1,021 of the room's 6,583 rows.
     - The remaining cost is threads, which is what 2.2 (threads by query, the channel without
       their replies) addresses.
   - A search, and a route to a thread whose root is older than the window, read the whole history.
   - A reply quoting a line older than the window looks that line up on its own
     (`findQuotedMessage`) instead of saying it is unavailable. Jumping to such a line needs the
     reader to scroll back to it first.
2. **Query the thread.** Run `WHERE threadRootEventId = ?` plus the root, on the existing index,
   instead of partitioning the room in Kotlin. The thread screen stops depending on the room
   transcript being loaded.
   - **Done.** The channel's window leaves out every reply attached to a thread, by the
     partition's rule written in SQL (`ATTACHED_REPLY` in `ChatMessageDao`): an attachable kind,
     not naming itself, under a root that is a plain channel line. Orphans stay in the channel.
   - `observeThreadSummaries` counts each thread for its chip, and `observeThread` reads the open
     thread on its own (`ChatMessageListViewModel.threadLookup`).
   - `observeThreadApprovalLines` brings the few approval prompts and answers that sit in threads,
     for the room's decisions and its pending strip.
   - A route to a thread waits for the thread's query rather than reading the whole history.
   - The window now counts channel lines directly, 25 a page.
3. **Slim the row.**
   - Replace the ten relations with a summary computed in SQL: delivery state as counts or a
     status, recipients as a count, the link preview without `imageBytes`.
   - Load preview images per row through Coil, keyed by id.
   - Load the full relations only for the message-info sheet.
4. **Narrow what invalidates what.** Split into:
   - a messages flow that reads only `ChatMessage`
   - a delivery flow scoped to the visible window
   - a profiles flow
   
   Combine them in the view model, with `conflate()` on the result. A relay acknowledgement then
   re-reads delivery for 80 rows, not the whole history. The Phase 0 emission count becomes the
   test.
5. **Derive once, off the main thread.**
   - Build one immutable `TranscriptModel` in the view model on `Dispatchers.Default`, incrementally
     where the window only gained rows. It holds:
     - the thread partition and the approval decisions
     - answered and settled requests
     - a message-by-id index, used for quoted replies
     - reaction tallies by target, participants by key
     - formatted timestamps, from one cached formatter
   - Expose it as a `StateFlow` of `@Immutable` types with `ImmutableList`.
   - Composition reads it and computes nothing.
   - **Done (first cut):** `ChatMessageListUIState.Loaded` carries `partitioned`,
     `approvalDecisions`, `answeredRequests` and `settledRequests`. The view model builds the
     state on `Dispatchers.Default`, conflated, and the transcript, the room screen and the thread
     panel read those fields instead of computing them in composition. The quoted-reply index,
     reaction tallies, participants by key and timestamps remain for Phase 3.1, which builds the
     row model.
6. **Store the rumor id.**
   - Compute `rumorEventId` once, when the payload is filed, and store it in a column.
   - Reactions and aliases share one upstream with `shareIn` instead of two full loads that each
     hash.
   - `observePendingPromotion` moves onto the new `MarmotInnerEvent(chatRoomId, kind)` index.

**Deferred, now that 2.1 and 2.2 bound each read to a window of the channel:**
- 2.3: the slim row and preview images.
- 2.4: splitting invalidation, and the emission-count test.
- 2.6: the stored rumor id. Payload volume is small on the devices measured.

Each re-read is now about 80 rows with their relations rather than a room's whole history. Do
these if the Phase 0 traces still show the transcript query after Phase 1.

**Exit:** opening the largest room costs the same as opening a 20-message room, and a burst of
relay acknowledgements produces no main-thread work in an open room.

### Phase 3 — Rendering (3 PRs)
1. **Rows.**
   - Add `contentType` to the transcript and thread lists.
   - Replace the per-row `BoxWithConstraints` with one width read at the list level, or with a
     `widthIn` from a `layout` modifier.
   - Compose `DropdownMenu` only when its row's menu is open.
   - Pass rows booleans (`isHighlighted`, `isMenuOpen`) and stable lambdas rather than list-wide
     state, so a change recomposes one row.
2. **Stability.**
   - Map database entities to UI models in `giza-ui`, or add a `stabilityConfigurationFiles` entry
     for `mobi.giza.compose.database.model.*`. They are immutable data classes, and the config
     says so to the compiler.
   - Check the compiler's metrics report shows the row composables as skippable.
3. **Images and text.**
   - Decode the link-preview image and ThumbHash off the main thread (`produceState` on
     `Dispatchers.Default`, or a Coil fetcher).
   - Cache decrypted attachment bytes by id.
   - Build the markdown `AnnotatedString` once per content and colour scheme.
   - Open a thread already at its last reply (initial scroll index) rather than animating there.

**Done (first cut):**
- Timestamp formats are built once, not per call (`extensions/Instant.kt`).
- The transcript and thread lists carry `contentType`.
- The transcript reads its width once per list rather than through a `BoxWithConstraints` per row.
- `giza-ui/compose-stability.conf` declares the engine's immutable models stable.
- Link-preview images decode on `Dispatchers.Default`.
- A thread opens at its newest reply instead of animating there.

Not yet done:
- the row model, with mentions, preview and title computed once and per-row unread counts on the
  chat list
- hoisting list-wide state out of rows
- composing a row's menu only when it is open
- caching attachment bytes

**Exit:** p99 frame time under 50 ms while scrolling the largest room, on the benchmark build.

### Phase 4 — Startup and contention (3 PRs)
1. **The checks run on every database open.**
   - Run `validateNoMalformedEncryptedRows` and the plaintext and FROST scans once per schema or
     key change, recorded in a marker row, rather than on every open. Keep the rollback-guard MAC
     on every open: it is the check that has to be fresh.
   - Decide with the security notes (`docs/storage-security.md`) before changing this, since it is
     a deliberate guard.
   - Decide whether the invite screen belongs on every cold start or only until it has been seen
     once.
2. **The time to first frame (3.3 s).**
   - Trace `Application.onCreate` and the first composition.
   - Defer whatever the first screen does not read, such as relay connections, the torrent engine
     and sweepers, until after first draw.
   - Make sure the baseline profile covers the startup path.
3. **The startup gate ("Decrypting…" and "Opening profile…").**
   - Measure the Keystore decrypt and the phrase derivation behind "Decrypting…" and "Opening
     profile…".
   - Cache the derived public values (npub, profile id) beside the seed, so the chat list can draw
     from the database before the engine finishes restoring.
4. **Writes that do not starve reads.**
   - Batch sync ingestion into transactions. That cuts both fsyncs (`synchronous = FULL` stays, as
     a security decision) and invalidations, since Room notifies once per transaction.
   - Find why the WAL reached 22 MB: a long-lived reader blocks checkpoints. Checkpoint when idle.
   - Add a check that no UI read path takes `useWriterConnection` or an engine lock.

**Done:** background sync is scheduled off the main thread (`GizaApplication`), so the first
`WorkManager.getInstance` no longer delays the first frame. `PhoenixGlobal` builds everything
lazily, so `onCreate` has nothing else to move without a trace that points at it.

**Found:** the 22 MB `-wal` is most likely a high-water mark rather than unread frames. A passive
checkpoint resets the log without shrinking the file, and the truncating
`scrubFreedPagesVerified` runs only after a secret is deleted. A `journal_size_limit` would cap the
file if it matters; it does not slow reads by itself.

**Left for a decision or a profiler:**
- 4.1, the checks on every open. This is a security trade-off, so it is for whoever owns
  `docs/storage-security.md`.
- 4.3, caching derived public keys for the startup gate. It needs a trace of the Keystore decrypt
  and the derivation first.
- 4.4, batching ingestion writes. It touches the ingestion paths of every protocol and needs the
  Phase 0 traces to choose where.

**Exit:** a cold start to a usable chat list in under 2 s on this phone, on the benchmark build.

## Order and expected gains

| Phase | Effort | Main effect |
|---|---|---|
| 0 | 1–2 days | Numbers to hold every later PR to |
| 1 | 4–5 days | Cold start about 2 s shorter; 2–3× faster everywhere from the build; room spinner no longer waits on the engine; chat list calm during sync |
| 2 | 1.5–2 weeks | Room and thread opening independent of history length; no churn while open |
| 3 | 1 week | Smooth scrolling; no frozen frames from row recomposition |
| 4 | 1 week | Faster cold start and gate |

Phases 1.0, 1.1 and 1.4 are worth doing first, even before the Phase 0 tooling is complete. They
are low risk and address the most visible symptoms:
- 1.0 removes 2.1 s of fixed wait and the main-thread database open from every cold start.
- 1.1 makes everything faster.
- 1.4 stops the room spinner waiting on the engine. Phases 2.1 (paging) and 2.5 (derivation off
the main thread) are the ones that fix the agent room specifically, and they can proceed in
parallel. 2.1 touches the DAO and the view model's input; 2.5 touches its output.

## Not changing
- `secure_delete` and `synchronous = FULL`. These are deliberate (`SecureDeleteDriver.kt`).
  Batching makes their cost tolerable.
- The field encryption of `mlsGroupState`. The fix is to stop reading it where it is not needed,
  not to stop encrypting it.
