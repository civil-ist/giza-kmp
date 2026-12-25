package mobi.giza.compose.network

/** iOS never fetches a page to preview until Phase 7, so it never has an image to encode. */
internal actual fun platformThumbnailEncoder(): ThumbnailEncoder = ThumbnailEncoder { null }
