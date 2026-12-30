# Chat wire and storage

This note records the current chat formats at `27fb609e`, on 2026-12-18. It covers ordinary
Marmot group chat and the places where standalone NIP-17 deliberately uses a different envelope.
For Group DM threshold ECDH and NIP-4E group inboxes, read [group-threshold-ecdh.md](./group-threshold-ecdh.md)
and [group-inbox.md](./group-inbox.md) instead: those are separate signing paths, not aliases for
ordinary chat.

## Envelopes and identifiers

### Marmot group chat

An ordinary group message is an inner **`ChatEvent` kind:9 rumor** carried as an MLS application
message. Its id is stored in both `MarmotInnerEvent.id` and `ChatMessage.marmotInnerEventId`.
Thread, mention, quote, and reaction tags described below belong to that inner event; they are not
independent public relay events. The outer Marmot transport event has its own id, optionally held
as `ChatMessage.marmotGroupEventId`.

An in-group direct message also stores its inner rumor id in `marmotInnerEventId`, with
`giftWrapPayloadId = null`. It does not become a standalone NIP-17 payload merely because its
content is private to one member.

### Standalone NIP-17

A standalone NIP-17 chat/file rumor uses the local `GiftWrapPayload` and its wrapping path.
`ChatMessage.giftWrapPayloadId` identifies that payload row; `marmotInnerEventId` is null. The
payload's computed rumor id and the wrap id are distinct values, so code must not treat the NIP-59
outer wrap id as the rumor id.

### Conversations with bitchat users

The third envelope, and not a `ChatMessage` at all ([bluetooth-mesh.md](./bluetooth-mesh.md), D14).
A bitchat private message is Noise payload `0x01` with the legacy TLVs (`0x00` id, `0x01` content,
each at most 255 bytes); longer text goes as `id`, `id#2` …. It is stored as a
`MeshConversationMessage` under a `MeshConversation` keyed by the peer's fingerprint, the SHA-256
of their Noise static key, with bitchat's id in `messageId`. Between mutual favourites out of range
the same plaintext rides NIP-17 from the device's nearby key: a kind 14 rumor whose content is
`bitchat1:` and an unsigned `0x11` packet. The nearby key is never a profile, so none of this
touches `GiftWrapPayload` or `ChatRoom`, and no query over Giza's rooms can return it. The public
channel's signed `0x02` posts are `MeshBroadcast` rows, kept a day.

`ChatMessage.id` is the local auto-generated row id in either model. It is not a protocol event id.
`replyToMessageId` can point at that local row, while `replyToEventId` holds the canonical 64-hex
protocol target. `DeliveryEvidence` and `getOwnMessagesByProtocolIds` search the two protocol-id
columns rather than guessing from room type alone.

## Slack-style threads

`ChatThreads` applies only to Marmot kind:9 group chat. A thread reply carries the NIP-10 root
marker:

```text
["e", <64-hex-root-marmotInnerEventId>, "", "root"]
```

Only an explicit `root` marker with a valid 64-hex id is accepted. The id is normalized to
lowercase and stored as `ChatMessage.threadRootEventId`; top-level messages leave it null.

Transcript buckets are keyed by the root's lowercase `marmotInnerEventId`. Replies are displayed
oldest-first within a thread. A client that does not understand the marker can ignore the `e` tag
and render the reply linearly.

**Orphan and late-joiner rule:** if the root is absent locally, the reply remains in the main room
stream. It is not hidden as an orphan. A late joiner lacking pre-join history therefore still sees
the reply even though no complete thread view can be formed.

Inline quoting is deliberately orthogonal: a `reply` marker never moves a message into a thread.

## Inline quoted replies

`ChatReplies` encodes an inline quote as:

```text
["e", <64-hex-target-event-id>, "", "reply"]
```

The target is normalized to lowercase and stored in Room **v65**'s nullable
`ChatMessage.replyToEventId`. The optional `replyToMessageId` remains a local-row link, not a
second protocol id.

Readers prefer the first explicit `reply` marker. For NIP-17 compatibility, an unmarked `e` tag can
be accepted when unmarked citations are allowed **and no `root` marker is present**. A root-marked
thread reply is never reinterpreted as an inline quote. A quote target must be an ordinary message
with a protocol id eligible for reaction/reply addressing.

