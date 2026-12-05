package com.onesignal.internal

import android.content.Context
import android.os.Build
import com.onesignal.ErrorCode
import com.onesignal.IOneSignal
import com.onesignal.IUserJwtInvalidatedListener
import com.onesignal.LoginData
import com.onesignal.OneSignalError
import com.onesignal.OneSignalResult
import com.onesignal.OneSignalUserProfile
import com.onesignal.common.AndroidUtils
import com.onesignal.common.AppContext
import com.onesignal.common.DeviceUtils
import com.onesignal.common.OneSignalUtils
import com.onesignal.common.isMissing
import com.onesignal.common.modules.IModule
import com.onesignal.common.services.IServiceProvider
import com.onesignal.common.services.ServiceBuilder
import com.onesignal.common.services.ServiceProvider
import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.common.threading.StartupTimeline
import com.onesignal.common.threading.suspendifyOnIO
import com.onesignal.core.CoreModule
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.application.impl.ApplicationService
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.config.impl.IdentityVerificationService
import com.onesignal.core.internal.features.IFeatureManager
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.operations.OperationWaitResult
import com.onesignal.core.internal.preferences.IPreferencesService
import com.onesignal.core.internal.preferences.PreferenceStoreFix
import com.onesignal.core.internal.startup.StartupService
import com.onesignal.debug.IDebugManager
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.DebugManager
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.debug.internal.logging.logger.android.getCrashStoragePath
import com.onesignal.inAppMessages.IInAppMessagesManager
import com.onesignal.location.ILocationManager
import com.onesignal.logger.IObservabilityEventRecorder
import com.onesignal.notifications.INotificationsManager
import com.onesignal.session.ISessionManager
import com.onesignal.session.SessionModule
import com.onesignal.user.IUserManager
import com.onesignal.user.UserModule
import com.onesignal.user.internal.LoginHelper
import com.onesignal.user.internal.LogoutHelper
import com.onesignal.user.internal.UserSwitcher
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.jwt.JwtTokenStore
import com.onesignal.user.internal.properties.PropertiesModelStore
import com.onesignal.user.internal.resolveAppId
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

