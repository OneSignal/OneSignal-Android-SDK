package com.onesignal.inAppMessages.internal.display.impl

import android.annotation.TargetApi
import android.app.Activity
import android.os.Build
import com.onesignal.common.threading.withMain
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.language.ILanguageContext
import com.onesignal.core.internal.time.ITime
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.inAppMessages.internal.InAppMessage
import com.onesignal.inAppMessages.internal.InAppMessageContent
import com.onesignal.inAppMessages.internal.backend.IInAppBackendService
import com.onesignal.inAppMessages.internal.common.InAppHelper
import com.onesignal.inAppMessages.internal.display.IInAppDisplayer
import com.onesignal.inAppMessages.internal.lifecycle.IInAppLifecycleService
import com.onesignal.inAppMessages.internal.prompt.IInAppMessagePromptFactory
import com.onesignal.session.internal.influence.IInfluenceManager
import kotlinx.coroutines.delay
import java.io.UnsupportedEncodingException
import java.util.concurrent.atomic.AtomicReference

// Manages WebView instances by pre-loading them, displaying them, and closing them when dismissed.
//   Includes a static map for pre-loading, showing, and dismissed so these events can't be duplicated.
// Flow for Displaying WebView
// 1. showHTMLString - Creates WebView and loads page.
// 2. Wait for JavaScriptInterface.postMessage to fire with "rendering_complete"
// 3. This calls showActivity which starts a new WebView
// 4. WebViewActivity will call WebViewManager.instanceFromIam(...) to get this instance and
//       add it's prepared WebView add add it to the Activity.
@TargetApi(Build.VERSION_CODES.KITKAT)
internal class InAppDisplayer(
    private val _applicationService: IApplicationService,
    private val _lifecycle: IInAppLifecycleService,
    private val _promptFactory: IInAppMessagePromptFactory,
    private val _backend: IInAppBackendService,
    private val _influenceManager: IInfluenceManager,
    private val _configModelStore: ConfigModelStore,
    private val _languageContext: ILanguageContext,
    private val _time: ITime,
) : IInAppDisplayer {
    /**
     * The currently displaying manager, if any. Atomic because dismissal clears it from a
     * background thread: readers must claim it with [AtomicReference.getAndSet] rather than
     * checking for null and dereferencing separately.
     */
    private val lastInstance = AtomicReference<WebViewManager?>(null)

    override suspend fun displayMessage(message: InAppMessage): Boolean? {
        var response =
            _backend.getIAMData(
                _configModelStore.model.appId,
                message.messageId,
                InAppHelper.variantIdForMessage(message, _languageContext),
            )

        // The HTML fetch can outlast a consent withdrawal, and a WebView loads the message's
        // assets through Chromium, where no consent check runs.
        val consentMissing = _configModelStore.model.isAwaitingConsent

        if (response.content != null && !consentMissing) {
            message.displayDuration = response.content!!.displayDuration!!
            _influenceManager.onInAppMessageDisplayed(message.messageId)
            return showMessageContent(message, response.content!!)
        } else {
            return if (response.shouldRetry || consentMissing) {
                // Retry displaying the same IAM
                // Using the queueMessageForDisplay method follows safety checks to prevent issues
                // like having 2 IAMs showing at once or duplicate IAMs in the queue
                null
            } else {
                false
            }
        }
    }

    override suspend fun displayPreviewMessage(previewUUID: String): Boolean {
        val message = InAppMessage(true, _time)
        val content = _backend.getIAMPreviewData(_configModelStore.model.appId, previewUUID)

        if (content == null || _configModelStore.model.isAwaitingConsent) {
            return false
        }
        message.displayDuration = content.displayDuration!!
        return showMessageContent(message, content)
    }

    /**
     * Creates a new WebView
     * Dismiss WebView if already showing one and the new one is a Preview
     *
     * @param message the message to show
     * @param content the html to display on the WebView
     */
    private suspend fun showMessageContent(
        message: InAppMessage,
        content: InAppMessageContent,
    ): Boolean {
        val currentActivity = _applicationService.current
        Logging.debug("InAppDisplayer.showMessageContent: in app message on currentActivity: $currentActivity")

        /* IMPORTANT
         * This is the starting route for grabbing the current Activity and passing it to InAppMessageView */
        if (currentActivity != null) {
            // Only a preview will be dismissed, this prevents normal messages from being
            // removed when a preview is sent into the app
            if (message.isPreview) {
                // Claim the instance in one step; a concurrent dismiss may have already cleared it.
                lastInstance.getAndSet(null)?.dismissAndAwaitNextMessage()
            }
            return initInAppMessage(currentActivity, message, content)
        }

        delay(IN_APP_MESSAGE_INIT_DELAY.toLong())
        return showMessageContent(message, content)
    }

    override fun dismissCurrentInAppMessage() {
        val instance = lastInstance.get()
        Logging.debug("WebViewManager IAM dismissAndAwaitNextMessage lastInstance: $instance")

        instance?.backgroundDismissAndAwaitNextMessage()
    }

    private suspend fun initInAppMessage(
        currentActivity: Activity,
        message: InAppMessage,
        content: InAppMessageContent,
    ): Boolean {
        try {
            val webViewManager = WebViewManager(message, currentActivity, content, _lifecycle, _applicationService, _promptFactory)
            // Clear lastInstance on every dismiss path so OSWebView cannot retain a destroyed Activity
            webViewManager.onDismissed = {
                lastInstance.compareAndSet(webViewManager, null)
            }
            lastInstance.set(webViewManager)

            // Encode after the inset script is appended. loadData only sees this string.
            val base64Str = webViewManager.encodedPage(content, currentActivity)

            // Web view must be created on the main thread.
            val setUp =
                withMain {
                    // Handles exception "MissingWebViewPackageException: Failed to load WebView provider: No WebView installed"
                    try {
                        webViewManager.setupWebView(currentActivity, base64Str, content.isFullBleed)
                    } catch (e: Exception) {
                        // Need to check error message to only catch MissingWebViewPackageException as it isn't public
                        if (e.message != null && e.message!!.contains("No WebView installed")) {
                            Logging.info("Error setting up WebView: ", e)
                        } else {
                            throw e
                        }
                    }
                }

            if (setUp == null) {
                // Never displayed, so it must not stay the target of dismissCurrentInAppMessage.
                lastInstance.compareAndSet(webViewManager, null)
                Logging.error("Could not set up the in app message web view, the main thread is unavailable")
                return false
            }
            return true
        } catch (e: UnsupportedEncodingException) {
            Logging.error("Catch on initInAppMessage: ", e)
            return true
        }
    }

    companion object {
        private const val IN_APP_MESSAGE_INIT_DELAY = 200
    }
}
