# The thread screen

A plan to give a message thread a screen of its own: its own app bar and back button. Back from it,
whether by the button, the system gesture, the iOS edge swipe or Esc on the desktop, returns to the
room's messages where the reader left them. Today it takes them out of the room.

Written against `6145b84e` on 2026-12-26 and built on `claude/message-thread-detail-nav-49edc0`, one commit
per phase, with each phase's record below it. Left: the device checks and the notification tap.

## Where Giza is today

- **A thread is a flag on the room's view model.** `ChatMessageListViewModel.activeThreadRootEventId`
  (`ChatMessageListViewModel.kt:127`) is a plain `mutableStateOf`. Opening a thread sets it and
  closing clears it (`:432–440`). It is not saved, so a rotation or process death loses it.
- **The room screen draws the thread in one of three ways** (`ChatRoomMessagingScreen.kt:535–571`):
  - no thread, so the transcript;
  - side by side, with the transcript and a `ChatThreadPanel` divided by a rule;
  - compact, where the panel *replaces* the transcript inside the room's own `Scaffold`.
- **Which way depends on the local width, not the window.** `BoxWithConstraints` compares
  `maxWidth` with `SideBySideThreadMinWidth = 760.dp` (`:300`, `:1561`). That goes against
  the CLAUDE.md rule to read the window through `MaterialTheme.breakpoint`.
- **The compact thread is not a screen.** `shouldShowRoomTopBar` (`:1563`) hides the room's
  `TopAppBar`. The panel then draws a header of its own: a `Row` with an `ArrowBack`
  `IconButton` (`ChatThreadPanel.kt:194–245`). It has no `TopAppBar` and no
  `NavigateBackButton`.
- **Nothing handles back.** There is no `BackHandler` in the app, only a commented-out TODO in
  `SovereignWalletStartupScreen.kt:402`. With a thread open on a phone:
  - system back pops `ChatRoomMessagingRoute`, and the reader leaves the room;
  - in the home screen's detail pane, back leaves the home screen.
- **The transcript forgets its place.** Its `LazyListState` is `remember`ed inside
  `ChatTranscript` (`ChatTranscript.kt:315`). The compact thread takes the transcript out of
  composition, so coming back lands on the newest message and not on the thread's root.
- **The thread's draft is lost.** `remember(rootEventId) { TextFieldState() }`
  (`ChatThreadPanel.kt:110`) survives neither a rotation nor leaving the thread.
- **Entry points.** A thread opens from three places in the transcript, Reply in thread
  (`ChatTranscript.kt:987`), the action sheet (`:1219`) and the reply-count chip (`:1326`), and
  from the pending-approval strip (`ChatRoomMessagingScreen.kt:492`).

## Decisions

**D1. Below the side-by-side width, a thread is a full screen.** It has its own `Scaffold`, and
its `TopAppBar` holds:

- the title `thread_title`, with the reply count under it;
- `NavigateBackButton` in the leading slot.

Each way of going back closes the thread and shows the transcript where the reader left it: the
button, system back (including predictive back), the iOS edge swipe and desktop Esc. Scrolling to
the root on the way back was planned and not built (Phase 3).

**D2. The thread is a level of the room screen, not a `NavHost` entry.** The thread needs the
room's `ChatMessageListViewModel`, and a route of its own cannot reach it cleanly:

- **A second instance per entry would repeat side effects.** `initiate()` (`:498–511`)
  schedules synchronisation, asks for group history and resumes signing sessions, and a second
  instance would do all three again.
- **Reaching into the room entry's store fails in the detail pane.** There is no such store:
  the pane's view models live in a `rememberViewModelStoreOwner()` inside `HomeScreen`
  (`HomeScreen.kt:340`).

A level inside the room screen works the same way on a phone and in the pane. The reader sees no
difference from a route. D5 covers deep links.

**D3. One source of truth.** The only state is `activeThreadRootEventId`, and it is saved. The
presentation is derived from it, so resizing the window changes how the thread is drawn and never
whether it is open.

**D4. The window decides side by side.** A pure function, `threadLayoutFor(breakpoint,
isDetailPane): ThreadLayout { Beside, FullScreen }`, makes the choice:

