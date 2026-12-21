package com.onesignal.inAppMessages.internal

import com.onesignal.core.internal.minification.KeepStub
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.inAppMessages.IInAppMessageClickListener
import com.onesignal.inAppMessages.IInAppMessageLifecycleListener
import com.onesignal.inAppMessages.IInAppMessagesManager

/**
 * The [IInAppMessagesManager] used when the in-app messages module is not included.
 * Calls do nothing instead of throwing, matching the iOS stub. [paused] reports `true`
 * because no in-app message can show without the module. Listener calls stay silent
 * because wrapper SDKs register listeners on every launch.
 */
@KeepStub
internal class MisconfiguredIAMManager : IInAppMessagesManager {
    override var paused: Boolean
        get() {
            warn()
            return true
        }
        set(value) = warn()

    override fun addTrigger(
        key: String,
        value: String,
    ) = warn()

    override fun addTriggers(triggers: Map<String, String>) = warn()

    override fun removeTrigger(key: String) = warn()

    override fun removeTriggers(keys: Collection<String>) = warn()

    override fun clearTriggers() = warn()

    override fun addLifecycleListener(listener: IInAppMessageLifecycleListener) = Unit

    override fun removeLifecycleListener(listener: IInAppMessageLifecycleListener) = Unit

    override fun addClickListener(listener: IInAppMessageClickListener) = Unit

    override fun removeClickListener(listener: IInAppMessageClickListener) = Unit

    private fun warn() =
        Logging.warn(
            "Must include gradle module com.onesignal:in-app-messages in order to use in-app messages. This call is ignored.",
        )
}
