package com.onesignal.core.internal.operations.impl

import com.onesignal.common.IDManager
import com.onesignal.core.internal.operations.CachedLocalUser
import com.onesignal.core.internal.operations.Operation
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.user.internal.jwt.JwtRequirement
import com.onesignal.user.internal.operations.CreateSubscriptionOperation
import com.onesignal.user.internal.operations.LoginUserFromSubscriptionOperation
import com.onesignal.user.internal.operations.LoginUserOperation
import java.util.UUID

/**
 * The repair for a cached user whose create operations were lost, layered onto [OperationRepo].
 *
 * A new user starts with a local onesignalId, plus a login-user and a create-subscription
 * operation that create it on the server. The identity reaches disk a few hundred milliseconds
 * before those two operations do. If the process dies in between, the next launch restores a user
 * with a local id that nothing will ever create. Operations on it cannot start, and a later login
 * is saved with existingOnesignalId pointing at that id, so it waits for good.
 *
 * The repair acts only for the user that was cached at init, as described by [CachedLocalUser].
 * Any other local id in the queue belongs to a user the install has left, so its operations are
 * not touched. Its saved create-subscription may carry the device's live subscription id, which
 * belongs to the current user now. LoginUserOperationExecutor leaves that subscription out of a
 * login that is no longer current, but the repair does not rely on it.
 */

/**
 * Makes sure something queued can create [user]. It does one of three things.
 *
 * - When the user is already creatable, it adds the create-subscription for the push subscription
 *   if that one is missing. An app that calls login with the same external id right after init can
 *   queue that login before the saved operations load, and the login comes without one. Alone it
 *   would create the user without the push subscription, and nothing adds it later.
 * - When a login for the user was saved while it waited on a local id that nothing queued can
 *   create, it clears that dependency, and adds the create-subscription if that one is missing.
 *   Changing the operation saves it.
 * - When no login for the user is queued, it adds one, with the create-subscription if that one is
 *   missing too.
 *
 * [enqueuedThisProcess] holds the operations that were queued before the saved ones loaded. They
 * are never changed, because the user one of them waits on may not have reached the queue yet.
 * Nothing else is cleared, dropped or reordered.
 *
 * THIS SHOULD BE CALLED WHILE THE QUEUE IS SYNCHRONIZED!!
 *
 * @return true when an operation was changed or added.
 */
internal fun OperationRepo.repairCachedLocalUser(
    user: CachedLocalUser,
    enqueuedThisProcess: Set<Operation>,
    store: OperationModelStore,
    identityVerification: JwtRequirement,
    bucket: Int,
): Boolean {
    val queued = queue.map { it.operation }
    val ownLogins = queued.filterIsInstance<LoginUserOperation>().filter { it.userIdOrNull() == user.onesignalId }
    val createPush = user.missingCreateSubscription(queued)
    val reasonToSkip = user.reasonNotToAddCreateOperations(identityVerification)

    fun addCreatePush(): Boolean =
        createPush != null && reasonToSkip == null &&
            addAfterSavedOperations(user, listOf(createPush), enqueuedThisProcess, store, bucket)

    return when {
        isCreatable(user.onesignalId, queued) -> addCreatePush()
        ownLogins.isNotEmpty() -> {
            val released = releaseSavedLogins(user, ownLogins, enqueuedThisProcess)
            if (released) addCreatePush()
            released
        }
        reasonToSkip != null -> {
            Logging.log(
                reasonToSkip.logLevel,
                "OperationRepo: nothing queued can create the cached user ${user.onesignalId}. Left as is because ${reasonToSkip.text}.",
            )
            false
        }
        else -> {
            val login = LoginUserOperation(user.appId, user.onesignalId, user.externalId)
            addAfterSavedOperations(user, listOfNotNull(login, createPush), enqueuedThisProcess, store, bucket)
        }
    }
}

/**
 * Whether something queued will create the user with this local id on the server. That is a login
 * from a v4 subscription, or a login that waits on nothing, on a user the server already has, or
 * on a user that is creatable itself. [visited] stops a cycle of logins that wait on each other.
 */
private fun isCreatable(
    onesignalId: String,
    queued: List<Operation>,
    visited: MutableSet<String> = mutableSetOf(),
): Boolean {
    if (!visited.add(onesignalId)) return false
    return queued.any { operation ->
        operation.userIdOrNull() == onesignalId &&
            when (operation) {
                is LoginUserFromSubscriptionOperation -> true
                is LoginUserOperation -> {
                    val waitsOn = operation.existingOnesignalId
                    waitsOn == null || !IDManager.isLocalId(waitsOn) || isCreatable(waitsOn, queued, visited)
                }
                else -> false
            }
    }
}

/**
 * The user is not creatable, so each of its logins waits on a local id that nothing queued can
 * create. Clearing existingOnesignalId lets a login create the user outright. Only a login that
 * was saved by an earlier process is released.
 */
