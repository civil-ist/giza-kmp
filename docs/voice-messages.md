# Voice messages, after Signal, sent peer to peer

A plan to let a person hold the microphone button in a chat, speak, and let go to send, as in
Signal. On the other side the message shows a waveform and a play button, and plays at once. The
recording is an attachment like any other: it is encrypted as the group's media format says,
seeded as a torrent from the sender's device, and copied to a Blossom server when the sender has
chosen one for the chat. All of that is already built ([p2p-media-webtorrent.md](./p2p-media-webtorrent.md)).
What this plan adds is the audio: the recorder, the codec, two fields that describe the
recording, the bubble that plays it, and the composer's gestures.

Written against `874ec92d` on 2026-12-30, on `claude/voice-messages-p2p-76bd69`. **Built through
Phase 6 on Android and the desktop**, JVM-tested, with no device run yet. iOS neither records nor
plays until Phase 0's check 3 is done on a Mac. [What was built](#what-was-built) lists the code and
where it departs from the plan. Phase 0's open checks can still change it.

Read [p2p-media-webtorrent.md](./p2p-media-webtorrent.md) first. Its D-numbers are written
here as *media D3* and so on. [link-previews.md](./link-previews.md) is the other feature taken
from Signal, and the model for how this one keeps to Giza's own protocols.

## What is already there

- **The whole transport.** `AttachmentSender` strips metadata, encrypts, builds and seeds the
  torrent, uploads the optional Blossom copy, and queues the message in one transaction with its
  `ChatAttachment` row. `AttachmentFetcher` fetches in media D10's order. `AttachmentRekeyer`
  handles an epoch that moved. `AttachmentSweeper` deletes everything when the message expires.
- **The rules a file follows.** The group's policy (media D6), the chat's file server (media D8),
  the 25 MiB limit and automatic fetch (media D10), the first-use disclosure (media D12), and the
  states a bubble shows (media D13).
- **A microphone.** `RECORD_AUDIO` is in the manifest, and `rememberMicrophonePermission()` exists
  on every platform, for calls ([p2p-voice-calls.md](./p2p-voice-calls.md)). iOS's actual grants
  without asking, and `iosApp` has no `NSMicrophoneUsageDescription`, so opening the microphone
  there would end the app today (Phase 6).
- **A placeholder.** The composer already swaps send for a microphone when the field is empty
  (`ChatRoomMessagingScreen`, `Icons.Default.Mic`, `onClick = {}`, a literal `"Voice"`).
- **The fields.** quartz has NIP-A0 voice messages (`nipA0VoiceMessages`), whose `imeta` fields
  are `duration` (whole seconds) and `waveform` (space-separated amplitudes). marmot-kmp's
  `EncryptedMediaV2.parseImetaTag` keeps fields it does not know and ignores them; it refuses only
  a duplicate field and `blurhash`. Its `toImetaTag()` writes only the fields it knows.

## What Signal does, and what Giza takes

| Signal | Giza |
|---|---|
| Hold the microphone to record, release to send | the same (D4) |
| Slide toward the start edge to cancel | the same |
| Slide up to lock, then record hands-free with stop, delete and send | the same |
| Stop in lock mode to hear the draft before sending | the same |
| A tap shows "Hold to record, release to send" | the same, as a tooltip |
| A recording under about a second is thrown away | the same |
| Waveform, play and pause, seek by dragging, elapsed time | the same, and the waveform is drawn before the file arrives (D2) |
| Playback speed 1×, 1.5×, 2× | the same, a preference on the device |
| A dot on a voice message not yet played | the same, on this device only |
| The next voice message plays when one ends | the same, consecutive incoming ones only |
| Playback continues off screen, with a mini player | in the chat screen first; app-wide later |
| Raise to ear switches to the earpiece | later (Phase 7) |
| A draft survives leaving the chat | later (Phase 7) |
| "Played" shown to the sender | not planned (see What this does not do) |
| The server holds the file until it is fetched | the sender's device holds it, and a file server only if the sender chose one (D5) |

## Decisions

### D1. A voice message is an attachment, not a new kind

A Marmot voice message is a kind-9 message with one `imeta` tag; a NIP-17 one is a kind-15 file
message. Both are what a file is today, with two more fields. No kind is added, so:

- **Nothing new to classify.** Kinds 9 and 15 are already written kinds in
  `DisappearingMessages`, and expire with the sender's policy or the group's retention.
