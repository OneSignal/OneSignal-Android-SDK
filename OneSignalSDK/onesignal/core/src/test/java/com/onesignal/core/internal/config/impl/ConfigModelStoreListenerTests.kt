package com.onesignal.core.internal.config.impl

import com.onesignal.common.exceptions.BackendException
import com.onesignal.common.modeling.ISingletonModelStoreChangeHandler
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.modeling.ModelChangedArgs
import com.onesignal.core.internal.backend.FCMParamsObject
import com.onesignal.core.internal.backend.IParamsBackendService
import com.onesignal.core.internal.backend.InfluenceParamsObject
import com.onesignal.core.internal.backend.ParamsObject
import com.onesignal.core.internal.backend.RemoteLoggingParamsObject
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.debug.LogLevel
import com.onesignal.mocks.IOMockHelper
import com.onesignal.mocks.IOMockHelper.awaitIO
import com.onesignal.mocks.MockPreferencesService
import com.onesignal.user.internal.subscriptions.ISubscriptionManager
import com.onesignal.user.internal.subscriptions.SubscriptionList
import com.onesignal.user.subscriptions.IPushSubscription
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

/**
 * Regression coverage for the snapshot/replace race in [ConfigModelStoreListener.fetchParams]:
 * concurrent in-place writes to sdkRemoteFeatureFlags{,Metadata} from
 * [FeatureFlagsRefreshService] must survive replace().
 */