If a target is no longer stored locally—for example, because it expired—the quote block falls back
to “Original message unavailable” rather than inventing preview content. Quote expiration otherwise
follows the underlying message's room and payload rules.

## NIP-27 mentions

`ChatMentions` represents group-chat mentions as NIP-27 profile tokens in kind:9 content:

- `nostr:npub1…`
- `nostr:nprofile1…`

Each valid token resolves to a lowercase hex public key. `assembleMentionTags` emits matching
`["p", <hex>, …]` tags, deduplicated in first-mention order; an optional normalized relay hint can
be included by the `PTag` builder. Invalid or unsupported NIP-19 entities are ignored rather than
turned into mentions.

The token in content is canonical even when a display name changes. Previews and notifications may
replace it with a plain `@name`, but the wire form remains the NIP-27 token plus `p` tag so humans
and agents can resolve the same identity.

## NIP-25 reactions and NIP-09 retractions

Room **v64** adds `ChatReaction`, used in both Marmot and NIP-17 rooms.

### Reaction events

A reaction is **kind:7**. Its target is read from the **last** valid 64-hex `e` tag, lowercased;
this matches White Noise/MDK even when optional `p` or `k` tags are absent.

For Marmot, `assembleMarmotReactionTags` emits the target `e`, optional target-author `p`, and
optional target-kind `k`. For NIP-17, `assembleNip17ReactionTags` preserves every receiver `p` tag
before adding target `e` and optional `k`, so room participant derivation remains stable.

Reaction content is trimmed, `+` maps to ❤️ and `-` to 👎, and blank/control-containing values or
values over **32 characters** are refused. Presentation variation selectors are removed when
grouping emoji. Duplicate reactions by one reactor with the same normalized emoji count once.

### Retraction events

A retraction is **kind:5** and cites every reaction event id being removed with `e` tags, plus
`["k", "7"]`. NIP-17 deletion tags again preserve receiver `p` tags. Toggling off an existing
reaction deletes its local row and emits this deletion event rather than silently editing the old
reaction.

### Storage

`ChatReaction` stores:

- `eventId` as its primary key;
- `chatRoomId` and `targetEventId`;
- `reactorPublicKey`, with ids stored as lowercase hex;
- normalized `emoji`, `createdAt`, and nullable `expiresAt`.

`ChatReactions.targetEventIdFor` accepts only ordinary messages and uses
`marmotInnerEventId ?: giftWrapPayloadId`. System/ritual notices, unresolved placeholders, and
private in-group DMs do not become reaction targets through this helper.

## Expiry and deletion

Kinds 7 and 5 are person-written kinds for disappearing-message classification. A NIP-17 reaction
inherits its payload's `expiresAt`; a Marmot reaction can leave it null.

`DisappearingDao` deletes reactions in three ways:

1. by reaction `eventId` when the reaction itself is removed;
2. by `targetEventId` when the target message is swept; and
3. independently when a reaction's own `expiresAt` falls due.

Payload sweeping performs the target cleanup against both the normalized payload id and the
computed rumor id when they differ. Group DM artifacts have the separate durable scrub path in
[storage-security.md](./storage-security.md); the presence of `ChatReaction` does not make every
other deletion path a verified physical-erasure path. See
[disappearing-messages.md](./disappearing-messages.md) for the full expiry lifecycle.

## Delivery evidence

`DeliveryEvidence` accepts **kinds 14, 15, 9, and 7** and collects valid `e` and `q` citations,
lowercased. It excludes the evidence event's own id and does not infer delivery along a chain.

- A thread reply can confirm its root.
- An inline quote can confirm its target.
- A reaction can confirm the reacted-to message.
- Only the authenticated peer's recipient row is confirmed; self-evidence and messages for which
  that peer was not a recipient are ignored.

Kind:5 is not an evidence kind, so retracting a reaction does not erase an earlier delivery
confirmation. Protocol ids are resolved through `giftWrapPayloadId` for standalone NIP-17 and
`marmotInnerEventId` for Marmot and in-group DMs. See
[delivery-receipts.md](./delivery-receipts.md) for the presentation and retry rules.
