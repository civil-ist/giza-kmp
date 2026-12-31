# Marmot vectors

Conformance vectors from other Marmot implementations, run against this app's code in
`giza-core/src/commonTest/kotlin/mobi/giza/compose/nostr/vectors/`. They are the first test
material in the repository made by MDK, the engine White Noise is built on. Every other
interop test here pairs the app with marmot-kmp, which is Amethyst's library.

`generate.py` fetches each file at a pinned commit and writes it verbatim into
`MarmotVectorFixtures.kt`, with the SHA-256 of its bytes. `commonTest` has no resource loading
that works on the JVM, Android and iOS alike, so the files go in as Kotlin strings. The
Welcome is 134 KB and a JVM string constant holds at most 64 KB, so it is chunked.

```bash
python3 docs/tools/marmot-vectors/generate.py
```

Run it from the repository root. It needs the network, and nothing in `./gradlew check` runs it.

## What runs

| Fixture | From | Test | What the app does with it |
| --- | --- | --- | --- |
| `nostr-routing-v1-valid-state`, `-valid-update`, `-invalid-duplicate-relay` | MDK `cgka-conformance-simulator/vectors/byte-fixtures` | `NostrRoutingVectorTest` | decodes and re-encodes the `0x8004` component byte for byte, writes its dictionary entry, and refuses a relay named twice |
| `nostr-welcome-nip44-extended-length` | MDK, recorded from MDK's own Welcome wrap | `WelcomeWireVectorTest` | verifies the kind:1059, decrypts both NIP-44 layers through the 6-byte length prefix, and opens it with `DeviceGroupDelivery.unwrapWelcomeEnvelope` |
| `key-package-lifetime-rust` | marmot-ts, recorded from MDK | `KeyPackageVectorTest` | decodes a real MDK KeyPackage, verifies its signature and account identity proof, and draws the lifetime boundaries where MDK does |
| `key-package-tags-rust` | marmot-ts, recorded from MDK | `KeyPackageVectorTest` | reads every tag of MDK's kind:30443, and publishes the same tag set in the same id-list form |
| `safe-aad-rust` | marmot-ts, recorded from MDK | `KeyPackageVectorTest` | carries the same `safe_aad` entry in its own KeyPackage leaf |
| `media-v2-rust` | marmot-ts, recorded from MDK | `EncryptedMediaVectorTest` | parses MDK's `imeta` tag and writes it back identically, opens its ciphertext with `AttachmentCrypto`, and round-trips the media policy |

`MarmotVectorFixturesTest` checks that each embedded file still hashes to its recorded SHA-256.

The lifetime and tags fixtures are one publication: the tags' `i` is the KeyPackageRef of the
lifetime fixture's KeyPackage, and a test checks that. Their `app_components` disagree,
though. The leaf advertises `0x8009`, but the tag lists `0x8001`, `0x8003` to `0x8008` and
`0x800c`, without `0x8009`. MDK's tag builder takes the list from its caller, so this may come
from marmot-ts's recording harness rather than from what White Noise publishes. The tests
don't run that tag set through `KeyPackageUtils.isValid`. If they did, it would fail, because
quartz decides the current profile from `0x8009` in the tag.

White Noise does not publish that shape. On 2026-12-31, every kind:30443 that carried a
`whitenoise` or `White Noise Android` client tag on damus, primal and relay.nostr.net (257
events from 142 accounts, created 28 to 31 December) listed `0x8009` in its tag. All 257 passed
`KeyPackageUtils.isCryptographicallyValid`, the check `NostrDao` runs before it stores one. That
was a one-off probe. Real accounts' KeyPackages are not fixtures, so nothing here pins them.

## Moving a pin

Change `MDK_COMMIT` or `MARMOT_TS_COMMIT`, rerun the script and read the diff. A fixture whose
expected fields moved is a protocol change to understand before accepting it. A new fixture
in either directory is a candidate to add to `FIXTURES` and to a test.

## What is not here

- **MDK's scenario vectors** (`vectors/*.v1.json`: 38 portable scripted group scenarios with
  expected traces). They drive several engines over real databases, which needs `jvmTest` and
  an adapter turning the scenario steps into `MarmotEngine` calls.
- **A live MDK peer.** MDK's process orchestrator speaks a line-based JSON protocol
  (`marmot-convergence-node-v1`), but its node server wraps MDK's own app.
