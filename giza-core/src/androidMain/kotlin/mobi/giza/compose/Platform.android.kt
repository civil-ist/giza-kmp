package mobi.giza.compose

import android.os.Build
import mobi.giza.compose.core.BuildConfig

class AndroidPlatform(
    private val configuredDmRelays: String = BuildConfig.GIZA_DM_RELAYS,
    private val systemEnv: (String) -> String? = System::getenv,
) : Platform {
    override val name: String = "Android ${Build.VERSION.SDK_INT}"
    override val devicePlatformLabel: String = "Android"
    override val defaultDeviceLabel: String =
        Build.MODEL.orEmpty().trim().takeIf { it.isNotEmpty() } ?: "Android"

    override fun env(name: String): String? =
        systemEnv(name)?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (name == "GIZA_DM_RELAYS") {
                configuredDmRelays.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
}

actual fun getPlatform(): Platform = AndroidPlatform()