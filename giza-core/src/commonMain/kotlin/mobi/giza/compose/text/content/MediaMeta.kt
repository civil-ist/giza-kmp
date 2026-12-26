package mobi.giza.compose.text.content

data class MediaMeta(
    val url: String,
    val mime: String? = null,
    val dimension: String? = null,
    val blurhash: String? = null
)
