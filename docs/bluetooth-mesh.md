# Nearby messaging over a Bluetooth mesh

A phased plan to let Giza send and receive messages over a Bluetooth LE mesh as well as over
relays. When two people who talk to each other are near enough, their messages travel phone to
phone. This works with no internet, and across up to seven hops through other phones. When they
are apart, messages go through relays as they do today. The person doesn't choose: they type, and
the message takes every path it can.

The mesh is bitchat's, the one Sonar ([hedwig-corp/bitchat-to-sonar](https://github.com/hedwig-corp/bitchat-to-sonar))
also speaks. Giza joins it rather than starting a separate one. Its packets look like any other
bitchat traffic, it relays other people's packets, and bitchat and Sonar phones relay Giza's.
A person who turns it on can also talk to bitchat users who don't have Giza (D14) and join the
public channel everyone nearby shares (D15).

Written against `0c6919dc6` on 2026-12-30, when nothing was built. **Phases 0–5 and 7–9 are built
now** (each has its "Built" note below, and [After review](#after-review) what changed when #223 was
reviewed). Phase 6, the iOS radio, needs a Mac; Phase 10, device runs, has not happened, so none of
it has yet run on a phone.

Read [delivery-receipts.md](./delivery-receipts.md) and [chat-wire.md](./chat-wire.md) before
Phase 4. They define what "sent" and "delivered" mean, and what a message's identity is. This plan
adds a second path for the same events and must not change either definition.
[disappearing-messages.md](./disappearing-messages.md) explains the expiry that every carried
event already has.

## How Sonar does it

Sonar is bitchat with a single shared Rust core (`sonar-core`) and thin native apps on top. Its
mesh works like this:

- **The wire is bitchat's.** Each GATT service has one characteristic (`F47B5E2D-…` /
  `A1B2C3D4-…`). Packets have a 14-byte header (16 bytes in v2), a TTL hop budget of 7, an
  8-byte sender id and an optional 8-byte recipient id. Announces are signed with Ed25519, and
  anything too big for one write is sent as fragments. The codec is the `bitchat-protocol`
  crate, whose `SPEC.md` is the best description of the wire that exists. It is pinned by
  byte-exact vectors taken from stock bitchat iOS and Android.
- **Identity on the mesh is separate from the Nostr key.** Each device has an X25519 Noise static
  key and an Ed25519 signing key. Its `peerID` is `SHA-256(noiseStaticKey)[0..8]`. A Sonar device
  also broadcasts a signed `0x53` "Sonar announce" that carries its npub in the clear. That is how
  a Bluetooth peer and a White Noise contact become one conversation.
- **DMs on the mesh are bitchat private messages.** They are sent inside a Noise
  `XX_25519_ChaChaPoly_SHA256` session between the two devices, possibly relayed through others.
  They are not Nostr events. Over the internet the same conversation travels as Marmot (MLS), or
  as NIP-17 with bitchat's `bitchat1:` content embedding.
- **The transport is picked per message** (`sendDmAuto`):
  1. a live Noise link means BLE;
  2. otherwise Marmot;
  3. otherwise NIP-17;
  4. otherwise an outbox, holding up to 100 messages per peer for up to 24 hours.

  A GATT write that fails after the API accepted it comes back as a `MeshSendFailure`, and the
  app resends the plaintext over the internet. The bubble's colour shows the transport.
