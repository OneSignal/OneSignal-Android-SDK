package com.onesignal.internal

import com.onesignal.IOneSignal
import com.onesignal.debug.IDebugManager
import com.onesignal.debug.internal.DebugManager
import com.onesignal.debug.internal.logging.Logging

/** Process-wide SDK implementation. Settings touched before it exists are applied when it is created. */
internal object OneSignalChoice {
    val isInitialized: Boolean
        get() = chosen?.isInitialized ?: false

    val debug: IDebugManager
        get() = debugManager

    var consentRequired: Boolean
        get() = readBeforeChoice(pendingConsentRequired) { it.consentRequired }
        set(value) = setBeforeChoice(value, { pendingConsentRequired = it }) { it.consentRequired = value }

    var consentGiven: Boolean
        get() = readBeforeChoice(pendingConsentGiven) { it.consentGiven }
        set(value) = setBeforeChoice(value, { pendingConsentGiven = it }) { it.consentGiven = value }

    var disableGMSMissingPrompt: Boolean
        get() = readBeforeChoice(pendingDisableGmsMissingPrompt) { it.disableGMSMissingPrompt }
        set(value) =
            setBeforeChoice(value, { pendingDisableGmsMissingPrompt = it }) { it.disableGMSMissingPrompt = value }

    // The re-read is not redundant despite the volatile: it waits out an in-flight [resolve] rather
    // than answering from the stash. Same value either way, since resolve copies the stash first.
    suspend fun getConsentRequired(): Boolean {
        val ready = chosen ?: synchronized(choiceLock) { chosen }
        return if (ready != null) ready.getConsentRequired() else pendingConsentRequired == true
    }

    suspend fun setConsentRequired(required: Boolean) {
        writeSuspend(required, { pendingConsentRequired = it }) { it.setConsentRequired(required) }
    }

    suspend fun getConsentGiven(): Boolean {
        val ready = chosen ?: synchronized(choiceLock) { chosen }
        return if (ready != null) ready.getConsentGiven() else pendingConsentGiven == true
    }

    suspend fun setConsentGiven(value: Boolean) {
        writeSuspend(value, { pendingConsentGiven = it }) { it.setConsentGiven(value) }
    }

    suspend fun getDisableGMSMissingPrompt(): Boolean {
        val ready = chosen ?: synchronized(choiceLock) { chosen }
        return if (ready != null) ready.getDisableGMSMissingPrompt() else pendingDisableGmsMissingPrompt == true
    }

    suspend fun setDisableGMSMissingPrompt(value: Boolean) {
        writeSuspend(value, { pendingDisableGmsMissingPrompt = it }) { it.setDisableGMSMissingPrompt(value) }
    }

    fun resolve(): IOneSignal {
        chosen?.let { return it }
        val published: IOneSignal
        synchronized(choiceLock) {
            val current = chosen
            published =
                if (current != null) {
                    current
                } else {
                    // Construction resets log levels. Put back whatever was set before it.
                    val keptLogLevel = Logging.logLevel
                    val keptVisualLogLevel = Logging.visualLogLevel
                    val impl = OneSignalImpV2()
                    Logging.logLevel = keptLogLevel
                    Logging.visualLogLevel = keptVisualLogLevel
                    pendingConsentRequired?.let { impl.consentRequired = it }
                    pendingConsentGiven?.let { impl.consentGiven = it }
                    pendingDisableGmsMissingPrompt?.let { impl.disableGMSMissingPrompt = it }
                    // choiceLock is reentrant: a log listener that called back in may have published first.
                    chosen ?: impl.also { chosen = it }
                }
        }
        return published
    }

    @Volatile
    private var chosen: IOneSignal? = null

    private val choiceLock = Any()

    @Volatile
    private var pendingConsentRequired: Boolean? = null

    @Volatile
    private var pendingConsentGiven: Boolean? = null

    @Volatile
    private var pendingDisableGmsMissingPrompt: Boolean? = null

    private val debugManager: IDebugManager by lazy { DebugManager() }

    private fun readBeforeChoice(pending: Boolean?, read: (IOneSignal) -> Boolean): Boolean {
        val ready = chosen ?: synchronized(choiceLock) { chosen }
        return if (ready != null) read(ready) else pending == true
    }

    private fun setBeforeChoice(value: Boolean, stash: (Boolean) -> Unit, write: (IOneSignal) -> Unit) {
        val impl = synchronized(choiceLock) {
            val current = chosen
            if (current == null) stash(value)
            current
        }
        impl?.let(write)
    }

    private suspend fun writeSuspend(value: Boolean, stash: (Boolean) -> Unit, write: suspend (IOneSignal) -> Unit) {
        val impl = synchronized(choiceLock) {
            val current = chosen
            if (current == null) stash(value)
            current
        }
        if (impl != null) write(impl)
    }
}