- **Nothing new in `KindRegistry`.**
- **Every rule a file follows is a voice message's too:** the epoch it must go out in, a re-key,
  a reply or a thread, the refusal to send privately to one member of a group, deletion, delivery
  receipts.

NIP-A0's own kinds, 1222 and 1244, are public notes. Putting one inside a gift wrap or a group
message would make a message other chat clients do not show at all; an audio attachment they at
least offer as a file.

### D2. The recording carries its duration and waveform, so the bubble is drawn at once

The sender adds two fields, with NIP-A0's names and formats:

```
imeta  v encrypted-media-v2
       locator webtorrent-v1 magnet:?xt=urn:btih:<infohash>
       [locator blossom-v1 https://<server>/<ciphertext sha256>]
       ciphertext_sha256 …  plaintext_sha256 …  nonce …
       m audio/ogg  filename voice-message.ogg
       duration 12
       waveform 0 4 18 52 77 61 …
```

- **`duration`** is whole seconds, rounded up, as NIP-A0 says. The player uses the exact length
  it decodes; the field is for drawing the bubble before the file is here.
- **`waveform`** is 64 integers from 0 to 100: the recording's loudness in 64 equal slices, peak
  per slice on a square-root scale so quiet speech still shows. Signal draws about that many bars.
- **Appended after `toImetaTag()`.** marmot-kmp writes the reference; Giza adds the two fields to
  the array it returns. They are outside the AEAD's associated data, like `dim` and `thumbhash`,
  and they need not be inside it: the message that carries them is authenticated by MLS or by the
  seal.
- **In a kind 15**, they are two tags of the same names and the same formats. quartz's
  experimental `WaveformTag` writes JSON instead; Phase 0 checks what Amethyst reads before this
  is fixed.
- **A receiver clamps what it is given.** More than 100 values, a value outside 0 to 100, or a
  duration past the recording cap plus a margin (D4), and the field is ignored. The player then
  computes the waveform from the decoded audio, as it does for an audio file sent without one.
  The sender controls only how its own message looks, so nothing more is checked.

A receiver treats any attachment whose media type is `audio/*` as playable. One with a
`waveform` field is a voice message: it gets the microphone glyph and the dot until played. One
without is an audio file, played by the same player, with a waveform computed once it is decoded.

### D3. Opus in Ogg, written by Giza's own Kotlin

- **Mono, 48 kHz, Opus in VOIP mode at about 24 kbit/s, 20 ms frames.** That is about 180 KB a
  minute: a long voice message is a small file, well under the 25 MiB limit.
- **Media type `audio/ogg`.** `MarmotMediaType.canonicalize` drops `;codecs=opus`, so that is what
  goes into the key derivation. The filename is always `voice-message.ogg`: it names no time and no
  device, and it too is bound into the key.
- **The Ogg container is written in `commonMain`:** an `OpusHead` page, an `OpusTags` page whose
  vendor string is fixed and whose comment list is empty, and audio pages with granule positions
  and CRC. Writing it ourselves means no platform recorder adds a creation time or a device name,
  so `MediaSanitizer` has nothing to strip.
- **The codec is per platform, behind one interface:**

| | encode | decode | capture | output |
|---|---|---|---|---|
| Android (API 26+) | Concentus | Concentus | `AudioRecord`, `VOICE_RECOGNITION` source | `AudioTrack` |
| Desktop (JVM) | Concentus | Concentus | `TargetDataLine` | `SourceDataLine` |
| iOS | `AVAudioConverter` to `kAudioFormatOpus` | `AVAudioConverter` from it | `AVAudioEngine` input node | `AVAudioPlayerNode` |

  Concentus is a pure-Java port of libopus, so one dependency covers Android and the desktop.
  Android's own Opus encoder (`MediaCodec`, and `MediaRecorder`'s Ogg output) needs API 29, and
  Giza's `minSdk` is 26.
- **Speed without chipmunks.** Playback runs decoded PCM through a Kotlin port of Sonic's
  time-stretch (Apache 2.0, which ExoPlayer also uses) before the platform's output. So one
  player in `commonMain` keeps the position, the speed and the end of the file, and each platform
  supplies only a PCM sink.

