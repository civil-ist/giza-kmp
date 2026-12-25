package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
actual fun rememberLocalNetworkPermission(): LocalNetworkPermission = remember {
    object : LocalNetworkPermission {
        override val granted: Boolean = true
        override fun request() = Unit
    }
}
