package mobi.giza.compose.security

enum class LocalAuthorizationAction {
    START_LINKING,
    APPROVE_LINK,
    REMOVE_DEVICE,
    ALLOW_REMOTE_SIGNING,
    CONFIRM_REMOTE_SIGNING,
}

sealed interface LocalAuthorizationResult {
    data object Authorized : LocalAuthorizationResult
    data object Cancelled : LocalAuthorizationResult
    data class Failed(val reason: String? = null) : LocalAuthorizationResult
    data object Unavailable : LocalAuthorizationResult
    data object ContextChanged : LocalAuthorizationResult
}

data class LocalAuthorizationRequest(
    val action: LocalAuthorizationAction,
    val accountPublicKey: String,
    val title: String,
    val subtitle: String,
)

interface LocalDeviceAuthorizer {
    suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult
}

/**
 * Enforces fail-closed account and foreground checks before and after delegating to [delegate].
 */
class GuardedLocalDeviceAuthorizer(
    private val delegate: LocalDeviceAuthorizer,
    private val currentAccountPublicKey: () -> String?,
    private val isForeground: () -> Boolean = { true },
    private val failClosedOnBackground: Boolean = true,
) : LocalDeviceAuthorizer {
    override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
        if (currentAccountPublicKey() != request.accountPublicKey) {
            return LocalAuthorizationResult.ContextChanged
        }
        if (failClosedOnBackground && !isForeground()) {
            return LocalAuthorizationResult.ContextChanged
        }
        val result = delegate.authorize(request)
        if (currentAccountPublicKey() != request.accountPublicKey) {
            return LocalAuthorizationResult.ContextChanged
        }
        if (failClosedOnBackground && !isForeground()) {
            return LocalAuthorizationResult.ContextChanged
        }
        return result
    }
}
