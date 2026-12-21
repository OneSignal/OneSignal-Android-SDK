package com.onesignal.core.internal.operations

import com.onesignal.OneSignalUserProfile
import com.onesignal.common.threading.Waiter
import com.onesignal.common.threading.WaiterWithValue
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.operations.impl.OperationModelStore
import com.onesignal.core.internal.operations.impl.OperationRepo
import com.onesignal.core.internal.operations.impl.OperationRepo.OperationQueueItem
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.CoreInternalMocks
import com.onesignal.mocks.MockHelper
import com.onesignal.mocks.MockPreferencesService
import com.onesignal.session.internal.session.operations.SessionStateModelStore
import com.onesignal.user.internal.jwt.JwtRequirement
import com.onesignal.user.internal.jwt.JwtTokenStore
import com.onesignal.user.internal.operations.CreateSubscriptionOperation
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getNewRecordState
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.operations.impl.executors.LoginUserOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.SubscriptionOperationExecutor
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.CapturingSlot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

// Mocks used by every test in this file
private class Mocks(
    val configModelStore: ConfigModelStore =
        MockHelper.configModelStore {
            // Default to "post-HYDRATE" so the pre-HYDRATE deferral doesn't hold up
            // tests that aren't exercising that path.
            it.isInitializedWithRemote = true
            it.useIdentityVerification = JwtRequirement.NOT_REQUIRED
        },
) {

    val operationModelStore: OperationModelStore =
        run {
            val operationStoreList = mutableListOf<Operation>()
            val mockOperationModelStore = mockk<OperationModelStore>()
            every { mockOperationModelStore.loadOperations() } just runs
            every { mockOperationModelStore.list() } answers { operationStoreList.toList() }
            every { mockOperationModelStore.add(any()) } answers { operationStoreList.add(firstArg<Operation>()) }
            every { mockOperationModelStore.remove(any()) } answers {
                val id = firstArg<String>()
                val op = operationStoreList.firstOrNull { it.id == id }
                operationStoreList.remove(op)
            }
            mockOperationModelStore
        }

    val executor: IOperationExecutor =
        run {
            val mockExecutor = mockk<IOperationExecutor>()
            every { mockExecutor.operations } returns listOf("DUMMY_OPERATION")
            coEvery { mockExecutor.execute(any()) } returns ExecutionResponse(ExecutionResult.SUCCESS)
            mockExecutor
        }

    // Exposed so a test can store tokens as a previous session; the store reads it on first use.
    val jwtPrefs = MockPreferencesService()
    val jwtTokenStore: JwtTokenStore = JwtTokenStore(jwtPrefs)

    val identityModelStore = MockHelper.identityModelStore()

    var identityVerificationService = CoreInternalMocks.identityVerificationService()

    val inForeground = AtomicBoolean(true)
    val holdBackgroundHttp = AtomicBoolean(false)

    val operationRepo: OperationRepo by lazy {
        spyk(
            OperationRepo(
                listOf(executor),
                operationModelStore,
                configModelStore,
                MockHelper.systemTime(),
                getNewRecordState(configModelStore),
                jwtTokenStore,
                identityVerificationService,
                identityModelStore,
                SessionStateModelStore(MockPreferencesService()),
            ),
            recordPrivateCalls = true,
        ).also {
            it.bindIsInForeground { inForeground.get() }
            it.bindHoldBackgroundHttp { holdBackgroundHttp.get() }
        }
    }
}

