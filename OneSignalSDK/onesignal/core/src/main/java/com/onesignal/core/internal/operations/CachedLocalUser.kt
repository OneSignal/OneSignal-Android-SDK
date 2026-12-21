package com.onesignal.core.internal.operations

import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType

/**
 * The user restored from disk at init, captured while its [onesignalId] is still a local id, which
 * means the server has not created it yet.
 *
 * It is taken once, before any call from the app can switch users, and handed to
 * [IOperationRepo.setCachedLocalUser]. The operation repo uses it to put back the operations that
 * create this user when the saved queue has lost them. It holds all the user data that repair
 * needs. The repair does not read the identity or subscription stores, or the push subscription id
 * in the config, because they may describe a different user by the time the saved operations load.
 *
 * Not a data class on purpose, because a generated toString would print the external id and the
 * push token.
 */
class CachedLocalUser(
    val appId: String,
    val onesignalId: String,
    val externalId: String?,
    /** The device's push subscription as it was saved, or null when its model was missing. */
    val pushSubscription: PushSubscription?,
    /**
     * Whether v4 sync values are still on disk. With an anonymous user on a server-side push
     * subscription id, this may be a v4 migration that was cut short. Nothing clears them, so this
     * stays true on an install that once ran v4.
     */
    val hasLegacySyncValues: Boolean,
) {
    /** The values a create-subscription operation for the push subscription is built from. */
    class PushSubscription(
        val id: String,
        val type: SubscriptionType,
        val address: String,
        val enabled: Boolean,
        val status: SubscriptionStatus,
    )
}
