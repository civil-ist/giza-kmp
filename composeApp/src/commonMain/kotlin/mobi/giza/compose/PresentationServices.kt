package mobi.giza.compose

import mobi.giza.compose.nostr.media.ImageHints
import mobi.giza.compose.notifications.NotificationChannelNames
import mobi.giza.compose.notifications.NotificationStrings

/**
 * What the engine needs from the layer that draws it: words in the reader's language, and a decoder
 * for pictures. The engine has neither -- the string catalogue and the image decoder both belong to
 * Compose -- so whoever builds a [GizaRuntime] hands them in (docs/giza-library.md, Phase 2).
 *
 * Giza's own implementation is `ComposePresentationServices`, beside the screens.
 */
interface PresentationServices {
    /** The words a message notification is made of, read outside any composition. */
    suspend fun notificationStrings(): NotificationStrings

    /** The notification channels' names and the actions' labels. */
    suspend fun notificationChannelNames(): NotificationChannelNames

    /**
     * A picture's `dim` and `thumbhash` (docs/p2p-media-webtorrent.md, D13), or null when [bytes]
     * are not a picture this platform decodes. The file then goes without them.
     */
    suspend fun describeImage(bytes: ByteArray, mediaType: String): ImageHints?

    /**
     * Android's "stay connected" foreground service: its notification channel's name, and the line
     * its ongoing notification shows (docs/notifications-and-background-sync.md).
     */
    suspend fun stayConnectedStrings(): Pair<String, String>
}
