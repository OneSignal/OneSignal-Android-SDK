package com.onesignal.user.internal.operations.impl.executors

import com.onesignal.common.IDManager
import com.onesignal.common.NetworkUtils
import com.onesignal.common.TimeUtils
import com.onesignal.common.exceptions.BackendException
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.config.impl.IdentityVerificationService
import com.onesignal.core.internal.operations.ExecutionResponse
import com.onesignal.core.internal.operations.ExecutionResult
import com.onesignal.core.internal.operations.IOperationExecutor
import com.onesignal.core.internal.operations.Operation
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.user.internal.backend.IUserBackendService
import com.onesignal.user.internal.backend.SubscriptionObject
import com.onesignal.user.internal.backend.SubscriptionObjectType
import com.onesignal.user.internal.builduser.IRebuildUserService
import com.onesignal.user.internal.identity.IdentityModel
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.jwt.JwtTokenStore
import com.onesignal.user.internal.operations.RefreshUserOperation
import com.onesignal.user.internal.operations.UpdateSubscriptionOperation
import com.onesignal.user.internal.operations.impl.listeners.SubscriptionModelStoreListener
import com.onesignal.user.internal.operations.impl.states.NewRecordsState
import com.onesignal.user.internal.properties.PropertiesModel
import com.onesignal.user.internal.properties.PropertiesModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType

