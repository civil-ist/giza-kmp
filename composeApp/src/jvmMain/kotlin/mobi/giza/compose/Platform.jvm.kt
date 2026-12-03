package mobi.giza.compose

class JvmPlatform : Platform {
    override val name: String = "Java ${System.getProperty("java.version")}"
    override val isDesktop: Boolean = true
    override fun env(name: String): String? = System.getenv(name)
}

actual fun getPlatform(): Platform = JvmPlatform()
