package com.onesignal.core

import com.onesignal.common.modules.IModule
import com.onesignal.common.services.ServiceBuilder
import com.onesignal.common.threading.DispatcherChoiceReporter
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.application.impl.ApplicationService
import com.onesignal.core.internal.backend.IFeatureFlagsBackendService
import com.onesignal.core.internal.backend.IParamsBackendService
import com.onesignal.core.internal.backend.impl.FeatureFlagsBackendService
import com.onesignal.core.internal.backend.impl.ParamsBackendService
import com.onesignal.core.internal.background.IBackgroundManager
import com.onesignal.core.internal.background.IBackgroundService
import com.onesignal.core.internal.background.impl.BackgroundManager
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.config.impl.ConfigModelStoreListener
import com.onesignal.core.internal.config.impl.FeatureFlagsRefreshService
import com.onesignal.core.internal.config.impl.IdentityVerificationService
import com.onesignal.core.internal.database.IDatabaseProvider
import com.onesignal.core.internal.database.impl.DatabaseProvider
import com.onesignal.core.internal.device.IConnectivityMonitor
import com.onesignal.core.internal.device.IDeviceService
import com.onesignal.core.internal.device.IFidEnv
import com.onesignal.core.internal.device.IInstallIdService
import com.onesignal.core.internal.device.impl.ConnectivityMonitor
import com.onesignal.core.internal.device.impl.DeviceService
import com.onesignal.core.internal.device.impl.FidEnvService
import com.onesignal.core.internal.device.impl.InstallIdService
import com.onesignal.core.internal.features.FeatureManager
import com.onesignal.core.internal.features.IFeatureManager
import com.onesignal.core.internal.gesture.DeviceGestureDetector
import com.onesignal.core.internal.http.IHttpClient
import com.onesignal.core.internal.http.impl.HttpClient
import com.onesignal.core.internal.http.impl.HttpConnectionFactory
import com.onesignal.core.internal.http.impl.IHttpConnectionFactory
import com.onesignal.core.internal.language.ILanguageContext
import com.onesignal.core.internal.language.impl.LanguageContext
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.operations.impl.OperationModelStore
import com.onesignal.core.internal.operations.impl.OperationRepo
import com.onesignal.core.internal.operations.impl.OperationRetryTrigger
import com.onesignal.core.internal.permissions.IRequestPermissionService
import com.onesignal.core.internal.permissions.impl.RequestPermissionService
import com.onesignal.core.internal.preferences.IPreferencesService
import com.onesignal.core.internal.preferences.impl.PreferencesService
import com.onesignal.core.internal.purchases.impl.TrackGooglePurchase
import com.onesignal.core.internal.startup.IStartableService
import com.onesignal.core.internal.time.ITime
import com.onesignal.core.internal.time.impl.Time
import com.onesignal.debug.internal.crash.OneSignalCrashUploaderWrapper
import com.onesignal.debug.internal.logging.logger.android.AndroidLogger
import com.onesignal.inAppMessages.IInAppMessagesManager
import com.onesignal.inAppMessages.internal.MisconfiguredIAMManager
import com.onesignal.location.ILocationManager
import com.onesignal.location.internal.MisconfiguredLocationManager
import com.onesignal.logger.IObservabilityEventRecorder
import com.onesignal.logger.LoggerFactory
import com.onesignal.notifications.INotificationsManager
import com.onesignal.notifications.internal.MisconfiguredNotificationsManager
import com.onesignal.session.internal.session.operations.SessionStateModelStore
import com.onesignal.user.internal.jwt.JwtTokenStore

internal class CoreModule : IModule {
    override fun register(builder: ServiceBuilder) {
        // Low Level Services
        builder.register<PreferencesService>()
            .provides<IPreferencesService>()
            .provides<IStartableService>()
        builder.register<HttpConnectionFactory>().provides<IHttpConnectionFactory>()
        builder.register<HttpClient>().provides<IHttpClient>()
        // Reuse the process-wide instance shared with ActivityLifecycleInitializer (so the activity
        // lifecycle observed before SDK init is visible) when the startup initializer ran; otherwise
        // create a fresh instance for this init.
        builder.register { ApplicationService.getInstanceOrNull() ?: ApplicationService() }
            .provides<IApplicationService>()
        builder.register<DeviceService>().provides<IDeviceService>()
        builder.register<FidEnvService>().provides<IFidEnv>()
        builder.register<ConnectivityMonitor>().provides<IConnectivityMonitor>()
        builder.register<Time>().provides<ITime>()
        builder.register<DatabaseProvider>().provides<IDatabaseProvider>()
        builder.register<InstallIdService>().provides<IInstallIdService>()

        // Params (Config)
        builder.register<ConfigModelStore>().provides<ConfigModelStore>()
        builder.register<FeatureManager>()
            .provides<IFeatureManager>()
            .provides<IStartableService>()
        builder.register<ParamsBackendService>().provides<IParamsBackendService>()
        builder.register<FeatureFlagsBackendService>().provides<IFeatureFlagsBackendService>()
        builder.register<ConfigModelStoreListener>().provides<IStartableService>()
        builder.register<FeatureFlagsRefreshService>().provides<IStartableService>()
        builder.register<DispatcherChoiceReporter>().provides<IStartableService>()

        builder.register<JwtTokenStore>().provides<JwtTokenStore>()
        builder.register<IdentityVerificationService>()
            .provides<IdentityVerificationService>()
            .provides<IStartableService>()

        // Operations
        builder.register<OperationModelStore>().provides<OperationModelStore>()
        builder.register<SessionStateModelStore>().provides<SessionStateModelStore>()
        builder.register<OperationRepo>()
            .provides<OperationRepo>()
            .provides<IOperationRepo>()
            .provides<IBackgroundService>()
            .provides<IStartableService>()
        builder.register<OperationRetryTrigger>().provides<IStartableService>()

        // Permissions
        builder.register<RequestPermissionService>()
            .provides<RequestPermissionService>()
            .provides<IRequestPermissionService>()

        // Language
        builder.register<LanguageContext>().provides<ILanguageContext>()

        // Background
        builder.register<BackgroundManager>()
            .provides<IBackgroundManager>()
            .provides<IStartableService>()

        // Device gesture
        builder.register<DeviceGestureDetector>().provides<IStartableService>()

        // Purchase Tracking
        builder.register<TrackGooglePurchase>().provides<IStartableService>()

        // Crash Uploader (crash handler is initialized directly in OneSignalImp for early initialization)
        builder.register<OneSignalCrashUploaderWrapper>().provides<IStartableService>()

        // Observability events; the observability lifecycle manager attaches the remote telemetry after bootstrap.
        builder.register { provider ->
            val featureManager = provider.getService(IFeatureManager::class.java)
            LoggerFactory.createObservabilityEventRecorder(
                flags = { flag -> featureManager.isEnabled(flag) },
                logger = AndroidLogger(),
            )
        }.provides<IObservabilityEventRecorder>()

        registerMisconfiguredFallbacks(builder)
    }

    // Register dummy services in the event they are not configured. These dummy services
    // will throw an error message if the associated functionality is attempted to be used.
    private fun registerMisconfiguredFallbacks(builder: ServiceBuilder) {
        builder.register<MisconfiguredNotificationsManager>().provides<INotificationsManager>()
        builder.register<MisconfiguredIAMManager>().provides<IInAppMessagesManager>()
        builder.register<MisconfiguredLocationManager>().provides<ILocationManager>()
    }
}
