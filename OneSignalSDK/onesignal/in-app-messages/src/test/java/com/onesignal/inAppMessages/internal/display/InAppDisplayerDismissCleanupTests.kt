package com.onesignal.inAppMessages.internal.display

import android.app.Activity
import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.common.threading.withMain
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.inAppMessages.internal.InAppMessage
import com.onesignal.inAppMessages.internal.InAppMessageContent
import com.onesignal.inAppMessages.internal.backend.GetIAMDataResponse
import com.onesignal.inAppMessages.internal.backend.IInAppBackendService
import com.onesignal.inAppMessages.internal.display.impl.InAppDisplayer
import com.onesignal.inAppMessages.internal.display.impl.WebViewManager
import com.onesignal.inAppMessages.internal.lifecycle.IInAppLifecycleService
import com.onesignal.inAppMessages.internal.prompt.IInAppMessagePromptFactory
import com.onesignal.mocks.MockHelper
import com.onesignal.session.internal.influence.IInfluenceManager
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
@Config(
    packageName = "com.onesignal.example",
    sdk = [34],
)
@RobolectricTest
class InAppDisplayerDismissCleanupTests : FunSpec({
    beforeAny {
        Logging.logLevel = LogLevel.NONE
        // Create after Robolectric has initialized Looper.
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    afterAny {
        Dispatchers.resetMain()
    }

    test("dismissCurrentInAppMessage clears lastInstance via onDismissed callback") {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val applicationService = mockApplicationService(activity)
        val lifecycle = mockk<IInAppLifecycleService>(relaxed = true)
        val displayer = createDisplayer(applicationService, lifecycle, mockBackend())

        val message = InAppMessage("test-iam", MockHelper.time(1))

        runBlocking {
            displayer.displayMessage(message) shouldBe true

            getLastInstance(displayer).shouldNotBeNull()

            // Early dismiss before rendering_complete: messageView is still null.
            displayer.dismissCurrentInAppMessage()

            // backgroundDismissAndAwaitNextMessage is async on Default; wait briefly.
            var attempts = 0
            while (getLastInstance(displayer) != null && attempts < 50) {
                delay(20)
                attempts++
            }
        }

        getLastInstance(displayer).shouldBeNull()
        verify(atLeast = 1) { lifecycle.messageWasDismissed(message) }
    }

    test("a web view that never reached the main thread does not stay the dismiss target") {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val applicationService = mockApplicationService(activity)
        val displayer = createDisplayer(applicationService, mockk(relaxed = true), mockBackend())
        val threadUtilsPath = "com.onesignal.common.threading.ThreadUtilsKt"
        mockkStatic(threadUtilsPath)
        try {
            coEvery { withMain(any<suspend CoroutineScope.() -> Unit>()) } returns null

            runBlocking {
                displayer.displayMessage(InAppMessage("test-iam", MockHelper.time(1))) shouldBe false
            }

            // Nothing was displayed, so dismissCurrentInAppMessage must not find an instance.
            getLastInstance(displayer).shouldBeNull()
        } finally {
            unmockkStatic(threadUtilsPath)
        }
    }

    test("preview dismisses the displaying message and takes over lastInstance") {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val applicationService = mockApplicationService(activity)
        val lifecycle = mockk<IInAppLifecycleService>(relaxed = true)
        val backend = mockBackend()
        val displayer = createDisplayer(applicationService, lifecycle, backend)
        val message = InAppMessage("test-iam", MockHelper.time(1))

        runBlocking {
            displayer.displayMessage(message) shouldBe true
            val displayingInstance = getLastInstance(displayer)
            displayingInstance.shouldNotBeNull()

            displayer.displayPreviewMessage("preview-uuid") shouldBe true

            val previewInstance = getLastInstance(displayer)
            previewInstance.shouldNotBeNull()
            (previewInstance === displayingInstance) shouldBe false
        }

        verify(exactly = 1) { lifecycle.messageWasDismissed(message) }
    }

    test("a message that is not full bleed still gets the safe area script") {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val content =
            InAppMessageContent(
                JSONObject()
                    .put("html", "<html><body>page</body></html>")
                    .put("display_duration", 0),
            )
        val backend = mockk<IInAppBackendService>()
        coEvery { backend.getIAMData(any(), any(), any()) } returns GetIAMDataResponse(content, false)
        val displayer = createDisplayer(mockApplicationService(activity), mockk(relaxed = true), backend)

        runBlocking {
            displayer.displayMessage(InAppMessage("test-iam", MockHelper.time(1))) shouldBe true
        }

        content.isFullBleed shouldBe false
        content.contentHtml.shouldNotBeNull().contains("setSafeAreaInsets") shouldBe true
    }

    test("preview still displays when the previous instance was already cleared by dismissal") {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val applicationService = mockApplicationService(activity)
        val lifecycle = mockk<IInAppLifecycleService>(relaxed = true)
        val backend = mockBackend()
        val displayer = createDisplayer(applicationService, lifecycle, backend)

        runBlocking {
            displayer.displayMessage(InAppMessage("test-iam", MockHelper.time(1))) shouldBe true

            displayer.dismissCurrentInAppMessage()
            var attempts = 0
            while (getLastInstance(displayer) != null && attempts < 50) {
                delay(20)
                attempts++
            }
            getLastInstance(displayer).shouldBeNull()

            // The preview path must tolerate lastInstance already being null.
            displayer.displayPreviewMessage("preview-uuid") shouldBe true
            getLastInstance(displayer).shouldNotBeNull()
        }
    }

    // The HTML GET passes HttpClient's consent check when it starts, and the response can arrive
    // after a withdrawal. A WebView opened then loads the message's assets through Chromium,
    // which no consent check in the SDK sees.
    test("a message whose HTML arrives after consent was withdrawn is queued again, not displayed") {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val store =
            MockHelper.configModelStore {
                it.consentRequired = true
                it.consentGiven = true
            }
        val backend = mockBackend()
        val fetched = GetIAMDataResponse(htmlContent(), false)
        coEvery { backend.getIAMData(any(), any(), any()) } answers {
            store.model.consentGiven = false
            fetched
        }
        val influenceManager = mockk<IInfluenceManager>(relaxed = true)
        val displayer = createDisplayer(mockApplicationService(activity), mockk(relaxed = true), backend, store, influenceManager)

        runBlocking {
            // null makes the manager queue the message again, where its consent check parks it.
            // false would mark it dismissed until the process restarts.
            displayer.displayMessage(InAppMessage("test-iam", MockHelper.time(1))) shouldBe null
        }

        getLastInstance(displayer).shouldBeNull()
        verify(exactly = 0) { influenceManager.onInAppMessageDisplayed(any()) }
    }

    test("a preview whose HTML arrives after consent was withdrawn is not displayed") {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val store =
            MockHelper.configModelStore {
                it.consentRequired = true
                it.consentGiven = true
            }
        val backend = mockBackend()
        val fetched = htmlContent()
        coEvery { backend.getIAMPreviewData(any(), any()) } answers {
            store.model.consentGiven = false
            fetched
        }
        val displayer = createDisplayer(mockApplicationService(activity), mockk(relaxed = true), backend, store)

        runBlocking {
            displayer.displayPreviewMessage("preview-uuid") shouldBe false
        }

        getLastInstance(displayer).shouldBeNull()
    }
})

private fun mockApplicationService(activity: Activity): IApplicationService {
    val applicationService = mockk<IApplicationService>(relaxed = true)
    every { applicationService.current } returns activity
    coEvery { applicationService.waitUntilActivityReady() } returns true
    every { applicationService.addActivityLifecycleHandler(any()) } just runs
    every { applicationService.removeActivityLifecycleHandler(any()) } just runs
    return applicationService
}

private fun htmlContent(): InAppMessageContent =
    InAppMessageContent(
        JSONObject()
            .put("html", "<html></html>")
            .put("display_duration", 0),
    )

private fun mockBackend(): IInAppBackendService {
    val backend = mockk<IInAppBackendService>()
    val content = htmlContent()
    coEvery { backend.getIAMData(any(), any(), any()) } returns GetIAMDataResponse(content, false)
    coEvery { backend.getIAMPreviewData(any(), any()) } returns content
    return backend
}

private fun createDisplayer(
    applicationService: IApplicationService,
    lifecycle: IInAppLifecycleService,
    backend: IInAppBackendService,
    configModelStore: ConfigModelStore = MockHelper.configModelStore(),
    influenceManager: IInfluenceManager = mockk(relaxed = true),
): InAppDisplayer =
    InAppDisplayer(
        applicationService,
        lifecycle,
        mockk<IInAppMessagePromptFactory>(relaxed = true),
        backend,
        influenceManager,
        configModelStore,
        MockHelper.languageContext(),
        MockHelper.time(1),
    )

private fun getLastInstance(displayer: InAppDisplayer): WebViewManager? {
    val field = InAppDisplayer::class.java.getDeclaredField("lastInstance")
    field.isAccessible = true

    @Suppress("UNCHECKED_CAST")
    val reference = field.get(displayer) as AtomicReference<WebViewManager?>
    return reference.get()
}
