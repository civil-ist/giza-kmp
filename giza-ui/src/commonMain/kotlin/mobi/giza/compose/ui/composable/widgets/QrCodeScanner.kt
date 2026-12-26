package mobi.giza.compose.ui.composable.widgets

import androidx.compose.runtime.Composable

/** Whether this platform provides a camera-based QR code scanner for `nostrconnect://` URIs. */
expect val isQrCodeScannerAvailable: Boolean

/** Launches a platform QR scanner flow and calls [onScanned] with decoded text or [onDismiss] when closed. */
@Composable
expect fun QrCodeScannerSheet(
    onScanned: (String) -> Unit,
    onDismiss: () -> Unit,
)
