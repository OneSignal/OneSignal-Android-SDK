package com.onesignal.core.internal.operations.impl

import com.onesignal.common.IDManager
import com.onesignal.common.modeling.ISingletonModelStoreChangeHandler
import com.onesignal.common.modeling.ModelChangedArgs
import com.onesignal.common.threading.WaiterWithValue
import com.onesignal.common.threading.suspendifyOnIO
import com.onesignal.core.internal.background.IBackgroundService
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.config.impl.IdentityVerificationService
import com.onesignal.core.internal.operations.CachedLocalUser
import com.onesignal.core.internal.operations.ExecutionResponse
import com.onesignal.core.internal.operations.ExecutionResult
import com.onesignal.core.internal.operations.GroupComparisonType
import com.onesignal.core.internal.operations.IOperationExecutor
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.operations.Operation
import com.onesignal.core.internal.operations.OperationWaitResult
import com.onesignal.core.internal.startup.IStartableService
import com.onesignal.core.internal.time.ITime
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.session.internal.session.operations.CreateSessionOperation
import com.onesignal.session.internal.session.operations.SessionStateModelStore
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.jwt.JwtRequirement
import com.onesignal.user.internal.jwt.JwtTokenStore
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.operations.impl.states.NewRecordsState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import kotlin.reflect.KClass

