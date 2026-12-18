package com.onesignal.user.internal.operations.impl.states

import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.time.ITime

/**
 * Purpose: Keeps track of ids that were just created on the backend.
 * This list gets used to delay network calls to ensure upcoming
 * requests are ready to be accepted by the backend. Also used for retries
 * as a fallback if the server is under extra load.
 */
class NewRecordsState(
    private val _time: ITime,
    private val _configModelStore: ConfigModelStore,
) {
    // Key = a string id
    // Value = ITime.elapsedRealtimeMillis when the id was created. Monotonic so a wall-clock change
    // can't hold ops back; safe because records only live in memory.
    private val records: MutableMap<String, Long> = mutableMapOf()

    fun add(key: String) {
        records[key] = _time.elapsedRealtimeMillis
    }

    fun canAccess(key: String): Boolean {
        val timeLastMovedOrCreated = records[key] ?: return true
        return _time.elapsedRealtimeMillis - timeLastMovedOrCreated >= _configModelStore.model.opRepoPostCreateDelay
    }

    fun isInMissingRetryWindow(key: String): Boolean {
        val timeLastMovedOrCreated = records[key] ?: return false
        return _time.elapsedRealtimeMillis - timeLastMovedOrCreated <= _configModelStore.model.opRepoPostCreateRetryUpTo
    }
}
