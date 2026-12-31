package mobi.giza.compose.nostr.media

import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.crypto.MlsCipherSuite
import com.vitorpamplona.mls.schedule.KeySchedule

/**
 * A Marmot room's encrypted-media secret: `MLS-Exporter("marmot", "encrypted-media", 32)` at an
 * epoch. docs/p2p-media-webtorrent.md, Phase 2 and Phase 5.
 *
 * An attachment's key comes from the epoch of the message that carries it. The live group gives
 * the current epoch's; `MarmotRetainedEpochSecret.exporterSecret`, which Giza already keeps
 * encrypted at rest, gives an earlier one's. Nothing new is stored.
 */
object MediaSecrets {
    private const val LABEL = "marmot"
    private val CONTEXT = "encrypted-media".encodeToByteArray()
    private const val LENGTH = 32

    /** The current epoch, and its media secret. */
    fun current(group: MlsGroup): Pair<Long, ByteArray> = group.epoch to group.exporterSecret(LABEL, CONTEXT, LENGTH)

    /**
     * The media secret of an epoch whose exporter secret this device retained, in [suite]: the
     * group's. MLS-Exporter runs the suite's KDF, so a `0x0020` group's secret is not the
     * SHA-256 derivation (docs/post-quantum-ciphersuites.md, Phase 0).
     */
    fun fromExporterSecret(exporterSecret: ByteArray, suite: MlsCipherSuite): ByteArray {
        require(exporterSecret.isNotEmpty()) { "an epoch retained without its exporter secret cannot open media" }
        return KeySchedule.mlsExporter(exporterSecret, LABEL, CONTEXT, LENGTH, suite)
    }
}