private fun releaseSavedLogins(
    user: CachedLocalUser,
    ownLogins: List<LoginUserOperation>,
    enqueuedThisProcess: Set<Operation>,
): Boolean {
    val released = mutableListOf<String>()
    for (login in ownLogins) {
        val waitsOn = login.existingOnesignalId
        if (login in enqueuedThisProcess || waitsOn == null || !IDManager.isLocalId(waitsOn)) continue
        login.existingOnesignalId = null
        released.add(waitsOn)
    }
    if (released.isNotEmpty()) {
        Logging.warn(
            "OperationRepo: the saved login for the cached user ${user.onesignalId} waited on ${released.joinToString()}, " +
                "which nothing queued can create. Cleared that dependency so the user is created.",
        )
    }
    return released.isNotEmpty()
}

/** Why the create operations are not put back for an anonymous cached user, and how loudly to say so. */
private enum class SkipReason(val text: String, val logLevel: LogLevel) {
    /**
     * With Identity Verification required, a logged-out install has a local anonymous user and no
     * create operation by design, because that user cannot authenticate. Normal, so DEBUG.
     */
    IDENTITY_VERIFICATION("Identity Verification is required and the user is anonymous", LogLevel.DEBUG),

    /**
     * The v4 migration puts an anonymous user on the v4 player id and logs it in from that
     * subscription. A plain login would create a new user in its place. A logout that was cut
     * short can leave the same state, and after another launch the two cannot be told apart.
     *
     * Nothing clears the v4 sync values, so on an install that once ran v4 such a logout is
     * skipped too, on every launch until the app logs in. Until then the install stays on a local
     * id, and the device's push subscription stays with the user who logged out. WARN, so it shows.
     */
    POSSIBLE_V4_MIGRATION("it may be a v4 migration that was cut short", LogLevel.WARN),
}

/**
 * Why the create operations must not be put back for this user, or null when they can be.
 */
private fun CachedLocalUser.reasonNotToAddCreateOperations(identityVerification: JwtRequirement): SkipReason? {
    val push = pushSubscription
    return when {
        externalId != null -> null
        identityVerification == JwtRequirement.REQUIRED -> SkipReason.IDENTITY_VERIFICATION
        hasLegacySyncValues && push != null && !IDManager.isLocalId(push.id) -> SkipReason.POSSIBLE_V4_MIGRATION
        else -> null
    }
}

/**
 * The create-subscription for the user's push subscription, built from the snapshot. Null when one
 * is already queued, and when the snapshot has no push subscription.
 */
private fun CachedLocalUser.missingCreateSubscription(queued: List<Operation>): CreateSubscriptionOperation? {
    val push = pushSubscription
    if (push == null || queued.any { it.createsSubscription(onesignalId, push.id) }) return null
    return CreateSubscriptionOperation(
        appId,
        onesignalId,
        externalId,
        push.id,
        push.type,
        push.enabled,
        push.address,
        push.status,
    )
}

/**
 * Adds the operations right after the saved ones, in the queue and at the same place in the store
 * so the order survives a restart. An anonymous login that ends up alone in its request is dropped
 * by its executor, and the next launch tries again.
 *
 * The queue runs the first operation that can start. If the app switched users before the load,
 * that user is already queued and is created after this one, so it normally ends up with the
 * device's push subscription. A retry can change that order. While this login waits out a backoff,
 * a later login that waits on nothing can run first, and an anonymous login still sends the push
 * subscription when it is retried. A fresh install has the same race without the repair.
 */
private fun OperationRepo.addAfterSavedOperations(
    user: CachedLocalUser,
    added: List<Operation>,
    enqueuedThisProcess: Set<Operation>,
    store: OperationModelStore,
    bucket: Int,
): Boolean {
    val stored = store.list()
    val storeIndex = stored.indexOfFirst { it in enqueuedThisProcess }.let { if (it < 0) stored.size else it }
    val queueIndex = queue.indexOfFirst { it.operation in enqueuedThisProcess }.let { if (it < 0) queue.size else it }
    added.forEachIndexed { offset, operation ->
        operation.id = UUID.randomUUID().toString()
        store.add(storeIndex + offset, operation)
        queue.add(queueIndex + offset, OperationRepo.OperationQueueItem(operation, bucket = bucket))
    }
    Logging.warn(
        "OperationRepo: the cached user ${user.onesignalId} had lost operations that create it. " +
            "Added ${added.joinToString(" and ") { it.name }}.",
    )
    return true
}

// The store accepts a saved login without an onesignalId, and the property getters throw on a
// missing value, so these read the ids only when they are there.

private fun Operation.userIdOrNull(): String? =
    when {
        !hasProperty(ONESIGNAL_ID) -> null
        this is LoginUserOperation -> onesignalId
        this is LoginUserFromSubscriptionOperation -> onesignalId
        this is CreateSubscriptionOperation -> onesignalId
        else -> null
    }

private fun Operation.createsSubscription(
    onesignalId: String,
    subscriptionId: String,
): Boolean =
    this is CreateSubscriptionOperation &&
        userIdOrNull() == onesignalId &&
        hasProperty(SUBSCRIPTION_ID) &&
        this.subscriptionId == subscriptionId

private const val ONESIGNAL_ID = "onesignalId"
private const val SUBSCRIPTION_ID = "subscriptionId"