AAC in MP4 was the alternative. Android and iOS record and play it with no codec code of Giza's,
but the JVM has neither an AAC encoder nor a decoder, and the platform recorders write metadata
into the MP4 container. It stays the fallback if Phase 0 finds `AVAudioConverter`'s Opus unusable
on iOS. Then iOS would record AAC, and every platform would have to play both formats.

### D4. Recording, as Signal does it

The microphone replaces send while the text field is empty (the placeholder already does).

- **Press and hold** starts recording, after the permission is granted. The text field is
  replaced by a red dot, the elapsed time and a "Slide to cancel" hint. The phone gives a haptic
  tick.
- **Release** sends. **Slide toward the start edge** past a third of the bar's width cancels, with
  a tick, and nothing is kept. **Slide up** past a lock threshold locks: the finger can lift, and
  the bar shows delete, stop and send.
- **Stop**, in lock mode, ends the recording without sending. The bar becomes a draft with play,
  a waveform, the duration, delete and send.
- **A short press** shows a plain tooltip: "Hold to record, release to send." A recording under
  one second is thrown away with the same tooltip.
- **A cap of 15 minutes**, proposed, at which the recording stops and becomes a draft. At 24
  kbit/s that is under 3 MB. Phase 0 confirms it.
- **The live level** drives the dot's size; with `MaterialTheme.reducedMotion` it stays still and
  the time still runs.
- **Without a gesture.** On the desktop and with a screen reader on, a click or a tap starts a
  locked recording, so nobody has to hold anything. The keyboard reaches every button in the bar.
- **What interrupts it.** An incoming or outgoing call (`CallRuntime`), the app going to the
  background, the audio focus going elsewhere, or the cap: the recording stops and becomes a
  draft. Leaving the chat throws a draft away, with a confirmation if it is longer than a few
  seconds. Recording cannot start during a call.
- **The first time in a chat**, the same disclosure as a file (media D12), and the same
  `hasSentAFileHere` flag: a voice message counts as a file, and the file disclosure counts for it.
- **Nothing touches the disk until the send.** PCM is encoded as it arrives, and the Ogg bytes are
  held in memory: 15 minutes is under 3 MB. Cancel drops them. Send hands them to
  `AttachmentSender` as an `OutgoingFile`, which writes the sender's own copy under `media/files/`
  as it does for any file.

### D5. The transport is the file transport, unchanged

A voice message is sent and fetched exactly as a file is: the torrent when the group allows it,
the chat's file server when the sender chose one, the group's first default endpoint when the
group allows only Blossom (media D6, D8). It is always far under the automatic-fetch limit, so
every receiver fetches it the moment it arrives (media D10), and it is usually playable before
anyone opens the chat.

What is different is how people use it. A person records, sends and puts the phone away. With no
file server, the message then waits for the sender to come back online, where a photo sent the
same way might not be noticed for a while. No new setting answers that; the existing ones do:

- **On Android**, the sender's device keeps seeding while `StayConnectedService` runs.
- **The file server** is still the chat's choice (media D8). The disclosure already says files may
  not arrive while the sender is offline; a voice message's draft bar says so again, in one line,
  in a chat with no file server, the first few times.
- **Phase 8 measures it:** the time from send to playable, peer to peer and through the server,
  and how often a pocketed sender leaves a message unfetched. If it is often, the default in
  media D8 is the decision to revisit, for every file and not for voice alone.

### D6. Playback

- **The bubble** has a play button (48 dp), the waveform, the elapsed or total time, and a speed
  chip. Tapping or dragging on the waveform seeks. The part already played is drawn in the content
  colour, the rest in `onSurfaceVariant`: roles, no alpha.
- **Before the file is here**, the waveform and duration from the tag are drawn in place, the play
  button carries the fetch progress as a ring, and the states are media D13's: fetching, "Waiting
  for the sender to come online" with a retry, unavailable, and a file that did not check out,
  which never plays.
- **One player for the app.** `VoicePlaybackController` lives above the screens; starting one
  message pauses another. When a message ends, the next one plays if it is directly below it in the
  same chat, incoming, and a voice message. A mini player at the top of the chat shows what plays
  when its bubble scrolls out of sight.
- **Speed** is a preference on the device, one value for every chat, as in Signal.
- **Played** is `ChatAttachment.playedAt`, set after two seconds of playback, or at the end of a
  shorter message. It is never sent.
