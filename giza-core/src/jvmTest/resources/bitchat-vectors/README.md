# bitchat wire vectors

Copied unchanged from Sonar's `core/bitchat-protocol/vectors/` at
`hedwig-corp/bitchat-to-sonar@8329f5bcd387f40030c93c38c86ea4d8832b867e`. Sonar is public domain.

| file | produced by running |
|---|---|
| `bitchat-ios.json` | `permissionlesstech/bitchat@30c58eee`'s own codec (BitFoundation and `bitchat/Protocols`) |
| `bitchat-android.json` | `permissionlesstech/bitchat-android@dfc67dad`'s own codec, in its Gradle unit-test harness |

Every expected value is the reference client's output, not Sonar's. Single-byte repeats are written
`repeat:xx*N`. `MeshWireVectorsJvmTest` replays them against `mesh/wire`. To update, copy Sonar's
files again, change the commit above, and treat any changed expected value as a wire change, not a
test update ([docs/bluetooth-mesh.md](../../../../../docs/bluetooth-mesh.md), D9).
