package mobi.giza.compose.ui.platform

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.cinterop.value
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.security.*

@Composable
actual fun rememberPlatformLocalAuthorizer(
    platformContext: PlatformContext,
    currentAccountPublicKey: () -> String?,
): LocalDeviceAuthorizer {
    val latestAccount by rememberUpdatedState(currentAccountPublicKey)
    return remember(latestAccount) {
        val delegate = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult =
                evaluateIosLocalAuth(
                    request = request,
                    currentAccountPublicKey = { latestAccount() },
                )
        }
        GuardedLocalDeviceAuthorizer(
            delegate = delegate,
            currentAccountPublicKey = { latestAccount() },
            isForeground = { AppLifecycle.isVisible.value },
            failClosedOnBackground = true,
        )
    }
}
