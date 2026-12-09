package mobi.giza.compose.nostr.dkg.tags

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.has
import com.vitorpamplona.quartz.utils.ensure

/**
 * Pins the exact published `kind:30443` KeyPackage event ID held by the device
 * joining a ChillDKG ceremony (`HOST_KEY` rumor), so the coordinator invites
 * that share-holding device instead of picking another device or client's key package.
 */
class DkgKeyPackageTag(
    val keyPackageEventId: HexKey,
) {
    fun toTagArray(): Array<String> = assemble(keyPackageEventId = keyPackageEventId)

    companion object {
        const val TAG_NAME = "dkg_kp"

        fun parse(tag: Array<String>): DkgKeyPackageTag? {
            ensure(tag.has(1)) { return null }
            ensure(tag[0] == TAG_NAME) { return null }

            val value = tag[1]
            ensure(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return null
            }

            return DkgKeyPackageTag(keyPackageEventId = value.lowercase())
        }

        fun assemble(keyPackageEventId: HexKey): Array<String> = arrayOf(TAG_NAME, keyPackageEventId.lowercase())

        fun assemble(dkgKeyPackageTag: DkgKeyPackageTag): Array<String> =
            assemble(keyPackageEventId = dkgKeyPackageTag.keyPackageEventId)
    }
}
