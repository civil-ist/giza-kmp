package mobi.giza.compose.ui.platform

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.security.*
import android.content.Context
import android.content.ContextWrapper
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

@Composable
actual fun rememberPlatformLocalAuthorizer(
    platformContext: PlatformContext,
    currentAccountPublicKey: () -> String?,
): LocalDeviceAuthorizer {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestAccount by rememberUpdatedState(currentAccountPublicKey)

    var pendingCredentialRequest by remember {
        mutableStateOf<Pair<LocalAuthorizationRequest, CompletableDeferred<LocalAuthorizationResult>>?>(null)
    }

    val credentialLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val pending = pendingCredentialRequest ?: return@rememberLauncherForActivityResult
        pendingCredentialRequest = null
        val (request, deferred) = pending
        val resolved = when {
            latestAccount() != request.accountPublicKey -> LocalAuthorizationResult.ContextChanged
            result.resultCode == Activity.RESULT_OK -> LocalAuthorizationResult.Authorized
            else -> LocalAuthorizationResult.Cancelled
        }
        deferred.complete(resolved)
    }

    DisposableEffect(Unit) {
        onDispose {
            val pending = pendingCredentialRequest
            pendingCredentialRequest = null
            pending?.second?.complete(LocalAuthorizationResult.Cancelled)
        }
    }

    return remember(context, lifecycleOwner, latestAccount, credentialLauncher) {
        val delegate = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
                val activity = context.findActivity()
                if (activity == null || activity.isFinishing || activity.isDestroyed) {
                    return LocalAuthorizationResult.Unavailable
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val biometricManager = activity.getSystemService(BiometricManager::class.java)
                    val authenticity = biometricManager?.canAuthenticate(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                    )
                    if (authenticity == BiometricManager.BIOMETRIC_SUCCESS) {
                        return authenticateWithPlatformBiometricPrompt(
                            activity = activity,
                            lifecycle = lifecycleOwner.lifecycle,
                            request = request,
                            currentAccountPublicKey = { latestAccount() },
                        )
                    }
                }
                val keyguardManager = activity.getSystemService(KeyguardManager::class.java)
                if (keyguardManager == null || !keyguardManager.isDeviceSecure) {
                    return LocalAuthorizationResult.Unavailable
                }
                @Suppress("DEPRECATION")
                val intent: Intent = keyguardManager.createConfirmDeviceCredentialIntent(
                    request.title,
                    request.subtitle,
                ) ?: return LocalAuthorizationResult.Unavailable
                if (pendingCredentialRequest != null) {
                    return LocalAuthorizationResult.Cancelled
                }
                val deferred = CompletableDeferred<LocalAuthorizationResult>()
                pendingCredentialRequest = request to deferred
                return try {
                    credentialLauncher.launch(intent)
                    deferred.await()
                } finally {
                    if (pendingCredentialRequest?.second === deferred) {
                        pendingCredentialRequest = null
                    }
                }
            }
        }

        GuardedLocalDeviceAuthorizer(
            delegate = delegate,
            currentAccountPublicKey = { latestAccount() },
            isForeground = { AppLifecycle.isVisible.value },
            // Keyguard credential fallback opens a system Activity which triggers ON_STOP until result delivery.
            failClosedOnBackground = false,
        )
    }
}

@RequiresApi(Build.VERSION_CODES.R)
private suspend fun authenticateWithPlatformBiometricPrompt(
    activity: Activity,
    lifecycle: Lifecycle,
    request: LocalAuthorizationRequest,
    currentAccountPublicKey: () -> String?,
): LocalAuthorizationResult {
    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || !AppLifecycle.isVisible.value) {
        return LocalAuthorizationResult.ContextChanged
    }
    return suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        var cancelledByContext = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                cancelledByContext = true
                signal.cancel()
            }
        }
        lifecycle.addObserver(observer)

        fun finish(result: LocalAuthorizationResult) {
            lifecycle.removeObserver(observer)
            if (continuation.isActive) {
                continuation.resume(result)
            }
        }

        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                val resolved = if (
                    cancelledByContext ||
                    currentAccountPublicKey() != request.accountPublicKey ||
                    !AppLifecycle.isVisible.value
                ) {
                    LocalAuthorizationResult.ContextChanged
                } else {
                    LocalAuthorizationResult.Authorized
                }
                finish(resolved)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                val resolved = when {
                    cancelledByContext || currentAccountPublicKey() != request.accountPublicKey ->
                        LocalAuthorizationResult.ContextChanged
                    errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED ->
                        LocalAuthorizationResult.Cancelled
                    errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL ->
                        LocalAuthorizationResult.Unavailable
                    else -> LocalAuthorizationResult.Failed(errString?.toString())
                }
                finish(resolved)
            }
        }

        continuation.invokeOnCancellation {
            lifecycle.removeObserver(observer)
            signal.cancel()
        }

        try {
            BiometricPrompt.Builder(activity)
                .setTitle(request.title)
                .setSubtitle(request.subtitle)
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
                .build()
                .authenticate(signal, activity.mainExecutor, callback)
        } catch (t: Throwable) {
            finish(LocalAuthorizationResult.Failed(t.message))
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