| Where the room is | `Beside` from | Why |
|---|---|---|
| Pushed route | `Expanded` (840dp) | the transcript keeps ≥ 380dp beside a 460dp panel |
| Home detail pane | `Large` (1200dp) | the pane is 1200 − 412 = 788dp, which clears today's 760dp |

`isDetailPane` is `onNavigateBack == null`, the convention the screen already follows. This
function replaces `SideBySideThreadMinWidth` and `shouldShowRoomTopBar`.

Settled on 2026-12-26: wide windows keep the thread beside the messages, as M3's supporting pane,
rather than a full screen at every width.

**D5. A route can open a thread.** `ChatRoomMessagingRoute` gains `threadRootEventId: String? =
null`. Opening that route shows the thread on top of the room. The first back returns to the
transcript and the second leaves the room. Every existing caller keeps the default.

**D6. Back closes a side-by-side thread too.** The thread was opened last, so back closes it
first, and Esc on a wide desktop window does what the X does.

## Phases

One commit per phase. Phases 1–3 make one reviewable PR (the fix), and Phase 4 is a second.

### Phase 1: save the state and choose the layout from the window

1. Back `activeThreadRootEventId` with `SavedStateHandle`. The factory takes
   `createSavedStateHandle()`. `openThread`/`closeThread` write through it, and the setter
   stays private.
   - **Check first:** the pane's `rememberViewModelStoreOwner()` may not supply the
     `SavedStateRegistryOwner` that `createSavedStateHandle()` needs.
   - **If it does not:** mirror the id in a `rememberSaveable` in `ChatRoomMessagingScreen` and
     call `openThread` on restore. That way the pane and the route behave the same.
2. Make the thread draft survive a rotation: `rememberSaveable(rootEventId, saver =
   TextFieldState.Saver)`.
3. Add `ThreadLayout` and `threadLayoutFor` next to `listPaneWidthFor`
   (`ui/theme/Panes.kt`).
4. In `ChatRoomMessagingScreen`, replace the `BoxWithConstraints` width test with
   `threadLayoutFor(MaterialTheme.breakpoint, onNavigateBack == null)`. Delete
   `SideBySideThreadMinWidth` and `shouldShowRoomTopBar`.

Tests:

- `ThreadLayoutJvmTest`: every breakpoint × {route, pane}, against the D4 table.
- `ChatThreadsJvmTest`: the open thread survives the view model being rebuilt from the same
  `SavedStateHandle`.

Visible change: the side-by-side switch moves from 760dp of local width to the D4 breakpoints.

**Built.** No view model in the app uses `SavedStateHandle`, and the pane's store owner would need
checking on every platform, so the open thread is mirrored in a `rememberSaveable` held above
`ScreenStateTransition` in `ChatRoomMessagingScreen`. The view model stays the truth while it lives.
`ChatThreadRestoreJvmTest` throws the view models away with the composition, as a process death
does, and fails without the mirror. It saves and restores through its own `SaveableStateRegistry`,
because `StateRestorationTester` is not implemented on the desktop. `ThreadFixture` is the room
with one thread that the later phases' tests use too.

After review, the drafts moved up beside the mirror. `ScreenStateTransition` keys each branch by
the state's class, and a class's hash changes with the process, so nothing saved inside the loaded
branch comes back after a process death. The thread's screen and its pane are also different
places in the composition, so a resize across D4's threshold dropped the draft. `ThreadDrafts`
holds each thread's draft by root id, above both the state transition and the layout switch.
`ChatThreadDraftJvmTest` resizes both ways with a draft open and fails with the draft held in the
thread, and the restore test now checks the draft too.

### Phase 2: the thread becomes a screen

1. Split `ChatThreadPanel` into two parts:
   - `ChatThreadContent`: the root message, the replies, the approvals and the composer, with no
     header;
   - `ChatThreadPaneHeader`: today's header, keeping the X, used only for `Beside`.
