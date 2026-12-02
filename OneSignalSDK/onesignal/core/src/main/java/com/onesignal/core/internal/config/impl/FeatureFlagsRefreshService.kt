package com.onesignal.core.internal.config.impl

import com.onesignal.common.modeling.ISingletonModelStoreChangeHandler
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.modeling.ModelChangedArgs
import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.common.threading.runOnSerialIO
import com.onesignal.core.internal.application.IApplicationLifecycleHandler
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.backend.IFeatureFlagsBackendService
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelChangeTags
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.config.isConsentChange
import com.onesignal.core.internal.startup.IStartableService
import com.onesignal.debug.internal.logging.Logging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

/**
 * Fetches remote SDK feature flags when the app is in the foreground, immediately on focus and then
 * every [refreshIntervalMs] while the session stays in the foreground. Updates
 * [ConfigModel.sdkRemoteFeatureFlags] / [ConfigModel.sdkRemoteFeatureFlagMetadata] so
 * [com.onesignal.core.internal.features.FeatureManager] stays in sync.
 *
 * Remote fields are updated in place on the live [ConfigModel] (with [ConfigModelChangeTags.REMOTE_FEATURE_FLAGS])
 * so concurrent hydration cannot be overwritten by a stale full-model snapshot.
 *
 * Polling is keyed on the active [ConfigModel.appId]: once a poll loop is running for a given
 * appId, redundant triggers (e.g. [com.onesignal.common.modeling.ModelChangeTags.HYDRATE] replaces
 * from [ConfigModelStoreListener.fetchParams] that write the same appId back) are a no-op so we
 * don't double-fire the Turbine GET at startup. Genuine appId changes still cancel and restart.
 *
 * Nothing is polled while privacy consent is required and not given. A change to either consent
 * property re-evaluates polling right away, so a withdrawal stops it and a grant starts it.
 *
 * IMPORTANT: Constructor parameters must remain limited to types the IoC reflection can resolve
 * via [com.onesignal.common.services.IServiceProvider] (registered services or `List<Service>`).
 * Configuration knobs like [refreshIntervalMs] live as `internal var` instead so reflection in
 * [com.onesignal.common.services.ServiceRegistrationReflection.resolve] still picks the only
 * constructor and tests can still override the value before [start].
 */