- **Audio focus and routes.** Android requests focus and pauses when it is lost or the headphones
  come out (`ACTION_AUDIO_BECOMING_NOISY`). iOS uses the playback category while playing and
  handles interruptions. The desktop plays to the default output.
- **The thread panel** plays them too, as it already draws files.

### D7. Where the code lives

`giza-core`, the engine, with no Compose:

- `nostr/media/voice/VoiceNoteMeta`: the two fields, written and read with D2's clamps, for
  `imeta` and kind 15.
- `media/audio/OggOpus`: the container, both ways.
- `media/audio/Waveform`: 64 slices from PCM.
- `media/audio/OpusCodec`: `expect` encoder and decoder; Concentus on Android and the JVM,
  `AVAudioConverter` on iOS.
- `OutgoingFile` gains `voice: VoiceNoteMeta?`, and `AttachmentSender` and `AttachmentRekeyer`
  carry it into the tag. A re-key must keep it, or the new message loses its waveform.

`giza-ui`, the screens:

- `ui/platform/audio/`: `expect` `AudioCapture` (48 kHz mono PCM frames and a level) and
  `PcmSink`, beside `MicrophonePermission`.
- `ui/audio/VoicePlayer` (the common player with Sonic) and `VoicePlaybackController`.
- `ui/audio/VoiceRecorder`: the recording state machine, written as a pure reducer from gestures
  and events to states (idle, recording, locked, draft, sending), so it is tested without a
  microphone.
- `ui/composable/widgets/chat/VoiceRecordingBar` and `VoiceNoteBubble`.

No new module. No feature flag: it ships on, where `canSendFiles` is true.

### D8. The data

Schema 80 (`giza` took 76 for room lineage, 77 for per-profile sessions, 78 for the Bluetooth mesh and 79 for group calls while this was built) adds to `ChatAttachment`:

- `durationSeconds: Int?` and `waveform: String?`, as the tag gave them and after the clamps;
- `playedAt: Instant?`;

and to `ChatPreferences` the playback speed, `voicePlaybackSpeed`, 1 by default. The migration adds
the four columns only. `AttachmentRecords` reads the fields off the raw tag,
since marmot-kmp's reference drops them. The sender's own row gets them from the recorder.

## Phases

Each phase is one pull request, protocol and storage before screens.

### Phase 0: this document, and the checks

1. **Interop of the extra fields.** That MDK (White Noise) accepts an `imeta` with `duration` and
   `waveform`, as marmot-kmp and marmot-ts do, and what White Noise shows for `audio/ogg`.
2. **Kind 15.** What Amethyst writes and reads for a voice message in a NIP-17 DM: NIP-A0's
   space-separated `waveform` or quartz's experimental JSON. Use what it reads.
3. **Opus on iOS.** That `AVAudioConverter` encodes and decodes `kAudioFormatOpus` at 48 kHz mono
   on a device, packet by packet, so the Ogg writer can take its output. If not, D3's fallback.
4. **Concentus.** Its Maven coordinates, licence and size; encoding speed on the slowest Android
   phone at hand (the moto g 5G 2024 from media Phase 9) at complexity 5 to 10.
5. **The cap and the bitrate.** Confirm 15 minutes and 24 kbit/s, or replace them.
6. **Platform entitlements.** List what each package needs before it can open the microphone:
   `NSMicrophoneUsageDescription` for `iosApp`, and the macOS desktop package's microphone
   entitlement and usage string, through jpackage. Phase 6 adds them.

### Phase 1: the pure core

- `VoiceNoteMeta` with its clamps; `OggOpus` writer and reader (pages, CRC, granule positions,
  `OpusHead`, `OpusTags`); `Waveform`.
- **Tests** in `giza-core/src/jvmTest`: an Ogg round trip; a page whose CRC is wrong is refused;
  a waveform of silence and of a sine; the clamps at each edge; and a pinned test that
  marmot-kmp's parser still accepts an `imeta` with the two extra fields, so an upgrade that
  starts refusing them fails here first.

### Phase 2: storage and the wire

- Schema 80 and its migration test.
- `OutgoingFile.voice`, written by `AttachmentSender` into the `imeta` tag and the kind-15 tags.
- `AttachmentRecords` reads them, in both schemes.
- `AttachmentRekeyer` keeps them.
- **Tests:** extend `AttachmentSenderJvmTest`, `AttachmentReceivingJvmTest` and
  `AttachmentEpochRaceJvmTest` with a voice message; a White Noise-shaped `audio/ogg` tag without
  the fields records as an audio file.

