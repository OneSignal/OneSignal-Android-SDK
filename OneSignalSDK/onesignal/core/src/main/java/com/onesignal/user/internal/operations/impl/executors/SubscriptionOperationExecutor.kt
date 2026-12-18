package com.onesignal.user.internal.operations.impl.executors

import android.os.Build
import com.onesignal.common.AndroidUtils
import com.onesignal.common.DeviceUtils
import com.onesignal.common.IDManager
import com.onesignal.common.NetworkUtils
import com.onesignal.common.OneSignalUtils
import com.onesignal.common.RootToolsInternalMethods
import com.onesignal.common.consistency.IamFetchReadyCondition
import com.onesignal.common.consistency.enums.IamFetchRywTokenKey
import com.onesignal.common.consistency.models.IConsistencyManager
import com.onesignal.common.exceptions.BackendException
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.config.impl.IdentityVerificationService
import com.onesignal.core.internal.device.IDeviceService
import com.onesignal.core.internal.operations.ExecutionResponse
import com.onesignal.core.internal.operations.ExecutionResult
import com.onesignal.core.internal.operations.IOperationExecutor
import com.onesignal.core.internal.operations.Operation
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.user.internal.backend.ISubscriptionBackendService
import com.onesignal.user.internal.backend.SubscriptionObject
import com.onesignal.user.internal.backend.SubscriptionObjectType
import com.onesignal.user.internal.builduser.IRebuildUserService
import com.onesignal.user.internal.jwt.JwtTokenStore
import com.onesignal.user.internal.operations.CreateSubscriptionOperation
import com.onesignal.user.internal.operations.DeleteSubscriptionOperation
import com.onesignal.user.internal.operations.TransferSubscriptionOperation
import com.onesignal.user.internal.operations.UpdateSubscriptionOperation
import com.onesignal.user.internal.operations.impl.listeners.SubscriptionModelStoreListener
import com.onesignal.user.internal.operations.impl.states.NewRecordsState
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType

