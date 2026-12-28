# Thread messages, drawn as the room draws them

A plan to make a thread's messages look and behave like the room's: the reader's own replies on
the right with space to their left, everyone else's on the left, and the thread opening on its
newest reply at the bottom without scrolling there.

Written against `42b835952` on 2026-12-28, after [thread-screen.md](thread-screen.md) gave the
thread its own screen. Built the same day on `claude/thread-detail-rendering-11ef0d`, one commit
per phase, with each phase's record below it. Left: the checks by hand, on devices and the desktop.

## Where Giza is today

**The thread opens at the top and then scrolls to the bottom.** `ChatThreadContent`
(`ChatThreadPanel.kt:267`) lays its `LazyColumn` out top-down: item 0 is the root and its
divider, then the replies oldest first, then a bottom spacer.

- `rememberLazyListState()` starts at index 0, so the first frame shows the root.
- A `LaunchedEffect` then calls `animateScrollToItem(collapsedReplies.size + 1)` (`:326–332`),
  and that animated scroll is the slowness the reader sees.
- The effect is keyed on the reply count. Every new reply scrolls the thread to the bottom
  again, even while the reader is up in older replies.
- `KeepThreadAnchoredOnViewportShrink` (`:804–834`) exists only because a top-down list does not
  stay at its bottom when the keyboard opens.

**The room does none of this.** `ChatTranscript`'s `LazyColumn` has `reverseLayout = true`
(`ChatTranscript.kt:528–533`) and gets its messages newest first. Index 0 is the newest message,
drawn at the bottom, so the list starts where the reader wants it and nothing scrolls. When the
keyboard shrinks the viewport, the list stays at the bottom by itself.

**The thread draws every message full width.** `ThreadMessageCard` (`ChatThreadPanel.kt:547`)
has two shapes, and neither is a bubble:

| Message | Today in the thread | In the room |
|---|---|---|
| Someone else's reply | flat full-width row, name and time on one line, react and copy as inline icons | `Card` on the left, at most 80% of the width (92% for rich markdown) |
| Your reply | full-width `Card` on `surfaceContainerLow` | `Card` on the right, at most 80%, the rest left as space |
| The root | full-width `Card` on `surfaceContainerHigh` | a bubble like any other |

The room's bubble also carries things the thread's card does not: grouping of consecutive
messages from one sender (`ChatReplies.isGroupedContinuation`), the time in a footer with the
disappearing icon and, on your own messages, `DeliveryStatusIcon`. It shows hover actions through
`MessageBubbleWithHoverActions`. The room spaces messages `space25` apart, with `space100` above
a new sender. The thread uses `space100` between all of them.

**The bubble lives inside the transcript.** It is about 400 lines inline in `ChatTranscript`'s
`itemsIndexed` (`:900–1356`), mixed with transcript-only work: search highlight, jump to quote,
reply in thread, the message info sheet and notes to self. The thread cannot call it.

**`ThreadData.replies` is oldest first** (`ChatThreads.kt:49`). `partitionTranscript` sorts
them from the room's newest-first list so that the thread could read top-down.

## Decisions

**D1. The thread is a reversed list.** Its `LazyColumn` takes `reverseLayout = true` and its items
newest first:

- index 0, the bottom spacer;
- the replies, newest first;
- last, the root and its "N replies" divider, drawn at the top.

The initial state, index 0 at offset 0, *is* the bottom. There is nothing to scroll to, and the
first frame shows the newest reply.

**D2. A short thread sits at the bottom, as a short room does.** With fewer replies than fill the
screen, the root and replies stack above the composer and leave the space above them empty. This
is what `reverseLayout` does, and what the room does with its `Spacer(weight = 1f)`. The root is no
longer pinned to the top.

**D3. In a long thread the root scrolls away.** The reader scrolls up to reach it, as they would in
the room. The app bar's title and reply count stay. A collapsed root above the list is not part of
this plan (see Not in scope).

**D4. One bubble for both.** The room's bubble moves out of `ChatTranscript` into a composable of
its own, and the thread draws its replies and root with it. "Similar to the message list" then
stays true when either one changes. Parameters cover what differs between the two places:

- `isGroupedContinuation` and `isHighlighted`;
- an optional quote slot;
- the hover actions;
- the menu's items, as a slot.

**D5. The thread keeps its own actions.** A bubble in the thread offers react, copy and view
reactions, as `ThreadMessageCard` does today. It offers no reply, no reply in thread and no reply
privately: the thread's composer has no inline reply, and a thread inside a thread does not exist.
Message info stays in the room for now. Its sheet is composed inside `ChatTranscript`'s loaded
branch, which is not composed while the thread is full screen. The delivery tick still shows on
your own replies.