class ConfigModelStoreListenerTests : FunSpec({
    listener(IOMockHelper)

    suspend fun runFetchWith(
        store: ConfigModelStore,
        remoteLoggingParams: RemoteLoggingParamsObject = RemoteLoggingParamsObject(),
        sessionHeartbeatInterval: Long? = null,
    ) {
        val params = mockk<ParamsObject>(relaxed = true)
        every { params.remoteLoggingParams } returns remoteLoggingParams
        every { params.sessionHeartbeatInterval } returns sessionHeartbeatInterval

        val paramsBackend = mockk<IParamsBackendService>()
        coEvery { paramsBackend.fetchParams(any(), any()) } returns params

        val pushSub = mockk<IPushSubscription>(relaxed = true)
        val subscriptionManager = mockk<ISubscriptionManager>()
        every { subscriptionManager.subscriptions } returns SubscriptionList(emptyList(), pushSub)

        ConfigModelStoreListener(store, paramsBackend, subscriptionManager).start()
        awaitIO()
    }

    // Every other field here is "absent means unchanged". Remote logging is not: the backend
    // withdraws it by dropping log_level, so a level kept from the session before would outlive
    // the revocation in the cache the next cold start reads.

    test("a fetch that omits the log level clears the cached level rather than keeping it") {
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"
        store.model.remoteLoggingParams.logLevel = LogLevel.ERROR
        store.model.remoteLoggingParams.isEnabled = true

        runFetchWith(store, RemoteLoggingParamsObject(logLevel = null))

        store.model.remoteLoggingParams.logLevel shouldBe null
        store.model.remoteLoggingParams.isEnabled shouldBe false
    }

    test("a fetch that sends a heartbeat interval applies it") {
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"

        runFetchWith(store, sessionHeartbeatInterval = 60_000L)

        store.model.sessionHeartbeatInterval shouldBe 60_000L
    }

    test("a fetch that omits the heartbeat interval resets the cached interval to the default") {
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"
        store.model.sessionHeartbeatInterval = 60_000L

        runFetchWith(store, sessionHeartbeatInterval = null)

        store.model.sessionHeartbeatInterval shouldBe ConfigModel.DEFAULT_SESSION_HEARTBEAT_INTERVAL_MS
    }

    test("a fetch that sends a log level applies it") {
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"

        runFetchWith(store, RemoteLoggingParamsObject(logLevel = LogLevel.WARN))

        store.model.remoteLoggingParams.logLevel shouldBe LogLevel.WARN
        store.model.remoteLoggingParams.isEnabled shouldBe true
    }

    // The cold-start resolver reads a cached NONE as off, so hydration has to cache it as off too.
    test("a fetch that sends NONE caches remote logging as disabled") {
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"
        store.model.remoteLoggingParams.logLevel = LogLevel.ERROR
        store.model.remoteLoggingParams.isEnabled = true

        runFetchWith(store, RemoteLoggingParamsObject(logLevel = LogLevel.NONE))

        store.model.remoteLoggingParams.logLevel shouldBe LogLevel.NONE
        store.model.remoteLoggingParams.isEnabled shouldBe false
    }

    test("fetchParams does not clobber sdkRemoteFeatureFlags written between snapshot and replace") {
        // Real store so replace() goes through Model.initializeFromModel (data.clear()+putAll()).
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"
        store.model.sdkRemoteFeatureFlags = emptyList()
        store.model.sdkRemoteFeatureFlagMetadata = null

        // Race trigger: locationShared is read between snapshot and replace, so its getter
        // side-effect lands inside the window. Returning null short-circuits the let { }
        // body; only the side-effect matters.
        val params = mockk<ParamsObject>(relaxed = true)
        every { params.locationShared } answers {
            store.model.sdkRemoteFeatureFlags = listOf("sdk_background_threading")
            store.model.sdkRemoteFeatureFlagMetadata = """{"sdk_background_threading":{"x":1}}"""
            null
        }

        val paramsBackend = mockk<IParamsBackendService>()
        coEvery { paramsBackend.fetchParams(any(), any()) } returns params

        val pushSub = mockk<IPushSubscription>(relaxed = true)
        val subscriptionManager = mockk<ISubscriptionManager>()
        every { subscriptionManager.subscriptions } returns SubscriptionList(emptyList(), pushSub)

        val listener = ConfigModelStoreListener(store, paramsBackend, subscriptionManager)
        listener.start()
        awaitIO()

        // Without the fix, the stale snapshot wins and these are [] / null.
        store.model.sdkRemoteFeatureFlags shouldBe listOf("sdk_background_threading")
        store.model.sdkRemoteFeatureFlagMetadata shouldBe """{"sdk_background_threading":{"x":1}}"""
    }

    test("fetchParams preserves sdkRemoteFeatureFlags already on the live model when no in-flight write occurs") {
        // Smoke: no race -> existing values round-trip through snapshot + replace.
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"
        store.model.sdkRemoteFeatureFlags = listOf("sdk_background_threading")
        store.model.sdkRemoteFeatureFlagMetadata = """{"sdk_background_threading":{"x":1}}"""

        val params = mockk<ParamsObject>(relaxed = true)
        val paramsBackend = mockk<IParamsBackendService>()
        coEvery { paramsBackend.fetchParams(any(), any()) } returns params

        val pushSub = mockk<IPushSubscription>(relaxed = true)
        val subscriptionManager = mockk<ISubscriptionManager>()
        every { subscriptionManager.subscriptions } returns SubscriptionList(emptyList(), pushSub)

        val listener = ConfigModelStoreListener(store, paramsBackend, subscriptionManager)
        listener.start()
        awaitIO()

        store.model.sdkRemoteFeatureFlags shouldBe listOf("sdk_background_threading")
        store.model.sdkRemoteFeatureFlagMetadata shouldBe """{"sdk_background_threading":{"x":1}}"""
    }

    // Runs one fetch on a real store. [duringWindow] runs between the snapshot and replace(), the
    // same way the feature flag test above lands its write there.
    suspend fun hydrateWithWriteInWindow(
        store: ConfigModelStore,
        remoteConsentRequired: Boolean? = null,
        duringWindow: () -> Unit,
    ) {
        val params = mockk<ParamsObject>(relaxed = true)
        // A relaxed mock answers false here, which would overwrite consentRequired.
        every { params.requiresUserPrivacyConsent } returns remoteConsentRequired
        every { params.locationShared } answers {
            duringWindow()
            null
        }

        val paramsBackend = mockk<IParamsBackendService>()
        coEvery { paramsBackend.fetchParams(any(), any()) } returns params

        val pushSub = mockk<IPushSubscription>(relaxed = true)
        val subscriptionManager = mockk<ISubscriptionManager>()
        every { subscriptionManager.subscriptions } returns SubscriptionList(emptyList(), pushSub)

        ConfigModelStoreListener(store, paramsBackend, subscriptionManager).start()
        awaitIO()
    }

    // The same window as the feature flag tests above, for the consent values an app can set from
    // any thread. The stale snapshot used to win, so a withdrawal came back as granted, with no
    // change event, and was persisted that way.
    test("fetchParams does not clobber a consent withdrawal written between snapshot and replace") {
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"
        store.model.consentRequired = true
        store.model.consentGiven = true

        hydrateWithWriteInWindow(store) { store.model.consentGiven = false }

        store.model.consentGiven shouldBe false
        store.model.isAwaitingConsent shouldBe true
        // The response is dropped. Applying it would mark the config as fetched and start
        // push token registration while consent is missing.
        store.model.isInitializedWithRemote shouldBe false
    }

    // The snapshot had no requirement, so the replace used to drop the one set during the window.
    // Consent is given here, so the response is still applied and has to keep the new value.
    test("fetchParams does not clobber a consent requirement written between snapshot and replace") {
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"
        store.model.consentGiven = true

        hydrateWithWriteInWindow(store) { store.model.consentRequired = true }

        store.model.consentRequired shouldBe true
        store.model.isInitializedWithRemote shouldBe true
    }

    // The backend does not send requires_user_privacy_consent today. If it ever does, it still
    // overrides the app's value, as it did before the live re-read.
    test("a remote consent requirement still overrides the live value") {
        val store = ConfigModelStore(MockPreferencesService())
        store.model.appId = "test-app-id"
        store.model.consentRequired = false

        hydrateWithWriteInWindow(store, remoteConsentRequired = true) {}

        store.model.consentRequired shouldBe true
    }

    test("no params are fetched at start while consent is required and not given") {
        val harness = ConsentHarness { it.consentRequired = true }

        harness.listener.start()
        awaitIO()

        harness.fetches shouldBe 0
        harness.store.model.isInitializedWithRemote shouldBe false
    }

    test("params are fetched once when consent is given") {
        val harness = ConsentHarness { it.consentRequired = true }
        harness.listener.start()
        awaitIO()
        harness.fetches shouldBe 0

        harness.store.model.consentGiven = true
        awaitIO()

        harness.fetches shouldBe 1
        harness.store.model.isInitializedWithRemote shouldBe true
        harness.store.model.consentRequired shouldBe true
        harness.store.model.consentGiven shouldBe true
    }

    test("params are fetched once when the consent requirement is dropped") {
        val harness = ConsentHarness { it.consentRequired = true }
        harness.listener.start()
        awaitIO()
        harness.fetches shouldBe 0

        harness.store.model.consentRequired = false
        awaitIO()

        harness.fetches shouldBe 1
        harness.store.model.isInitializedWithRemote shouldBe true
    }

    test("consent changes that do not end a wait fetch nothing more") {
        val harness = ConsentHarness()
        harness.listener.start()
        awaitIO()
        harness.fetches shouldBe 1

        harness.store.model.consentGiven = true
        awaitIO()
        harness.store.model.consentRequired = true
        awaitIO()
        harness.store.model.consentGiven = false
        awaitIO()

        harness.fetches shouldBe 1
    }

    test("a withdrawal followed by a new grant fetches again") {
        val harness = ConsentHarness {
            it.consentRequired = true
            it.consentGiven = true
        }
        harness.listener.start()
        awaitIO()
        harness.fetches shouldBe 1

        harness.store.model.consentGiven = false
        awaitIO()
        harness.fetches shouldBe 1

        harness.store.model.consentGiven = true
        awaitIO()
        harness.fetches shouldBe 2
    }

    test("the retry loop stops when consent goes missing during the backoff") {
        val harness = ConsentHarness {
            it.consentRequired = true
            it.consentGiven = true
        }
        harness.failures = 1
        harness.listener.retryDelay = { harness.store.model.consentGiven = false }

        harness.listener.start()
        awaitIO()

        harness.fetches shouldBe 1
        harness.store.model.isInitializedWithRemote shouldBe false
    }

    // The loop checked consent only before each attempt, so a response already on the wire was
    // applied after a withdrawal. That hydrate marks the config as fetched, which lets a fresh
    // FCM install register for a push token with consent missing.
    test("a response that arrives after consent was withdrawn is not applied") {
        val harness = ConsentHarness {
            it.consentRequired = true
            it.consentGiven = true
        }
        harness.onFetch = { harness.store.model.consentGiven = false }

        harness.listener.start()
        awaitIO()

        harness.fetches shouldBe 1
        harness.hydrates shouldBe 0
        harness.store.model.isInitializedWithRemote shouldBe false
    }

    // A withdrawal and a new grant during the request start a second fetch. The first response
    // is now stale and used to be applied as well, in whichever order the two arrived.
    test("a response from a superseded fetch is not applied") {
        val harness = ConsentHarness {
            it.consentRequired = true
            it.consentGiven = true
        }
        harness.onFetch = {
            if (harness.fetches == 1) {
                harness.store.model.consentGiven = false
                harness.store.model.consentGiven = true
            }
        }

        harness.listener.start()
        awaitIO()

        harness.fetches shouldBe 2
        harness.hydrates shouldBe 1
        harness.store.model.isInitializedWithRemote shouldBe true
    }

    test("a grant during the backoff replaces the waiting retry loop instead of adding a second one") {
        val harness = ConsentHarness {
            it.consentRequired = true
            it.consentGiven = true
        }
        harness.failures = 1
        harness.listener.retryDelay = {
            harness.store.model.consentGiven = false
            harness.store.model.consentGiven = true
        }

        harness.listener.start()
        awaitIO()

        harness.fetches shouldBe 2
        harness.store.model.isInitializedWithRemote shouldBe true
    }
})

private class ConsentHarness(
    configure: (ConfigModel) -> Unit = {},
) {
    val store =
        ConfigModelStore(MockPreferencesService()).also {
            it.model.appId = "test-app-id"
            configure(it.model)
        }

    var fetches = 0
    var failures = 0
    var hydrates = 0

    // Runs while a request is in flight, after it is counted.
    var onFetch: () -> Unit = {}

    init {
        store.subscribe(
            object : ISingletonModelStoreChangeHandler<ConfigModel> {
                override fun onModelReplaced(
                    model: ConfigModel,
                    tag: String,
                ) {
                    if (tag == ModelChangeTags.HYDRATE) hydrates++
                }

                override fun onModelUpdated(
                    args: ModelChangedArgs,
                    tag: String,
                ) {
                }
            },
        )
    }

    // Use a real ParamsObject because a relaxed mock returns false for
    // requiresUserPrivacyConsent and overwrites consentRequired.
    private val paramsBackend =
        mockk<IParamsBackendService>().also {
            coEvery { it.fetchParams(any(), any()) } answers {
                fetches++
                onFetch()
                if (failures-- > 0) throw BackendException(0)
                ParamsObject(
                    influenceParams = InfluenceParamsObject(),
                    fcmParams = FCMParamsObject(),
                    remoteLoggingParams = RemoteLoggingParamsObject(),
                )
            }
        }

    private val subscriptionManager =
        mockk<ISubscriptionManager>().also {
            every { it.subscriptions } returns SubscriptionList(emptyList(), mockk<IPushSubscription>(relaxed = true))
        }

    val listener = ConfigModelStoreListener(store, paramsBackend, subscriptionManager)
}
