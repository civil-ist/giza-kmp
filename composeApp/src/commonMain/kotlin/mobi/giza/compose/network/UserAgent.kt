package mobi.giza.compose.network

object UserAgent {
    const val APP_NAME = "Giza"
    const val CLIENT_NAME = "Giza"
}

fun String.asClientTag(): Array<String> = arrayOf(
    "client",
    this
)