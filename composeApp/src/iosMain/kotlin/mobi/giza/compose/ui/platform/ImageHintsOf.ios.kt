package mobi.giza.compose.nostr.media

/** Skia, which Compose decodes with on iOS as on desktop, turns a JPEG upright by its Exif orientation. */
internal actual val decodedImagesAreUpright: Boolean = true
