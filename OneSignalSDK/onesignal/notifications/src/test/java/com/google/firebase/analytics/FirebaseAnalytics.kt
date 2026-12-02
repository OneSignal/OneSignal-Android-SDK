package com.google.firebase.analytics

import android.content.Context
import android.os.Bundle
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Stand-in for the real Firebase Analytics class, which this module does not depend on.
 * FirebaseAnalyticsTracker finds the class by this exact name through reflection and calls
 * `getInstance(Context)` and `logEvent(String, Bundle)` on it, so a test can only observe what the
 * tracker records by putting a class with that name and those two methods on the test classpath.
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
        /** Every event logged since the last [reset], in order. */
        val events = CopyOnWriteArrayList<RecordedEvent>()

        /** How many times the tracker asked for the Firebase instance since the last [reset]. */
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
