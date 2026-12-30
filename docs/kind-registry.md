# Kind registry

The custom Nostr kinds that Giza, Curare and Mantra send, and where they collide. This is Phase 0 of
[giza-library.md](./giza-library.md). It is the input to the library's reserved bands (D8). Taken
from each tree's `const val … Kind = n` on 2026-12-25: Giza at `46806f18`, Curare at `dc1895ee`,
Mantra at `314eed6d`. civil.ist is Giza's tree at `c38186f6`, and adds no kind.

The standard kinds are left out: NIP-17's 1059/14/15, NIP-42's 22242, 10050, 10063, Marmot's
443–445/30443, and NIP-34's 1617–1619/30617/30618. Every app uses them with their standard meaning.

## Where a kind is read

A collision matters only between two kinds read in the same place. The apps read custom kinds in
three places:

- **inner**: an MLS application message in a Marmot room, dispatched on kind by `MarmotInboundManager`
  / `NostrDao`. No relay ever sees it.
- **rumor**: an unsigned NIP-17 rumor inside a gift wrap.
- **relay**: a signed event published to relays, readable by anyone.

## The library's bands (Giza)

| band | family | where | source |
|---|---|---|---|
| 9430–9438 | confederation statements and answers | rumor, inner | `nostr/confederation/ConfederationKinds.kt` |
| 30310–30316 | ChillDKG rounds | rumor, inner | `nostr/dkg/DkgRitualEvents.kt` |
| 30320–30325, 30330 | FROST signing; 30330 is `DECLINE` | rumor, inner | `nostr/frost/FrostSigningEvents.kt` |
| 30326 | group key state | inner | `nostr/frost/GroupKeyStateEvent.kt` |
| 30327, 30328 | chronicle and its request | inner | `nostr/chronicle/` |
| 30329 | subgroup birth certificate | inner, relay | `nostr/subgroup/` |
| 30330 | Marmot direct-message envelope | inner | `nostr/MarmotDirectMessage.kt` |
| 30332 | retired: a wallet's transaction proposal, always declined | inner | `nostr/RetiredKinds.kt` |
| 30340–30349 | share refresh and repair | rumor, inner | `nostr/frost/ShareRefreshEvents.kt`, `ShareRepairEvents.kt` |
| 30370–30377 | governance statements and envelopes | inner | `giza-marmot-core/…/nostr/frost/GovernanceEvents.kt` |
| 30379–30387 | confederation key ceremony | rumor | `nostr/confederation/ConfederationRitualEvents.kt` |
| 30390–30399 | confederation signing | rumor | `nostr/confederation/ConfederationSigningEvents.kt` |
| 30400, 30401 | group threshold ECDH | inner | `nostr/groupdm/GroupEcdhEvents.kt` |
| 30410–30416 | group inbox key ceremony | rumor, inner | `nostr/inbox/InboxKeyRitualEvents.kt` |
| 30420–30428 | stored secrets | inner | `nostr/storedsecret/StoredSecretEvents.kt` |
| 30430 | delivery receipt | inner | `nostr/DeliveryReceipt.kt` |
| 30431 | device-group FROST custody advertisement (`frost-custody-v1`) | inner (device group) | `managers/DeviceGroupFrostCustody.kt` |
| 30432 | device-group FROST remote signing intent & outcome (`frost-remote-sign-v1`) | inner (device group) | `managers/DeviceGroupRemoteSigning.kt` |
| 30433, 30434 | device-group signed-state snapshot and request | inner | `managers/DeviceGroupSignedStateBridge.kt` |
| 30435 | device-group ceremony share-custody sync | inner (device group) | `managers/DeviceCeremonyLeadership.kt` |
| 30436 | mesh binding: an npub vouching for its device's Noise key, sent only inside a Bluetooth mesh session ([bluetooth-mesh.md](./bluetooth-mesh.md), D4) | mesh (never on a relay) | `mesh/identity/MeshBinding.kt` |
| 30437 | who is in a Marmot group's call ([p2p-group-calls.md](./p2p-group-calls.md), Phase 7) | inner | `nostr/call/CallPresence.kt` |
| 21059, 25100 | WebTorrent peer signals | relay (ephemeral) | `nostr/media/PeerSignals.kt` |
| 25050–25055 | NIP-AC call events ([nips#2301](https://github.com/nostr-protocol/nips/pull/2301)): a NIP's, with quartz's constants, read by the library | relay (ephemeral, in 21059) | `nostr/call/CallSignals.kt` |
| 31980, 31981 | group bunker policy | relay | `bunker/GroupBunkerPolicy.kt` |

The reserved bands for D8 are **9430–9439, 30310–30349, 30350–30366, 30370–30439, 31980–31989** and
the two peer-signal kinds, with NIP-AC's six call kinds beside them. They are code now, in `KindRegistry`, and `KindRegistryJvmTest` fails when
the library declares a kind outside them. 30350–30366 is the retired group Lightning wallet
(`RetiredKinds.GROUP_LIGHTNING`), and 30331–30337 inside the second band the retired member and group
wallets: none of them is free, because a Bennu peer still sends them. What is free near the library is
30300–30309, which Giza's FROST note says the nip30303 documents vacated in Bennu, and 30367–30369.

*Corrected in giza-library Phase 5: this note first called 30350–30369 free, missing the retired
Lightning band.*

## The hosts' own kinds

| app | kinds | family | where |
|---|---|---|---|
| Curare | 31888, 31889, 31890 | curated lists: suggestion, schema, entry | relay, inner as a proposal |
| Curare | 30300–30312 | nip30303 documents, dead code, to be deleted (giza-library Phase 8b) | inner |
| Mantra | 30300–30309 | NIP-30303: artifact, version, chapter, chunk, dialect, contributor lists, translations; 30309 twice | inner, relay once signed |
| Mantra | 30310, 30311, 30312 | NIP-30303: translation contributor list, translation, submission | inner, relay |
| Mantra | 30330, 30331, 30332 | NIP-30303: project, project artifact version, project translation artifact version | inner, relay |

## Collisions

| kind | the library reads it as | the host means | effect in a mixed group | fix |
|---|---|---|---|---|
| 30310 | DKG round 1 | Mantra: translation contributor list | a library device would try to parse Mantra's document as a ceremony round, and drop it as malformed | Mantra renumbers (giza-library Phase 9b) |
| 30311 | DKG round | Mantra: translation | the same | the same |
| 30312 | DKG round | Mantra: submission | the same | the same |
| 30330 | FROST `DECLINE`, and the Marmot DM envelope | Mantra: project | a library device would read a Mantra project as a decline or a DM | the same |
| 30332 | retired wallet transaction, declined | Mantra: project translation artifact version | a library device would decline a Mantra document *as a wallet proposal*, out loud | the same |
| 30309 | — | Mantra: chunk *and* chunk proposal | inside Mantra only | Mantra, in the same renumbering |
| 30330 | FROST `DECLINE` | Giza: Marmot DM envelope | **inside the library itself**: both are inner kinds. Every inner event reaches `NostrDao.dispatchProtocolInnerEvent`, so a DM envelope is also handed to `FrostSigningManager.processSigningPayload`. It is dropped there only because it has no `frost_session` tag ("has no session tag; dropping"). The envelope is filed separately, as a direct message, by `pendingMarmotDirectMessage`. It works, but by accident of a tag | Phase 5's `KindRegistryTest` allows exactly this shared kind, naming the tag that tells the two apart. A test that sends a DM envelope through the dispatch should then assert that no signing session is touched |

Mantra's 17 document kinds do not fit in what is free near the library (13 kinds). They want a band
of their own clear of every app, and 30500–30599 is: none of the four apps sends anything between
30440 and 30616 (NIP-34's repository kinds start at 30617). Moving them is Mantra's protocol change and its own decision (giza-library Q4). The
library offers `GizaExtensions`, which refuses a host claim inside its bands, and the test that guards
the bands themselves.
