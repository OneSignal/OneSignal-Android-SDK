package com.onesignal.internal

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.modeling.ModelChangedArgs
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.features.IFeatureManager
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.crash.ObservabilitySdkSupport
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.debug.internal.logging.logger.android.LOG_SEND_ATTEMPTED
import com.onesignal.debug.internal.logging.logger.android.LOG_SEND_BLOCKED_BY_CONSENT
import com.onesignal.debug.internal.logging.logger.android.unreachableLogRequest
import com.onesignal.logger.ILogAnrDetector
import com.onesignal.logger.ILogCrashHandler
import com.onesignal.logger.ILogFileStore
import com.onesignal.logger.ILogHttpSender
import com.onesignal.logger.ILogTelemetryRemote
import com.onesignal.logger.ILoggerPlatformProvider
import com.onesignal.logger.IObservabilityEventRecorder
import com.onesignal.mocks.IOMockHelper
import com.onesignal.mocks.IOMockHelper.awaitIO
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.annotation.Config
import com.onesignal.core.internal.config.CONFIG_NAME_SPACE as configNameSpace

@RobolectricTest
@Config(sdk = [Build.VERSION_CODES.O])
class LoggerLifecycleManagerConsentTest : FunSpec({
    listener(IOMockHelper)

    lateinit var context: Context
    lateinit var featureManager: IFeatureManager

    fun writeCachedConsent(
        required: Boolean? = null,
        given: Boolean? = null,
    ) {
        val configModel = JSONObject()
        required?.let { configModel.put(ConfigModel::consentRequired.name, it) }
        given?.let { configModel.put(ConfigModel::consentGiven.name, it) }
        context.getSharedPreferences(PreferenceStores.ONESIGNAL, Context.MODE_PRIVATE)
            .edit()
            .putString(PreferenceOneSignalKeys.MODEL_STORE_PREFIX + configNameSpace, JSONArray().put(configModel).toString())
            .commit()
    }

    class Pipeline(
        context: Context,
        featureManager: IFeatureManager,
        cachedLoggingEnabled: Boolean = true,
    ) {
        var required: Boolean? = null
        var given: Boolean? = null
        val crashHandler = mockk<ILogCrashHandler>(relaxed = true)
        val anrDetector = mockk<ILogAnrDetector>(relaxed = true)
        val telemetries = mutableListOf<ILogTelemetryRemote>()

        private val platformProvider =
            mockk<ILoggerPlatformProvider>(relaxed = true).also {
                every { it.isRemoteLoggingEnabled } returns cachedLoggingEnabled
                every { it.remoteLogLevel } returns if (cachedLoggingEnabled) "ERROR" else null
            }

        val manager =
            LoggerLifecycleManager(
                context = context,
                featureManagerProvider = { featureManager },
                consentRequired = { required },
                consentGiven = { given },
                platformProviderFactory = { _, _ -> platformProvider },
                logger = mockk(relaxed = true),
                fileStoreFactory = { mockk<ILogFileStore>(relaxed = true) },
                crashHandlerFactory = { _, _, _ -> crashHandler },
                anrDetectorFactory = { _, _, _ -> anrDetector },
                remoteTelemetryFactory = { _, _ -> mockk<ILogTelemetryRemote>(relaxed = true).also { telemetries += it } },
            )

        // Read by reflection because remoteTelemetryFactory does not run while
        // consent blocks startup.
        val sender: ILogHttpSender
            get() =
                LoggerLifecycleManager::class.java.getDeclaredField("httpSender").apply { isAccessible = true }.get(manager)
                    as ILogHttpSender

        fun setConsent(
            property: String,
            newValue: Boolean,
        ) {
            val oldValue = if (property == ConfigModel::consentRequired.name) required else given
            if (property == ConfigModel::consentRequired.name) required = newValue else given = newValue
            manager.onModelUpdated(ModelChangedArgs(ConfigModel(), property, property, oldValue, newValue), ModelChangeTags.NORMAL)
        }

        fun shouldBeStopped() {
            verify(exactly = 0) { crashHandler.initialize() }
            verify(exactly = 0) { anrDetector.start() }
            telemetries.size shouldBe 0
        }

        fun shouldBeStartedOnce() {
            verify(exactly = 1) { crashHandler.initialize() }
            verify(exactly = 1) { anrDetector.start() }
            telemetries.size shouldBe 1
        }
    }

    fun hydrate(
        isEnabled: Boolean,
        logLevel: LogLevel?,
    ): ConfigModel {
        val config = ConfigModel()
        config.remoteLoggingParams.isEnabled = isEnabled
        logLevel?.let { config.remoteLoggingParams.logLevel = it }
        return config
    }

    beforeEach {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PreferenceStores.ONESIGNAL, Context.MODE_PRIVATE).edit().clear().commit()
        featureManager = mockk<IFeatureManager>().also { every { it.enabledFeatureKeys() } returns emptyList() }
        ObservabilitySdkSupport.isSupported = true
    }

    afterEach {
        ObservabilitySdkSupport.reset()
        context.getSharedPreferences(PreferenceStores.ONESIGNAL, Context.MODE_PRIVATE).edit().clear().commit()
        // Logging stores telemetry in a global singleton, so clear it to avoid
        // leaking into other specs.
        Logging.setLoggerTelemetry(null) { false }
    }

    test("cold start starts nothing when this launch requires consent and it has not been given") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true

        pipeline.manager.initializeFromCachedConfig()

        pipeline.shouldBeStopped()
    }

    test("cold start starts the pipeline when this launch's consent is given") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.given = true

        pipeline.manager.initializeFromCachedConfig()

        pipeline.shouldBeStartedOnce()
    }

    test("cold start falls back to the cached consent for values the app has not set yet") {
        writeCachedConsent(required = true, given = false)
        val blocked = Pipeline(context, featureManager)
        blocked.manager.initializeFromCachedConfig()
        blocked.shouldBeStopped()

        writeCachedConsent(required = true, given = true)
        val open = Pipeline(context, featureManager)
        open.manager.initializeFromCachedConfig()
        open.shouldBeStartedOnce()
    }

    test("cold start lets this launch's values override the cache") {
        writeCachedConsent(required = true, given = true)
        val withdrawnAtLaunch = Pipeline(context, featureManager)
        withdrawnAtLaunch.given = false
        withdrawnAtLaunch.manager.initializeFromCachedConfig()
        withdrawnAtLaunch.shouldBeStopped()

        writeCachedConsent(required = true, given = false)
        val grantedAtLaunch = Pipeline(context, featureManager)
        grantedAtLaunch.given = true
        grantedAtLaunch.manager.initializeFromCachedConfig()
        grantedAtLaunch.shouldBeStartedOnce()
    }

    test("cold start is unchanged for an app that does not require consent") {
        val pipeline = Pipeline(context, featureManager)

        pipeline.manager.initializeFromCachedConfig()

        pipeline.shouldBeStartedOnce()
    }

    test("giving consent starts the pipeline that the start held back") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.manager.initializeFromCachedConfig()
        pipeline.shouldBeStopped()

        pipeline.setConsent(ConfigModel::consentGiven.name, true)
        awaitIO()

        pipeline.shouldBeStartedOnce()
    }

    test("dropping the consent requirement starts the pipeline") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.manager.initializeFromCachedConfig()

        pipeline.setConsent(ConfigModel::consentRequired.name, false)
        awaitIO()

        pipeline.shouldBeStartedOnce()
    }

    test("withdrawing consent stops logging, crash capture and ANR capture") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.given = true
        pipeline.manager.initializeFromCachedConfig()
        pipeline.shouldBeStartedOnce()

        pipeline.setConsent(ConfigModel::consentGiven.name, false)
        awaitIO()

        verify(exactly = 1) { pipeline.crashHandler.unregister() }
        verify(exactly = 1) { pipeline.anrDetector.stop() }
        verify(exactly = 1) { pipeline.telemetries.single().shutdown() }
    }

    test("turning the requirement on without consent stops a running pipeline") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.manager.initializeFromCachedConfig()
        pipeline.shouldBeStartedOnce()

        pipeline.setConsent(ConfigModel::consentRequired.name, true)
        awaitIO()

        verify(exactly = 1) { pipeline.crashHandler.unregister() }
        verify(exactly = 1) { pipeline.anrDetector.stop() }
        verify(exactly = 1) { pipeline.telemetries.single().shutdown() }
    }

    test("log lines stop reaching the telemetry after a withdrawal") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.given = true
        pipeline.manager.initializeFromCachedConfig()
        val telemetry = pipeline.telemetries.single()
        val emitted = CompletableDeferred<Unit>()
        coEvery { telemetry.emit(any()) } answers {
            emitted.complete(Unit)
            Unit
        }
        Logging.error("routed while consent is given")
        withTimeout(TELEMETRY_TIMEOUT_MS) { emitted.await() }

        pipeline.setConsent(ConfigModel::consentGiven.name, false)
        awaitIO()
        Logging.error("dropped after the withdrawal")
        delay(TELEMETRY_QUIET_MS)

        coVerify(exactly = 1) { telemetry.emit(any()) }
    }

    test("withdrawing and giving consent again restarts the pipeline with a new telemetry") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.given = true
        pipeline.manager.initializeFromCachedConfig()

        pipeline.setConsent(ConfigModel::consentGiven.name, false)
        pipeline.setConsent(ConfigModel::consentGiven.name, true)
        awaitIO()

        verify(exactly = 2) { pipeline.crashHandler.initialize() }
        verify(exactly = 2) { pipeline.anrDetector.start() }
        pipeline.telemetries.size shouldBe 2
        verify(exactly = 1) { pipeline.telemetries.first().shutdown() }
        verify(exactly = 0) { pipeline.telemetries.last().shutdown() }
    }

    test("a consent change does not start a pipeline the remote config has turned off") {
        val pipeline = Pipeline(context, featureManager, cachedLoggingEnabled = false)
        pipeline.required = true
        pipeline.manager.initializeFromCachedConfig()

        pipeline.setConsent(ConfigModel::consentGiven.name, true)
        awaitIO()

        pipeline.shouldBeStopped()
    }

    test("a HYDRATE that enables remote logging starts nothing while consent is missing") {
        val pipeline = Pipeline(context, featureManager, cachedLoggingEnabled = false)
        pipeline.required = true
        pipeline.manager.initializeFromCachedConfig()

        pipeline.manager.onModelReplaced(hydrate(isEnabled = true, logLevel = LogLevel.WARN), ModelChangeTags.HYDRATE)

        pipeline.shouldBeStopped()
    }

    test("consent given after such a HYDRATE starts the pipeline the HYDRATE asked for") {
        val pipeline = Pipeline(context, featureManager, cachedLoggingEnabled = false)
        pipeline.required = true
        pipeline.manager.initializeFromCachedConfig()
        pipeline.manager.onModelReplaced(hydrate(isEnabled = true, logLevel = LogLevel.WARN), ModelChangeTags.HYDRATE)

        pipeline.setConsent(ConfigModel::consentGiven.name, true)
        awaitIO()

        pipeline.shouldBeStartedOnce()
        val emitted = CompletableDeferred<Unit>()
        coEvery { pipeline.telemetries.single().emit(any()) } answers {
            emitted.complete(Unit)
            Unit
        }
        Logging.warn("routed at the hydrated level")
        withTimeout(TELEMETRY_TIMEOUT_MS) { emitted.await() }
    }

    test("a HYDRATE that disables remote logging while consent is missing keeps it off after the grant") {
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.manager.initializeFromCachedConfig()
        pipeline.manager.onModelReplaced(hydrate(isEnabled = false, logLevel = null), ModelChangeTags.HYDRATE)

        pipeline.setConsent(ConfigModel::consentGiven.name, true)
        awaitIO()

        pipeline.shouldBeStopped()
    }

    test("the event recorder is detached on a withdrawal and attached to the new telemetry on a grant") {
        val recorder = mockk<IObservabilityEventRecorder>(relaxed = true)
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.given = true
        pipeline.manager.initializeFromCachedConfig()
        pipeline.manager.attachEventRecorder(recorder)

        pipeline.setConsent(ConfigModel::consentGiven.name, false)
        pipeline.setConsent(ConfigModel::consentGiven.name, true)
        awaitIO()

        verifyOrder {
            recorder.attach(pipeline.telemetries.first())
            recorder.detach(pipeline.telemetries.first())
            recorder.attach(pipeline.telemetries.last())
        }
    }

    test("a consent change is ignored when the SDK level is unsupported") {
        ObservabilitySdkSupport.isSupported = false
        val pipeline = Pipeline(context, featureManager)
        pipeline.required = true
        pipeline.manager.initializeFromCachedConfig()

        pipeline.setConsent(ConfigModel::consentGiven.name, true)
        awaitIO()

        pipeline.shouldBeStopped()
    }

    fun wiredSender(configure: (Pipeline) -> Unit): Pair<Pipeline, ILogHttpSender> {
        val pipeline = Pipeline(context, featureManager)
        pipeline.manager.initializeFromCachedConfig()
        configure(pipeline)
        return pipeline to pipeline.sender
    }

    test("the manager's sender refuses while consent is required and not given") {
        val (_, sender) = wiredSender { it.required = true }

        sender.send(unreachableLogRequest()).statusCode shouldBe LOG_SEND_BLOCKED_BY_CONSENT
    }

    test("the manager's sender sends once consent is given, and when it was never required") {
        val (_, given) =
            wiredSender {
                it.required = true
                it.given = true
            }
        given.send(unreachableLogRequest()).statusCode shouldBe LOG_SEND_ATTEMPTED

        val (_, notRequired) = wiredSender {}
        notRequired.send(unreachableLogRequest()).statusCode shouldBe LOG_SEND_ATTEMPTED
    }

    test("the manager's sender falls back to the cached consent for values the app has not set") {
        writeCachedConsent(required = true)
        val (pipeline, sender) = wiredSender {}
        sender.send(unreachableLogRequest()).statusCode shouldBe LOG_SEND_BLOCKED_BY_CONSENT

        pipeline.given = true
        sender.send(unreachableLogRequest()).statusCode shouldBe LOG_SEND_ATTEMPTED
    }
})

private const val TELEMETRY_TIMEOUT_MS = 5_000L
private const val TELEMETRY_QUIET_MS = 200L