internal class RefreshUserOperationExecutor(
    private val _userBackend: IUserBackendService,
    private val _identityModelStore: IdentityModelStore,
    private val _propertiesModelStore: PropertiesModelStore,
    private val _subscriptionsModelStore: SubscriptionModelStore,
    private val _configModelStore: ConfigModelStore,
    private val _buildUserService: IRebuildUserService,
    private val _newRecordState: NewRecordsState,
    private val _jwtTokenStore: JwtTokenStore,
    private val _identityVerificationService: IdentityVerificationService,
) : IOperationExecutor {
    override val operations: List<String>
        get() = listOf(REFRESH_USER)

    override suspend fun execute(operations: List<Operation>): ExecutionResponse {
        Logging.log(LogLevel.DEBUG, "RefreshUserOperationExecutor(operation: $operations)")

        if (operations.any { it !is RefreshUserOperation }) {
            throw Exception("Unrecognized operation(s)! Attempted operations:\n$operations")
        }

        val startingOp = operations.first()
        if (startingOp is RefreshUserOperation) {
            return getUser(startingOp)
        }

        throw Exception("Unrecognized operation: $startingOp")
    }

    private suspend fun getUser(op: RefreshUserOperation): ExecutionResponse {
        val params = resolveBackendParams(op, op.onesignalId, _jwtTokenStore, _identityVerificationService)
        try {
            val response =
                _userBackend.getUser(
                    op.appId,
                    params.aliasLabel,
                    params.aliasValue,
                    params.jwt,
                )

            if (op.onesignalId != _identityModelStore.model.onesignalId) {
                return ExecutionResponse(ExecutionResult.SUCCESS)
            }

            val identityModel = IdentityModel()
            for (aliasKVP in response.identities) {
                identityModel[aliasKVP.key] = aliasKVP.value
            }

            val propertiesModel = PropertiesModel()
            propertiesModel.onesignalId = op.onesignalId

            if (response.properties.country != null) {
                propertiesModel.country = response.properties.country
            }

            if (response.properties.language != null) {
                propertiesModel.language = response.properties.language
            }

            if (response.properties.tags != null) {
                for (tagKVP in response.properties.tags) {
                    if (tagKVP.value != null) {
                        propertiesModel.tags[tagKVP.key] = tagKVP.value!!
                    }
                }
            }

            // No longer hydrate timezone from remote, set locally
            propertiesModel.timezone = TimeUtils.getTimeZoneId()

            val pushSubscriptionIdBeforeRecovery = _configModelStore.model.pushSubscriptionId
            val recovery = recoverLostPushModel(op, response.subscriptions)

            // Retrieve the push subscription ID from the backend configuration model store. Used
            // both for re-attaching the locally-cached push model below and for the push
            // self-heal divergence check inside the loop.
            val pushSubscriptionIdFromConfig = _configModelStore.model.pushSubscriptionId

            // The server has not received a disable carried over from the lost subscription yet, so
            // this response must not clear it.
            val carriedRemoteDisable =
                pushSubscriptionIdFromConfig != null &&
                    pushSubscriptionIdFromConfig != pushSubscriptionIdBeforeRecovery &&
                    _subscriptionsModelStore.get(pushSubscriptionIdFromConfig)?.remoteDisabledReason != 0

            val subscriptionModels = mutableListOf<SubscriptionModel>()
            var pushSelfHealOperationForStuckSubscription: UpdateSubscriptionOperation? = null
            for (subscription in response.subscriptions) {
                val subscriptionModel = SubscriptionModel()
                subscriptionModel.id = subscription.id!!
                subscriptionModel.address = subscription.token ?: ""
                subscriptionModel.status =
                    SubscriptionStatus.fromNotificationTypes(
                        subscription.notificationTypes ?: SubscriptionStatus.SUBSCRIBED.value,
                    )
                subscriptionModel.type =
                    when (subscription.type!!) {
                        SubscriptionObjectType.EMAIL -> {
                            SubscriptionType.EMAIL
                        }
                        SubscriptionObjectType.SMS -> {
                            SubscriptionType.SMS
                        }
                        else -> {
                            SubscriptionType.PUSH
                        }
                    }
                subscriptionModel.optedIn = subscriptionModel.status != SubscriptionStatus.UNSUBSCRIBE &&
                    !SubscriptionStatus.isRemoteDisable(subscriptionModel.status.value)
                subscriptionModel.sdk = subscription.sdk ?: ""
                subscriptionModel.deviceOS = subscription.deviceOS ?: ""
                subscriptionModel.carrier = subscription.carrier ?: ""
                subscriptionModel.appVersion = subscription.appVersion ?: ""

                // We only add a non-push subscriptions. For push, the device is the source of truth
                // so we don't want to cache these subscriptions from the backend.
                if (subscriptionModel.type != SubscriptionType.PUSH) {
                    subscriptionModels.add(subscriptionModel)
                } else if (subscription.id == pushSubscriptionIdFromConfig && pushSelfHealOperationForStuckSubscription == null) {
                    if (!carriedRemoteDisable) {
                        hydrateRemoteDisableState(subscription, pushSubscriptionIdFromConfig)
                    }
                    // Self-heal for users stuck at "Never Subscribed". Older SDK builds dispatched
                    // the merged create-subscription + update-subscription(SUBSCRIBED) batch as a
                    // POST /subscriptions carrying the already-existing server-side id; the server
                    // responded 200 {} (no-op) and the local op queue was emptied, leaving the
                    // server stuck at enabled:false / notification_types:0. Once that user
                    // upgrades to a fixed SDK build, nothing in the queue triggers the fix path.
                    //
                    // Detect the divergence here (every session start runs RefreshUser) and
                    // re-assert local truth via PATCH. "Device is the source of truth" is the
                    // existing policy for push; this just enforces it across the wire when the
                    // server has drifted out of sync.
                    pushSelfHealOperationForStuckSubscription =
                        buildPushSelfHealOperationForStuckSubscription(op, subscription, pushSubscriptionIdFromConfig)
                }
            }

            if (pushSubscriptionIdFromConfig != null) {
                // Retrieve the push subscription model from the model store
                val cachedPushSubscriptionModel = _subscriptionsModelStore.get(pushSubscriptionIdFromConfig)

                // If non-null, the cached push subscription matches the ID coming from backend config
                if (cachedPushSubscriptionModel != null) {
                    subscriptionModels.add(cachedPushSubscriptionModel)
                }
            }

            _identityModelStore.replace(identityModel, ModelChangeTags.HYDRATE)
            _propertiesModelStore.replace(propertiesModel, ModelChangeTags.HYDRATE)
            _subscriptionsModelStore.replaceAll(subscriptionModels, ModelChangeTags.HYDRATE)

            return ExecutionResponse(
                ExecutionResult.SUCCESS,
                idTranslations = recovery?.idTranslations,
                operations =
                listOfNotNull<Operation>(recovery?.operation, pushSelfHealOperationForStuckSubscription)
                    .ifEmpty { null },
            )
        } catch (ex: BackendException) {
            val responseType = NetworkUtils.getResponseStatusType(ex.statusCode)

            return when (responseType) {
                NetworkUtils.ResponseStatusType.RETRYABLE ->
                    ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                NetworkUtils.ResponseStatusType.UNAUTHORIZED ->
                    ExecutionResponse(ExecutionResult.FAIL_UNAUTHORIZED, retryAfterSeconds = ex.retryAfterSeconds)
                NetworkUtils.ResponseStatusType.MISSING -> {
                    if (ex.statusCode == 404 && _newRecordState.isInMissingRetryWindow(op.onesignalId)) {
                        return ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                    }
                    val operations = _buildUserService.getRebuildOperationsIfCurrentUser(op.appId, op.onesignalId)
                    return if (operations == null) {
                        ExecutionResponse(ExecutionResult.FAIL_NORETRY)
                    } else {
                        ExecutionResponse(
                            ExecutionResult.FAIL_RETRY,
                            operations = operations,
                            retryAfterSeconds = ex.retryAfterSeconds,
                        )
                    }
                }
                else ->
                    ExecutionResponse(ExecutionResult.FAIL_NORETRY)
            }
        }
    }

    /**
     * Restores the link between the config's push subscription id and the model store when the
     * store has no model for that id, which is what a process killed mid-write can leave behind.
     * Without it the refresh would drop any replacement push model on every launch.
     *
     * If the server still has the subscription, the replacement model (or a new one) takes over its
     * id, unless the server already created the replacement with a token of its own. Otherwise the
     * config is pointed at the replacement, and the subscription it replaces is disabled so the user
     * is not left with two.
     *
     * @return the follow-up work for the operation repo, or null when there is none.
     */
    private fun recoverLostPushModel(
        op: RefreshUserOperation,
        serverSubscriptions: List<SubscriptionObject>,
    ): PushRecovery? {
        val configId = _configModelStore.model.pushSubscriptionId
        if (configId == null || _subscriptionsModelStore.get(configId) != null) return null

        val replacement = _subscriptionsModelStore.list().firstOrNull { it.type == SubscriptionType.PUSH }
        val serverSubscription =
            serverSubscriptions.firstOrNull {
                it.id == configId && it.type != SubscriptionObjectType.EMAIL && it.type != SubscriptionObjectType.SMS
            }

        var recovery: PushRecovery? = null
        val canUseServerId = replacement == null || IDManager.isLocalId(replacement.id) || replacement.address.isEmpty()
        if (serverSubscription != null && canUseServerId) {
            Logging.warn("RefreshUserOperationExecutor: push subscription $configId has no local model. Restoring it from the server.")
            if (replacement != null) {
                // The replacement's create can still be queued under its old id.
                val idTranslations = mapOf(replacement.id to configId)
                adoptServerSubscription(replacement, serverSubscription, configId)
                // Queued in the same step as the translation, so a kill cannot leave the create to be
                // sent without the recovered state.
                recovery = PushRecovery(currentStateOperation(op, replacement), idTranslations)
            } else {
                _subscriptionsModelStore.add(pushModelFromServer(serverSubscription, configId), ModelChangeTags.HYDRATE)
            }
        } else if (replacement != null) {
            Logging.warn("RefreshUserOperationExecutor: push subscription $configId has no local model. Using ${replacement.id} instead.")
            if (serverSubscription != null) {
                // NORMAL so the server's record of the replacement is updated too.
                keepServerDisable(replacement, pushModelFromServer(serverSubscription, configId), ModelChangeTags.NORMAL)
                recovery = PushRecovery(retireOperation(op, serverSubscription, configId))
            }
            _configModelStore.model.pushSubscriptionId = replacement.id
        }
        return recovery
    }

    private class PushRecovery(
        val operation: UpdateSubscriptionOperation?,
        val idTranslations: Map<String, String>? = null,
    )

    private fun currentStateOperation(
        op: RefreshUserOperation,
        model: SubscriptionModel,
    ): UpdateSubscriptionOperation {
        val (enabled, status) = SubscriptionModelStoreListener.getSubscriptionEnabledAndStatus(model)
        return UpdateSubscriptionOperation(
            op.appId,
            op.onesignalId,
            _identityModelStore.model.externalId,
            model.id,
            model.type,
            enabled,
            model.address,
            status,
        )
    }

    private fun retireOperation(
        op: RefreshUserOperation,
        serverSubscription: SubscriptionObject,
        subscriptionId: String,
    ): UpdateSubscriptionOperation? {
        if (!serverSubscription.isEnabledOnServer) return null
        return UpdateSubscriptionOperation(
            op.appId,
            op.onesignalId,
            _identityModelStore.model.externalId,
            subscriptionId,
            SubscriptionType.PUSH,
            false,
            serverSubscription.token ?: "",
            SubscriptionStatus.UNSUBSCRIBE,
        )
    }

    /**
     * The replacement has the current token and permission, but not the opt-out or remote disable
     * that was lost with the original model, so those come from the server.
     */
    private fun adoptServerSubscription(
        replacement: SubscriptionModel,
        serverSubscription: SubscriptionObject,
        subscriptionId: String,
    ) {
        val fromServer = pushModelFromServer(serverSubscription, subscriptionId)
        keepServerDisable(replacement, fromServer, ModelChangeTags.HYDRATE)
        if (replacement.address.isEmpty()) {
            if (replacement.status.isRetryableTokenError) {
                replacement.setEnumProperty(SubscriptionModel::status.name, fromServer.status, ModelChangeTags.HYDRATE)
            }
            replacement.setStringProperty(SubscriptionModel::address.name, fromServer.address, ModelChangeTags.HYDRATE)
        }
        replacement.setStringProperty(SubscriptionModel::id.name, subscriptionId, ModelChangeTags.HYDRATE)
        // Forces an update with the recovered state behind the replacement's queued operations. The
        // last update in a batch wins, and an update already queued there predates the recovery.
        replacement.setStringProperty(
            SubscriptionModel::id.name,
            subscriptionId,
            ModelChangeTags.NORMAL,
            forceChange = true,
        )
    }

    /** An opt-in the user made on [replacement] that is still being sent outranks the server's state. */
    private fun keepServerDisable(
        replacement: SubscriptionModel,
        fromServer: SubscriptionModel,
        tag: String,
    ) {
        if (replacement.remoteDisableClearedByUser) return
        if (!fromServer.optedIn) {
            replacement.setBooleanProperty(SubscriptionModel::optedIn.name, false, tag)
        }
        if (fromServer.remoteDisabledReason != 0) {
            replacement.setIntProperty(SubscriptionModel::remoteDisabledReason.name, fromServer.remoteDisabledReason, tag)
        }
    }

    private fun pushModelFromServer(
        serverSubscription: SubscriptionObject,
        subscriptionId: String,
    ): SubscriptionModel {
        val serverStatus =
            SubscriptionStatus.fromNotificationTypes(
                serverSubscription.notificationTypes ?: SubscriptionStatus.SUBSCRIBED.value,
            )
        val isOptedOut = serverStatus == SubscriptionStatus.UNSUBSCRIBE
        // The model's status is the device-level one, which neither an opt-out nor a remote disable changes.
        val remoteDisable = SubscriptionStatus.remoteDisableStatus(serverStatus.value)
        val isDeviceStatus = !isOptedOut && remoteDisable == null
        return SubscriptionModel().apply {
            id = subscriptionId
            type = SubscriptionType.PUSH
            optedIn = !isOptedOut
            remoteDisabledReason = remoteDisable?.value ?: 0
            address = serverSubscription.token ?: ""
            status = if (isDeviceStatus) serverStatus else SubscriptionStatus.SUBSCRIBED
            sdk = serverSubscription.sdk ?: ""
            deviceOS = serverSubscription.deviceOS ?: ""
            carrier = serverSubscription.carrier ?: ""
            appVersion = serverSubscription.appVersion ?: ""
        }
    }

    /**
     * Push self-heal builder. Returns an [UpdateSubscriptionOperation] iff the cached push
     * subscription model resolves to enabled-and-opted-in but the server response recorded
     * the same id as disabled. Returns null otherwise (no divergence — no-op).
     *
     * Caller has already verified that [serverSubscription.id] matches the cached
     * `pushSubscriptionId`, so this method only inspects the local model + server flags.
     */
    private fun buildPushSelfHealOperationForStuckSubscription(
        op: RefreshUserOperation,
        serverSubscription: SubscriptionObject,
        pushSubscriptionId: String,
    ): UpdateSubscriptionOperation? {
        val cachedPushSubscriptionModel = _subscriptionsModelStore.get(pushSubscriptionId)
        if (cachedPushSubscriptionModel == null || cachedPushSubscriptionModel.type != SubscriptionType.PUSH) {
            return null
        }

        val (localEnabled, localStatus) = SubscriptionModelStoreListener.getSubscriptionEnabledAndStatus(cachedPushSubscriptionModel)
        val serverEnabled = serverSubscription.isEnabledOnServer
        // A remote disable is deliberate suppression, not the stuck-subscription drift this
        // self-heal exists for; leave it in place.
        val serverDisabledRemotely = SubscriptionStatus.isRemoteDisable(serverSubscription.notificationTypes)
        val divergent = localEnabled && !serverEnabled && !serverDisabledRemotely

        return if (divergent) {
            Logging.info(
                "RefreshUserOperationExecutor: push subscription $pushSubscriptionId diverged from server " +
                    "(server enabled=${serverSubscription.enabled} notificationTypes=${serverSubscription.notificationTypes}; " +
                    "local enabled=$localEnabled status=$localStatus). Enqueuing follow-up update-subscription op to re-assert local " +
                    "truth via PATCH /subscriptions/{id}.",
            )
            currentStateOperation(op, cachedPushSubscriptionModel)
        } else {
            null
        }
    }

    /**
     * Records or clears the server's remote disable state on the cached push model. Only that
     * state is server-owned; the device stays the source of truth for the rest of the push model,
     * which is why push subscriptions are otherwise not hydrated from the backend. An opt-in whose
     * update has not reached the server yet outranks a fetch that still reports the disable it cleared.
     */
    private fun hydrateRemoteDisableState(
        serverSubscription: SubscriptionObject,
        pushSubscriptionId: String,
    ) {
        val cachedPushSubscriptionModel = _subscriptionsModelStore.get(pushSubscriptionId)
        val serverTypes = serverSubscription.notificationTypes
        if (cachedPushSubscriptionModel == null || serverTypes == null) return
        // The recorded reason mirrors the server's field verbatim, so -22 and -31 stay
        // distinguishable; any other reported value clears.
        val target = if (SubscriptionStatus.isRemoteDisable(serverTypes)) serverTypes else 0
        if (target == 0) {
            cachedPushSubscriptionModel.remoteDisableClearedByUser = false
        } else if (cachedPushSubscriptionModel.remoteDisableClearedByUser) {
            // This fetch predates the opt-in's update, so it reports the state that update replaces.
            Logging.debug("RefreshUserOperationExecutor: keeping an opt-in over a stale remote disable report")
            return
        }
        if (cachedPushSubscriptionModel.remoteDisabledReason != target) {
            Logging.debug(
                if (target != 0) {
                    "RefreshUserOperationExecutor: recording remote disable $target for push subscription $pushSubscriptionId"
                } else {
                    "RefreshUserOperationExecutor: clearing remote disable ${cachedPushSubscriptionModel.remoteDisabledReason} for push subscription $pushSubscriptionId"
                },
            )
            // NORMAL so this generates a subscription update of its own. An update queued before
            // this fetch still carries the enabled it was built with. Without a correction it
            // re-enables the subscription, and the next fetch clears this record to match.
            cachedPushSubscriptionModel.setIntProperty(
                SubscriptionModel::remoteDisabledReason.name,
                target,
                ModelChangeTags.NORMAL,
            )
        }
    }

    companion object {
        const val REFRESH_USER = "refresh-user"
    }
}

private val SubscriptionObject.isEnabledOnServer: Boolean
    get() = enabled == true && (notificationTypes ?: 0) > 0
