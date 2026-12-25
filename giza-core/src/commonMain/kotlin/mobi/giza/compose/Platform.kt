package mobi.giza.compose

interface Platform {
    val name: String
    val isDesktop: Boolean get() = false
    val devicePlatformLabel: String get() = name
    val defaultDeviceLabel: String get() = devicePlatformLabel
    fun env(name: String): String? = null
}

expect fun getPlatform(): Platform