### Phase 3: the codec and the devices

- `OpusCodec` on all three platforms. `AudioCapture` and `PcmSink` on all three.
- `VoicePlayer`: decode, Sonic, sink, position, speed, end.
- **Tests:** on the JVM, a sine encoded, written to Ogg, read and decoded comes back the same
  length and close in pitch, at 1× and 2×. On Android, one instrumented test records a second of
  silence and plays it back.

### Phase 4: recording

- `VoiceRecorder`'s reducer and its tests: every gesture from every state, the one-second floor,
  the cap, each interruption.
- `VoiceRecordingBar`, replacing the placeholder; permission; the disclosure; the tooltip; the
  view model's `sendVoice`, through `MediaRuntime.send`.
- The house rules: strings in the catalogue in sentence case (`voice_message`,
  `hold_to_record_release_to_send`, `slide_to_cancel`, and the rest), 48 dp targets, motion from
  the scheme, `m3Audit` clean.

### Phase 5: playback

- `VoiceNoteBubble` in `MessageAttachments`, for `audio/*`, with D6's states, in the transcript
  and the thread panel.
- `VoicePlaybackController`, the next-message rule, the mini player, the speed preference,
  `playedAt` and its dot.
- Semantics: the bubble reads as "Voice message, 12 seconds, not played"; the waveform is a
  slider a screen reader can move.

### Phase 6: around the chat

- The chat list's last line and a notification say "Voice message · 0:12" where a file's say what
  they say now. A quoted reply to one says "Voice message".
- Android audio focus and noisy-headphones; iOS session category and interruptions; a call stops a
  recording and pauses playback.
- iOS's `rememberMicrophonePermission` asks through `AVAudioApplication`, now that the usage
  string exists; a refusal says how to change it in Settings.

### Phase 7: later

Each its own pull request, after the rest is on devices:

- a draft that survives leaving the chat;
- raise to ear, through the proximity sensor on Android;
- the mini player across the whole app;
- playback while the file is still arriving, which needs the torrent fetched in order;
- on-device transcription, which no server ever sees.

### Phase 8: devices

The matrix from media Phase 9, with a voice message:

- Giza to Giza, peer to peer, both online.
- The sender records, sends and locks the phone: with `StayConnectedService` on, and off.
- The same through a file server, with the sender offline.
- A group that allows only Blossom.
- A NIP-17 DM, to Giza and to Amethyst.
- A group with White Noise in it.
- A message that expires: the Ogg, the torrent and the server copy go.
- A commit landing during the send: the re-keyed message keeps its waveform.

Measure the time from release to playable on the other side, for each.

## What this does not do

- **No "played" receipt.** Signal tells the sender; Giza's delivery receipts
  ([delivery-receipts.md](./delivery-receipts.md)) say delivered and stop there. A played receipt
  is a statement about attention, and a separate decision.
- **No new kind, and no public voice notes.** NIP-A0's kinds are not used.
- **No transcoding of received audio.** An `audio/*` file in a format the platform's decoder
  cannot read shows as a file, with save.
- **No video messages.**

## Risks

- **Availability is felt sooner.** A voice message is answered in seconds or not at all, and a
  pocketed iPhone seeds nothing. Media D8's default, peer to peer only, is the decision this
  feature will test hardest.
- **Three codec paths.** Concentus on two platforms and `AVAudioConverter` on the third must agree
  on what an Opus stream is. Phase 3's round trip runs on the JVM; iOS needs its own.
- **Fields outside the spec.** `duration` and `waveform` are NIP-A0's, not Marmot's. A client that
  starts refusing unknown `imeta` fields would drop the attachment. Phase 1's pinned test catches
  it in marmot-kmp; others only a device run shows. The fields could go upstream into the Marmot
  spec as optional ones.
- **A voice is a biometric.** It is encrypted like every file, and never written to disk before
  the send. But the receiver keeps it as long as the message lives, as with any file.

## What was built

Six commits on this branch, one a phase, each with its tests.

