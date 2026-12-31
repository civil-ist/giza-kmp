# Interop vectors: NIP-17, NIP-44, NIP-59

Other clients' output that giza has to read the same way they do. `:giza-core:generateInteropVectors`
turns each `.json` file here into a string constant on `InteropVectors` (commonTest), so every
target runs them: JVM and Android on CI, iOS with `./gradlew :giza-core:iosSimulatorArm64Test` on a
Mac. iOS is the target worth running, because its NIP-44 runs on different crypto code.

| File | From | Used by |
|---|---|---|
| `nip44.vectors.json` | [paulmillr/nip44](https://github.com/paulmillr/nip44), unchanged. sha256 `269ed0f6…25040`, as NIP-44 publishes it | `Nip44VectorsTest` |
| `nip44-extended-length.json` | NIP-44's "Extended length prefix test vectors" table, written out as JSON | `Nip44VectorsTest` |
| `nip59-spec-example.json` | NIP-59's "An Example": keys, rumor, seal, wrap (the spec's wrap has a trailing comma, dropped here) | `Nip17InteropVectorsTest` |
| `nip17-nostr-tools.json` | Quartz `quartz/src/commonTest/resources/nip17/nostr-tools.json` at `70b3c2e` (MIT): wraps nostr-tools 2.26.1 made, NIP-17's own example, and a forged-author case | `Nip17InteropVectorsTest`, `Nip17InteropIngestJvmTest` |
| `nip17-quartz-read-by-nostr-tools.json` | Quartz `…/nip17/ours-read-by-nostr-tools.json` at `70b3c2e`: wraps Quartz's NIP17Factory made (what Amethyst sends), and what nostr-tools read inside each | same |

The two NIP-17 goldens use fixed keys (alice `44…44`, bob `55…55`, carol `66…66`, mallory `77…77`)
and a fixed clock. Their generator is `quartz/tools/nip17-vector-gen` in
[vitorpamplona/quartz](https://github.com/vitorpamplona/quartz). To refresh, copy the two files from
Quartz under these names and update the commit above.

Gift wraps carry random keys and nonces, so wraps can't be compared byte for byte. The tests open
each wrap through giza's inbound path and compare what comes out.