- **The orchestration is a deterministic engine.** `mesh_engine.rs` takes radio events and
  returns radio commands: dial, subscribe, write, notify. Time is passed in, so no clock runs
  inside it. This replaced per-platform state machines that each had their own zombie-link and
  liveness bugs (Sonar's `2026-07-17-mesh-link-engine-rust-core.md`). The platform drivers keep
  only the radio itself.

Two things from upstream bitchat matter as well. Its `nostrCarrier` packet (`0x28`) already
carries a complete signed Nostr event over the mesh, and its `GatewayService` publishes such
events to relays on behalf of phones with no internet. Both are scoped to public geohash chat,
so Giza cannot reuse the packets. The idea transfers directly, though.

## Where Giza differs, and why

Sonar had to join two separate worlds: bitchat's mesh DMs and White Noise's MLS groups. Giza only
has the second. Every message Giza sends is already a signed, end-to-end encrypted Nostr event:

- a kind 1059 gift wrap for NIP-17;
- a kind 445 group event for Marmot.

Both are self-authenticating, and anyone holding the event can tell whether it has been changed.
That makes most of Sonar's machinery unnecessary:

| | Sonar | Giza (this plan) |
|---|---|---|
| What goes over the mesh | a bitchat private message, a separate format from the internet copy | **the same Nostr event** that goes to relays, byte for byte |
| Receiving | a second inbox (`MessageStore`), merged with the internet transcript | the existing `saveNostrEvent`, which already drops a duplicate by event id |
| Transport choice | one transport per message, with failure fallbacks | **every available path**; the receiver drops the duplicate |
| Groups over the mesh | no (mesh DMs are 1:1) | yes: a kind 445 is just another event |
| Who is nearby | npub broadcast in the clear (`0x53`) | **private discovery**: only people you already talk with can recognise you (D4); the public `0x53` is an opt-in (D13) |
| bitchat users | folded into the person's White Noise chat by the `0x53` npub | a separate kind of conversation, opt-in, never folded into a Giza room (D14) |
| Code | Rust core over UniFFI | Kotlin in `giza-core`, with Sonar's test vectors replayed (D9) |

## Decisions

### D1. Giza carries its Nostr events, not bitchat messages

This decision covers Giza to Giza. D14 covers talking to bitchat users, which has to use
bitchat's own messages.

The unit on the mesh is the signed Nostr event that would otherwise go to a relay: its canonical
JSON, exactly as it was signed. A receiving Giza checks it with `NostrEvent.fromEvent`, which
verifies the id and the Schnorr signature, and passes it to `saveNostrEvent`. From there it
follows the same path as an event from a relay: tombstones, gift-wrap opening, Marmot decryption,
disappearing-message drops, delivery evidence.

Consequences:

- **One copy of the truth.** A message that arrives over Bluetooth and later from a relay is one
  row, because `storeNostrEventInternal` already returns early on a known id.
- **No new place for plaintext.** The mesh never sees a rumor, a seal or MLS plaintext. A relay
  on the mesh sees what a Nostr relay sees, minus the event, because D3 puts it inside Noise.
- **Groups come almost free.** Marmot application messages (kind 445) are carried like gift wraps.
- **What does not travel in v1:** Marmot commits, proposals and Welcomes. Commits are
  publish-before-apply (`MarmotPublishObligation`): one becomes canonical only once a relay
  accepts it, and a Welcome must not arrive before its commit. So v1 carries only events that
  belong to a `ChatMessage`, meaning what a person wrote, plus reactions. Protocol rounds (FROST,
  DKG, inbox) are a later question, not this plan's.

### D2. The link layer is bitchat's, exactly

Giza speaks bitchat's wire as `SPEC.md` describes it:

- the same GATT service and characteristic;
- packet frame v1/v2;
- signed announces (`0x01`), fragments (`0x20`) and TTL relaying with deduplication;
- Noise XX handshakes (`0x10`) and transport frames (`0x11`), with the 1024-entry replay window.

It relays other people's packets by TTL, as every bitchat client does. The mesh is only as useful
as it is dense, and Giza alone would not be dense anywhere.

Two compatibility rules follow from §2–§5 of the spec:

- **Giza compresses as bitchat does, with the platform's zlib at level 5.** Stock bitchat iOS
  checks a signature by re-compressing the payload, so a signed frame from any encoder but Apple's
  zlib level 5 fails there (spec §12 ★). DEFLATE only applies to payloads of 100 bytes or more
  with low entropy. okio's `Deflater(5, nowrap = true)` is `java.util.zip` on the JVM and Android
  and the system `libz` on iOS. On the JVM it reproduces Apple's stream for every iOS vector
  (check 10). Android's and iOS's deflaters are still unmeasured, so until a device shows they
  match, Giza keeps its own signed frames under 100 bytes. The announce stays under 100 bytes if
  the nickname is at most 24 bytes, and D4 makes the nickname short anyway. Noise ciphertext
  never compresses.
- **Giza only pads Noise frames,** which is what the reference clients do today.

### D3. Events travel inside Noise, end to end, to the recipient's device

A carried event is the plaintext of a Noise transport message: `[0x47][TLV]`, where `0x47` is a
Noise payload type Giza adds. The message goes in an ordinary directed `0x11` packet to the
recipient's mesh peer id. bitchat Noise sessions are already end to end and relayed by TTL, so
the frame crosses other phones, bitchat ones included, looking like any bitchat DM.

The alternative would be flooding the event in a broadcast packet, as `nostrCarrier` does. That
was rejected because a gift wrap's outer `p` tag and a kind 445's `h` tag would then be broadcast
by radio. Anyone nearby could log *"npub X is receiving messages here, now"* or *"group G has a
member in this room"*. That is a location leak relays never had.

The body is TLVs, each with a one-byte type and a two-byte big-endian length. Unknown TLVs are
skipped; an unknown subtype or a duplicate field drops the payload:

| TLV | value |
|---|---|
| `0x01` | subtype: `0x01` event, `0x02` stored-ack, `0x03` tags (D4), `0x04` binding (D4) |
| `0x02` | event JSON: a carried event (at most 60 KiB, inside the two-byte length) or a binding (at most 4 KiB) |
| `0x03` | the event id being acknowledged (32 bytes) |
| `0x04` | presence tags, a whole number of 8-byte tags, at most 256 |

Giza sends `0x47` only to a peer that has proven it is Giza (D4). A stock client never receives
one. Even so, Phase 0 check 2 found that both stock clients log an unknown Noise type and drop it
without ending the session, and that `0x47` is unassigned in both upstream registries and in
Sonar's. Sonar's registry is not the union it claims: it lacks iOS's `0x22`–`0x25` and Android's
`0x0A`, which `NoisePayloadType` names so a future collision shows up.

### D4. Who is nearby: only people who already know you can tell it is you

Sonar's `0x53` puts the npub in a public broadcast, so every phone in range learns where that npub
is. For Giza, whose groups hold shared keys and confederations, that is the wrong default. The
plan uses three steps, all after a Noise handshake, so all encrypted and bound to the session's
authenticated static keys:

1. **Mesh identity rotates daily.** The Noise static key, the signing key, and with them the
   `peerID`, are fresh every UTC day. A different identity is used on the next app start if the
   person asks. The nickname in the announce is a short random label, never a display name.
   Rotation costs Giza peers nothing, because step 2 recognises them again each day. It also
   means bitchat's trust-on-first-use pinning cannot follow a Giza user across days. The one
   exception is a person who turns on talking to bitchat users, whose identity then stays put
   (D14).
2. **Each side sends tags.** Peer A sends a padded list of 8-byte tags, one for each person or
   group it would talk to:
   - **Contacts** (everyone with a one-to-one NIP-17 room):
     `HMAC-SHA256(K(a, C), "giza-mesh-contact/v1" ‖ utcDay ‖ A_noiseStatic)[0..8]`, where `K` is
     the NIP-44 v2 conversation key (`Nip44v2().computeConversationKey`, already used by
     `InboxWire`): HKDF over the ECDH x-coordinate, deterministic and symmetric (check 8).
   - **Groups** (each Marmot group A is in):
     `HMAC-SHA256(MLS-Exporter("giza-mesh-presence", groupId, 32), utcDay ‖ A_noiseStatic)[0..8]`,
     from `marmotEngine.groupFor(id).exporterSecret(…)` as `MediaSecrets` does (check 4). A
     receiver also tries its retained epochs, so a member one commit behind still matches.

   B computes the same values for its own contacts and groups, using A's authenticated Noise key,
   and looks for a match. A stranger learns nothing from the list, and its size is padded to a
   bucket. Because A's Noise static key is in the input, a tag copied into another session never
   matches. Lists are capped at 256 tags, most recently active first.
3. **A match is confirmed with a binding.** On a match, each side sends a **mesh binding**: a
   Nostr event of kind **30436**, signed by the npub. It carries tags `["noise", <A's static key
   hex>]` and `["expiration", <end of the key's day>]`. It is never published to relays. The
   receiver checks three things:
   - the signature;
   - that the key is the session's remote static key;
   - that the npub is the contact matched, or a member of the group matched.

   After that, the npub is reachable at that `peerID` until the key rotates. One npub may be bound
   to several peers: someone with a device group has several devices.

Constraints and fallbacks:

- **Only the default signing identity uses the mesh.** This is the same rule as notifications
  D6. Tags for two profiles from one radio would show anyone who knows both that they are one
  device.
- **Remote signers.** A profile whose key sits behind a remote signer (NIP-46, group bunker)
  cannot compute `ECDH(a, C)` locally, so it gets group tags only. It also signs its next seven
  days of bindings in one go, the next time the signer is reachable. *Decided: groupmates only.*
  The Nearby screen tells such a profile that its one-to-one contacts won't see it nearby.
- **Sonar visibility.** Announcing publicly, through Sonar's `0x53`, is a separate opt-in:
  *anyone nearby*, against the default *people you talk with* (D13).

Before step 1 there is a public signal: a one-byte Giza marker TLV (`0x47`) in the bitchat
announce. bitchat's announce decoder skips unknown TLVs (spec §8.1). Giza only starts handshakes
with marked peers, which spares stock phones three wasted messages each. The cost is that an
observer learns that *some* Giza user is present, though not who. *Decided: keep the marker.*
The alternative was a handshake with every direct neighbour, bitchat phones included.

### D5. Every path at once; the mesh is an extra leg, not a replacement

Sonar sends each message over one transport and falls back on failure. Giza sends each event to
every place it can go: relays as today, through the existing `BroadcastNostrEventRequest` rows,
untouched, **and** each bound mesh peer of each addressee. The receiver keeps the first copy that
arrives. This removes everything Sonar needed to recover from a link dropping mid-write
(`MeshSendFailure`, plaintext resend), because the relay leg never stopped.

Cases:

- **Offline, peer nearby.** The relay rows stay pending and retry as they do now. The mesh
  delivers. When the internet comes back the relay gets the event too, the recipient's Giza drops
  the duplicate, and the relay answers `duplicate:` to any later copy. That counts as published.
- **Online, peer nearby.** Both legs deliver. Whichever arrives second is dropped. It costs one
  event's airtime.
- **Offline, peer not nearby.** The event waits in the mesh outbox (D6) and in the relay queue,
  whichever opens first.

There is no "Bluetooth only" choice in v1. *Decided:* every message also goes to relays, so a
dropped Bluetooth link can never lose one. It can be revisited after the device runs.

### D6. A mesh outbox, keyed by event and addressee

A new table, `MeshHandoff(nostrEventId, recipientPubKey, state, attempts, expiresAt)`. Rows are
written in the same transaction as the relay rows, at the two places that already know who an
event is for:

- `NostrNip17Dao.persistAndBroadcastGiftWrap`: one row for the wrap's `p` recipient. The
  self-copy is skipped.
- `MarmotDelivery.plan`: one row per other member of the group, for chat-message 445s only (D1).

The same gates that come before relay publishing come before a handoff: `refuseLocalOnly`,
`registerDeliveryReceiptPublish` and `registerLinkPreviewPublish`.

A `MeshDispatcher` sends a row when a bound peer for its recipient is linked. A row is done when
that peer's Giza answers with a stored-ack (`0x47`/`0x02`), and only after it has persisted the
event, as Sonar acks only after persisting. A row expires at the event's NIP-40 expiration or
after 24 hours, whichever comes first. 24 hours is Sonar's outbox lifetime. The sweeper deletes
expired rows. The table holds ids and pubkeys only; the event JSON is read from `NostrEvent` when
the row is sent.

### D7. Receiving: addressed to us, from anyone linked, at a bounded rate

A carried event is accepted from any linked Giza peer only if all of these hold:

- it parses and verifies;
- it is kind 1059 with a `p` tag naming the active identity, or kind 445 whose `h` tag is a
  group the identity is in;
- it is at most 60 KiB;
- it has not expired;
- the link is within its rate budget.

The sender does not need to be bound. A wrap from an unbound peer is no different from a wrap a
relay delivers, and the same checks guard both.

Arrival is recorded in a new `NostrEventArrival(nostrEventId, transport, peerFingerprint?, at)`
row. It is written **even for a duplicate**, so the screen can say "arrived over Bluetooth" when
the relay copy got there first. This is not a `NostrEventRelay` row with a fake URL: `ble://…`
fails `RelayUrlNormalizer` and `normalizedRelayComparisonKey`, and the sync code reads
`NostrEventRelay` as the set of relays an event is on.

The receiving Giza does not republish a carried event to relays. The sender's queue owns that.
D10 is the deliberate exception.

### D8. Delivery status gains a mesh leg, and keeps its meanings

`DeliveryStatus` is computed from attempts and recipients and never stored. Mesh handoffs become
attempts too:

- A stored-ack from an addressee's device marks that recipient's leg **CONFIRMED**. A peer
  pointed at the message, which is delivery-receipts D4's definition of delivered.
- Mesh acceptance without an ack counts for nothing. It is the BLE equivalent of a relay that
  never answered.
- A copy addressed to yourself never counts (D2 there).

`MessageInfoSheet` lists the mesh leg beside the relay attempts.

### D9. Kotlin in `giza-core`, not Sonar's Rust core

The codec, Noise and the engine are written in Kotlin in a new `mesh/` package in `giza-core`.
There is no new Gradle module and no FFI.

- **The crypto exists.** crypto-kmp 2.2.0 already provides `X25519`, `Ed25519`,
  `ChaCha20Poly1305`, SHA-256, `Hmac` and `Hkdf` on all three targets.
- **Sonar's crate would cost too much.** It would bring a Rust toolchain, UniFFI and a JNA
  bridge to Android, iOS and the desktop, for about 3,000 lines of codec.
- **The vectors come with us.** Sonar and bitchat are both public domain, so Sonar's
  `vectors/bitchat-ios.json` (181 cases) and `bitchat-android.json` (93 cases) are copied into
  `giza-core/src/jvmTest/resources` and replayed. That gives the same byte-exact interop
  guarantee the Rust crate has.

The engine follows Sonar's event-to-command design:

```kotlin
class MeshEngine(config: MeshConfig, identity: MeshIdentity) {    // pure, one lock, no I/O
    fun onEvent(event: RadioEvent, nowMs: Long): EngineOutput        // scan result, connected, rx, tick …
}
data class EngineOutput(val commands: List<RadioCommand>, val events: List<MeshAppEvent>)
interface MeshRadio {                                                 // per platform, the radio only
    val events: Flow<RadioEvent>
    fun execute(command: RadioCommand)
}
expect fun platformMeshRadio(ctx: PlatformContext): MeshRadio?        // null where there is none
```

`platformMeshRadio` returns null on a platform with no driver, as `platformCallMediaEngine` does.
The settings section is then hidden. That is the absence of a driver, not a flag.

### D10. A nearby contact's internet, opt-in (gateway)

A phone with no internet can hand an event to a bound peer that has internet and has turned on
*Share my internet with people I talk with*. That peer publishes it to the addressee's relays:
the recipient's verified kind 10050 for a wrap, the group's relays for a 445. It is upstream
bitchat's gateway, applied to encrypted events, and limited to bound peers.

The gateway learns the addressee's pubkey, which relays see anyway, and that the sender is
nearby, which a stranger gateway would also learn. Hence the limit to bound peers. The loop rules
are bitchat's:

- an event is uplinked at most once;
- an event received through a gateway is never uplinked again;
- the sender's own relay queue still runs, and later answers `duplicate:`.

This is Phase 9, after the rest has been on devices.

### D11. Power, background and permissions per platform

| | App open | App in background | Notes |
|---|---|---|---|
| Android | scan, advertise, link | only while *Stay connected* runs, which adds `connectedDevice` to its foreground-service types | `BLUETOOTH_SCAN` (`neverForLocation`), `ADVERTISE`, `CONNECT` on API 31+. On API 26–30, `BLUETOOTH`, `BLUETOOTH_ADMIN` and fine location. Battery Saver switches to known-only mode: only bound peers are reconnected, as in Sonar |
| iOS | central and peripheral | `bluetooth-central` and `bluetooth-peripheral` background modes, with state restoration. In the background, iOS moves the service UUID to the overflow area, so two backgrounded iPhones rarely find each other; Phase 0 check 6 measures this | `NSBluetoothAlwaysUsageDescription` in `iosApp`'s Info.plist, the one place the app's name may appear |
| Desktop | none in v1 | | The JVM has no BLE API. Options are Sonar's `sonar-ble` (BlueZ or CoreBluetooth over JNA) or BlueZ D-Bus. See "Later" |

Relaying for others follows TTL, within a per-link packet and byte budget. The engine caps links
(Sonar's `MAX_CLIENTS`), backs off dials, and drops a link that has been silent for 90 seconds.
All of it uses an injected clock.

### D12. Strings and screens follow the house rules

- **Text.** Every string is in the catalogue and in sentence case. Permission rationales name the
  app through `appName()`. The Stay connected notification's extra line comes through
  `PresentationServices`.
- **Colour.** The transport mark comes from a role, never Sonar's cyan and indigo.
- **Icons.** The mark has a real `contentDescription`: "Arrived over Bluetooth" is state the
  surrounding text does not repeat.
- **Navigation.** The settings screen is pushed and has a `NavigateBackButton`.

### D13. Visible to anyone nearby: an opt-in that sends Sonar's `0x53`

*Who can find you* has a second choice, *anyone nearby*. With it on, Giza also broadcasts Sonar's
signed `0x53` announce carrying the default identity's npub, so a Sonar user in range sees who
this is and can reach them. The screen states the cost before it is turned on:

- anyone in range can log where that npub is;
- while it is on, daily rotation (D4) hides nothing, because the npub is in every announce.

The packet:

- **Contents.** Version, npub and capabilities only: no BIP-353 address and no BOLT12 offer.
  That is 40 bytes, so the signed frame stays under D2's 100-byte line and is never compressed.
- **Capability bits.** Only what Giza implements. `marmotDM` is set only if Phase 0 check 9
  finds Giza's Marmot interoperates with White Noise's MDK. `payments` is never set, because Giza
  keeps no wallet. `calls` is never set, because Giza calls are NIP-AC and Sonar's are iroh.
- **Turning it off** stops the `0x53` at once and rotates the mesh identity, so the last public
  announce cannot be linked to the next. This happens even when D14 has made the identity stable,
  and the confirmation warns that bitchat contacts will then see a new person.

A `0x53` received from someone else is a **claim, not a proof**. It is signed by the sender's
mesh key, not by the npub, so anyone can claim any npub. Giza shows it on the nearby person as
*says they are …* and never treats it as a binding:

- Giza events (D3) still need the kind 30436 binding;
- a `0x53` never folds a bitchat conversation (D14) into a NIP-17 or Marmot room.

Sonar folds on the claim. Giza deliberately does not.

### D14. Conversations with bitchat users, opt-in

A setting, *Talk with bitchat users nearby*, off by default. With it on, a person can chat with
anyone on the mesh, Giza or not, as stock bitchat does. Everything below happens only while it
is on.

**Who appears.** A *Nearby people* list shows every mesh peer that is not a bound Giza contact.
Each is listed by its announce nickname, with a `0x53` claim if one was sent (D13). Tapping one
opens a bitchat conversation.

**The wire is stock bitchat's,** with no Sonar extensions, since stock clients reject them:

- private messages are Noise payload `0x01` with the legacy TLVs: `0x00` id and `0x01` content,
  each at most 255 bytes;
- longer text is split on UTF-8 boundaries into ids `id`, `id#2`, `id#3` …, Sonar's rule, so the
  first part's receipt still maps to the message;
- delivered (`0x03`) and read (`0x02`) receipts are sent and understood;
- text only in this plan; media is listed under "Later".

**A stable identity, and a name.** bitchat knows a person by their Noise key. Daily rotation
would make a Giza user a stranger to every bitchat contact each morning. So turning this on
switches the mesh identity to a stable one, rotated only when the person asks, and the screen
says so. Giza-to-Giza recognition (D4 tags) is unaffected. The announce nickname becomes a
*Nearby name* the person sets. It defaults to the random label and is never the profile's name
unless they type it.

**Over the internet, after mutual favourites,** as in bitchat:

- **Favouriting** is a bitchat private message whose content is
  `[FAVORITED]:<npub>:<k>:<s>:<b>` (unfavouriting: `[UNFAVORITED]:…`), as check 11 found:
  - `k` and `s` are the sender's Noise static key and Ed25519 key, in base64url;
  - `b` is a BIP-340 signature by the npub's key over `SHA256("bitchat-invite-v1" ‖ k ‖ s)`.

  Stock iOS refuses to bind a bare npub received over the mesh, so Giza always sends the signed
  form. A remote signer could not make `b`, which is one more reason the key is a local one.
- **That pubkey is a separate nearby key, not the profile's npub.** There is one per profile on
  each device, never shared between profiles, since one key under two profiles would tie them
  together. It is stored like the mesh keys and is never a profile. Favourites are usually strangers met on
  the mesh, and handing them the profile's npub would tie the person's Giza contacts, relays and
  groups to someone they met on a train.
- **Sending.** Out of range, once both have favourited, a message goes as NIP-17 to their pubkey.
  The content is `bitchat1:` followed by base64url of a `0x11` packet whose payload is the
  plaintext `[0x01][PM TLV]`, which is bitchat's `NostrEmbeddedBitChat`. It travels through
  Giza's normal sealing path, `DisappearingSettingsStore.stamp` included; bitchat ignores the
  tag. The embedded packet is unsigned, so Giza does not compress it.
- **Receiving.** The nearby key's kind 1059 inbox is subscribed on the default DM relays and
  on bitchat's own (relay.primal.net, relay.ditto.pub, nostr.bitcoiner.social, nostr.data.haus),
  and the nearby key publishes a kind 10050. A rumor whose content starts with `bitchat1:` and
  whose author is a favourite is filed into the bitchat conversation, never a NIP-17 room.
  Anything else to the nearby key is dropped. That includes a `bitchat1:` rumor from a
  non-favourite, so a stranger cannot open a NIP-17 room through it.
- **bitchat's legacy envelope.** Both stock clients seal their first message to a peer in a
  bitchat-only format: seal and wrap content `v2:` followed by base64url of XChaCha20-Poly1305
  (nonce, ciphertext, tag), keyed by HKDF over the ECDH with info `nip44-v2`. They switch a peer
  to standard NIP-44 once they receive NIP-44 from it (check 11). So Giza opens legacy `v2:`
  wraps addressed to the nearby key, and always sends NIP-44. A legacy rumor's tags must be
  empty or exactly one `p`. On NIP-44 the `expiration` tag passes, and both clients ignore it.

**Choosing a transport is Sonar's rule, one leg per message:**

1. a live Noise link means the mesh;
2. otherwise, a mutual favourite means NIP-17;
3. otherwise an outbox, up to 100 messages per peer for up to 24 hours, with the conversation
   saying *Waiting until you meet again*.

It is one leg because a bitchat peer does not drop a duplicate that arrived by the other
transport.

**A third envelope.** This adds a third kind of message beside Marmot and NIP-17, and
`chat-wire.md` gets a section for it:

- `MeshConversation(fingerprint, nickname, claimedNpub?, favouritedByMe, favouritedMe,
  theirNostrPubKey?)`;
- a `ChatRoom` of a new mesh type;
- `ChatMessage.meshMessageId`, the bitchat message id.

The person's disappearing policy applies to Giza's copies only. bitchat has no expiry, so the
screen promises nothing about the other phone. New rows notify like any room, because
notifications are read from the table (their D1). A peer can be blocked by fingerprint, locally.

**Never folded.** Sonar's `CHAT-TYPES.md` shows that a second kind of conversation is a lasting
source of bugs, most of them in folding one kind into the other. Giza doesn't fold:

- a bitchat conversation is keyed by fingerprint alone;
- it never merges with a Giza room;
- a bitchat user never appears inside a NIP-17 or Marmot room, and the reverse.

A Giza contact who is nearby talks through D1–D8. The same person, unbound, is just a bitchat
peer.

### D15. The public channel everyone nearby shares

While D14 is on, a *Nearby* public room shows bitchat's public mesh channel:

- **Reading.** Signed `0x02` messages are verified against the sender's announce key. An
  unverifiable one is dropped.
- **Posting.** Posts are signed with Giza's mesh key, under the Nearby name, at TTL 7.
- **Labelling.** The room and its composer say plainly that this is public and unencrypted: it is
  read by everyone nearby and relayed by strangers.
- **Retention.** Posts are kept 24 hours, then swept, up to a row cap. bitchat keeps them in
  memory only. Inbound posts are rate-limited per sender, and a sender can be blocked by
  fingerprint.

**The compression trap.** A post of 100 bytes or more of ordinary text is compressible, so
bitchat's rule compresses it. Stock bitchat iOS then verifies the signature by recompressing with
Apple's zlib at level 5 (spec §12 ★). Unless Giza emits exactly that stream, every long Giza post
fails on every stock iPhone. Phase 0 check 10 finds out which platform deflaters reproduce
Sonar's vectors at level 5 with no header:

- the JDK's on desktop;
- Android's, which Sonar found does not, because it is Chromium's fork of zlib;
- iOS's `libz`.

Where none does, zlib's level-5 deflate is ported to common Kotlin and pinned by those vectors.
Until it is, posts are held under 100 bytes and the composer counts down.

## Phases

Each phase is one or two PRs that build, pass `./gradlew check` and change nothing a person can
see until Phase 7. Phases 1–4 run entirely in `jvmTest` against fakes, with `runTest` and
injected clocks. Nothing waits on a real clock.

### Phase 0: this document, and eleven checks

1. **Relayed by others.** Stock bitchat iOS, bitchat-android and Sonar relay a directed `0x11`
   from an unknown sender by TTL, and accept an announce carrying an unknown TLV `0x47`. Tested
   with two Giza phones out of range of each other and a bitchat phone between them; until there
   is a Giza build, Sonar's `cross_observer` harness stands in.
2. **The byte is free.** `0x47` is unused as a Noise payload type and as an announce TLV in both
   upstream registries and in Sonar's.
3. **Crypto parity.** crypto-kmp's X25519, ChaCha20-Poly1305 and Ed25519 produce Noise XX
   transcripts that match Sonar's `noise.rs` tests and the Noise spec's vectors, on all three
   targets.
4. **MLS exporter.** marmot-kmp/mls-kmp expose `MLS-Exporter` with a caller-chosen label at the
   current epoch, for group tags (D4).
5. **Size and airtime.** Measure Giza's real kind 1059 and 445 sizes for text, a reaction and a
   link preview, and the time to move one at MTU 512 through 1, 3 and 7 hops. The 64 KiB cap
   follows from this.
6. **iOS background.** Discovery and link survival with one or both iPhones backgrounded, and
   after state restoration.
7. **Android policy.** Google Play's rules for a `connectedDevice` foreground service added to
   the existing `specialUse` one, and the API 26–30 location requirement.
8. **Remote signers.** Whether a NIP-46 or bunker identity can give a deterministic shared
   secret for contact tags. If not, such profiles find groupmates only, as decided.
9. **Sonar coordination.** For D13, settle with Sonar's maintainers how a Giza `0x53` should look:
   which capability bits Sonar reads as "full Sonar user" (it offers payments to such peers), and
   whether Giza's Marmot interoperates with White Noise's MDK closely enough to set `marmotDM`.
10. **Deflate at level 5.** For D15, which platform deflaters reproduce Apple's zlib level-5
    stream with no header on Sonar's compression vectors (`compress_a_b33_300` and the rest): the
    JDK on desktop, Android's zlib, iOS's `libz`. Anything that fails means porting zlib's
    level-5 deflate to common Kotlin.
11. **Favourites upstream.** For D14, the exact format of bitchat's favourite notification and of
    the `bitchat1:` rumor on both stock clients, with vectors, and what stock bitchat does with a
    NIP-17 rumor from a favourite whose `expiration` tag it doesn't know.

#### What Phase 0 found (2026-12-30)

Desk checks against bitchat iOS `0bfab455` and bitchat-android `a446eca1` (both 2026-12-29), and
Giza's own dependencies. Checks 1, 5, 6 and 9 need devices or Sonar's maintainers and are open.

| check | result |
|---|---|
| 2. the byte is free | **Yes.** `0x47` is unassigned as a Noise payload type, an announce TLV and an outer type in both clients and in Sonar. Unknown announce TLVs are skipped (iOS) or kept (Android, Sonar); an unknown Noise type is logged and dropped with the session kept (iOS `BLENoisePacketHandler`, Android `MessageHandler`). D3 corrected: Sonar's registry is not a union |
| 3. crypto parity | crypto-kmp has every primitive (`X25519`, `Ed25519`, `ChaCha20Poly1305`, `Hkdf`, HMAC through `MacInstance`). Transcript parity is tested in Phase 2 |
| 4. MLS exporter | **Available.** `MlsGroup.exporterSecret(label, context, length)` in mls 1.7.0; Giza already calls it in `MediaSecrets`, through `marmotEngine.groupFor(id)`, and reaches retained epochs through `KeySchedule.mlsExporter`. D4 now tries retained epochs too |
| 7. Android policy | **Allowed.** One service may declare `specialUse\|connectedDevice` and start with a subset. `connectedDevice` needs `FOREGROUND_SERVICE_CONNECTED_DEVICE` and a granted `BLUETOOTH_CONNECT`, `ADVERTISE` or `SCAN` at `startForeground`, or it throws `SecurityException`. So the service is promoted only after the permission is granted |
| 8. remote signers | **No.** NIP-46 has no ECDH, and nip04/nip44 encryption hides the key behind a random nonce; quartz's `NostrSignerRemote.deriveKey` throws. Local keys get `Nip44v2().computeConversationKey(secret, C)`, deterministic and symmetric, which D4 now uses. Groupmates only for remote signers, as decided |
| 10. deflate at level 5 | **JVM: yes.** `MeshCompression` (okio, `java.util.zip` underneath) reproduces Apple's stream for all eight iOS `compress` vectors and every compressed `packet_encode` frame, in `MeshWireVectorsJvmTest`. Android and iOS need a device run |
| 11. favourites upstream | `[FAVORITED]:npub:k:s:b` with a BIP-340 binding iOS insists on; `bitchat1:` kind 14 over Nostr after **mutual** favourites on both clients; a legacy `v2:` envelope by default until a peer sends NIP-44; `expiration` ignored. D14 updated |

### Phase 1: the wire, pure

The package is `giza-core/…/mesh/wire/`:

- `Packet` (v1/v2, flags, route), with `WirePayload` keeping the received bytes so re-encoding
  for a relay preserves them byte for byte (spec §5);
- `Padding`, `Compression` (inflate only, with the §3 decode checks and the 1032:1 bound), and
  `PayloadLimits` (§11);
- `Fragment` with reassembly bounds: 8192 fragments, 256 streams, 30 s idle, 5 min absolute, and
  byte budgets;
- `Announce` TLV with unknown TLVs kept, `PeerId`, `PacketSigning` (Ed25519 over the canonical
  preimage), and `AuthenticatedPeerState` (`0x21`).

Tests:

- Sonar's two vector files, replayed;
- adversarial cases: truncated frames, overrunning TLVs, a compression bomb, a ceiling exceeded
  before allocation, a fragment flood, and a forged announce whose `peerID` doesn't match its key.

**Built** in `mesh/wire/`: `MeshPacket` with `WirePayload`, `MeshPadding`, `MeshCompression` (okio,
level 5), `PayloadLimits`, `Fragment` and `FragmentReassembler`, `Announce` with the Giza marker and
`derivesTo`, `AuthenticatedPeerState`, `PacketSigning` and `MeshSigningKey`, `MeshId`, and
`NoisePayloadType.split`. `MeshWireVectorsJvmTest` replays both files: every kind but
`private_message_tlv` and `file_packet_tlv`, which Phase 8 adds. `MeshWireAdversarialJvmTest`
covers the cases above, plus signatures surviving a relay's re-encode.

### Phase 2: Noise and the link engine, pure

- **Noise.** `mesh/noise/`: `Noise_XX_25519_ChaChaPoly_SHA256` handshake, bitchat's transport
  framing (`nonce u32 ‖ ciphertext`), the 1024-entry sliding replay window, rekey before
  `2^32 − 2`, and the §6 check that the authenticated static key derives to the claimed peer id.
- **Engine.** `mesh/engine/MeshEngine`, ported from Sonar's `mesh_engine.rs` semantics:
  - a link registry keyed by an opaque driver handle, never a MAC address, because iOS has none;
  - announce verification and pinning per day;
  - dial gating and an election to decide who dials;
  - liveness with a freeze guard and heartbeat;
  - the session lifecycle with half-open retry;
  - deduplication (a bounded LRU of packet ids), TTL relaying with budgets, and fragmenting on
    send.
- **Tests.**
  - Unit tests with a scripted fake driver: dial, subscribe, announce, handshake, liveness cull,
    and resume after a freeze.
  - `MeshSimulator`, which joins N engines with in-memory links that can lose, reorder and delay
    frames on virtual time. It covers multi-hop delivery, a relay storm bounded by dedup, and a
    peer appearing and leaving mid-transfer.

**Built.** `mesh/noise/`: `NoiseHandshake` written from the Noise specification on crypto-kmp, not
a port, and `NoiseSession` with bitchat's framing and window. It passes the specification's own
cacophony vector for `Noise_XX_25519_ChaChaPoly_SHA256`, handshake and transport (check 3, on the
JVM).

`mesh/engine/` splits Sonar's engine in two. `MeshEngine` works on opaque **links**: any
connection, in either GATT role, that carries frames. `MeshRadio`'s `RadioEvent` and
`RadioCommand` are the surface Phases 5 and 6 implement: discovered, link up and down, received;
dial, disconnect, write. GATT service instances, subscriptions and the write queue stay in the
drivers.

The engine covers:

- dial gating (cap, backoff, connect timeout);
- the announce burst and heartbeat, verification, peer-id derivation and trust-on-first-use
  pinning;
- the direct and relayed peer table;
- deduplication by canonical bytes, and TTL relaying within a per-link budget, directed packets
  going only to the recipient's link when there is one;
- fragmenting at 205-byte chunks;
- Noise per peer, with queued sends, simultaneous-open tie-break by peer id, non-destructive
  replacement and an offer of a new session when the peer lost its own;
- `0x21` both ways;
- liveness with the freeze guard.

`MeshEngineJvmTest` runs 16 scenarios on `MeshSimulator`, among them seven hops with a 5 KB
payload in fragments, a six-node full mesh, 40% loss, a restart and three impersonations.

Not yet: multiple links to one peer are all kept rather than deduplicated (harmless, since
deduplication absorbs the copies), and source routing (v2 `HAS_ROUTE`) is decoded but never
originated.

### Phase 3: who is nearby

- **`mesh/identity/`.**
  - `MeshIdentityStore`: the daily key pair, kept as other device secrets are
    ([storage-security.md](./storage-security.md)), plus seven pre-signed bindings for remote
    signers.
  - `PresenceTags`: contact and group tags, padded and capped.
  - `MeshBinding`, kind 30436: build and verify.
  - `MeshPeerDirectory`: a flow of `npub → Set<peerID>`.
- **The new kind.** 30436 goes in `KindRegistry`, in a row of `kind-registry.md`, and in
  `DisappearingMessages.classOf` as a protocol kind with a one-day floor. 30436 is the first
  free slot in the 30370–30439 band; 30431–30435 are the device group's.
- **The Giza payload.** `mesh/carrier/GizaNoisePayload`: the `0x47` TLV codec, and the marker TLV
  in the announce.
- **Sonar's announce.** `mesh/wire/SonarAnnounce` (`0x53`): encode and decode, held until the
  sender's `0x01` announce gives the key to verify it, as Sonar's spec §8.6 says. On receipt it is
  recorded as a claim only (D13).
- **Adversarial tests.**
  - a tag replayed into another session;
  - a binding for a different Noise key;
  - an expired binding;
  - npub squatting: a binding signed by someone else;
  - a group tag from a removed member's old epoch;
  - a non-Giza peer that is never sent `0x47`;
  - a `0x53` claiming a contact's npub, which never produces a binding.

**Built** in `mesh/identity/`, `mesh/carrier/` and `mesh/wire/SonarAnnounce.kt`:

- `PresenceTags` and `PresenceTagger`: contact tags keyed by the NIP-44 conversation key, and
  group tags over every exporter secret held. Matching tries yesterday, today and tomorrow.
- `MeshBinding` (30436): signed through any `NostrSigner`, verified against the session's key, the
  matched npubs, its expiry, an eight-day ceiling and ten minutes of clock skew.
- `MeshKeyRotation`: daily rotation, a week ahead, rotate now, and stable for D14.
- `MeshIdentityStore` (`mesh-identity.dat`): `HostKeySeedStore`'s envelope.
- `MeshPeerDirectory`.
- `GizaPayload`: the `0x47` codec. Its TLV lengths are two bytes, so a carried event is capped at
  60 KiB rather than D7's 64.
- `SonarAnnounce`: Giza's form is 40 bytes.
- `MeshPresence`: the orchestration. It opens sessions only to marked peers, and sends tags on
  every new session. It sends our binding only to a peer we matched, and binds only after their
  tags matched. It forgets a peer on loss and on a new session.

`MeshPresenceJvmTest` runs the whole exchange on the simulator: contacts, groupmates, a stranger
who gets tags but never a binding, an unmarked phone that opens a session and gets nothing, and
a matched peer replaying another device's binding. `KindRegistry`, `DisappearingMessages` (a
day's protocol floor), its test and `kind-registry.md` know 30436.

The `0x53` claim test is left for Phase 7, where *anyone nearby* is wired: until then nothing
produces a binding from anything but a 30436.

### Phase 4: carrying events

- **Storage**, schema 77 → 78: `MeshHandoff`, `NostrEventArrival`, and `MeshPreferences` (enabled,
  visibility, gateway), with an AutoMigration.
- **Outbound.** Plan handoffs in `persistAndBroadcastGiftWrap` and `MarmotDelivery.plan` (D6).
  `MeshDispatcher` sends, retries on relink, records acks and expires rows. The sweeper learns the
  new table.
- **Inbound.** `MeshInbound` applies D7's checks, then calls a new
  `saveNostrEvent(event, source = MeshSource(peer))`, which takes the same `storeNostrEventMutex`
  path. It writes `NostrEventArrival` even when `storeNostrEventInternal` returns early on a
  duplicate, then sends the stored-ack.
- **Status.** `DeliveryStatus` and `recipientLegs` take mesh attempts (D8).
- **Runtime.** `GizaRuntime.mesh` is a lazy member. It is started by `AppLifecycle` holds,
  `StayConnectedService` and `BackgroundSyncPass.startEngines`, and stopped when the preference is
  off.
- **End-to-end tests** in `giza-core/src/jvmTest`: two runtimes over a fake radio with no relay
  reachable.
  - A NIP-17 message and a Marmot message are delivered, acked and marked Delivered.
  - The relay comes back, the relay copy is dropped as a duplicate, and the arrival still shows
    Bluetooth.
  - An expired event is neither sent nor accepted.
  - A wrap for someone else, and a 445 for a group we left, are refused.
  - A commit is never handed off.
  - The rate limit holds against a flooding peer.

**Built.**

- **Schema 78** (`AutoMigration(77, 78)`, new tables only): `MeshHandoff`, `NostrEventArrival` and
  `MeshPreferences`, with their DAOs. Built as 75; `giza` took 75 for its indexes, 76 for subgroup
  lineage and 77 for sessions per profile meanwhile, so the mesh's two steps were folded into one
  version 78 before merging, as neither had shipped.
- **Outbound.** `MeshHandoffPlanner` decides and both choke points file it in their transaction.
  `persistAndBroadcastGiftWrap` owes the wrap to its recipient, never the self-copy. The Marmot path
  owes the 445 to each recipient, inside the user-message branch, so a commit or protocol round
  never is.
- **Inbound.** `MeshInboundPolicy` is pure. `NostrDao` recognises a `mesh:<peer>` source,
  `MeshSource`. It writes a `NostrEventArrival` instead of a `NostrEventRelay` row, and writes it
  even when the event was already held. `DatabaseNostrRepository.saveMeshNostrEvent` takes the
  live path at level 1, so a mesh arrival starts no follow-up relay syncs.
  `isMeshSendAuthorized` is the link-preview gate.
- **`MeshCarrier`.** It sends owed rows to bound peers, once per two minutes per row. It saves and
  acks only what is held, within 60 events a minute per peer. It accepts an ack only from a peer
  bound to the npub the row was owed to, then confirms that recipient through the existing
  `ChatMessageRecipientDao.confirm`, with `confirmedByKind` 30436. `DeliveryStatus` is unchanged:
  a confirmed recipient already reads as delivered.
- **`MeshRuntime`.** It holds the radio, engine, presence and carrier behind one lock, with a tick
  loop and a day boundary. It runs only while the active identity's `MeshPreferences.enabled` is
  on.
- **`platformMeshRadio`.** It is null on every platform until Phases 5 and 6, so the runtime reports
  `Unavailable`. It is started from `GizaRuntime.mesh`, `StayConnectedService` and the nav host.

`MeshCarrierJvmTest` covers alice to bob end to end over two in-memory databases: the handoff
written, the event stored at bob as a mesh arrival and on no relay, the ack, alice's recipient
confirmed, and the later relay copy dropped as a duplicate. It also covers resend pacing, acks
from a stranger and from a wrong bound peer, a wrap for someone else, and the policy's refusals.

Differences from the plan, and what is not done yet:

- **Reactions are not handed off.** Only lines a person wrote are, which is the user-message
  branch.
- **Group tags use the current epoch only.** `MeshRuntime` does not yet read retained exporter
  secrets.
- **Remote signers are not pre-signed for.** A binding is signed for the day when the signer is
  reachable; the seven-day pre-signing is not built.
- **A mesh arrival does not fetch the sender's profile,** because level 1 starts no syncs. A
  contact's is normally already known.

### Phase 5: Android radio

`giza-core/src/androidMain/…/mesh/AndroidMeshRadio`:

- a GATT server and client;
- scanning and advertising with a scan watchdog;
- one outstanding GATT operation per connection, with stuck-operation recovery (Sonar's
  `MeshGatt.android.kt` is the map of the traps);
- the `BluetoothDevice` cache;
- delayed commands (`after_ms`);
- Battery Saver mapped to known-only mode.

Manifest permissions as in D11. `StayConnectedService` gains `connectedDevice` while the mesh is
on. The permission composable goes in `giza-ui`, as `rememberBluetoothPermission()`, beside
`LocalNetworkPermission`.

**Built, compiled, not yet run on a device.** `AndroidMeshRadio` works in both roles at once:

- **Peripheral.** It opens a GATT server with bitchat's service and characteristic
  (`MeshGattProfile`) and advertises the service UUID with no name. A central that subscribes to
  the CCC descriptor becomes a link `s:<address>`, written to by notifications.
- **Central.** It scans with a service-UUID filter, dials when the engine asks, asks for a 517-byte
  MTU, discovers the service, subscribes, and becomes a link `c:<address>`, written to by writes.
- **Writes.** Each link has its own queue, one operation at a time, and a 10-second stuck-operation
  recovery. Everything runs on the main looper.
- **Battery Saver.** It lowers the scan and advertise modes. Known-only dialling is not built:
  advertisements carry no identity to filter on.

The manifest asks for `BLUETOOTH_SCAN` (`neverForLocation`), `CONNECT` and `ADVERTISE`, with
location and the legacy Bluetooth permissions capped at API 30. `StayConnectedService` declares
`specialUse|connectedDevice` and starts with `connectedDevice` only once a Bluetooth permission is
granted. The permission composable is Phase 7's: until the person grants permission, `start()`
does nothing.

### Phase 6: iOS radio

`giza-core/src/iosMain/…/mesh/IosMeshRadio` over `platform.CoreBluetooth` (`CBCentralManager` and
`CBPeripheralManager` delegates, kept in Kotlin/Native). It adds state restoration identifiers,
and the Info.plist keys and background modes from D11.

### Phase 7: the screens

- **Settings → Nearby**, a pushed `NearbySettingsScreen`:
  - *Send and receive messages nearby over Bluetooth*, a preference that is off until the person
    turns it on and grants permission;
  - *Who can find you*: *people you talk with* (the default) or *anyone nearby*, which sends
    `0x53` (D13), behind a confirmation that says what it reveals;
  - for a remote-signer profile, a line saying one-to-one contacts won't see it nearby, only
    groupmates (D4);
  - a live count of contacts nearby;
  - the battery note;
  - on desktop, the section is absent.
- **The room.** The top bar subtitle reads *Nearby* while the counterpart, or a groupmate, is
  bound and linked.
- **The bubble.** A Bluetooth mark in the meta row beside `DeliveryStatusIcon`
  (`ChatTranscript.kt` around 1161) when the message arrived over the mesh, or was delivered
  over it.
- **Message info.** `MessageInfoSheet` gets a row: *Delivered over Bluetooth*.
- **Checks.** `m3Audit` and the brand audit pass, and the strings go into `StringCatalogueJvmTest`
  where they use escapes.

**Built:**

- **The settings screen.** `NearbySettingsScreen` is a pushed screen with a back button. It has:
  - the switch, which asks for Bluetooth permission (`rememberBluetoothPermission`: Android's three
    runtime permissions, or location before API 31) before saving;
  - the live counts from `MeshRuntime.status`;
  - *Who can find you*, where *anyone nearby* asks before it is chosen;
  - the remote-signer note and the battery note.

  It is reached from the profile screen only where `MeshRuntime.status` is not `Unavailable`, so
  it is absent on the desktop and, until Phase 6, on iOS. `MeshSettingsStore` writes
  `MeshPreferences`.
- **D13 is wired.** With *anyone nearby* on, `MeshRuntime` broadcasts a signed 40-byte `0x53` each
  tick. `MeshKeyState.announcedPublicly` marks the key, and turning it off rotates the key before
  the mesh restarts.
- **The bubble.** `LocalChatMessage` gains `meshArrivals` and `meshHandoffs`, and
  `travelledOverMesh`. The transcript draws `TravelledNearbyIcon` beside the time, with a real
  description.
- **Message info.** `MessageInfoSheet` words a confirmation by kind 30436 as *Received it over
  Bluetooth*.

Not done: the room's *Nearby* subtitle. The messaging top bar would need the directory threaded
through it.

### Phase 8: conversations with bitchat users, and the public channel

D14 and D15. It is two PRs: 8a is the engine and storage, 8b the screens.

- **8a, the wire.**
  - `mesh/bitchat/`: the private-message codec with the legacy split, delivered and read
    receipts, the favourite notification, and signed `0x02` public messages.
  - Deflate at level 5, from a platform deflater or a Kotlin port (check 10).
  - Pinned by Sonar's `private_message`, `nip17` and compression vectors.
- **8a, the identity.** The stable mesh identity while D14 is on, the Nearby name, and the nearby
  Nostr key, stored like the mesh keys.
- **8a, storage**, schema 78: `MeshConversation`, the mesh `ChatRoom` type,
  `ChatMessage.meshMessageId`, `MeshBroadcast` with its 24-hour sweep, the bitchat outbox, and the
  block list.
- **8a, over the internet.**
  - A `bitchat1:` send through the normal sealing path, with `stamp`.
  - A kind 1059 subscription for the nearby key on the default DM relays.
  - Routing on ingest: from a favourite to the bitchat conversation, anything else dropped.
  - `chat-wire.md` gets its third envelope.
- **8a, tests.**
  - A stock-shaped peer in `MeshSimulator`: a DM in and out, a 600-byte message split into three
    parts and its receipt mapping to the first id, and favouriting both ways.
  - Out of range: a favourite goes over NIP-17, a non-favourite waits in the outbox.
  - A `bitchat1:` rumor from a non-favourite is dropped and never makes a NIP-17 room.
  - A `0x53` claim never folds.
  - A long public post's bytes match Apple's stream.
  - A blocked fingerprint is silent.
- **8b, the screens.**
  - The *Talk with bitchat users nearby* toggle, with the stable-identity note, and the Nearby
    name, both on the Nearby settings screen.
  - The *Nearby people* list.
  - The bitchat conversation. Its header shows the transport: *Nearby*, *Over the internet* for
    a mutual favourite, or *Waiting until you meet again*. It has favourite and block actions.
  - The public *Nearby* room, labelled public and unencrypted, with the under-100-byte countdown
    until check 10 is resolved.
  - Each new room kind gets loading, empty, error and loaded states.

**Built so far: the 8a codecs**, in `mesh/bitchat/`, with no storage, runtime or screens yet:

- `BitchatPrivateMessage`. The legacy encoding, refusing a field over 255 bytes as both clients
  do. A tolerant decode reads Sonar's two-byte forms and reply parents, and skips unknown TLVs.
  `splitForLegacy` follows Sonar's rule.
- `BitchatReceipts`.
- `BitchatFavorites`: `[FAVORITED]:npub:k:s:b`, signed with BIP-340 by the nearby key and
  verified against the session's Noise key.
- `BitchatNostrEmbedding`: the `bitchat1:` content.
- `BitchatLegacyEnvelope`, which opens a stock client's `v2:` seal or wrap. The secret is the
  33-byte compressed ECDH point, put through HKDF-SHA256 with an empty salt and info `nip44-v2`,
  into XChaCha20-Poly1305; both liftings of an x-only sender key are tried.

Tests:

- `MeshWireVectorsJvmTest` now replays both clients' `private_message_tlv` vectors, with Sonar's one
  deliberate divergence: an unknown TLV is skipped, not refused.
- `BitchatMessagesJvmTest` covers splitting, Sonar's long fields, receipts, a favourite and its
  forgeries, and the embedding.
- The legacy envelope is tested only against its own sealer. No upstream vector exists for it, so
  the device run with a stock client is what confirms it.

**Built: 8a storage and runtime.**

- **Schema 78, kept apart from Giza's rooms.** The same version as Phase 4's tables. It adds `MeshConversation`, keyed by profile and
  fingerprint, and `MeshConversationMessage`, which carries bitchat's id as `messageId`. It also
  adds `MeshBroadcast`. This is a deviation from the plan above: there is no `ChatRoom` mesh type
  and no `ChatMessage.meshMessageId`. Giza's rooms and lines are read by some 200 files that
  assume Nostr or MLS. Separate tables make "never folded" structural, since no query over a
  `ChatRoom` can return a bitchat line.
- **The outbox and the block list are columns.** The outbox is the `queued` state, at most 100
  lines a peer; a sweep fails what waits past a day. The block list is `MeshConversation.blocked`.
- **`BitchatConversations`** is the store:
  - parts `id#2` … grow the first part's line;
  - receipts move a line forward only;
  - a favourite is verified against the sender's own Noise key;
  - the person's disappearing policy is stamped on Giza's copies;
  - public posts are swept after a day and capped at 1,000 rows.
- **`BitchatChat`** applies the one-leg rule. A live session means the mesh. Otherwise a mutual
  favourite means NIP-17 from the nearby key. Otherwise the line goes to the outbox, which is
  flushed when a session comes up and on each tick.
  - It sends delivered receipts, and read receipts where a leg is open.
  - It sends favourite notices once per change.
  - It rate-limits public posts at 20 a minute per sender, and holds ours under 100 bytes until
    check 10 is settled on Android and iOS.
- **`BitchatNostr`** wraps from the nearby key and opens NIP-44 or legacy `v2:` on either layer,
  refusing a legacy rumor with any tag but one `p`. It also builds the nearby key's kind 10050.
  `SocketBitchatRelays` reads the inbox on bitchat's relays and the default DM relays, in its own
  subscription.
- **The nearby key** is `MeshKeyState.nearbySecret`. It is made the first time the setting is on,
  kept across rotation, and left out of `toString`.
- **`MeshRuntime`** builds a `BitchatChat` while the setting is on and exposes it as `bitchat`.
  It also exposes `conversations`, and `nearbyPeers`: everyone in range who is not a bound
  contact, with any `0x53` claim. A bound contact's `0x01` is never filed as bitchat.

Tests:

- `BitchatChatJvmTest`:
  - Through `MeshSimulator`: a stock-shaped phone's DM arrives and gets its receipt, and a 600-byte
    line reaches it in three parts, delivered by the first id's receipt.
  - With fakes: parts merge; receipts never move back; favouriting both ways, with a relayed
    forgery refused; a mutual favourite over NIP-17 while anyone else waits, then goes by the mesh
    only; the outbox limit; a `bitchat1:` from a non-favourite dropped with no room made; a `0x53`
    that never folds; a blocked fingerprint silent; post rate limits and sweeps; read receipts
    never queued.
- `BitchatNostrJvmTest` covers the round trip, a stock client's legacy wrap on both layers, and
  the refusals.
- `MeshIdentityStoreJvmTest` covers the nearby key.

**Built: 8b, the screens**, in `ui/composable/nearby/`:

- **The Nearby settings screen** gains a bitchat section: the *Talk with bitchat users nearby*
  switch, whose note says the nearby identity stops changing each day; the Nearby name, with a
  24-byte limit; and a way to *Nearby people*.
- **`NearbyPeopleScreen`** leads to the public room. It lists conversations first, then the
  people in range who are not bound contacts. A row can show a `0x53` claim (*Says they are
  npub1…*), that the peer uses the host app, and that they are connected. Opening someone in range
  makes their conversation.
- **`BitchatConversationScreen`.** Its header says the transport: *Nearby*, *Over the internet* or
  *Waiting until you meet again*. It has favourite and block actions; blocking asks first. Each of
  my lines shows its state, with the Bluetooth mark when it went by the mesh. Notes say what a
  claim is worth, that they favourited you, and that the person's timer applies to this phone's
  copies only. Opening it marks theirs read and sends read receipts where a leg is open. With the
  mesh off, a line still waits in the outbox.
- **`NearbyRoomScreen`** is labelled public and unencrypted above the posts. Its composer counts
  down to 99 bytes and is disabled while the setting is off. A sender in range can be blocked from
  their post.
- **Routes** `NearbyPeopleRoute`, `BitchatConversationRoute` and `NearbyRoomRoute` are pushed
  screens, each with a way back.
- **Each screen has loading, empty, error (with retry) and loaded states.**

The people list is reached from the Nearby settings only; a bitchat conversation is not in the
chat list beside Giza's rooms, which keeps them visibly apart.

**Still open in Phase 8:**

- **No device run with a stock client yet.** It is needed for the legacy envelope and for long
  public posts on Android and iOS (check 10).
- **Media** is listed under *Later*.

### Phase 9: a nearby contact's internet

D10. The gateway preference, uplink of carried events to the right relays, the loop rules, and
tests for each rule.

**Built:**

- **Two new `GizaPayload` subtypes.** `GatewayOffer` is sent to each newly bound peer while
  `MeshPreferences.gateway` is on. `Uplink` carries an event and the relays it should go to, at
  most eight.
- **The gateway's half: `MeshGateway`.** It accepts an uplink only from a bound peer and only
  while the setting is on. The event must verify, be a 1059 or 445, and be unexpired. Each relay
  is filtered through `RelayUrlSecurity`, so no cleartext, no downgrade and no credentials. An
  event is published at most once, through the relay socket manager, unless the publish failed.
- **The sender's half: `MeshCarrier.uplinkStuck`.** It runs each tick and asks the bound peers
  that offered, once per event and peer. It asks only for an event that is owed to someone and
  none of whose relay rows has published for a minute. It never asks the event's own addressee,
  which already has it.

`MeshGatewayJvmTest` covers each rule, a failed publish handed over again, and the sender asking
carol but not bob, once, and nobody after a relay took the event.

`NearbySettingsScreen` shows the gateway setting as a switch.

### After review

What the review of #223 found, and what changed. Each has a regression test beside the code.

- **Hostile input.** The responder's write of message 2 runs `ee` against the peer's ephemeral key;
  a small-order one made X25519 throw past the engine and end the runtime's only radio collector.
  `NoiseHandshake.writeMessage` maps it as `readMessage` did, and the runtime logs and passes over any
  event that throws. An unsigned LEAVE counts only from the neighbour it names and is never relayed.
  Session state is made only for peers whose announce we hold.
- **Across days and profiles.** With bitchat on, the runtime returned at UTC midnight and nothing
  restarted it; it now runs a day at a time, keeping a stable key and binding it each day. Mesh keys,
  bindings and the nearby key are kept per profile, and a cached binding is used only when it
  verifies for this profile, key and day.
- **Bounds.** The runtime's work queue and each Android link's write queue are bounded; gateway
  uplinks have their own queue and per-peer and overall rate limits. An event too large for any peer
  is never filed as a handoff, and handoffs are filed only while the sender has the mesh on.
- **Opt-outs.** Mesh and gateway sends take the link-preview opt-out guard a relay socket send takes.
  Nearby settings write one column each, so turning the mesh off cannot be undone by another save.
- **Commits.** A mesh copy of our own event no longer goes through relay reconciliation, which could
  have confirmed a commit no relay took (D1).
- **bitchat.** Split parts are filed by number, once each and in order. Conversation writes run under
  one lock, and a line and its conversation's timestamp in one transaction. Delivery runs under a
  lock that belongs to the profile's conversations, not to one day's chat, taken a line at a time;
  blocking takes it too, and each line re-reads the block. A line is committed to its leg before
  anything is sent and only tried again that way, so a send cut short by a crash or a cancellation
  is never finished the other way. What this does not do: a line already committed to the mesh waits
  for the mesh, even once NIP-17 opens, until it fails after a day. The nearby key's inbox takes only
  mutual favourites. The composer keeps the draft until the text is a line.
- **Android radio.** Link events are never dropped and keep their order with frames; frames are
  bounded from the moment they are seen, before any copy or post to the main looper; each session's
  events and delayed writes are fenced from the next. GATT callbacks are matched to their
  connection, a stuck write drops its link, a dial that stalls is closed after 15 s, and Bluetooth
  turned off and on stops and restarts the radio. `RadioEventQueue` is tested on the JVM; the radio
  itself is compiled only.
- **Restarts.** Mesh keys are never written over a store that cannot be read; the runtime runs on
  keys in memory meanwhile. An error that ends a session starts it again after a backoff.
  Revoked handoffs are retired so they cannot fill the owed window.
- **API.** `LocalChatMessage`'s and `ActiveProfileScreen`'s old signatures stay as hidden overloads.
  The ABI dump lists hidden declarations as removed; the bytecode keeps them.

Left as they were: `failQueuedBefore` and `deleteExpiredMessages` sweep every profile's rows, which
is the rule (the outbox keeps a day whoever's it is).

Still open from the review: `StayConnectedService`'s foreground type is not upgraded when Bluetooth
permission arrives after it started, and the relays a gateway's peer names, once allowed by
`RelayUrlSecurity`, still join the shared `RelayPool`.

### Phase 10: device runs

Pairs to run:

- Android ↔ Android;
- Android ↔ iOS;
- Giza ↔ Giza through a stock bitchat phone and through a Sonar phone, to check relaying;
- Giza ↔ stock bitchat iOS and Android: DMs, receipts, favourites, then out of range over
  NIP-17, and long public posts verified on a stock iPhone;
- Giza with *anyone nearby* on ↔ Sonar, to check the claim is shown and Sonar reads the bits as
  agreed in check 9.

Scenarios:

- airplane mode on both;
- walking out of range mid-conversation and back;
- a group of three with one member offline;
- Battery Saver;
- both phones backgrounded;
- a day boundary, where keys rotate and peers recognise each other again.

Record the results here, as Phase 0 of the calls doc did.

### Later

- **Desktop radio.** `JvmMeshRadio` over BlueZ D-Bus on Linux and CoreBluetooth through JNA on
  macOS, or Sonar's `sonar-ble`.
- **Media with bitchat users.** Private files over Noise `0x20`, and the signed `0x22` fallback,
  in bitchat conversations.
- **Couriers.** A third phone carries an event to someone offline, like upstream's
  `courierEnvelope`.
- **Protocol rounds and commits over the mesh.** This needs a way to make a commit canonical
  without a relay's acceptance.

## Where the code goes

| | Where |
|---|---|
| wire, Noise, engine, identity, carrier | `giza-core/src/commonMain/kotlin/mobi/giza/compose/mesh/{wire,noise,engine,identity,carrier}` |
| radios | `giza-core/src/{androidMain,iosMain}/…/mesh/` (`jvmMain` returns null) |
| outbox, inbound, dispatcher | `mesh/` beside `managers/`, wired in `GizaRuntime` |
| bitchat conversations and the public channel | `mesh/bitchat/` in `giza-core`; screens in `giza-ui` |
| tables | `database/model/MeshHandoff.kt`, `NostrEventArrival.kt`, `MeshPreferences.kt`, `MeshConversation.kt`, `MeshBroadcast.kt`, and DAOs |
| tests | `giza-core/src/jvmTest/…/mesh/`, vectors under `jvmTest/resources/bitchat-vectors/` |
| screens, permission, strings | `giza-ui` (`NearbySettingsScreen`, `rememberBluetoothPermission`, `strings.xml`) |
| app identity strings | `composeApp` / `iosApp` only (usage descriptions) |

`giza-core` imports no Compose and no `Res`, and `layer-audit.sh` holds it to that.

## The owner's decisions (2026-12-30)

The first draft asked six questions. The answers, and where each now lives:

1. **The public Giza marker:** kept. Observers learn a Giza user is present, never which (D4).
2. **Being visible to Sonar:** an opt-in, *anyone nearby*, that sends `0x53`. The claims Giza
   receives are never treated as proof (D13).
3. **Remote-signer profiles:** groupmates only, and the Nearby screen says so (D4).
4. **Desktop:** later, after phones (see "Later").
5. **Chatting with bitchat users who have no Giza:** yes, in this plan, as an opt-in. Messages go
   over NIP-17 after mutual favourites, and the public channel can be read and posted to
   (D14, D15, Phase 8).
6. **"Nearby only":** not in v1. Every message also goes to relays (D5).

Two choices followed from answer 5 without a question of their own. Both can be reversed.

- **Turning on bitchat chat makes the mesh identity stable** rather than daily. Without that,
  bitchat contacts would lose the person every morning.
- **Favourites get a separate nearby key, not the profile's npub.** Strangers met on the mesh are
  never tied to the person's Giza contacts.

What is still open: check 9's answers from Sonar's maintainers, and check 10's, which decides
whether zlib is ported.

## Risks

- **BLE is unreliable in ways tests don't show.** Zombie links, OEM stacks and the GATT write
  queue are what Sonar's PR #291 fought on Android. The engine-and-driver split confines these
  bugs to the driver, but Phase 10 is where they appear.
- **MLS ordering.** A 445 carried before its epoch's commit has reached the device cannot be
  decrypted. `MarmotInboundManager`'s epoch retention covers the past, not the future. Phase 4
  tests that such an event is kept and retried, not dropped.
- **Battery.** Scanning, advertising and relaying for others all cost power. Budgets, known-only
  mode and the foreground-only default on iOS are the levers. Phase 10 measures them.
- **A second kind of conversation.** D14 is the class of feature that produced most of Sonar's
  conversation bugs. "Never folded" is the guard. If a later request asks to fold, it needs its
  own document first.
- **The compression trap.** If check 10 fails everywhere and the zlib port slips, long public
  posts fail on stock iPhones. The under-100-byte cap is the honest stopgap, not silent failure.
- **A stable identity is trackable.** While D14 is on, the person's `peerID` is as linkable
  across days as a bitchat user's. The settings screen says so; turning D14 off rotates it.
- **Fingerprinting.** The service UUID already marks a bitchat-family app, and D4's marker narrows
  that to Giza. Daily rotation stops tracking an individual across days. Within a day, a
  `peerID` is as linkable as it is in bitchat.
- **Abuse.** A peer can flood the mesh, but D7's rate budget, the size cap and the bounded dedup
  and reassembly caches limit what it costs. A peer can also drop what it is asked to relay;
  the relay leg (D5) is why that never loses a message.

## Order and size

| Phase | Size | Depends on |
|---|---|---|
| 0 | checks, about a week of device and doc work | — |
| 1 | M (codec and vectors) | 0.2 |
| 2 | L (Noise and engine and simulator) | 1, 0.3 |
| 3 | M | 2, 0.4, 0.8 |
| 4 | L (schema, outbox, ingest, status) | 3 |
| 5 | L | 2 (can start beside 3–4 against the engine) |
| 6 | L | 2 (beside 5) |
| 7 | M | 4, and 5 or 6 |
| 8 | L (8a wire and storage, 8b screens) | 8a: 2, 4, 0.10, 0.11; 8b: 7 |
| 9 | M | 7 |
| 10 | device runs | 8, 9 |

Phases 5 and 6 touch no files that 3 and 4 touch, so they can run in parallel once the engine's
`RadioEvent`/`RadioCommand` surface is fixed in Phase 2. 8a needs only the engine and Phase 4's
schema, so it can follow 4 while the radios are being written. Phase 8's schema bump must land
after Phase 4's.

## Checking the work

```bash
./gradlew :giza-core:jvmTest --tests '*mesh*'
```

```bash
./gradlew check
```

`check` runs the M3, layer, brand and wallet audits, `KindRegistryJvmTest` (for 30436) and
`DisappearingMessagesTest` (for its class).
