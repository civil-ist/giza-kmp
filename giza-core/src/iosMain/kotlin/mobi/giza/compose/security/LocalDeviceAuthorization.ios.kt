package mobi.giza.compose.security

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.suspendCancellableCoroutine
import mobi.giza.compose.AppLifecycle
import platform.Foundation.NSError
import platform.LocalAuthentication.LAContext
import platform.LocalAuthentication.LAErrorAppCancel
import platform.LocalAuthentication.LAErrorBiometryNotAvailable
import platform.LocalAuthentication.LAErrorBiometryNotEnrolled
import platform.LocalAuthentication.LAErrorPasscodeNotSet
import platform.LocalAuthentication.LAErrorSystemCancel
import platform.LocalAuthentication.LAErrorUserCancel
import platform.LocalAuthentication.LAPolicyDeviceOwnerAuthentication
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

@OptIn(ExperimentalForeignApi::class)
private suspend fun evaluateIosLocalAuth(
    request: LocalAuthorizationRequest,
    currentAccountPublicKey: () -> String?,
): LocalAuthorizationResult = suspendCancellableCoroutine { continuation ->
    val context = LAContext()
    val canEvaluate = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        context.canEvaluatePolicy(LAPolicyDeviceOwnerAuthentication, error = error.ptr)
    }
    if (!canEvaluate) {
        context.invalidate()
        if (continuation.isActive) {
            continuation.resume(LocalAuthorizationResult.Unavailable)
        }
        return@suspendCancellableCoroutine
    }

    continuation.invokeOnCancellation {
        context.invalidate()
    }

    context.evaluatePolicy(
        policy = LAPolicyDeviceOwnerAuthentication,
        localizedReason = request.subtitle,
    ) { success, error ->
        dispatch_async(dispatch_get_main_queue()) {
            context.invalidate()
            if (!continuation.isActive) return@dispatch_async
            val resolved = when {
                currentAccountPublicKey() != request.accountPublicKey || !AppLifecycle.isVisible.value ->
                    LocalAuthorizationResult.ContextChanged
                success -> LocalAuthorizationResult.Authorized
                else -> when (error?.code) {
                    LAErrorUserCancel,
                    LAErrorSystemCancel,
                    LAErrorAppCancel,
                    -> LocalAuthorizationResult.Cancelled

                    LAErrorPasscodeNotSet,
                    LAErrorBiometryNotAvailable,
                    LAErrorBiometryNotEnrolled,
                    -> LocalAuthorizationResult.Unavailable

                    else -> LocalAuthorizationResult.Failed(error?.localizedDescription)
                }
            }
            continuation.resume(resolved)
        }
    }
}
