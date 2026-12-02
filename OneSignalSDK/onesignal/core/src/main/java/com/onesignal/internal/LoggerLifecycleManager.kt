package com.onesignal.internal

import android.content.Context
import com.onesignal.common.modeling.ISingletonModelStoreChangeHandler
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.modeling.ModelChangedArgs
import com.onesignal.common.threading.suspendifyOnIO
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.config.isConsentChange
import com.onesignal.core.internal.features.IFeatureManager
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.crash.AnrConstants
import com.onesignal.debug.internal.crash.ObservabilitySdkSupport
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.debug.internal.logging.logger.android.AndroidLogAnrDetector
import com.onesignal.debug.internal.logging.logger.android.AndroidLogCrashHandler
import com.onesignal.debug.internal.logging.logger.android.AndroidLogger
import com.onesignal.debug.internal.logging.logger.android.FileLogStore
import com.onesignal.debug.internal.logging.logger.android.LoggerIdResolver
import com.onesignal.debug.internal.logging.logger.android.OneSignalLogHttpSender
import com.onesignal.debug.internal.logging.logger.android.createAndroidLoggerPlatformProvider
import com.onesignal.logger.ILogAnrDetector
import com.onesignal.logger.ILogCrashHandler
import com.onesignal.logger.ILogCrashReporter
import com.onesignal.logger.ILogFileStore
import com.onesignal.logger.ILogHttpSender
import com.onesignal.logger.ILogTelemetryRemote
import com.onesignal.logger.ILogger
import com.onesignal.logger.ILoggerPlatformProvider
import com.onesignal.logger.IObservabilityEventRecorder
import com.onesignal.logger.LoggerFactory

/** Shared by the crash-handler and ANR-detector defaults, which each report through their own reporter. */
private fun createReporter(
    platformProvider: ILoggerPlatformProvider,
    fileStore: ILogFileStore,
    logger: ILogger,
): ILogCrashReporter =
    LoggerFactory.createCrashReporter(
        LoggerFactory.createCrashLocalTelemetry(platformProvider, fileStore),
        logger,
    )

/**
 * Owns the observability pipeline (remote logging, crash capture, ANR detection) and reacts to
 * config changes. Nothing in it runs while privacy consent is required and not given.
 *
 * [consentRequired] and [consentGiven] return the privacy consent in force, or null while the SDK
 * has no answer of its own, which leaves the cached config to decide. They are read under this
 * class's lock and on sender threads, so they must not take a lock of their own. The parameters
 * after them are test seams.
 */
