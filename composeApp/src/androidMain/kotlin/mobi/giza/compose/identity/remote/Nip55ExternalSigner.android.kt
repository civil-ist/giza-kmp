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

    private var loginLauncher: ActivityResultLauncher<Intent>? = null
    private var signingLauncher: ActivityResultLauncher<Intent>? = null
    private var boundOwner: LifecycleOwner? = null
    private var pendingLogin: CompletableDeferred<RemoteSignerConfig>? = null
    private var activeSigner: NostrSignerExternal? = null
    private var activeLauncherCallback: ((Intent) -> Unit)? = null

    /**
     * Exact permissions Giza requests during one-tap NIP-55 login with Amber:
     * profile/relay/Marmot KeyPackage/NIP-17 seal/NIP-42 AUTH/NIP-98 HTTP signing + NIP-44.
     */
    private val DEFAULT_PERMISSIONS: List<Permission> = listOf(
        Permission(CommandType.GET_PUBLIC_KEY),
        Permission(CommandType.NIP44_ENCRYPT),
        Permission(CommandType.NIP44_DECRYPT),
        Permission(CommandType.SIGN_EVENT, 0),
        Permission(CommandType.SIGN_EVENT, 3),
        Permission(CommandType.SIGN_EVENT, 13),
        Permission(CommandType.SIGN_EVENT, 443),
        Permission(CommandType.SIGN_EVENT, 10002),
        Permission(CommandType.SIGN_EVENT, 10044),
        Permission(CommandType.SIGN_EVENT, 10050),
        Permission(CommandType.SIGN_EVENT, 10051),
        Permission(CommandType.SIGN_EVENT, 22242),
        Permission(CommandType.SIGN_EVENT, 27235),
    )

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
            val signer = synchronized(lock) { activeSigner } ?: return@registerForActivityResult
            // Deliver even an empty Intent on cancel so Quartz's IntentRequestManager resolves
            // promptly rather than waiting for its timeout.
            signer.newResponse(result.data ?: Intent())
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
                synchronized(lock) {
                    if (boundOwner === owner) {
                        detachCallbackLocked()
                        boundOwner = null
                        loginLauncher = null
                        signingLauncher = null
                        pendingLogin?.completeExceptionally(
                            CancellationException("Activity destroyed during NIP-55 login")
                        )
                        pendingLogin = null
                    }
                }
            }
        })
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
            mainHandler.post {
                runCatching { launcher.launch(intent) }
                    .onFailure { err ->
                        logger.w("Could not launch NIP-55 foreground signing intent", err)
                        signer.newResponse(Intent())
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
}

actual fun isNip55SignerAvailable(): Boolean = Nip55AndroidBridge.isAvailable()

actual suspend fun connectNip55Signer(): RemoteSignerConfig = Nip55AndroidBridge.connect()

actual fun createNip55Signer(config: RemoteSignerConfig): NostrSigner = Nip55AndroidBridge.createSigner(config)

actual fun detachNip55Signer(signer: NostrSigner) = Nip55AndroidBridge.detachSigner(signer)
