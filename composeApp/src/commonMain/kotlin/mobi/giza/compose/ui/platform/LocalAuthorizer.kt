package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.security.*

@Composable
expect fun rememberPlatformLocalAuthorizer(
    platformContext: PlatformContext,
    currentAccountPublicKey: () -> String?,
): LocalDeviceAuthorizer
