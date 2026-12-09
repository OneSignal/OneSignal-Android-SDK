package com.onesignal.core.internal.config.impl

import com.onesignal.common.exceptions.BackendException
import com.onesignal.common.modeling.ISingletonModelStoreChangeHandler
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.modeling.ModelChangedArgs
import com.onesignal.common.threading.suspendifyOnIO
import com.onesignal.core.internal.backend.IParamsBackendService
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.startup.IStartableService
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.user.internal.jwt.JwtRequirement
import com.onesignal.user.internal.subscriptions.ISubscriptionManager
import kotlinx.coroutines.delay
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger

/**
 * This is responsible for refreshing the parameters of the current OneSignal appId, whenever
 * required.  A refresh is required when:
 *
 * 1. The SDK has been started and an appId first assigned.
 * 2. The SDK has had it's appId changed.
 * 3. Privacy consent has been given, or is no longer required, after a start that had to skip it.
 *
 * Nothing is fetched while privacy consent is required and not given.
 */
internal class ConfigModelStoreListener(
    private val _configModelStore: ConfigModelStore,
    private val _paramsBackendService: IParamsBackendService,
    private val _subscriptionManager: ISubscriptionManager,
) : IStartableService, ISingletonModelStoreChangeHandler<ConfigModel> {
    /**
     * Test-only override kept out of the constructor so the IoC resolver sees
     * only service parameters.
     */
    internal var retryDelay: suspend (Long) -> Unit = { delay(it) }

    private val fetchGeneration = AtomicInteger()

    override fun start() {
        _configModelStore.subscribe(this)
        fetchParams()
    }

    override fun onModelUpdated(
        args: ModelChangedArgs,
        tag: String,
    ) {
        if (args.property != ConfigModel::appId.name && !_configModelStore.model.didConsentWaitEnd(args)) {
            return
        }

        fetchParams()
    }

    override fun onModelReplaced(
        model: ConfigModel,
        tag: String,
    ) {
        if (tag != ModelChangeTags.NORMAL) {
            return
        }

        fetchParams()
    }

    private fun fetchParams() {
        val appId = _configModelStore.model.appId

        if (appId.isEmpty()) {
            return
        }

        if (_configModelStore.model.isAwaitingConsent) {
            Logging.debug("ConfigModelListener: not fetching parameters, privacy consent is required and not given")
            return
        }

        val generation = fetchGeneration.incrementAndGet()

        suspendifyOnIO {
            Logging.debug("ConfigModelListener: fetching parameters for appId: $appId")

            var androidParamsRetries = 0
            var success = false
            do {
                if (isRetryOver(generation)) {
                    Logging.debug("ConfigModelListener: no longer fetching parameters for appId: $appId")
                    return@suspendifyOnIO
                }

                try {
                    val params = _paramsBackendService.fetchParams(appId, _subscriptionManager.subscriptions.push.id.ifEmpty { null })

                    // copy current model into new model, then override with what comes down.
                    val config = ConfigModel()
                    config.initializeFromModel(null, _configModelStore.model)

                    config.isInitializedWithRemote = true

                    // these are always copied from the backend params
                    config.appId = appId
                    config.notificationChannels = params.notificationChannels
                    config.googleProjectNumber = params.googleProjectNumber
                    config.dashboardSenderAppId = appId
                    config.fcmParams.projectId = params.fcmParams.projectId
                    config.fcmParams.appId = params.fcmParams.appId
                    config.fcmParams.apiKey = params.fcmParams.apiKey
                    config.useIdentityVerification = JwtRequirement.fromBoolean(params.useIdentityVerification ?: false)

                    // these are only copied from the backend params when the backend has set them.
                    params.enterprise?.let { config.enterprise = it }
                    params.firebaseAnalytics?.let { config.firebaseAnalytics = it }
                    params.restoreTTLFilter?.let { config.restoreTTLFilter = it }
                    params.clearGroupOnSummaryClick?.let { config.clearGroupOnSummaryClick = it }
                    params.receiveReceiptEnabled?.let { config.receiveReceiptEnabled = it }
                    params.disableGMSMissingPrompt?.let { config.disableGMSMissingPrompt = it }
                    params.unsubscribeWhenNotificationsDisabled?.let { config.unsubscribeWhenNotificationsDisabled = it }
                    params.locationShared?.let { config.locationShared = it }
                    params.opRepoExecutionInterval?.let { config.opRepoExecutionInterval = it }
                    params.influenceParams.notificationLimit?.let { config.influenceParams.notificationLimit = it }
                    params.influenceParams.indirectNotificationAttributionWindow?.let { config.influenceParams.indirectNotificationAttributionWindow = it }
                    params.influenceParams.iamLimit?.let { config.influenceParams.iamLimit = it }
                    params.influenceParams.indirectIAMAttributionWindow?.let { config.influenceParams.indirectIAMAttributionWindow = it }
                    params.influenceParams.isDirectEnabled?.let { config.influenceParams.isDirectEnabled = it }
                    params.influenceParams.isIndirectEnabled?.let { config.influenceParams.isIndirectEnabled = it }
                    params.influenceParams.isUnattributedEnabled?.let { config.influenceParams.isUnattributedEnabled = it }

                    // An absent or invalid interval falls back to the default instead of keeping a stale one.
                    config.sessionHeartbeatInterval = params.sessionHeartbeatInterval ?: ConfigModel.DEFAULT_SESSION_HEARTBEAT_INTERVAL_MS

                    // Unlike the fields above, an absent log_level is a revocation rather than a
                    // decline to change: keeping the old level would outlive the kill switch.
                    config.remoteLoggingParams.logLevel = params.remoteLoggingParams.logLevel
                    config.remoteLoggingParams.isEnabled = params.remoteLoggingParams.isEnabled

                    // Re-source from live model: replace() is a full data.clear()+putAll(),
                    // and these fields are written in-place by FeatureFlagsRefreshService.
                    config.sdkRemoteFeatureFlags = _configModelStore.model.sdkRemoteFeatureFlags
                    config.sdkRemoteFeatureFlagMetadata = _configModelStore.model.sdkRemoteFeatureFlagMetadata

                    // Same for consent, which an app can set from any thread. A setter can still
                    // land between here and replace().
                    config.consentRequired = params.requiresUserPrivacyConsent ?: _configModelStore.model.consentRequired
                    config.consentGiven = _configModelStore.model.consentGiven

                    // The request can outlast a withdrawal or a newer fetch. A hydrate marks the
                    // config as fetched, which starts push token registration.
                    if (isRetryOver(generation)) {
                        Logging.debug("ConfigModelListener: dropping a stale parameters response for appId: $appId")
                        return@suspendifyOnIO
                    }

                    _configModelStore.replace(config, ModelChangeTags.HYDRATE)
                    success = true
                } catch (ex: BackendException) {
                    if (ex.statusCode == HttpURLConnection.HTTP_FORBIDDEN) {
                        Logging.fatal("403 error getting OneSignal params, omitting further retries!")
                        return@suspendifyOnIO
                    } else {
                        var sleepTime = MIN_WAIT_BETWEEN_RETRIES + androidParamsRetries * INCREASE_BETWEEN_RETRIES
                        if (sleepTime > MAX_WAIT_BETWEEN_RETRIES) {
                            sleepTime = MAX_WAIT_BETWEEN_RETRIES
                        }

                        Logging.info("Failed to get Android parameters, trying again in " + sleepTime / 1000 + " seconds.")

                        retryDelay(sleepTime.toLong())
                        androidParamsRetries++
                    }
                }
            } while (!success)
        }
    }

    /** Stops superseded retries if consent is withdrawn and granted again during one backoff. */
    private fun isRetryOver(generation: Int): Boolean = _configModelStore.model.isAwaitingConsent || generation != fetchGeneration.get()

    companion object {
        private const val INCREASE_BETWEEN_RETRIES = 10000
        private const val MIN_WAIT_BETWEEN_RETRIES = 30000
        private const val MAX_WAIT_BETWEEN_RETRIES = 90000
    }
}
