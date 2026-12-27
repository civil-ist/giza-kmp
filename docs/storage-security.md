# Storage security

This is the current storage contract at `27fb609e`, written on 2026-12-18. It separates two
independent version tracks that are easy to conflate: **Room schema migrations**, which change
SQLite tables and columns, and **GZE encryption generations**, which change how secret-bearing
columns are protected and authenticated. A Room migration does not itself prove that a value was
encrypted, and a GZE marker does not describe the table schema.

The central rule is that logical row deletion is not necessarily physical erasure. In WAL mode a
deleted or overwritten value can survive in a WAL page image until a truncating checkpoint. Only
the paths explicitly named below wait for verified storage scrubbing.

## Version tracks

### Room schema

`GizaDatabase` is at **version 73**. The recent migrations are:

| Migration | What it adds |
|---|---|
| 61→62 | `ChatMessageRecipient`, with delivery-recipient backfill |
| 62→63 | stored-secret tables and `DkgSession.origin`; `GroupSignedEvent.signerKeyId` |
| 63→64 | `ChatReaction` for NIP-25 kind:7 reactions |
| 64→65 | nullable `ChatMessage.replyToEventId` for inline quoted replies |
| 65→66 | `GroupDmScrubJob`, the durable Group DM expiry/admin-removal ledger; nullable `GroupDmWrap.rumorId`; and `GroupDmMessage`'s primary key changing from `rumorId` to `(chatRoomId, rumorId)` |
| 66→67 | encrypted, room-independent device-group state and upstream snapshots |
| 67→68 | `DeliveryReceiptSetting`, `DeliveryReceiptAsk` and `DeliveryReceiptOwed` for Marmot delivery receipts |
| 68→69 | `ChatLinkPreview`: sender-provided link preview stored per rumor (`marmotInnerEventId` / `giftWrapPayloadId`) |
| 69→70 | `ChatPreferences`: per-identity link preview preference and one-time notice dismissal |
| 70→71 | `ChatAttachment` for files in chat, and `ChatRoom.blossomServerUrl` |
| 71→72 | `MediaCleanup` and `TorrentCleanup`, and `ChatAttachment.blossomServer` / `removalStartedAt` (manual: `MIGRATION_71_72`) |
| 72→73 | `CallPreferences`: per-identity who-can-call setting and STUN/TURN servers; the TURN credential is the relay's, kept as a setting, not a GZE-encrypted secret |

Existing Group DM messages are enrolled into the v66 scrub ledger by the sweeper. The stored-secret
feature therefore arrived at **62→63**, not the delivery recipients' v62 migration.

### GZE encryption generations

The database `PRAGMA application_id` records the encryption generation:

| Marker | Meaning |
|---|---|
| `GZE1` (`0x475A4531`) | legacy v56 marker |
| `GZE2` (`0x475A4532`) | base v57+ encrypted-secret format |
| `GZE3` (`0x475A4533`) | current format: GZE2 plus Group DM rumor and partial encryption |

The GZE3 delta is exactly two text columns:

| Table.column | Row key bound into AAD |
|---|---|
| `GroupDmMessage.rumorJson` | `chatRoomId:rumorId` |
| `GroupEcdhPartial.partial` | `roundId:participantId` |

The already-encrypted `GroupConversationKey.conversationKey` remains bound to `chatRoomId:peer`.
The new columns are additional to GZE2's existing secret coverage; GZE3 is not a different Room
schema number.

## Cipher envelope and associated data

`DatabaseSecretCipher` provides authenticated column-level encryption with:

- a **32-byte database DEK**;
- **XChaCha20-Poly1305**, with a fresh **24-byte random nonce per write** and a **16-byte tag**;
- raw envelope `version-byte(1) ‖ nonce(24) ‖ ciphertext-and-tag`;
- text storage as **`giza-aead-v1:` + Base64(raw envelope)**;
- binary storage as **`GIZAENC1` + raw envelope**.

The AAD starts with the exact domain string **`giza-db-secret-v1`**, followed by length-prefixed
UTF-8 table, column, and row-key fields. The implementation uses `Buffer.writeInt(length)` before
each field. This binds ciphertext to its table, column, and row, preventing offline transplantation
or undetected modification. Decryption rejects missing prefixes/magic, malformed Base64, truncated
envelopes, unsupported versions, and authentication failures without including plaintext or key
material in errors.

## GZE2→GZE3 migration and rollback barriers

The Group DM upgrade runs only after the DEK and monotonic state have been authenticated.