internal class SubscriptionOperationExecutor(
    private val _subscriptionBackend: ISubscriptionBackendService,
    private val _deviceService: IDeviceService,
    private val _applicationService: IApplicationService,
    private val _subscriptionModelStore: SubscriptionModelStore,
    private val _configModelStore: ConfigModelStore,
    private val _buildUserService: IRebuildUserService,
    private val _newRecordState: NewRecordsState,
    private val _consistencyManager: IConsistencyManager,
    private val _jwtTokenStore: JwtTokenStore,
    private val _identityVerificationService: IdentityVerificationService,
) : IOperationExecutor {
    override val operations: List<String>
        get() = listOf(CREATE_SUBSCRIPTION, UPDATE_SUBSCRIPTION, DELETE_SUBSCRIPTION, TRANSFER_SUBSCRIPTION)

    override suspend fun execute(operations: List<Operation>): ExecutionResponse {
        val startingOp = operations.first()
        return executeSubscriptionOperation(startingOp, operations)
            .also { settleOptInGuard(startingOp, it) }
    }

    /**
     * Clears [SubscriptionModel.remoteDisableClearedByUser] once the opt-in's write has gone out.
     * The operation repo runs one batch at a time, so a fetch after that point was issued after the
     * write, and a disable it reports is current. A queued result means the write is still coming.
     */
    private fun settleOptInGuard(
        operation: Operation,
        response: ExecutionResponse,
    ) {
        val operationSubscriptionId =
            when (operation) {
                is CreateSubscriptionOperation -> operation.subscriptionId
                is UpdateSubscriptionOperation -> operation.subscriptionId
                else -> return
            }

        val writeStillPending =
            response.result == ExecutionResult.FAIL_RETRY ||
                response.result == ExecutionResult.FAIL_UNAUTHORIZED ||
                response.result == ExecutionResult.FAIL_PAUSE_OPREPO
        if (writeStillPending) return

        // A successful create moved the model to the id the backend assigned.
        val subscriptionId = response.idTranslations?.get(operationSubscriptionId) ?: operationSubscriptionId
        _subscriptionModelStore.get(subscriptionId)?.remoteDisableClearedByUser = false
    }

    // execute() wraps this so every exit settles the opt-in guard. The throws are guard clauses
    // for operation combinations that should never reach here.
    @Suppress("ThrowsCount")
    private suspend fun executeSubscriptionOperation(
        startingOp: Operation,
        operations: List<Operation>,
    ): ExecutionResponse {
        Logging.log(LogLevel.DEBUG, "SubscriptionOperationExecutor(operations: $operations)")

        return if (startingOp is CreateSubscriptionOperation) {
            // If the subscription already exists on the backend (non-local id), POSTing
            // to /subscriptions with that id is silently a server-side no-op and drops
            // the merged enabled/status payload. Dispatch as an update instead.
            if (!IDManager.isLocalId(startingOp.subscriptionId)) {
                updateExistingSubscriptionFromCreate(startingOp, operations)
            } else {
                createSubscription(startingOp, operations)
            }
        } else if (operations.any { it is DeleteSubscriptionOperation }) {
            if (operations.size > 1) {
                throw Exception("Only supports one operation! Attempted operations:\n$operations")
            }
            val deleteSubOps = operations.filterIsInstance<DeleteSubscriptionOperation>()
            deleteSubscription(deleteSubOps.first())
        } else if (startingOp is UpdateSubscriptionOperation) {
            updateSubscription(startingOp, operations)
        } else if (startingOp is TransferSubscriptionOperation) {
            if (operations.size > 1) {
                throw Exception("TransferSubscriptionOperation only supports one operation! Attempted operations:\n$operations")
            }
            transferSubscription(startingOp)
        } else {
            throw Exception("Unrecognized operation: $startingOp")
        }
    }

    private suspend fun updateExistingSubscriptionFromCreate(
        createOperation: CreateSubscriptionOperation,
        operations: List<Operation>,
    ): ExecutionResponse {
        // if there are any deletes all operations should be tossed, nothing to do.
        if (operations.any { it is DeleteSubscriptionOperation }) {
            return ExecutionResponse(ExecutionResult.SUCCESS)
        }

        val lastUpdateOperation = operations.lastOrNull { it is UpdateSubscriptionOperation } as UpdateSubscriptionOperation?
        val patchOp =
            UpdateSubscriptionOperation(
                createOperation.appId,
                createOperation.onesignalId,
                createOperation.externalId,
                createOperation.subscriptionId,
                createOperation.type,
                lastUpdateOperation?.enabled ?: createOperation.enabled,
                lastUpdateOperation?.address ?: createOperation.address,
                lastUpdateOperation?.status ?: createOperation.status,
            )
        return updateSubscription(patchOp, listOf(patchOp))
    }

    private suspend fun createSubscription(
        createOperation: CreateSubscriptionOperation,
        operations: List<Operation>,
    ): ExecutionResponse {
        // if there are any deletes all operations should be tossed, nothing to do.
        if (operations.any { it is DeleteSubscriptionOperation }) {
            return ExecutionResponse(ExecutionResult.SUCCESS)
        }

        // the effective enabled/address for this subscription is the last update performed, if there is one. If there
        // isn't one we fall back to whatever is in the create operation.
        val lastUpdateOperation = operations.lastOrNull { it is UpdateSubscriptionOperation } as UpdateSubscriptionOperation?
        val enabled = lastUpdateOperation?.enabled ?: createOperation.enabled
        val address = lastUpdateOperation?.address ?: createOperation.address
        val status = lastUpdateOperation?.status ?: createOperation.status

        try {
            val subscription =
                SubscriptionObject(
                    id = null,
                    convert(createOperation.type),
                    address,
                    enabled,
                    status.value,
                    OneSignalUtils.sdkVersion,
                    Build.MODEL,
                    Build.VERSION.RELEASE,
                    RootToolsInternalMethods.isRooted,
                    DeviceUtils.getNetType(_applicationService.appContext),
                    DeviceUtils.getCarrierName(_applicationService.appContext),
                    AndroidUtils.getAppVersion(_applicationService.appContext),
                )

            val params = resolveBackendParams(createOperation, createOperation.onesignalId, _jwtTokenStore, _identityVerificationService)
            val result =
                _subscriptionBackend.createSubscription(
                    createOperation.appId,
                    params.aliasLabel,
                    params.aliasValue,
                    subscription,
                    params.jwt,
                ) ?: return ExecutionResponse(ExecutionResult.SUCCESS)

            val backendSubscriptionId = result.first
            val rywData = result.second

            if (rywData != null) {
                _consistencyManager.setRywData(createOperation.onesignalId, IamFetchRywTokenKey.SUBSCRIPTION, rywData)
            } else {
                _consistencyManager.resolveConditionsWithID(IamFetchReadyCondition.ID)
            }

            // update the subscription model with the new ID, if it's still active.
            val subscriptionModel = _subscriptionModelStore.get(createOperation.subscriptionId)
            subscriptionModel?.setStringProperty(
                SubscriptionModel::id.name,
                backendSubscriptionId,
                ModelChangeTags.HYDRATE,
            )

            if (_configModelStore.model.pushSubscriptionId == createOperation.subscriptionId) {
                _configModelStore.model.pushSubscriptionId = backendSubscriptionId
            }

            return ExecutionResponse(
                ExecutionResult.SUCCESS,
                mapOf(createOperation.subscriptionId to backendSubscriptionId),
            )
        } catch (ex: BackendException) {
            val responseType = NetworkUtils.getResponseStatusType(ex.statusCode)

            return when (responseType) {
                NetworkUtils.ResponseStatusType.RETRYABLE ->
                    ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                NetworkUtils.ResponseStatusType.CONFLICT,
                NetworkUtils.ResponseStatusType.INVALID,
                ->
                    ExecutionResponse(ExecutionResult.FAIL_NORETRY)
                NetworkUtils.ResponseStatusType.UNAUTHORIZED ->
                    ExecutionResponse(ExecutionResult.FAIL_UNAUTHORIZED, retryAfterSeconds = ex.retryAfterSeconds)
                NetworkUtils.ResponseStatusType.MISSING -> {
                    if (ex.statusCode == 404 && _newRecordState.isInMissingRetryWindow(createOperation.onesignalId)) {
                        return ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                    }
                    val operations = _buildUserService.getRebuildOperationsIfCurrentUser(createOperation.appId, createOperation.onesignalId)
                    if (operations == null) {
                        return ExecutionResponse(ExecutionResult.FAIL_NORETRY)
                    } else {
                        return ExecutionResponse(ExecutionResult.FAIL_RETRY, operations = operations, retryAfterSeconds = ex.retryAfterSeconds)
                    }
                }
            }
        }
    }

    private suspend fun updateSubscription(
        startingOperation: UpdateSubscriptionOperation,
        operations: List<Operation>,
    ): ExecutionResponse {
        // the effective enabled/address is the last update performed. A create for the same
        // subscription can follow it, when the cached user repair added one after the saved operations.
        val lastOperation = operations.filterIsInstance<UpdateSubscriptionOperation>().last()
        try {
            val subscription =
                SubscriptionObject(
                    id = null,
                    convert(lastOperation.type),
                    lastOperation.address,
                    lastOperation.enabled,
                    lastOperation.status.value,
                    OneSignalUtils.sdkVersion,
                    Build.MODEL,
                    Build.VERSION.RELEASE,
                    RootToolsInternalMethods.isRooted,
                    DeviceUtils.getNetType(_applicationService.appContext),
                    DeviceUtils.getCarrierName(_applicationService.appContext),
                    AndroidUtils.getAppVersion(_applicationService.appContext),
                )

            val jwt = resolveJwt(lastOperation, _jwtTokenStore, _identityVerificationService)
            val rywData = _subscriptionBackend.updateSubscription(lastOperation.appId, lastOperation.subscriptionId, subscription, jwt)

            if (rywData != null) {
                _consistencyManager.setRywData(startingOperation.onesignalId, IamFetchRywTokenKey.SUBSCRIPTION, rywData)
            } else {
                _consistencyManager.resolveConditionsWithID(IamFetchReadyCondition.ID)
            }
        } catch (ex: BackendException) {
            val responseType = NetworkUtils.getResponseStatusType(ex.statusCode)

            return when (responseType) {
                NetworkUtils.ResponseStatusType.RETRYABLE ->
                    ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                NetworkUtils.ResponseStatusType.UNAUTHORIZED ->
                    ExecutionResponse(ExecutionResult.FAIL_UNAUTHORIZED, retryAfterSeconds = ex.retryAfterSeconds)
                NetworkUtils.ResponseStatusType.MISSING -> {
                    if (ex.statusCode == 404 &&
                        listOf(
                            lastOperation.onesignalId,
                            lastOperation.subscriptionId,
                        ).any { _newRecordState.isInMissingRetryWindow(it) }
                    ) {
                        return ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                    }
                    // The original update target no longer exists on the backend, so issue
                    // a fresh local-id Create. A non-local id here would re-route through
                    // updateExistingSubscriptionFromCreate -> PATCH -> 404 indefinitely because
                    // execute() dispatches non-local-id Creates as PATCHes; only a local id
                    // forces the POST/rebuild-user recovery path that can actually re-create
                    // the subscription.
                    val recoveryLocalId = IDManager.createLocalId()
                    val staleSubscriptionId = lastOperation.subscriptionId

                    // Rewrite the cached SubscriptionModel id (and pushSubscriptionId, if it
                    // pointed at the stale id) to the new local id. This keeps the recovery
                    // Create and the rebuild-user path's getRebuildOperationsIfCurrentUser
                    // emitting Creates with the same subscriptionId, so they dedupe instead
                    // of producing two POST /users subscription rows. HYDRATE prevents the
                    // SubscriptionModelStoreListener from enqueuing follow-on operations.
                    val recoveryModel = _subscriptionModelStore.get(staleSubscriptionId)
                    recoveryModel?.setStringProperty(
                        SubscriptionModel::id.name,
                        recoveryLocalId,
                        ModelChangeTags.HYDRATE,
                    )
                    // The stale record died with any recorded remote disable; recreate from
                    // device truth rather than the values frozen on the failed operation.
                    recoveryModel?.setIntProperty(
                        SubscriptionModel::remoteDisabledReason.name,
                        0,
                        ModelChangeTags.HYDRATE,
                    )
                    val (recoveryEnabled, recoveryStatus) =
                        recoveryModel?.let { SubscriptionModelStoreListener.getSubscriptionEnabledAndStatus(it) }
                            ?: freshStartWithoutDeadDisable(lastOperation)
                    if (_configModelStore.model.pushSubscriptionId == staleSubscriptionId) {
                        _configModelStore.model.pushSubscriptionId = recoveryLocalId
                    }

                    ExecutionResponse(
                        ExecutionResult.FAIL_NORETRY,
                        operations =
                        listOf(
                            CreateSubscriptionOperation(
                                lastOperation.appId,
                                lastOperation.onesignalId,
                                lastOperation.externalId,
                                recoveryLocalId,
                                lastOperation.type,
                                recoveryEnabled,
                                lastOperation.address,
                                recoveryStatus,
                            ),
                        ),
                    )
                }
                else ->
                    ExecutionResponse(ExecutionResult.FAIL_NORETRY)
            }
        }

        return ExecutionResponse(ExecutionResult.SUCCESS)
    }

    // TODO: whenever the end-user changes users, we need to add the read-your-write token here, currently no code to handle the re-fetch IAMs
    private suspend fun transferSubscription(startingOperation: TransferSubscriptionOperation): ExecutionResponse {
        val params = resolveBackendParams(startingOperation, startingOperation.onesignalId, _jwtTokenStore, _identityVerificationService)
        try {
            _subscriptionBackend.transferSubscription(
                startingOperation.appId,
                startingOperation.subscriptionId,
                params.aliasLabel,
                params.aliasValue,
                params.jwt,
            )
        } catch (ex: BackendException) {
            val responseType = NetworkUtils.getResponseStatusType(ex.statusCode)

            return when (responseType) {
                NetworkUtils.ResponseStatusType.RETRYABLE ->
                    ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                NetworkUtils.ResponseStatusType.UNAUTHORIZED ->
                    ExecutionResponse(ExecutionResult.FAIL_UNAUTHORIZED, retryAfterSeconds = ex.retryAfterSeconds)
                else ->
                    ExecutionResponse(ExecutionResult.FAIL_NORETRY)
            }
        }

        return ExecutionResponse(ExecutionResult.SUCCESS)
    }

    private fun convert(subscriptionType: SubscriptionType): SubscriptionObjectType {
        return when (subscriptionType) {
            SubscriptionType.SMS -> {
                SubscriptionObjectType.SMS
            }
            SubscriptionType.EMAIL -> {
                SubscriptionObjectType.EMAIL
            }
            else -> {
                SubscriptionObjectType.fromDeviceType(_deviceService.deviceType)
            }
        }
    }

    private suspend fun deleteSubscription(op: DeleteSubscriptionOperation): ExecutionResponse {
        val jwt = resolveJwt(op, _jwtTokenStore, _identityVerificationService)
        try {
            _subscriptionBackend.deleteSubscription(op.appId, op.subscriptionId, jwt)

            // remove the subscription model as a HYDRATE in case for some reason it still exists.
            _subscriptionModelStore.remove(op.subscriptionId, ModelChangeTags.HYDRATE)
        } catch (ex: BackendException) {
            val responseType = NetworkUtils.getResponseStatusType(ex.statusCode)

            return when (responseType) {
                NetworkUtils.ResponseStatusType.MISSING -> {
                    if (ex.statusCode == 404 &&
                        listOf(
                            op.onesignalId,
                            op.subscriptionId,
                        ).any { _newRecordState.isInMissingRetryWindow(it) }
                    ) {
                        ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                    } else {
                        // if the subscription is missing, we are good!
                        ExecutionResponse(ExecutionResult.SUCCESS)
                    }
                }
                NetworkUtils.ResponseStatusType.RETRYABLE ->
                    ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = ex.retryAfterSeconds)
                NetworkUtils.ResponseStatusType.UNAUTHORIZED ->
                    ExecutionResponse(ExecutionResult.FAIL_UNAUTHORIZED, retryAfterSeconds = ex.retryAfterSeconds)
                else ->
                    ExecutionResponse(ExecutionResult.FAIL_NORETRY)
            }
        }

        return ExecutionResponse(ExecutionResult.SUCCESS)
    }

    /** The failed op's enabled/status, minus a remote disable that belonged to the dead record. */
    private fun freshStartWithoutDeadDisable(operation: UpdateSubscriptionOperation): Pair<Boolean, SubscriptionStatus> {
        return if (SubscriptionStatus.isRemoteDisable(operation.status.value)) {
            Pair(true, SubscriptionStatus.SUBSCRIBED)
        } else {
            Pair(operation.enabled, operation.status)
        }
    }

    companion object {
        const val CREATE_SUBSCRIPTION = "create-subscription"
        const val UPDATE_SUBSCRIPTION = "update-subscription"
        const val DELETE_SUBSCRIPTION = "delete-subscription"
        const val TRANSFER_SUBSCRIPTION = "transfer-subscription"
    }
}
