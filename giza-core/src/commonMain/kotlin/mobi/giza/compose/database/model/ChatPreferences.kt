package mobi.giza.compose.database.model

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey

/**
 * An identity's chat preferences. One row per identity, written the first time the person
 * changes something; no row reads as every default. docs/link-previews.md, D7 and Phase 5.
 */
@Entity
data class ChatPreferences(
    @PrimaryKey
    val userPublicKey: HexKey,

    /** Make a preview of the first link in what this identity writes. On, as in Signal. */
    val generateLinkPreviews: Boolean = true,

    /** Whether the one-time notice that the site sees this device's IP address has been answered. */
    val linkPreviewNoticeAnswered: Boolean = false,

    /** How fast voice messages play: 1, 1.5 or 2. One value for every chat (docs/voice-messages.md, D6). */
    @ColumnInfo(defaultValue = "1.0")
    val voicePlaybackSpeed: Float = 1f,
)