class OperationRepoTests : FunSpec({

    beforeAny {
        Logging.logLevel = LogLevel.NONE
    }

    test("ensure loading in the background thread does not block enqueue") {
        // Given
        val prefs = MockPreferencesService()
        val mocks = Mocks()
        val operationModelStore: OperationModelStore = spyk(OperationModelStore(prefs))
        val operationRepo =
            spyk(
                OperationRepo(
                    listOf(mocks.executor),
                    operationModelStore,
                    mocks.configModelStore,
                    MockHelper.systemTime(),
                    getNewRecordState(mocks.configModelStore),
                    JwtTokenStore(MockPreferencesService()),
                    CoreInternalMocks.identityVerificationService(),
                    MockHelper.identityModelStore(),
                    SessionStateModelStore(MockPreferencesService()),
                ),
            )

        val cachedOperation = LoginUserOperation("appId", "cached-onesignal-id", null, null)
        val newOperation = LoginUserOperation("appId", "new-onesignal-id", null, null)
        val jsonArray = JSONArray()

        // cache the operation
        jsonArray.put(cachedOperation.toJSON())
        prefs.saveString(PreferenceStores.ONESIGNAL, PreferenceOneSignalKeys.MODEL_STORE_PREFIX + "operations", jsonArray.toString())

        cachedOperation.id = UUID.randomUUID().toString()
        newOperation.id = UUID.randomUUID().toString()
        val storeWaiter = Waiter()
        every { operationModelStore.create(any()) } answers {
            runBlocking { storeWaiter.waitForWake() }
            cachedOperation
        }

        // simulate a background thread to load operations
        val backgroundThread =
            Thread {
                operationRepo.loadSavedOperations()
            }

        val mainThread =
            Thread {
                operationRepo.enqueue(newOperation)
            }

        // When
        backgroundThread.start()
        mainThread.start()

        // Then
        // insertion from the main thread is done without blocking
        mainThread.join()
        storeWaiter.wake()

        // after loading is completed, the cached operation should be at the beginning of the queue
        backgroundThread.join()
        operationRepo.queue.size shouldBe 2
        operationRepo.queue.first().operation shouldBe cachedOperation
    }

    test("enqueue dedupes LoginUserOperation for same onesignalId and merges existingOnesignalId") {
        // First seen as a race with the RecoverFromDroppedLoginBug service, which SDK-5776
        // removed. It still happens when the app repeats a login before the saved one is
        // loaded. A login op (existingOnesignalId=null) is already queued; the incoming
        // op for the same user carries the anon UUID needed for conversion.
        // Dedup must merge the incoming existingOnesignalId into the queued op
        // and transfer the waiter so the caller receives the real result.
        val mocks = Mocks()
        val operationRepo = mocks.operationRepo

        val queuedOp = LoginUserOperation("appId", "local-new", "alice", null)
        queuedOp.id = UUID.randomUUID().toString()
        synchronized(operationRepo.queue) {
            operationRepo.queue.add(OperationQueueItem(queuedOp, bucket = 0))
        }

        val incomingOp = LoginUserOperation("appId", "local-new", "alice", "anon-uuid")

        // When — enqueue the incoming op (simulates enqueueLogin landing after recovery)
        operationRepo.enqueue(incomingOp)
        mocks.waitForInternalEnqueue()

        // Then — queue has only the original op, with merged existingOnesignalId
        operationRepo.queue.size shouldBe 1
        val merged = operationRepo.queue.first().operation as LoginUserOperation
        merged.onesignalId shouldBe "local-new"
        merged.existingOnesignalId shouldBe "anon-uuid"
    }

    test("enqueue dedupes LoginUserOperation for same onesignalId and merges profile fields") {
        val mocks = Mocks()
        val operationRepo = mocks.operationRepo

        val queuedOp = LoginUserOperation("appId", "local-new", "alice", null)
        queuedOp.id = UUID.randomUUID().toString()
        synchronized(operationRepo.queue) {
            operationRepo.queue.add(OperationQueueItem(queuedOp, bucket = 0))
        }

        val incomingOp =
            LoginUserOperation(
                "appId",
                "local-new",
                "alice",
                null,
                OneSignalUserProfile(
                    email = "a@b.com",
                    tags = mapOf("plan" to "pro"),
                ),
            )

        operationRepo.enqueue(incomingOp)
        mocks.waitForInternalEnqueue()

        operationRepo.queue.size shouldBe 1
        val merged = operationRepo.queue.first().operation as LoginUserOperation
        merged.email shouldBe "a@b.com"
        merged.tags shouldBe mapOf("plan" to "pro")
    }

    test("enqueue dedupe last-write-wins for incoming email and phone") {
        val mocks = Mocks()
        val operationRepo = mocks.operationRepo

        val queuedOp =
            LoginUserOperation(
                "appId",
                "local-new",
                "alice",
                null,
                OneSignalUserProfile(email = "first@b.com", sms = "+15555550100"),
            )
        queuedOp.id = UUID.randomUUID().toString()
        synchronized(operationRepo.queue) {
            operationRepo.queue.add(OperationQueueItem(queuedOp, bucket = 0))
        }

        val incomingOp =
            LoginUserOperation(
                "appId",
                "local-new",
                "alice",
                null,
                OneSignalUserProfile(email = "second@b.com", sms = "+15555550999"),
            )

        operationRepo.enqueue(incomingOp)
        mocks.waitForInternalEnqueue()

        val merged = operationRepo.queue.first().operation as LoginUserOperation
        merged.email shouldBe "second@b.com"
        merged.sms shouldBe "+15555550999"
    }

    test("enqueue dedupe does not merge a local existingOnesignalId onto the queued op") {
        // Regression: when upgrading from 5.0.0-5.1.7, an anon user's backend-create
        // may have been dropped, so its onesignalId is still "local-". If a login with no
        // existingOnesignalId is queued first (canStartExecute=true), we must NOT
        // overwrite it with the incoming op's local existingOnesignalId. Doing so flips
        // canStartExecute to false and strands the op forever (the local id will never
        // receive an idTranslation). That first login came from the RecoverFromDroppedLoginBug
        // service when this was written. Since SDK-5776 it is the app repeating a login before
        // the saved one is loaded.
        val mocks = Mocks()
        val operationRepo = mocks.operationRepo

        val queuedOp = LoginUserOperation("appId", "local-new", "alice", null)
        queuedOp.id = UUID.randomUUID().toString()
        synchronized(operationRepo.queue) {
            operationRepo.queue.add(OperationQueueItem(queuedOp, bucket = 0))
        }

        val incomingOp = LoginUserOperation("appId", "local-new", "alice", "local-anon")

        // When
        operationRepo.enqueue(incomingOp)
        mocks.waitForInternalEnqueue()

        // Then — queue still has one op, existingOnesignalId stays null (canStartExecute stays true)
        operationRepo.queue.size shouldBe 1
        val survivor = operationRepo.queue.first().operation as LoginUserOperation
        survivor.existingOnesignalId shouldBe null
        survivor.canStartExecute shouldBe true
    }

    test("enqueue dedupe wakes both queued and incoming enqueueAndWait callers on SUCCESS") {
        val mocks = Mocks()
        val opRepo = mocks.operationRepo
        val executeOperationsCall = mockExecuteOperations(opRepo)

        val queuedOp = LoginUserOperation("appId", "alice", "ext", "anon-uuid")
        val incomingOp = LoginUserOperation("appId", "alice", "ext", "anon-uuid")

        val queuedDone = WaiterWithValue<Boolean>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            queuedDone.wake(opRepo.enqueueAndWait(queuedOp))
        }
        mocks.waitForInternalEnqueue()

        val incomingDone = WaiterWithValue<Boolean>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            incomingDone.wake(opRepo.enqueueAndWait(incomingOp))
        }
        mocks.waitForInternalEnqueue()

        opRepo.start()
        executeOperationsCall.waitForWake()
        val incomingResult = withTimeout(1_000) { incomingDone.waitForWake() }
        val queuedResult = withTimeout(1_000) { queuedDone.waitForWake() }

        incomingResult shouldBe true
        queuedResult shouldBe true
    }

    test("enqueue dedupe wakes both waiters with the real FAIL_NORETRY result") {
        val mocks = Mocks()
        val opRepo = mocks.operationRepo
        val executeOperationsCall = mockExecuteOperations(opRepo, OperationWaitResult(false, 400, "bad phone"))

        val queuedOp = LoginUserOperation("appId", "alice", "ext", null, OneSignalUserProfile(sms = "+1"))
        val incomingOp = LoginUserOperation("appId", "alice", "ext", null, OneSignalUserProfile(email = "a@b.com"))

        val queuedDone = WaiterWithValue<OperationWaitResult>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            queuedDone.wake(opRepo.enqueueAndAwaitResult(queuedOp))
        }
        mocks.waitForInternalEnqueue()

        val incomingDone = WaiterWithValue<OperationWaitResult>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            incomingDone.wake(opRepo.enqueueAndAwaitResult(incomingOp))
        }
        mocks.waitForInternalEnqueue()

        opRepo.start()
        executeOperationsCall.waitForWake()
        val incomingResult = withTimeout(1_000) { incomingDone.waitForWake() }
        val queuedResult = withTimeout(1_000) { queuedDone.waitForWake() }

        incomingResult.success shouldBe false
        incomingResult.httpStatusCode shouldBe 400
        queuedResult.success shouldBe false
        queuedResult.httpStatusCode shouldBe 400
    }

    test("FAIL_NORETRY on login keeps grouped create-subscription in the queue") {
        val mocks = Mocks()
        every { mocks.executor.operations } returns
            listOf(
                LoginUserOperationExecutor.LOGIN_USER,
                SubscriptionOperationExecutor.CREATE_SUBSCRIPTION,
            )
        coEvery { mocks.executor.execute(any()) } returns
            ExecutionResponse(ExecutionResult.FAIL_NORETRY, httpStatusCode = 400)

        val opRepo = mocks.operationRepo
        val loginOp = LoginUserOperation("appId", "local-alice", "alice", null)
        val createOp =
            CreateSubscriptionOperation(
                "appId",
                "local-alice",
                "alice",
                "local-push",
                SubscriptionType.PUSH,
                true,
                "push-token",
                SubscriptionStatus.SUBSCRIBED,
            )

        val loginDone = WaiterWithValue<OperationWaitResult>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            loginDone.wake(opRepo.enqueueAndAwaitResult(loginOp))
        }
        mocks.waitForInternalEnqueue()
        opRepo.enqueue(createOp)
        mocks.waitForInternalEnqueue()

        opRepo.start()
        val loginResult = withTimeout(2_000) { loginDone.waitForWake() }

        loginResult.success shouldBe false
        opRepo.containsInstanceOf<LoginUserOperation>() shouldBe false
        mocks.operationModelStore.list().none { it is LoginUserOperation } shouldBe true
        opRepo.queue.map { it.operation } shouldBe listOf(createOp)
        verify { mocks.operationModelStore.remove(loginOp.id) }
        verify(exactly = 0) { mocks.operationModelStore.remove(createOp.id) }
        coVerify {
            mocks.executor.execute(
                match {
                    it.size == 2 &&
                        it[0] is LoginUserOperation &&
                        it[1] is CreateSubscriptionOperation
                },
            )
        }
    }

    test("FAIL_NORETRY on login does not pause so a later login can execute") {
        val mocks = Mocks()
        every { mocks.executor.operations } returns listOf(LoginUserOperationExecutor.LOGIN_USER)
        coEvery { mocks.executor.execute(any()) } returns
            ExecutionResponse(ExecutionResult.FAIL_NORETRY, httpStatusCode = 409, httpResponse = "user-1") andThen
            ExecutionResponse(ExecutionResult.SUCCESS)

        val opRepo = mocks.operationRepo
        opRepo.start()
        val first =
            withTimeout(2_000) {
                opRepo.enqueueAndAwaitResult(
                    LoginUserOperation(
                        "appId",
                        "local-alice",
                        "alice",
                        null,
                        OneSignalUserProfile(aliases = mapOf("facebook" to "bob")),
                    ),
                )
            }
        first.success shouldBe false
        first.httpStatusCode shouldBe 409

        val second =
            withTimeout(2_000) {
                opRepo.enqueueAndAwaitResult(LoginUserOperation("appId", "local-alice", "alice", null))
            }
        second.success shouldBe true
        coVerify(exactly = 2) { mocks.executor.execute(any()) }
    }

    test("enqueueAndAwaitResult same login after FAIL_PAUSE returns false without hanging") {
        val mocks = Mocks()
        every { mocks.executor.operations } returns listOf(LoginUserOperationExecutor.LOGIN_USER)
        coEvery { mocks.executor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_PAUSE_OPREPO)

        val opRepo = mocks.operationRepo
        opRepo.start()
        val first =
            withTimeout(2_000) {
                opRepo.enqueueAndAwaitResult(LoginUserOperation("appId", "local-alice", "alice", null))
            }
        first.success shouldBe false

        val second =
            withTimeout(500) {
                opRepo.enqueueAndAwaitResult(LoginUserOperation("appId", "local-alice", "alice", null))
            }
        second.success shouldBe false
        coVerify(exactly = 1) { mocks.executor.execute(any()) }
    }

    test("enqueue dedupes LoginUserOperation that is already in-flight") {
        val mocks = Mocks()
        every { mocks.executor.operations } returns listOf(LoginUserOperationExecutor.LOGIN_USER)
        val executeStarted = Waiter()
        val releaseExecute = Waiter()
        coEvery { mocks.executor.execute(any()) } coAnswers {
            executeStarted.wake()
            releaseExecute.waitForWake()
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        val opRepo = mocks.operationRepo
        opRepo.start()
        val firstDone = WaiterWithValue<OperationWaitResult>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            firstDone.wake(
                opRepo.enqueueAndAwaitResult(LoginUserOperation("appId", "local-alice", "alice", null)),
            )
        }
        executeStarted.waitForWake()

        val secondDone = WaiterWithValue<OperationWaitResult>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            secondDone.wake(
                opRepo.enqueueAndAwaitResult(LoginUserOperation("appId", "local-alice", "alice", null)),
            )
        }
        verify(exactly = 2, timeout = 1_000) {
            opRepo["internalEnqueue"](
                any<OperationQueueItem>(), any<Boolean>(), any<Boolean>(), any<Int>()
            )
        }

        releaseExecute.wake()
        val firstResult = withTimeout(2_000) { firstDone.waitForWake() }
        val secondResult = withTimeout(2_000) { secondDone.waitForWake() }

        firstResult.success shouldBe true
        secondResult.success shouldBe true
        coVerify(exactly = 1) { mocks.executor.execute(any()) }
    }

    test("duplicate login during post-create delay wakes with the completed result") {
        val mocks = Mocks()
        every { mocks.executor.operations } returns listOf(LoginUserOperationExecutor.LOGIN_USER)
        coEvery { mocks.executor.execute(any()) } returns
            ExecutionResponse(
                ExecutionResult.SUCCESS,
                idTranslations = mapOf("local-alice" to "backend-alice"),
            )

        val opRepo = mocks.operationRepo
        val delayStarted = Waiter()
        val releaseDelay = Waiter()
        coEvery { opRepo.delayForPostCreate(any()) } coAnswers {
            delayStarted.wake()
            releaseDelay.waitForWake()
        }

        opRepo.start()
        val first =
            withTimeout(2_000) {
                opRepo.enqueueAndAwaitResult(LoginUserOperation("appId", "local-alice", "alice", null))
            }
        first.success shouldBe true
        delayStarted.waitForWake()

        val second =
            withTimeout(1_000) {
                opRepo.enqueueAndAwaitResult(LoginUserOperation("appId", "local-alice", "alice", null))
            }
        second.success shouldBe true
        coVerify(exactly = 1) { mocks.executor.execute(any()) }
        releaseDelay.wake()
    }

    test("containsInstanceOf") {
        // Given
        val mocks = Mocks()
        val operationRepo = mocks.operationRepo

        open class MyOperation : Operation("MyOp") {
            override val createComparisonKey = ""
            override val modifyComparisonKey = ""
            override val groupComparisonType = GroupComparisonType.NONE
            override val canStartExecute = false
            override val applyToRecordId = ""
        }

        class MyOperation2 : MyOperation()

        // When
        operationRepo.start()
        operationRepo.enqueue(MyOperation())
        mocks.waitForInternalEnqueue()

        // Then
        operationRepo.containsInstanceOf<MyOperation>() shouldBe true
        operationRepo.containsInstanceOf<MyOperation2>() shouldBe false
    }

    // Ensures we are not continuously waking the CPU
    test("ensure processQueueForever suspends when queue is empty") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoExecutionInterval = 10

        // When
        mocks.operationRepo.start()
        val response = mocks.operationRepo.enqueueAndWait(mockOperation())
        // KEEP: This delay must be kept as the implementation can change
        //  and this is the most reliable way to ensure waiting is happening.
        //  If this test as written in another way it could be fragile and/or
        //  pass when it shouldn't.
        delay(500)

        // Then
        response shouldBe true
        verify(exactly = 2) {
            // 1st: gets the operation
            // 2nd: will be empty
            // 3rd: shouldn't be called, loop should be waiting on next operation
            mocks.operationRepo.getNextOps(withArg { Any() })
        }
    }

    test("enqueue operation executes and is removed when executed") {
        // Given
        val mocks = Mocks()
        val operationIdSlot = slot<String>()
        val operation = mockOperation(operationIdSlot = operationIdSlot)
        val opId = operation.id

        // When
        mocks.operationRepo.start()
        val response = mocks.operationRepo.enqueueAndWait(operation)

        // Then
        response shouldBe true
        operationIdSlot.isCaptured shouldBe true
        coVerifyOrder {
            mocks.operationModelStore.add(operation)
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0] shouldBe operation
                },
            )
            mocks.operationModelStore.remove(opId)
        }
    }

    test("enqueue operation executes and is removed when executed after retry") {
        // Given
        val mocks = Mocks()
        val opRepo = mocks.operationRepo
        coEvery {
            mocks.executor.execute(any())
        } returns ExecutionResponse(ExecutionResult.FAIL_RETRY) andThen ExecutionResponse(ExecutionResult.SUCCESS)

        val operationIdSlot = slot<String>()
        val operation = mockOperation(operationIdSlot = operationIdSlot)
        val opId = operation.id

        // When
        opRepo.start()
        val response = opRepo.enqueueAndWait(operation)

        // Then
        response shouldBe true
        operationIdSlot.isCaptured shouldBe true
        coVerifyOrder {
            mocks.operationModelStore.add(operation)
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0] shouldBe operation
                },
            )
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0] shouldBe operation
                },
            )
            mocks.operationModelStore.remove(opId)
        }
    }

    test("delays processing queue by retryAfterSeconds from the last executor's results") {
        // Given
        val mocks = Mocks()
        val opRepo = mocks.operationRepo
        coEvery {
            mocks.executor.execute(any())
        } returns
            ExecutionResponse(ExecutionResult.FAIL_RETRY, retryAfterSeconds = 1) andThen
            ExecutionResponse(ExecutionResult.SUCCESS)

        // When
        opRepo.start()
        opRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()

        val response1 =
            withTimeoutOrNull(500) {
                opRepo.enqueueAndWait(mockOperation())
            }
        val response2 =
            withTimeoutOrNull(2000) {
                opRepo.enqueueAndWait(mockOperation())
            }

        // Then
        response1 shouldBe null // Should timeout due to 1s retry delay
        response2 shouldBe true // Should succeed after retry delay expires
    }

    test("enqueue operation executes and is removed when executed after fail") {
        // Given
        val mocks = Mocks()
        coEvery { mocks.executor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_NORETRY)

        val operationIdSlot = slot<String>()
        val operation = mockOperation(operationIdSlot = operationIdSlot)
        val opId = operation.id

        // When
        mocks.operationRepo.start()
        val response = mocks.operationRepo.enqueueAndWait(operation)

        // Then
        response shouldBe false
        operationIdSlot.isCaptured shouldBe true
        coVerifyOrder {
            mocks.operationModelStore.add(operation)
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0] shouldBe operation
                },
            )
            mocks.operationModelStore.remove(opId)
        }
    }

    test("enqueue 2 operations that cannot be grouped will be executed separately from each other") {
        // Given
        val mocks = Mocks()
        val waiter = Waiter()
        every { mocks.operationModelStore.remove(any()) } answers {} andThenAnswer { waiter.wake() }

        val operation1 = mockOperation("operationId1", groupComparisonType = GroupComparisonType.CREATE)
        val operation2 = mockOperation("operationId2", createComparisonKey = "create-key2")

        // When
        mocks.operationRepo.enqueue(operation1)
        mocks.operationRepo.enqueue(operation2)
        mocks.operationRepo.start()

        waiter.waitForWake()

        // Then
        coVerifyOrder {
            mocks.operationModelStore.add(operation1)
            mocks.operationModelStore.add(operation2)
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0] shouldBe operation1
                },
            )
            mocks.operationModelStore.remove("operationId1")
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0] shouldBe operation2
                },
            )
            mocks.operationModelStore.remove("operationId2")
        }
    }

    test("enqueue 2 operations that can be grouped via create will be executed as a group") {
        // Given
        val mocks = Mocks()
        val waiter = Waiter()
        every { mocks.operationModelStore.remove(any()) } answers {} andThenAnswer { waiter.wake() }

        val operation1 = mockOperation("operationId1", groupComparisonType = GroupComparisonType.CREATE, createComparisonKey = "create-key")
        val operation2 = mockOperation("operationId2", groupComparisonType = GroupComparisonType.CREATE, createComparisonKey = "create-key")

        // When
        mocks.operationRepo.start()

        // Enqueue operations in sequence to ensure proper grouping
        mocks.operationRepo.enqueue(operation1)
        mocks.operationRepo.enqueue(operation2)

        waiter.waitForWake()

        // Then
        // Verify operations were added (order may vary due to threading)
        coVerify {
            mocks.operationModelStore.add(operation1)
            mocks.operationModelStore.add(operation2)
        }

        // Verify they were executed as a group (this is the key functionality)
        coVerify {
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 2
                    // Operations should be grouped together, order within group may vary due to threading
                    it.contains(operation1) shouldBe true
                    it.contains(operation2) shouldBe true
                },
            )
        }

        // Verify cleanup
        coVerify {
            mocks.operationModelStore.remove("operationId1")
            mocks.operationModelStore.remove("operationId2")
        }
    }

    test("enqueue 2 operations where the first cannot be executed but can be grouped via create will be executed as a group") {
        // Given
        val mocks = Mocks()
        val waiter = Waiter()
        every { mocks.operationModelStore.remove(any()) } answers {} andThenAnswer { waiter.wake() }

        val operation1 = mockOperation("operationId1", canStartExecute = false, groupComparisonType = GroupComparisonType.ALTER)
        val operation2 = mockOperation("operationId2", groupComparisonType = GroupComparisonType.CREATE)

        // When
        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(operation1)
        mocks.operationRepo.enqueue(operation2)

        waiter.waitForWake()

        // Then
        coVerifyOrder {
            mocks.operationModelStore.add(operation1)
            mocks.operationModelStore.add(operation2)
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 2
                    it[0] shouldBe operation2
                    it[1] shouldBe operation1
                },
            )
            mocks.operationModelStore.remove("operationId2")
            mocks.operationModelStore.remove("operationId1")
        }
    }

    test("execution of 1 operation with translation IDs will drive translateId of subsequence operations") {
        // Given
        val mocks = Mocks()
        val waiter = Waiter()
        coEvery {
            mocks.executor.execute(any())
        } returns ExecutionResponse(ExecutionResult.SUCCESS, mapOf("id1" to "id2")) andThen ExecutionResponse(ExecutionResult.SUCCESS)

        every { mocks.operationModelStore.remove(any()) } answers {} andThenAnswer { waiter.wake() }

        val operation1 = mockOperation("operationId1")
        val operation2 = mockOperation("operationId2")

        // When
        mocks.operationRepo.enqueue(operation1)
        mocks.operationRepo.enqueue(operation2)
        mocks.operationRepo.start()

        waiter.waitForWake()

        // Then - Verify critical execution order (CI/CD friendly)
        // First verify all operations happened
        coVerify(exactly = 1) { mocks.operationModelStore.add(operation1) }
        coVerify(exactly = 1) { mocks.operationModelStore.add(operation2) }
        coVerify(exactly = 1) { operation2.translateIds(mapOf("id1" to "id2")) }
        coVerify(exactly = 1) { mocks.operationModelStore.remove("operationId1") }
        coVerify(exactly = 1) { mocks.operationModelStore.remove("operationId2") }

        // Then verify the critical execution order
        coVerifyOrder {
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0] shouldBe operation1
                },
            )
            operation2.translateIds(mapOf("id1" to "id2"))
            mocks.executor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0] shouldBe operation2
                },
            )
        }
    }

    test("enqueuing normal operations should not skip minimum wait time") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoExecutionInterval = 1_000

        // When
        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        val response =
            withTimeoutOrNull(100) {
                val value = mocks.operationRepo.enqueueAndWait(mockOperation())
                value
            }
        response shouldBe null
    }

    test("enqueuing with flush = true should skip minimum wait time") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoExecutionInterval = 1_000

        // When
        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        val response =
            withTimeoutOrNull(100) {
                mocks.operationRepo.enqueueAndWait(mockOperation(), flush = true)
            }
        response shouldBe true
    }

    // This ensures a misbehaving app can't add operations (such as addTag())
    // in a tight loop and cause a number of back-to-back operations without delay.
    test("operations enqueued while repo is executing should be executed only after the next opRepoExecutionInterval") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoExecutionInterval = 500
        val enqueueAndWaitMaxTime = mocks.configModelStore.model.opRepoExecutionInterval / 2
        val opRepo = mocks.operationRepo

        val executeOperationsCall = mockExecuteOperations(opRepo)

        // When
        opRepo.start()
        opRepo.enqueue(mockOperationNonGroupable())
        executeOperationsCall.waitForWake()
        val secondEnqueueResult =
            withTimeoutOrNull(enqueueAndWaitMaxTime) {
                opRepo.enqueueAndWait(mockOperationNonGroupable())
            }

        // Then
        secondEnqueueResult shouldBe null
        coVerify(exactly = 1) {
            opRepo.executeOperations(any())
        }
    }

    // This ensures there are no off-by-one errors with the same scenario as above, but on a 2nd
    // pass of OperationRepo
    test("operations enqueued while repo is executing should be executed only after the next opRepoExecutionInterval, 2nd pass") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoExecutionInterval = 500
        val enqueueAndWaitMaxTime = mocks.configModelStore.model.opRepoExecutionInterval / 2
        val opRepo = mocks.operationRepo

        val executeOperationsCall = mockExecuteOperations(opRepo)

        // When
        opRepo.start()
        opRepo.enqueue(mockOperationNonGroupable())
        executeOperationsCall.waitForWake()
        opRepo.enqueueAndWait(mockOperationNonGroupable())
        val thirdEnqueueResult =
            withTimeoutOrNull(enqueueAndWaitMaxTime) {
                opRepo.enqueueAndWait(mockOperationNonGroupable())
            }

        // Then
        thirdEnqueueResult shouldBe null
        coVerify(exactly = 2) {
            opRepo.executeOperations(any())
        }
    }

    // Starting operations are operations we didn't process the last time the app was running.
    // We want to ensure we process them, but only after the standard batching delay to be as
    // optional as possible with network calls.
    test("starting OperationModelStore should be processed, following normal delay rules") {
        // Given
        val mocks = Mocks()
        val operations = listOf(mockOperation())
        every { mocks.operationModelStore.list() } returns operations

        // When
        mocks.operationRepo.start()
        mocks.operationRepo.enqueueAndWait(mockOperationNonGroupable())

        coVerifyOrder {
            mocks.operationRepo["waitForNewOperationAndExecutionInterval"]()
            mocks.executor.execute(operations)
        }
    }

    test("ensure results from executeOperations are added to beginning of the queue") {
        // Given
        val mocks = Mocks()
        val executor = mocks.executor
        val opWithResult = mockOperationNonGroupable()
        val opFromResult = mockOperationNonGroupable()
        coEvery {
            executor.execute(listOf(opWithResult))
        } coAnswers {
            ExecutionResponse(ExecutionResult.SUCCESS, operations = listOf(opFromResult))
        }
        val firstOp = mockOperationNonGroupable()
        val secondOp = mockOperationNonGroupable()

        // When
        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(firstOp)
        mocks.operationRepo.executeOperations(
            listOf(OperationQueueItem(opWithResult, bucket = 0)),
        )
        mocks.operationRepo.enqueueAndWait(secondOp)

        // Then
        coVerifyOrder {
            executor.execute(withArg { it[0] shouldBe opWithResult })
            executor.execute(withArg { it[0] shouldBe opFromResult })
            executor.execute(withArg { it[0] shouldBe firstOp })
            executor.execute(withArg { it[0] shouldBe secondOp })
        }
    }

    // This is to account for the case where we create a User or Subscription
    // and attempt to immediately access it (via GET or PATCH). A delay is
    // needed as the backend may incorrectly 404 otherwise, due to a small
    // delay in it's server replication.
    // A cold down period like this also helps improve batching as well.
    test("execution of an operation with translation IDs delays follow up operations") {
        // Given
        val mocks = Mocks()
        val operation1 = mockOperation(groupComparisonType = GroupComparisonType.NONE)
        operation1.id = "local-id1"
        val operation2 = mockOperation(groupComparisonType = GroupComparisonType.NONE, applyToRecordId = "local-id1")
        val operation3 = mockOperation(groupComparisonType = GroupComparisonType.NONE)

        coEvery {
            mocks.executor.execute(listOf(operation1))
        } returns ExecutionResponse(ExecutionResult.SUCCESS, mapOf("local-id1" to "id2"))
        coEvery {
            mocks.executor.execute(listOf(operation2))
        } returns ExecutionResponse(ExecutionResult.SUCCESS)
        coEvery {
            mocks.executor.execute(listOf(operation3))
        } returns ExecutionResponse(ExecutionResult.SUCCESS)

        // When
        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(operation1)
        mocks.operationRepo.enqueue(operation2)
        mocks.operationRepo.enqueueAndWait(operation3)

        // Then - Verify critical operations happened, but be flexible about exact order for CI/CD
        coVerify(exactly = 1) {
            mocks.executor.execute(
                withArg {
                    // ensure operation1 executed at least once
                    it.any { op -> op === operation1 } shouldBe true
                },
            )
        }
        coVerify(exactly = 1) { operation2.translateIds(mapOf("local-id1" to "id2")) }
        coVerify(exactly = 1) {
            mocks.executor.execute(
                withArg {
                    // ensure operation2 executed at least once
                    it.any { op -> op === operation2 } shouldBe true
                },
            )
        }
        coVerify(exactly = 1) {
            mocks.executor.execute(
                withArg {
                    // ensure operation3 executed at least once
                    it.any { op -> op === operation3 } shouldBe true
                },
            )
        }
    }

    // operations not removed from the queue may get stuck in the queue if app is force closed within the delay
    test("execution of an operation with translation IDs removes the operation from queue before delay") {
        // Given
        val mocks = Mocks()
        val operation = mockOperation(groupComparisonType = GroupComparisonType.NONE)
        val opId = operation.id
        val idTranslation = mapOf("local-id1" to "id1")
        coEvery {
            mocks.executor.execute(listOf(operation))
        } returns ExecutionResponse(ExecutionResult.SUCCESS, idTranslation)

        // When
        mocks.operationRepo.start()
        val response = mocks.operationRepo.enqueueAndWait(operation)

        // Then
        response shouldBe true
        // Waiters wake before the post-create delay runs on the loop thread.
        coVerify(timeout = 1_000) { mocks.operationRepo.delayForPostCreate(any()) }
        coVerifyOrder {
            // ensure the order: IDs are translated, operation removed from the store, then delay for postCreateDelay
            operation.translateIds(idTranslation)
            mocks.operationModelStore.remove(opId)
            mocks.operationRepo.delayForPostCreate(any())
        }
    }

    // We want to prevent a misbehaving app stuck in a loop from continuously
    // sending updates every opRepoExecutionInterval (5 seconds currently).
    // By waiting for the dust to settle we ensure the app is done making
    // updates.
    test("ensure each time enqueue is called it restarts the delay time") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoExecutionInterval = 200

        // When
        mocks.operationRepo.start()
        launch {
            repeat(10) {
                mocks.operationRepo.enqueue(mockOperation(groupComparisonType = GroupComparisonType.ALTER))
                delay(50)
            }
        }
        val result =
            withTimeoutOrNull(500) {
                mocks.operationRepo.enqueueAndWait(mockOperation(groupComparisonType = GroupComparisonType.ALTER))
            }

        // Then
        result shouldBe null
    }

    test("ensure awaitInitialized() unsuspends") {
        // Given
        val mocks = Mocks()

        // When
        mocks.operationRepo.start()
        // enqueueAndWait used to know we are fully loaded.
        mocks.operationRepo.enqueueAndWait(mockOperation())

        // Then
        withTimeout(1_000) { mocks.operationRepo.awaitInitialized() }
    }

    test("ensure loadSavedOperations doesn't duplicate existing OperationItems") {
        // Given
        val mocks = Mocks()
        val op = mockOperation()
        mocks.operationRepo.enqueue(op)

        // When
        mocks.waitForInternalEnqueue()
        mocks.operationRepo.loadSavedOperations()

        // Then
        mocks.operationRepo.queue.size shouldBe 1
        mocks.operationRepo.queue.first().operation shouldBe op
    }

    // Real world scenario is this can happen if a few operations are added when the device is
    // offline then the app is restarted.
    test("ensure loadSavedOperations doesn't index out of bounds on queue when duplicates exist") {
        // Given
        val mocks = Mocks()
        val op1 = mockOperation()
        val op2 = mockOperation()

        repeat(2) { mocks.operationModelStore.add(op1) }
        mocks.operationModelStore.add(op2)

        // When
        mocks.operationRepo.loadSavedOperations()

        // Then
        mocks.operationRepo.queue.size shouldBe 2
        mocks.operationRepo.queue[0].operation shouldBe op1
        mocks.operationRepo.queue[1].operation shouldBe op2
    }

    test("loadSavedOperations keeps JWTs for the current user and users with saved work, and drops the rest") {
        val mocks = Mocks()
        JwtTokenStore(mocks.jwtPrefs).apply {
            putJwt("alice", "token-a")
            putJwt("bob", "token-b")
            putJwt("chris", "token-c")
        }
        mocks.identityModelStore.model.externalId = "bob"
        mocks.operationModelStore.add(mockOperation(externalId = "alice"))

        mocks.operationRepo.loadSavedOperations()

        val nextSession = JwtTokenStore(mocks.jwtPrefs)
        nextSession.getJwt("alice") shouldBe "token-a"
        nextSession.getJwt("bob") shouldBe "token-b"
        nextSession.getJwt("chris") shouldBe null
        mocks.jwtTokenStore.pendingTokenAsks() shouldBe emptyList()
    }

    test("loadSavedOperations keeps the JWT of a user whose work was enqueued while it loaded") {
        val mocks = Mocks()
        JwtTokenStore(mocks.jwtPrefs).putJwt("alice", "token-a")
        mocks.identityModelStore.model.externalId = "alice"
        val loading = Waiter()
        every { mocks.operationModelStore.loadOperations() } answers { runBlocking { loading.waitForWake() } }

        // Like a logout while saved work loads: alice's op is enqueued, then alice stops being current.
        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation(externalId = "alice"))
        mocks.identityModelStore.model.externalId = null
        loading.wake()
        mocks.operationRepo.awaitInitialized()

        JwtTokenStore(mocks.jwtPrefs).getJwt("alice") shouldBe "token-a"
    }

    test("a retrying operation does not block operations on other records") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoBaseFailRetryBackoff = 60_000
        val opRepo = mocks.operationRepo
        val failing = mockOperation(applyToRecordId = "record-a")
        val unrelated = mockOperation(applyToRecordId = "record-b")
        coEvery { mocks.executor.execute(listOf(failing)) } returns ExecutionResponse(ExecutionResult.FAIL_RETRY)

        // When
        opRepo.start()
        opRepo.enqueue(failing)
        mocks.waitForInternalEnqueue()
        val response = withTimeoutOrNull(1_000) { opRepo.enqueueAndWait(unrelated) }

        // Then
        response shouldBe true
        opRepo.queue.map { it.operation } shouldBe listOf(failing)
    }

    test("an operation waits behind a retrying operation on the same record and keeps its order") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoBaseFailRetryBackoff = 200
        val opRepo = mocks.operationRepo
        val first = mockOperation(applyToRecordId = "record-a")
        val second = mockOperation(applyToRecordId = "record-a")
        val executed = mutableListOf<Operation>()
        var firstAttempts = 0
        coEvery { mocks.executor.execute(any()) } answers {
            val ops = firstArg<List<Operation>>()
            executed.addAll(ops)
            if (ops.first() === first && firstAttempts++ == 0) {
                ExecutionResponse(ExecutionResult.FAIL_RETRY)
            } else {
                ExecutionResponse(ExecutionResult.SUCCESS)
            }
        }

        // When
        opRepo.start()
        opRepo.enqueue(first)
        mocks.waitForInternalEnqueue()
        val response = withTimeoutOrNull(2_000) { opRepo.enqueueAndWait(second) }

        // Then
        response shouldBe true
        executed shouldBe listOf(first, first, second)
    }

    test("a waiting operation is not grouped into another operation's request") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoBaseFailRetryBackoff = 60_000
        val opRepo = mocks.operationRepo
        val waiting = mockOperation(groupComparisonType = GroupComparisonType.ALTER, applyToRecordId = "record-a")
        val starter = mockOperation(groupComparisonType = GroupComparisonType.ALTER, applyToRecordId = "record-b")
        opRepo.queue.add(OperationQueueItem(waiting, bucket = 0).apply { retryAt = Long.MAX_VALUE })
        opRepo.queue.add(OperationQueueItem(starter, bucket = 0))

        // When
        val ops = opRepo.getNextOps(0)

        // Then
        ops?.map { it.operation } shouldBe listOf(starter)
        opRepo.queue.map { it.operation } shouldBe listOf(waiting)
    }

    test("backoff doubles from opRepoBaseFailRetryBackoff up to opRepoMaxFailRetryBackoff, scaled by jitter") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoBaseFailRetryBackoff = 5_000
        mocks.configModelStore.model.opRepoMaxFailRetryBackoff = 30_000
        val opRepo = mocks.operationRepo
        opRepo.jitter = { 0.5 }
        coEvery { mocks.executor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_RETRY)
        val item = OperationQueueItem(mockOperation(), bucket = 0)

        // When
        val backoffs =
            (1..5).map {
                val before = System.nanoTime() / 1_000_000
                opRepo.executeOperations(listOf(item))
                opRepo.queue.clear()
                item.retryAt - before
            }

        // Then
        backoffs.zip(listOf(2_500L, 5_000L, 10_000L, 15_000L, 15_000L)).forEach { (actual, expected) ->
            (actual >= expected) shouldBe true
            (actual <= expected + 1_000) shouldBe true
        }
    }

    test("a failed batch shares one retry time so it retries together") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoBaseFailRetryBackoff = 5_000
        val opRepo = mocks.operationRepo
        var nextJitter = 0.5
        opRepo.jitter = { nextJitter.also { nextJitter += 0.1 } }
        coEvery { mocks.executor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_RETRY)
        val retried = OperationQueueItem(mockOperation(), bucket = 0, retries = 2)
        val fresh = OperationQueueItem(mockOperation(), bucket = 0)

        // When
        opRepo.executeOperations(listOf(retried, fresh))

        // Then
        retried.retries shouldBe 3
        fresh.retries shouldBe 1
        (retried.retryAt > 0) shouldBe true
        fresh.retryAt shouldBe retried.retryAt
    }

    test("forceExecuteOperations ends the backoff of retrying operations") {
        // Given
        val mocks = Mocks()
        val opRepo = mocks.operationRepo
        val backedOff = OperationQueueItem(mockOperation(), bucket = 0).apply { retryAt = Long.MAX_VALUE }
        opRepo.queue.add(backedOff)

        // When
        opRepo.forceExecuteOperations()

        // Then
        backedOff.retryAt shouldBe 0
    }

    test("forceExecuteOperations skips the batching wait when it ends a retry wait") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoBaseFailRetryBackoff = 60_000
        val opRepo = mocks.operationRepo
        var attempts = 0
        val retried = CompletableDeferred<Unit>()
        coEvery { mocks.executor.execute(any()) } answers {
            if (attempts++ == 0) {
                ExecutionResponse(ExecutionResult.FAIL_RETRY)
            } else {
                retried.complete(Unit)
                ExecutionResponse(ExecutionResult.SUCCESS)
            }
        }
        opRepo.start()
        opRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        withTimeoutOrNull(1_000) { while (opRepo.queue.firstOrNull()?.retries != 1) delay(10) }
        mocks.configModelStore.model.opRepoExecutionInterval = 60_000

        // When
        opRepo.forceExecuteOperations()

        // Then
        withTimeoutOrNull(1_000) { retried.await() } shouldBe Unit
    }

    test("a force during execute skips the next backoff") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoBaseFailRetryBackoff = 60_000
        val opRepo = mocks.operationRepo
        coEvery { mocks.executor.execute(any()) } answers {
            opRepo.forceExecuteOperations()
            ExecutionResponse(ExecutionResult.FAIL_RETRY)
        }

        // When
        opRepo.executeOperations(listOf(OperationQueueItem(mockOperation(), bucket = 0)))

        // Then
        opRepo.queue.single().retryAt shouldBe 0
    }

    test("ensure forceExecuteOperations immediately wakes retry waiters") {
        // Given
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoBaseFailRetryBackoff = 5_000
        val opRepo = mocks.operationRepo
        coEvery {
            mocks.executor.execute(any())
        } returns ExecutionResponse(ExecutionResult.FAIL_RETRY) andThen ExecutionResponse(ExecutionResult.SUCCESS)

        // When
        opRepo.start()
        opRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        val response1 =
            withTimeoutOrNull(999) {
                opRepo.enqueueAndWait(mockOperation())
            }
        // Forcing execution to bypass 5 second backoff
        opRepo.forceExecuteOperations()
        val response2 =
            withTimeoutOrNull(100) {
                opRepo.enqueueAndWait(mockOperation())
            }

        // Then
        response1 shouldBe null
        response2 shouldBe true
        opRepo.forceExecuteOperations()
    }

    // This test verifies the critical execution order when translation IDs and grouping work together
    // It ensures that operations requiring translation wait for translation mappings before being grouped
    test("translation IDs are applied before operations are grouped with correct execution order") {
        // Given
        val mocks = Mocks()

        // Track execution order using a list
        val executionOrder = mutableListOf<String>()

        // Create operations for testing translation + grouping interaction
        val translationSource = mockOperation("translation-source", groupComparisonType = GroupComparisonType.NONE)
        val groupableOp1 = mockOperation("groupable-1", groupComparisonType = GroupComparisonType.CREATE, createComparisonKey = "test-group", applyToRecordId = "target-id")
        val groupableOp2 = mockOperation("groupable-2", groupComparisonType = GroupComparisonType.CREATE, createComparisonKey = "test-group", applyToRecordId = "different-id")

        // Mock the translateIds call to track when translation happens
        every { groupableOp1.translateIds(any()) } answers {
            executionOrder.add("translate-groupable-1")
        }

        // Mock groupableOp2 to ensure it doesn't get translated
        every { groupableOp2.translateIds(any()) } answers {
            executionOrder.add("translate-groupable-2-unexpected")
        }

        // Mock all execution calls and track them
        coEvery {
            mocks.executor.execute(any())
        } answers {
            val operations = firstArg<List<Operation>>()

            // Handle translation source (single operation that generates mappings)
            if (operations.size == 1 && operations[0].id == translationSource.id) {
                executionOrder.add("execute-translation-source")
                return@answers ExecutionResponse(ExecutionResult.SUCCESS, mapOf("source-local-id" to "target-id"))
            }

            // Handle grouped operations (both operations together)
            if (operations.size == 2 && operations.any { it.id == groupableOp1.id } && operations.any { it.id == groupableOp2.id }) {
                executionOrder.add("execute-grouped-operations")
                return@answers ExecutionResponse(ExecutionResult.SUCCESS)
            }

            // Handle any other cases
            executionOrder.add("execute-other-${operations.size}")
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        // Queue every operation before processing so the translation source cannot
        // execute before the operation that needs its mapping has been enqueued.
        mocks.operationRepo.enqueue(translationSource)
        mocks.operationRepo.enqueue(groupableOp1)
        val groupedExecutionResult = WaiterWithValue<Boolean>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            groupedExecutionResult.wake(mocks.operationRepo.enqueueAndWait(groupableOp2))
        }
        withTimeout(1_000) {
            while (synchronized(mocks.operationRepo.queue) { mocks.operationRepo.queue.size } < 3) {
                delay(1)
            }
        }

        mocks.operationRepo.start()
        withTimeout(1_000) { groupedExecutionResult.waitForWake() } shouldBe true

        // Then verify the critical execution order
        executionOrder.size shouldBeGreaterThan 2 // At minimum: Translation source + translation + grouped execution (>= 3)

        // Verify all critical events occurred (errors will show actual executionOrder contents)
        executionOrder.contains("execute-translation-source") shouldBe true
        executionOrder.contains("translate-groupable-1") shouldBe true
        executionOrder.contains("execute-grouped-operations") shouldBe true

        // Verify the exact execution order is strictly maintained:
        // Expected order: [execute-translation-source, ..., translate-groupable-1, ..., execute-grouped-operations]

        val translationSourceIndex = executionOrder.indexOf("execute-translation-source")
        val translationIndex = executionOrder.indexOf("translate-groupable-1")
        val groupedExecutionIndex = executionOrder.indexOf("execute-grouped-operations")

        // 1. Translation source must execute first to generate mappings
        translationSourceIndex shouldBe 0

        // 2. Translation must happen after translation source but before grouped execution
        translationIndex shouldBeGreaterThan translationSourceIndex
        translationIndex shouldBeLessThan groupedExecutionIndex

        // 3. Grouped execution must be last (after translation completes)
        groupedExecutionIndex shouldBe executionOrder.size - 1

        // Final order verification: all three critical events in correct sequence
        // translationSourceIndex (0) < translationIndex < groupedExecutionIndex (last)
        translationSourceIndex shouldBeLessThan translationIndex
        translationIndex shouldBeLessThan groupedExecutionIndex

        // Additional verifications to ensure the test is comprehensive
        coVerify(exactly = 1) { mocks.executor.execute(listOf(translationSource)) }
        coVerify(exactly = 1) { groupableOp1.translateIds(mapOf("source-local-id" to "target-id")) }

        // Verify that the grouped execution happened with both operations
        // We can't easily verify the exact list content with MockK, but we verified it in the execution order tracking
    }

    //
    // ---- PR 3: IV queue-runtime tests ----
    //

    test("pre-HYDRATE deferral: getNextOps returns null when useIdentityVerification is UNKNOWN") {
        val mocks = Mocks()
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.UNKNOWN

        // enqueue an op and start processing
        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        delay(200)

        // Op should have been enqueued but not yet executed.
        coVerify(exactly = 0) { mocks.executor.execute(any()) }
        // getNextOps returning null does NOT remove the op from the queue.
        mocks.operationRepo.queue.size shouldBe 1
    }

    test("post-HYDRATE resume: useIdentityVerification flipping out of UNKNOWN unblocks the queue") {
        val mocks = Mocks()
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.UNKNOWN

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        delay(100)
        coVerify(exactly = 0) { mocks.executor.execute(any()) }

        // Simulate HYDRATE completing with jwt_required=false, then wake the queue.
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.NOT_REQUIRED
        mocks.operationRepo.forceExecuteOperations()
        delay(500)

        coVerify(exactly = 1) { mocks.executor.execute(any()) }
    }

    test("removeOperationsWithoutExternalId drops queued anon ops and persists removal") {
        val mocks = Mocks()
        val anonOp = mockOperation(externalId = null)
        val identifiedOp = mockOperation(externalId = "alice")
        val anonId = anonOp.id
        val identifiedId = identifiedOp.id

        mocks.operationRepo.enqueue(anonOp)
        mocks.operationRepo.enqueue(identifiedOp)
        // Let the scope.launch-ed internalEnqueues land in the queue.
        delay(50)

        mocks.operationRepo.removeOperationsWithoutExternalId()

        mocks.operationRepo.queue.size shouldBe 1
        mocks.operationRepo.queue.first().operation.externalId shouldBe "alice"
        verify(exactly = 1) { mocks.operationModelStore.remove(anonId) }
        verify(exactly = 0) { mocks.operationModelStore.remove(identifiedId) }
    }

    test("onJwtConfigHydrated(true) awaits init, purges anon ops, then force-executes (in order)") {
        val mocks = Mocks()
        coEvery { mocks.operationRepo.awaitInitialized() } just runs
        every { mocks.operationRepo.removeOperationsWithoutExternalId() } just runs
        every { mocks.operationRepo.forceExecuteOperations() } just runs

        mocks.operationRepo.onJwtConfigHydrated(ivRequired = true)
        // suspendifyOnIO launches on IO; allow the orchestration to land.
        delay(100)

        coVerifyOrder {
            mocks.operationRepo.awaitInitialized()
            mocks.operationRepo.removeOperationsWithoutExternalId()
            mocks.operationRepo.forceExecuteOperations()
        }
    }

    test("onJwtConfigHydrated(false) skips the purge but still force-executes") {
        val mocks = Mocks()
        coEvery { mocks.operationRepo.awaitInitialized() } just runs
        every { mocks.operationRepo.removeOperationsWithoutExternalId() } just runs
        every { mocks.operationRepo.forceExecuteOperations() } just runs

        mocks.operationRepo.onJwtConfigHydrated(ivRequired = false)
        delay(100)

        coVerify(exactly = 1) { mocks.operationRepo.awaitInitialized() }
        verify(exactly = 0) { mocks.operationRepo.removeOperationsWithoutExternalId() }
        verify(exactly = 1) { mocks.operationRepo.forceExecuteOperations() }
    }

    test("FAIL_UNAUTHORIZED with IV active invalidates JWT, re-queues ops, and fires IUserJwtInvalidatedListener") {
        val mocks = Mocks()
        mocks.identityVerificationService = CoreInternalMocks.identityVerificationService(
            newCodePathsRun = true,
            ivBehaviorActive = true,
        )
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.REQUIRED

        val op = mockOperation(externalId = "alice")
        val opId = op.id
        coEvery { mocks.executor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_UNAUTHORIZED)

        // Pre-seed the JWT store so invalidation is observable.
        mocks.jwtTokenStore.putJwt("alice", "stale-token")

        var invalidatedId: String? = null
        val listenerWaiter = com.onesignal.common.threading.Waiter()
        mocks.jwtTokenStore.addUserJwtInvalidatedListener { event ->
            invalidatedId = event.externalId
            listenerWaiter.wake()
        }

        mocks.operationRepo.start()
        // enqueueAndWait with failure should wake waiter with false.
        val waitResult =
            runBlocking {
                withTimeout(2_000) {
                    mocks.operationRepo.enqueueAndWait(op)
                }
            }
        listenerWaiter.waitForWake()

        waitResult shouldBe false
        invalidatedId shouldBe "alice"
        mocks.jwtTokenStore.getJwt("alice") shouldBe null
        // Op was re-queued (not dropped from store).
        verify(exactly = 0) { mocks.operationModelStore.remove(opId) }
    }

    test("FAIL_UNAUTHORIZED keeps a JWT stored while the request was in flight and retries with it") {
        val mocks = Mocks()
        mocks.identityVerificationService = CoreInternalMocks.identityVerificationService(
            newCodePathsRun = true,
            ivBehaviorActive = true,
        )
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.REQUIRED
        mocks.jwtTokenStore.putJwt("alice", "stale-token")
        val signedWith = CopyOnWriteArrayList<String?>()
        coEvery { mocks.executor.execute(any()) } coAnswers {
            signedWith.add(mocks.jwtTokenStore.getJwt("alice"))
            if (signedWith.size == 1) {
                mocks.jwtTokenStore.putJwt("alice", "fresh-token")
                ExecutionResponse(ExecutionResult.FAIL_UNAUTHORIZED)
            } else {
                ExecutionResponse(ExecutionResult.SUCCESS)
            }
        }
        val asks = CopyOnWriteArrayList<String>()
        mocks.jwtTokenStore.addUserJwtInvalidatedListener { event -> asks.add(event.externalId) }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation(externalId = "alice"))
        mocks.operationRepo.forceExecuteOperations()

        coVerify(timeout = 2_000, exactly = 2) { mocks.executor.execute(any()) }
        delay(100)
        signedWith shouldBe listOf("stale-token", "fresh-token")
        mocks.jwtTokenStore.getJwt("alice") shouldBe "fresh-token"
        asks shouldBe emptyList()
    }

    test("an op held for a missing JWT asks the app for one, once") {
        val mocks = Mocks()
        mocks.identityVerificationService = CoreInternalMocks.identityVerificationService(
            newCodePathsRun = true,
            ivBehaviorActive = true,
        )
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.REQUIRED

        val asks = CopyOnWriteArrayList<String>()
        mocks.jwtTokenStore.addUserJwtInvalidatedListener { event -> asks.add(event.externalId) }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation(externalId = "bob"))
        mocks.operationRepo.enqueue(mockOperation(externalId = "bob"))
        delay(200)
        mocks.operationRepo.forceExecuteOperations()
        delay(200)

        asks shouldBe listOf("bob")
        coVerify(exactly = 0) { mocks.executor.execute(any()) }
    }

    test("FAIL_NORETRY wakes enqueueAndAwaitResult with HTTP status and body") {
        val mocks = Mocks()
        coEvery { mocks.executor.execute(any()) } returns
            ExecutionResponse(
                ExecutionResult.FAIL_NORETRY,
                httpStatusCode = 400,
                httpResponse = """{"errors":["invalid phone"]}""",
            )

        mocks.operationRepo.start()
        val result =
            runBlocking {
                withTimeout(2_000) {
                    mocks.operationRepo.enqueueAndAwaitResult(mockOperation())
                }
            }

        result.success shouldBe false
        result.httpStatusCode shouldBe 400
        result.httpResponse shouldBe """{"errors":["invalid phone"]}"""
    }

    test("enqueueAndAwaitResult returns failure when the await timeout elapses") {
        val mocks = Mocks()
        mocks.configModelStore.model.opRepoAwaitTimeout = 50
        coEvery { mocks.executor.execute(any()) } coAnswers {
            delay(10_000)
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        mocks.operationRepo.start()
        val result =
            withTimeout(1_000) {
                mocks.operationRepo.enqueueAndAwaitResult(mockOperation())
            }

        result.success shouldBe false
        result.httpStatusCode shouldBe null
    }

    test("FAIL_UNAUTHORIZED with IV inactive falls back to default drop-on-fail") {
        val mocks = Mocks()
        mocks.identityVerificationService = CoreInternalMocks.identityVerificationService(
            newCodePathsRun = true,
            ivBehaviorActive = false,
        )
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.NOT_REQUIRED
        val op = mockOperation(externalId = "alice")
        val opId = op.id
        coEvery { mocks.executor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_UNAUTHORIZED)

        var invalidatedFired = false
        mocks.jwtTokenStore.addUserJwtInvalidatedListener { invalidatedFired = true }

        mocks.operationRepo.start()
        val waitResult =
            runBlocking {
                withTimeout(2_000) {
                    mocks.operationRepo.enqueueAndWait(op)
                }
            }

        waitResult shouldBe false
        invalidatedFired shouldBe false
        // Default behavior: drop the op.
        verify(exactly = 1) { mocks.operationModelStore.remove(opId) }
    }

    test("scheduleBackgroundRunIn is null when hold flag is off even with queued work") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(false)
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        mocks.operationRepo.scheduleBackgroundRunIn.shouldBeNull()
    }

    test("scheduleBackgroundRunIn is 0 when hold flag is on and the queue has due work") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        mocks.operationRepo.scheduleBackgroundRunIn shouldBe 0L
    }

    test("scheduleBackgroundRunIn is null while identity verification is unresolved") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.UNKNOWN
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        mocks.operationRepo.scheduleBackgroundRunIn.shouldBeNull()
    }

    test("resolving identity verification while parked asks for a SyncJob again") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.inForeground.set(false)
        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.UNKNOWN
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        mocks.operationRepo.bindRequestBackgroundSchedule { requests.incrementAndGet() }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        // Enqueue and the park each ask once. Both see a null delay while IV is unresolved.
        withTimeoutOrNull(1_000) { while (requests.get() < 2) delay(10) } shouldBe Unit
        mocks.operationRepo.scheduleBackgroundRunIn.shouldBeNull()

        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.NOT_REQUIRED
        mocks.operationRepo.onJwtConfigHydrated(ivRequired = false)

        withTimeoutOrNull(1_000) { while (requests.get() < 3) delay(10) } shouldBe Unit
        mocks.operationRepo.scheduleBackgroundRunIn shouldBe 0L
        coVerify(exactly = 0) { mocks.executor.execute(any()) }
    }

    test("scheduleBackgroundRunIn is null while privacy consent is missing") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.configModelStore.model.consentRequired = true
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        mocks.operationRepo.scheduleBackgroundRunIn.shouldBeNull()
    }

    test("background enqueue with hold on asks BackgroundManager to schedule a SyncJob") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.inForeground.set(false)
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        mocks.operationRepo.bindRequestBackgroundSchedule { requests.incrementAndGet() }
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        requests.get() shouldBe 1
    }

    test("parking with queued work in the background asks BackgroundManager to schedule a SyncJob") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.configModelStore.model.opRepoPostWakeDelay = 0
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        mocks.operationRepo.bindRequestBackgroundSchedule { requests.incrementAndGet() }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val executing = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        coEvery { mocks.executor.execute(any()) } coAnswers {
            executing.trySend(Unit)
            gate.await()
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        withTimeoutOrNull(1_000) { executing.receive() } shouldBe Unit
        mocks.operationRepo.enqueue(mockOperation())
        verify(timeout = 1_000, exactly = 2) {
            mocks.operationRepo["internalEnqueue"](
                any<OperationQueueItem>(), any<Boolean>(), any<Boolean>(), any<Int>()
            )
        }
        requests.get() shouldBe 0

        mocks.inForeground.set(false)
        gate.complete(Unit)

        withTimeoutOrNull(1_000) { while (requests.get() == 0) delay(10) } shouldBe Unit
        // A wake already queued when the loop parks asks again, so the count can be more than one.
        requests.get() shouldBeGreaterThan 0
    }

    test("backgroundRun waits for an in-flight request after the drain times out") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.inForeground.set(false)
        mocks.configModelStore.model.opRepoAwaitTimeout = 100
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val executing = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val executions = java.util.concurrent.atomic.AtomicInteger(0)
        coEvery { mocks.executor.execute(any()) } coAnswers {
            executions.incrementAndGet()
            executing.trySend(Unit)
            gate.await()
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        val run = launch { mocks.operationRepo.backgroundRun() }
        withTimeoutOrNull(1_000) { executing.receive() } shouldBe Unit

        delay(300)
        run.isCompleted shouldBe false

        gate.complete(Unit)
        withTimeoutOrNull(1_000) { run.join() } shouldBe Unit
        delay(300)
        executions.get() shouldBe 1
    }

    test("op enqueued while parked in the background runs after foregrounding without another wake") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.configModelStore.model.opRepoExecutionInterval = 10
        mocks.inForeground.set(false)
        val executed = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        coEvery { mocks.executor.execute(any()) } coAnswers {
            executed.trySend(Unit)
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        delay(100)
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()

        mocks.inForeground.set(true)
        mocks.operationRepo.forceExecuteOperations()

        withTimeoutOrNull(1_000) { repeat(2) { executed.receive() } } shouldBe Unit
    }

    test("foregrounding after a background wait allows execution without backgroundRun") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        mocks.configModelStore.model.opRepoExecutionInterval = 10
        mocks.inForeground.set(false)
        val executed = CompletableDeferred<Unit>()
        coEvery { mocks.executor.execute(any()) } coAnswers {
            executed.complete(Unit)
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        mocks.waitForInternalEnqueue()
        withTimeoutOrNull(100) { executed.await() }.shouldBeNull()

        mocks.inForeground.set(true)
        mocks.operationRepo.forceExecuteOperations()

        withTimeoutOrNull(1_000) { executed.await() } shouldBe Unit
    }

    // Hangup sequence: property op flush=false in foreground, background during batching window.
    test("hold flag off: property op HTTP starts unprotected after backgrounding") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(false)
        val batchMs = 50L
        mocks.configModelStore.model.opRepoExecutionInterval = batchMs
        mocks.inForeground.set(true)
        val executed = CompletableDeferred<Unit>()
        coEvery { mocks.executor.execute(any()) } coAnswers {
            executed.complete(Unit)
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation(), flush = false)
        mocks.waitForInternalEnqueue()
        mocks.inForeground.set(false)

        withTimeoutOrNull(batchMs * 4) { executed.await() } shouldBe Unit
        coVerify(exactly = 1) { mocks.executor.execute(any()) }
        mocks.operationRepo.scheduleBackgroundRunIn.shouldBeNull()
    }

    test("hold flag on: property op does not HTTP after backgrounding until SyncJob holds") {
        val mocks = Mocks()
        mocks.holdBackgroundHttp.set(true)
        val batchMs = 500L
        mocks.configModelStore.model.opRepoExecutionInterval = batchMs
        mocks.inForeground.set(true)
        // Flip to background as the enqueue lands, before the batching timer starts.
        every { mocks.operationModelStore.add(any()) } answers { mocks.inForeground.set(false) }
        val executed = CompletableDeferred<Unit>()
        coEvery { mocks.executor.execute(any()) } coAnswers {
            executed.complete(Unit)
            ExecutionResponse(ExecutionResult.SUCCESS)
        }

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation(), flush = false)
        mocks.waitForInternalEnqueue()
        mocks.inForeground.set(false)

        withTimeoutOrNull(batchMs * 4) { executed.await() }.shouldBeNull()
        coVerify(exactly = 0) { mocks.executor.execute(any()) }
        mocks.operationRepo.queue.size shouldBe 1
        mocks.operationRepo.scheduleBackgroundRunIn shouldBe 0L

        mocks.operationRepo.forceExecuteOperations()
        withTimeoutOrNull(batchMs * 2) { executed.await() }.shouldBeNull()
        coVerify(exactly = 0) { mocks.executor.execute(any()) }

        mocks.operationRepo.backgroundRun()
        withTimeoutOrNull(1_000) { executed.await() } shouldBe Unit
        coVerify(exactly = 1) { mocks.executor.execute(any()) }
        mocks.operationRepo.queue.size shouldBe 0
    }

    test("nothing executes while consent is required and not given") {
        val mocks = Mocks()
        mocks.configModelStore.model.consentRequired = true

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        delay(200)

        coVerify(exactly = 0) { mocks.executor.execute(any()) }
        mocks.operationRepo.queue.size shouldBe 1
        verify(exactly = 1) { mocks.operationModelStore.add(any()) }
        verify(exactly = 0) { mocks.operationModelStore.remove(any()) }
    }

    test("the loop waits instead of spinning while consent is missing") {
        val mocks = Mocks()
        mocks.configModelStore.model.consentRequired = true

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        // Real delay proves the loop stays suspended instead of spinning.
        delay(500)

        verify(exactly = 1) { mocks.operationRepo.getNextOps(withArg { Any() }) }
    }

    test("a force sends nothing while consent is missing") {
        val mocks = Mocks()
        mocks.configModelStore.model.consentRequired = true

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        delay(100)
        mocks.operationRepo.forceExecuteOperations()
        delay(200)

        coVerify(exactly = 0) { mocks.executor.execute(any()) }
        mocks.operationRepo.queue.size shouldBe 1
    }

    test("a consent withdrawal parks the operations enqueued after it") {
        val mocks = Mocks()
        mocks.configModelStore.model.consentRequired = true
        mocks.configModelStore.model.consentGiven = true

        mocks.operationRepo.start()
        mocks.operationRepo.enqueueAndWait(mockOperation()) shouldBe true

        mocks.configModelStore.model.consentGiven = false
        mocks.operationRepo.enqueue(mockOperation())
        delay(200)

        coVerify(exactly = 1) { mocks.executor.execute(any()) }
        mocks.operationRepo.queue.size shouldBe 1
    }

    test("giving consent sends the parked queue without a force") {
        val mocks = Mocks(realConfigModelStore { it.consentRequired = true })
        val operation = mockOperation()

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(operation)
        delay(200)
        coVerify(exactly = 0) { mocks.executor.execute(any()) }

        mocks.configModelStore.model.consentGiven = true

        coVerify(timeout = 1_000, exactly = 1) { mocks.executor.execute(listOf(operation)) }
        verify(exactly = 0) { mocks.operationRepo.forceExecuteOperations() }
    }

    test("dropping the consent requirement sends the parked queue") {
        val mocks = Mocks(realConfigModelStore { it.consentRequired = true })

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        delay(200)
        coVerify(exactly = 0) { mocks.executor.execute(any()) }

        mocks.configModelStore.model.consentRequired = false

        coVerify(timeout = 1_000, exactly = 1) { mocks.executor.execute(any()) }
    }

    test("giving consent does not end a retry backoff") {
        val mocks = Mocks(realConfigModelStore { it.consentRequired = true })
        val opRepo = mocks.operationRepo
        val backedOff = OperationQueueItem(mockOperation(), bucket = 0).apply { retryAt = Long.MAX_VALUE }
        opRepo.queue.add(backedOff)
        opRepo.start()

        mocks.configModelStore.model.consentGiven = true
        delay(200)

        backedOff.retryAt shouldBe Long.MAX_VALUE
        coVerify(exactly = 0) { mocks.executor.execute(any()) }
    }

    test("on a fresh install the queue waits for the hydrate after consent") {
        val mocks =
            Mocks(
                realConfigModelStore {
                    it.consentRequired = true
                    it.isInitializedWithRemote = false
                    it.useIdentityVerification = JwtRequirement.UNKNOWN
                },
            )

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        delay(100)

        mocks.configModelStore.model.consentGiven = true
        delay(200)
        coVerify(exactly = 0) { mocks.executor.execute(any()) }

        mocks.configModelStore.model.useIdentityVerification = JwtRequirement.NOT_REQUIRED
        mocks.operationRepo.onJwtConfigHydrated(ivRequired = false)

        coVerify(timeout = 1_000, exactly = 1) { mocks.executor.execute(any()) }
    }

    test("a hydrate that lands while consent is missing releases nothing") {
        val mocks = Mocks()
        mocks.configModelStore.model.consentRequired = true

        mocks.operationRepo.start()
        mocks.operationRepo.enqueue(mockOperation())
        delay(100)
        mocks.operationRepo.onJwtConfigHydrated(ivRequired = false)
        delay(200)

        coVerify(exactly = 0) { mocks.executor.execute(any()) }
        mocks.operationRepo.queue.size shouldBe 1
    }

    test("giving consent while backgrounded asks for a SyncJob") {
        // Mocks spies the repo, so the consent handler reads the unbound hold and foreground lambdas.
        val configModelStore = realConfigModelStore { it.consentRequired = true }
        val executor =
            mockk<IOperationExecutor>().also {
                every { it.operations } returns listOf("DUMMY_OPERATION")
                coEvery { it.execute(any()) } returns ExecutionResponse(ExecutionResult.SUCCESS)
            }
        val operationModelStore =
            mockk<OperationModelStore>().also {
                every { it.loadOperations() } just runs
                every { it.list() } returns emptyList()
                every { it.add(any()) } just runs
                every { it.remove(any()) } just runs
            }
        val operationRepo =
            OperationRepo(
                listOf(executor),
                operationModelStore,
                configModelStore,
                MockHelper.systemTime(),
                getNewRecordState(configModelStore),
                JwtTokenStore(MockPreferencesService()),
                CoreInternalMocks.identityVerificationService(),
                MockHelper.identityModelStore(),
                SessionStateModelStore(MockPreferencesService()),
            )
        operationRepo.bindHoldBackgroundHttp { true }
        operationRepo.bindIsInForeground { false }
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        operationRepo.bindRequestBackgroundSchedule { requests.incrementAndGet() }

        operationRepo.start()
        operationRepo.enqueue(mockOperation())
        withTimeoutOrNull(1_000) { while (requests.get() < 2) delay(10) } shouldBe Unit
        operationRepo.scheduleBackgroundRunIn.shouldBeNull()

        val parked = requests.get()
        configModelStore.model.consentGiven = true

        withTimeoutOrNull(1_000) { while (requests.get() == parked) delay(10) } shouldBe Unit
        operationRepo.scheduleBackgroundRunIn shouldBe 0L
        coVerify(exactly = 0) { executor.execute(any()) }
    }
}) {
    companion object {
        private fun mockOperation(
            id: String = UUID.randomUUID().toString(),
            name: String = "DUMMY_OPERATION",
            canStartExecute: Boolean = true,
            groupComparisonType: GroupComparisonType = GroupComparisonType.NONE,
            createComparisonKey: String = "create-key",
            modifyComparisonKey: String = "modify-key",
            operationIdSlot: CapturingSlot<String>? = null,
            applyToRecordId: String = "",
            externalId: String? = null,
            requiresJwt: Boolean = true,
        ): Operation {
            val operation = mockk<Operation>()
            val opIdSlot = operationIdSlot ?: slot()

            every { operation.name } returns name
            every { operation.id } returns id
            every { operation.id = capture(opIdSlot) } just runs
            every { operation.canStartExecute } returns canStartExecute
            every { operation.groupComparisonType } returns groupComparisonType
            every { operation.createComparisonKey } returns createComparisonKey
            every { operation.modifyComparisonKey } returns modifyComparisonKey
            every { operation.translateIds(any()) } just runs
            every { operation.applyToRecordId } returns applyToRecordId
            every { operation.externalId } returns externalId
            every { operation.requiresJwt } returns requiresJwt

            return operation
        }

        private fun mockOperationNonGroupable() = mockOperation(groupComparisonType = GroupComparisonType.NONE)

        private fun mockExecuteOperations(
            opRepo: OperationRepo,
            waitResult: OperationWaitResult = OperationWaitResult(true),
        ): WaiterWithValue<Boolean> {
            val executeWaiter = WaiterWithValue<Boolean>()
            coEvery { opRepo.executeOperations(any()) } coAnswers {
                executeWaiter.wake(true)
                firstArg<List<OperationRepo.OperationQueueItem>>().forEach {
                    it.wakeWaiters(waitResult)
                }
            }
            return executeWaiter
        }
    }
}

/**
 * Uses a real [ConfigModelStore] because [MockHelper.configModelStore] does not
 * fire change events.
 */
private fun realConfigModelStore(configure: (com.onesignal.core.internal.config.ConfigModel) -> Unit): ConfigModelStore =
    ConfigModelStore(MockPreferencesService()).also {
        it.model.opRepoExecutionInterval = 1
        it.model.opRepoPostWakeDelay = 1
        it.model.opRepoPostCreateDelay = 1
        it.model.opRepoPostCreateRetryUpTo = 1
        it.model.opRepoBaseFailRetryBackoff = 1
        it.model.isInitializedWithRemote = true
        it.model.useIdentityVerification = JwtRequirement.NOT_REQUIRED
        configure(it.model)
    }

private fun Mocks.waitForInternalEnqueue() {
    verify(timeout = 100) {
        operationRepo["internalEnqueue"](
            any<OperationQueueItem>(), any<Boolean>(), any<Boolean>(), any<Int>()
        )
    }
}
