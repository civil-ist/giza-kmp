package mobi.giza.compose.identity.remote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType
import com.vitorpamplona.quartz.nip55AndroidSigner.api.SignerResult
import com.vitorpamplona.quartz.nip55AndroidSigner.api.foreground.intents.results.IntentResult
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

    internal const val SIGNING_REQUEST_TIMEOUT_MS: Long = 30_000L

    internal data class QueuedSigningRequest<T, P>(
        val generation: Long,
        val target: T,
        val requestId: String?,
        val payload: P,
        val deadlineMs: Long,
    ) {
        val registryKey: String get() = "$SIGNING_KEY_PREFIX$generation"
    }

    internal data class PollResult<T, P>(
        val expired: List<QueuedSigningRequest<T, P>>,
        val nextToLaunch: QueuedSigningRequest<T, P>?,
    )

    /**
     * Single-flight, generation-isolated, deadline-aware foreground signing queue:
     * - Assigns each request a monotonic [QueuedSigningRequest.generation] and unique
     *   `ActivityResultRegistry` key so late results (including ID-less cancellations) from
     *   a timed-out Activity can NEVER match or disrupt a newer in-flight request.
     * - Ensures at most one foreground signing Activity is active at a time, and only launches
     *   the next queued request when the host Activity is in the foreground (`STARTED`).
     * - Evicts timed-out in-flight and queued requests at Quartz's 30s deadline so one hung
     *   signer prompt can never wedge the queue or launch an already-expired request.
     * - Enforces strict generation + response-ID matching for both single and batch (`"results"`)
     *   payloads, never falling back to FIFO on an unmatched non-blank ID or accepting an
     *   arbitrary ID when the active request has no ID.
     */
    internal class SingleFlightSigningQueue<T, P> {
        private var nextGeneration: Long = 1L
        var inFlight: QueuedSigningRequest<T, P>? = null
            private set
        private val pending = ArrayDeque<QueuedSigningRequest<T, P>>()

        val pendingCount: Int get() = pending.size

        fun enqueue(
            target: T,
            requestId: String?,
            payload: P,
            deadlineMs: Long,
        ): QueuedSigningRequest<T, P> {
            val request = QueuedSigningRequest(
                generation = nextGeneration++,
                target = target,
                requestId = requestId,
                payload = payload,
                deadlineMs = deadlineMs,
            )
            pending.addLast(request)
            return request
        }

        /** Evicts any expired in-flight and queued requests as of [nowMs]. */
        fun evictExpired(nowMs: Long): List<QueuedSigningRequest<T, P>> {
            val expired = mutableListOf<QueuedSigningRequest<T, P>>()
            inFlight?.let { current ->
                if (nowMs >= current.deadlineMs) {
                    expired.add(current)
                    inFlight = null
                }
            }
            if (pending.isNotEmpty()) {
                val retained = ArrayDeque<QueuedSigningRequest<T, P>>(pending.size)
                for (item in pending) {
                    if (nowMs >= item.deadlineMs) {
                        expired.add(item)
                    } else {
                        retained.addLast(item)
                    }
                }
                pending.clear()
                pending.addAll(retained)
            }
            return expired
        }

        /**
         * Evicts expired requests as of [nowMs]; if [canLaunch] is true and idle, pops the next
         * live request into [inFlight]. Passing `canLaunch = false` (e.g. while an external signer
         * Activity is covering Giza and our Activity is `STOPPED`) evicts expired entries without
         * colliding a new launch on top of the still-open signer Activity.
         */
        fun advanceAndPollNext(nowMs: Long, canLaunch: Boolean = true): PollResult<T, P> {
            val expired = evictExpired(nowMs)
            if (!canLaunch || inFlight != null) {
                return PollResult(expired = expired, nextToLaunch = null)
            }
            val next = pending.removeFirstOrNull()
            inFlight = next
            return PollResult(expired = expired, nextToLaunch = next)
        }

        fun clearFailedLaunch(failed: QueuedSigningRequest<T, P>): Boolean {
            if (inFlight === failed) {
                inFlight = null
                return true
            }
            return false
        }

        fun completeInFlight(
            generation: Long,
            responseId: String?,
            hasBatchPayload: Boolean = false,
            batchResponseIds: Set<String> = emptySet(),
        ): QueuedSigningRequest<T, P>? {
            val current = inFlight ?: return null
            if (current.generation != generation) return null
            if (hasBatchPayload) {
                val activeId = current.requestId ?: return null
                if (activeId !in batchResponseIds) return null
            } else if (!responseId.isNullOrBlank()) {
                val activeId = current.requestId ?: return null
                if (activeId != responseId) return null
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

    internal data class PendingLoginRequest(
        val generation: Long,
        val deferred: CompletableDeferred<RemoteSignerConfig>,
    ) {
        val registryKey: String get() = "$LOGIN_KEY_PREFIX$generation"
    }

    /**
     * Single-flight, generation-isolated login state: prevents overlapping `connect()` calls
     * from overwriting an active deferred or cross-completing callers, requires a foreground
     * (`STARTED`) Activity at dispatch time, and ensures late results from a superseded or
     * cancelled generation cannot resolve a newer login.
     */
    internal class SingleFlightLoginSlot {
        private var nextGeneration: Long = 1L
        var active: PendingLoginRequest? = null
            private set

        fun tryStart(hasForegroundActivity: Boolean): PendingLoginRequest {
            if (active != null) {
                throw IllegalStateException("An external signer login is already in progress")
            }
            if (!hasForegroundActivity) {
                throw IllegalStateException("Activity must be in the foreground to launch external signer")
            }
            val request = PendingLoginRequest(
                generation = nextGeneration++,
                deferred = CompletableDeferred(),
            )
            active = request
            return request
        }

        fun complete(generation: Long): PendingLoginRequest? {
            val current = active ?: return null
            if (current.generation != generation) return null
            active = null
            return current
        }

        fun clearIfMatching(request: PendingLoginRequest): Boolean {
            if (active === request) {
                active = null
                return true
            }
            return false
        }

        fun drain(): PendingLoginRequest? {
            val current = active
            active = null
            return current
        }

        internal fun setForTest(request: PendingLoginRequest?) {
            active = request
            if (request != null && nextGeneration <= request.generation) {
                nextGeneration = request.generation + 1L
            }
        }
    }

    private var activeLoginLauncher: ActivityResultLauncher<Intent>? = null
    private var activeLoginGeneration: Long? = null
    private var activeSigningLauncher: ActivityResultLauncher<Intent>? = null
    private var activeSigningGeneration: Long? = null
    private var boundActivity: ComponentActivity? = null
    private var boundOwner: LifecycleOwner? = null
    private var isActivityStarted: Boolean = false
    private var activeSigner: NostrSignerExternal? = null
    private var activeLauncherCallback: ((Intent) -> Unit)? = null
    private var activeWatchdog: Runnable? = null
    private val loginSlot = SingleFlightLoginSlot()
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
     * Binds [activity] to the NIP-55 bridge (call in `onCreate` before `STARTED`), re-registering
     * any in-flight login or signing `ActivityResultRegistry` keys preserved across rotation and
     * automatically unbinding in `onDestroy`.
     */
    fun bindActivity(activity: ComponentActivity) {
        init(activity.applicationContext)

        val nowMs = SystemClock.elapsedRealtime()
        val oldLoginLauncher: ActivityResultLauncher<Intent>?
        val oldSigningLauncher: ActivityResultLauncher<Intent>?
        val loginToRebind: PendingLoginRequest?
        val inFlightToRebind: QueuedSigningRequest<NostrSignerExternal, Intent>?
        synchronized(lock) {
            // Detach any prior launcher callback before replacing.
            detachCallbackLocked()
            oldLoginLauncher = takeActiveLoginLauncherLocked()
            oldSigningLauncher = takeActiveSigningLauncherLocked()
            boundActivity = activity
            boundOwner = activity
            isActivityStarted = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            attachCallbackLocked()
            loginToRebind = loginSlot.active
            inFlightToRebind = signingQueue.inFlight?.also { armWatchdogLocked(it, nowMs) }
        }
        oldLoginLauncher?.let { runCatching { it.unregister() } }
        oldSigningLauncher?.let { runCatching { it.unregister() } }

        // Re-register the exact ActivityResultRegistry key for any in-flight login preserved
        // across Activity rotation so Android delivers Amber's result to the recreated Activity.
        if (loginToRebind != null) {
            val reboundLogin = registerLoginLauncher(activity, loginToRebind)
            var staleLoginRebound = false
            synchronized(lock) {
                if (boundActivity === activity && loginSlot.active?.generation == loginToRebind.generation) {
                    activeLoginLauncher = reboundLogin
                    activeLoginGeneration = loginToRebind.generation
                } else {
                    staleLoginRebound = true
                }
            }
            if (staleLoginRebound) {
                runCatching { reboundLogin.unregister() }
            }
        }

        // Re-register the exact ActivityResultRegistry key for any in-flight signing request
        // preserved across Activity rotation so Android delivers its pending result to the new
        // Activity without colliding with or misdelivering to newer generations.
        if (inFlightToRebind != null) {
            val rebound = registerSigningLauncher(activity, inFlightToRebind)
            var staleRebound = false
            synchronized(lock) {
                if (boundActivity === activity && signingQueue.inFlight?.generation == inFlightToRebind.generation) {
                    activeSigningLauncher = rebound
                    activeSigningGeneration = inFlightToRebind.generation
                } else {
                    staleRebound = true
                }
            }
            if (staleRebound) {
                runCatching { rebound.unregister() }
            }
        }
        // Evict any requests expired during rotation and resume queued launches when foregrounded.
        scheduleDispatchNextSigning()

        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                val shouldDispatch = synchronized(lock) {
                    if (boundOwner === owner) {
                        isActivityStarted = true
                        true
                    } else {
                        false
                    }
                }
                if (shouldDispatch) {
                    scheduleDispatchNextSigning()
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                synchronized(lock) {
                    if (boundOwner === owner) {
                        isActivityStarted = false
                    }
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                handleOwnerDestroyed(owner, isChangingConfigurations = activity.isChangingConfigurations)
            }
        })
    }

    private fun registerLoginLauncher(
        activity: ComponentActivity,
        request: PendingLoginRequest,
    ): ActivityResultLauncher<Intent> {
        val generation = request.generation
        return activity.activityResultRegistry.register(
            request.registryKey,
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            handleLoginActivityResult(generation, result)
        }
    }

    private fun handleLoginActivityResult(generation: Long, result: ActivityResult) {
        val matched: PendingLoginRequest?
        val launcherToUnregister: ActivityResultLauncher<Intent>?
        synchronized(lock) {
            matched = loginSlot.complete(generation)
            launcherToUnregister = if (matched != null) {
                takeActiveLoginLauncherLocked(expectedGeneration = generation)
            } else {
                null
            }
        }
        launcherToUnregister?.let { runCatching { it.unregister() } }
        val deferred = matched?.deferred ?: run {
            logger.w("Ignoring stale/unmatched NIP-55 login response (gen=$generation)")
            return
        }

        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            deferred.completeExceptionally(CancellationException("External signer login cancelled"))
            return
        }

        val parsed = runCatching { ExternalSignerLogin.parseResult(result.data!!) }
            .getOrElse { err ->
                deferred.completeExceptionally(IllegalStateException("Failed to parse NIP-55 login response", err))
                return
            }

        when (parsed) {
            is SignerResult.RequestAddressed.Successful -> {
                val pubkeyHex = normalizeNip55PubkeyHexOrNull(parsed.result.pubkey)
                if (pubkeyHex == null) {
                    deferred.completeExceptionally(
                        IllegalStateException("External signer returned an invalid public key")
                    )
                    return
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
                    return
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

    private fun registerSigningLauncher(
        activity: ComponentActivity,
        request: QueuedSigningRequest<NostrSignerExternal, Intent>,
    ): ActivityResultLauncher<Intent> {
        val generation = request.generation
        return activity.activityResultRegistry.register(
            request.registryKey,
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            handleSigningActivityResult(generation, result)
        }
    }

    private fun handleSigningActivityResult(generation: Long, result: ActivityResult) {
        val responseId = result.data?.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
        val batchJson = result.data?.getStringExtra(EXTRA_BATCH_RESULTS)?.takeIf { it.isNotBlank() }
        val batchResponseIds = if (batchJson != null) {
            runCatching {
                IntentResult.fromJsonArray(batchJson)
                    .mapNotNull { it.id?.takeIf(String::isNotBlank) }
                    .toSet()
            }.getOrDefault(emptySet())
        } else {
            emptySet()
        }
        val matched: QueuedSigningRequest<NostrSignerExternal, Intent>?
        val launcherToUnregister: ActivityResultLauncher<Intent>?
        synchronized(lock) {
            matched = signingQueue.completeInFlight(
                generation = generation,
                responseId = responseId,
                hasBatchPayload = batchJson != null,
                batchResponseIds = batchResponseIds,
            )
            if (matched != null) {
                cancelWatchdogLocked()
                launcherToUnregister = takeActiveSigningLauncherLocked(expectedGeneration = generation)
            } else {
                launcherToUnregister = null
            }
        }
        launcherToUnregister?.let { runCatching { it.unregister() } }
        if (matched == null) {
            logger.w(
                "Ignoring stale/unmatched NIP-55 signing response (gen=$generation, id=$responseId, batchIds=$batchResponseIds)"
            )
            return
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
        val abandonedLogin: PendingLoginRequest?
        val loginLauncherToUnregister: ActivityResultLauncher<Intent>?
        val signingLauncherToUnregister: ActivityResultLauncher<Intent>?
        synchronized(lock) {
            if (boundOwner !== owner) return
            detachCallbackLocked()
            loginLauncherToUnregister = takeActiveLoginLauncherLocked()
            signingLauncherToUnregister = takeActiveSigningLauncherLocked()
            boundActivity = null
            boundOwner = null
            isActivityStarted = false
            if (!isChangingConfigurations) {
                cancelWatchdogLocked()
                abandonedLogin = loginSlot.drain()
                abandonedSignings = signingQueue.drainAll()
            } else {
                abandonedLogin = null
                abandonedSignings = emptyList()
            }
        }
        // Unregistering drops the old Activity callback references while AndroidX ActivityResultRegistry
        // preserves launchedKeys' request-code mappings for the recreated Activity to re-register.
        loginLauncherToUnregister?.let { runCatching { it.unregister() } }
        signingLauncherToUnregister?.let { runCatching { it.unregister() } }
        abandonedLogin?.deferred?.completeExceptionally(
            CancellationException("Activity destroyed during NIP-55 login")
        )
        cancelRequests(abandonedSignings, reason = "abandoned on Activity destroy")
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
        val intent = ExternalSignerLogin.createIntent(DEFAULT_PERMISSIONS)
        val request: PendingLoginRequest = withContext(Dispatchers.Main) {
            val activity: ComponentActivity
            val created: PendingLoginRequest
            synchronized(lock) {
                val currentActivity = boundActivity
                val hasForeground = currentActivity != null && isActivityStarted
                created = loginSlot.tryStart(hasForegroundActivity = hasForeground)
                activity = currentActivity!!
            }

            val registeredLauncher = registerLoginLauncher(activity, created)
            val stillActive = synchronized(lock) {
                if (boundActivity === activity && loginSlot.active === created) {
                    activeLoginLauncher = registeredLauncher
                    activeLoginGeneration = created.generation
                    true
                } else {
                    false
                }
            }
            if (!stillActive) {
                runCatching { registeredLauncher.unregister() }
                val cleared = synchronized(lock) { loginSlot.clearIfMatching(created) }
                if (cleared) {
                    created.deferred.completeExceptionally(
                        CancellationException("Activity changed before external signer could launch")
                    )
                }
                throw CancellationException("Activity changed before external signer could launch")
            }

            runCatching { registeredLauncher.launch(intent) }.onFailure { err ->
                val failedLauncher = synchronized(lock) {
                    if (loginSlot.clearIfMatching(created)) {
                        takeActiveLoginLauncherLocked(expectedGeneration = created.generation)
                    } else {
                        null
                    }
                }
                failedLauncher?.let { runCatching { it.unregister() } }
                val failure = IllegalStateException("Could not launch external signer", err)
                created.deferred.completeExceptionally(failure)
                throw failure
            }
            created
        }

        return try {
            request.deferred.await()
        } catch (e: CancellationException) {
            cancelPendingLogin(request)
            throw e
        }
    }

    /**
     * Clears [request] from [loginSlot] if it is still the active login and schedules
     * `@MainThread` cleanup of its `ActivityResultLauncher` without suspending inside a
     * cancelled coroutine context.
     */
    internal fun cancelPendingLogin(
        request: PendingLoginRequest,
        unregister: (ActivityResultLauncher<Intent>) -> Unit = ::unregisterOnMain,
    ): Boolean {
        val cleared: Boolean
        val launcherToUnregister: ActivityResultLauncher<Intent>?
        synchronized(lock) {
            cleared = loginSlot.clearIfMatching(request)
            launcherToUnregister = if (cleared) {
                takeActiveLoginLauncherLocked(expectedGeneration = request.generation)
            } else {
                null
            }
        }
        launcherToUnregister?.let(unregister)
        return cleared
    }

    private fun unregisterOnMain(launcher: ActivityResultLauncher<Intent>?) {
        if (launcher == null) return
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() === mainLooper) {
            runCatching { launcher.unregister() }
                .onFailure { err -> logger.w("Failed unregistering NIP-55 launcher", err) }
        } else {
            mainHandler.post {
                runCatching { launcher.unregister() }
                    .onFailure { err -> logger.w("Failed unregistering NIP-55 launcher on main", err) }
            }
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
        if (boundActivity == null) return
        val callback: (Intent) -> Unit = { intent ->
            val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
            val deadlineMs = SystemClock.elapsedRealtime() + SIGNING_REQUEST_TIMEOUT_MS
            synchronized(lock) {
                signingQueue.enqueue(
                    target = signer,
                    requestId = requestId,
                    payload = intent,
                    deadlineMs = deadlineMs,
                )
            }
            scheduleDispatchNextSigning()
        }
        activeLauncherCallback = callback
        signer.registerForegroundLauncher(callback)
    }

    private fun scheduleDispatchNextSigning() {
        mainHandler.post {
            val nowMs = SystemClock.elapsedRealtime()
            val expired: List<QueuedSigningRequest<NostrSignerExternal, Intent>>
            val activity: ComponentActivity?
            val next: QueuedSigningRequest<NostrSignerExternal, Intent>?
            val expiredLauncher: ActivityResultLauncher<Intent>?
            synchronized(lock) {
                activity = boundActivity
                val canLaunch = activity != null && isActivityStarted
                val inFlightBefore = signingQueue.inFlight?.generation
                val poll = signingQueue.advanceAndPollNext(nowMs, canLaunch = canLaunch)
                expired = poll.expired
                next = poll.nextToLaunch
                expiredLauncher = if (inFlightBefore != null && signingQueue.inFlight?.generation != inFlightBefore) {
                    takeActiveSigningLauncherLocked(expectedGeneration = inFlightBefore)
                } else {
                    null
                }
                if (next != null) {
                    armWatchdogLocked(next, nowMs)
                } else if (signingQueue.inFlight == null) {
                    cancelWatchdogLocked()
                }
            }
            expiredLauncher?.let { runCatching { it.unregister() } }
            if (expired.isNotEmpty()) {
                cancelRequests(expired, reason = "timed out waiting for external signer")
            }
            if (activity != null && next != null) {
                val registeredLauncher = registerSigningLauncher(activity, next)
                val stillActive = synchronized(lock) {
                    if (boundActivity === activity && signingQueue.inFlight === next) {
                        activeSigningLauncher = registeredLauncher
                        activeSigningGeneration = next.generation
                        true
                    } else {
                        false
                    }
                }
                if (!stillActive) {
                    runCatching { registeredLauncher.unregister() }
                    return@post
                }
                runCatching { registeredLauncher.launch(next.payload) }
                    .onFailure { err ->
                        val failedLauncher = synchronized(lock) {
                            val cleared = signingQueue.clearFailedLaunch(next)
                            if (cleared) {
                                cancelWatchdogLocked()
                                takeActiveSigningLauncherLocked(expectedGeneration = next.generation)
                            } else {
                                null
                            }
                        }
                        failedLauncher?.let { runCatching { it.unregister() } }
                        logger.w("Could not launch NIP-55 foreground signing intent", err)
                        cancelRequests(listOf(next), reason = "launch failure")
                        scheduleDispatchNextSigning()
                    }
            }
        }
    }

    private fun takeActiveLoginLauncherLocked(
        expectedGeneration: Long? = null,
    ): ActivityResultLauncher<Intent>? {
        if (expectedGeneration != null && activeLoginGeneration != expectedGeneration) {
            return null
        }
        val launcher = activeLoginLauncher
        activeLoginLauncher = null
        activeLoginGeneration = null
        return launcher
    }

    private fun takeActiveSigningLauncherLocked(
        expectedGeneration: Long? = null,
    ): ActivityResultLauncher<Intent>? {
        if (expectedGeneration != null && activeSigningGeneration != expectedGeneration) {
            return null
        }
        val launcher = activeSigningLauncher
        activeSigningLauncher = null
        activeSigningGeneration = null
        return launcher
    }

    private fun armWatchdogLocked(
        request: QueuedSigningRequest<NostrSignerExternal, Intent>,
        nowMs: Long,
    ) {
        cancelWatchdogLocked()
        val delayMs = (request.deadlineMs - nowMs).coerceAtLeast(1L)
        val runnable = Runnable { onSigningWatchdogFired() }
        activeWatchdog = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelWatchdogLocked() {
        activeWatchdog?.let { mainHandler.removeCallbacks(it) }
        activeWatchdog = null
    }

    private fun onSigningWatchdogFired() {
        val nowMs = SystemClock.elapsedRealtime()
        val expired: List<QueuedSigningRequest<NostrSignerExternal, Intent>>
        val expiredLauncher: ActivityResultLauncher<Intent>?
        synchronized(lock) {
            activeWatchdog = null
            val inFlightBefore = signingQueue.inFlight?.generation
            expired = signingQueue.evictExpired(nowMs)
            expiredLauncher = if (inFlightBefore != null && signingQueue.inFlight?.generation != inFlightBefore) {
                takeActiveSigningLauncherLocked(expectedGeneration = inFlightBefore)
            } else {
                null
            }
            signingQueue.inFlight?.let { armWatchdogLocked(it, nowMs) }
        }
        // Unregistering the timed-out generation's ActivityResultRegistry callback isolates
        // any late result (including ID-less cancellation) from future signing generations.
        expiredLauncher?.let { runCatching { it.unregister() } }
        if (expired.isNotEmpty()) {
            logger.w("NIP-55 foreground signing timed out; evicting ${expired.size} expired request(s)")
            cancelRequests(expired, reason = "watchdog timeout")
            scheduleDispatchNextSigning()
        }
    }

    private fun cancelRequests(
        requests: List<QueuedSigningRequest<NostrSignerExternal, Intent>>,
        reason: String,
    ) {
        for (req in requests) {
            runCatching { req.target.newResponse(buildCancelIntent(req.requestId)) }
                .onFailure { err -> logger.w("Failed cancelling NIP-55 signing request ($reason)", err) }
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
        loginLauncher: ActivityResultLauncher<Intent>? = null,
    ): PendingLoginRequest? {
        val oldLoginLauncher: ActivityResultLauncher<Intent>?
        val oldSigningLauncher: ActivityResultLauncher<Intent>?
        val installedLogin = loginDeferred?.let { PendingLoginRequest(generation = 1L, deferred = it) }
        synchronized(lock) {
            detachCallbackLocked()
            cancelWatchdogLocked()
            oldLoginLauncher = takeActiveLoginLauncherLocked()
            oldSigningLauncher = takeActiveSigningLauncherLocked()
            boundActivity = null
            boundOwner = owner
            isActivityStarted = false
            loginSlot.setForTest(installedLogin)
            if (installedLogin != null && loginLauncher != null) {
                activeLoginLauncher = loginLauncher
                activeLoginGeneration = installedLogin.generation
            }
            activeSigner = null
            signingQueue.drainAll()
        }
        unregisterOnMain(oldLoginLauncher)
        unregisterOnMain(oldSigningLauncher)
        return installedLogin
    }

    internal fun pendingLoginForTest(): CompletableDeferred<RemoteSignerConfig>? =
        synchronized(lock) { loginSlot.active?.deferred }

    internal fun boundOwnerForTest(): LifecycleOwner? =
        synchronized(lock) { boundOwner }

    private const val LOGIN_KEY_PREFIX = "giza-nip55-login-"
    private const val SIGNING_KEY_PREFIX = "giza-nip55-sign-"
    private const val EXTRA_REQUEST_ID = "id"
    private const val EXTRA_REJECTED = "rejected"
    private const val EXTRA_BATCH_RESULTS = "results"
}

actual fun isNip55SignerAvailable(): Boolean = Nip55AndroidBridge.isAvailable()

actual suspend fun connectNip55Signer(): RemoteSignerConfig = Nip55AndroidBridge.connect()

actual fun createNip55Signer(config: RemoteSignerConfig): NostrSigner = Nip55AndroidBridge.createSigner(config)

actual fun detachNip55Signer(signer: NostrSigner) = Nip55AndroidBridge.detachSigner(signer)