**D6. Agent rows stay as they are.** `AgentApprovalCard`, `RitualNotice` and `AgentNoticeRunRow`
are not chat bubbles in the room either. They move into the reversed list unchanged, with
`newestFirst = true` passed to `collapseConsecutiveAgentNotices` and `AgentNoticeRunRow`, as the
transcript passes it.

**D7. `ThreadData` stays oldest first.** The thread reverses its copy with `asReversed()`, a view
that copies nothing. `giza-core` and its callers do not change.

## Phases

Phases 1 and 2 make one PR (the scrolling fix). Phases 3 and 4 make a second (the rendering).
Phase 5 is optional and can land on its own.

### Phase 1: the thread opens at its newest reply

1. In `ChatThreadContent`, build the list newest first:
   `val newestFirst = remember(visibleReplies) { visibleReplies.asReversed() }`. Collapse it with
   `newestFirst = true`.
2. Make the `LazyColumn` `reverseLayout = true`, and emit its items in D1's order:
   `item("thread-bottom-spacer")`, then `items(collapsedReplies)`, then `item("thread-root")`.
   Inside the root item, the divider row stays *after* the root card in code, as it already is,
   because a reversed list reverses only the order of its items, not what is inside one.
3. Delete the `LaunchedEffect` that scrolls to the last reply (`:326–332`).
4. Delete `KeepThreadAnchoredOnViewportShrink` and its call. A reversed list stays at its bottom
   when the viewport shrinks.
5. Fix the pending-approval strip's jump (`:483–486`). The target index becomes
   `1 + collapsedReplies.indexOfFirst { … }`, counted in the new order, where 1 is the spacer.
6. Pass `listState` into `ChatThreadContent` as `ChatTranscript` takes it, defaulting to
   `rememberLazyListState()`, so a test can read where the list is.

Tests, in `ChatThreadOrderJvmTest` with a `ThreadFixture` grown to thirty replies:

- **No scroll on open.** With `mainClock.autoAdvance = false`, after `setContent` and one frame,
  the newest reply is displayed and `listState.firstVisibleItemIndex` is 0. Record
  `firstVisibleItemIndex` from the first frame with a `snapshotFlow`: it never takes another
  value. Today's code fails this, because its first frame shows the root.
- **A new reply at the bottom shows.** At the bottom, add a reply to the repository's flow: it
  is displayed.
- **A new reply while reading older ones does not move the list.** Scroll up, add a reply:
  `firstVisibleItemIndex` and its offset keep their item. Today's code fails this too.
- **The keyboard.** Shrink the list's height with a reply at the bottom: the newest reply is
  still displayed. This replaces the two `KeepThreadAnchoredOnViewportShrink` tests in
  `ChatRoomComposerKeyboardJvmTest` (`:233–300`), which go with the helper.

**Check first:** confirm the second test holds without help. With keyed items, a `LazyList`
normally keeps its first visible item by key when items are inserted before it. Whether that leaves
a reversed list at index 0 decides whether a reply arriving at the bottom shows or lands just below
the viewport. The room depends on the same behaviour, so a test of the transcript belongs beside
this one. If the test fails, both lists need
`if (atBottom) listState.requestScrollToItem(0)` when the newest key changes.
`requestScrollToItem` is foundation 1.7+, in the CMP 1.12.2 this repo uses, and it moves the list
in the same frame without animating.

**Built.** The check came out in Giza's favour: a reply or message inserted at index 0 while the
list sits there is shown, in the thread and in the transcript alike, so neither needs
`requestScrollToItem`. The reply rendering moved into a `ThreadEntry` composable so the list reads
in D1's order. `ChatThreadScreen` takes the `listState` too, which is how
`ChatThreadOrderJvmTest` drives the thread without the room around it. `ThreadFixture` gained
`threadMessages`, `threadOf` and `viewModel` for that, and a `live` flow for the transcript's
case. The old code cannot run against the first test, since it had no `listState` to hand in.

Review added two things. The side pane stays in composition when the reader opens another thread
from the transcript beside it, so the default state is remembered per root
(`rememberThreadListState`), or the second thread would open where the first was left. And the
removed scrolled-up keyboard test has a replacement: scrolled up, the shrink keeps the reader's item
and offset, since a reversed list holds its bottom edge.
What the test pins is the behaviour: the newest reply is on screen before any frame has passed,
and the position never leaves `0 to 0`.

### Phase 2: the scrollbar knows the list is reversed

