package mobi.giza.compose

import java.util.Locale

class JvmPlatform : Platform {
    override val name: String = "Java ${System.getProperty("java.version")}"
    override val isDesktop: Boolean = true
    override val devicePlatformLabel: String = detectDesktopPlatform()
    override val defaultDeviceLabel: String = "Desktop"
    override fun env(name: String): String? = System.getenv(name)

    private fun detectDesktopPlatform(): String {
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        return when {
            os.contains("mac") || os.contains("darwin") -> "macOS"
            os.contains("win") -> "Windows"
            os.contains("nux") || os.contains("nix") -> "Linux"
            else -> "Desktop"
        }
    }
}

actual fun getPlatform(): Platform = JvmPlatform()
