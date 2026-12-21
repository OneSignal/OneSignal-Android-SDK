package com.onesignal.user.internal.operations

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.common.IDManager
import com.onesignal.common.consistency.RywData
import com.onesignal.common.consistency.enums.IamFetchRywTokenKey
import com.onesignal.common.consistency.models.IConsistencyManager
import com.onesignal.common.exceptions.BackendException
import com.onesignal.core.internal.operations.ExecutionResult
import com.onesignal.core.internal.operations.Operation
import com.onesignal.mocks.AndroidMockHelper
import com.onesignal.mocks.MockHelper
import com.onesignal.user.internal.backend.ISubscriptionBackendService
import com.onesignal.user.internal.backend.IdentityConstants
import com.onesignal.user.internal.backend.SubscriptionObjectType
import com.onesignal.user.internal.builduser.IRebuildUserService
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getIdentityVerificationService
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getJwtTokenStore
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getNewRecordState
import com.onesignal.user.internal.operations.impl.executors.SubscriptionOperationExecutor
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify

@RobolectricTest
class SubscriptionOperationExecutorTests :
    FunSpec({
        val appId = "appId"
        val remoteOneSignalId = "remote-onesignalId"
        val localSubscriptionId = "local-subscriptionId1"
        val remoteSubscriptionId = "remote-subscriptionId1"
        val rywData = RywData("1", 500L)
        val mockConsistencyManager = mockk<IConsistencyManager>()

        beforeTest {
            clearMocks(mockConsistencyManager)
            coEvery { mockConsistencyManager.setRywData(any(), any(), any()) } just runs
        }

        test("create subscription successfully creates subscription, with local ID") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.createSubscription(any(), any(), any(), any()) } returns
                Pair(remoteSubscriptionId, rywData)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel1 = SubscriptionModel()
            subscriptionModel1.id = localSubscriptionId
            every { mockSubscriptionsModelStore.get(localSubscriptionId) } returns subscriptionModel1
            // A successful create moves the model to the backend's id, where the guard settles.
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel1

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        localSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            subscriptionModel1.id shouldBe remoteSubscriptionId
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.createSubscription(
                    appId,
                    IdentityConstants.ONESIGNAL_ID,
                    remoteOneSignalId,
                    withArg {
                        it.id shouldBe null
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        // A CreateSubscriptionOperation can carry a non-local subscriptionId when a subscription
        // that already exists on the backend is re-attached to a new local user (e.g.
        // createAndSwitchToNewUser after login). POSTing to /subscriptions with that id is
        // silently a no-op on the server, so we must PATCH the existing subscription instead.
        test("create subscription PATCHes existing subscription when subscription ID is non-local") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } returns rywData

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel = SubscriptionModel()
            subscriptionModel.id = remoteSubscriptionId
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 0) {
                mockSubscriptionBackendService.createSubscription(any(), any(), any(), any())
            }
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        test("create subscription fails with retry when there is a network condition") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.createSubscription(any(), any(), any(), any()) } throws
                BackendException(408, retryAfterSeconds = 10)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        localSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_RETRY
            response.retryAfterSeconds shouldBe 10
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.createSubscription(
                    appId,
                    IdentityConstants.ONESIGNAL_ID,
                    remoteOneSignalId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        test("create subscription fails without retry when there is a backend error") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.createSubscription(any(), any(), any(), any()) } throws BackendException(404)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            // This store holds no model, so the guard settle finds nothing to clear.
            every { mockSubscriptionsModelStore.get(localSubscriptionId) } returns null
            val mockBuildUserService = mockk<IRebuildUserService>()
            every { mockBuildUserService.getRebuildOperationsIfCurrentUser(any(), any()) } answers { null }

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        localSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_NORETRY
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.createSubscription(
                    appId,
                    IdentityConstants.ONESIGNAL_ID,
                    remoteOneSignalId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        test("create subscription fails with retry when the backend returns MISSING, when isInMissingRetryWindow") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.createSubscription(any(), any(), any(), any()) } throws BackendException(404)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val mockBuildUserService = mockk<IRebuildUserService>()
            val mockConfigModelStore = MockHelper.configModelStore().also { it.model.opRepoPostCreateRetryUpTo = 1_000 }
            val newRecordState = getNewRecordState(mockConfigModelStore).also { it.add(remoteOneSignalId) }

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    newRecordState,
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        localSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_RETRY
        }

        test("create subscription then delete subscription is a successful no-op") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel1 = SubscriptionModel()
            subscriptionModel1.id = localSubscriptionId
            every { mockSubscriptionsModelStore.get(localSubscriptionId) } returns subscriptionModel1

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        localSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                    DeleteSubscriptionOperation(appId, remoteOneSignalId, null, localSubscriptionId),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
        }

        test("create subscription then update subscription successfully creates subscription") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.createSubscription(any(), any(), any(), any()) } returns
                Pair(remoteSubscriptionId, rywData)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel1 = SubscriptionModel()
            subscriptionModel1.id = localSubscriptionId
            every { mockSubscriptionsModelStore.get(localSubscriptionId) } returns subscriptionModel1
            // A successful create moves the model to the backend's id, where the guard settles.
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel1

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        localSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken1",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        localSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            subscriptionModel1.id shouldBe remoteSubscriptionId
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.createSubscription(
                    appId,
                    IdentityConstants.ONESIGNAL_ID,
                    remoteOneSignalId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken2"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        test("update subscription successfully updates subscription") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } returns rywData

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel1 =
                SubscriptionModel().apply {
                    id = remoteSubscriptionId
                    address = "pushToken1"
                }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel1

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken3",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken3"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        test("update subscription sends the update when a create for the same subscription follows it") {
            // Given: an SDK before 5.1.36 saved a login with a transfer-subscription, then an update
            // of that push subscription, and the app was updated before any of it was sent. The
            // repair of the cached user adds a create-subscription after the saved operations. Once
            // the login has run, the update starts and the create is in its batch.
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } returns rywData

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val pushModel =
                SubscriptionModel().apply {
                    id = remoteSubscriptionId
                    address = "pushToken2"
                }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns pushModel

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockk<IRebuildUserService>(),
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken2"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        test("update subscription fails with retry when there is a network condition") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } throws BackendException(408)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_RETRY
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken2"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        test("update subscription fails without retry when there is a backend error") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } throws BackendException(404)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            every { mockSubscriptionsModelStore.get(any()) } returns null
            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_NORETRY
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken2"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        // Regression: when an UpdateSubscriptionOperation PATCH returns 404 outside
        // the missing-retry window, the executor must enqueue a recovery CreateSubscriptionOperation
        // with a *local* subscriptionId AND rewrite the cached SubscriptionModel + pushSubscriptionId
        // to that same local id. Two reasons:
        //   1. A non-local recovery id would bounce back through execute() ->
        //      updateExistingSubscriptionFromCreate -> PATCH -> 404 indefinitely (because
        //      non-local-id Creates dispatch as PATCHes), preventing the rebuild-user / POST
        //      recovery path in createSubscription from ever running.
        //   2. If the model store still held the original non-local id, the rebuild-user path
        //      (LoginUserOperationExecutor's getRebuildOperationsIfCurrentUser) would emit a
        //      second Create carrying that stale id; both Creates would land in POST /users
        //      and the backend would create two subscription rows for the same device.
        test("update subscription 404 outside retry window rewrites cached subscription id and enqueues local-id Create") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } throws BackendException(404)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val cachedSubscriptionModel =
                SubscriptionModel().apply {
                    id = remoteSubscriptionId
                    type = SubscriptionType.PUSH
                    address = "pushToken2"
                    optedIn = true
                }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns cachedSubscriptionModel

            val configModelStore = MockHelper.configModelStore().also { it.model.pushSubscriptionId = remoteSubscriptionId }

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    configModelStore,
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        "ext-1",
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_NORETRY
            response.operations shouldNotBe null
            response.operations!!.size shouldBe 1
            val recovery = response.operations!!.first() as CreateSubscriptionOperation
            // The recovery op must carry a fresh LOCAL id, not the original non-local one.
            // This is what forces execute() to dispatch through the POST/rebuild-user path on the
            // next execution instead of looping back into PATCH -> 404 forever.
            IDManager.isLocalId(recovery.subscriptionId) shouldBe true
            recovery.subscriptionId shouldNotBe remoteSubscriptionId
            // All other fields propagated so the recovered subscription matches the desired state.
            recovery.appId shouldBe appId
            recovery.onesignalId shouldBe remoteOneSignalId
            recovery.externalId shouldBe "ext-1"
            recovery.type shouldBe SubscriptionType.PUSH
            recovery.enabled shouldBe true
            recovery.address shouldBe "pushToken2"
            recovery.status shouldBe SubscriptionStatus.SUBSCRIBED
            // The cached SubscriptionModel and pushSubscriptionId must now point at the new local id
            // so the rebuild-user path emits a Create with the same id and dedupes with this recovery.
            cachedSubscriptionModel.id shouldBe recovery.subscriptionId
            configModelStore.model.pushSubscriptionId shouldBe recovery.subscriptionId
        }

        test("update subscription 404 recovery recreates from device truth, not the dead record's remote disable") {
            // Given: the cached model carries a recorded remote disable for the record that 404s
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } throws BackendException(404)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val cachedSubscriptionModel =
                SubscriptionModel().apply {
                    id = remoteSubscriptionId
                    type = SubscriptionType.PUSH
                    address = "pushToken2"
                    optedIn = true
                    remoteDisabledReason = SubscriptionStatus.DISABLED_FROM_REST_API.value
                }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns cachedSubscriptionModel

            val configModelStore = MockHelper.configModelStore().also { it.model.pushSubscriptionId = remoteSubscriptionId }
            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    configModelStore,
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            // The queued op is the -31 echo for the now-deleted record
            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        "ext-1",
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        false,
                        "pushToken2",
                        SubscriptionStatus.DISABLED_FROM_REST_API,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then the recovery create is born from device truth and the dead record's disable is gone
            response.result shouldBe ExecutionResult.FAIL_NORETRY
            val recovery = response.operations!!.first() as CreateSubscriptionOperation
            recovery.enabled shouldBe true
            recovery.status shouldBe SubscriptionStatus.SUBSCRIBED
            cachedSubscriptionModel.remoteDisabledReason shouldBe 0
        }

        test("update subscription sends the corrective remote disable over the stale enabled it follows") {
            // This is the batch the session-start race produces. A device-metadata update was
            // queued before the fetch reported the disable, so it carries enabled=true, and the
            // hydration that recorded the disable then enqueued a corrective update behind it.
            // Both share modifyComparisonKey for this subscription, so the op repo merges them and
            // one PATCH goes out. What that PATCH carries is the whole point of recording a remote
            // disable under NORMAL rather than HYDRATE, and nothing else asserts it: the executor
            // reads operations.last(), so a change to the merge order or to the enqueue order would
            // re-open the hole while every other test still passed.
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } returns rywData

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel =
                SubscriptionModel().apply {
                    id = remoteSubscriptionId
                    type = SubscriptionType.PUSH
                    address = "pushToken1"
                    optedIn = true
                    remoteDisabledReason = SubscriptionStatus.MANUALLY_UNSUBSCRIBED.value
                }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockk<IRebuildUserService>(),
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    // Queued at session start, built while the disable was still unknown.
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken1",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                    // Enqueued by the hydration that recorded the disable.
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        false,
                        "pushToken1",
                        SubscriptionStatus.MANUALLY_UNSUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then one PATCH goes out and it leaves the subscription disabled, not re-enabled
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.enabled shouldBe false
                        it.notificationTypes shouldBe SubscriptionStatus.MANUALLY_UNSUBSCRIBED.value
                    },
                )
            }
        }

        test("update subscription settles the opt-in guard once the write reaches the server") {
            // The guard exists for one race, a fetch issued before the opt-in's write reached the
            // server, which still reports the disable that write clears. Once the write has gone
            // out, a later fetch was issued after it, so a disable it reports is current and has to
            // be recorded. A guard that never comes down ignores every disable for the rest of the
            // process instead.
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } returns rywData

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel =
                SubscriptionModel().apply {
                    id = remoteSubscriptionId
                    type = SubscriptionType.PUSH
                    address = "pushToken1"
                    optedIn = true
                    remoteDisableClearedByUser = true
                }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockk<IRebuildUserService>(),
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken1",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            subscriptionModel.remoteDisableClearedByUser shouldBe false
        }

        test("update subscription keeps the opt-in guard armed while the write is still queued") {
            // A retry means the server has not been told yet, so a fetch can still report the
            // disable the opt-in cleared and the guard has to stay.
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } throws BackendException(500)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel =
                SubscriptionModel().apply {
                    id = remoteSubscriptionId
                    type = SubscriptionType.PUSH
                    address = "pushToken1"
                    optedIn = true
                    remoteDisableClearedByUser = true
                }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockk<IRebuildUserService>(),
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken1",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_RETRY
            subscriptionModel.remoteDisableClearedByUser shouldBe true
        }

        test("update subscription fails with retry when the backend returns MISSING, when isInMissingRetryWindow") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } throws BackendException(404)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val mockBuildUserService = mockk<IRebuildUserService>()
            val mockConfigModelStore = MockHelper.configModelStore().also { it.model.opRepoPostCreateRetryUpTo = 1_000 }
            val newRecordState = getNewRecordState(mockConfigModelStore).also { it.add(remoteOneSignalId) }

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    newRecordState,
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_RETRY
        }

        test("delete subscription successfully deletes subscription") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.deleteSubscription(any(), any()) } just runs

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            every { mockSubscriptionsModelStore.remove(any(), any()) } just runs

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    DeleteSubscriptionOperation(appId, remoteOneSignalId, null, remoteSubscriptionId),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 1) { mockSubscriptionBackendService.deleteSubscription(appId, remoteSubscriptionId) }
            verify(exactly = 1) { mockSubscriptionsModelStore.remove(remoteSubscriptionId, any()) }
        }

        test("delete subscription fails with retry when there is a network condition") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.deleteSubscription(any(), any()) } throws BackendException(408)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    DeleteSubscriptionOperation(appId, remoteOneSignalId, null, remoteSubscriptionId),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_RETRY
            coVerify(exactly = 1) { mockSubscriptionBackendService.deleteSubscription(appId, remoteSubscriptionId) }
        }

        // If we get a 404 then the subscription has already been deleted,
        // so we count it as successful
        test("delete subscription is successful if there is a 404") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.deleteSubscription(any(), any()) } throws BackendException(404)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    DeleteSubscriptionOperation(appId, remoteOneSignalId, null, remoteSubscriptionId),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 1) { mockSubscriptionBackendService.deleteSubscription(appId, remoteSubscriptionId) }
        }

        test("delete subscription fails with retry when the backend returns MISSING, when isInMissingRetryWindow") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.deleteSubscription(any(), any()) } throws BackendException(404)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val mockBuildUserService = mockk<IRebuildUserService>()
            val mockConfigModelStore = MockHelper.configModelStore().also { it.model.opRepoPostCreateRetryUpTo = 1_000 }
            val newRecordState = getNewRecordState(mockConfigModelStore).also { it.add(remoteOneSignalId) }

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    newRecordState,
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    DeleteSubscriptionOperation(appId, remoteOneSignalId, null, remoteSubscriptionId),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_RETRY
        }

        test("setRywToken is called after successful subscription update") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery {
                mockSubscriptionBackendService.updateSubscription(any(), any(), any())
            } returns rywData

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel1 =
                SubscriptionModel().apply {
                    id = remoteSubscriptionId
                    address = "pushToken1"
                }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel1

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf(
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken2",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            subscriptionOperationExecutor.execute(operations)

            // Then
            coVerify(exactly = 1) {
                mockConsistencyManager.setRywData(remoteOneSignalId, IamFetchRywTokenKey.SUBSCRIPTION, rywData)
            }
        }

        test("update subscription returns FAIL_UNAUTHORIZED on 401 so JWT gets invalidated under IV") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any(), any()) } throws
                BackendException(401, "UNAUTHORIZED", retryAfterSeconds = 5)

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockk<SubscriptionModelStore>(),
                    MockHelper.configModelStore(),
                    mockk<IRebuildUserService>(),
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(),
                    getIdentityVerificationService(newCodePathsRun = true, ivBehaviorActive = true),
                )
            val operations =
                listOf<Operation>(
                    UpdateSubscriptionOperation(
                        appId, remoteOneSignalId, "ext-1", remoteSubscriptionId,
                        SubscriptionType.PUSH, true, "pushToken2", SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then — must be FAIL_UNAUTHORIZED so OperationRepo.handleFailUnauthorized fires.
            response.result shouldBe ExecutionResult.FAIL_UNAUTHORIZED
            response.retryAfterSeconds shouldBe 5
        }

        test("delete subscription returns FAIL_UNAUTHORIZED on 401 so JWT gets invalidated under IV") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.deleteSubscription(any(), any(), any()) } throws
                BackendException(401, "UNAUTHORIZED", retryAfterSeconds = 5)

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockk<SubscriptionModelStore>(),
                    MockHelper.configModelStore(),
                    mockk<IRebuildUserService>(),
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(),
                    getIdentityVerificationService(newCodePathsRun = true, ivBehaviorActive = true),
                )
            val operations =
                listOf<Operation>(DeleteSubscriptionOperation(appId, remoteOneSignalId, "ext-1", remoteSubscriptionId))

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_UNAUTHORIZED
            response.retryAfterSeconds shouldBe 5
        }

        test("transfer subscription returns FAIL_UNAUTHORIZED on 401 so JWT gets invalidated under IV") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery {
                mockSubscriptionBackendService.transferSubscription(any(), any(), any(), any(), any())
            } throws BackendException(403, "FORBIDDEN", retryAfterSeconds = 5)

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockk<SubscriptionModelStore>(),
                    MockHelper.configModelStore(),
                    mockk<IRebuildUserService>(),
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(),
                    getIdentityVerificationService(newCodePathsRun = true, ivBehaviorActive = true),
                )
            val operations =
                listOf<Operation>(TransferSubscriptionOperation(appId, remoteOneSignalId, "ext-1", remoteSubscriptionId))

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_UNAUTHORIZED
            response.retryAfterSeconds shouldBe 5
        }

        // When a CreateSubscriptionOperation is grouped with a follow-up
        // UpdateSubscriptionOperation for a subscription that already exists on the server
        // (non-local subscriptionId), the executor must PATCH the merged final state instead
        // of POSTing (which the backend treats as a no-op, silently dropping enabled/status).
        test("create subscription with non-local id PATCHes instead of POSTing when grouped with update") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } returns rywData

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel = SubscriptionModel().apply { id = remoteSubscriptionId }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        false,
                        "pushToken",
                        SubscriptionStatus.NO_PERMISSION,
                    ),
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 0) {
                mockSubscriptionBackendService.createSubscription(any(), any(), any(), any())
            }
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        // When a CreateSubscriptionOperation with a non-local id is grouped with a
        // DeleteSubscriptionOperation, the executor must short-circuit to SUCCESS without
        // making any backend calls. Creating-then-deleting an already-existing subscription is
        // a no-op, and a stray PATCH here would resurrect a subscription the caller intended
        // to remove.
        test("create subscription with non-local id then delete is a successful no-op") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel = SubscriptionModel().apply { id = remoteSubscriptionId }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                    DeleteSubscriptionOperation(appId, remoteOneSignalId, null, remoteSubscriptionId),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 0) {
                mockSubscriptionBackendService.createSubscription(any(), any(), any(), any())
            }
            coVerify(exactly = 0) {
                mockSubscriptionBackendService.updateSubscription(any(), any(), any())
            }
            coVerify(exactly = 0) {
                mockSubscriptionBackendService.deleteSubscription(any(), any())
            }
        }

        // When the PATCH dispatched for a non-local-id Create fails with a retryable
        // network error, the executor must propagate FAIL_RETRY (and any retryAfterSeconds) so
        // OperationRepo can re-execute, rather than swallowing the error or routing back to a
        // POST that the backend would silently no-op.
        test("create subscription with non-local id fails with retry when there is a network condition") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } throws
                BackendException(408, retryAfterSeconds = 10)

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushToken",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.FAIL_RETRY
            response.retryAfterSeconds shouldBe 10
            coVerify(exactly = 0) {
                mockSubscriptionBackendService.createSubscription(any(), any(), any(), any())
            }
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushToken"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }

        // When multiple UpdateSubscriptionOperations are batched with a non-local-id
        // Create, the executor must collapse them into a single PATCH carrying the *last*
        // update's values (not the create's, not the first update's). Locks in last-wins
        // semantics so a future "merge updates" refactor can't silently change behavior on
        // this path and re-introduce stale state on the backend.
        test("create subscription with non-local id and multiple updates uses the last update's values") {
            // Given
            val mockSubscriptionBackendService = mockk<ISubscriptionBackendService>()
            coEvery { mockSubscriptionBackendService.updateSubscription(any(), any(), any()) } returns rywData

            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            val subscriptionModel = SubscriptionModel().apply { id = remoteSubscriptionId }
            every { mockSubscriptionsModelStore.get(remoteSubscriptionId) } returns subscriptionModel

            val mockBuildUserService = mockk<IRebuildUserService>()

            val subscriptionOperationExecutor =
                SubscriptionOperationExecutor(
                    mockSubscriptionBackendService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    mockBuildUserService,
                    getNewRecordState(),
                    mockConsistencyManager,
                    getJwtTokenStore(), getIdentityVerificationService(),
                )

            val operations =
                listOf<Operation>(
                    CreateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        false,
                        "pushTokenCreate",
                        SubscriptionStatus.NO_PERMISSION,
                    ),
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        false,
                        "pushTokenIntermediate",
                        SubscriptionStatus.NO_PERMISSION,
                    ),
                    UpdateSubscriptionOperation(
                        appId,
                        remoteOneSignalId,
                        null,
                        remoteSubscriptionId,
                        SubscriptionType.PUSH,
                        true,
                        "pushTokenFinal",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            // When
            val response = subscriptionOperationExecutor.execute(operations)

            // Then
            response.result shouldBe ExecutionResult.SUCCESS
            coVerify(exactly = 0) {
                mockSubscriptionBackendService.createSubscription(any(), any(), any(), any())
            }
            coVerify(exactly = 1) {
                mockSubscriptionBackendService.updateSubscription(
                    appId,
                    remoteSubscriptionId,
                    withArg {
                        it.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                        it.enabled shouldBe true
                        it.token shouldBe "pushTokenFinal"
                        it.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value
                    },
                )
            }
        }
    })
