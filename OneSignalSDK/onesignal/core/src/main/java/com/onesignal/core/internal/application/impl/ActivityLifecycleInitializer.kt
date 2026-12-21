package com.onesignal.core.internal.application.impl

import android.app.Application
import android.content.Context
import androidx.startup.Initializer
import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.core.internal.application.IApplicationService

/**
 * Attaches activity lifecycle observation at process start, before the host app initializes the SDK.
 * Does not init the SDK. Late initWithContext still sees the first activity's earlier callbacks.
 */
class ActivityLifecycleInitializer : Initializer<IApplicationService> {
    override fun create(context: Context): IApplicationService {
        OneSignalDispatchers.prewarm(context)
        val applicationService = ApplicationService.getInstance()
        (context.applicationContext as? Application)?.let { application ->
            applicationService.attachToApplication(application)
        }
        return applicationService
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