internal class OneSignalImp : IOneSignal,
    IServiceProvider {
    // Reset every time the synchronized(initLock) block flips state to IN_PROGRESS so that
    // a retry-after-FAILED gets a fresh latch instead of an already-completed one. Mutated only
    // under initLock; reads outside that lock must local-capture before suspending on it.
    @Volatile
    private var suspendCompletion = CompletableDeferred<Unit>()

    @Volatile
    private var initState: InitState = InitState.NOT_STARTED

    // Save the exception pointing to the caller that triggered init, not the async worker thread.
    private var initFailureException: Exception? = null

    private var observabilityManager: IObservabilityLifecycleManager? = null

    override val sdkVersion: String = OneSignalUtils.sdkVersion

    override val isInitialized: Boolean
        get() = initState == InitState.SUCCESS

    override var consentRequired: Boolean
        get() =
            if (isInitialized) {
                blockingGet { configModel.consentRequired ?: (_consentRequired == true) }
            } else {
                _consentRequired == true
            }
        set(value) {
            synchronized(configLock) {
                _consentRequired = value
                if (configApplied) configModel.consentRequired = value
            }
        }

    override var consentGiven: Boolean
        get() =
            if (isInitialized) {
                blockingGet { configModel.consentGiven ?: (_consentGiven == true) }
            } else {
                _consentGiven == true
            }
        set(value) {
            synchronized(configLock) {
                _consentGiven = value
                if (configApplied) configModel.consentGiven = value
            }
        }

    override var disableGMSMissingPrompt: Boolean
        get() =
            if (isInitialized) {
                blockingGet { configModel.disableGMSMissingPrompt ?: (_disableGMSMissingPrompt == true) }
            } else {
                _disableGMSMissingPrompt == true
            }
        set(value) {
            synchronized(configLock) {
                _disableGMSMissingPrompt = value
                if (configApplied) configModel.disableGMSMissingPrompt = value
            }
        }

    // we hardcode the DebugManager implementation so it can be used prior to calling `initWithContext`
    override val debug: IDebugManager = DebugManager()

    override val session: ISessionManager
        get() = if (isReadyFor("Session")) services.getService() else UninitializedSessionManager

    override val notifications: INotificationsManager
        get() = if (isReadyFor("Notifications")) services.getService() else UninitializedNotificationsManager

    override val location: ILocationManager
        get() = if (isReadyFor("Location")) services.getService() else UninitializedLocationManager

    override val inAppMessages: IInAppMessagesManager
        get() = if (isReadyFor("InAppMessages")) services.getService() else UninitializedInAppMessagesManager

    override val user: IUserManager
        get() = if (isReadyFor("User")) services.getService() else UninitializedUserManager

    // Services required by this class
    // WARNING: OperationRepo depends on OperationModelStore which in-turn depends
    // on ApplicationService.appContext being non-null.
    private val operationRepo: IOperationRepo by lazy { services.getService<IOperationRepo>() }
    private val identityModelStore: IdentityModelStore by lazy { services.getService<IdentityModelStore>() }
    private val propertiesModelStore: PropertiesModelStore by lazy { services.getService<PropertiesModelStore>() }
    private val subscriptionModelStore: SubscriptionModelStore by lazy { services.getService<SubscriptionModelStore>() }
    private val preferencesService: IPreferencesService by lazy { services.getService<IPreferencesService>() }
    private val jwtTokenStore: JwtTokenStore by lazy { services.getService<JwtTokenStore>() }
    private val identityVerificationService: IdentityVerificationService by lazy { services.getService<IdentityVerificationService>() }
    private val listOfModules =
        listOf(
            "com.onesignal.notifications.NotificationsModule",
            "com.onesignal.inAppMessages.InAppMessagesModule",
            "com.onesignal.location.LocationModule",
        )
    private val services: ServiceProvider =
        ServiceBuilder()
            .apply {
                val modules = mutableListOf<IModule>()
                modules.add(CoreModule())
                modules.add(SessionModule())
                modules.add(UserModule())
                for (moduleClassName in listOfModules) {
                    try {
                        val moduleClass = Class.forName(moduleClassName)
                        val moduleInstance = moduleClass.newInstance() as IModule
                        modules.add(moduleInstance)
                    } catch (e: ClassNotFoundException) {
                        e.printStackTrace()
                    }
                }
                for (module in modules) {
                    module.register(this)
                }
            }.build()

    // Off-main work routes through OneSignal's centralized dispatcher pool rather than ad-hoc
    // threads / Dispatchers.IO.
    //
    // Resolved per-access (get()) rather than captured once: an eager `val` would construct the
    // lazy `pools.IO` dispatcher during OneSignalImp construction on the main thread (before
    // prewarm() runs), and would pin this instance to one pool generation -- so after
    // resetForTest() swaps `pools` and shutdownNow()'s the old executor, a reused instance would
    // dispatch onto a dead pool. The getter always reads the current generation's warm dispatcher.
    private val ioDispatcher: CoroutineDispatcher get() = OneSignalDispatchers.IO

    // get the current config model, if there is one
    private val configModel: ConfigModel by lazy { services.getService<ConfigModelStore>().model }

    // LoggerLifecycleManager reads _consentRequired, _consentGiven, and
    // configApplied without configLock.
    @Volatile
    private var _consentRequired: Boolean? = null

    @Volatile
    private var _consentGiven: Boolean? = null
    private var _disableGMSMissingPrompt: Boolean? = null

    // Guards the pre-init fields above and [configApplied], so a setter racing updateConfig is never lost.
    private val configLock: Any = Any()

    @Volatile
    private var configApplied = false
    private val initLock: Any = Any()
    private val loginLogoutLock: Any = Any()
    private val applicationServiceLock: Any = Any()

    @Volatile
    private var applicationServiceStarted: Boolean = false
    private val userSwitcher by lazy {
        val appContext = services.getService<IApplicationService>().appContext
        UserSwitcher(
            identityModelStore = identityModelStore,
            propertiesModelStore = propertiesModelStore,
            subscriptionModelStore = subscriptionModelStore,
            configModel = configModel,
            carrierName = DeviceUtils.getCarrierName(appContext),
            deviceOS = android.os.Build.VERSION.RELEASE,
            appContextProvider = { appContext },
            preferencesService = preferencesService,
            operationRepo = operationRepo,
            services = services,
        )
    }

    private val loginHelper by lazy {
        LoginHelper(
            identityModelStore = identityModelStore,
            userSwitcher = userSwitcher,
            operationRepo = operationRepo,
            configModel = configModel,
            jwtTokenStore = jwtTokenStore,
            lock = loginLogoutLock,
            subscriptionModelStore = subscriptionModelStore,
        )
    }

    private val logoutHelper by lazy {
        LogoutHelper(
            identityModelStore = identityModelStore,
            userSwitcher = userSwitcher,
            operationRepo = operationRepo,
            configModel = configModel,
            subscriptionModelStore = subscriptionModelStore,
            identityVerificationService = identityVerificationService,
            lock = loginLogoutLock,
        )
    }

    private fun initEssentials(context: Context) {
        // Before the logger: its first log can build FeatureManager, whose startup flags need a context.
        AppContext.note(context)
        // LoggerLifecycleManager comes up early so crash handling and remote logging can capture
        // anything that happens during the rest of init. FeatureManager is wired in via a
        // lazy supplier — `enabledFeatureFlags` is read per-event, so resolving the manager
        // can be deferred until services have bootstrapped.
        val featureManagerProvider = { services.getService<IFeatureManager>() }
        observabilityManager =
            LoggerLifecycleManager(
                context = context,
                featureManagerProvider = featureManagerProvider,
                // Do not acquire configLock here. LoggerLifecycleManager calls these under its
                // own lock while setters notify it under configLock.
                consentRequired = { if (configApplied) configModel.consentRequired else _consentRequired },
                consentGiven = { if (configApplied) configModel.consentGiven else _consentGiven },
            ).also { it.initializeFromCachedConfig() }
        logStartupDiagnostics(context)

        PreferenceStoreFix.ensureNoObfuscatedPrefStore(context)

        ensureApplicationServiceStarted(context)
    }

    /**
     * One concise WARN line at init with the build/runtime facts most useful for
     * release triage from a raw log capture: SDK version, the shared KMP module version,
     * OS/API, device, host app + version, and the crash storage dir.
     * Best-effort — never lets diagnostics interfere with init.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    internal fun logStartupDiagnostics(context: Context) {
        try {
            val appVersion =
                try {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName
                } catch (t: Throwable) {
                    "unknown"
                }
            Logging.warn(
                "OneSignal init: sdkVersion=${OneSignalUtils.sdkVersion} " +
                    "observabilityModule=logger " +
                    "kmpVersion=${com.onesignal.logger.LoggerBuildInfo.KMP_VERSION} " +
                    "os=Android/${Build.VERSION.RELEASE}(API ${Build.VERSION.SDK_INT}) " +
                    "device=${Build.MANUFACTURER}/${Build.MODEL} " +
                    "app=${context.packageName}@$appVersion " +
                    "crashDir=${getCrashStoragePath(context)}",
            )
        } catch (t: Throwable) {
            Logging.warn("OneSignal init: startup diagnostics failed: ${t.message}", t)
        }
    }

    private fun ensureApplicationServiceStarted(context: Context) {
        if (applicationServiceStarted) {
            return
        }

        synchronized(applicationServiceLock) {
            if (applicationServiceStarted) {
                return
            }

            // Start application service before any model store or prefs-backed service access.
            val applicationService = services.getService<IApplicationService>()
            (applicationService as ApplicationService).start(context)
            Logging.applicationService = applicationService
            applicationServiceStarted = true
        }
    }

    // Copies values set before init into the model; setters write through from here on.
    private fun updateConfig() {
        synchronized(configLock) {
            _consentRequired?.let { configModel.consentRequired = it }
            _consentGiven?.let { configModel.consentGiven = it }
            _disableGMSMissingPrompt?.let { configModel.disableGMSMissingPrompt = it }
            configApplied = true
        }
    }

    private fun bootstrapServices(): StartupService {
        val startupService = StartupService(services)
        // bootstrap all services
        startupService.bootstrap()
        return startupService
    }

    /**
     * Fire-and-forget init. The actual work runs asynchronously on the IO pool, so this method
     * cannot know the real outcome before it returns.
     *
     * Return value: always `true` once init has been kicked off (or is already in progress/done).
     * It does NOT reflect init success — a failure surfaces later, either via a subsequent
     * accessor throwing or by querying [isInitialized]. Callers (including wrapper SDKs) must not
     * branch on this boolean to detect init failure; use the suspending [initWithContextSuspend],
     * which returns an accurate result, when the outcome matters.
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    override fun initWithContext(
        context: Context?,
        appId: String?,
    ): Boolean {
        Logging.log(LogLevel.DEBUG, "Calling deprecated initWithContext(context: $context, appId: $appId)")
        if (context == null) throw nullParameter("initWithContext", "context")
        if (appId == null) throw nullParameter("initWithContext", "appId")

        // Warm OneSignalDispatchers on a dedicated daemon thread so the first production caller
        // of suspendifyOnIO / launchOnSerialIO doesn't pay the ThreadPoolExecutor + dispatcher +
        // scope construction cost on the main thread (observed as 5-20s main-thread blocks at the
        // first foreground/background lifecycle event). prewarm() is idempotent and fire-and-forget.
        OneSignalDispatchers.prewarm(context)

        synchronized(initLock) {
            if (initState.isSDKAccessible()) {
                Logging.log(LogLevel.DEBUG, "initWithContext: SDK already initialized or in progress")
                return true
            }

            // Publish state and its associated metadata atomically.
            initFailureException = IllegalStateException("OneSignal initWithContext failed.")
            initState = InitState.IN_PROGRESS
            // Fresh latch for this init attempt -- prevents retry-after-FAILED waiters from
            // observing the prior init's already-completed deferred.
            suspendCompletion = CompletableDeferred()
            StartupTimeline.initAttempt()
        }

        // Tight try/catch around the only step that can throw synchronously *before* the
        // dispatch (or runBlocking). ApplicationService.start does
        // `context.applicationContext as Application`, which can ClassCastException in
        // restricted hosts (Robolectric custom application factories, instrumentation context
        // wrappers, multi-process content provider init order). If we don't transition to
        // FAILED here, IN_PROGRESS would never be retired — every subsequent
        // [initWithContext] would short-circuit (IN_PROGRESS counts as "accessible") and every
        // accessor would deadlock on suspendCompletion.await(). Failures *inside*
        // [internalInit] are owned by its own try/catch.
        try {
            ensureApplicationServiceStarted(context)
        } catch (e: Exception) {
            initFailureException?.addSuppressed(e)
            completeInit(InitState.FAILED)
            throw e
        }

        // Dispatch init asynchronously so this method never blocks the caller. Callers that
        // need to wait (accessors, login, logout) will block via suspendCompletion.
        // Resolve IO first: lazy pools build it on the caller, which is main_lane_build_ms, not init's queue wait.
        OneSignalDispatchers.IO
        StartupTimeline.initQueued()
        suspendifyOnIO {
            StartupTimeline.initStarted()
            internalInit(context, appId)
        }
        return true
    }

    /**
     * Called from internal classes only. Remain suspend until initialization is fully completed.
     */
    override suspend fun initWithContext(context: Context?): Boolean {
        Logging.log(LogLevel.DEBUG, "initWithContext(context: $context)")
        if (context == null) throw nullParameter("initWithContext", "context")
        return initWithContextSuspend(context, null)
    }

    // ReturnCount: 4 returns vs detekt's limit of 2. The function intentionally has
    // multiple early-return failure paths (user-locked, missing appId, exception). The
    // existing detekt baseline entry was for the unannotated signature; once we added
    // @Suppress(TooGenericExceptionCaught) the baseline ID no longer matched, so we
    // suppress ReturnCount inline rather than churning the baseline.
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun internalInit(
        context: Context,
        appId: String?,
    ): Boolean {
        try {
            // Check whether current Android user is accessible.
            // Return early if it is inaccessible, as we are unable to complete initialization without access
            // to device storage like SharedPreferences.
            if (!AndroidUtils.isAndroidUserUnlocked(context)) {
                Logging.warn("initWithContext called when device storage is locked, no user data is accessible!")
                completeInit(InitState.FAILED)
                return false
            }

            initEssentials(context)

            val startupService = bootstrapServices()

            // Now that the IoC container is ready, subscribe the observability lifecycle
            // manager to config store events so it reacts to fresh remote config.
            observabilityManager?.subscribeToConfigStore(services.getService<ConfigModelStore>())
            // The event recorder is a container service, so it can only be handed over now. The resolve
            // cannot fail in practice (bootstrap already built the feature manager it needs), and the
            // hand-over is fail-open inside the manager.
            val eventRecorder = services.getServiceOrNull<IObservabilityEventRecorder>()
            if (eventRecorder != null) {
                observabilityManager?.attachEventRecorder(eventRecorder)
            } else {
                Logging.warn("OneSignal: event recorder unavailable, observability events will not ship")
            }

            val result = resolveAppId(appId, configModel, preferencesService)
            if (result.failed) {
                val message = "suspendInitInternal: no appId provided or found in local storage. Please pass a valid appId to initWithContext()."
                val exception = IllegalStateException(message)
                // attach the real crash cause to the init failure exception that will be throw shortly after
                initFailureException?.addSuppressed(exception)
                Logging.warn(message)
                completeInit(InitState.FAILED)
                return false
            }
            configModel.appId = result.appId!! // safe because failed is false
            val forceCreateUser = result.forceCreateUser

            updateConfig()
            userSwitcher.initUser(forceCreateUser)
            startupService.scheduleStart()
            completeInit(InitState.SUCCESS)
            return true
        } catch (e: Exception) {
            // Any unchecked throw from initEssentials / bootstrapServices / subscribeToConfigStore /
            // attachEventRecorder / updateConfig / userSwitcher.initUser / startupService.scheduleStart would otherwise
            // leave initState at IN_PROGRESS forever and `suspendCompletion` uncompleted —
            // accessors and re-entrant suspend callers (e.g. SyncJobService) would deadlock on
            // `await()`. Reach a terminal state via [completeInit] (atomic state+completion) and
            // return `false`. The throw is captured on `initFailureException.addSuppressed(...)`
            // so a subsequent accessor surfaces it to the caller. We deliberately don't rethrow
            // here: the synchronous [initWithContext] dispatches this via `suspendifyOnIO { ... }`
            // (which has no caller to rethrow to), so returning `false` on every path — including
            // [initWithContextSuspend] — gives one consistent shape. Callers can query
            // `initFailureException` (or just the returned `Boolean`) to react.
            Logging.error("OneSignal: internalInit threw unexpectedly; marking init FAILED", e)
            initFailureException?.addSuppressed(e)
            completeInit(InitState.FAILED)
            return false
        }
    }

    override fun login(
        externalId: String?,
        jwtBearerToken: String?,
    ) {
        Logging.log(LogLevel.DEBUG, "Calling deprecated login(externalId: $externalId, jwtBearerToken: ...${jwtBearerToken?.takeLast(8)})")
        if (externalId == null) throw nullParameter("login", "externalId")

        if (!isReadyFor("login") || isMissing(externalId, "login: externalId")) return

        val context = loginHelper.switchUser(externalId, jwtBearerToken).context ?: return

        suspendifyOnIO { loginHelper.enqueueLogin(context) }
    }

    override fun logout() {
        Logging.log(LogLevel.DEBUG, "Calling deprecated logout()")

        if (!isReadyFor("logout")) return

        val context = logoutHelper.switchUser() ?: return

        suspendifyOnIO { logoutHelper.enqueueLogout(context) }
    }

    override fun updateUserJwt(
        externalId: String?,
        token: String?,
    ) {
        // Must throw ahead of the body and the externalId check: that is the order the public API had.
        if (token == null) throw nullParameter("updateUserJwt", "token")
        Logging.log(LogLevel.DEBUG, "updateUserJwt(externalId: $externalId, token: ...${token.takeLast(8)})")
        if (externalId == null) throw nullParameter("updateUserJwt", "externalId")

        if (!isReadyFor("updateUserJwt")) return

        if (isMissing(externalId, "updateUserJwt: externalId") || isMissing(token, "updateUserJwt: token")) return

        jwtTokenStore.putJwt(externalId, token)
        // Wake the queue so any deferred ops can dispatch with the fresh token.
        operationRepo.forceExecuteOperations()
    }

    override fun addUserJwtInvalidatedListener(listener: IUserJwtInvalidatedListener) {
        if (!isReadyFor("addUserJwtInvalidatedListener")) return
        jwtTokenStore.addUserJwtInvalidatedListener(listener)
    }

    override fun removeUserJwtInvalidatedListener(listener: IUserJwtInvalidatedListener) {
        if (!isReadyFor("removeUserJwtInvalidatedListener")) return
        jwtTokenStore.removeUserJwtInvalidatedListener(listener)
    }

    override fun <T> hasService(c: Class<T>): Boolean = services.hasService(c)

    override fun <T> getService(c: Class<T>): T = services.getService(c)

    override fun <T> getServiceOrNull(c: Class<T>): T? = services.getServiceOrNull(c)

    override fun <T> getAllServices(c: Class<T>): List<T> = services.getAllServices(c)

    // Log and return false instead of throwing when init never started or failed, so callers can
    // skip the call or hand out a stand-in manager.
    private fun isReadyFor(operationName: String): Boolean =
        ignoreIfNotInitialized(operationName) { waitForInit(operationName) } == null

    private suspend fun isReadyForSuspend(operationName: String): Boolean =
        ignoreIfNotInitialized(operationName) { suspendUntilInit(operationName) } == null

    /** Runs [wait] and returns the init failure it threw, after logging it, or null once init succeeded. */
    private inline fun ignoreIfNotInitialized(
        operationName: String,
        wait: () -> Unit,
    ): IllegalStateException? =
        try {
            wait()
            null
        } catch (e: CancellationException) {
            // A subclass of IllegalStateException, so it must be rethrown before the catch below.
            throw e
        } catch (e: IllegalStateException) {
            Logging.error("'$operationName' ignored: ${e.message}", e)
            e
        }

    /**
     * Blocking version that waits for initialization to complete.
     * Uses runBlocking to bridge to the suspend implementation.
     * Waits indefinitely until init completes and logs how long it took.
     *
     * @param operationName Optional operation name to include in error messages (e.g., "login", "logout")
     */
    private fun waitForInit(operationName: String? = null) {
        if (initState == InitState.SUCCESS) {
            return
        }
        // Intentionally dispatcher-less: wait on the calling thread's own event loop so resuming
        // when init completes never depends on a free worker in a busy pool.
        val wait = { runBlocking { waitUntilInitInternal(operationName) } }
        // Only an in-progress init can block; NOT_STARTED and FAILED throw right away.
        if (initState == InitState.IN_PROGRESS) StartupTimeline.mainWaitingForInit(wait) else wait()
    }

    /**
     * Atomically transitions [initState] to a terminal state (SUCCESS or FAILED)
     * and completes [suspendCompletion] so any waiters unblock.
     *
     * Both the state write and the completion run under [initLock]. This closes a
     * race where another caller could observe the terminal state in between the two
     * writes, call `initWithContext` to flip back to IN_PROGRESS, and replace
     * [suspendCompletion] with a fresh deferred — at which point this thread's
     * completion would prematurely unblock waiters of the *second* init.
     */
    private fun completeInit(terminalState: InitState) {
        require(terminalState == InitState.SUCCESS || terminalState == InitState.FAILED) {
            "completeInit requires a terminal state, got $terminalState"
        }
        StartupTimeline.initEnded(terminalState.name.lowercase())
        synchronized(initLock) {
            initState = terminalState
            suspendCompletion.complete(Unit)
        }
        reportStartupTimeline()
    }

    // After completing, so a main thread still blocked in waitForInit is counted up to now.
    // Must not throw: log listeners are customer code, and a throw here would fail a finished init.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun reportStartupTimeline() {
        try {
            if (StartupTimeline.claimReport()) Logging.info("OneSignal: ${StartupTimeline.summary()}")
        } catch (_: Throwable) {
        }
    }

    /**
     * Suspend version that waits for initialization to complete.
     * Waits indefinitely until init completes and logs how long it took.
     *
     * @param operationName Optional operation name to include in error messages (e.g., "login", "logout")
     */
    private suspend fun suspendUntilInit(operationName: String? = null) {
        waitUntilInitInternal(operationName)
    }

    /**
     * Common implementation for waiting until initialization completes.
     * Waits indefinitely until init completes (SUCCESS or FAILED) to ensure consistent state.
     * Logs how long initialization took when it completes.
     *
     * @param operationName Optional operation name to include in error messages (e.g., "login", "logout")
     */
    private suspend fun waitUntilInitInternal(operationName: String? = null) {
        // Local-capture state + deferred under initLock so we await on the same generation
        // we observed (a concurrent retry-after-FAILED can replace `suspendCompletion`).
        val observedState: InitState
        val completionToAwait: CompletableDeferred<Unit>
        synchronized(initLock) {
            observedState = initState
            completionToAwait = suspendCompletion
        }

        when (observedState) {
            InitState.NOT_STARTED -> throw IllegalStateException(notInitializedMessage(operationName))

            InitState.IN_PROGRESS -> awaitInitCompletion(completionToAwait, operationName)

            InitState.FAILED -> {
                throw initFailureException ?: IllegalStateException("Initialization failed. Cannot proceed.")
            }

            else -> {
                // SUCCESS - already initialized, no need to wait
            }
        }
    }

    private fun notInitializedMessage(operationName: String?): String =
        if (operationName != null) {
            "Must call 'initWithContext' before '$operationName'"
        } else {
            "Must call 'initWithContext' before use"
        }

    private suspend fun awaitInitCompletion(
        completionToAwait: CompletableDeferred<Unit>,
        operationName: String?,
    ) {
        Logging.debug("Waiting for init to complete...")

        val startTime = System.currentTimeMillis()

        // Wait indefinitely until init actually completes - ensures consistent state
        // Function only returns when initState is SUCCESS or FAILED
        // Non-blocking when called from coroutines. But if waitForInit() (which uses runBlocking)
        // is called from the main thread, it blocks the main thread until init completes, which can
        // ANR. This is intentional: an ANR is recoverable, an uncaught throw is not. To avoid it,
        // call SDK methods from background threads or use the suspend API.
        completionToAwait.await()

        // Log how long initialization took
        val elapsed = System.currentTimeMillis() - startTime
        val message =
            if (operationName != null) {
                "OneSignalImp initialization completed before '$operationName' (took ${elapsed}ms)"
            } else {
                "OneSignalImp initialization completed (took ${elapsed}ms)"
            }
        Logging.debug(message)

        // Re-check state after waiting - init might have failed during the wait
        if (initState == InitState.FAILED) {
            throw initFailureException ?: IllegalStateException("Initialization failed. Cannot proceed.")
        }
        // initState is guaranteed to be SUCCESS here - consistent state
    }

    private suspend fun <T> suspendAndReturn(getter: () -> T): T {
        suspendUntilInit()
        return getter()
    }

    private fun <T> blockingGet(getter: () -> T): T {
        try {
            if (AndroidUtils.isRunningOnMainThread()) {
                Logging.debug("This is called on main thread. This is not recommended.")
            }
        } catch (e: RuntimeException) {
            // In test environments, AndroidUtils.isRunningOnMainThread() may fail
            // because Looper.getMainLooper() is not mocked. This is safe to ignore.
            Logging.debug("Could not check main thread status (likely in test environment): ${e.message}")
        }
        if (initState == InitState.SUCCESS) {
            return getter()
        }

        // Intentionally dispatcher-less (see waitForInit).
        return runBlocking {
            suspendAndReturn(getter)
        }
    }

    // ===============================
    // Suspend API Implementation
    // ===============================

    override suspend fun getSession(): ISessionManager =
        withContext(ioDispatcher) {
            if (isReadyForSuspend("Session")) services.getService() else UninitializedSessionManager
        }

    override suspend fun getNotifications(): INotificationsManager =
        withContext(ioDispatcher) {
            if (isReadyForSuspend("Notifications")) services.getService() else UninitializedNotificationsManager
        }

    override suspend fun getLocation(): ILocationManager =
        withContext(ioDispatcher) {
            if (isReadyForSuspend("Location")) services.getService() else UninitializedLocationManager
        }

    override suspend fun getInAppMessages(): IInAppMessagesManager =
        withContext(ioDispatcher) {
            if (isReadyForSuspend("InAppMessages")) services.getService() else UninitializedInAppMessagesManager
        }

    override suspend fun getUser(): IUserManager =
        withContext(ioDispatcher) {
            if (isReadyForSuspend("User")) services.getService() else UninitializedUserManager
        }

    override suspend fun getConsentRequired(): Boolean =
        withContext(ioDispatcher) {
            configModel.consentRequired ?: (_consentRequired == true)
        }

    override suspend fun setConsentRequired(required: Boolean) =
        withContext(ioDispatcher) {
            consentRequired = required
        }

    override suspend fun getConsentGiven(): Boolean =
        withContext(ioDispatcher) {
            configModel.consentGiven ?: (_consentGiven == true)
        }

    override suspend fun setConsentGiven(value: Boolean) =
        withContext(ioDispatcher) {
            consentGiven = value
        }

    override suspend fun getDisableGMSMissingPrompt(): Boolean =
        withContext(ioDispatcher) {
            configModel.disableGMSMissingPrompt
        }

    override suspend fun setDisableGMSMissingPrompt(value: Boolean) =
        withContext(ioDispatcher) {
            _disableGMSMissingPrompt = value
            configModel.disableGMSMissingPrompt = value
        }

    override suspend fun initWithContextSuspend(
        context: Context?,
        appId: String?,
    ): Boolean {
        Logging.log(LogLevel.DEBUG, "initWithContext(context: $context, appId: $appId)")
        if (context == null) throw nullParameter("initWithContextSuspend", "context")

        // Same warm-up as the synchronous variant. Reaching this entry point on the main thread
        // (e.g. SyncJobService.onStartJob -> suspendifyOnIO -> initWithContext(context)) pays the
        // cold-init cost on the dispatcher used to enter [withContext] below, so warm
        // OneSignalDispatchers on a background thread before we touch [ioDispatcher].
        OneSignalDispatchers.prewarm(context)

        // Observing a terminal SUCCESS must never require an IO worker (see waitForInit).
        if (initState == InitState.SUCCESS) {
            return true
        }

        // Local-capture under the lock so that even if a concurrent retry-after-FAILED
        // resets `suspendCompletion`, we await on the same generation we observed.
        // Null means this caller is the one that starts init.
        val completionToAwait: CompletableDeferred<Unit>? =
            synchronized(initLock) {
                if (initState.isSDKAccessible()) {
                    suspendCompletion
                } else {
                    initState = InitState.IN_PROGRESS
                    // Fresh latch for this init attempt.
                    suspendCompletion = CompletableDeferred()
                    StartupTimeline.initAttempt()
                    // Only the call that actually starts init owns the failure-attribution exception.
                    // Re-entrant callers must not overwrite it -- otherwise the failure stack trace
                    // would point at the SyncJobService coroutine instead of the original initiator.
                    initFailureException = IllegalStateException("OneSignal initWithContext failed.")
                    null
                }
            }

        if (completionToAwait != null) {
            // Another caller has already started (or completed) init. Honor this method's
            // contract by suspending until initialization is *fully* completed -- not just
            // kicked off. This closes a race where re-entrant suspend callers (e.g. the
            // SyncJobService entry point) would otherwise
            // proceed to use IBackgroundService implementations like SessionService whose
            // bootstrap() had not yet run, NPE'ing on still-null model fields.
            Logging.log(LogLevel.DEBUG, "initWithContext: init already in progress or completed, awaiting completion")
            // Awaited on the caller's own context: waiting for, and resuming from, another
            // caller's init must not queue behind the work that init itself is doing.
            completionToAwait.await()
            return initState == InitState.SUCCESS
        }

        // Only the caller that actually runs init needs the IO dispatcher, to keep its disk
        // and network work off the calling thread.
        // Resolved before initQueued, for the same reason as in the synchronous initWithContext.
        val dispatcher = ioDispatcher
        StartupTimeline.initQueued()
        return withContext(dispatcher) {
            StartupTimeline.initStarted()
            internalInit(context, appId)
        }
    }

    override suspend fun loginSuspend(
        externalId: String?,
        jwtBearerToken: String?,
    ) = withContext(ioDispatcher) {
        Logging.log(LogLevel.DEBUG, "login(externalId: $externalId, jwtBearerToken: ...${jwtBearerToken?.takeLast(8)})")
        if (externalId == null) throw nullParameter("loginSuspend", "externalId")

        if (!isReadyForSuspend("login")) return@withContext

        if (isMissing(externalId, "login: externalId")) return@withContext

        val context = loginHelper.switchUser(externalId, jwtBearerToken).context ?: return@withContext
        loginHelper.enqueueLogin(context)
    }

    override suspend fun login(
        externalId: String?,
        profile: OneSignalUserProfile,
        jwtBearerToken: String?,
    ): OneSignalResult<LoginData> =
        withContext(ioDispatcher) {
            Logging.log(LogLevel.DEBUG, "login(externalId: $externalId, profile: $profile, jwtBearerToken: ...${jwtBearerToken?.takeLast(8)})")

            profile.validationError()?.let {
                Logging.error("login(externalId, profile) rejected: $it")
                return@withContext OneSignalResult.failure(ErrorCode.INVALID_ARGUMENT, it)
            }

            awaitInitForLogin()?.let { return@withContext it }

            if (isMissing(externalId, "login: externalId") || externalId == null) {
                return@withContext OneSignalResult.failure(
                    ErrorCode.INVALID_ARGUMENT,
                    "login: externalId is required",
                )
            }

            val switched = loginHelper.switchUser(externalId, jwtBearerToken, profile)
            if (switched.context != null) {
                val completed = loginHelper.enqueueLogin(switched.context, profile)
                if (!completed.success) {
                    val error =
                        if (completed.httpStatusCode != null) {
                            OneSignalError.fromBackendResponse(
                                httpStatus = completed.httpStatusCode,
                                body = completed.httpResponse,
                                fallbackMessage = loginFailureMessage(completed),
                            )
                        } else {
                            OneSignalError.of(ErrorCode.UNKNOWN, loginFailureMessage(completed))
                        }
                    return@withContext OneSignalResult.failure(error)
                }
                return@withContext OneSignalResult.success(
                    loginHelper.loginData(externalId, profile, completed, switched.onesignalId),
                )
            }
            OneSignalResult.success(loginHelper.loginData(externalId, profile, fallbackOnesignalId = switched.onesignalId))
        }

    /** Waits for init; returns a NOT_INITIALIZED failure instead of throwing when it never started or failed. */
    internal suspend fun awaitInitForLogin(): OneSignalResult<LoginData>? =
        ignoreIfNotInitialized("login") { suspendUntilInit(operationName = "login") }
            ?.let { OneSignalResult.failure(ErrorCode.NOT_INITIALIZED, it.message, cause = it) }

    private fun loginFailureMessage(wait: OperationWaitResult): String =
        wait.httpStatusCode?.let { "Login did not complete (HTTP $it)." } ?: "Login did not complete."

    override suspend fun updateUserJwtSuspend(
        externalId: String?,
        token: String?,
    ) {
        // Ahead of the dispatch, where the intrinsic check used to run: after it, a cancelled scope
        // would surface CancellationException instead and the stack would not name the caller.
        if (token == null) throw nullParameter("updateUserJwtSuspend", "token")
        updateUserJwtOnIo(externalId, token)
    }

    private suspend fun updateUserJwtOnIo(
        externalId: String?,
        token: String,
    ) = withContext(ioDispatcher) {
        Logging.log(LogLevel.DEBUG, "updateUserJwtSuspend(externalId: $externalId, token: ...${token.takeLast(8)})")
        if (externalId == null) throw nullParameter("updateUserJwtSuspend", "externalId")

        if (!isReadyForSuspend("updateUserJwt")) return@withContext

        if (isMissing(externalId, "updateUserJwt: externalId") || isMissing(token, "updateUserJwt: token")) {
            return@withContext
        }

        jwtTokenStore.putJwt(externalId, token)
        operationRepo.forceExecuteOperations()
    }

    override suspend fun logoutSuspend() =
        withContext(ioDispatcher) {
            Logging.log(LogLevel.DEBUG, "logoutSuspend()")

            if (!isReadyForSuspend("logout")) return@withContext

            val context = logoutHelper.switchUser() ?: return@withContext
            logoutHelper.enqueueLogout(context)
        }
}

// The kill switch's fallback keeps the crash a Java null used to hit in the non-null facade.
private fun nullParameter(
    method: String,
    parameter: String,
) = NullPointerException("Parameter specified as non-null is null: method com.onesignal.OneSignal.$method, parameter $parameter")