The thread is the only reversed list that draws `VerticalLazyListScrollbar`; the member search
draws one too, unreversed. Reversed, the desktop thumb would sit at the top while the reader is at
the bottom.

1. Add `reverseLayout: Boolean = false` to the `expect fun VerticalLazyListScrollbar`
   (`PlatformScrollbar.kt:12`).
2. On the desktop, pass it to `VerticalScrollbar(reverseLayout = …)`. Android and iOS draw
   nothing and ignore it.
3. Pass `reverseLayout = true` from the thread.

Check by hand on the desktop: the thumb is at the bottom when the thread opens, and dragging it up
reaches the root.

**Built** as planned. It compiles for the desktop and Android. iOS has nothing to compile against,
since its scrollbar is `Unit`. The thumb's position is not under test and stays among the checks by
hand. The function is public, so the new parameter changes its descriptor and giza-ui's ABI dumps
(`giza-ui/api/`) are regenerated with it.

### Phase 3: the room's bubble becomes a composable of its own

A refactor with no visible change, so that Phase 4's diff is about the thread alone.

1. Move the bubble from `ChatTranscript.kt:900–1356` into
   `widgets/chat/ChatMessageBubble.kt`, as `internal fun ChatMessageBubble`. It keeps:
   - `BoxWithConstraints` and the `widthIn(max = 0.8f / 0.92f)` rule;
   - the `Column`'s `Alignment.End` or `Start` by `isUserMessage`, and `space100` above a new
     sender;
   - the sender label (hidden on a grouped continuation), the private-to label, attachments,
     `ChatMessageBody`, the link preview;
   - the footer: time, `DisappearsIcon`, `DeliveryStatusIcon`;
   - `MessageBubbleWithHoverActions`, the `DropdownMenu` and `ReactionPillsRow`.
2. Its parameters: the message, `viewModel`, `isGroupedContinuation`, `isHighlighted`,
   `quote: (@Composable () -> Unit)?`, `onReply`, `onReplyInThread`, `onCopy`,
   `isActionsMenuOpen` with `onOpenActions` and `onDismissActions`, and
   `menuItems: @Composable ColumnScope.() -> Unit`. Each reply callback is nullable, and null
   hides its action, as `MessageBubbleWithHoverActions` already treats them.
3. The transcript keeps what is its own: the quote and its jump, the thread summary button
   under the bubble, search highlight, and the menu items for reply, reply in thread, message
   info, notes to self and reply privately.
4. Hold to the conventions while moving: spacing from `MaterialTheme.spacing`, colour from
   roles, strings from the catalogue. Moving `contentDescription = "Warning description"`
   (`:594`) is not part of this, because that line stays in the transcript.

Tests: every existing transcript test passes unchanged. That includes the `ChatThread*` and
notes-to-self tests, and those that find a bubble by text, tag or content description.
`./gradlew :composeApp:m3Audit` reports no new site.

**Built.** `ChatMessageBubble` takes `onOpenActions` (null where the menu would be empty),
`onDismissActions`, the three hover callbacks, `quote`, `menuItems` and `below`. It reads reactions
and the room's notes-to-self flag from the view model itself. The bubble calls `onDismissActions`
before each of its own menu actions: a quick reaction, more reactions and view reactions. That
does nothing new in the room, whose view model already closes its menu on those, and it lets a
thread keep its menu open-state locally. The transcript went from 2,120 lines to 1,895. All 802
`giza-ui` JVM tests pass unchanged, and the audit is clean.

### Phase 4: the thread draws its messages with the room's bubble

1. Replace `ThreadMessageCard` with `ChatMessageBubble` for the root and for ordinary replies.
   Delete `ThreadMessageCard` and its flat incoming-reply branch.
2. Grouping: for the reply at `entryIndex`, the older neighbour is
   `collapsedReplies.getOrNull(entryIndex + 1)`. That is the same rule as the transcript, now
   that both lists run newest first. The root is never grouped with a reply, because
   `isGroupedContinuation` compares `threadRootEventId`, which the root does not have.
3. Actions, per D5: `onReply = null` and `onReplyInThread = null`, `onCopy` as today, and menu
   items for view reactions and copy. React comes from the bubble's quick reaction bar, as in the
   room.
4. Spacing: the list takes the transcript's `verticalArrangement = spacedBy(space25)` and its
   `padding(space50)` in place of `spacedBy(space100)` and `padding(horizontal = space125)`. The
   bubble's own `space100` above a new sender gives the room's rhythm.
5. The body: the bubble uses `ChatMessageBody`, so the thread gains what the room has. Code
   blocks get their copy button, and a note-to-self room copies through `copyChatText`. Today the
   thread uses `ChatMarkdownText` in a `SelectionContainer`. Check that text stays selectable on
   the desktop, as it is in the room.
