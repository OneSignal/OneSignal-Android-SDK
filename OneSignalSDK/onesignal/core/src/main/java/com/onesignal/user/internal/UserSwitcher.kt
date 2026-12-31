package com.onesignal.user.internal

import android.content.Context
import com.onesignal.common.AndroidUtils
import com.onesignal.common.IDManager
import com.onesignal.common.OneSignalUtils
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.safeInt
import com.onesignal.common.safeString
import com.onesignal.common.services.ServiceProvider
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.operations.CachedLocalUser
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.preferences.IPreferencesService
import com.onesignal.core.internal.preferences.clearLegacyPlayerId
import com.onesignal.core.internal.preferences.getLegacyPlayerId
import com.onesignal.core.internal.preferences.getLegacyUserSyncValues
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.user.internal.identity.IdentityModel
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.identity.hasOneSignalId
import com.onesignal.user.internal.operations.LoginUserFromSubscriptionOperation
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.operations.impl.listeners.SubscriptionModelStoreListener
import com.onesignal.user.internal.properties.PropertiesModel
import com.onesignal.user.internal.properties.PropertiesModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import org.json.JSONObject

class UserSwitcher(
    private val preferencesService: IPreferencesService,
    private val operationRepo: IOperationRepo,
    private val services: ServiceProvider,
    private val idManager: IDManager = IDManager,
    private val identityModelStore: IdentityModelStore,
    private val propertiesModelStore: PropertiesModelStore,
    private val subscriptionModelStore: SubscriptionModelStore,
    private val configModel: ConfigModel,
    private val oneSignalUtils: OneSignalUtils = OneSignalUtils,
    private val carrierName: String? = null,
    private val deviceOS: String? = null,
    private val androidUtils: AndroidUtils = AndroidUtils,
    private val appContextProvider: () -> Context,
) {
    fun createAndSwitchToNewUser(
        suppressBackendOperation: Boolean = false,
        modify: ((identityModel: IdentityModel, propertiesModel: PropertiesModel) -> Unit)? = null,
    ) {
        Logging.debug("createAndSwitchToNewUser()")

        val sdkId = idManager.createLocalId()

        val identityModel = IdentityModel().apply { onesignalId = sdkId }
        val propertiesModel = PropertiesModel().apply { onesignalId = sdkId }

        modify?.invoke(identityModel, propertiesModel)

        val subscriptions = mutableListOf<SubscriptionModel>()
        val currentPushModels = subscriptionModelStore.list().filter { it.type == SubscriptionType.PUSH }
        val currentPushSubscription = currentPushModels.currentFor(configModel.pushSubscriptionId)
        val newPushSubscription =
            SubscriptionModel().apply {
                id = pushSubscriptionIdToKeep(currentPushSubscription) ?: idManager.createLocalId()
                type = SubscriptionType.PUSH
                optedIn = currentPushSubscription?.optedIn ?: true
                address = currentPushSubscription?.address ?: ""
                status = currentPushSubscription?.status ?: SubscriptionStatus.NO_PERMISSION
                remoteDisabledReason = currentPushSubscription?.remoteDisabledReason ?: 0
                // In memory and not a model property, so it does not travel with the copy above.
                remoteDisableClearedByUser = currentPushSubscription?.remoteDisableClearedByUser ?: false
                sdk = oneSignalUtils.sdkVersion
                deviceOS = this@UserSwitcher.deviceOS ?: ""
                carrier = carrierName ?: ""
                appVersion = androidUtils.getAppVersion(appContextProvider()) ?: ""
            }

        configModel.pushSubscriptionId = newPushSubscription.id
        subscriptions.add(newPushSubscription)

        identityModelStore.replace(identityModel)
        propertiesModelStore.replace(propertiesModel)

        // The previous user keeps their subscriptions on the backend, so removals never propagate.
        subscriptionModelStore.replaceAll(
            subscriptions,
            removedTag = ModelChangeTags.NO_PROPOGATE,
            addedTag = if (suppressBackendOperation) ModelChangeTags.NO_PROPOGATE else ModelChangeTags.NORMAL,
        )

        dropAbandonedCreates(currentPushModels, newPushSubscription.id)
    }

    /**
     * A replacement that gave way to the config's id can still have its create queued, which would
     * give the previous user a subscription with this device's token.
     */
    private fun dropAbandonedCreates(
        previousPushModels: List<SubscriptionModel>,
        keptId: String,
    ) {
        previousPushModels
            .map { it.id }
            .filter { it != keptId && idManager.isLocalId(it) }
            .forEach { operationRepo.removeSubscriptionOperations(it) }
    }

    /**
     * When the store lost the push model, the config still has the id of the device's subscription
     * on the backend. Keeping that id moves the subscription to the new user instead of leaving it
     * with the previous one. A replacement with no token cannot receive pushes, so it never wins.
     */
    private fun pushSubscriptionIdToKeep(currentPushSubscription: SubscriptionModel?): String? {
        val currentId = currentPushSubscription?.id
        return currentId?.takeUnless { idManager.isLocalId(it) || currentPushSubscription.address.isEmpty() }
            ?: configModel.pushSubscriptionId
            ?: currentId
    }

    fun createPushSubscriptionFromLegacySync(
        legacyPlayerId: String,
        legacyUserSyncJSON: JSONObject,
        configModel: ConfigModel,
        subscriptionModelStore: SubscriptionModelStore,
        appContext: Context,
    ): Boolean {
        val notificationTypes = legacyUserSyncJSON.safeInt("notification_types")

        val pushSubscriptionModel =
            SubscriptionModel().apply {
                id = legacyPlayerId
                type = SubscriptionType.PUSH
                optedIn = notificationTypes != SubscriptionStatus.NO_PERMISSION.value &&
                    notificationTypes != SubscriptionStatus.UNSUBSCRIBE.value
                address = legacyUserSyncJSON.safeString("identifier") ?: ""
                status =
                    notificationTypes?.let { SubscriptionStatus.fromNotificationTypes(it) }
                        ?: SubscriptionStatus.SUBSCRIBED
                sdk = OneSignalUtils.sdkVersion
                deviceOS = this@UserSwitcher.deviceOS ?: ""
                carrier = carrierName ?: ""
                appVersion = AndroidUtils.getAppVersion(appContext) ?: ""
            }

        configModel.pushSubscriptionId = legacyPlayerId
        subscriptionModelStore.add(pushSubscriptionModel, ModelChangeTags.NO_PROPOGATE)
        return true
    }

    fun initUser(forceCreateUser: Boolean) {
        if (forceCreateUser || !identityModelStore.hasOneSignalId()) {
            val legacyPlayerId = preferencesService.getLegacyPlayerId()

            if (legacyPlayerId == null) {
                createNewUser()
            } else {
                migrateFromLegacyUser(legacyPlayerId)
            }
        } else {
            Logging.debug("initWithContext: using cached user ${identityModelStore.model.onesignalId}")
            cachedLocalUser()?.let { operationRepo.setCachedLocalUser(it) }
        }
    }

    /**
     * Describes the cached user for the operation repo when its onesignalId is still local, which
     * means the server has not created it yet. If the process that made this user died before its
     * create operations were saved, the repo puts them back from this snapshot.
     *
     * It is taken here because nothing can have switched users yet. Null for a user the server
     * already has, and when the saved models cannot be read, so that a bad model costs the repair
     * and not the init this runs in.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun cachedLocalUser(): CachedLocalUser? =
        try {
            val identity = identityModelStore.model
            if (idManager.isLocalId(identity.onesignalId)) {
                val push = cachedPushSubscription()
                CachedLocalUser(
                    appId = configModel.appId,
                    onesignalId = identity.onesignalId,
                    externalId = identity.externalId,
                    pushSubscription = push?.let(::pushSubscriptionSnapshot),
                    hasLegacySyncValues = preferencesService.getLegacyUserSyncValues() != null,
                )
            } else {
                null
            }
        } catch (e: Exception) {
            Logging.warn("initWithContext: could not read the cached user, so it will not be checked for missing create operations", e)
            null
        }

    /**
     * The device's push subscription model. A migration from SDK 5.2.0-beta could leave the config
     * without its id. RecoverConfigPushSubscription then takes the first push model, but it starts
     * after initUser, so the same rule applies here.
     */
    private fun cachedPushSubscription(): SubscriptionModel? {
        val models = subscriptionModelStore.list()
        val id = configModel.pushSubscriptionId ?: return models.firstOrNull { it.type == SubscriptionType.PUSH }
        return models.firstOrNull { it.id == id }
    }

    private fun pushSubscriptionSnapshot(model: SubscriptionModel): CachedLocalUser.PushSubscription {
        val (enabled, status) = SubscriptionModelStoreListener.getSubscriptionEnabledAndStatus(model)
        return CachedLocalUser.PushSubscription(model.id, model.type, model.address, enabled, status)
    }

    /**
     * Creates a new device-scoped user with no legacy data.
     */
    private fun createNewUser() {
        Logging.debug("initWithContext: creating new device-scoped user")
        createAndSwitchToNewUser()
        operationRepo.enqueue(
            LoginUserOperation(
                configModel.appId,
                identityModelStore.model.onesignalId,
                identityModelStore.model.externalId,
            ),
        )
    }

    /**
     * Migrates from a v4 SDK user by creating a new user linked to the legacy subscription.
     * This handles the conversion from 4.x SDK to 5.x SDK format.
     */
    private fun migrateFromLegacyUser(legacyPlayerId: String) {
        Logging.debug("initWithContext: creating user linked to subscription $legacyPlayerId")

        val legacyUserSyncString = preferencesService.getLegacyUserSyncValues()
        var suppressBackendOperation = false

        if (legacyUserSyncString != null) {
            createPushSubscriptionFromLegacySync(
                legacyPlayerId = legacyPlayerId,
                legacyUserSyncJSON = JSONObject(legacyUserSyncString),
                configModel = configModel,
                subscriptionModelStore = subscriptionModelStore,
                appContext = services.getService<IApplicationService>().appContext,
            )
            suppressBackendOperation = true
        }

        createAndSwitchToNewUser(suppressBackendOperation = suppressBackendOperation)

        operationRepo.enqueue(
            LoginUserFromSubscriptionOperation(
                configModel.appId,
                identityModelStore.model.onesignalId,
                identityModelStore.model.externalId,
                legacyPlayerId,
            ),
        )

        preferencesService.clearLegacyPlayerId()
    }
}

/**
 * The push model the config names. If the store lost it, this is the replacement that was created
 * when the push token was next retrieved.
 */
private fun List<SubscriptionModel>.currentFor(configId: String?): SubscriptionModel? =
    firstOrNull { it.id == configId } ?: firstOrNull()
