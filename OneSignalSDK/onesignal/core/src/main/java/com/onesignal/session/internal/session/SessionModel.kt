package com.onesignal.session.internal.session

import com.onesignal.common.modeling.Model

/**
 * The session model tracks all data related to the SDK's current session.
 */
class SessionModel : Model() {
    /**
     * The ID of the current session.
     */
    var sessionId: String
        get() = getStringProperty(::sessionId.name)
        set(value) {
            setStringProperty(::sessionId.name, value)
        }

    /**
     * Indicates if there is an active session.
     * True when app is in the foreground.
     * Also true in the background for a short period of time (default 30s)
     * as a debouncing mechanism.
     */
    var isValid: Boolean
        get() = getBooleanProperty(::isValid.name) { false }
        set(value) {
            setBooleanProperty(::isValid.name, value)
        }

    /**
     * When this session started, in Unix time milliseconds.
     * This is used by In-App Message triggers, and not used in detecting session time.
     */
    var startTime: Long
        get() = getLongProperty(::startTime.name) { System.currentTimeMillis() }
        set(value) {
            setLongProperty(::startTime.name, value)
        }

    /**
     * When the current sessions API session started, in Unix time milliseconds. Differs from
     * [startTime] after a user switch splits the session, since the app session goes on.
     */
    var sessionsApiStartTime: Long
        get() = getLongProperty(::sessionsApiStartTime.name) { startTime }
        set(value) {
            setLongProperty(::sessionsApiStartTime.name, value)
        }

    /**
     * When this app was last focused, in Unix time milliseconds.
     */
    var focusTime: Long
        get() = getLongProperty(::focusTime.name) { System.currentTimeMillis() }
        set(value) {
            setLongProperty(::focusTime.name, value)
        }

    /**
     * When this app was last unfocused, in Unix time milliseconds. Null when unknown or after a focus.
     * Wall time, not elapsedRealtime, so it survives process death.
     */
    var unfocusTime: Long?
        get() = getOptLongProperty(::unfocusTime.name)
        set(value) {
            setOptLongProperty(::unfocusTime.name, value)
        }

    internal fun isFocusTimeoutPending(
        nowMs: Long,
        timeoutMs: Long,
    ): Boolean = unfocusTime?.let { nowMs - it < timeoutMs } == true

    /**
     * How long this session has spent as active, in milliseconds.
     */
    var activeDuration: Long
        get() = getLongProperty(::activeDuration.name) { 0L }
        set(value) {
            setLongProperty(::activeDuration.name, value)
        }

    /**
     * The duration at this session's last heartbeat or unfocus checkpoint, in milliseconds, set even
     * when the update couldn't be built. The next heartbeat is a full interval after it. Persisted
     * so an end after a kill while focused doesn't report less than the server already has.
     */
    var lastHeartbeatDuration: Long
        get() = getLongProperty(::lastHeartbeatDuration.name) { 0L }
        set(value) {
            setLongProperty(::lastHeartbeatDuration.name, value)
        }

    /**
     * When this session's last heartbeat was sent, in Unix time milliseconds, measured from [focusTime]
     * on the monotonic clock so a wall-clock jump mid-focus can't move a killed session's end. Null
     * until the first heartbeat, and cleared on unfocus, which then marks the end.
     */
    var lastHeartbeatTime: Long?
        get() = getOptLongProperty(::lastHeartbeatTime.name)
        set(value) {
            setOptLongProperty(::lastHeartbeatTime.name, value)
        }

    /**
     * The wall-clock time of the last heartbeat, set and cleared with [lastHeartbeatTime]. The gap
     * between the two is the wall-clock change since the focus.
     */
    var lastHeartbeatWallTime: Long?
        get() = getOptLongProperty(::lastHeartbeatWallTime.name)
        set(value) {
            setOptLongProperty(::lastHeartbeatWallTime.name, value)
        }

    /**
     * [focusTime] from a monotonic clock ([com.onesignal.core.internal.time.ITime.elapsedRealtimeMillis]).
     * Used instead of [focusTime] to measure [activeDuration] when [usesSessionsApi].
     */
    var focusElapsedRealtime: Long
        get() = getLongProperty(::focusElapsedRealtime.name) { 0L }
        set(value) {
            setLongProperty(::focusElapsedRealtime.name, value)
        }

