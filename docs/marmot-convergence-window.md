# The convergence window survives a restart

On 31 December 2026 the test phone's Giza (three groups) and civil.ist (one group) were each on a
branch of their own. Every group event since had come back `UndecryptableOuterLayer`. The only
events whose outer layer opened were the phone's own messages echoing back, so the group couldn't
read what it sent either. Nothing in the app could bring it back. This note is the first fix.

## What went wrong

marmot-kmp settles a fork (two commits against one epoch) by replaying both from the parent they
share and keeping the branch every member's comparison picks. The parent, the commits that joined
it and the contests already decided are the *convergence window*. The library saves it through
`MlsGroupStateStore.saveConvergenceWindow`, and says what happens when a store doesn't
(`RetainedConvergenceWindow.kt`): a restarted client holds only its tip, so the competitor of its
last commit "authenticates against nothing it retains", is read as an echo, "and the group stays
split for good".

The hidden device group's store saved its window. Ordinary rooms' `RoomMlsGroupStateStore` didn't:
until #229 it inherited the interface default (`false`, nothing kept), and #229 kept it in a map
that died with the process. Android kills these apps all the time (both were killed in the hour
before the logs were taken). So a fork whose second half arrived after the next launch, which on a
phone is most forks, split the device off for good.

#227's leaf-refresh pump made forks common. Every member commits into every room 3 seconds after
launching a new build, so members upgrading within hours of each other commit against the same
epochs. The relays show three such bursts across all three Giza groups that evening.

## The fix

| | |
|---|---|
| table | `MarmotConvergenceWindow(chatRoomId, record)`, schema 80 by `AutoMigration(79, 80)`. One row per room, foreign key to `ChatRoom` on delete cascade |
| record | the library's encoding, opaque, validated by `DeviceGroupStores.validateConvergenceWindow` before it is stored. A record that doesn't decode is declined, not stored |
| at rest | XChaCha20-Poly1305 under the database DEK (`EncryptedMarmotConvergenceWindowDao`), and in `DatabaseSecretMigration.BLOB_TABLE_SPECS`, so a plaintext row fails the open-time checks |
| writes | inside `withMonotonicStateAdvance`, as the device group's window and every other MLS secret are, once per commit |
| goes with the state | `RoomMlsGroupStateStore.delete`, the engine's leave, the pre-Welcome snapshot revert, and the rollback quarantine |

The window holds the private state of up to `max_rewind_commits + 1` epochs. That's why it's
encrypted, and why it's deleted wherever the room's state is. A window left one commit behind by a
crash is harmless: on restore the library uses it only if it ends at the state the room restored to.

**Tests.** `ConvergenceAcrossRestartJvmTest` applies one half of a fork, rebuilds the engine as a
relaunch would, delivers the other half, and checks the app settles on the same state as an
observer that saw both in one process, and that the observer reads what it sends next. It also
checks the window goes when the state does. `DatabaseSecretEncryptionJvmTest` R12 covers the row on
disk.

## Not fixed here

- **A device already split stays split.** The window only helps forks still open when it was
  saved. The phone's four groups need an admin to remove and re-add it.
- **A way back.** Nothing yet notices a run of outer-layer failures, holds outbound messages, and
  asks an admin to re-add the device.
- **The leaf-refresh pump** still commits before catch-up sync finishes, with no jitter.
- **civil.ist** pins giza-kmp from before #227 and #229, and needs this too.
