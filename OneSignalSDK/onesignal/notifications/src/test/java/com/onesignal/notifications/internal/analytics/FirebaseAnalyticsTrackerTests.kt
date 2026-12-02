package com.onesignal.notifications.internal.analytics

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.FirebaseAnalytics.RecordedEvent
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.AndroidMockHelper
import com.onesignal.mocks.MockHelper
import com.onesignal.notifications.internal.analytics.impl.FirebaseAnalyticsTracker
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.robolectric.annotation.Config

/**
 * Covers SDK-5831. The tracker hands notification events to the app's Firebase Analytics, which uploads
 * them to Google. That is the SDK recording user activity, so it has to stop while privacy consent
 * is required and not given, the same as the SDK's own requests.
 *
 * The events land in the stand-in [FirebaseAnalytics] in this module's test sources, which the
 * tracker reaches the same way it reaches the real class, by name through reflection.
 */
@Config(
    packageName = "com.onesignal.example",
    sdk = [26],
)
@RobolectricTest
class FirebaseAnalyticsTrackerTests : FunSpec({
    beforeAny {
        Logging.logLevel = LogLevel.NONE
        FirebaseAnalytics.reset()
    }

    /** A tracker for an app with the Firebase Analytics integration turned on in the dashboard. */
    fun tracker(configure: (ConfigModel) -> Unit = {}): Pair<FirebaseAnalyticsTracker, ConfigModelStore> {
        // Resolves the Firebase class, as NotificationsModule does before it builds the tracker.
        FirebaseAnalyticsTracker.canTrack() shouldBe true
        val store =
            MockHelper.configModelStore {
                it.firebaseAnalytics = true
                configure(it)
            }
        return FirebaseAnalyticsTracker(AndroidMockHelper.applicationService(), store, MockHelper.time(1000)) to store
    }

    // The control for the tests below. With nothing in the way, all three events are recorded.
    test("received, influenced open and opened are recorded when consent is not required") {
        val (tracker, _) = tracker()

        tracker.trackReceivedEvent("notification-1", "campaign")
        tracker.trackInfluenceOpenEvent()
        tracker.trackOpenedEvent("notification-1", "campaign")

        FirebaseAnalytics.events shouldBe
            listOf(
                RecordedEvent("os_notification_received", "notification-1"),
                RecordedEvent("os_notification_influence_open", "notification-1"),
                RecordedEvent("os_notification_opened", "notification-1"),
            )
    }

    test("nothing is recorded while consent is required and not given") {
        val (tracker, _) = tracker { it.consentRequired = true }

        tracker.trackReceivedEvent("notification-1", "campaign")
        tracker.trackInfluenceOpenEvent()
        tracker.trackOpenedEvent("notification-1", "campaign")

        FirebaseAnalytics.events shouldBe emptyList()
        // Not even the Firebase instance is asked for.
        FirebaseAnalytics.instanceRequests shouldBe 0
    }

    test("recording stops when consent is withdrawn") {
        val (tracker, store) =
            tracker {
                it.consentRequired = true
                it.consentGiven = true
            }
        tracker.trackOpenedEvent("notification-1", "campaign")

        store.model.consentGiven = false
        tracker.trackReceivedEvent("notification-2", "campaign")
        tracker.trackOpenedEvent("notification-2", "campaign")

        FirebaseAnalytics.events shouldBe listOf(RecordedEvent("os_notification_opened", "notification-1"))
    }

    // A notification that arrived without consent leaves nothing behind for later. Once consent is
    // given, new events are recorded, but the earlier notification is not attributed after the fact.
    test("recording resumes once consent is given, without the notifications received before it") {
        val (tracker, store) = tracker { it.consentRequired = true }
        tracker.trackReceivedEvent("notification-1", "campaign")

        store.model.consentGiven = true
        tracker.trackInfluenceOpenEvent()
        tracker.trackOpenedEvent("notification-2", "campaign")

        FirebaseAnalytics.events shouldBe listOf(RecordedEvent("os_notification_opened", "notification-2"))
    }

    // The dashboard switch still decides on its own. Consent does not turn the integration on.
    test("nothing is recorded when the Firebase Analytics integration is off, whatever the consent") {
        val (tracker, _) =
            tracker {
                it.firebaseAnalytics = false
                it.consentRequired = true
                it.consentGiven = true
            }

        tracker.trackReceivedEvent("notification-1", "campaign")
        tracker.trackOpenedEvent("notification-1", "campaign")

        FirebaseAnalytics.events shouldBe emptyList()
    }
})
