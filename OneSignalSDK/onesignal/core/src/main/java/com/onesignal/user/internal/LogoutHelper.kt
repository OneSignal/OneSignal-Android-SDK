package com.onesignal.user.internal

import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.impl.IdentityVerificationService
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore

@Suppress("LongParameterList")
internal class LogoutHelper(
    private val identityModelStore: IdentityModelStore,
    private val userSwitcher: UserSwitcher,
    private val operationRepo: IOperationRepo,
    private val configModel: ConfigModel,
    private val subscriptionModelStore: SubscriptionModelStore,
    private val identityVerificationService: IdentityVerificationService,
    private val lock: Any,
    private val notifyLoggedOut: () -> Unit,
) {
    /** The work left after the user switch, to be run by [completeLogout]. */
    internal sealed class LogoutContext {
        data class CreateAnonymousUser(
            val appId: String,
            val newOnesignalId: String,
        ) : LogoutContext()

        object NotifyLoggedOut : LogoutContext()
    }

    /**
     * Synchronously switches to a new device-scoped user under the login/logout lock
     * so subsequent SDK calls (e.g. addTag) see the new anonymous user immediately.
     * Returns context needed for [completeLogout], or null if no user was logged in
     * (no switch needed).
     */
    internal fun switchUser(): LogoutContext? {
        synchronized(lock) {
            if (identityModelStore.model.externalId == null) {
                return null
            }

            // Outer gate: dispatch to IV extension only on new code paths. The extension's
            // inner gate (ivBehaviorActive) keeps Phase 3 users on the legacy logout flow.
            val handled =
                identityVerificationService.newCodePathsRun &&
                    switchUserIv(
                        userSwitcher,
                        subscriptionModelStore,
                        configModel,
                        identityVerificationService.ivBehaviorActive,
                    )
            if (handled) {
                // IV-required: subscription is internally disabled and the user-switch
                // suppressed backend op enqueue. Don't enqueue anonymous LoginUserOperation —
                // the anonymous user cannot authenticate without a JWT.
                return LogoutContext.NotifyLoggedOut
            }

            // Create new device-scoped user (clears external ID)
            userSwitcher.createAndSwitchToNewUser()

            return LogoutContext.CreateAnonymousUser(configModel.appId, identityModelStore.model.onesignalId)
        }
    }

    /**
     * Finishes the logout started by [switchUser]. Call it off the main thread and without holding
     * the login/logout lock, since it can run the app's user state observers.
     *
     * Creating the anonymous user notifies observers once the backend assigns its ID. With identity
     * verification that user is never created, so observers are notified here instead.
     */
    internal fun completeLogout(context: LogoutContext) {
        when (context) {
            is LogoutContext.CreateAnonymousUser ->
                operationRepo.enqueue(
                    LoginUserOperation(
                        context.appId,
                        context.newOnesignalId,
                        null,
                        // No external ID for device-scoped user
                    ),
                )
            LogoutContext.NotifyLoggedOut -> notifyLoggedOut()
        }
    }
}
