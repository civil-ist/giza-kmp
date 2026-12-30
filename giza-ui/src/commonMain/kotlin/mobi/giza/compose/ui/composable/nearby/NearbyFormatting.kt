package mobi.giza.compose.ui.composable.nearby

import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub

/** A claimed npub, shortened for a supporting line: what a `0x53` said, never who someone is (D13). */
internal fun shortNpub(hex: String): String {
    val npub = runCatching { hex.hexToByteArray().toNpub() }.getOrNull() ?: return hex.take(12)
    return npub.take(12) + "\u2026" + npub.takeLast(6)
}
