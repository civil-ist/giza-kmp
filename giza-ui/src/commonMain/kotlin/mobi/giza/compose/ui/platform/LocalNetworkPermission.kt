package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable

/** Asking the platform for local-network access for LAN peer-to-peer file transfers. */
interface LocalNetworkPermission {
    val granted: Boolean

    /** Asks where the platform asks at runtime; does nothing where it does not. */
    fun request()
}

@Composable
expect fun rememberLocalNetworkPermission(): LocalNetworkPermission
