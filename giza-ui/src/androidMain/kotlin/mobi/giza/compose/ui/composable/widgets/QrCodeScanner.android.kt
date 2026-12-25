package mobi.giza.compose.ui.composable.widgets

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.group_bunker_camera_permission_message
import mobi.giza.compose.resources.group_bunker_camera_permission_title
import mobi.giza.compose.resources.group_bunker_open_settings
import mobi.giza.compose.resources.group_bunker_qr_scan_prompt
import org.jetbrains.compose.resources.stringResource

actual val isQrCodeScannerAvailable: Boolean = true

@Composable
actual fun QrCodeScannerSheet(
    onScanned: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var permissionDenied by remember { mutableStateOf(false) }
    val scanPrompt = stringResource(Res.string.group_bunker_qr_scan_prompt)

    val scanOptions = remember(scanPrompt) {
        ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(scanPrompt)
            setBeepEnabled(false)
            setOrientationLocked(false)
            addExtra(Intents.Scan.SCAN_TYPE, Intents.Scan.MIXED_SCAN)
        }
    }

    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val scanned = result.contents
        if (scanned != null) {
            onScanned(scanned)
        } else {
            onDismiss()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            qrLauncher.launch(scanOptions)
        } else {
            permissionDenied = true
        }
    }

    DisposableEffect(lifecycleOwner) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            qrLauncher.launch(scanOptions)
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
        onDispose { }
    }

    if (permissionDenied) {
        AlertDialog(
            onDismissRequest = {
                permissionDenied = false
                onDismiss()
            },
            title = { Text(stringResource(Res.string.group_bunker_camera_permission_title)) },
            text = { Text(stringResource(Res.string.group_bunker_camera_permission_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        permissionDenied = false
                        onDismiss()
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            },
                        )
                    },
                ) {
                    Text(stringResource(Res.string.group_bunker_open_settings))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        permissionDenied = false
                        onDismiss()
                    },
                ) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        )
    }
}
