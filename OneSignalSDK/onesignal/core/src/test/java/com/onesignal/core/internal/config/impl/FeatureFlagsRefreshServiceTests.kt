package com.onesignal.core.internal.config.impl

import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.common.threading.runOnSerialIO
import com.onesignal.core.internal.application.IApplicationLifecycleHandler
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.backend.IFeatureFlagsBackendService
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.features.RemoteFeatureFlagsFetchOutcome
import com.onesignal.features.RemoteFeatureFlagsUnavailableReason
import com.onesignal.mocks.IOMockHelper
import com.onesignal.mocks.IOMockHelper.awaitIO
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify

/**
 * Regression coverage for the duplicate Turbine feature-flags fetch at SDK startup.
 *
 * Two startables fire at init:
 *  1. [FeatureFlagsRefreshService.start] -> [IApplicationService.addApplicationLifecycleHandler]
 *     synchronously delivers `onFocus(firedOnSubscribe = true)` while the app is foregrounded,
 *     which kicks off polling and issues fetch #1.
 *  2. [ConfigModelStoreListener.fetchParams] (Android params) finishes and calls
 *     `_configModelStore.replace(config, ModelChangeTags.HYDRATE)`, which fires `onModelReplaced`
 *     on every subscriber. The replaced model carries the **same** `appId`, but pre-fix the
 *     listener still triggered a second poll, producing fetch #2 a few hundred ms after #1.
 *
 * The fix tracks the appId currently being polled and treats a re-trigger for the same appId as
 * a no-op. Tests below assert both directions: same-appId hydrates are deduped, but a genuine
 * appId change still cancels and re-fetches.
 */