- On a GZE3 database, any plaintext Group DM secret row is rejected. Existing ciphertext is checked
  against the active DEK. If GZE3 was stamped before a crash but its platform completion anchor was
  not recorded, the anchor is repaired without re-encrypting rows.
- On a GZE2 database, an already-recorded GZE3 anchor makes the apparent downgrade fail closed.
  Mixed plaintext/encrypted Group DM rows and malformed encrypted rows are rejected. Existing
  ciphertext is authenticated before plaintext rows are migrated.
- After migration, storage is scrubbed with checkpoint→`VACUUM`→checkpoint, `application_id` is
  stamped GZE3, and only then is the platform completion anchor recorded. Consequently GZE2 plus a
  valid GZE3 anchor is always treated as a hostile downgrade.

The platform anchor is part of the rollback barrier, not a substitute for authenticating the rows.

## Group DM two-stage scrub ledger

`GroupDmScrubJob` is keyed by `(chatRoomId, rumorId)` and can retain `wrapId` and
`signingSessionId`. Its fields encode durable work rather than a single delete:

- `reason`: `EXPIRY` or `ADMIN_REMOVAL`;
- `generation`: an optimistic claim counter;
- `artifactsDeletedAt`: visible content and signing artifacts are gone;
- `storageScrubbedAt`: verified storage scrubbing has completed.

A worker claims a job by incrementing `generation`, so a concurrent worker cannot complete the same
claim. For a signing-backed message, a nonterminal session is failed, seal ciphertext is blanked in
`FrostSigningItem.unsignedEventJson`, Group DM proposals are sanitized, and `GroupSignedEvent`
seals are deleted. Transport is sanitized and legacy/duplicate wraps are attributed or blanked.
Admin-removal jobs also cover room-wide conversation keys, messages, wraps, rounds, and partials.

Only after those steps can `artifactsDeletedAt` be recorded and the job become ready for storage.
`storageScrubbedAt` is written only after verified checkpoint→`VACUUM`→checkpoint succeeds. A
failure leaves the job pending. Durable job and terminal markers also fence record creation, wrap
writes, retries, and replayed signing proposals after erasure.

This two-phase barrier is specific to Group DM expiry and admin removal. Ordinary payload and inbox
row deletion must not be described as providing the same verified physical-erasure guarantee.

## Stored-secret generation-CAS cleanup

`StoredSecret` and `StoredSecretRecovery` each carry `walScrubPending` and a monotonic
`walScrubGeneration`.

- Reveal atomically closes the recovery, deletes its partials, and advances the scrub generation
  before the post-commit WAL scrub. The revealed plaintext remains only in the caller's memory.
- Hide/forget and cold-start `resumeCleanup` repeat interrupted partial deletion and closure, then
  retry the scrub. Terminal DEAL copies are sanitized and their rebroadcast is suppressed.
- Pending markers are cleared only by compare-and-swap against the expected generation. An older
  scrub completing late therefore cannot clear a newer erasure obligation.

These are durable deletion and replay fences, not a claim that immutable Kotlin strings or private
key objects are securely overwritten in memory.

## Durable FROST publication markers

`FrostSignerMessage` is a durable publication marker. Before publishing a coordinator message,
`hasPublishedCoordinatorMessage` checks that marker first. If a payload is still queued, it
backfills the marker and reports the message as published. Once an expired payload has been swept,
a later room resume cannot treat its absence as proof that the message never went out and publish
it again.

This marker is separate from inbound tombstones and event-id collision handling: it governs local
post-sweep replay of a coordinator's own outbound message.

## Verified checkpoint and `VACUUM` behavior

`secure_delete` can clear freed content in the main database's pages, but WAL frames can retain an
older whole-page image. `scrubFreedPagesVerified` therefore runs `PRAGMA wal_checkpoint(TRUNCATE)`
and accepts success only when `busy == 0`, `log <= 0`, and `checkpointed <= 0` (with the documented
non-WAL/in-memory result also accepted).

- Default bound: **five attempts**, with **25 ms × attempt** delays between attempts: 25, 50, 75,
  and 100 ms.
- Calling inside an active Room transaction records `pendingWalScrub` and returns false so the
  caller can flush immediately after commit instead of illegally checkpointing in the transaction.
- Group DM verified scrub uses the same bound and delays for
  checkpoint→`VACUUM`→checkpoint. Failure leaves both the job and `pendingWalScrub` outstanding.
- GZE3 migration uses the same physical sequence before stamping its marker and anchor.

Any broader statement that every deleted row is immediately and verifiably erased from every SQLite
side file is stronger than the current implementation. The guarantee belongs to the explicit
verified scrub paths above.
