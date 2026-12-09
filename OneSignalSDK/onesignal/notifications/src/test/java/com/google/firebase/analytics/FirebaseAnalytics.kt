package com.google.firebase.analytics

import android.content.Context
import android.os.Bundle
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Test double for Firebase Analytics, which this module does not depend on.
 * FirebaseAnalyticsTracker looks up this exact class name by reflection and invokes
 * `getInstance(Context)` and `logEvent(String, Bundle)`.
 */
class FirebaseAnalytics private constructor() {
    fun logEvent(
        name: String,
        params: Bundle?,
    ) {
        events += RecordedEvent(name, params?.getString("notification_id"))
    }

    data class RecordedEvent(
        val name: String,
        val notificationId: String?,
    )

    companion object {
        val events = CopyOnWriteArrayList<RecordedEvent>()

        @Volatile
        var instanceRequests = 0
            private set

        @JvmStatic
        fun getInstance(context: Context): FirebaseAnalytics {
            instanceRequests++
            return FirebaseAnalytics()
        }

        fun reset() {
            events.clear()
            instanceRequests = 0
        }
    }
}
