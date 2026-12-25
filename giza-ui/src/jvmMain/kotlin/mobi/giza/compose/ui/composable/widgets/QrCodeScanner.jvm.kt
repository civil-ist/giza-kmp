package mobi.giza.compose.ui.composable.widgets

import androidx.compose.runtime.Composable

actual val isQrCodeScannerAvailable: Boolean = false

@Composable
actual fun QrCodeScannerSheet(
    onScanned: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    onDismiss()
}