@Suppress("LongParameterList")
internal class OperationRepo(
    executors: List<IOperationExecutor>,
    private val _operationModelStore: OperationModelStore,
    private val _configModelStore: ConfigModelStore,
    private val _time: ITime,
    private val _newRecordState: NewRecordsState,
    private val _jwtTokenStore: JwtTokenStore,
    private val _identityVerificationService: IdentityVerificationService,
    private val identityModelStore: IdentityModelStore,
    sessionStateStore: SessionStateModelStore,
) : IOperationRepo, IStartableService, IBackgroundService {

    internal class OperationQueueItem(
        val operation: Operation,
        waiter: WaiterWithValue<OperationWaitResult>? = null,
        val bucket: Int,
        var retries: Int = 0,
    ) {
        // On ITime.elapsedRealtimeMillis. A force may end it early: a Retry-After is still held
        // by HttpClient, or by sessionsRetryAfterUntil for sessions operations.
        var retryAt: Long = 0

        val waiters = mutableListOf<WaiterWithValue<OperationWaitResult>>()

        @Volatile
        var completedResult: OperationWaitResult? = null
            private set

        init {
            if (waiter != null) waiters.add(waiter)
        }

        fun wakeWaiters(result: OperationWaitResult) {
            val toWake: List<WaiterWithValue<OperationWaitResult>>
            synchronized(this) {
                completedResult = result
                toWake = waiters.toList()
                waiters.clear()
            }
            toWake.forEach { it.wake(result) }
        }

        fun attachOrWake(incoming: List<WaiterWithValue<OperationWaitResult>>) {
            val completed =
                synchronized(this) {
                    completedResult ?: run {
                        waiters.addAll(incoming)
                        return
                    }
                }
            incoming.forEach { it.wake(completed) }
        }

        override fun toString(): String {
            return "bucket:$bucket, retries:$retries, retryAt:$retryAt, operation:$operation\n"
        }
    }

    internal class LoopWaiterMessage(
        val force: Boolean,
        val previousWaitedTime: Long = 0,
    )

    // The order of operation execution is critical to this OperationRepo
    // logic, all processing must be done on same thread to ensure this.
    //  - This result of not following this is flaky tests, which inturn could
    //    result in bugs in production.
    private val scope by lazy {
        CoroutineScope(newSingleThreadContext(name = "OSOperationRepoScope"))
    }

    private val executorsMap: Map<String, IOperationExecutor>
    internal val queue = mutableListOf<OperationQueueItem>()

    private val inFlightLogins = mutableMapOf<String, OperationQueueItem>()
    private val waiter = WaiterWithValue<LoopWaiterMessage>()
    private var paused = false
    private val sessionQueuePolicy =
        SessionQueuePolicy(
            awaitingConsent = { _configModelStore.model.let { it.consentRequired == true && it.consentGiven != true } },
            sessions = sessionStateStore,
        )

    // Guarded by queue. Set by a force that lands while ops are out of the queue executing.
    private var forcedDuringExecute = false

    // Guarded by queue. Sessions requests skip HttpClient's app-wide Retry-After, so the queue holds
    // them all until it passes. Unlike retryAt, a force doesn't end it.
    private var sessionsRetryAfterUntil = 0L

    // When true, processQueueForever may start HTTP while the app is backgrounded because
    // SyncJobService is holding the process via backgroundRun().
    private val backgroundExecutionHold = AtomicBoolean(false)
    private val drainLock = Any()

    // Guarded by drainLock. Set while an HTTP execution is on the wire so backgroundRun can wait for it.
    private var inFlightExecution: CompletableDeferred<Unit>? = null
    private var drainCompletion: CompletableDeferred<Unit>? = null

    // Defaults to foreground so tests and pre-bind startup still execute. Wired from
    // OperationRetryTrigger to the live IApplicationService.isInForeground.
    @Volatile
    private var isInForeground: () -> Boolean = { true }

    // Absent/off = legacy daemon execute. Wired from OperationRetryTrigger to
    // FeatureFlag.SDK_OPREPO_BACKGROUND_HOLD.
    @Volatile
    private var holdBackgroundHttp: () -> Boolean = { false }

    internal var jitter: () -> Double = { Random.nextDouble(MIN_JITTER, 1.0) }

    internal fun bindIsInForeground(isInForeground: () -> Boolean) {
        this.isInForeground = isInForeground
    }

    internal fun bindHoldBackgroundHttp(enabled: () -> Boolean) {
        this.holdBackgroundHttp = enabled
    }

    @Volatile
    private var requestBackgroundSchedule: () -> Unit = {}

    internal fun bindRequestBackgroundSchedule(request: () -> Unit) {
        this.requestBackgroundSchedule = request
    }

    // The user restored from disk at init, while its onesignalId was still local. Handed over by
    // UserSwitcher.initUser before start() and used by the first loadSavedOperations.
    @Volatile
    private var cachedLocalUser: CachedLocalUser? = null
    private val cachedLocalUserRepairRan = AtomicBoolean(false)

    override fun setCachedLocalUser(user: CachedLocalUser) {
        cachedLocalUser = user
    }

    private val initialized = CompletableDeferred<Unit>()

    override suspend fun awaitInitialized() {
        initialized.await()
    }

    // Runs after the other services so work they enqueue (such as session end) is drained.
    override val backgroundRunOrder: Int = 1

    /**
     * Ask SyncJob to wake when there is queued work. BackgroundManager clamps delays below
     * 5s up to 5s, which matches the default opRepoExecutionInterval batching window.
     * Null when [holdBackgroundHttp] is off so we do not change SyncJob scheduling.
     */
    override val scheduleBackgroundRunIn: Long?
        get() {
            if (!holdBackgroundHttp() || paused) return null
            val config = _configModelStore.model
            // getNextOps returns nothing until IV resolves and consent is settled, so a run would be a no-op.
            if (config.useIdentityVerification == JwtRequirement.UNKNOWN || config.isAwaitingConsent) return null
            val now = _time.elapsedRealtimeMillis
            val newCodePathsRun = _identityVerificationService.newCodePathsRun
            val ivBehaviorActive = _identityVerificationService.ivBehaviorActive
            return synchronized(queue) {
                if (findStartingOp(now, null, newCodePathsRun, ivBehaviorActive) != null) {
                    0L
                } else {
                    nextWakeAt(now)?.minus(now)
                }
            }
        }

    /**
     * Drain due ops while SyncJob holds the process. The forever loop is the only execute
     * path; this arms a hold, force-wakes it, and waits until it has nothing left to run.
     * No-op when [holdBackgroundHttp] is off (interface stays registered either way).
     */
    override suspend fun backgroundRun() {
        if (!holdBackgroundHttp()) return
        awaitInitialized()
        if (!hasQueuedOperations()) return

        backgroundExecutionHold.set(true)
        val finished = CompletableDeferred<Unit>()
        synchronized(drainLock) {
            drainCompletion = finished
        }
        var timedOut = false
        var inFlight: CompletableDeferred<Unit>? = null
        try {
            waiter.wake(LoopWaiterMessage(force = true))
            val timeoutMs = _configModelStore.model.opRepoAwaitTimeout
            if (withTimeoutOrNull(timeoutMs) { finished.await() } == null) {
                Logging.warn("OperationRepo.backgroundRun timed out after $timeoutMs ms")
                timedOut = true
            }
        } finally {
            synchronized(drainLock) {
                drainCompletion = null
                backgroundExecutionHold.set(false)
                inFlight = inFlightExecution
            }
            waiter.wake(LoopWaiterMessage(force = false))
        }
        // The hold is already cleared, so nothing new starts; wait for the request already on the wire.
        if (timedOut) {
            inFlight?.let { request ->
                val httpTimeoutMs = _configModelStore.model.httpTimeout.toLong()
                withTimeoutOrNull(httpTimeoutMs) { request.await() }
                    ?: Logging.warn("OperationRepo.backgroundRun: in-flight request still running after $httpTimeoutMs ms")
            }
        }
    }

    /** *** Buckets ***
     * Purpose: Bucketing is a pattern we are using to help save network
     * calls. It works together with opRepoExecutionInterval to define
     * a time window operations can be added to the bucket.
     *
     * When enqueue() is called it creates a new OperationQueueItem with it's
     * bucket = enqueueIntoBucket. Just before we start processing a bucket we
     * enqueueIntoBucket++, this ensures anything new that comes in while
     * executing doesn't cause it to skip the opRepoExecutionInterval delay.
     *
     * NOTE: Bucketing only effects the starting operation we grab.
     *       The reason is we still want getGroupableOperations() to find
     *       other operations it can execute in one go (same network call).
     *       It's more efficient overall, as it lowers the total number of
     *       network calls.
     */
    private var enqueueIntoBucket = 0
    private val executeBucket get() =
        if (enqueueIntoBucket == 0) 0 else enqueueIntoBucket - 1

    init {
        val executorsMap: MutableMap<String, IOperationExecutor> = mutableMapOf()
        for (executor in executors) {
            for (operation in executor.operations) {
                executorsMap[operation] = executor
            }
        }
        this.executorsMap = executorsMap
    }

    override fun <T : Operation> containsInstanceOf(type: KClass<T>): Boolean {
        synchronized(queue) {
            return queue.any { type.isInstance(it.operation) }
        }
    }

    override fun start() {
        paused = false
        // Wire post-HYDRATE choreography. Constructor injection of IOperationRepo into
        // IdentityVerificationService would create a cycle, so the service exposes a setter
        // that we call here.
        _identityVerificationService.setOnJwtConfigHydratedHandler { ivRequired ->
            onJwtConfigHydrated(ivRequired)
        }
        _configModelStore.subscribe(consentChangeHandler)
        // Work enqueued while saved work loads reaches the queue only after the JWT prune, so the
        // prune also keeps the user who was current when loading began, in case they log out.
        val userAtStart = identityModelStore.model.externalId
        scope.launch {
            // load saved operations first then start processing the queue to ensure correct operation order
            loadSavedOperations(userAtStart)
            processQueueForever()
        }
    }

    /**
     *  Enqueuing will be performed in a designate coroutine and may not be added instantly.
     *  This is to prevent direct enqueuing from the main thread that may cause a deadlock if loading
     *  is still in process.
     *
     *  If the enqueuing needs to be suspended, use enqueueAndWait() instead.
     */
    override fun enqueue(
        operation: Operation,
        flush: Boolean,
    ) {
        if (shouldSuppressAnonymousOp(operation)) return

        Logging.log(LogLevel.DEBUG, "OperationRepo.enqueue(operation: $operation, flush: $flush)")

        operation.id = UUID.randomUUID().toString()
        scope.launch {
            enqueueNew(OperationQueueItem(operation, bucket = enqueueIntoBucket), flush)
        }
    }

    override suspend fun enqueueAndAwaitResult(
        operation: Operation,
        flush: Boolean,
    ): OperationWaitResult {
        if (shouldSuppressAnonymousOp(operation)) return OperationWaitResult(false)

        Logging.log(LogLevel.DEBUG, "OperationRepo.enqueueAndWait(operation: $operation, force: $flush)")

        operation.id = UUID.randomUUID().toString()
        val waiter = WaiterWithValue<OperationWaitResult>()
        scope.launch {
            enqueueNew(OperationQueueItem(operation, waiter, bucket = enqueueIntoBucket), flush)
        }
        val timeoutMs = _configModelStore.model.opRepoAwaitTimeout
        return withTimeoutOrNull(timeoutMs) {
            waiter.waitForWake()
        } ?: run {
            Logging.warn("OperationRepo.enqueueAndWait timed out after $timeoutMs ms: $operation")
            OperationWaitResult(false)
        }
    }

    /**
     * Drop anonymous (externalId == null) operations at enqueue time when IV is required —
     * they cannot be authenticated and would otherwise sit in the queue forever, blocked by
     * `hasValidJwtIfRequired`. LoginUserOperation is exempt because it's enqueued
     * intentionally during logout and purged later by [removeOperationsWithoutExternalId]
     * if needed. Ops with `requiresJwt = false` are exempt since they can still execute, except a
     * session create that waits on an anonymous user or subscription that will never be created.
     * Outer-gated on `newCodePathsRun` so Phase 1 customers stay byte-for-byte
     * on the legacy enqueue path.
     */
    private fun shouldSuppressAnonymousOp(op: Operation): Boolean {
        if (!_identityVerificationService.newCodePathsRun) return false
        if (op is LoginUserOperation || !(op.requiresJwt || op.waitsForAnonymousUser)) return false
        val suppress =
            _configModelStore.model.useIdentityVerification == JwtRequirement.REQUIRED &&
                op.externalId == null
        if (suppress) {
            Logging.debug("OperationRepo: suppressing anonymous op under IV-required: $op")
        }
        return suppress
    }

    private fun enqueueNew(
        queueItem: OperationQueueItem,
        flush: Boolean,
    ) {
        val accepted =
            synchronized(queue) {
                val result = sessionQueuePolicy.onEnqueue(queue, queueItem, flush)
                dropAndWake(result.removed)
                result.accept
            }
        if (accepted) {
            internalEnqueue(queueItem, flush, true)
        } else {
            queueItem.wakeWaiters(OperationWaitResult(false))
        }
    }

    /**
     * Only used inside this class, adds OperationQueueItem to queue
     * WARNING: Never set flush=true until budget rules are added, even for internal use!
     *
     * @returns true if the OperationQueueItem was added, false if not
     */
    private fun internalEnqueue(
        queueItem: OperationQueueItem,
        flush: Boolean,
        addToStore: Boolean,
        index: Int? = null,
    ) {
        synchronized(queue) {
            val hasExisting = queue.any { it.operation.id == queueItem.operation.id }
            if (hasExisting) {
                Logging.debug("OperationRepo: internalEnqueue - operation.id: ${queueItem.operation.id} already exists in the queue.")
                return
            }

            // Dedupe LoginUserOperation by onesignalId.
            val op = queueItem.operation
            if (op is LoginUserOperation) {
                val existingInQueue =
                    queue.firstOrNull {
                        it.operation is LoginUserOperation && it.operation.onesignalId == op.onesignalId
                    }
                val existing = existingInQueue ?: inFlightLogins[op.onesignalId]
                if (existing != null) {
                    if (paused) {
                        queueItem.waiters.forEach { it.wake(OperationWaitResult(false)) }
                        if (!addToStore) {
                            _operationModelStore.remove(queueItem.operation.id)
                        }
                        return
                    }
                    // Attach waiters, or wake them if execute already finished (post-create delay).
                    if (existingInQueue != null) {
                        val existingOp = existing.operation as LoginUserOperation
                        // Preserve the anon-user conversion link if the queued op lacks it (e.g. the app repeated a login before the saved one was loaded).
                        // Skip local ids: merging one would flip canStartExecute to false and strand the op,
                        // since a local id that never hit the backend will never receive an idTranslation.
                        val incomingExistingId = op.existingOnesignalId
                        if (incomingExistingId != null &&
                            !IDManager.isLocalId(incomingExistingId) &&
                            existingOp.existingOnesignalId == null
                        ) {
                            Logging.debug("OperationRepo: internalEnqueue - merging existingOnesignalId=$incomingExistingId into queued LoginUserOperation for onesignalId: ${op.onesignalId}.")
                            existingOp.existingOnesignalId = incomingExistingId
                        } else {
                            Logging.debug("OperationRepo: internalEnqueue - LoginUserOperation for onesignalId: ${op.onesignalId} already exists in the queue.")
                        }
                        existingOp.mergeProfileFrom(op)
                    }
                    existing.attachOrWake(queueItem.waiters)
                    if (!addToStore) {
                        _operationModelStore.remove(queueItem.operation.id)
                    }
                    return
                }
            }

            if (index != null) {
                queue.add(index, queueItem)
            } else {
                queue.add(queueItem)
            }
            // Inside the lock so queue.add + store.add are atomic vs. the IO-side purge.
            if (addToStore) {
                _operationModelStore.add(queueItem.operation)
            }
        }

        if (holdBackgroundHttp() && !isInForeground()) requestBackgroundSchedule()
        waiter.wake(LoopWaiterMessage(flush, 0))
    }

    /**
     * The background processing that will never return.  This should be called on it's own
     * dedicated thread.
     */
    private suspend fun processQueueForever() {
        waitForNewOperationAndExecutionInterval()
        enqueueIntoBucket++
        while (!paused) {
            // Do not start HTTP on the daemon thread while backgrounded unless SyncJob holds us.
            val ops = if (awaitExecutionAllowedIfNeeded()) takeOpsForExecution() else null
            if (ops != null) {
                executeTracked(ops)
                // Allows for any subsequent operations (beyond the first one
                // that woke us) to be enqueued before we pull from the queue.
                delay(_configModelStore.model.opRepoPostWakeDelay)
            } else {
                completeDrainIfRequested()
                waitForNewOperationAndExecutionInterval()
                enqueueIntoBucket++
            }
        }
        Logging.debug("OperationRepo is paused")
    }

    /**
     * Checks the gate and dequeues in one step, so backgroundRun either sees the request
     * started here or the gate is already closed. Null when the gate is closed or nothing can run.
     */
    private fun takeOpsForExecution(): List<OperationQueueItem>? {
        val ops =
            synchronized(drainLock) {
                if (!isExecutionAllowed()) return null
                getNextOps(executeBucket)?.also { inFlightExecution = CompletableDeferred() }
            }
        if (Logging.atLogLevel(LogLevel.DEBUG)) {
            val queueSnapshotForLogging = synchronized(queue) { queue.toList() }
            Logging.debug("processQueueForever:ops:\n$ops\nqueue(${queueSnapshotForLogging.size}):\n$queueSnapshotForLogging")
        }
        return ops
    }

    private suspend fun executeTracked(ops: List<OperationQueueItem>) {
        try {
            executeOperations(ops)
        } finally {
            synchronized(drainLock) {
                inFlightExecution?.complete(Unit)
                inFlightExecution = null
            }
        }
    }

    private fun isExecutionAllowed(): Boolean {
        if (!holdBackgroundHttp()) return true
        return isInForeground() || backgroundExecutionHold.get()
    }

    private fun hasQueuedOperations(): Boolean {
        return synchronized(queue) { queue.isNotEmpty() }
    }

    private fun isDrainRequested(): Boolean {
        return synchronized(drainLock) { drainCompletion != null }
    }

    /**
     * @return false when backgrounded with nothing to run, so the caller should wait for work.
     */
    private suspend fun awaitExecutionAllowedIfNeeded(): Boolean {
        if (!isExecutionAllowed()) {
            if (!hasQueuedOperations() && !isDrainRequested()) return false
            while (!isExecutionAllowed()) {
                // Ask again on each wake. The first ask can be a no-op while IV or consent is unresolved.
                requestBackgroundSchedule()
                waiter.waitForWake()
            }
            // Ops enqueued while parked took the current bucket; open a new one so they run now.
            enqueueIntoBucket++
        }
        return true
    }

    private fun completeDrainIfRequested() {
        val waiter =
            synchronized(drainLock) {
                val current = drainCompletion
                drainCompletion = null
                current
            }
        waiter?.complete(Unit)
    }

    // Use wake(false), not forceExecuteOperations(), so retry backoffs and
    // batching waits still hold.
    private val consentChangeHandler =
        object : ISingletonModelStoreChangeHandler<ConfigModel> {
            override fun onModelReplaced(
                model: ConfigModel,
                tag: String,
            ) {
                // A HYDRATE releases the queue through onJwtConfigHydrated.
            }

            override fun onModelUpdated(
                args: ModelChangedArgs,
                tag: String,
            ) {
                if (_configModelStore.model.didConsentWaitEnd(args)) {
                    waiter.wake(LoopWaiterMessage(false))
                    // A consent wake does not schedule a SyncJob. Backgrounded work stays parked without one.
                    if (holdBackgroundHttp() && !isInForeground() && hasQueuedOperations()) {
                        requestBackgroundSchedule()
                    }
                }
            }
        }

    override fun forceExecuteOperations() {
        val now = _time.elapsedRealtimeMillis
        val endedWait =
            synchronized(queue) {
                forcedDuringExecute = true
                val backedOff = queue.filter { it.retryAt > now }
                backedOff.forEach { it.retryAt = 0 }
                backedOff.isNotEmpty()
            }
        // Skip the batching wait only when a retry was actually held back.
        waiter.wake(LoopWaiterMessage(endedWait))
    }

    /**
     * Drops queued operations whose externalId is null and that require a JWT, or that wait for an
     * anonymous user, which is never created under IV. Called by the IV-aware HYDRATE
     * choreography in [OperationRepoIvExtensions] when `jwt_required` becomes REQUIRED
     * to evict anon ops that can no longer execute.
     */
    internal fun removeOperationsWithoutExternalId() {
        val removedIds: List<String> =
            synchronized(queue) {
                val unsendable = queue.filter { it.operation.externalId == null && (it.operation.requiresJwt || it.operation.waitsForAnonymousUser) }
                queue.removeAll(unsendable)
                val anonymous = unsendable + unsendable.flatMap { sessionQueuePolicy.onDropped(queue, it.operation) }
                anonymous.forEach { it.wakeWaiters(OperationWaitResult(false)) }
                // IV=ON never transfers anonymous state; clear existingOnesignalId so the
                // executor takes the createUser (upsert) path. The merge-anon-into-identified
                // path can't dispatch under IV — anon user creation requires a JWT-less call
                // the backend rejects — and a stale local-id existingOnesignalId would leave
                // canStartExecute=false forever, deadlocking the queue.
                queue.forEach { item ->
                    val op = item.operation
                    if (op is LoginUserOperation && op.existingOnesignalId != null) {
                        Logging.debug("OperationRepo: cleared existingOnesignalId on LoginUserOperation (was ${op.existingOnesignalId})")
                        op.existingOnesignalId = null
                    }
                }
                Logging.debug("OperationRepo: removeOperationsWithoutExternalId removed ${anonymous.size} of ${anonymous.size + queue.size} operations")
                anonymous.map { it.operation.id }
            }
        // Persistent store removal outside the queue lock; ModelStore has its own locking.
        removedIds.forEach { _operationModelStore.remove(it) }
    }

    // Session ops take no JWT, but a create can't be sent until its user and subscription exist.
    private val Operation.waitsForAnonymousUser: Boolean
        get() = this is CreateSessionOperation && (IDManager.isLocalId(onesignalId) || IDManager.isLocalId(subscriptionId))

    /**
     * Post-HYDRATE maintenance: scheduled on IO so it runs *after* `loadSavedOperations`
     * populates the queue (fix for an earlier race where the purge ran against an empty
     * in-memory queue on cold start). Force-execute always fires to release the pre-HYDRATE
     * deferral in [getNextOps]. Invoked via the handler registered in [start].
     */
    internal fun onJwtConfigHydrated(ivRequired: Boolean) {
        suspendifyOnIO {
            awaitInitialized()
            if (ivRequired) {
                removeOperationsWithoutExternalId()
            }
            forceExecuteOperations()
        }
    }

    /**
     *  Waits until a new operation is enqueued, then wait an additional
     *  amount of time afterwards, so operations can be grouped/batched.
     *  NOTE: Any operations that are enqueued while waiting here causes
     *        the wait timer to restart over. This is intentional, we
     *        are basically wait for "the dust to settle" / "the water
     *        is calm" to ensure the app is done making updates.
     *  FUTURE: Highly recommend not removing this "the dust to settle"
     *          logic, as it ensures any app stuck in a loop can't
     *          cause continuous network requests. If the delay is too
     *          long for legitimate use-cases then allow tweaking the
     *          opRepoExecutionInterval value or allow commitNow()
     *          with a budget.
     */
    private suspend fun waitForNewOperationAndExecutionInterval() {
        // 1. Wait for an operation to be enqueued, or for a backed-off one to become ready
        val untilNextRetry = msUntilNextRetry()
        var wakeMessage =
            if (untilNextRetry == null) {
                waiter.waitForWake()
            } else {
                withTimeoutOrNull(untilNextRetry) { waiter.waitForWake() } ?: LoopWaiterMessage(true)
            }

        // 2. Now wait opRepoExecutionInterval, restart the wait
        //    time everytime something new is enqueued, to ensure
        //    the dust has settled.
        var remainingTime = _configModelStore.model.opRepoExecutionInterval - wakeMessage.previousWaitedTime
        while (!wakeMessage.force) {
            val waitedTheFullTime =
                withTimeoutOrNull(remainingTime) {
                    wakeMessage = waiter.waitForWake()
                } == null
            if (waitedTheFullTime) break
            remainingTime = _configModelStore.model.opRepoExecutionInterval
        }
    }

    internal suspend fun executeOperations(ops: List<OperationQueueItem>) {
        try {
            val startingOp = ops.first()
            val executor =
                executorsMap[startingOp.operation.name]
                    ?: throw Exception("Could not find executor for operation ${startingOp.operation.name}")

            val operations = ops.map { it.operation }
            // The token the executor signs with, so a 401 that comes back after the app stored
            // a newer one doesn't discard it.
            val signedWithJwt = startingOp.operation.externalId?.let { _jwtTokenStore.getJwt(it) }
            val response = executor.execute(operations)

            Logging.debug("OperationRepo: execute response = ${response.result}")

            // if the execution resulted in ID translations, run through the queue so they pick it up.
            // We also run through the ops just executed in case they are re-added to the queue.
            if (response.idTranslations != null) {
                ops.forEach { it.operation.translateIds(response.idTranslations) }
                synchronized(queue) {
                    queue.forEach { it.operation.translateIds(response.idTranslations) }
                    sessionQueuePolicy.recordTranslations(response.idTranslations)
                }
                response.idTranslations.values.forEach { _newRecordState.add(it) }
            }

            when (response.result) {
                ExecutionResult.SUCCESS -> {
                    // on success we remove the operation from the store and wake any waiters
                    ops.forEach { _operationModelStore.remove(it.operation.id) }
                    ops.forEach { it.wakeWaiters(response.toWaitResult(true)) }
                }
                ExecutionResult.FAIL_UNAUTHORIZED -> {
                    // Outer gate: dispatch to IV extension only on new code paths.
                    val handled =
                        _identityVerificationService.newCodePathsRun &&
                            handleFailUnauthorized(
                                startingOp,
                                ops,
                                _jwtTokenStore,
                                signedWithJwt,
                                _identityVerificationService.ivBehaviorActive,
                                response,
                            )
                    if (!handled) {
                        // IV inactive or anon op: drop and wake waiters, matching FAIL_NORETRY.
                        Logging.warn("Operation execution failed without retry: $operations")
                        dropAndWake(ops, response)
                    }
                }
                ExecutionResult.FAIL_NORETRY,
                ExecutionResult.FAIL_CONFLICT,
                -> {
                    Logging.warn("Operation execution failed without retry: $operations")
                    // Login 4xx is terminal for login only. Grouped push create/transfer stay queued
                    // so a later successful login can translate their local onesignalId.
                    val followers = ops.filter { it != startingOp }
                    if (startingOp.operation is LoginUserOperation && followers.isNotEmpty()) {
                        _operationModelStore.remove(startingOp.operation.id)
                        synchronized(queue) {
                            followers.reversed().forEach { queue.add(0, it) }
                        }
                        startingOp.wakeWaiters(response.toWaitResult(false))
                    } else {
                        dropAndWake(ops, response)
                    }
                }
                ExecutionResult.SUCCESS_STARTING_ONLY -> {
                    // remove the starting operation from the store and wake any waiters, then
                    // add back all but the starting op to the front of the queue to be re-executed
                    _operationModelStore.remove(startingOp.operation.id)
                    startingOp.wakeWaiters(response.toWaitResult(true))
                    synchronized(queue) {
                        ops.filter { it != startingOp }.reversed().forEach { queue.add(0, it) }
                    }
                }
                ExecutionResult.FAIL_RETRY -> {
                    Logging.info("Operation execution failed, retrying: $operations")
                    // Re-queue at the front with a wait on these records only. Other records keep
                    // going, though a Retry-After holds every request, or every sessions request.
                    val now = _time.elapsedRealtimeMillis
                    val config = _configModelStore.model
                    val retryAfterMs = min(TimeUnit.SECONDS.toMillis((response.retryAfterSeconds ?: 0).toLong()), config.maxRetryAfter)
                    ops.forEach { it.retries++ }
                    // One wait for the whole batch so it retries as a single request.
                    val retries = ops.maxOf { it.retries }
                    val exponential = config.opRepoBaseFailRetryBackoff shl min(retries - 1, MAX_BACKOFF_DOUBLINGS)
                    val backoffMs = (min(exponential, config.opRepoMaxFailRetryBackoff) * jitter()).toLong()
                    synchronized(queue) {
                        // A force that arrived mid-request would otherwise be lost to the new backoff.
                        val delayMs = if (forcedDuringExecute) 0L else max(backoffMs, retryAfterMs)
                        if (retryAfterMs > 0 && startingOp.operation.isSessionOperation) {
                            sessionsRetryAfterUntil = max(sessionsRetryAfterUntil, now + retryAfterMs)
                        }
                        Logging.debug("OperationRepo: retry #$retries of $operations in $delayMs ms (backoff: $backoffMs ms, Retry-After: $retryAfterMs ms)")
                        ops.reversed().forEach {
                            it.retryAt = if (delayMs > 0) now + delayMs else 0
                            queue.add(0, it)
                        }
                    }
                }
                ExecutionResult.FAIL_PAUSE_OPREPO -> {
                    Logging.error("Operation execution failed with eventual retry, pausing the operation repo: $operations")
                    // keep the failed operation and pause the operation repo from executing
                    paused = true
                    // Unblock any enqueueAndWait callers so loginSuspend doesn't hang.
                    ops.forEach { it.wakeWaiters(response.toWaitResult(false)) }
                    // Re-queue with waiter = null: the operation is preserved for retry
                    // on next cold start, but the original waiter is detached since it
                    // was already woken above.
                    synchronized(queue) {
                        ops.reversed().forEach {
                            queue.add(0, OperationQueueItem(it.operation, waiter = null, bucket = it.bucket, retries = it.retries))
                        }
                    }
                }
            }

            // if there are operations provided on the result, we need to enqueue them at the
            // beginning of the queue.
            if (response.operations != null) {
                synchronized(queue) {
                    for (op in response.operations.reversed()) {
                        op.id = UUID.randomUUID().toString()
                        val queueItem = OperationQueueItem(op, bucket = 0)
                        queue.add(0, queueItem)
                        _operationModelStore.add(0, queueItem.operation)
                    }
                }
            }

            if (response.idTranslations != null) {
                val postCreateDelay = _configModelStore.model.opRepoPostCreateDelay
                // A new session's only dependents are its updates, which NewRecordsState holds back,
                // so only the wake is delayed.
                if (ops.all { it.operation is CreateSessionOperation }) {
                    scope.launch { delayForPostCreate(postCreateDelay) }
                } else {
                    delayForPostCreate(postCreateDelay)
                }
            }
        } catch (e: Throwable) {
            Logging.log(LogLevel.ERROR, "Error attempting to execute operation: $ops", e)
            dropAndWake(ops)
        } finally {
            synchronized(queue) {
                ops.forEach { item ->
                    val login = item.operation as? LoginUserOperation ?: return@forEach
                    inFlightLogins.remove(login.onesignalId)
                }
            }
        }
    }

    /** Drop ops from the persistent store and wake any waiters with failure. */
    private fun dropAndWake(
        ops: List<OperationQueueItem>,
        response: ExecutionResponse? = null,
    ) {
        // Record a dropped create before removing it from the store, so a kill in between can't resend it.
        val orphans = synchronized(queue) { ops.flatMap { sessionQueuePolicy.onDropped(queue, it.operation) } }
        ops.forEach { _operationModelStore.remove(it.operation.id) }
        ops.forEach { it.wakeWaiters(response.toWaitResult(false)) }
        if (orphans.isNotEmpty()) dropAndWake(orphans)
    }

    /**
     * Stall processing the queue so the backend's DB has to time
     * reflect the change before we do any other operations to it.
     * NOTE: Future: We could run this logic in a
     * coroutineScope.launch() block so other operations not
     * effecting this these id's can still be done in parallel,
     * however other parts of the system don't currently account
     * for this so this is not safe to do.
     */
    suspend fun delayForPostCreate(postCreateDelay: Long) {
        delay(postCreateDelay)
        synchronized(queue) {
            if (queue.isNotEmpty()) waiter.wake(LoopWaiterMessage(false, postCreateDelay))
        }
    }

    internal fun getNextOps(bucketFilter: Int): List<OperationQueueItem>? {
        // Pre-HYDRATE deferral: wait until we know whether IV is required before dispatching
        // any op, otherwise we could send an unsigned request when the customer has IV enabled.
        // `isInitializedWithRemote` would be wrong here: pre-IV SDKs persisted it as `true`
        // without ever reading `jwt_required`, so cached config from an upgrade looks
        // "initialized" while `useIdentityVerification` is still UNKNOWN. Gating on UNKNOWN
        // directly is correct because the IV-aware backend ships alongside this SDK — every
        // successful HYDRATE will populate the field with REQUIRED or NOT_REQUIRED.
        val config = _configModelStore.model
        if (config.useIdentityVerification == JwtRequirement.UNKNOWN || config.isAwaitingConsent) {
            return null
        }

        // Snapshot gate state once per pass so all queue items see the same IV view.
        val newCodePathsRun = _identityVerificationService.newCodePathsRun
        val ivBehaviorActive = _identityVerificationService.ivBehaviorActive
        val now = _time.elapsedRealtimeMillis
        return synchronized(queue) {
            val startingOp = findStartingOp(now, bucketFilter, newCodePathsRun, ivBehaviorActive)

            if (startingOp != null) {
                queue.remove(startingOp)
                forcedDuringExecute = false
                val grouped = getGroupableOperations(startingOp, now)
                grouped.forEach { item ->
                    val login = item.operation as? LoginUserOperation ?: return@forEach
                    inFlightLogins[login.onesignalId] = item
                }
                grouped
            } else {
                null
            }
        }
    }

    /**
     * The starting-op rule shared by [getNextOps] and [scheduleBackgroundRunIn]. Pass a null
     * [bucketFilter] to ignore buckets. THIS SHOULD BE CALLED WHILE THE QUEUE IS SYNCHRONIZED!!
     */
    private fun findStartingOp(
        now: Long,
        bucketFilter: Int?,
        newCodePathsRun: Boolean,
        ivBehaviorActive: Boolean,
    ): OperationQueueItem? {
        // An op must not overtake an earlier op on the same record that is waiting to retry.
        val waitingRecords = mutableSetOf<String>()
        val sessionsHeld = sessionsRetryAfterUntil > now
        return queue.firstOrNull {
            if (sessionsHeld && it.operation.isSessionOperation) return@firstOrNull false
            if (it.retryAt > now) {
                waitingRecords.add(it.operation.applyToRecordId)
                return@firstOrNull false
            }
            it.operation.applyToRecordId !in waitingRecords &&
                it.operation.canStartExecute &&
                _newRecordState.canAccess(it.operation.applyToRecordId) &&
                (bucketFilter == null || it.bucket <= bucketFilter) &&
                // Outer gate: skip IV JWT check entirely on old code path.
                (!newCodePathsRun || hasValidJwtIfRequired(_jwtTokenStore, it.operation, ivBehaviorActive))
        }
    }

    /**
     * Given a starting operation, find and remove from the queue all other operations that
     * can be executed along with the starting operation.  The full list of operations, with
     * the starting operation being first, will be returned.
     *
     * THIS SHOULD BE CALLED WHILE THE QUEUE IS SYNCHRONIZED!!
     */
    private fun getGroupableOperations(
        startingOp: OperationQueueItem,
        now: Long,
    ): List<OperationQueueItem> {
        val ops = mutableListOf(startingOp)

        if (startingOp.operation.groupComparisonType == GroupComparisonType.NONE) {
            return ops
        }

        val startingKey =
            if (startingOp.operation.groupComparisonType == GroupComparisonType.CREATE) {
                startingOp.operation.createComparisonKey
            } else {
                startingOp.operation.modifyComparisonKey
            }

        val waitingRecords = mutableSetOf<String>()
        for (item in queue.toList()) {
            if (item.retryAt > now) {
                waitingRecords.add(item.operation.applyToRecordId)
                continue
            }

            val itemKey =
                if (startingOp.operation.groupComparisonType == GroupComparisonType.CREATE) {
                    item.operation.createComparisonKey
                } else {
                    item.operation.modifyComparisonKey
                }

            if (itemKey == "" && startingKey == "") {
                throw Exception("Both comparison keys can not be blank!")
            }

            if (itemKey == startingKey &&
                _newRecordState.canAccess(item.operation.applyToRecordId) &&
                item.operation.applyToRecordId !in waitingRecords
            ) {
                queue.remove(item)
                ops.add(item)
            }
        }

        return ops
    }

    private fun msUntilNextRetry(): Long? {
        val now = _time.elapsedRealtimeMillis
        return synchronized(queue) {
            nextWakeAt(now)?.let { it - now }
        }
    }

    /** When the next held op may run, or null if none is held. THIS SHOULD BE CALLED WHILE THE QUEUE IS SYNCHRONIZED!! */
    private fun nextWakeAt(now: Long): Long? {
        val sessionsHold = sessionsRetryAfterUntil.takeIf { it > now && queue.any { item -> item.operation.isSessionOperation } }
        return (queue.map { it.retryAt } + listOfNotNull(sessionsHold)).filter { it > now }.minOrNull()
    }

    override fun hasSessionCreate(localSessionId: String): Boolean =
        synchronized(queue) {
            // Session state loads with its store, so a sent or dropped create is known before saved operations load.
            sessionQueuePolicy.isCreateDone(localSessionId) ||
                (initialized.isCompleted && _operationModelStore.list().any { (it as? CreateSessionOperation)?.localSessionId == localSessionId })
        }

    /**
     * Load saved operations from preference service and add them into the queue
     * NOTE: Sometimes the loading might take longer than expected due to I/O reads from disk,
     *       so always ensure this is call off the main thread.
     */
    internal fun loadSavedOperations(userAtStart: String? = null) {
        // Whatever is queued before the load was enqueued in this process. The load puts the
        // operations saved by earlier processes in front of it.
        val enqueuedThisProcess = synchronized(queue) { queue.map { it.operation }.toSet() }
        _operationModelStore.loadOperations()
        for (operation in _operationModelStore.list().reversed()) {
            internalEnqueue(
                OperationQueueItem(operation, bucket = enqueueIntoBucket),
                flush = false,
                addToStore = false,
                index = 0,
            )
        }
        repairCachedLocalUserOnce(enqueuedThisProcess)
        // After the repair, which can queue work for a user the app has logged out since init.
        pruneJwtsWithoutWork(userAtStart)
        initialized.complete(Unit)
    }

    /**
     * Runs the cached user repair on the first load of the process, after the saved operations are
     * queued and before any of them executes. A failure is logged and the queue starts as it was
     * loaded. This scope has no exception handler, so a throw here would crash every cold start.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun repairCachedLocalUserOnce(enqueuedThisProcess: Set<Operation>) {
        val firstLoad = cachedLocalUserRepairRan.compareAndSet(false, true)
        val user = cachedLocalUser
        cachedLocalUser = null
        if (!firstLoad || user == null) return

        val repaired =
            try {
                synchronized(queue) {
                    repairCachedLocalUser(
                        user,
                        enqueuedThisProcess,
                        _operationModelStore,
                        _configModelStore.model.useIdentityVerification,
                        enqueueIntoBucket,
                    )
                }
            } catch (e: Exception) {
                Logging.error("OperationRepo: could not repair the cached user ${user.onesignalId}", e)
                false
            }
        if (repaired) {
            // The repair does not go through internalEnqueue, so wake the loop the way it does.
            if (holdBackgroundHttp() && !isInForeground()) requestBackgroundSchedule()
            waiter.wake(LoopWaiterMessage(false, 0))
        }
    }

    // Only the current user and users with work can still sign a request. Runs before the queue
    // starts, so no op has been taken off it to execute yet.
    private fun pruneJwtsWithoutWork(userAtStart: String?) {
        val keep = synchronized(queue) { queue.mapNotNullTo(mutableSetOf()) { it.operation.externalId } }
        userAtStart?.let { keep.add(it) }
        identityModelStore.model.externalId?.let { keep.add(it) }
        _jwtTokenStore.pruneToExternalIds(keep)
    }

    companion object {
        private const val MIN_JITTER = 0.5

        // Keeps the shift from overflowing; the backoff is capped long before this.
        private const val MAX_BACKOFF_DOUBLINGS = 20
    }
}
