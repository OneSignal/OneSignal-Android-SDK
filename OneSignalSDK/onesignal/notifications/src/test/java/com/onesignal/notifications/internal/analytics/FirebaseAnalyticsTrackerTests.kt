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

    fun tracker(configure: (ConfigModel) -> Unit = {}): Pair<FirebaseAnalyticsTracker, ConfigModelStore> {
        // Populates FirebaseAnalyticsTracker's static class reference, as NotificationsModule does.
        FirebaseAnalyticsTracker.canTrack() shouldBe true
        val store =
            MockHelper.configModelStore {
                it.firebaseAnalytics = true
                configure(it)
            }
        return FirebaseAnalyticsTracker(AndroidMockHelper.applicationService(), store, MockHelper.time(1000)) to store
    }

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

    test("recording resumes once consent is given, without the notifications received before it") {
        val (tracker, store) = tracker { it.consentRequired = true }
        tracker.trackReceivedEvent("notification-1", "campaign")

        store.model.consentGiven = true
        tracker.trackInfluenceOpenEvent()
        tracker.trackOpenedEvent("notification-2", "campaign")

        FirebaseAnalytics.events shouldBe listOf(RecordedEvent("os_notification_opened", "notification-2"))
    }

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
