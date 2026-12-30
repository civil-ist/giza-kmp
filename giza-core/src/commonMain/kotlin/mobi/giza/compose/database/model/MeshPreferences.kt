package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey

/**
 * An identity's nearby-messaging preferences (docs/bluetooth-mesh.md). One row per identity, written
 * the first time the person changes something; no row reads as every default, which is off. A normal
 * preference, not a flag: the feature ships; the person decides whether their phone uses Bluetooth.
 */
@Entity
data class MeshPreferences(
    @PrimaryKey
    val userPublicKey: HexKey,

    /** Send and receive nearby over Bluetooth. Off until the person turns it on and grants permission. */
    val enabled: Boolean = false,

    /** [VISIBLE_TO_CONTACTS] (D4) or [VISIBLE_TO_ANYONE] (D13, which sends Sonar's `0x53`). */
    val visibility: String = VISIBLE_TO_CONTACTS,

    /** Share this phone's internet with people it talks with (D10). */
    val gateway: Boolean = false,

    /** Talk with bitchat users nearby (D14), which makes the mesh identity stable. */
    val bitchatChat: Boolean = false,

    /** The announce's nickname while D14 is on; null keeps the random label. */
    val nearbyName: String? = null,
) {
    companion object {
        const val VISIBLE_TO_CONTACTS = "contacts"
        const val VISIBLE_TO_ANYONE = "anyone"
    }
}