2. Add `ChatThreadScreen(viewModel, activeUserPublicKey, thread, onNavigateBack)`. It contains:
   - a `Scaffold` with the snackbar host;
   - a `TopAppBar` with the title and reply count, and `navigationIcon = { NavigateBackButton {
     dismissKeyboard(); onNavigateBack() } }`;
   - `ChatThreadContent` inside `Modifier.padding(innerPadding).readableContent()`, with
     `imePadding()` as the room screen has it.
3. In `ChatRoomMessagingScreen`'s `Loaded` branch, when the layout is `FullScreen` and a thread
   is open, render `ChatThreadScreen` *instead of* the room's `Scaffold`. The room's bar then
   never has to hide itself.
   - Wrap the choice in an `AnimatedContent`. Under `MaterialTheme.reducedMotion` it fades with
     `defaultEffectsSpec`. Otherwise it slides in from the end with `defaultSpatialSpec`.
   - `KeepOffScreenCaptures` and `MarkReadWhileVisible` stay above the switch, so a note to self
     stays protected and the room stays read while its thread is open.
4. Move the reaction-details and emoji-picker sheets (`:574–614`) into a `ChatRoomSheets`
   composable that is called once, above the switch, so both screens can open them.
5. Move every user-visible string to the catalogue, in sentence case. That includes the bar's
   `contentDescription = "View details..."` (`:398`), which this phase touches.

Tests:

- `ChatThreadScreenJvmTest`: the bar shows `Thread` and the reply count, `UiTestTags.NAVIGATE_BACK`
  is present, and clicking it calls `onNavigateBack` once.
- Extend `NavigateBackButtonJvmTest` so the room screen with a thread open still has exactly one
  back button.

**Built.** `ChatThreadPanel` became three parts: `ChatThreadContent`, `ChatThreadPane` (the X
header) and `ChatThreadScreen`. They stay in `ChatThreadPanel.kt` to keep the diff readable, and none
of them is public: only the room screen places a thread, so a host never needed them. The
switch is an `AnimatedContent` keyed by the thread's root, so a new reply updates the screen in
place. It moves with `NavigationMotion.level`, the same push and pop the `NavHost` uses, made
generic over the state for this. The sheets stayed in the room screen's loaded branch, already
outside both screens, so step 4 needed no new composable. The room's details button now reads
`chat_details` ("Details"). `ChatThreadScreenJvmTest` covers one back button on a phone, the pane
at 1000dp for a pushed room, and the full screen in the home pane at the same width. That last
case, and not `NavigateBackButtonJvmTest`, is where "exactly one back button" is checked.

### Phase 3: back returns to the messages

1. Declare `org.jetbrains.androidx.navigationevent:navigationevent-compose` in the catalogue.
   Version 1.1.0 already resolves through navigation-compose 2.10.0, so pin that version.
2. In the `Loaded` branch add `NavigationBackHandler(isBackEnabled = activeThread != null)`.
   `onBackCompleted` runs `dismissKeyboard()` and then `closeThread()`.
   - **Why it wins:** the handler is composed inside the room destination, so it takes
     precedence over the `NavHost`'s pop. In the pane it takes precedence over the activity
     finishing.
   - **Predictive back:** drive the `AnimatedContent` from the gesture's progress so the
     transcript shows from behind as the reader drags (Android 14+, iOS swipe). If that does not
     fit in this phase, a plain transition on completion is acceptable.
3. On the desktop, confirm that Esc reaches the handler. If it does not, add an
   `onPreviewKeyEvent(Key.Escape)` on the thread screen's root that calls the same close.
4. Keep the transcript's place:
   - lift `listState` out of `ChatTranscript` into a parameter that defaults to today's
     `rememberLazyListState()`;
   - hold it in the `Loaded` branch with `rememberSaveable(saver = LazyListState.Saver)`, so it
     outlives the transcript leaving composition and also survives a rotation;
   - on close, if the root is off screen, scroll to it and use the existing
     `highlightedMessageId` flash (`ChatTranscript.kt:316`) to show where the thread was.

Tests (`ChatThreadBackJvmTest`, a Compose UI test with a `TestNavHostController`):

- **Phone, compact width:** start at Home, push the room, open a thread, dispatch back. The
  transcript is shown and the room is still the current entry. Dispatch back again and Home is
  current.
