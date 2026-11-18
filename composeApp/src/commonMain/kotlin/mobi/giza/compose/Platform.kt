package mobi.giza.compose

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform