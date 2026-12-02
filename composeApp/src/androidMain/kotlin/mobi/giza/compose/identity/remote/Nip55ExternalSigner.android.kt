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

    internal data class QueuedSigningRequest<T, P>(
        val target: T,
        val requestId: String?,
        val payload: P,
    )

    /**
     * Single-flight foreground signing queue: ensures at most one `ActivityResultLauncher.launch`
     * is active at a time (so concurrent signing requests queue instead of colliding), enforces
     * strict non-blank response ID matching (never falling back to FIFO on an unmatched non-blank
     * ID), and advances automatically when the active request completes or fails to launch.
     */
    internal class SingleFlightSigningQueue<T, P> {
        var inFlight: QueuedSigningRequest<T, P>? = null
            private set
        private val pending = ArrayDeque<QueuedSigningRequest<T, P>>()

        val pendingCount: Int get() = pending.size

        fun enqueue(request: QueuedSigningRequest<T, P>) {
            pending.addLast(request)
        }

        fun pollNextToLaunch(): QueuedSigningRequest<T, P>? {
            if (inFlight != null) return null
            val next = pending.removeFirstOrNull() ?: return null
            inFlight = next
            return next
        }

        fun clearFailedLaunch(failed: QueuedSigningRequest<T, P>): Boolean {
            if (inFlight === failed) {
                inFlight = null
                return true
            }
            return false
        }

        fun completeInFlight(
            responseId: String?,
            hasBatchResults: Boolean = false,
        ): QueuedSigningRequest<T, P>? {
            val current = inFlight ?: return null
            if (!hasBatchResults && !responseId.isNullOrBlank()) {
                if (current.requestId != null && current.requestId != responseId) {
                    return null
                }
            }
            inFlight = null
            return current
        }

        fun drainAll(): List<QueuedSigningRequest<T, P>> {
            val all = ArrayList<QueuedSigningRequest<T, P>>(pending.size + 1)
            inFlight?.let { all.add(it) }
            inFlight = null
            all.addAll(pending)
            pending.clear()
            return all
        }
    }

    private var loginLauncher: ActivityResultLauncher<Intent>? = null
    private var signingLauncher: ActivityResultLauncher<Intent>? = null
    private var boundOwner: LifecycleOwner? = null
    private var pendingLogin: CompletableDeferred<RemoteSignerConfig>? = null
    private var activeSigner: NostrSignerExternal? = null
    private var activeLauncherCallback: ((Intent) -> Unit)? = null
    private val signingQueue = SingleFlightSigningQueue<NostrSignerExternal, Intent>()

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
            val hasBatchResults = !result.data?.getStringExtra(EXTRA_BATCH_RESULTS).isNullOrBlank()
            val matched = synchronized(lock) {
                signingQueue.completeInFlight(responseId = responseId, hasBatchResults = hasBatchResults)
            }
            if (matched == null) {
                if (!responseId.isNullOrBlank()) {
                    logger.w("Ignoring NIP-55 signing response with unmatched request id=$responseId")
                }
                return@registerForActivityResult
            }
            val responseIntent = buildSigningResponseIntent(
                resultCode = result.resultCode,
                data = result.data,
                fallbackRequestId = matched.requestId,
            )
            runCatching { matched.target.newResponse(responseIntent) }
                .onFailure { err -> logger.w("Failed delivering NIP-55 signing response", err) }
            scheduleDispatchNextSigning()
        }

        synchronized(lock) {
            // Detach any prior launcher callback before replacing.
            detachCallbackLocked()
            boundOwner = activity
            loginLauncher = newLoginLauncher
            signingLauncher = newSigningLauncher
            attachCallbackLocked()
        }
        // Resume any signing requests queued while no Activity was bound (e.g. during rotation).
        scheduleDispatchNextSigning()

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
     * in-flight/queued signing requests are preserved so the recreated Activity's re-registered
     * `ActivityResultRegistry` launchers deliver Amber's result and drain queued requests without
     * dropping state. On terminal Activity finish (`isChangingConfigurations == false`), any
     * in-flight or queued login/signing requests are failed fast.
     */
    internal fun handleOwnerDestroyed(owner: LifecycleOwner, isChangingConfigurations: Boolean) {
        val abandonedSignings: List<QueuedSigningRequest<NostrSignerExternal, Intent>>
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
                abandonedSignings = signingQueue.drainAll()
            } else {
                abandonedSignings = emptyList()
            }
        }
        for (req in abandonedSignings) {
            runCatching { req.target.newResponse(buildCancelIntent(req.requestId)) }
                .onFailure { err -> logger.w("Failed cancelling abandoned NIP-55 signing request", err) }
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
        if (signingLauncher == null) return
        val callback: (Intent) -> Unit = { intent ->
            val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
            synchronized(lock) {
                signingQueue.enqueue(
                    QueuedSigningRequest(
                        target = signer,
                        requestId = requestId,
                        payload = intent,
                    )
                )
            }
            scheduleDispatchNextSigning()
        }
        activeLauncherCallback = callback
        signer.registerForegroundLauncher(callback)
    }

    private fun scheduleDispatchNextSigning() {
        mainHandler.post {
            val pair = synchronized(lock) {
                val launcher = signingLauncher ?: return@synchronized null
                val next = signingQueue.pollNextToLaunch() ?: return@synchronized null
                launcher to next
            } ?: return@post
            val (launcher, next) = pair
            runCatching { launcher.launch(next.payload) }
                .onFailure { err ->
                    synchronized(lock) {
                        signingQueue.clearFailedLaunch(next)
                    }
                    logger.w("Could not launch NIP-55 foreground signing intent", err)
                    runCatching { next.target.newResponse(buildCancelIntent(next.requestId)) }
                        .onFailure { deliveryErr ->
                            logger.w("Failed delivering launch-failure cancellation to NIP-55 signer", deliveryErr)
                        }
                    scheduleDispatchNextSigning()
                }
        }
    }

    private fun detachCallbackLocked() {
        val signer = activeSigner
        val callback = activeLauncherCallback
        if (signer != null && callback != null) {
            runCatching { signer.unregisterForegroundLauncher(callback) }
        }
        activeLauncherCallback = null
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
            signingQueue.drainAll()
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
