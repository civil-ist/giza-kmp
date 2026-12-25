package mobi.giza.compose.ui.platform

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.device_auth_cancel
import mobi.giza.compose.resources.device_auth_incorrect_passphrase
import mobi.giza.compose.resources.device_auth_passphrase_label
import mobi.giza.compose.resources.device_auth_verify
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.security.*

@Composable
actual fun rememberPlatformLocalAuthorizer(
    platformContext: PlatformContext,
    currentAccountPublicKey: () -> String?,
): LocalDeviceAuthorizer {
    val latestAccount by rememberUpdatedState(currentAccountPublicKey)
    val currentAccount = currentAccountPublicKey()
    val lifecycleOwner = LocalLifecycleOwner.current
    val appVisible by AppLifecycle.isVisible.collectAsState()
    val scope = rememberCoroutineScope()

    var pendingPrompt by remember { mutableStateOf<PendingDesktopAuthPrompt?>(null) }
    var passphrase by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    fun finishPrompt(result: LocalAuthorizationResult) {
        val current = pendingPrompt ?: return
        pendingPrompt = null
        passphrase = ""
        busy = false
        errorMessage = null
        current.deferred.complete(result)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                finishPrompt(LocalAuthorizationResult.ContextChanged)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            finishPrompt(LocalAuthorizationResult.Cancelled)
        }
    }

    LaunchedEffect(appVisible, currentAccount, pendingPrompt) {
        val active = pendingPrompt ?: return@LaunchedEffect
        if (!appVisible || currentAccount != active.request.accountPublicKey) {
            finishPrompt(LocalAuthorizationResult.ContextChanged)
        }
    }

    val incorrectPassphraseText = stringResource(Res.string.device_auth_incorrect_passphrase)

    val active = pendingPrompt
    if (active != null) {
        fun submit() {
            if (busy || passphrase.isEmpty()) return
            if (latestAccount() != active.request.accountPublicKey || !AppLifecycle.isVisible.value) {
                finishPrompt(LocalAuthorizationResult.ContextChanged)
                return
            }
            val candidate = passphrase
            busy = true
            errorMessage = null
            scope.launch {
                val verified = withContext(Dispatchers.Default) {
                    val chars = candidate.toCharArray()
                    try {
                        DesktopKeyStoreBootstrap.verifyPassphrase(chars, platformContext.applicationDir)
                    } finally {
                        chars.fill('\u0000')
                    }
                }
                if (pendingPrompt?.deferred !== active.deferred) return@launch
                if (latestAccount() != active.request.accountPublicKey || !AppLifecycle.isVisible.value) {
                    finishPrompt(LocalAuthorizationResult.ContextChanged)
                    return@launch
                }
                busy = false
                if (verified) {
                    finishPrompt(LocalAuthorizationResult.Authorized)
                } else {
                    passphrase = ""
                    errorMessage = incorrectPassphraseText
                }
            }
        }

        AlertDialog(
            onDismissRequest = { if (!busy) finishPrompt(LocalAuthorizationResult.Cancelled) },
            title = { Text(active.request.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(
                        text = active.request.subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            errorMessage = null
                        },
                        label = { Text(stringResource(Res.string.device_auth_passphrase_label)) },
                        singleLine = true,
                        enabled = !busy,
                        isError = errorMessage != null,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(UiTestTags.DEVICE_AUTH_PASSPHRASE_FIELD),
                    )
                    errorMessage?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = ::submit,
                    enabled = !busy && passphrase.isNotEmpty(),
                    modifier = Modifier.testTag(UiTestTags.DEVICE_AUTH_CONFIRM_BUTTON),
                ) {
                    Text(stringResource(Res.string.device_auth_verify))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { finishPrompt(LocalAuthorizationResult.Cancelled) },
                    enabled = !busy,
                ) {
                    Text(stringResource(Res.string.device_auth_cancel))
                }
            },
        )
    }

    val delegate = remember {
        object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
                if (pendingPrompt != null) {
                    return LocalAuthorizationResult.Cancelled
                }
                val deferred = CompletableDeferred<LocalAuthorizationResult>()
                pendingPrompt = PendingDesktopAuthPrompt(request, deferred)
                return try {
                    deferred.await()
                } finally {
                    if (pendingPrompt?.deferred === deferred) {
                        pendingPrompt = null
                        passphrase = ""
                        busy = false
                        errorMessage = null
                    }
                }
            }
        }
    }

    return remember(latestAccount) {
        GuardedLocalDeviceAuthorizer(
            delegate = delegate,
            currentAccountPublicKey = { latestAccount() },
            isForeground = {
                AppLifecycle.isVisible.value &&
                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            },
        )
    }
}

private data class PendingDesktopAuthPrompt(
    val request: LocalAuthorizationRequest,
    val deferred: CompletableDeferred<LocalAuthorizationResult>,
)