| Phase | Code | Tests |
|---|---|---|
| 1 | `VoiceNoteMeta`, `OggOpusWriter`/`OggOpusReader`, `Waveform` (`giza-core`) | `VoiceNoteMetaJvmTest` (pins marmot-kmp accepting the extra fields), `OggOpusJvmTest` (CRC check value, fuzzing) |
| 2 | schema 80; `OutgoingFile.voice` through `AttachmentSender`, `AttachmentRecords`, `AttachmentRekeyer` | `AttachmentSenderJvmTest`, `AttachmentEpochRaceJvmTest` (a re-keyed voice message keeps its fields), `VoiceNoteMigrationJvmTest` |
| 3 | `OpusCodec` interfaces, `OpusPacket`, `VoiceRecording`, `OpusPcmSource`, `TimeStretch` (core); `PlatformAudio` with Concentus, `AudioRecord`/`AudioTrack`, Java Sound; `VoicePlayer`, `VoicePlayback` (ui) | `OpusPacketJvmTest`; `VoiceAudioJvmTest`: real Opus at 48 and 16 kHz decodes to its exact length and pitch, 2x halves the time at the same pitch, seeks land, the player plays to the end |
| 4 | `VoiceRecorder.reduce`, `VoiceRecordingSession`, `VoiceComposer` (mic button, lock, bar, draft, dialogs), `sendVoice` | `VoiceRecorderJvmTest`: each state's gestures that change it; `VoiceComposerJvmTest`: a refused send comes back as a draft |
| 5 | `VoiceNoteBubble`, `VoiceWaveform`, `VoiceMiniPlayer`, speed, `markPlayed`, the next-message rule | migration test covers the speed column |
| 6 | chat-list and notification previews, quoted replies, Android audio focus and noisy headphones, calls, `NSMicrophoneUsageDescription` | `ChatRoomLastMessagePreviewTest`, `NotificationContentJvmTest` |

Where it departs from the plan:

- **The codecs live with the devices.** `giza-core` has the interfaces (`OpusEncoder`,
  `OpusDecoder`, `OpusCodecs`) and everything pure; Concentus sits in `giza-ui`'s `androidMain` and
  `jvmMain` beside capture and output, in one file copied into each, since no source set is shared
  by the two alone. The engine never needs to encode.
- **The encoder's lookahead is flushed.** Without silence after the last frame, the last 6.5 ms of
  every recording stayed inside the encoder; `VoiceRecording.finish` pads until the stream covers
  the recording plus the pre-skip, and the granule trims the padding.
- **Concentus at complexity 5**, until Phase 0's check 4 measures a slow phone.
- **Android records from `MIC`**, with the platform's noise suppressor and gain control where they
  exist, rather than `VOICE_RECOGNITION`.
- **Kind 15 writes NIP-A0's space-separated waveform**, the same as the `imeta` field, until check 2
  says what Amethyst reads.
- **Speed is kept per identity** in `ChatPreferences`, beside the link-preview setting, rather than
  once per device.
- **The next-message rule** follows the chat's attachments in time: when one ends, the next
  attachment plays if it is someone else's voice message, here, and unplayed. A text line between
  the two does not stop it.
- **The mini player is the chat's**, and leaving the chat stops playback.
- **D5's extra line on the draft bar** was not built; the disclosure before the first voice message
  says files may not arrive while the sender is offline.
- **Only Ogg Opus plays in place.** Other audio, an MP3 or another client's M4A voice message,
  is a file to save (`ChatAttachment.isOggOpus`). A file that is not what it claims fails in the
  bubble and nowhere else: the reader refuses empty packets, more than 180,000 packets, a stream
  with no end page and a granule past what the packets hold; a packet Concentus rejects is
  `Malformed`; and the playback loop catches everything but cancellation.
- **A refused send comes back as the draft**, even when it comes back during the next recording:
  it waits until the composer is idle. A draft does not survive the composer leaving (a rotation,
  another chat), which is Phase 7's.
- **Source-compatible, not binary-compatible.** `OutgoingFile`, `AttachmentCrypto.imetaTag`,
  `NotificationContent.build` and `lastChatMessagePreviewText` gained defaulted parameters, so the
  ABI dumps drop their old JVM signatures. A host compiled against an earlier build recompiles;
  civil.ist builds from source in CI.
- **iOS has no audio yet.** `platformAudio` is null there, so the microphone is not offered and a
  voice message shows as a file to save. The usage string is in `Info.plist` for calls.

Still open: Phase 0's checks 1 to 5 (MDK, Amethyst, iOS Opus, Concentus on a slow phone, the cap and
bitrate), Phase 7, and every device run in Phase 8.
