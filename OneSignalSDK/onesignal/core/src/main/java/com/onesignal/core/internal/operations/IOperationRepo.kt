package com.onesignal.core.internal.operations

import kotlin.reflect.KClass

/**
 * The operation queue provides a mechanism to queue one or more [Operation] with the promise
 * it will be executed in a background thread at some point in the future.  Operations are
 * automatically persisted to disk in the event of an application being killed, and will be
 * re-queued when the app is started up again.
 */
interface IOperationRepo {
    /**
     * Enqueue an operation onto the operation repo.
     *
     * @param operation The operation that should be executed.
     * @param flush Whether to force-flush the operation queue.
     */
    fun enqueue(
        operation: Operation,
        flush: Boolean = false,
    )

    /**
     * Enqueue an operation onto the operation repo and "wait" until the operation
     * has been executed.
     *
     * @param operation The operation that should be executed.
     * @param flush Whether to force-flush the operation queue.
     *
     * @return true if the operation executed successfully, false otherwise.
     */
    suspend fun enqueueAndWait(
        operation: Operation,
        flush: Boolean = false,
    ): Boolean = enqueueAndAwaitResult(operation, flush).success

    /**
     * Same as [enqueueAndWait], plus the HTTP status and body when the executor recorded a backend failure.
     * Returns failure if the wait exceeds [com.onesignal.core.internal.config.ConfigModel.opRepoAwaitTimeout].
     */
    suspend fun enqueueAndAwaitResult(
        operation: Operation,
        flush: Boolean = false,
    ): OperationWaitResult

    /**
     * Check if the queue contains a specific operation type
     */
    fun <T : Operation> containsInstanceOf(type: KClass<T>): Boolean

    /**
     * Drops the queued creates and updates for a subscription the device no longer uses, including
     * any that are executing now and would otherwise be retried.
     */
    fun removeSubscriptionOperations(subscriptionId: String)

    suspend fun awaitInitialized()

    fun forceExecuteOperations()

    /**
     * Hands over the user restored from disk at init while its onesignalId is still local. Call it
     * before the repo starts. If the saved operations hold nothing that can create that user, the
     * repo puts those operations back when it loads them.
     *
     * @param user The cached user as it was at init.
     */
    fun setCachedLocalUser(user: CachedLocalUser)
}

/** Result of [IOperationRepo.enqueueAndAwaitResult]. [metadata] is null when unused. */
class OperationWaitResult(
    val success: Boolean,
    val httpStatusCode: Int? = null,
    val httpResponse: String? = null,
    val metadata: OperationMetadata? = null,
)

// Extension function so the syntax containsInstanceOf<Operation>() can be used over
// containsInstanceOf(Operation::class)
inline fun <reified T : Operation> IOperationRepo.containsInstanceOf(): Boolean = containsInstanceOf(T::class)
