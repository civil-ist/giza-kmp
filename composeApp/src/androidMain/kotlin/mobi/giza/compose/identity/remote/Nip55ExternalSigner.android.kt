package mobi.giza.compose.identity.remote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType
import com.vitorpamplona.quartz.nip55AndroidSigner.api.SignerResult
import com.vitorpamplona.quartz.nip55AndroidSigner.api.permission.Permission
import com.vitorpamplona.quartz.nip55AndroidSigner.client.ExternalSignerLogin
import com.vitorpamplona.quartz.nip55AndroidSigner.client.NostrSignerExternal
import com.vitorpamplona.quartz.nip55AndroidSigner.client.getExternalSignersInstalled
import com.vitorpamplona.quartz.nip55AndroidSigner.client.isExternalSignerInstalled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Process-wide Android bridge connecting Giza's [MainActivity] activity-result launchers to
 * Quartz's NIP-55 [ExternalSignerLogin] and [NostrSignerExternal].
 *
 * - Background `ContentResolver` signing runs directly via [appContext] even when no Activity
 *   is in the foreground.
 * - Foreground interactive approvals (login or unremembered signing requests) route through
 *   the currently bound [ComponentActivity], and automatically re-bind across Activity
 *   recreation without leaking Activity references.
 */
object Nip55AndroidBridge {
    private val logger = Logger.withTag("Nip55AndroidBridge")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    internal data class PendingSigningRequest<T>(
        val target: T,
        val requestId: String?,
    )

    private var loginLauncher: ActivityResultLauncher<Intent>? = null
    private var signingLauncher: ActivityResultLauncher<Intent>? = null
    private var boundOwner: LifecycleOwner? = null
    private var pendingLogin: CompletableDeferred<RemoteSignerConfig>? = null
    private var activeSigner: NostrSignerExternal? = null
    private var activeLauncherCallback: ((Intent) -> Unit)? = null
    private val pendingSigningQueue = ArrayDeque<PendingSigningRequest<NostrSignerExternal>>()

    /**
     * Exact permissions Giza requests during one-tap NIP-55 login with Amber, derived directly
     * from [RemoteSignerPool.DEFAULT_SIGNED_EVENT_KINDS] so NIP-55 and NIP-46 never drift.
     */
    internal val DEFAULT_PERMISSIONS: List<Permission> = listOf(
        Permission(CommandType.GET_PUBLIC_KEY),
        Permission(CommandType.NIP44_ENCRYPT),
        Permission(CommandType.NIP44_DECRYPT),
    ) + RemoteSignerPool.DEFAULT_SIGNED_EVENT_KINDS.map { kind ->
        Permission(CommandType.SIGN_EVENT, kind)
    }

    fun init(applicationContext: Context) {
        appContext = applicationContext.applicationContext
    }

    /**
     * Registers NIP-55 ActivityResult launchers on [activity] (must be called in `onCreate`
     * before `STARTED`) and automatically unbinds in `onDestroy`.
     */
    fun bindActivity(activity: ComponentActivity) {
        init(activity.applicationContext)

        val newLoginLauncher = activity.registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val deferred = synchronized(lock) {
                val current = pendingLogin
                pendingLogin = null
                current
            } ?: return@registerForActivityResult

            if (result.resultCode != Activity.RESULT_OK || result.data == null) {
                deferred.completeExceptionally(CancellationException("External signer login cancelled"))
                return@registerForActivityResult
            }

            val parsed = runCatching { ExternalSignerLogin.parseResult(result.data!!) }
                .getOrElse { err ->
                    deferred.completeExceptionally(IllegalStateException("Failed to parse NIP-55 login response", err))
                    return@registerForActivityResult
                }

            when (parsed) {
                is SignerResult.RequestAddressed.Successful -> {
                    val pubkeyHex = normalizeNip55PubkeyHexOrNull(parsed.result.pubkey)
                    if (pubkeyHex == null) {
                        deferred.completeExceptionally(
                            IllegalStateException("External signer returned an invalid public key")
                        )
                        return@registerForActivityResult
                    }
                    val resolvedPackage = parsed.result.packageName
                        .takeIf { it.isNotBlank() }
                        ?: appContext?.let { ctx ->
                            runCatching { getExternalSignersInstalled(ctx) }
                                .getOrNull()
                                ?.singleOrNull()
                                ?.activityInfo
                                ?.packageName
                        }
                    if (resolvedPackage.isNullOrBlank()) {
                        deferred.completeExceptionally(
                            IllegalStateException("External signer did not report its package name")
                        )
                        return@registerForActivityResult
                    }
                    deferred.complete(
                        RemoteSignerConfig.nip55(
                            userPublicKey = pubkeyHex,
                            signerPackageName = resolvedPackage,
                            hostKeySeed = RandomInstance.bytes(32),
                        )
                    )
                }
                is SignerResult.RequestAddressed.ManuallyRejected -> {
                    deferred.completeExceptionally(CancellationException("External signer login rejected"))
                }
                else -> {
                    deferred.completeExceptionally(
                        IllegalStateException("External signer login failed: $parsed")
                    )
                }
            }
        }

