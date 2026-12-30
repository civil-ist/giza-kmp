package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant

/**
 * An event that arrived some way other than from a relay: today, over the Bluetooth mesh
 * (docs/bluetooth-mesh.md, D7). Written even when the event was already stored, so the screen can say
 * "arrived over Bluetooth" when the relay copy got there first. Not a [NostrEventRelay] row with a
 * made-up URL: sync reads those as the relays an event is on.
 */
@Entity(
    primaryKeys = ["nostrEventId", "transport"],
    foreignKeys = [
        ForeignKey(
            entity = NostrEvent::class,
            parentColumns = ["id"],
            childColumns = ["nostrEventId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class NostrEventArrival(
    val nostrEventId: HexKey,
    val transport: String,
    /** The mesh peer id it came from. */
    val peerId: String? = null,
    val arrivedAt: Instant,
) {
    companion object {
        const val MESH = "mesh"
    }
}