internal class FeatureFlagsRefreshService(
    private val applicationService: IApplicationService,
    private val configModelStore: ConfigModelStore,
    private val featureFlagsBackend: IFeatureFlagsBackendService,
) : IStartableService,
    IApplicationLifecycleHandler,
    ISingletonModelStoreChangeHandler<ConfigModel> {
    /**
     * Foreground polling cadence; defaults to [DEFAULT_REFRESH_INTERVAL_MS] (8 minutes). Test-only
     * override (must be set before [start] / focus) – keep out of the constructor so the IoC's
     * reflection-based resolver doesn't trip on a non-service `Long` parameter (see class KDoc).
     */
    internal var refreshIntervalMs: Long = DEFAULT_REFRESH_INTERVAL_MS

    private var pollJob: Job? = null

    /**
     * AppId currently being polled. Used to dedup redundant `restartForegroundPolling` triggers
     * (e.g. HYDRATE replace from [ConfigModelStoreListener.fetchParams] that doesn't change the
     * appId). Cleared in [onUnfocused] so the next focus event always re-arms polling.
     */
    private var pollingAppId: String? = null

    /**
     * Numbers each poll loop, so a loop that stops itself only clears the state above while it is
     * still the current one. Guarded by this instance's monitor, like [pollJob] and [pollingAppId].
     */
    private var pollGeneration = 0

    override fun start() {
        applicationService.addApplicationLifecycleHandler(this)
        configModelStore.subscribe(this)
        // Foreground-at-subscribe is handled by [IApplicationService.addApplicationLifecycleHandler] (fires onFocus).
    }

    // restartForegroundPolling calls launchOnIO; on cold start that can be the first
    // OneSignalDispatchers consumer and pay the lazy-chain init cost on the main thread
    // (SDK-4506). SerialIO also preserves order with the matching onUnfocused cancel.
    override fun onFocus(firedOnSubscribe: Boolean) {
        runOnSerialIO { restartForegroundPolling() }
    }

    override fun onUnfocused() {
        runOnSerialIO {
            // Qualify `this` so we lock on the service instance (same monitor
            // restartForegroundPolling acquires), not on the no-receiver lambda.
            synchronized(this@FeatureFlagsRefreshService) {
                pollJob?.cancel()
                pollJob = null
                pollingAppId = null
            }
        }
    }

    override fun onModelUpdated(
        args: ModelChangedArgs,
        tag: String,
    ) {
        if (args.property != ConfigModel::appId.name && !args.isConsentChange) {
            return
        }
        if (applicationService.isInForeground) {
            restartForegroundPolling()
        }
    }

    override fun onModelReplaced(
        model: ConfigModel,
        tag: String,
    ) {
        if (tag != ModelChangeTags.HYDRATE && tag != ModelChangeTags.NORMAL) {
            return
        }
        if (model.appId.isNotEmpty() && applicationService.isInForeground) {
            restartForegroundPolling()
        }
    }

    private fun restartForegroundPolling() {
        synchronized(this) {
            val appId = configModelStore.model.appId
            // Without an appId or without privacy consent nothing may be fetched, so any running loop ends here.
            if (appId.isEmpty() || configModelStore.model.isAwaitingConsent) {
                pollJob?.cancel()
                pollJob = null
                pollingAppId = null
                return
            }
            // Dedup: an active loop for the same appId is already covering us.
            if (pollingAppId == appId) {
                return
            }
            pollJob?.cancel()
            pollingAppId = appId
            val generation = ++pollGeneration
            pollJob =
                OneSignalDispatchers.launchOnIO {
                    while (coroutineContext.isActive && applicationService.isInForeground) {
                        // Consent can go missing between two polls, ahead of the change event.
                        if (configModelStore.model.isAwaitingConsent) {
                            releasePolling(generation)
                            break
                        }
                        val current = configModelStore.model.appId
                        if (current.isNotEmpty()) {
                            try {
                                fetchAndApply(current)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Logging.warn("FeatureFlagsRefreshService: fetch failed", e)
                            }
                        }
                        delay(refreshIntervalMs)
                    }
                }
        }
    }

    /**
     * Forgets the loop that is stopping itself, so the next trigger can start a new one. A plain
     * break would leave [pollingAppId] set and that trigger would be dropped as a duplicate.
     */
    private fun releasePolling(generation: Int) {
        synchronized(this) {
            if (generation == pollGeneration) {
                pollJob = null
                pollingAppId = null
            }
        }
    }

    private suspend fun fetchAndApply(appId: String) {
        val outcome = featureFlagsBackend.fetchRemoteFeatureFlags(appId)
        if (!outcome.isSuccess) {
            return
        }
        val result = outcome.result ?: return
        val current = configModelStore.model
        val newMetaString = result.metadataJson
        val beforeKeys = current.sdkRemoteFeatureFlags.toSet()
        val afterKeys = result.enabledKeys.toSet()
        if (afterKeys == beforeKeys && newMetaString == current.sdkRemoteFeatureFlagMetadata) {
            return
        }

        val tag = ConfigModelChangeTags.REMOTE_FEATURE_FLAGS
        current.setListProperty(ConfigModel::sdkRemoteFeatureFlags.name, result.enabledKeys, tag)
        current.setOptStringProperty(ConfigModel::sdkRemoteFeatureFlagMetadata.name, newMetaString, tag)
    }

    companion object {
        // Foreground polling cadence for remote feature flags (8 minutes).
        private const val DEFAULT_REFRESH_INTERVAL_MS = 480_000L
    }
}