@Suppress("TooManyFunctions", "LongParameterList")
internal class LoggerLifecycleManager(
    private val context: Context,
    private val featureManagerProvider: () -> IFeatureManager,
    private val consentRequired: () -> Boolean?,
    private val consentGiven: () -> Boolean?,
    private val platformProviderFactory: (Context, () -> IFeatureManager) -> ILoggerPlatformProvider =
        { ctx, fm -> createAndroidLoggerPlatformProvider(ctx, fm) },
    private val logger: ILogger = AndroidLogger(),
    private val fileStoreFactory: (String) -> ILogFileStore = { path -> FileLogStore(path) },
    private val crashHandlerFactory: (ILoggerPlatformProvider, ILogFileStore, ILogger) -> ILogCrashHandler =
        { pp, store, log -> AndroidLogCrashHandler(createReporter(pp, store, log), log) },
    private val anrDetectorFactory: (ILoggerPlatformProvider, ILogFileStore, ILogger) -> ILogAnrDetector =
        { pp, store, log ->
            AndroidLogAnrDetector(
                createReporter(pp, store, log),
                log,
                AnrConstants.DEFAULT_ANR_THRESHOLD_MS,
                AnrConstants.DEFAULT_CHECK_INTERVAL_MS,
                AnrConstants.DEFAULT_BACKGROUND_BLOCK_THRESHOLD_MS,
                // Only "background" downgrades a block to a non-fatal warning; "unknown" is
                // treated as foreground so a genuine ANR is never silently dropped.
                isAppInForeground = { pp.appState != "background" },
            )
        },
    private val remoteTelemetryFactory: (ILoggerPlatformProvider, ILogHttpSender) -> ILogTelemetryRemote =
        { pp, sender -> LoggerFactory.createRemoteTelemetry(pp, sender) },
) : ISingletonModelStoreChangeHandler<ConfigModel>, IObservabilityLifecycleManager {
    private val lock = Any()

    private val platformProvider: ILoggerPlatformProvider by lazy {
        platformProviderFactory(context, featureManagerProvider)
    }

    private val idResolver = LoggerIdResolver(context)

    private val httpSender = OneSignalLogHttpSender(logger, ::isConsentMissing) { platformProvider.isExporterLoggingEnabled }

    private val fileStore: ILogFileStore by lazy { fileStoreFactory(platformProvider.crashStoragePath) }

    private var crashHandler: ILogCrashHandler? = null
    private var anrDetector: ILogAnrDetector? = null
    private var remoteTelemetry: ILogTelemetryRemote? = null
    private var eventRecorder: IObservabilityEventRecorder? = null
    private var currentConfig: ObservabilityConfig? = null

    /**
     * What remote config last asked for, from the cache or a HYDRATE. Kept apart from
     * [currentConfig] because consent can hold it back, and it is what a later grant starts.
     */
    private var requestedConfig: ObservabilityConfig? = null

    /** Level the live sink is actually filtering at, which is not always [currentConfig]'s level. */
    private var activeLogLevel: LogLevel? = null

    @Suppress("TooGenericExceptionCaught")
    override fun initializeFromCachedConfig() {
        if (!ObservabilitySdkSupport.isSupported) {
            Logging.info("OneSignal: Device SDK < ${ObservabilitySdkSupport.MIN_SDK_VERSION}, logger module not supported — skipping")
            return
        }
        try {
            val cachedConfig = readCurrentCachedConfig()
            synchronized(lock) {
                requestedConfig = cachedConfig
                applyRequestedConfig()
            }
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Failed to initialize logger module from cached config: ${t.message}", t)
        }
    }

    override fun subscribeToConfigStore(configModelStore: ConfigModelStore) {
        configModelStore.subscribe(this)
    }

    /**
     * The cached-config remote telemetry may already be live from [initializeFromCachedConfig],
     * so attach at once when it is. A different recorder arriving later takes over, and the one
     * it replaces is detached so it is not left pointing at telemetry this manager will shut down.
     */
    @Suppress("TooGenericExceptionCaught")
    override fun attachEventRecorder(recorder: IObservabilityEventRecorder) {
        synchronized(lock) {
            val previous = eventRecorder
            eventRecorder = recorder
            val telemetry = remoteTelemetry
            Logging.debug("OneSignal: event recorder handed over, remote telemetry is ${if (telemetry == null) "not live yet" else "already live"}")
            if (telemetry == null) return
            if (previous != null && previous !== recorder) {
                try {
                    previous.detach(telemetry)
                } catch (t: Throwable) {
                    Logging.warn("OneSignal: Error detaching the replaced event recorder: ${t.message}", t)
                }
            }
            try {
                recorder.attach(telemetry)
                Logging.info("OneSignal: event recorder attached to the live remote telemetry")
            } catch (t: Throwable) {
                Logging.warn("OneSignal: Failed to attach the event recorder to the live remote telemetry: ${t.message}", t)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun onModelReplaced(model: ConfigModel, tag: String) {
        if (tag != ModelChangeTags.HYDRATE) return
        if (!ObservabilitySdkSupport.isSupported) return
        try {
            val newConfig =
                ObservabilityConfig(
                    isEnabled = model.remoteLoggingParams.isEnabled,
                    logLevel = model.remoteLoggingParams.logLevel,
                )
            synchronized(lock) {
                requestedConfig = newConfig
                applyRequestedConfig()
            }
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Failed to refresh logger module from remote config: ${t.message}", t)
        }
    }

    /**
     * Remote config arrives as full replacements (HYDRATE). The only property updates that matter
     * are the two consent ones, where a withdrawal stops the pipeline and a grant starts it.
     */
    @Suppress("TooGenericExceptionCaught")
    override fun onModelUpdated(args: ModelChangedArgs, tag: String) {
        if (!args.isConsentChange || !ObservabilitySdkSupport.isSupported) return
        // Applied off the caller's thread, because an app can set consent on main and stopping the
        // telemetry can wait on a send in flight. Consent is read when this runs, so the last
        // change wins whatever order two of these land in.
        suspendifyOnIO {
            try {
                synchronized(lock) { applyRequestedConfig() }
            } catch (t: Throwable) {
                Logging.warn("OneSignal: Failed to apply a privacy consent change to the logger module: ${t.message}", t)
            }
        }
    }

    /**
     * The pipeline starts from cached config before init has loaded the live one, so each value
     * the SDK cannot answer yet falls back to what the last session stored.
     */
    private fun isConsentMissing(): Boolean =
        (consentRequired() ?: idResolver.resolveConsentRequired()) == true &&
            (consentGiven() ?: idResolver.resolveConsentGiven()) != true

    /**
     * Call while holding [lock]. Applies [requestedConfig], or everything off while privacy
     * consent is missing. Crash and ANR capture only write to disk, but they stop too.
     */
    private fun applyRequestedConfig() {
        val requested = requestedConfig ?: return
        val consentMissing = isConsentMissing()
        if (consentMissing && requested.isEnabled) {
            Logging.debug("OneSignal: logger module held back, privacy consent is required and not given")
        }
        val effective = if (consentMissing) ObservabilityConfig.DISABLED else requested
        val action = ObservabilityConfigEvaluator.evaluate(old = currentConfig, new = effective)
        applyAction(action, effective)
    }

    private fun readCurrentCachedConfig(): ObservabilityConfig {
        val enabled = platformProvider.isRemoteLoggingEnabled
        val level = LogLevel.fromString(platformProvider.remoteLogLevel)
        return ObservabilityConfig(isEnabled = enabled, logLevel = level)
    }

    /**
     * Call while holding [lock]. [currentConfig] advances only once the requested state is actually
     * in place, so a component that failed to start is retried by the next HYDRATE.
     */
    private fun applyAction(action: ObservabilityConfigAction, newConfig: ObservabilityConfig) {
        // Honor "off" from actual liveness rather than the diff: a partial-failure Enable leaves
        // components live under a config never committed, so the kill switch would be ignored.
        if (!newConfig.isEnabled && isAnyFeatureLive()) {
            disableFeatures()
            currentConfig = newConfig
            return
        }
        val applied =
            when (action) {
                is ObservabilityConfigAction.Enable -> enableFeatures(newConfig.logLevel ?: LogLevel.ERROR)
                is ObservabilityConfigAction.UpdateLogLevel -> updateLogLevel(action.newLevel)
                is ObservabilityConfigAction.Disable -> {
                    disableFeatures()
                    true
                }
                is ObservabilityConfigAction.NoChange -> reconcileUnchangedConfig(newConfig)
            }
        if (applied) currentConfig = newConfig
    }

    /**
     * `NoChange` only means the desired config is unchanged, and a stable payload keeps evaluating
     * to it, so decide off actual liveness — there may be no later evaluation at all.
     */
    private fun reconcileUnchangedConfig(newConfig: ObservabilityConfig): Boolean {
        val logLevel = newConfig.logLevel ?: LogLevel.ERROR
        if (!newConfig.isEnabled || isEveryFeatureLive(logLevel)) {
            Logging.debug("OneSignal: logger config unchanged")
            return true
        }
        return enableFeatures(logLevel)
    }

    private fun isAnyFeatureLive(): Boolean = crashHandler != null || anrDetector != null || remoteTelemetry != null

    private fun isEveryFeatureLive(logLevel: LogLevel): Boolean =
        crashHandler != null && anrDetector != null && remoteTelemetry != null && activeLogLevel == logLevel

    /**
     * Starts whatever is not already running; one component failing must not stop the others.
     * @return true when every feature is up, so the caller knows whether to commit the config
     */
    @Suppress("TooGenericExceptionCaught")
    private fun enableFeatures(logLevel: LogLevel): Boolean {
        Logging.info("OneSignal: Enabling logger module features at level $logLevel")
        var allStarted = true
        try {
            startCrashHandler()
        } catch (t: Throwable) {
            allStarted = false
            Logging.warn("OneSignal: Failed to start logger crash handler: ${t.message}", t)
        }
        try {
            startAnrDetector()
        } catch (t: Throwable) {
            allStarted = false
            Logging.warn("OneSignal: Failed to start logger ANR detector: ${t.message}", t)
        }
        try {
            // Guarded like the other two so a retry does not tear down a healthy sink, but a retry
            // can carry a newer level, so compare against the level actually in force.
            if (remoteTelemetry == null || activeLogLevel != logLevel) startLogging(logLevel)
        } catch (t: Throwable) {
            allStarted = false
            Logging.warn("OneSignal: Failed to start logger logging: ${t.message}", t)
        }
        if (!allStarted) {
            Logging.warn("OneSignal: Some logger features did not start; will retry on the next config refresh")
        }
        return allStarted
    }

    @Suppress("TooGenericExceptionCaught")
    private fun disableFeatures() {
        Logging.info("OneSignal: Disabling logger module features")
        // Clear each reference before the teardown call: a collaborator that throws on the way
        // down would otherwise leave its field set, and the start guards would treat it as live.
        // The event recorder is the exception: it is kept so the next enable re-attaches it.
        try {
            val detector = anrDetector
            anrDetector = null
            detector?.stop()
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Error stopping logger ANR detector: ${t.message}", t)
        }
        try {
            val handler = crashHandler
            crashHandler = null
            handler?.unregister()
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Error unregistering logger crash handler: ${t.message}", t)
        }
        try {
            val recorder = eventRecorder
            val telemetry = remoteTelemetry
            if (recorder != null && telemetry != null) {
                recorder.detach(telemetry)
                Logging.info("OneSignal: event recorder detached from the remote telemetry")
            }
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Error detaching the event recorder: ${t.message}", t)
        }
        try {
            val telemetry = remoteTelemetry
            remoteTelemetry = null
            activeLogLevel = null
            Logging.setLoggerTelemetry(null) { false }
            telemetry?.shutdown()
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Error disabling logger logging: ${t.message}", t)
        }
    }

    /** @return true when the new level is live, so the caller knows whether to commit the config */
    @Suppress("TooGenericExceptionCaught")
    private fun updateLogLevel(newLevel: LogLevel): Boolean {
        Logging.info("OneSignal: Updating logger module log level to $newLevel")
        return try {
            startLogging(newLevel)
            true
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Failed to update logger log level: ${t.message}", t)
            false
        }
    }

    /**
     * [ILogCrashHandler.initialize] can chain onto the process-global handler before it throws, so
     * a failed start must unregister — abandoning it lets the retry chain a second one.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun startCrashHandler() {
        if (crashHandler != null) return
        val handler = crashHandlerFactory(platformProvider, fileStore, logger)
        try {
            handler.initialize()
        } catch (t: Throwable) {
            try {
                handler.unregister()
            } catch (inner: Throwable) {
                Logging.warn("OneSignal: Error unwinding a partially initialized logger crash handler: ${inner.message}", inner)
            }
            throw t
        }
        crashHandler = handler
        Logging.info("OneSignal: logger crash handler initialized — logs at: ${platformProvider.crashStoragePath}")
    }

    /** Same partial-start unwind as [startCrashHandler]: a throwing start() may already have spawned its watchdog. */
    @Suppress("TooGenericExceptionCaught")
    private fun startAnrDetector() {
        if (anrDetector != null) return
        val detector = anrDetectorFactory(platformProvider, fileStore, logger)
        try {
            detector.start()
        } catch (t: Throwable) {
            try {
                detector.stop()
            } catch (inner: Throwable) {
                Logging.warn("OneSignal: Error unwinding a partially started logger ANR detector: ${inner.message}", inner)
            }
            throw t
        }
        anrDetector = detector
        Logging.info("OneSignal: logger ANR detector started")
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startLogging(logLevel: LogLevel) {
        // Build the replacement before parting with the incumbent: a throwing factory must cost
        // nothing, so a failed level change leaves the working sink serving at its old level. The
        // field and Logging's global then move together, before the old sink is shut down.
        val telemetry = remoteTelemetryFactory(platformProvider, httpSender)
        val shouldSend: (LogLevel) -> Boolean = { level ->
            logLevel != LogLevel.NONE && level <= logLevel
        }
        val previous = remoteTelemetry
        remoteTelemetry = telemetry
        activeLogLevel = logLevel
        Logging.setLoggerTelemetry(telemetry, shouldSend)
        // Isolated like the shutdown below: the telemetry is already live, so a recorder fault
        // must not fail the level change.
        try {
            eventRecorder?.let {
                it.attach(telemetry)
                Logging.info("OneSignal: event recorder attached to the remote telemetry at level $logLevel")
            }
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Failed to attach the event recorder: ${t.message}", t)
        }
        try {
            previous?.shutdown()
        } catch (t: Throwable) {
            Logging.warn("OneSignal: Error shutting down previous logger telemetry: ${t.message}", t)
        }
        Logging.info("OneSignal: logger module logging active at level $logLevel")
    }
}
