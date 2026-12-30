# Voice calls, peer to peer over WebRTC

A plan to let two people in a Giza chat talk. The call is WebRTC audio between their devices.
The offer, answer and ICE candidates that set it up travel over Nostr as NIP-AC events, the
format quartz already writes and Amethyst already calls with. They go in ephemeral gift wraps
through each person's DM relays, as WebTorrent's peer signals already do
([p2p-media-webtorrent.md](./p2p-media-webtorrent.md), D4). No call server is involved.
By default there is no TURN relay either.

The audio engine is Google's libwebrtc, taken prebuilt for each platform and placed behind one
interface in `giza-core`. It does not come from the libdatachannel that libtorrent already
bundles: that build has no audio, and if we gave it audio we would still have to write the hard
parts of a call ourselves (D2, D3).

Written against `c4555f94` on 2026-12-26, on `claude/p2p-voice-calls-webrtc-de3d2b`. **Built
through Phase 5** on Android and desktop, with no device run yet. [What was built](#what-was-built)
lists the code, where it departs from the plan, and what is left. iOS has an engine and CallKit
written but never compiled, behind `-Pgiza.ios.webrtc=true`; without it, iOS offers no calls. Four decisions still need the owner: [Open questions](#open-questions)
lists them, with the default each one was built on.

## How Amethyst does it, and where Giza differs

Read from `vitorpamplona/amethyst` at `main` on 2026-12-26.

- **quartz has only the events.** These are `nipACWebRtcCalls`: offer 25050, answer 25051, ICE
  candidate 25052, hangup 25053, reject 25054 and renegotiate 25055, plus `WebRtcCallFactory`,
  which covers one-to-one calls and group calls. quartz has no audio code.
- **The audio is libwebrtc, using a different prebuilt copy on each platform.** Android uses
  `io.getstream:stream-webrtc-android` 1.3.10. iOS uses stasel/WebRTC 157 through cinterop,
  downloaded at build time with its SHA-256 pinned. GetStream's iOS build was turned down
  because its licence is a proprietary Stream.io agreement. The desktop app has no calls.
- **The shared logic is written against an interface.** `commons/.../nipACWebRtcCalls/` holds
  `CallManager`, `PeerSessionManager` and `MediaCallSession`, which handle answer routing, ICE,
  group calls, offers in the middle of a call, and two people calling each other at once. They
  are written against a `CallMediaEngine` interface and tested with a fake engine. Each platform
  supplies the engine.
- **Android rings through the system.** It uses a self-managed Telecom call (`MANAGE_OWN_CALLS`)
  and a foreground service of type `microphone|camera|phoneCall|mediaProjection`.
- **iOS rings only while the app runs.** It uses CallKit, which Amethyst switches off on the
  China App Store because Apple removes apps that use it there. It has no PushKit, because there
  is no VoIP push server.
- **Amethyst uses public servers by default.** Its STUN servers are Google's and Cloudflare's.
  Its TURN relay is `openrelay.metered.ca`, with shared credentials.

Giza takes the event format and the way the code is split. It does not take the public TURN
default (D4), and it adds a desktop engine (D2).

## Decisions

### D1. Call setup is NIP-AC, exactly as quartz writes it

The point is interop: a Giza user and an Amethyst user can call each other. quartz builds each
event, signs it with the caller's real key, and wraps the signed event directly in a kind-21059
`EphemeralGiftWrapEvent` to the person being called. There is no seal and no rumor.
`WebRtcCallFactory.Result` is `(msg, wrap)`. The tags are `p`, `call-id` and `call-type`
(`voice` or `video`). The content is the SDP or the candidate.

This differs from Giza's file signals in two ways:

- **The person you call keeps a signed record that you called them.** With file signals, the
  rumor inside the seal is unsigned. With NIP-AC, the call event inside the wrap is signed, so
  your key proves the event came from you. The person you call already learns your network
  addresses by connecting, so what this adds is proof they could show to someone else. A
  sealed variant would fix that, but would only work Giza to Giza. That is open question 1.
- **quartz puts no `expiration` on the wrap.** Giza adds a NIP-40 `expiration` five minutes
  ahead (`PeerSignals.LIFETIME_SECONDS`) to the outer wrap. It also adds one to the inner event,
  in case a relay stores the wrap anyway. A reader that doesn't know the tag ignores it, so this
  costs no interop.

**Receiving.** `live-peer-signal` already subscribes to kind 21059, `#p` set to the user, on every
DM relay (`LiveSubscriptionManager`). The wrap is opened once, and what's inside decides where it
goes:

- **A seal holding a kind-25100 rumor** goes to `PeerSignalInbox`, as it does today.
- **A signed kind-2505x event** is checked: its signature must verify, the outer `p` and an
  inner `p` must both name the user, and the call id must be well formed. It then goes to a new
  `CallSignalInbox`.

Nothing from either path is written to the `NostrEvent` table.

**Who may call.** Only someone the user has a one-to-one conversation with: their own unnamed
NIP-17 room with just that person (`CallLines.roomOf`), the rule that also shows the call button. An offer from anyone else is dropped without ringing, just as a file
offer from a non-member is dropped (`PeerSignalRouter.mayTalkAbout`). Fellow members of a group
ring too, now that group calls do ([p2p-group-calls.md](./p2p-group-calls.md), G5); the app has no block list yet, so there is nobody
blocked to drop. A normal user
preference, not a flag, sets who can call: *people you chat with* (the default) or *nobody*.

### D2. The audio engine is libwebrtc, behind `CallMediaEngine` in `giza-core`

| Platform | Build | Licence | Notes |
|---|---|---|---|
| Android | `io.github.webrtc-sdk:android` | BSD-3 | 150.7871.10 (M150), published 2026-12-08. This is the build LiveKit and flutter-webrtc use. Amethyst's `stream-webrtc-android` was dropped because its last release, from 2025-09, is most likely M125 (Phase 0, check 2) |
| iOS | stasel/WebRTC `.xcframework` | BSD-3, the WebRTC project's own licence (GitHub doesn't detect it) | 159.0.0, released 2026-12-11. Downloaded at build time with its SHA-256 pinned, and used through cinterop, as Amethyst does |
| Desktop | `dev.onvoid.webrtc:webrtc-java` | Apache-2.0 | v1.0.2, on M158. Windows, macOS and Linux, on x64 and arm64, which covers the MSI. Amethyst has nothing here, so this is new ground |

All three are the same libwebrtc, so each one comes with the parts that make a call usable:
Opus, echo cancellation, noise suppression and gain control, and smoothing out late or missing
packets. Desktop gets echo cancellation the same way, which is the one thing D3 can't provide.

The interface, for voice only, is a narrower version of Amethyst's:

```kotlin
interface CallMediaEngine {                            // calls/CallMediaEngine.kt
    suspend fun createPeer(iceServers: List<IceServer>, listener: RtcPeerListener): RtcPeer
    fun setMuted(muted: Boolean)
    fun setAudioRoute(route: AudioRoute)               // earpiece, speaker, wired, Bluetooth
    fun dispose()                                      // releases the microphone
}
interface RtcPeer {
    suspend fun createOffer(): String
    suspend fun createAnswer(remoteOffer: String): String
    suspend fun setRemoteAnswer(sdp: String)
    suspend fun addIceCandidate(candidate: CallSignals.IceCandidate)
    fun close()
}
```

Each platform implements it in `giza-core`'s `androidMain`, `iosMain` or `jvmMain`.
`CallManager` sits above it in `commonMain`. They handle offers and answers,
ICE candidates sent as they're found, the ringing timeout, reject, hangup, two people calling
each other at once, and an ICE restart when the network changes. They know nothing about
libwebrtc. They are tested against a fake engine, with an injected clock or `runTest`, never
with real waiting.

libdatachannel stays as it is, for files only. Two WebRTC stacks then live in one binary.
libtorrent links OpenSSL, and libwebrtc links BoringSSL, so Phase 0 checks for duplicate symbols
on every platform before anything else depends on this.

### D3. Not libdatachannel with its audio turned on

libtorrent builds libdatachannel with `NO_MEDIA` set to ON
(`libtorrent-kmp/native/libtorrent/CMakeLists.txt:850`). Turning it off would add RTP and SRTP,
which only carry audio packets. Giza would still have to supply Opus, microphone capture and
playback on each platform, the smoothing of late packets, and echo cancellation. Android
(`VOICE_COMMUNICATION` with `AcousticEchoCanceler`) and iOS (`VoiceProcessingIO`) build echo
cancellation into their audio systems; desktop doesn't. It would also need new functions in
libtorrent-kmp, or a separate binding. This option is kept as the fallback in case Phase 0's
size or symbol checks fail.

### D4. STUN by default, and TURN only when the person sets one

Calls use the same STUN server Giza already chooses for WebTorrent (D12 of the files doc). There
is no TURN relay by default, and never a shared public one. Some calls will therefore fail to
connect: two phones on mobile networks behind carrier NAT are the usual case. A file in that
situation falls back to its Blossom copy, but a call has nothing to fall back to. So the call
screen says plainly that it couldn't reach the person directly, and points to the TURN setting,
where a person can add their own server with its credentials. Phase 0 measures how often this
happens (shared with check 6 of the files doc).

The screen is honest, as D12 is for files. Before someone's first call, it says that the person
they call can see their network addresses.

### D5. When a device can ring

| | App open | App in the background | App not running |
|---|---|---|---|
| Android | rings | rings only while *Stay connected* is on, because that opt-in foreground service is what holds the relay connections | no |
| iOS | rings | no | no: that needs PushKit (open question 4) |
| Desktop | rings | rings while the window is minimised | no |

- **On Android,** an answered or outgoing call runs in a foreground service of type
  `phoneCall|microphone` and uses a self-managed Telecom `ConnectionService`. That gives the
  system's call screen, Bluetooth routing, and holding the call when a cellular call comes in.
  Ringing on the lock screen needs `USE_FULL_SCREEN_INTENT`. Google Play restricts that
  permission to calling apps, and Phase 0 checks that Giza qualifies.
- **On iOS,** it uses CallKit, switched off on the China App Store as Amethyst does. Without
  CallKit, Giza's own call screen is the only UI.
- **Nothing is ever known about a call the other person missed while offline.** The wrap is
  ephemeral, so it is gone by the time they come back. The caller sees *No answer*. Whether the
  caller should also send a stored NIP-17 note saying "missed call" is open question 2.

### D6. One-to-one NIP-17 rooms first

The call button goes in the app bar of a one-to-one room. Notes to self get none. Marmot groups
and Group DMs come later, as a mesh where every member connects to every other, capped at a small
number of people. quartz's group factory and Amethyst's mesh code show the shape. In a group,
call setup still travels as pairwise ephemeral wraps, never as an MLS group message, for the
same reason D4 of the files doc gives. Video comes later too: the kind and the tags already
carry `video`.

### D7. Kinds and retention

- **The kinds aren't Giza's.** 25050–25055 belong to NIP-AC, and quartz owns their constants.
  They go in `kind-registry.md`'s list of standard kinds, beside 1059 and 22242, not in a
  library band. Phase 1 confirms that `KindRegistryJvmTest` doesn't count quartz's constants as
  ones the library declares.
- **They get a retention class.** `DisappearingMessages.classOf` gives 25050–25055 a `Protocol`
  class with the same five-minute floor as `PeerSignals.KIND`. That keeps
  `DisappearingMessagesTest` passing, and means a fallback ever sent through `GiftWrapPayload`
  expires.
- **A call leaves one line in the chat, stored only on the device.** It records who called,
  when, how long the call lasted, and how it ended. It is never sent, and it expires under the
  room's disappearing-message policy, as a message would. No SDP or candidate is ever written
  to disk.

### D8. Where the code lives

- **`giza-core`** holds the signalling (`nostr/call/`), `CallSignalInbox`, `CallManager` and
  `CallSession`, the engine interface and its three implementations, and the Android foreground
  service and `ConnectionService`, declared in `giza-core`'s manifest beside *Stay connected*.
- **`giza-ui`** holds the call screen, the incoming-call UI, the call line in the transcript, the
  permission prompts and the call settings. All strings come from the catalogue, in sentence
  case, and the app's name comes from `appName()`.
- **`composeApp` and `iosApp`** hold the release identity, and `NSMicrophoneUsageDescription`
  in the iOS `Info.plist`.

Putting `RECORD_AUDIO` and a `phoneCall` service in `giza-core`'s manifest means every host
inherits them. That is open question 3.

## Open questions

1. **Signed NIP-AC events, or a sealed variant?** With signed events, Giza interoperates with
   Amethyst, but the person you call holds proof that you called. A seal around the event would
   make it deniable, but only between Giza users. Recommended: signed, as NIP-AC is, with the
   call screen saying so.
2. **A missed-call note.** Should the caller's app send a stored NIP-17 message when nobody
   answers, so that a person who was offline learns about the call? It would be a written
   message, and would expire like one.
3. **Calls for every host, or only when a host asks?** civil.ist, Curare and Mantra would
   inherit the microphone permission and the call service. The alternative is that a host turns
   calls on through `GizaExtensions`. That is a capability of the host app, not a feature flag.
4. **PushKit.** Ringing on iOS when the app isn't running needs a VoIP push server. That server
   would learn when a device is being called. It is out of scope here and needs a decision of
   its own.

## Phases

### Phase 0: this document, and the checks

1. **Interop.** Read the NIP-AC text itself, then call Amethyst on Android from a quartz-built
   offer, in both directions, and see what it does with a sealed offer.
2. **The Android build.** Find which libwebrtc milestone `stream-webrtc-android` 1.3.10 carries
   and whether security fixes still land. If they don't, the choice is building libwebrtc
   ourselves or using another AAR.
3. **Two stacks in one binary.** Link libtorrent-kmp and libwebrtc together for Android, iOS
   and desktop. Look for duplicate symbols, OpenSSL against BoringSSL first, and measure the
   size each platform gains. This check decides between D2 and D3.
4. **Desktop packaging.** Load webrtc-java's native library from the MSI, from the Linux package
   and from a notarised macOS app.
5. **iOS.** Get the cinterop binding to compile on a Mac, against the pinned `.xcframework`.
6. **Relays.** Check that DM relays accept kind 21059 from a throwaway key. This is shared with
   check 7 of the files doc, which is still open.
7. **Reachability with STUN only,** across networks. This is shared with check 6 of the files
   doc.
8. **Play policy.** Check that Giza qualifies for `USE_FULL_SCREEN_INTENT` and for a `phoneCall`
   foreground service.

#### What Phase 0 found (2026-12-26)

1. **There are two "NIP-AC" proposals, and the one that matters is
   [nips#2301](https://github.com/nostr-protocol/nips/pull/2301) (Vitor Pamplona, open).**
   quartz implements it, and its text settles D1:
   - A call event is signed and wrapped directly in kind 21059. *"The seal layer (kind 13) is
     NOT used"*, so a sealed variant would not be NIP-AC (open question 1).
   - It says no `expiration` is needed. Adding one is still allowed.
   - Clients MUST drop events older than 20 seconds, MUST de-duplicate by event id, and SHOULD
     ring only for people the user follows. Giza uses people it has a chat with instead (D1).
   - Ringing times out after 60 seconds. An offer that arrives during another call gets an
     automatic reject with content `busy`.
   - On accepting or rejecting, a device sends an extra copy addressed to its own key, so the
     same person's other devices stop ringing.
   - ICE candidates are buffered in two layers: globally, keyed by sender, and per session.
   - When both sides renegotiate at once, the higher pubkey wins.
   - It has test vectors: E1–E18, S1–S29, R1–R7, G1–G9, B1–B12, W1–W18 and I1–I10. Phases 1 and
     2 test against them.

   The other proposal, [nips#2461](https://github.com/nostr-protocol/nips/pull/2461), is general
   peer-to-peer signalling with a kind-30600 endpoint list. It is not what Amethyst speaks.
   Calling Amethyst for real waits for Phase 6.
2. **`stream-webrtc-android` is stale.** 1.3.10, from 2025-09-11, is its last release on Maven
   Central. GetStream's newest libwebrtc branch from before that date is `webrtc/m125`, from April
   2024. Its `webrtc/m156` branch has no published AAR. **Giza uses `io.github.webrtc-sdk:android`
   150.7871.10 instead.** It is BSD-3, has no dependencies, exposes the same `org.webrtc` API, and
   was published 2026-12-08.
3. **The two WebRTC stacks don't clash on Android or desktop.** Each `libjingle_peerconnection_so.so`
   exports only `JNI_OnLoad` and its `Java_*` functions, with BoringSSL hidden inside it. webrtc-java's
   library exports its own JNI helpers and no `SSL_`, `EVP_` or `CRYPTO_` symbols. Each loads as
   its own library beside libtorrent's. iOS links statically, so it still needs a check on a Mac.
   Sizes, uncompressed:

   | Platform | Library size |
   |---|---|
   | Android arm64-v8a | 12.3 MB |
   | Android armeabi-v7a | 6.8 MB |
   | Android x86_64 | 16.2 MB |
   | Linux x86_64 (`libwebrtc-java`) | 26.7 MB |

   The webrtc-java jar for each OS is 8–11 MB.
4. **Open.** Desktop packaging (the MSI and notarisation) needs those machines. Loading on Linux is
   tested in Phase 3.
5. **Open.** Needs a Mac.
6. **Open, as for files.** Needs real relays and a person's go-ahead.
7. **Open, as for files.** Needs other networks.
8. **Play.** On Android 14 and later, Play grants `USE_FULL_SCREEN_INTENT` by default only to apps
   whose core function is calling or alarms, and asks for a Play Console declaration (Play's
   *Understanding foreground service and full-screen intent requirements*). Calling is a core
   function once this ships. If the grant is refused, Giza asks the person for the permission and
   falls back to a heads-up notification, which still rings. The `phoneCall` foreground service
   type needs its own declaration.

**Defaults taken for the open questions until the owner decides.**

- **Question 1:** signed, because nips#2301 requires it.
- **Question 2:** no missed-call note.
- **Question 3:** calls are in the library. A host that doesn't want them removes the manifest
  entries with `tools:node="remove"` and never starts `CallManager`.
- **Question 4:** no PushKit.

### Phase 1: call setup

- Wrapping and opening NIP-AC events through quartz, with Giza's `expiration` added.
- Routing kind-21059 wraps by what's inside, beside 25100.
- `CallSignalInbox`, and the check on who may call.
- The `classOf` entries, and the `kind-registry.md` row.
- Tests in `giza-core/src/jvmTest`, including the adversarial ones: a forged signature, a call
  that names someone else in its `p` tag, a stranger calling, and a replayed call id.

### Phase 2: the session

`CallManager` and `CallSession` over a fake `CallMediaEngine`. They cover offer and answer, ICE
candidates as they're found, the ringing timeout, reject, hangup, two people calling each other
at once, and an ICE restart. Tested with `runTest`.

### Phase 3: the engines

Android, desktop and iOS, in that order. Two desktop engines call each other over loopback in a
`jvmTest`, using a fake audio device, as `WebTorrentLoopbackJvmTest` does for files.

### Phase 4: ringing on each platform

Android's foreground service, `ConnectionService` and full-screen intent; iOS's CallKit and
audio session; the desktop notification; and the microphone permission on each.

### Phase 5: the screens

- The call button in a one-to-one room's app bar.
- The incoming-call screen.
- The in-call screen, with mute, speaker and hang up.
- The call line in the transcript.
- Settings: who can call you, TURN, and STUN.
- The first-call notice about network addresses.

The screens follow the M3 rules.

### Phase 6: device runs

Giza to Giza on every pair of platforms, Giza to Amethyst on Android, and calls across different
networks.

### Later

Group calls as a mesh ([p2p-group-calls.md](./p2p-group-calls.md)), video, and PushKit if question 4 says yes.

## What was built

One commit per phase on `claude/p2p-voice-calls-webrtc-de3d2b`.

| Phase | Code | Tests |
|---|---|---|
| 1 | `nostr/call/`: `CallSignals`, `CallSignalWraps`, `CallSignalInbox`, `CallSignalReceiver`. `live-peer-signal` hands each kind-21059 wrap to both inboxes. `classOf` and `KindRegistry` take the six kinds | `CallSignalWrapsJvmTest` (interop with quartz both ways, the W and E vectors, adversarial), `CallSignalReceiverJvmTest` |
| 2 | `calls/`: `CallManager`, `CallState`, `CallMediaEngine`, `NostrCallSignalSender` | `CallManagerJvmTest` (the S, R and B vectors on virtual time), `CallPipelineJvmTest` (real wraps, two people, two devices of one) |
| 3 | `WebRtcJavaCallMediaEngine` (desktop), `WebRtcSdkCallMediaEngine` (Android), `platformCallMediaEngine` (null on iOS) | `WebRtcJavaLoopbackJvmTest`: two real libwebrtc engines connect over loopback, in the same JVM as libtorrent's natives |
| 4 | `CallRuntime` and `GizaRuntime.calling`. Android: `AndroidCallRinger`, `CallService`, `CallAnswerActivity`, `CallActionReceiver`, `TelecomCallBridge` (core-telecom 1.1.0), manifest. Desktop: the system alert while ringing. `PresentationServices.callStrings` | `CallRuntimeJvmTest`, `TelecomCallBridgeTest` (Android unit test) |
| 5 | `CallButton` in a one-to-one conversation's app bar, `CallOverlay` over the navigation host, `rememberMicrophonePermission`. The call line: `CallLines` writes a `voiceCall` row when a call ends, and `CallLine` draws it in the transcript. Call settings: `CallPreferences` (v73), `CallSettingsStore`, `CallSettingsScreen` | `CallLinesJvmTest`, `CallSettingsJvmTest`, `CallPreferencesMigrationJvmTest`; the screens compiled, no UI test |

**The call line (D7).** No table and no migration: a call's line is a `ChatMessage` row of type
`voiceCall`, written by this device alone into the one-to-one room when the call ends, and never
sent. Its content is the call as JSON -- which way, how it ended, how long -- so the transcript can
say it in the reader's language, and the chat list's English preview reads the same JSON. Its
`expiresAt` comes from the room's disappearing policy through `DisappearingSettingsStore.stamp`,
as a message written when the call started would get, so the sweeper takes it with the rest. It
notifies nothing: the ringing did. A missed call (rang out, or the caller gave up) is drawn in
the error colour. Because the line is the device's call history, the network-address notice
comes before this device's first call and never again.

**Call settings (D1, D4).** A `CallPreferences` row per identity (v73, an auto-migration): who can
call -- people you chat with, the default, or nobody -- and a STUN server in place of the default,
and a TURN server with its username and password. No row reads as every default. `CallSettings`
checks a server URL as WebRTC reads one (`stun:`/`turn:`/`turns:`, host, port, `transport`) and
refuses a TURN server without credentials; nothing is saved then. *Nobody* stops offers ringing;
it does not stop the person calling out. A call takes its ICE servers when it starts, so a change
applies to the next call. The TURN password is the relay's, not a key to anything of the user's,
so it is kept as a setting rather than under the GZE column encryption (docs/storage-security.md).
The screen is *Calls*, from the profile screen beside *Notifications*.

**iOS, opt-in and not yet compiled.** The engine and CallKit are written, against the headers of
stasel/WebRTC M159, on a machine with no Mac. **Nothing in them has been compiled.** So they are
compiled only when asked for:

- **Off, the default:** iOS builds compile `src/iosNoWebRtcMain`, the stand-in that offers no
  calls, exactly as before. No build that does not ask changes.
- **On, `-Pgiza.ios.webrtc=true`:**
  - `fetchIosWebRtc` downloads `WebRTC-M159.xcframework.zip` and checks the SHA-256 that stasel's
    `Package.swift` pins (`34c3be7f…`).
  - A `webrtc` cinterop reads its headers for `iosArm64` and `iosSimulatorArm64`.
  - `src/iosWebRtcMain` replaces the stand-in with `IosWebRtcCallMediaEngine` and `IosCallRinger`.

`IosWebRtcCallMediaEngine` puts libwebrtc in manual audio. It starts the microphone and the
speaker only when CallKit activates the audio session, the order Apple requires. Hold disables the
local track and the remote tracks. The speaker switch overrides the output port.

`IosCallRinger` reports each call to CallKit:

- an incoming call with `reportNewIncomingCall`, an outgoing one with a start transaction;
- connected, and then ended with the reason CallKit has for each way a call ends;
- an end this side made as an end transaction.

CallKit's Answer, End, Mute and Hold go to the same `Calls` the screens use. Calls are kept out of
the phone's Recents. If CallKit refuses a call (Do Not Disturb), WebRTC runs the audio session
itself, and the app's own screen rings.

**To turn it on, on a Mac:**

1. Build with `-Pgiza.ios.webrtc=true` and fix what the compiler finds. Expect some: cinterop's
   names were written from the headers, not checked against what it generates.
2. In `iosApp`, add the stasel/WebRTC Swift package, version 159.0.0, to the app target. It embeds
   `WebRTC.framework`, which the static `ComposeApp` framework leaves to the app to link.
3. In `iosApp/iosApp/Info.plist`, add `NSMicrophoneUsageDescription`, and `audio` to
   `UIBackgroundModes` so a call goes on while the app is in the background.

   Both are left out of the shipping app while calls are off there. App Review asks why an app
   declares a background mode it does not use.
4. Run a call each way with Android, then CallKit on a locked phone, then a mobile call coming in
   during one.

Still missing on iOS: CallKit switched off on the China storefront, which Apple requires, as
Amethyst does. And PushKit (open question 4), without which an iPhone rings only while the app runs.

**Where it departs from the plan.**

- **Telecom comes through Jetpack's core-telecom, not a hand-written `ConnectionService` (D5).**
  `TelecomCallBridge` gives each call to Telecom as a self-managed call -- the library picks the
  transactional API on Android 14 and up and a `ConnectionService` below -- and tells it when the
  call is answered, connected and ended, with a disconnect cause that marks a call that rang out as
  missed. Telecom then owns the audio route: the speaker switch asks it, and Bluetooth comes from
  its endpoints. When a mobile call takes the device it sets the call inactive, and the engines
  stop the microphone and playout (`setHeld`) until it comes back; the call screen says *On hold*.
  A car, a watch or a headset can answer or end the call through the same `Calls` the screens use;
  answering that way needs the microphone already allowed. The app still posts its own call-style
  notification and runs its own foreground service, as Telecom asks of a self-managed call, and
  Answer from the notification still goes through a windowless activity so the microphone service
  may start when the call came in with the app closed. A device without Telecom, or one that
  refuses to register, gets the calls as before.
- **Desktop rings with the system alert sound,** not a notification. The window's call screen is
  what answers it.

**From the review of #177.** Three reviewers read the branch at `d450d710`; what they found is fixed
as follows.

- A peer's hangup, or this person's answer or decline from another device, that overtakes its
  offer on the relays now buries the call id, so the late offer never rings. A peer's hangup buries
  only that peer's offer.
- A start or an answer whose caller is cancelled while WebRTC makes a description closes the peer
  and disposes the engine, so the microphone is released; a cancelled answer leaves the call ringing.
- Call settings are written a column at a time, in a transaction, so a slow server save cannot put
  back the "who can call" it read before the person chose nobody.
- A call's line, which no wrap carries, is deleted at its expiry by the sweeper, which also wakes for it.
- `CallService` goes to the foreground before anything else, falling back to a phone-call type
  alone when Android refuses the microphone, and its notification is built from what it was handed,
  so nothing on the main thread waits on the database. Answering from the notification runs in the
  runtime's scope. Decline and Hang up carry their call's id.
- The NIP-AC kinds are among the kinds a NIP-46 or NIP-55 signer is asked to approve up front.
- On iOS, a call CallKit refuses configures and activates the audio session itself, even before the
  engine's first call; the ringer invalidates its provider when it stops. Still never compiled.
- Also: the ringer runs apart from calls, so a failure there leaves calls running. A hangup decides
  between decline and hang up under the lock. An event with two call ids or call types is
  refused. Mute and hold are reset when the identity changes. The local network is asked for after
  the microphone, not beside it. A call rings, and leaves its line, only in the user's own unnamed
  NIP-17 room with that person (`CallLines.roomOf`), the room whose app bar has the button.

At `176e5584`, a second round:

- Each call's Answer, Decline and Hang up carry the call id as the intent's data (`CallIntents`),
  so every call's actions are their own PendingIntents: Android matches them without extras, and a
  notification left from one call cannot come to act on the next. An action with no call does nothing.
- `CallService` follows the call under way, not the one a late start was for, and remembers a name
  with its call id, so the ongoing notification never shows the previous caller.
- The ringing caller's candidates wait on the call itself, where strangers' candidates cannot push
  them out, and an answer cancelled while they apply gives them all to the next answer.
- The call button and `roomOf` share one rule (`CallLines.peerOf`): a named room of two shows no
  button, since its offer would not ring.
- On iOS, a CallKit refusal that lands after its call ended no longer turns the audio on.
- The sweeper's SQL names `ChatMessage.TYPE_VOICE_CALL`, and deletes call lines in chunks.

Not changed: a wrap is still opened by both the file and the call inbox (two decrypts, a second
remote-signer request per wrap). Whether the call notice has been seen is still per device, not per
identity. `hasAnyOfType` has no index on `messageType`; it runs once per call start, and an index
would cost a migration.

**What is left.**

1. **iOS:** compile and run the opt-in binding on a Mac, and finish the app's side (the steps under *iOS, opt-in and not yet compiled* above).
2. **Phase 0's open checks:** desktop packaging (4), relays (6) and reachability (7). Then the
   device runs of Phase 6, Giza to Amethyst among them.
