package mobi.giza.compose

import platform.Foundation.NSBundle
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIDevice

class IOSPlatform: Platform {
    override val name: String = UIDevice.currentDevice.systemName() + " " + UIDevice.currentDevice.systemVersion
    override val devicePlatformLabel: String = "iOS"
    override val defaultDeviceLabel: String =
        UIDevice.currentDevice.model.trim().takeIf { it.isNotEmpty() } ?: "iPhone"

    override fun env(name: String): String? =
        (NSProcessInfo.processInfo.environment[name] as? String)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: (NSBundle.mainBundle.objectForInfoDictionaryKey(name) as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !(it.startsWith("\$(") && it.endsWith(")")) }
}

actual fun getPlatform(): Platform = IOSPlatform()