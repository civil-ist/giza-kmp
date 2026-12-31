package mobi.giza.compose.database

import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.io.encoding.Base64
import mobi.giza.compose.database.model.UnsignedNostrEvent

/**
 * [pubKey]'s queued `0x0001` kind:30443, the one in its primary slot. An account that carries
 * `0x8011` queues a `0x0020` one beside it in a derived slot (docs/post-quantum-ciphersuites.md,
 * Phase 3), so "the" KeyPackage a test signs is this one.
 */
internal fun List<UnsignedNostrEvent>.primaryKeyPackage(pubKey: HexKey): UnsignedNostrEvent =
    single { it.kind == KeyPackageEvent.KIND && it.pubKey == pubKey && it.keyPackageSuite() == MlsCiphersuite.DEFAULT.id }

/** The suite of a queued kind:30443's KeyPackage, or null when its content does not decode. */
internal fun UnsignedNostrEvent.keyPackageSuite(): Int? =
    runCatching { KeyPackageUtils.decodeKeyPackage(Base64.decode(content)).cipherSuite }.getOrNull()

/** The bundles of the primary (`0x0001`) slot: what a test of one slot's lifecycle looks at beside the `0x0020` one. */
internal fun List<mobi.giza.compose.database.model.MarmotKeyPackageBundle>.primarySuite(): List<mobi.giza.compose.database.model.MarmotKeyPackageBundle> =
    filter { runCatching { KeyPackageUtils.decodeKeyPackage(it.tlsEncodedMarmotKeyPackage).cipherSuite }.getOrNull() == MlsCiphersuite.DEFAULT.id }
