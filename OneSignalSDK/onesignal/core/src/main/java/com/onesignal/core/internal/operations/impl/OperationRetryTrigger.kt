package com.onesignal.core.internal.operations.impl

import com.onesignal.core.internal.application.IApplicationLifecycleHandler
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.background.IBackgroundManager
import com.onesignal.core.internal.device.IConnectivityMonitor
import com.onesignal.core.internal.features.IFeatureManager
import com.onesignal.core.internal.startup.IStartableService
import com.onesignal.features.FeatureFlag
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ends retry backoff on foreground, and on coming back online while in the foreground.
 */
internal class OperationRetryTrigger(
    private val applicationService: IApplicationService,
    private val connectivityMonitor: IConnectivityMonitor,
    private val operationRepo: OperationRepo,
    private val featureManager: IFeatureManager,
    private val backgroundManager: IBackgroundManager,
) : IStartableService, IApplicationLifecycleHandler {
    private val monitoring = AtomicBoolean(false)

    override fun start() {
        operationRepo.bindIsInForeground { applicationService.isInForeground }
        operationRepo.bindHoldBackgroundHttp {
            featureManager.isEnabled(FeatureFlag.SDK_OPREPO_BACKGROUND_HOLD)
        }
        operationRepo.bindRequestBackgroundSchedule { backgroundManager.requestBackgroundSchedule() }
        applicationService.addApplicationLifecycleHandler(this)
    }

    override fun onFocus(firedOnSubscribe: Boolean) {
        if (monitoring.compareAndSet(false, true)) {
            connectivityMonitor.addOnlineHandler {
                if (applicationService.isInForeground) operationRepo.forceExecuteOperations()
            }
        }
        if (firedOnSubscribe) return
        operationRepo.forceExecuteOperations()
    }

    override fun onUnfocused() {}
}