    /**
     * The process with a focus that counts toward [activeDuration] and has had no unfocus since, so
     * the next launch can find when it died if it was killed first. Null otherwise, including for a
     * focus paused for privacy consent.
     */
    var focusPid: Int?
        get() = getOptIntProperty(::focusPid.name)
        set(value) {
            setOptIntProperty(::focusPid.name, value)
        }

    /**
     * Whether this session reports through the sessions API instead of the legacy session paths.
     * Decided by [com.onesignal.features.FeatureFlag.SDK_SESSIONS_V2_API_CUTOVER] when the session
     * starts and fixed until it ends, so a session never mixes paths. Read this rather than the
     * feature manager, whose value can change mid-session.
     */
    var usesSessionsApi: Boolean
        get() = getBooleanProperty(::usesSessionsApi.name) { false }
        set(value) {
            setBooleanProperty(::usesSessionsApi.name, value)
        }

    /**
     * The OneSignal ID when this session started. Session updates keep using it after a user
     * switch, except that a login while the create is held moves the session to the new user.
     */
    var onesignalId: String?
        get() = getOptStringProperty(::onesignalId.name)
        set(value) {
            setOptStringProperty(::onesignalId.name, value)
        }

    /**
     * The push subscription ID when this session started. Pinned like [onesignalId].
     */
    var subscriptionId: String?
        get() = getOptStringProperty(::subscriptionId.name)
        set(value) {
            setOptStringProperty(::subscriptionId.name, value)
        }

    /**
     * The app ID when this session started. Pinned like [onesignalId], since an app ID change keeps
     * this model.
     */
    var appId: String?
        get() = getOptStringProperty(::appId.name)
        set(value) {
            setOptStringProperty(::appId.name, value)
        }

    /**
     * The external ID of the user this session follows, null while anonymous. A login after an
     * anonymous session's create was sent sets it without moving the session, so a later switch
     * splits, as does the login itself once it resolves to an existing user.
     */
    var externalId: String?
        get() = getOptStringProperty(::externalId.name)
        set(value) {
            setOptStringProperty(::externalId.name, value)
        }

    /**
     * The local OneSignal ID of the login that kept this anonymous session, until the backend
     * resolves it. A login to an existing user resolves it to a different user than [onesignalId],
     * so the session splits then.
     */
    var keptLoginOnesignalId: String?
        get() = getOptStringProperty(::keptLoginOnesignalId.name)
        set(value) {
            setOptStringProperty(::keptLoginOnesignalId.name, value)
        }

    /**
     * True while this session's create hasn't been enqueued. An anonymous user's session holds its
     * create so a login before the first background can move the session to that user.
     */
    var isCreateHeld: Boolean
        get() = getBooleanProperty(::isCreateHeld.name) { false }
        set(value) {
            setBooleanProperty(::isCreateHeld.name, value)
        }

    /**
     * True from enqueuing a held create until the queue is known to have it. A kill before the queue
     * stored it sends it again, which its idempotency key makes harmless.
     */
    var isCreateUnconfirmed: Boolean
        get() = getBooleanProperty(::isCreateUnconfirmed.name) { false }
        set(value) {
            setBooleanProperty(::isCreateUnconfirmed.name, value)
        }

    /**
     * The opened notification that started this session, kept for a held create until it's confirmed.
     */
    var directAttributionId: String?
        get() = getOptStringProperty(::directAttributionId.name)
        set(value) {
            setOptStringProperty(::directAttributionId.name, value)
        }

    /**
     * True after a user switch while this session wasn't counting time, in the background or waiting
     * for consent. The app session goes on, and the next sessions API session starts on the next
     * focus, whether or not an end was queued.
     */
    var isSplitPending: Boolean
        get() = getBooleanProperty(::isSplitPending.name) { false }
        set(value) {
            setBooleanProperty(::isSplitPending.name, value)
        }

    /**
     * Identifies this session's sessions API requests. A new local ID for each session.
     */
    var localSessionId: String
        get() = getStringProperty(::localSessionId.name) { "" }
        set(value) {
            setStringProperty(::localSessionId.name, value)
        }
}