6. Width: the bubble measures its row with `BoxWithConstraints`, so 80% is of the pane (460dp)
   beside the transcript and of `readableContent()`'s column on the full screen. Neither needs a
   rule of its own.

Tests, in `ChatThreadBubbleJvmTest`, with `ThreadFixture` given a reply from `ME`:

- **Your reply is on the right.** Its bubble's right edge meets the list's right edge (within the
  list's padding). Its left edge is at least 20% of the list's width in from the left.
- **Their reply is on the left.** The mirror of the first test.
- **The same message draws the same in both places.** Render one message in the transcript and
  in the thread at the same width: its bubble has the same width in each.
- **Grouping.** Two replies from one sender a minute apart show the name once. A reply from the
  other person shows it again.
- **Your reply has its delivery tick.** `DeliveryStatusIcon`'s description is present on your
  reply and absent on theirs.

**Built.** `ThreadBubble` wraps `ChatMessageBubble` with the thread's actions and keeps the menu's
open state locally. The room's `openMessageActionsFor` would also open the root's menu in the
transcript beside the thread, because the root is in both. `ThreadMessageCard` and
`ThreadMessageFiles` are gone, along with the thread's two `18.dp` icon sizes. The bubble's card
carries `UiTestTags.CHAT_MESSAGE_BUBBLE`, which is how `ChatThreadBubbleJvmTest` measures it. The
room-and-thread comparison came out equal in width and in right edge at 400dp without any
adjustment. Text stays selectable through `ChatMessageBody`, except in a note-to-self room, where
that is deliberate. The thread's own copy action still writes the clipboard directly rather than
through `copyChatText`. Threads need a Marmot group, and a note-to-self room is not one, so the
difference does not show. All 807 `giza-ui` JVM tests pass, and every audit budget is met.

### Phase 5 (optional): a way back to the newest reply

The room shows a `SmallFloatingActionButton` with an unread badge once the reader scrolls up
(`ChatTranscript.kt:1359–1385`). A long thread can use the same button.

1. Lift the button and its unread count (`isScrolledUp`, the baseline and
   `ChatReplies.countUnreadSinceBaseline`) out of `ChatTranscript` into a `JumpToLatest`
   composable that takes the list state and the visible messages.
2. Use it in both lists. In a reversed list, `animateScrollToItem(0)` is the bottom in both.

Test: in a thread scrolled up, a new reply shows the badge "1", and tapping the button displays
that reply.

**Built** as `JumpToLatest` in `widgets/chat/JumpToLatest.kt`, taking the list state, the visible
messages and a modifier for placement. The transcript lost its 70 lines of the same. The thread
counts `visibleReplies`, the replies left after approval answers are folded into their prompts.
The test is in `ChatThreadOrderJvmTest`.

## Checking

```bash
./gradlew :composeApp:m3Audit
```

```bash
./gradlew :giza-core:compileDebugKotlinAndroid :giza-ui:compileDebugKotlinAndroid :composeApp:compileDebugKotlinAndroid :giza-core:jvmTest :giza-ui:jvmTest :composeApp:jvmTest
```

By hand:

| Where | Do | Expect |
|---|---|---|
| Phone, long thread | open it | newest reply above the composer on the first frame, no scroll |
| Phone | open the keyboard | newest reply stays above it |
| Any | scroll up, receive a reply | the list stays where it is |
| Any | at the bottom, receive or send a reply | it appears above the composer |
| Wide window, thread beside the room | compare the two | the same bubbles, your own on the right in each |
| Desktop | drag the scrollbar | thumb starts at the bottom and reaches the root at the top |
| Any | open a thread with an approval pending, tap it in the strip | the list goes to the approval |
| Any | short thread (root and one reply) | both sit above the composer, space above them |

## Risks

- **Insertions at index 0.** Phase 1's "check first" decides whether a reversed list needs
  `requestScrollToItem(0)`. The room has the same exposure, so the answer applies to both.
- **The bubble extraction is large.** Phase 3 moves about 450 lines with no change in behaviour.
  The existing UI tests are the guard, and keeping it a commit of its own keeps the review honest.
- **Search and jump-to-quote index math in the transcript.** Both use
  `leadingHeaderCount + entryIndex`. Phase 3 must not change the order or number of items in the
  transcript's list, only what draws inside one.

## Not in scope

- Pinning a collapsed copy of the root above a long thread (D3).
- Message info, or the inline reply, inside a thread (D5).
- Following the predictive back gesture, which thread-screen.md left for later.
