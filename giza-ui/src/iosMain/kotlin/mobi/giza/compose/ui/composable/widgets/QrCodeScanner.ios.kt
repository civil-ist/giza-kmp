package mobi.giza.compose.ui.composable.widgets

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.cinterop.ExperimentalForeignApi
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.group_bunker_camera_permission_message
import mobi.giza.compose.resources.group_bunker_camera_permission_title
import mobi.giza.compose.resources.group_bunker_camera_unavailable
import mobi.giza.compose.resources.group_bunker_open_settings
import mobi.giza.compose.resources.group_bunker_qr_scan_prompt
import mobi.giza.compose.resources.group_bunker_scanner_close
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusDenied
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVAuthorizationStatusRestricted
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureMetadataOutput
import platform.AVFoundation.AVCaptureMetadataOutputObjectsDelegateProtocol
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMetadataMachineReadableCodeObject
import platform.AVFoundation.AVMetadataObjectTypeQRCode
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.requestAccessForMediaType
import platform.Foundation.NSURL
import platform.QuartzCore.CATransaction
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.UIKit.UIView
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create

actual val isQrCodeScannerAvailable: Boolean = true

private enum class IosCameraPermission {
    Checking,
    Authorized,
    Denied,
}

@OptIn(ExperimentalForeignApi::class, ExperimentalMaterial3Api::class)
@Composable
actual fun QrCodeScannerSheet(
    onScanned: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var permission by remember { mutableStateOf(IosCameraPermission.Checking) }

    LaunchedEffect(Unit) {
        when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo)) {
            AVAuthorizationStatusAuthorized -> permission = IosCameraPermission.Authorized
            AVAuthorizationStatusNotDetermined -> {
                AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { granted ->
                    dispatch_async(dispatch_get_main_queue()) {
                        permission = if (granted) IosCameraPermission.Authorized else IosCameraPermission.Denied
                    }
                }
            }
            AVAuthorizationStatusDenied,
            AVAuthorizationStatusRestricted,
            -> permission = IosCameraPermission.Denied
            else -> permission = IosCameraPermission.Denied
        }
    }

    when (permission) {
        IosCameraPermission.Checking -> Unit
        IosCameraPermission.Denied -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(Res.string.group_bunker_camera_permission_title)) },
                text = { Text(stringResource(Res.string.group_bunker_camera_permission_message)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            onDismiss()
                            NSURL.URLWithString(UIApplicationOpenSettingsURLString)?.let { settingsUrl ->
                                UIApplication.sharedApplication.openURL(
                                    settingsUrl,
                                    options = emptyMap<Any?, Any?>(),
                                    completionHandler = null,
                                )
                            }
                        },
                    ) {
                        Text(stringResource(Res.string.group_bunker_open_settings))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(Res.string.cancel))
                    }
                },
            )
        }
        IosCameraPermission.Authorized -> {
            Dialog(
                onDismissRequest = onDismiss,
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text(stringResource(Res.string.group_bunker_qr_scan_prompt)) },
                            navigationIcon = {
                                IconButton(onClick = onDismiss) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(Res.string.group_bunker_scanner_close),
                                    )
                                }
                            },
                        )
                    },
                ) { innerPadding ->
                    IosQrCameraPreview(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        onScanned = onScanned,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
@Composable
private fun IosQrCameraPreview(
    modifier: Modifier = Modifier,
    onScanned: (String) -> Unit,
) {
    val holder = remember { createIosQrCaptureHolder(onScanned) }

    if (holder == null) {
        Box(
            modifier = modifier.padding(MaterialTheme.spacing.space250),
            contentAlignment = Alignment.Center,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)) {
                Text(
                    text = stringResource(Res.string.group_bunker_camera_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        return
    }

    DisposableEffect(holder) {
        holder.start()
        onDispose { holder.stop() }
    }

    UIKitView(
        modifier = modifier,
        factory = { holder.previewView },
        update = { view -> view.setNeedsLayout() },
    )
}

@OptIn(ExperimentalForeignApi::class)
private class IosQrCaptureHolder(
    private val session: AVCaptureSession,
    private val queue: platform.darwin.dispatch_queue_t,
    val previewView: QrPreviewContainerView,
    // Keep a strong reference to the delegate because AVCaptureMetadataOutput holds a weak ref.
    @Suppress("unused") private val delegate: QrMetadataDelegate,
) {
    fun start() {
        dispatch_async(queue) {
            if (!session.running) session.startRunning()
        }
    }

    fun stop() {
        dispatch_async(queue) {
            if (session.running) session.stopRunning()
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private class QrPreviewContainerView(
    private val previewLayer: AVCaptureVideoPreviewLayer,
) : UIView(frame = platform.CoreGraphics.CGRectMake(0.0, 0.0, 0.0, 0.0)) {
    init {
        layer.addSublayer(previewLayer)
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        previewLayer.frame = bounds
        CATransaction.commit()
    }
}

@OptIn(ExperimentalForeignApi::class)
private class QrMetadataDelegate(
    private val onFirstQr: (String) -> Unit,
) : NSObject(), AVCaptureMetadataOutputObjectsDelegateProtocol {
    private var delivered = false

    override fun captureOutput(
        output: AVCaptureOutput,
        didOutputMetadataObjects: List<*>,
        fromConnection: AVCaptureConnection,
    ) {
        if (delivered) return
        val match = didOutputMetadataObjects
            .filterIsInstance<AVMetadataMachineReadableCodeObject>()
            .firstOrNull { it.type == AVMetadataObjectTypeQRCode && !it.stringValue.isNullOrBlank() }
            ?: return
        val value = match.stringValue ?: return
        delivered = true
        onFirstQr(value)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun createIosQrCaptureHolder(onScanned: (String) -> Unit): IosQrCaptureHolder? {
    val device = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) ?: return null
    val input = runCatching {
        AVCaptureDeviceInput.deviceInputWithDevice(device, null)
    }.getOrNull() ?: return null

    val session = AVCaptureSession()
    if (!session.canAddInput(input)) return null
    session.addInput(input)

    val output = AVCaptureMetadataOutput()
    if (!session.canAddOutput(output)) return null
    session.addOutput(output)

    val queue = dispatch_queue_create("mobi.giza.qrscanner", null)
    lateinit var holderRef: IosQrCaptureHolder
    val delegate = QrMetadataDelegate { scanned ->
        holderRef.stop()
        dispatch_async(dispatch_get_main_queue()) {
            onScanned(scanned)
        }
    }
    output.setMetadataObjectsDelegate(delegate, queue)
    val availableTypes = output.availableMetadataObjectTypes
    if (!availableTypes.contains(AVMetadataObjectTypeQRCode)) {
        return null
    }
    output.metadataObjectTypes = listOf(AVMetadataObjectTypeQRCode)

    val previewLayer = AVCaptureVideoPreviewLayer.layerWithSession(session)
    previewLayer.videoGravity = AVLayerVideoGravityResizeAspectFill
    val previewView = QrPreviewContainerView(previewLayer)

    holderRef = IosQrCaptureHolder(
        session = session,
        queue = queue,
        previewView = previewView,
        delegate = delegate,
    )
    return holderRef
}