- **Home detail pane, `Expanded` window:** open a thread in the pane and dispatch back. The pane
  shows the transcript and the room is still selected. Place this test next to
  `ChatPaneSelectionJvmTest`.
- **`Beside`:** back closes the panel and the room stays.
- **Scroll position:** the root message is visible after back.

**Built.** A `NavigationBackHandler` in the loaded branch is enabled whenever a thread is open,
whether full screen or beside the transcript. Three things differ from the plan:

- **Esc needed no fallback.** Desktop Compose turns an unconsumed Esc into a back event in
  `ComposeSceneMediator`. A test scene has no mediator, so Esc is in the checks by hand and not
  in a test.
- **Predictive back completes without following the gesture.** The thread closes when the
  gesture completes, through the same push and pop motion. Driving the transition from the
  gesture's progress is left for later.
- **The transcript keeps its place but does not scroll or flash.** The room holds the
  transcript's `LazyListState` in a `rememberSaveable` above the state transition (see Phase 1's
  note), so closing the thread finds the reader
  where they opened it, which is at the root in every case but the approval strip. Scrolling to
  the root and flashing it was not built.

`ChatThreadBackJvmTest` dispatches back through the window's navigation event dispatcher, the
way a platform does:

- through a real `NavHost`, the first back closes the thread and the second pops the room;
- back closes a thread beside the transcript, and closes the full screen in the home pane;
- the transcript is where it was after back. Its fixture lists messages newest first, as
  `ChatMessageDao` does.

All four fail with the handler disabled, and the last fails without the held list state.

### Phase 4: open a room at a thread

1. Add `ChatRoomMessagingRoute.threadRootEventId: String? = null` and pass it to
   `ChatRoomMessagingScreen`.
2. When messages first load, open that thread once. Record that it was opened in the saved
   state, so a back followed by a rotation does not open it again.
3. If the root is not in the transcript (pruned, or not yet synced), stay on the transcript and
   say so through `rememberNotifier`, using a new catalogue string.
4. Optional, and only if it is small: send a notification tap on a thread reply to the thread
   (the tap is handled at `GizaNavHost.kt:498`).

Tests:

- Opening the route with a root shows the thread, back shows the transcript, and back again pops.
- An unknown root shows the transcript and the notice.

**Built, except the notification tap.** `ChatRoomMessagingRoute.threadRootEventId` defaults to
null, so every existing caller is unchanged. `GizaNavHost` passes it to the screen as
`initialThreadRootEventId`, and the home screen hands it to the detail pane the same way. A saved
flag stops it opening the thread twice. An unknown root reads
`thread_not_found` ("That thread isn't here"). The notification tap was left out: a
`NotificationTap` carries only a room id, and adding the root means changing each platform's
notifier, which is more than small. `ChatThreadRouteJvmTest` covers both cases.

## Checking

```bash
./gradlew :composeApp:m3Audit
```

```bash
./gradlew :giza-core:compileDebugKotlinAndroid :giza-ui:compileDebugKotlinAndroid :composeApp:compileDebugKotlinAndroid :giza-core:jvmTest :giza-ui:jvmTest :composeApp:jvmTest
```

By hand, with a thread open:

| Where | Do | Expect |
|---|---|---|
| Android phone | gesture back, predictive back | transcript at the root, room still open |
| iOS | edge swipe | same |
| Desktop, narrow window | back button, Esc | same |
| Desktop, wide window | X, Esc | panel closes, transcript stays |
| Home pane, 900dp window | back | pane transcript, room still selected |
| Any | rotate or resize across the breakpoint | thread stays open and switches layout |
| Android, *Don't keep activities* | background, return | thread and draft restored |

## Risks

- **`SavedStateHandle` in the pane's store owner.** Phase 1 step 1 checks this before
  relying on it, and the fallback is given there.
- **Esc on the desktop.** Not yet confirmed to arrive as a back event, and Phase 3 step 3
  has the fallback.

## Not in scope

- A screen listing a room's threads. None exists today, and this plan does not add one.
- Searching within a thread.