class FeatureFlagsRefreshServiceTests : FunSpec({
    listener(IOMockHelper)

    fun mockBackend(): Pair<IFeatureFlagsBackendService, () -> Int> {
        val backend = mockk<IFeatureFlagsBackendService>()
        var count = 0
        coEvery { backend.fetchRemoteFeatureFlags(any()) } answers {
            count++
            RemoteFeatureFlagsFetchOutcome.unavailable(
                reason = RemoteFeatureFlagsUnavailableReason.NON_SUCCESS_HTTP,
            )
        }
        return backend to { count }
    }

    /**
     * Builds an [IApplicationService] mock that mirrors production behavior at init:
     * - `addApplicationLifecycleHandler` synchronously fires `onFocus(true)` (matches
     *   [com.onesignal.core.internal.application.impl.ApplicationService.addApplicationLifecycleHandler]
     *   when `current != null`).
     * - `isInForeground` returns the supplied [foregroundSequence] in order; tests pick exactly
     *   the right pattern of `true`/`false` so that each polling loop runs one fetch then exits
     *   on the next iteration. Coupled with `refreshIntervalMs = 0L` this keeps tests
     *   deterministic without needing a virtual time scheduler.
     *
     * Per-trigger budget for [foregroundSequence]:
     * - Initial `start()` -> `onFocus(true)` -> polling loop: **2** values (`true`, `false`).
     * - `onModelReplaced` / `onModelUpdated` event handler condition: **1** value.
     * - Each polling loop kicked off by an event handler when not deduped: **2** values.
     */
    fun foregroundedAppService(vararg foregroundSequence: Boolean): IApplicationService {
        val app = mockk<IApplicationService>()
        val handlerSlot = slot<IApplicationLifecycleHandler>()
        every { app.addApplicationLifecycleHandler(capture(handlerSlot)) } answers {
            handlerSlot.captured.onFocus(true)
        }
        every { app.removeApplicationLifecycleHandler(any()) } just Runs
        every { app.isInForeground } returnsMany foregroundSequence.toList()
        return app
    }

    fun mockConfigStore(model: ConfigModel): ConfigModelStore {
        val store = mockk<ConfigModelStore>()
        every { store.model } returns model
        every { store.subscribe(any()) } just Runs
        every { store.unsubscribe(any()) } just Runs
        return store
    }

    test("HYDRATE replace with the same appId does not trigger a duplicate fetch") {
        val model = ConfigModel().apply { appId = "appId-1" }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        // start: [true, false] (loop iter1=true, iter2=false break) + onModelReplaced check: [true]
        val app = foregroundedAppService(true, false, true)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }

        // Mirrors `OneSignalImp.internalInit` -> `startupService.scheduleStart()`: synchronously
        // attaches the lifecycle handler, which fires `onFocus(true)` -> initial fetch.
        service.start()
        awaitIO()
        fetchCount() shouldBe 1

        // Mirrors `ConfigModelStoreListener.fetchParams` -> `replace(config, HYDRATE)` with the
        // same appId already on the live model. Pre-fix this fired a second Turbine GET.
        service.onModelReplaced(model, ModelChangeTags.HYDRATE)
        awaitIO()
        fetchCount() shouldBe 1
    }

    test("NORMAL replace with the same appId does not trigger a duplicate fetch") {
        val model = ConfigModel().apply { appId = "appId-1" }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        val app = foregroundedAppService(true, false, true)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()
        fetchCount() shouldBe 1

        service.onModelReplaced(model, ModelChangeTags.NORMAL)
        awaitIO()
        fetchCount() shouldBe 1
    }

    test("HYDRATE replace with a different appId cancels and re-fetches") {
        val model = ConfigModel().apply { appId = "appId-1" }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        // start: [true, false] + onModelReplaced check: [true] + new poll loop: [true, false].
        val app = foregroundedAppService(true, false, true, true, false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()
        fetchCount() shouldBe 1

        // Genuine appId change (e.g. re-init with a different App ID).
        model.appId = "appId-2"
        service.onModelReplaced(model, ModelChangeTags.HYDRATE)
        awaitIO()
        fetchCount() shouldBe 2

        coVerify(exactly = 1) { backend.fetchRemoteFeatureFlags("appId-1") }
        coVerify(exactly = 1) { backend.fetchRemoteFeatureFlags("appId-2") }
    }

    test("appId property update via onModelUpdated triggers a single re-fetch") {
        val model = ConfigModel().apply { appId = "appId-1" }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        // start: [true, false] + onModelUpdated check: [true] + new poll loop: [true, false].
        val app = foregroundedAppService(true, false, true, true, false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()
        fetchCount() shouldBe 1

        model.appId = "appId-2"
        service.onModelUpdated(
            com.onesignal.common.modeling.ModelChangedArgs(
                model = model,
                path = ConfigModel::appId.name,
                property = ConfigModel::appId.name,
                oldValue = "appId-1",
                newValue = "appId-2",
            ),
            ModelChangeTags.NORMAL,
        )
        awaitIO()
        fetchCount() shouldBe 2
    }

    test("unfocus then refocus restarts polling for the same appId") {
        val model = ConfigModel().apply { appId = "appId-1" }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        // start: [true, false] + onFocus restart loop: [true, false].
        val app = foregroundedAppService(true, false, true, false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()
        fetchCount() shouldBe 1

        // onUnfocused must clear the cached pollingAppId so a subsequent refocus is not deduped.
        service.onUnfocused()
        service.onFocus(firedOnSubscribe = false)
        awaitIO()
        fetchCount() shouldBe 2
    }

    // ===== Privacy consent (SDK-5831) =====
    // The poller fetches on focus and then every 8 minutes, through a GET the client
    // used to let through without consent. It has to stay quiet while consent is missing and pick
    // up again when consent arrives, without waiting for the next foreground.

    /** The event the config store delivers when the app sets a consent property. */
    fun consentChange(
        model: ConfigModel,
        property: String,
        oldValue: Boolean?,
        newValue: Boolean?,
    ) = com.onesignal.common.modeling.ModelChangedArgs(model, property, property, oldValue, newValue)

    test("focus does not start polling while consent is required and not given") {
        val model =
            ConfigModel().apply {
                appId = "appId-1"
                consentRequired = true
            }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        val app = foregroundedAppService(true, false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()

        fetchCount() shouldBe 0
    }

    test("a HYDRATE replace does not start polling while consent is required and not given") {
        val model =
            ConfigModel().apply {
                appId = "appId-1"
                consentRequired = true
            }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        // onModelReplaced check: [true]. A loop, if one started, would poll once on [true, false].
        val app = foregroundedAppService(true, true, false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.onModelReplaced(model, ModelChangeTags.HYDRATE)
        awaitIO()

        fetchCount() shouldBe 0
    }

    // The loop checks consent itself, so a withdrawal that lands between two polls is honored by
    // the very next one. Stopping must also forget the appId being polled. A loop that just
    // breaks leaves the dedupe key set, and the restart on grant is then discarded as a duplicate.
    test("the poll loop stops when consent goes missing, and a grant starts it again") {
        val model =
            ConfigModel().apply {
                appId = "appId-1"
                consentRequired = true
                consentGiven = true
            }
        val store = mockConfigStore(model)
        val backend = mockk<IFeatureFlagsBackendService>()
        var fetches = 0
        coEvery { backend.fetchRemoteFeatureFlags(any()) } answers {
            // Consent is withdrawn while the first poll is in flight.
            if (++fetches == 1) model.consentGiven = false
            RemoteFeatureFlagsFetchOutcome.unavailable(reason = RemoteFeatureFlagsUnavailableReason.NON_SUCCESS_HTTP)
        }
        // start: [true] first poll, [true] second pass sees consent missing and stops.
        // grant: [true] handler check + [true, false] one poll of the new loop.
        val app = foregroundedAppService(true, true, true, true, false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()
        fetches shouldBe 1

        model.consentGiven = true
        service.onModelUpdated(consentChange(model, ConfigModel::consentGiven.name, false, true), ModelChangeTags.NORMAL)
        awaitIO()

        fetches shouldBe 2
    }

    // A withdrawal is acted on when it happens, not at the next poll up to 8 minutes later, so a
    // grant that follows soon after finds no loop in the way and fetches right away.
    test("a withdrawal stops polling at once, and a grant starts it again") {
        val model =
            ConfigModel().apply {
                appId = "appId-1"
                consentRequired = true
                consentGiven = true
            }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        // start: [true, false] + withdrawal check: [true] + grant check: [true] + new loop: [true, false].
        val app = foregroundedAppService(true, false, true, true, true, false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()
        fetchCount() shouldBe 1

        model.consentGiven = false
        service.onModelUpdated(consentChange(model, ConfigModel::consentGiven.name, true, false), ModelChangeTags.NORMAL)
        awaitIO()
        fetchCount() shouldBe 1

        model.consentGiven = true
        service.onModelUpdated(consentChange(model, ConfigModel::consentGiven.name, false, true), ModelChangeTags.NORMAL)
        awaitIO()
        fetchCount() shouldBe 2
    }

    test("dropping the consent requirement starts polling") {
        val model =
            ConfigModel().apply {
                appId = "appId-1"
                consentRequired = true
            }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        // requirement dropped: [true] handler check + [true, false] one poll.
        val app = foregroundedAppService(true, true, false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()
        fetchCount() shouldBe 0

        model.consentRequired = false
        service.onModelUpdated(consentChange(model, ConfigModel::consentRequired.name, true, false), ModelChangeTags.NORMAL)
        awaitIO()

        fetchCount() shouldBe 1
    }

    // Polling is a foreground activity. Consent arriving in the background must not start it:
    // the next focus does.
    test("a grant while backgrounded does not start polling") {
        val model =
            ConfigModel().apply {
                appId = "appId-1"
                consentRequired = true
            }
        val store = mockConfigStore(model)
        val (backend, fetchCount) = mockBackend()
        val app = foregroundedAppService(false)

        val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
        service.start()
        awaitIO()

        model.consentGiven = true
        service.onModelUpdated(consentChange(model, ConfigModel::consentGiven.name, null, true), ModelChangeTags.NORMAL)
        awaitIO()

        fetchCount() shouldBe 0
    }

    test("onFocus / onUnfocused route through runOnSerialIO (SDK-4507)") {
        // SDK-4507: the lifecycle handlers run on the main thread via
        // ApplicationService.handleFocus -> applicationLifecycleNotifier.fire. The body of
        // restartForegroundPolling calls OneSignalDispatchers.launchOnIO, which on first cold
        // use pays the executor + dispatcher + scope construction cost on the calling thread.
        // The fix wraps both handlers in runOnSerialIO; this test pins
        // down the dispatch contract.
        //
        // Reset the cumulative call counter on ThreadUtilsKt (IOMockHelper installs the static
        // mock at spec-level, so calls from earlier tests in this spec would otherwise count
        // against our `verify(exactly = ...)` assertion). Unmock + remock is the cheapest way
        // to drop the recorded calls; we then re-install the inline-run answer IOMockHelper
        // provided so the wrapped block still executes and onFocus/onUnfocused keep their
        // side effects.
        unmockkStatic("com.onesignal.common.threading.ThreadUtilsKt")
        mockkStatic("com.onesignal.common.threading.ThreadUtilsKt")
        try {
            every { runOnSerialIO(any<() -> Unit>()) } answers {
                firstArg<() -> Unit>().invoke()
            }
            every { OneSignalDispatchers.launchOnIO(any<suspend () -> Unit>()) } returns mockk(relaxed = true)

            val model = ConfigModel().apply { appId = "appId-1" }
            val store = mockConfigStore(model)
            val (backend, _) = mockBackend()
            // start: [true, false] (loop iter1=true, iter2=false break) + onFocus restart loop: [true, false].
            val app = foregroundedAppService(true, false, true, false)

            val service = FeatureFlagsRefreshService(app, store, backend).apply { refreshIntervalMs = 0L }
            service.start()
            awaitIO()

            // start() fires onFocus(true) via the addApplicationLifecycleHandler mock, so we
            // already have 1 invocation from initial focus. Direct onFocus / onUnfocused calls
            // bump the counter to 3 total.
            service.onFocus(firedOnSubscribe = false)
            service.onUnfocused()

            verify(exactly = 3) { runOnSerialIO(any<() -> Unit>()) }
        } finally {
            // This test re-mocks ThreadUtilsKt and stubs OneSignalDispatchers.launchOnIO to a
            // no-op Job. Without restoring them, that no-op stub leaks past this spec (it is the
            // last test here) and breaks later specs that exercise the *real* dispatcher —
            // notably HttpClientTests, whose `launchOnIO {…}.join()` then `retVal!!` NPEs when the
            // block never runs. Tear the threading mocks down here so the next spec starts clean.
            unmockkObject(OneSignalDispatchers)
            unmockkStatic("com.onesignal.common.threading.ThreadUtilsKt")
        }
    }
})