        val newSigningLauncher = activity.registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val responseId = result.data?.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
            val matched = synchronized(lock) {
                dequeuePending(pendingSigningQueue, responseId)
            } ?: return@registerForActivityResult
            val responseIntent = buildSigningResponseIntent(
                resultCode = result.resultCode,
                data = result.data,
                fallbackRequestId = matched.requestId,
            )
            matched.target.newResponse(responseIntent)
        }

        synchronized(lock) {
            // Detach any prior launcher callback before replacing.
            detachCallbackLocked()
            boundOwner = activity
            loginLauncher = newLoginLauncher
            signingLauncher = newSigningLauncher
            attachCallbackLocked()
        }

        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                handleOwnerDestroyed(owner, isChangingConfigurations = activity.isChangingConfigurations)
            }
        })
    }

    /**
     * Unbinds launchers when the tracked Activity is destroyed.
     *
     * On configuration-driven recreation (`isChangingConfigurations == true`), `pendingLogin` and
     * in-flight signing requests are preserved so the recreated Activity's re-registered
     * `ActivityResultRegistry` launchers deliver Amber's result without dropping the login or
     * signing request. On terminal Activity finish (`isChangingConfigurations == false`), any
     * in-flight login or signing requests are failed fast.
     */
    internal fun handleOwnerDestroyed(owner: LifecycleOwner, isChangingConfigurations: Boolean) {
        val abandonedSignings: List<PendingSigningRequest<NostrSignerExternal>>
        synchronized(lock) {
            if (boundOwner !== owner) return
            detachCallbackLocked()
            boundOwner = null
            loginLauncher = null
            signingLauncher = null
            if (!isChangingConfigurations) {
                pendingLogin?.completeExceptionally(
                    CancellationException("Activity destroyed during NIP-55 login")
                )
                pendingLogin = null
                abandonedSignings = pendingSigningQueue.toList()
                pendingSigningQueue.clear()
            } else {
                abandonedSignings = emptyList()
            }
        }
        for (req in abandonedSignings) {
            runCatching { req.target.newResponse(buildCancelIntent(req.requestId)) }
        }
    }

    internal fun isAvailable(): Boolean {
        val ctx = appContext ?: return false
        return runCatching { isExternalSignerInstalled(ctx) }.getOrDefault(false)
    }

    internal suspend fun connect(): RemoteSignerConfig {
        val ctx = appContext ?: throw IllegalStateException("Android application context is not initialized")
        if (!isAvailable()) {
            throw IllegalStateException("No NIP-55 external signer app (such as Amber) is installed")
        }
        val launcher = synchronized(lock) { loginLauncher }
            ?: throw IllegalStateException("No foreground Activity available to launch external signer")

        val deferred = CompletableDeferred<RemoteSignerConfig>()
        synchronized(lock) {
            pendingLogin?.completeExceptionally(CancellationException("Superseded by a new NIP-55 login"))
            pendingLogin = deferred
        }

        val intent = ExternalSignerLogin.createIntent(DEFAULT_PERMISSIONS)
        withContext(Dispatchers.Main) {
            runCatching { launcher.launch(intent) }.onFailure { err ->
                synchronized(lock) {
                    if (pendingLogin === deferred) pendingLogin = null
                }
                deferred.completeExceptionally(
                    IllegalStateException("Could not launch external signer", err)
                )
            }
        }

        return try {
            deferred.await()
        } catch (e: CancellationException) {
            synchronized(lock) {
                if (pendingLogin === deferred) pendingLogin = null
            }
            throw e
        }
    }

    internal fun createSigner(config: RemoteSignerConfig): NostrSigner {
        require(config.signerKind == RemoteSignerKind.NIP55) {
            "Expected NIP55 config, got ${config.signerKind}"
        }
        val packageName = requireNotNull(config.signerPackageName?.takeIf { it.isNotBlank() }) {
            "NIP-55 config is missing signerPackageName"
        }
        val ctx = appContext ?: throw IllegalStateException("Android application context is not initialized")
        val signer = NostrSignerExternal(
            pubKey = config.userPublicKey,
            packageName = packageName,
            contentResolver = ctx.contentResolver,
        )
        synchronized(lock) {
            detachCallbackLocked()
            activeSigner = signer
            attachCallbackLocked()
        }
        logger.i("Activated NIP-55 external signer ($packageName) for ${config.userPublicKey.take(8)}…")
        return signer
    }

    internal fun detachSigner(signer: NostrSigner) {
        if (signer !is NostrSignerExternal) return
        synchronized(lock) {
            if (activeSigner === signer) {
                detachCallbackLocked()
                activeSigner = null
            }
        }
    }

    private fun attachCallbackLocked() {
        val signer = activeSigner ?: return
        val launcher = signingLauncher ?: return
        val callback: (Intent) -> Unit = { intent ->
            val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
            val pending = PendingSigningRequest(target = signer, requestId = requestId)
            mainHandler.post {
                synchronized(lock) {
                    pendingSigningQueue.addLast(pending)
                }
                runCatching { launcher.launch(intent) }
                    .onFailure { err ->
                        synchronized(lock) {
                            pendingSigningQueue.remove(pending)
                        }
                        logger.w("Could not launch NIP-55 foreground signing intent", err)
                        signer.newResponse(buildCancelIntent(requestId))
                    }
            }
        }
        activeLauncherCallback = callback
        signer.registerForegroundLauncher(callback)
    }

    private fun detachCallbackLocked() {
        val signer = activeSigner
        val callback = activeLauncherCallback
        if (signer != null && callback != null) {
            runCatching { signer.unregisterForegroundLauncher(callback) }
        }
        activeLauncherCallback = null
    }

    internal fun <T> dequeuePending(
        queue: ArrayDeque<PendingSigningRequest<T>>,
        responseId: String?,
    ): PendingSigningRequest<T>? {
        if (!responseId.isNullOrBlank()) {
            val idx = queue.indexOfFirst { it.requestId == responseId }
            if (idx >= 0) return queue.removeAt(idx)
        }
        return queue.removeFirstOrNull()
    }

    internal fun buildSigningResponseIntent(
        resultCode: Int,
        data: Intent?,
        fallbackRequestId: String?,
    ): Intent {
        if (resultCode != Activity.RESULT_OK || data == null) {
            return buildCancelIntent(fallbackRequestId)
        }
        val hasId = !data.getStringExtra(EXTRA_REQUEST_ID).isNullOrBlank()
        val hasBatchResults = !data.getStringExtra(EXTRA_BATCH_RESULTS).isNullOrBlank()
        if (!hasId && !hasBatchResults && !fallbackRequestId.isNullOrBlank()) {
            return Intent(data).apply {
                putExtra(EXTRA_REQUEST_ID, fallbackRequestId)
            }
        }
        return data
    }

    internal fun buildCancelIntent(requestId: String?): Intent = Intent().apply {
        if (!requestId.isNullOrBlank()) {
            putExtra(EXTRA_REQUEST_ID, requestId)
            putExtra(EXTRA_REJECTED, true)
        }
    }

    /** Test-only hooks for deterministic lifecycle unit tests without Robolectric. */
    internal fun installStateForTest(
        owner: LifecycleOwner?,
        loginDeferred: CompletableDeferred<RemoteSignerConfig>?,
    ) {
        synchronized(lock) {
            detachCallbackLocked()
            boundOwner = owner
            loginLauncher = null
            signingLauncher = null
            pendingLogin = loginDeferred
            activeSigner = null
            pendingSigningQueue.clear()
        }
    }

    internal fun pendingLoginForTest(): CompletableDeferred<RemoteSignerConfig>? =
        synchronized(lock) { pendingLogin }

    internal fun boundOwnerForTest(): LifecycleOwner? =
        synchronized(lock) { boundOwner }

    private const val EXTRA_REQUEST_ID = "id"
    private const val EXTRA_REJECTED = "rejected"
    private const val EXTRA_BATCH_RESULTS = "results"
}

actual fun isNip55SignerAvailable(): Boolean = Nip55AndroidBridge.isAvailable()

actual suspend fun connectNip55Signer(): RemoteSignerConfig = Nip55AndroidBridge.connect()

actual fun createNip55Signer(config: RemoteSignerConfig): NostrSigner = Nip55AndroidBridge.createSigner(config)

actual fun detachNip55Signer(signer: NostrSigner) = Nip55AndroidBridge.detachSigner(signer)
