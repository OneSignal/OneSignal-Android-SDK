package com.onesignal.core.internal.config.impl

import com.onesignal.common.exceptions.BackendException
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
        remoteLoggingParams: RemoteLoggingParamsObject,
    ) {
        val params = mockk<ParamsObject>(relaxed = true)
        every { params.remoteLoggingParams } returns remoteLoggingParams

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

    // ===== Privacy consent (SDK-5831) =====
    // The params GET is the first request of every launch, and it used to go out before
    // consent because the client exempted GETs. The listener must not ask while consent is missing,
    // and since nothing else re-drives it, it has to ask once consent arrives. Without that fetch a
    // fresh install never hydrates in that process, so it gets no user and no push token.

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
        // The hydrate keeps the consent the app set, since the backend sends neither value.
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

    // The fetch on a consent change is only for the change that ends the wait. An app that never
    // requires consent, or one that is withdrawing it, must not pay for an extra params request.
    test("consent changes that do not end a wait fetch nothing more") {
        val harness = ConsentHarness()
        harness.listener.start()
        awaitIO()
        harness.fetches shouldBe 1

        // Not required, so there was no wait to end.
        harness.store.model.consentGiven = true
        awaitIO()
        // Given already, so turning the requirement on starts no wait either.
        harness.store.model.consentRequired = true
        awaitIO()
        // A withdrawal starts a wait.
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

    // A failed fetch retries every 30 to 90 seconds with no end. Left alone, the loop would keep
    // asking after a withdrawal and be refused by the client each time.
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

    // The loop above only notices consent after its backoff. If the user withdraws and grants again
    // inside one backoff, the grant starts a fetch of its own, and the old loop must stand down
    // instead of carrying on beside it. Each such cycle would otherwise add one more retry loop.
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

        // One failed request, then the grant's own. A loop left running beside it would make a third.
        harness.fetches shouldBe 2
        harness.store.model.isInitializedWithRemote shouldBe true
    }
})

/**
 * A listener over a real store, so consent set on the model reaches it the way it does in the SDK:
 * through the model's own change notification, not a hand-built event.
 */
private class ConsentHarness(
    configure: (ConfigModel) -> Unit = {},
) {
    val store =
        ConfigModelStore(MockPreferencesService()).also {
            it.model.appId = "test-app-id"
            configure(it.model)
        }

    /** Requests that reached the backend. */
    var fetches = 0

    /** How many of the next requests fail the way a refused or dropped connection does. */
    var failures = 0

    // A real ParamsObject, not a relaxed mock. A relaxed mock answers `false` for the consent
    // override the backend never sends, which would overwrite the requirement under test.
    private val paramsBackend =
        mockk<IParamsBackendService>().also {
            coEvery { it.fetchParams(any(), any()) } answers {
                fetches++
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
