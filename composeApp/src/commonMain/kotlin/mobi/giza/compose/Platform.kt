package mobi.giza.compose

interface Platform {
    val name: String
    val isDesktop: Boolean get() = false
    fun env(name: String): String? = null
}

expect fun getPlatform(): Platform