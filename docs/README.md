# Giza docs

Notes on the parts of this app whose behaviour is not recoverable by reading the
code alone — where the reasoning lives in a protocol, a failure mode that is
silent, or a decision that looked arbitrary and was not.

Most of them were written while the app was Bennu, before the fork, and they say so where it
matters: a decision taken in Bennu was taken in Bennu. Source paths in them point at
`mobi/giza`. Strings spelled `bennu/…` in their formulas were derivation tags the fork kept on
purpose ([giza-rebrand.md](./giza-rebrand.md)); every one was a wallet's, and they appear only in
the [retired](./retired/) notes now.

| document | covers |
|---|---|
| [shared-key-ceremony.md](./shared-key-ceremony.md) | ChillDKG over NIP-17: the rounds, the approval gates, the chat transcript, participant ordering |
| [shared-key-derivation.md](./shared-key-derivation.md) | deriving further keys from the group's threshold key with FROST tweaks — why not BIP32, why no chain code, and the one rule that must not be broken |
| [subgroups.md](./subgroups.md) | a group making another group — the four ceremonies, what the parent's signature actually covers, and why the child's key is fresh rather than derived |
| [confederation.md](./confederation.md) | a group made of groups: a phased plan, built behind a flag that is off in release but for its device run and the room's governance. Agreeing to form (Part A), the key ceremony and room (Part B), and the confederation signing its profile, posts and charter (Part C). Groups with a public nostr profile propose, accept or reject a confederation in public, an acceptance carries the group's admins sealed to the coordinator in a way every signer recomputes, and the confederation's DKG and Marmot room follow. Covers why the public events are regular kinds, why nothing can be encrypted from or to a group's npub, how the coordinator is kept from substituting a roster, and why everything after the agreement waits on upstream publishing the distributed rounds. Its coordinator and its public statements have since been replaced (confederation-without-coordinator.md) |
| [confederation-without-coordinator.md](./confederation-without-coordinator.md) | a confederation nobody coordinates: a phased plan, built but for its device run and behind flags that are off in release. The proposal and every answer travel as NIP-17 messages between the groups' NIP-4E inboxes, each sealed by its group's quorum, so every admin of every group reads every admin list and computes the outcome, and the key ceremony derives its room and session seed and computes the coordinator's broadcast on every device. Covers why a group could be the DKG's coordinator and does not need to be, why the admin lists stop being a payload encrypted to one person, why a confederation names at most twelve groups, how a group that says different things to different groups is caught, and who makes the confederation's room when nobody is in charge |
| [confederation-profile.md](./confederation-profile.md) | a formed confederation's nostr profile, decided by its groups: a phased plan, built but for its device run and behind flags that are off in release. The confederation gets its own screen, reached from each member group's screen, and an edit there is a statement by the editing group, sealed by its quorum and sent to every member group's inbox, which the others endorse or object to by their own quorums. Once `T` groups have endorsed, each group's signed voucher is a role holder's consent, so the confederation signs and publishes the profile with nobody asked again. Covers why the rule is `T` of `N`, why a transferable voucher is needed beside the non-transferable seals, who starts the signing, and how the confederation's room and the key ceremony's room come to say what they are |
| [confederation-room-removal.md](./confederation-room-removal.md) | taking away the confederation's own Marmot room: a phased plan, built but for its device run and behind flags that are off in release. A role holder's signing messages go into their own group's room, each group's admins carry them between groups through the inboxes, one at a time in order, and the posts, charter and signing attempts the room offered move to the confederation's screen. Covers why the nested signing still has to cross between groups every round, why each message becomes a signed event so it can be carried, why a demoted founder keeps signing and a removed one stops, and dropping the rooms already on devices while refusing a Welcome back into one |
| [confederation-dkg-without-nip17-room.md](./confederation-dkg-without-nip17-room.md) | a report, since implemented by the plan below: whether a confederation can be formed without the NIP-17 room its key ceremony runs in, with the rounds carried between the groups' inboxes and each group's admins coordinating in their own room. Finds that it can, over the bridge signing already uses, since every person in the ceremony is an admin who reads their group's inbox and every step is rebuilt from stored messages. Covers why a group can carry its admins' dealings but never combine them, the three ways to move a round and what each costs, the size of a dealings round against NIP-44's and a relay's limits, the fallback when a group's carriers are away, and a founders' chat that shares the ceremony room's id |
| [confederation-dkg-inboxes.md](./confederation-dkg-inboxes.md) | the phased plan for the report above, built but for its device run and behind flags that are off in release: the confederation's key ceremony moves off its NIP-17 room onto the groups' rooms and inboxes, carried by each group's admins as signing already is. Covers the ceremony envelope (30379) and why it is its own kind, the bridge's second scope keyed by proposal so carriers need not have joined, envelopes split by bytes, schema 54, the join that needs the group's inbox key, and a migration that removes ceremony rooms without taking a founders' chat that shares their id |
| [confederation-proposals.md](./confederation-proposals.md) | everything a formed confederation signs -- its profile, its posts, its charter -- decided by its groups the way its profile already was, behind flags that are off in release. A post or the charter is a 9435 like a profile change, endorsed or objected to by each group's quorum, and signed with nobody asked once `T` groups have vouched; the per-person approve and decline, and the Signing screen, are gone. The confederation's screen lists them all as Proposals |
| [confederation-upstream.md](./confederation-upstream.md) | the work below Giza that unblocks the confederation's Parts B and C: a phased plan, not built, across secp256k1-zkp, secp256k1-kmp and bitcoin-kmp. Covers why the one-process DKG and signing cannot simply be exposed step by step (the coordinator derives everyone's key state, acknowledgment is signed before the share is stored, nonce randomness is derived from the session id), why every DKG step can stay stateless, the storage contract a device follows, and Prefractal as an all-groups-must-sign path that needs no upstream work |
| [automatic-key-ceremony.md](./automatic-key-ceremony.md) | joining is the only approval: a phased plan, built but for its device session, that makes a key ceremony run by itself after a member joins. Covers why contributing and confirming were never decisions a person could add to, the resume sweep that replaces the tap, the coordinator's follow-up steps and the one key state a device can sign without asking, and why abandon stays |
| [ceremony-creation.md](./ceremony-creation.md) | one place to start a key ceremony — how joining a subgroup's ceremony opened a second one for the parent room, the screen that showed a ceremony and offered to start one in the same button, and the removal of the nip30303 documents, whose kinds collided with the ceremony's, leaving the member chronicle with nothing to carry and nothing to say |
| [nip17-multiple-ceremonies.md](./nip17-multiple-ceremonies.md) | the same people making more than one group: a phased plan, built except for its device run. A second group over the same members used to land in the first one's NIP-17 room, find its finished ceremony and hand that back; now each group is its own named ceremony in that room, and the room's details list them. Covers why the NIP-17 room is where a group's ceremony is held rather than the group, the fold that blocks a second ceremony and the one that should replace it, why a second ceremony must carry its own name, why the room is not renamed, why one host key per member across ceremonies needs a test before anything relies on it, and the half-dozen reads of "the room's ceremony" that pick the newest |
| [frost-batch-signing.md](./frost-batch-signing.md) | signing several events in one ceremony — why one nonce can never cover two messages, and the phased schema, wire and UI work that follows from it |
| [frost-session-resend.md](./frost-session-resend.md) | asking the members who never got a signing proposal to look again — why a proposer can repeat only what it wrote, why a member's availability signal needs no repeating, and the one half that has to come from the silent member's own device |
| [frost-share-refresh.md](./frost-share-refresh.md) | giving every member a new share of the same group key, phased and built behind a flag that is off in release — why enrollment cannot rotate a share, the zero-sum refresh that can, what a rotation protects against and the two things it never can, and re-enrollment as the repair that brings back the members a refresh left out |
| [rotate-shares-single-approval.md](./rotate-shares-single-approval.md) | taking part is the only approval: a phased plan, built but for its device session, that makes a share rotation run by itself after a member agrees to take part. Covers the three asks a recipient gets today, why storing the new share was never a decision, the one key state for a new generation a device can sign without asking, and the abandon a member loses once nothing is left to approve |
| [marmot-membership.md](./marmot-membership.md) | how members join an MLS group, and the epoch race that makes a missing member look like a successful invite |
| [member-chronicle.md](./member-chronicle.md) | handing a member added after the work was done the group's signed record — why the events are not on the wire at all, and why the room's id is enough to verify them |
| [marmot-direct-messages.md](./marmot-direct-messages.md) | a one-to-one message inside a group as a stock NIP-59 gift wrap — what its MIP-03 carve-out costs, why the sender cannot read their own, and the one query that would broadcast it |
| [mls-skipped-keys.md](./mls-skipped-keys.md) | why a group event that arrives a moment late was dropped for good, which flows triggered it, the fix as it landed in mls-kmp, and the one word of the diagnosis that was wrong |
| [long-running-sync.md](./long-running-sync.md) | the chat subscriptions that stay open instead of pulling once per screen — why the request queue could not simply hold one, and how the group filter follows the room list |
| [notifications-and-background-sync.md](./notifications-and-background-sync.md) | notifications, and the background sync they need: a phased plan, built on Android and desktop but for its device run, written but not compiled on iOS, with the background half behind a flag that is off in release. Read state per room, then notifications for as long as the process lives, then a bounded background pass on WorkManager, BGTaskScheduler and the desktop tray. Covers why notifications come from the table rather than the wire, why the cursor is a row id and never a timestamp, why the object graph has to leave the composition first, what each platform can honestly offer, and real-time push (MIP-05) as the owner's decision rather than a phase |
| [disappearing-messages.md](./disappearing-messages.md) | every NIP-17 message Giza sends expires, a day by default: a phased plan, built but for its device run and not behind a flag. What a person writes follows their policy, which they can change for everything or one conversation; a ceremony's rounds always expire, after a floor their protocol can live with, and leave the device only once their session is done. Covers why the seal stays untagged though quartz tags it, why the wrap's expiry is pushed later at random, how a payload's wraps and seals are deleted with it and never before it, the room a cascade would have taken with its first message, and what a group signs when it sends |
| [dead-code.md](./dead-code.md) | code in the sync and relay stack that nothing calls, why each piece is still there, and which of it is a bug rather than a leftover |
| [nsec-sign-in.md](./nsec-sign-in.md) | signing in with an existing nostr key — why an nsec can never have a wallet behind it, the ten call sites that make it small, and the sign-in machine that was already built and unreachable |
| [npub-sign-in.md](./npub-sign-in.md) | signing in with only a public key — what a key that cannot sign can still see here, why that is a preview rather than a browser, and the four decisions the word settles |
| [multiple-profiles.md](./multiple-profiles.md) | several profiles on one device — why a profile is a credential and a seed is a wallet attached to one, why a switch is a restart rather than a swap, the two entrances the app lacks, and the inbox a switch would silently lose |
| [recovery-code-v3.md](./recovery-code-v3.md) | backing a new profile with a nine-block v3 recovery code instead of twelve words — planned, not built. Covers why the code's 32-byte key is BIP39 entropy so that every code is also a 24-word NIP-06 phrase, why its words go in `seed.dat` and the code in a file of its own, why a typo is suggested and never applied, and why restoring ships before generating |
| [jvm-target.md](./jvm-target.md) | what desktop support cost, phased — why the native chain was already done, why an empty source set in our phoenix fork was the real blocker, and why DAO tests need none of it |
| [npub-profile-preview.md](./npub-profile-preview.md) | showing the person before a direct message is started from a pasted npub — why the preview is a screen keyed by public key, what "found" means when a row can be a placeholder, and the phase that makes the button honest about a key package that never comes |
| [material-design-conformance.md](./material-design-conformance.md) | what the M3 foundations actually require, measured against all 43 screens — the colour pairing that renders the app's own proposals invisible, and eight phases that put the decisions back in the theme |
| [marmot-v2.md](./marmot-v2.md) | bringing the group layer onto the Marmot current profile after the quartz 1.15.2 bump — the nine rules that reach this app, why the room's id and the routing id have to become two values, nine phases from reading both profiles to publishing before applying, the rollout that put new rooms on the current profile and retired the legacy KeyPackage slot, and the one fork the library cannot yet settle |
| [marmot-kmp.md](./marmot-kmp.md) | moving the group layer off quartz's engine and onto marmot-kmp, mls-kmp and crypto-kmp — why staying on quartz 1.15.2 is staying on an engine that left, the 228 import lines and the one rule that places all but two of them, the group state on a device that must still open afterwards, nine phases that put the swap in one commit and the evidence around it, how often this app persists a group once a sent message no longer rewrites it, and the schema change that followed, opened from the version the app ships |
| [quartz-mls-marmot-update.md](./quartz-mls-marmot-update.md) | moving quartz, mls-kmp, marmot-kmp and crypto-kmp to their newest releases, phased and built but for a mac and mls-kmp 1.4.0's release — why almost nothing the app calls has changed while the way the build reaches them has (Nostr + Blossom through Magpie, none of it on Maven Central), the go/no-go that is the owner's, marmot's own pins first and the newest second, and the lock that has to be written on a mac before it can be frozen |
| [dependency-update.md](./dependency-update.md) | moving everything else in the catalogue to its newest stable release, phased and built but for a mac, devices and pushing the submodule branches — why the libraries go first and need no newer Kotlin, why AGP and Kotlin can only move down the whole submodule chain at once, the material3 alpha that was built for an older Compose than the app's, and what has to keep opening on a device afterwards |
| [giza-wallet-removal.md](./giza-wallet-removal.md) | taking every wallet out of Giza, phased and built but for moving off the wallet library (7b). Covers why a Giza member declines a Bennu peer's wallet proposal instead of ignoring or signing it, why the wallet's kinds are retired rather than freed, why a recovery phrase stays as a key backup that has to derive the same npub and id byte for byte, and why the threshold crypto keeps the build tied to the wallet library until the last phase |
| [group-nostr-profile-and-posts.md](./group-nostr-profile-and-posts.md) | bringing back the group's nostr profile and its posts, ported from Curare, phased and built but for its device run: why it is a port and not a revert of `b21f4c4d`, what Giza does today with a peer's kind:0 or kind:1, why relay lists stay out, why the group's lightning address is kept but never offered, why a broadcast never writes a `NostrEvent` row and sends nothing but those two kinds, and declining what no reader would show |
| [group-inbox.md](./group-inbox.md) | a group that can be written to privately: a phased plan, built but for its device run and behind a flag that is off in release, for NIP-4E on a group's npub. A ChillDKG ceremony at threshold 1 leaves every admin holding the same inbox key, the group announces it in a signed 10044, admins read the NIP-17 messages sent to it, and a reply is a batch of seals the quorum signs before the proposer's device wraps and sends them. Covers why the key is its own ceremony and never a signing key, why the proposal hides the reply from members who are not admins, what every signer checks before signing a seal, and the rotation on every admin change with what it cannot undo |
| [group-threshold-ecdh.md](./group-threshold-ecdh.md) | a group that sends and receives NIP-17 direct messages at its own npub, with stock NIP-17 on the wire: built behind `ExperimentalFeatures.groupDirectMessages` (Phases 0 to 10), not yet run on devices. The admins' shares compute ECDH together, so no device ever holds the group's key and the conversation key is the one any NIP-44 library would derive. Covers the tweak signs the npub's derivation puts into the arithmetic, the proof every partial carries, why partials go only to current admins (so a removed admin is cut off at once), why a device multiplies only by a key whose owner has signed something, why reading asks nobody and writing asks the quorum, and how it compares with a NIP-4E inbox key |
| [giza-app-icon.md](./giza-app-icon.md) | the sphinx icon on iOS, desktop and in the app, phased and built but for the checks on a mac, a phone and Windows — one master SVG and one generator for every raster, why the iOS light icon must carry no alpha channel, why its dark icon is transparent and its tinted one grayscale, the desktop installers and window that show Java's icon today, and why the mark's cutouts need no fill rule |
| [member-admin-promotion.md](./member-admin-promotion.md) | making a member an admin and back, phased and built, promotion with a share and demotion with a refresh under the experimental enrollment, under three rules: every admin holds a share, every commit in a keyed room is a proposal until the group's threshold signature is on it, and a robust group keeps at least three admins. Covers why the commit rides inside the group's signature and the rule inside the group's state, which lets every device refuse an unsigned commit with the libraries as they are, why a member's own leave stays exempt, and why a removed admin comes back as an admin when re-invited today |
| [admin-change-rotation.md](./admin-change-rotation.md) | an admin change carries its rotation with it: a phased plan, built but for its device session, in which the rotation that follows removing an admin, and the one before a first promotion, asks nobody, because the group's signature on the change already decided who is withheld, and in which admin changes and rotations take turns. Covers the five ways the two overlap today, a removed admin who keeps a live share among them, and the one check a device makes to take part unasked |
| [member-row-actions.md](./member-row-actions.md) | every member row but your own offers every action that applies to that member, and an action you can't take now opens a screen saying what stands in the way and what would change it — phased and built. Covers the twelve reasons an action is refused today, why an unavailable item is marked rather than disabled, and why the explanation screen recomputes its reason instead of carrying it |
| [giza-rebrand.md](./giza-rebrand.md) | forking Bennu as Giza under `mobi.giza` — what carries the name, what must not be renamed and why, why the desktop data directory changes first, and how the fork keeps merging from Bennu |
| [robust-group-admins.md](./robust-group-admins.md) | making every founding member of a robust group an admin of its room, on every device -- phased and built. Covers why the ceremony's participants are the founding set, the Welcome that flags no admins, the joiner's check against the ceremony it took part in (since removed), and finishing an invite that partly failed |
| [remove-convenient-groups.md](./remove-convenient-groups.md) | every group a member makes is robust -- phased and built. Covers why a one-to-one chat is not a group yet takes no new members, why the three-member floor moves to the member picker rather than down to 2-of-2, the quorum rules that outlive `ChatRoomType`, and why a Bennu peer's convenient group is still joined |
| [group-name-prefix.md](./group-name-prefix.md) | a group's name starts with `&` rather than `#`: a phased plan, built, and superseded by group-name-braces.md, which draws the mark instead of storing it. Covers why `#` collides with hashtags in this app, the one idempotent rule that accepts both marks and writes `&`, why rooms that already exist are renamed on each device rather than by a commit their quorum would have to sign, the v52 migration, why a certified name is normalised where it is shown but left verbatim where somebody is asked to sign it, and why `&` goes on the wire too, where Bennu peers see it, which the owner decided |
| [group-name-braces.md](./group-name-braces.md) | a group's name is drawn as `{name}` and a confederation's as `{{name}}`, both stored bare. Built, phases 0-6, but for its device run. Why a confederation's signed name is never normalised, because two checks compare it byte for byte. Also: a phased plan, proposed and not built. Covers why the mark is cosmetic and not data, the split into `bare` for storage and `display` for drawing, every read of a room's subject sorted into drawn or logic, why braces are drawn first and storage changed after, the v55 migration that strips the old `&`, what Bennu and older Giza see once the bare name goes on the wire, the subgroup field framed in braces, and why a stored sentence carries the braces while no name column does, all three decided by the owner |
| [remove-founding-admins-card.md](./remove-founding-admins-card.md) | taking out the "Founding members aren't admins" card, its repair and the Welcome line behind it -- phased and built. Covers why a founder missing from the policy stopped meaning a fault once admins could be demoted, why the check cannot be taught the difference, and why the retired caption type stays |

Start with the ceremony if you are new to this area; the Marmot notes all assume it.
Read the skipped-keys note before debugging any "the other device never got it"
report — it is silent, and it looks like every other kind of delivery failure. The
resend note is the recovery for it on a signing session, and says which delivery
failures a resend repairs and which heal on their own. The
sync note stands alone, and the dead-code inventory reads as a follow-up to it. The
batch-signing note is a phased plan that has been built: read it after the
derivation note, whose one rule is the same one it is built around. The member
chronicle note is a phased plan that has been built and now carries nothing --
the document kinds it was for are gone -- and reads as the membership note's
unanswered half: what a member who joins late can be given, and the one thing
they cannot. The
jvm-target note is unrelated to all of them: it is a build and packaging story.
The subgroups note is a phased plan that has been built; it assumes both
shared-key notes and reads as the ceremony's second half — what a group does
once it has a key, and what it can say about a group that does not yet.
The Material Design note is a phased plan that has not been built, and is the
only one about what the app looks like rather than what it does; read the
jvm-target note first if you want to know why its adaptive-layout phase exists.
The nsec sign-in note is a phased plan that has been built; it inherits the
key-storage decision from the jvm-target note and drives the navigation state
machine `NavigationViewModel.processLocalAccount` implements, so read it with the
code open, and read its table of where the build chose differently first.
The npub sign-in note is a phased plan that has been built, and reads as that
plan's out-of-scope note answered: it takes the `Identity` type and the sign-in
machine as given and asks what an identity with no secret is for, before it asks
how to build one; read its table of where the build chose differently first.
The multiple-profiles note is a phased plan that has been built, and reads as the
third of the sign-in notes: it asks what happens when the device holds two
identities, and its first phase changes one rule the other two share — a seed's
key becomes a credential like any other — so read it with `StoredIdentity.merge`,
`SovereignWalletViewModel.switchToIdentity` and the startup screen open, and read
its table of where the build chose differently first.
The npub profile preview note is a phased plan that has been built, and is the
smallest of the plans: it changes the entrance to the direct-message flow and
nothing past it, so read it with `StartDirectMessageToNpubOrNip05Dialog` and
`ChatRoomMessagingViewModel.initiateNewChat` open, its four decisions before its
four phases, and its table of where the build chose differently first.
The Marmot v2 note is a phased plan that has been built, and is the largest of
them: it assumes the membership and derivation notes, takes the quartz 1.15.2 bump
as its Phase 0, and is ordered so that the phases that reach other clients come
before the ones that make the app's forks settle the way theirs do; read its table
of nine rules and its two constraints before any phase, and its table of where the
build chose differently before any of the code -- its first row, that a room's
profile picks its pipeline, is the shape of everything that follows, and its last
is the one fork the library cannot yet settle.
The marmot-kmp note is a phased plan that has been built, phases 0 to 9, and reads
as the Marmot v2 note's Phase 0 come round again: quartz took the engine out, so
the version the v2 work was built on is the last one that has it. Read the v2 note
first — this plan happens entirely on the current-profile side of its first row —
and read this one's two constraints before any phase: the group state already on
devices is what decides whether the move can ship at all, and Phase 4 is where it
is measured rather than argued. Phases 8 and 9 were not in the plan as written and
are the pair to read if you are changing when a group is saved or what the database
holds: 8 is where a sent message stopped rewriting the whole state, where the
ordering that decision hangs on is spelled out, and where the skipped-keys note's
diagnosis is corrected; 9 is the schema change 8 made necessary, opened from a
database at the version the app ships. What they do not claim is in the status note:
no manual upgrade of a profile with rooms that have real histories has been done, and
that is still the last check before a release.
The quartz-mls-marmot-update note is that plan's D2 come due, and is built but for a
mac and a release. Phases 0 to 5a and the Linux half of 6 and 7 are done. mls-kmp 1.4.0
(5b) waits for a release, Phase 6's iOS lock lines and the freeze wait for a mac, and
Phase 8 is the manual checks. Read it after the marmot-kmp note. Its headline is that the
code barely moved and the distribution did: the libraries are on Nostr + Blossom through
Magpie, and `gradle/magpie.lock` is now as much a part of the build as the catalogue.
Read its "What Magpie is" before touching either. Its Phase 3 has the one correction worth
knowing before reading a library's commit log as its release: mls-kmp drafted an epoch-0
repair and removed it before 1.3.1 shipped.
The ceremony-creation note is a phased plan that has been built. It reads as
the subgroups note's Phase 10 followed through to the screens: read it after
that phase, and its table of findings before any phase. Its second half
removes the nip30303 documents and leaves the member chronicle built but
carrying no kinds, so read it before building on the chronicle note.

The member-admin-promotion note is a phased plan built but for a keyed room's admin
leaving; its share work (Phases 8 and 9) is behind the experimental enrollment. It reads as
the Marmot v2 note's Phase 7 finished, and as the share-refresh note put to work: a
promotion is an enrollment and a demotion is a refresh. Read its three rules and its
headline before any phase. Its headline is the one idea the keyed-room half stands
on -- the commit travels inside the group's signature -- and its ship order says which
half can go out before enrollment leaves experimental.

The wallet-removal note is a phased plan that has been built but for its Phase 7b.
It is how Giza came to keep no wallet: read its constraints and its decisions
before any phase, and its table of where the build chose differently before the
code. It reads as the rebrand note's D1 and D2 tested: one network shared with
Bennu, whose members still bring wallets into rooms Giza is in.

## Retired

[retired/](./retired/) holds the notes on Bennu's wallets -- the group's on-chain
wallet, its guardians and the subgroup wallet policy, members' guarded wallets, the
standalone Electrum client and the group Lightning wallet with its remediation
plans. Giza removed all of them ([giza-wallet-removal.md](./giza-wallet-removal.md)).
They are kept because they are the only account of what a Bennu member in a shared
group is doing, and of the kinds Giza now declines.
