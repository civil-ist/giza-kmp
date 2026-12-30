package mobi.giza.compose.database.model

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey

/**
 * An identity's call settings (docs/p2p-voice-calls.md, D4 and D1). One row per identity, written
 * the first time the person changes something; no row reads as every default: calls ring from
 * people the user chats with, the default STUN server, and no TURN relay.
 *
 * The TURN credential is the relay's, not a key to anything of the user's, so it is kept as the
 * other settings are rather than under the GZE column encryption (docs/storage-security.md).
 */
@Entity
data class CallPreferences(
    @PrimaryKey
    val userPublicKey: HexKey,

    /** [WHO_CHATS] or [WHO_NOBODY]. */
    val whoCanCall: String = WHO_CHATS,

    /** A `stun:` URL in place of the default, or null for the default. */
    val stunServer: String? = null,

    /** A `turn:` or `turns:` URL, or null for none. */
    val turnServer: String? = null,
    val turnUsername: String? = null,
    val turnCredential: String? = null,

    /**
     * Whether a group call rings, or is shown quietly -- a notification with no ringtone -- as it
     * is in a muted room (docs/p2p-group-calls.md, G6). A one-to-one call always rings.
     */
    @ColumnInfo(defaultValue = "1")
    val ringForGroupCalls: Boolean = true,

    /**
     * Whether the person has seen, before a group call, that everyone in it can see their network
     * address (docs/p2p-group-calls.md, G9). Once per identity.
     */
    @ColumnInfo(defaultValue = "0")
    val groupNoticeSeen: Boolean = false,
) {
    companion object {
        /**
         * Calls ring from someone the user has a one-to-one conversation with, and group calls
         * from a group the user is in (docs/p2p-group-calls.md, G5).
         */
        const val WHO_CHATS = "chats"

        /** No call rings. */
        const val WHO_NOBODY = "nobody"
    }
}
