package com.onesignal

/**
 * Implement this interface and provide an instance to
 * [IOneSignal.addUserJwtInvalidatedListener] to be notified when the SDK has
 * detected that the JWT for a user is no longer valid (typically a 401 from
 * the OneSignal backend on a request signed with that JWT).
 *
 * Threading: delivered on a background dispatcher
 * (`OneSignalDispatchers.launchOnDefault`). Implementations should not assume a
 * specific thread and should re-dispatch to the UI thread if needed.
 *
 * Also fired when a user's requests are waiting on a JWT and none is stored,
 * such as after a login without one. Each user is asked once until a JWT is
 * supplied for them. A listener added later is told about every user still
 * waiting on one. Adding a listener that is already subscribed keeps one
 * subscription and tells it about those users again.
 */
fun interface IUserJwtInvalidatedListener {
    /**
     * Called when the JWT is invalidated for [UserJwtInvalidatedEvent.externalId].
     * Apps should use this signal to fetch a fresh JWT from their backend and
     * supply it via [IOneSignal.updateUserJwt].
     *
     * @param event Describes which user's JWT was invalidated.
     */
    fun onUserJwtInvalidated(event: UserJwtInvalidatedEvent)
}
