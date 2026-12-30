package com.onesignal.user.internal

import com.onesignal.common.IDManager
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType

/**
 * IV-specific behavior for [LogoutHelper]. The base-class call site dispatches via
 * `if (newCodePathsRun) switchUserIv(...) else legacyLogout()`; this extension
 * internally short-circuits on `ivBehaviorActive` to keep Phase 3 users (new code path on,
 * IV behavior off) on the legacy logout flow.
 */

/**
 * Performs the IV-aware logout user-switch when [ivBehaviorActive] is true.
 *
 * Order matters and is intentional (mirrors reference branches #2599 and #2613):
 * 1. Set `isDisabledInternally = true` on the CURRENT push subscription with the default
 *    NORMAL tag. This propagates through [com.onesignal.user.internal.operations.impl.listeners.SubscriptionModelStoreListener.getUpdateOperation],
 *    which reads the still-current OLD identity and enqueues an `UpdateSubscriptionOperation`
 *    carrying `(enabled = false, status = UNSUBSCRIBE)` — letting the backend know this device's
 *    push subscription is unsubscribing as the user logs out. The OLD user's JWT is still valid
 *    here, so the op dispatches successfully.
 * 2. Switch to the new device-scoped (anonymous) user via
 *    [UserSwitcher.createAndSwitchToNewUser] with `suppressBackendOperation = true` so the
 *    subscription replacement does NOT propagate to listeners — the new anonymous user has no
 *    JWT and any create-subscription op for it would 401 indefinitely.
 *
 * Returns `true` when IV-specific handling was applied (caller skips legacy enqueue),
 * or `false` when IV behavior is inactive (caller falls through to the legacy logout).
 */
internal fun switchUserIv(
    userSwitcher: UserSwitcher,
    subscriptionModelStore: SubscriptionModelStore,
    configModel: ConfigModel,
    ivBehaviorActive: Boolean,
): Boolean {
    if (!ivBehaviorActive) return false

    configModel.pushSubscriptionId?.let { pushSubId ->
        val pushSubscription = subscriptionModelStore.get(pushSubId)
        if (pushSubscription != null) {
            pushSubscription.isDisabledInternally = true
        } else {
            disableLostPushSubscription(subscriptionModelStore, configModel, pushSubId)
        }
    }
    userSwitcher.createAndSwitchToNewUser(suppressBackendOperation = true)
    return true
}

/**
 * Unsubscribes the device when the store has no model for the config's push subscription. The
 * backend can hold both that subscription and its replacement, so both are disabled.
 */
private fun disableLostPushSubscription(
    subscriptionModelStore: SubscriptionModelStore,
    configModel: ConfigModel,
    lostSubscriptionId: String,
) {
    val replacement = subscriptionModelStore.list().firstOrNull { it.type == SubscriptionType.PUSH }
    replacement?.isDisabledInternally = true

    // The backend never had a subscription with a local id.
    if (IDManager.isLocalId(lostSubscriptionId)) return

    // Only a replacement with a token of its own gets a backend id, and it stays the device's
    // subscription. That token must not be sent for the lost one.
    val createdReplacement = replacement?.takeUnless { IDManager.isLocalId(it.id) }
    if (createdReplacement != null) configModel.pushSubscriptionId = createdReplacement.id

    val lostSubscription =
        SubscriptionModel().apply {
            id = lostSubscriptionId
            type = SubscriptionType.PUSH
            optedIn = replacement?.optedIn ?: true
            address = if (createdReplacement == null) replacement?.address ?: "" else ""
            status = replacement?.status ?: SubscriptionStatus.NO_PERMISSION
        }
    subscriptionModelStore.add(lostSubscription, ModelChangeTags.HYDRATE)
    lostSubscription.isDisabledInternally = true
}
