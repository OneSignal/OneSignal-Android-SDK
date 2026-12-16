package com.onesignal.user.internal.operations

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.OneSignalUserProfile
import com.onesignal.common.AndroidUtils
import com.onesignal.common.DeviceUtils
import com.onesignal.common.IDManager
import com.onesignal.common.OneSignalUtils
import com.onesignal.common.PIIHasher
import com.onesignal.common.RootToolsInternalMethods
import com.onesignal.common.exceptions.BackendException
import com.onesignal.core.internal.operations.ExecutionResponse
import com.onesignal.core.internal.operations.ExecutionResult
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.operations.LoginWaitMetadata
import com.onesignal.core.internal.operations.Operation
import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.OneSignalLogEvent
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.AndroidMockHelper
import com.onesignal.mocks.MockHelper
import com.onesignal.mocks.MockPreferencesService
import com.onesignal.user.internal.backend.CreateUserResponse
import com.onesignal.user.internal.backend.IUserBackendService
import com.onesignal.user.internal.backend.IdentityConstants
import com.onesignal.user.internal.backend.PropertiesObject
import com.onesignal.user.internal.backend.SubscriptionObject
import com.onesignal.user.internal.backend.SubscriptionObjectType
import com.onesignal.user.internal.identity.IdentityModel
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getIdentityVerificationService
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getJwtTokenStore
import com.onesignal.user.internal.operations.impl.executors.IdentityOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.LoginUserOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.matchingBackendSubscription
import com.onesignal.user.internal.operations.impl.listeners.SubscriptionModelStoreListener
import com.onesignal.user.internal.properties.PropertiesModel
import com.onesignal.user.internal.properties.PropertiesModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeOneOf
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify

@RobolectricTest
class LoginUserOperationExecutorTests : FunSpec({
    val appId = "appId"
    val localOneSignalId = "local-onesignalId"
    val remoteOneSignalId = "remote-onesignalId"
    val localSubscriptionId1 = "local-subscriptionId1"
    val localSubscriptionId2 = "local-subscriptionId2"
    val remoteSubscriptionId1 = "remote-subscriptionId1"
    val remoteSubscriptionId2 = "remote-subscriptionId2"
    val createSubscriptionOperation =
        CreateSubscriptionOperation(
            appId,
            localOneSignalId,
            null,
            "subscriptionId1",
            SubscriptionType.PUSH,
            true,
            "pushToken1",
            SubscriptionStatus.SUBSCRIBED,
        )

    test("login anonymous user successfully creates user") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(),
            )
        // Given
        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, null, null),
                createSubscriptionOperation,
            )

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                mapOf(),
                any(),
                any(),
            )
        }
    }

    test("login anonymous user fails with retry when network condition exists") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } throws BackendException(408, "TIMEOUT", retryAfterSeconds = 10)

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, null, null),
                createSubscriptionOperation,
            )

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.FAIL_RETRY
        response.retryAfterSeconds shouldBe 10
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mapOf(), any(), any()) }
    }

    test("login anonymous user fails with no retry when backend error condition exists") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } throws BackendException(404, "NOT FOUND")

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(mockIdentityOperationExecutor, AndroidMockHelper.applicationService(), MockHelper.deviceService(), mockUserBackendService, mockIdentityModelStore, mockPropertiesModelStore, mockSubscriptionsModelStore, MockHelper.configModelStore(), MockHelper.languageContext(), getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true))
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, null, null),
                createSubscriptionOperation,
            )

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.FAIL_NORETRY
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mapOf(), any(), any()) }
    }

    test("login identified user without association successfully creates user") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(mockIdentityOperationExecutor, MockHelper.applicationService(), MockHelper.deviceService(), mockUserBackendService, mockIdentityModelStore, mockPropertiesModelStore, mockSubscriptionsModelStore, MockHelper.configModelStore(), MockHelper.languageContext(), getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true))
        val operations = listOf<Operation>(LoginUserOperation(appId, localOneSignalId, "externalId", null))

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(
            exactly = 1,
        ) { mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), any(), any()) }
    }

    test("login with a null byte in externalId creates the user without that alias") {
        val badExternalId = "\u0000: 1"
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        val mockIdentityModelStore =
            MockHelper.identityModelStore {
                it.onesignalId = localOneSignalId
                it.externalId = badExternalId
            }
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(mockIdentityOperationExecutor, AndroidMockHelper.applicationService(), MockHelper.deviceService(), mockUserBackendService, mockIdentityModelStore, mockPropertiesModelStore, mockSubscriptionsModelStore, MockHelper.configModelStore(), MockHelper.languageContext(), getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true))
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, badExternalId, null),
                createSubscriptionOperation,
            )

        val response = loginUserOperationExecutor.execute(operations)

        response.result shouldBe ExecutionResult.SUCCESS
        mockIdentityModelStore.model.externalId shouldBe null
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mapOf(), any(), any()) }
    }

    test("a null byte login with an existing user and a grouped subscription creates without SetAlias") {
        val badExternalId = "\u0000: 1"
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())
        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        val mockIdentityModelStore =
            MockHelper.identityModelStore {
                it.onesignalId = localOneSignalId
                it.externalId = badExternalId
            }
        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                MockHelper.propertiesModelStore(),
                mockk<SubscriptionModelStore>(),
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(),
                getIdentityVerificationService(),
                mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )

        val response =
            loginUserOperationExecutor.execute(
                listOf(
                    LoginUserOperation(appId, localOneSignalId, badExternalId, "existing-osid"),
                    createSubscriptionOperation,
                ),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(exactly = 0) { mockIdentityOperationExecutor.execute(any()) }
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mapOf(), any(), any()) }
    }

    test("a null byte login does not clear a different user's external id") {
        val badExternalId = "\u0000: 1"
        val mockUserBackendService = mockk<IUserBackendService>()
        val mockIdentityModelStore =
            MockHelper.identityModelStore {
                it.externalId = badExternalId
            }
        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockk<IdentityOperationExecutor>(),
                MockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                MockHelper.propertiesModelStore(),
                mockk<SubscriptionModelStore>(),
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(),
                getIdentityVerificationService(),
                mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )

        val response =
            loginUserOperationExecutor.execute(
                listOf(LoginUserOperation(appId, localOneSignalId, badExternalId, null)),
            )

        response.result shouldBe ExecutionResult.FAIL_NORETRY
        mockIdentityModelStore.model.externalId shouldBe badExternalId
        coVerify(exactly = 0) { mockUserBackendService.createUser(any(), any(), any(), any()) }
    }

    // If the User is identified then the backend may have found an existing User, if so
    // we need to refresh it so we get all it's full subscription list
    test("login identified user returns result with RefreshUser") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                MockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val operations = listOf<Operation>(LoginUserOperation(appId, localOneSignalId, "externalId", null))

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        response.operations!!.size shouldBe 1
        (response.operations!![0] as RefreshUserOperation).let {
            it.shouldBeInstanceOf<RefreshUserOperation>()
            it.appId shouldBe appId
            it.onesignalId shouldBe remoteOneSignalId
        }
    }

    test("login identified user with association succeeds when association is successful") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        coEvery { mockIdentityOperationExecutor.execute(any()) } returns ExecutionResponse(ExecutionResult.SUCCESS)

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(mockIdentityOperationExecutor, MockHelper.applicationService(), MockHelper.deviceService(), mockUserBackendService, mockIdentityModelStore, mockPropertiesModelStore, mockSubscriptionsModelStore, MockHelper.configModelStore(), MockHelper.languageContext(), getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true))
        val operations = listOf<Operation>(LoginUserOperation(appId, localOneSignalId, "externalId", "existingOneSignalId"))

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBeOneOf listOf(ExecutionResult.SUCCESS, ExecutionResult.SUCCESS_STARTING_ONLY)
        coVerify(exactly = 1) {
            mockIdentityOperationExecutor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0].shouldBeInstanceOf<SetAliasOperation>()
                    (it[0] as SetAliasOperation).appId shouldBe appId
                    (it[0] as SetAliasOperation).onesignalId shouldBe "existingOneSignalId"
                    (it[0] as SetAliasOperation).label shouldBe IdentityConstants.EXTERNAL_ID
                    (it[0] as SetAliasOperation).value shouldBe "externalId"
                },
            )
        }
    }

    test("login identified user with association fails with retry when association fails with retry") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        coEvery { mockIdentityOperationExecutor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_RETRY)

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(mockIdentityOperationExecutor, MockHelper.applicationService(), MockHelper.deviceService(), mockUserBackendService, mockIdentityModelStore, mockPropertiesModelStore, mockSubscriptionsModelStore, MockHelper.configModelStore(), MockHelper.languageContext(), getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true))
        val operations = listOf<Operation>(LoginUserOperation(appId, localOneSignalId, "externalId", "existingOneSignalId"))

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.FAIL_RETRY
        coVerify(exactly = 1) {
            mockIdentityOperationExecutor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0].shouldBeInstanceOf<SetAliasOperation>()
                    (it[0] as SetAliasOperation).appId shouldBe appId
                    (it[0] as SetAliasOperation).onesignalId shouldBe "existingOneSignalId"
                    (it[0] as SetAliasOperation).label shouldBe IdentityConstants.EXTERNAL_ID
                    (it[0] as SetAliasOperation).value shouldBe "externalId"
                },
            )
        }
    }

    test("login identified user with association successfully creates user when association fails with no retry") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        coEvery { mockIdentityOperationExecutor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_NORETRY)

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(mockIdentityOperationExecutor, MockHelper.applicationService(), MockHelper.deviceService(), mockUserBackendService, mockIdentityModelStore, mockPropertiesModelStore, mockSubscriptionsModelStore, MockHelper.configModelStore(), MockHelper.languageContext(), getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true))
        val operations = listOf<Operation>(LoginUserOperation(appId, localOneSignalId, "externalId", "existingOneSignalId"))

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBeOneOf listOf(ExecutionResult.SUCCESS, ExecutionResult.SUCCESS_STARTING_ONLY)
        coVerify(exactly = 1) {
            mockIdentityOperationExecutor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0].shouldBeInstanceOf<SetAliasOperation>()
                    (it[0] as SetAliasOperation).appId shouldBe appId
                    (it[0] as SetAliasOperation).onesignalId shouldBe "existingOneSignalId"
                    (it[0] as SetAliasOperation).label shouldBe IdentityConstants.EXTERNAL_ID
                    (it[0] as SetAliasOperation).value shouldBe "externalId"
                },
            )
        }
        coVerify(
            exactly = 1,
        ) { mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), any(), any()) }
    }

    test("login identified user with association fails with retry when association fails with no retry and network condition exists") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } throws BackendException(408, "TIMEOUT")

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        coEvery { mockIdentityOperationExecutor.execute(any()) } returns ExecutionResponse(ExecutionResult.FAIL_NORETRY)

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(mockIdentityOperationExecutor, MockHelper.applicationService(), MockHelper.deviceService(), mockUserBackendService, mockIdentityModelStore, mockPropertiesModelStore, mockSubscriptionsModelStore, MockHelper.configModelStore(), MockHelper.languageContext(), getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true))
        val operations = listOf<Operation>(LoginUserOperation(appId, localOneSignalId, "externalId", "existingOneSignalId"))

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.FAIL_RETRY
        coVerify(exactly = 1) {
            mockIdentityOperationExecutor.execute(
                withArg {
                    it.count() shouldBe 1
                    it[0].shouldBeInstanceOf<SetAliasOperation>()
                    (it[0] as SetAliasOperation).appId shouldBe appId
                    (it[0] as SetAliasOperation).onesignalId shouldBe "existingOneSignalId"
                    (it[0] as SetAliasOperation).label shouldBe IdentityConstants.EXTERNAL_ID
                    (it[0] as SetAliasOperation).value shouldBe "externalId"
                },
            )
        }
        coVerify(
            exactly = 1,
        ) { mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), any(), any()) }
    }

    test("creating user will merge operations into one backend call") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(),
            )
        // Given
        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, null, null),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    "subscriptionId1",
                    SubscriptionType.PUSH,
                    true,
                    "pushToken1",
                    SubscriptionStatus.SUBSCRIBED,
                ),
                UpdateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    "subscriptionId1",
                    SubscriptionType.PUSH,
                    true,
                    "pushToken2",
                    SubscriptionStatus.SUBSCRIBED,
                ),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    "subscriptionId2",
                    SubscriptionType.EMAIL,
                    true,
                    "name@company.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
                DeleteSubscriptionOperation(appId, localOneSignalId, null, "subscriptionId2"),
            )

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                // Aliases omitted intentionally in PR #1794, to avoid failed create user calls.
                //  - Ideally we batch as much as possible into the create as most of the time it
                //    should be successful. Then when there are failures omit the "bad data" and try
                //    again, however this is more complex which is why it wasn't done initially.
                mapOf(),
                withArg {
                    it.count() shouldBe 1
                    val subscription = it[0]
                    subscription.type shouldBe SubscriptionObjectType.ANDROID_PUSH
                    subscription.enabled shouldBe true
                    subscription.token shouldBe "pushToken2"
                    SubscriptionStatus.fromInt(subscription.notificationTypes!!) shouldBe SubscriptionStatus.SUBSCRIBED
                },
                any(),
            )
        }
    }

    test("creating user will hydrate when the user hasn't changed") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(remoteSubscriptionId1, SubscriptionObjectType.ANDROID_PUSH), SubscriptionObject(remoteSubscriptionId2, SubscriptionObjectType.EMAIL)),
            )
        // Given
        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockIdentityModel = IdentityModel()
        mockIdentityModel.onesignalId = localOneSignalId
        every { mockIdentityModelStore.model } returns mockIdentityModel

        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockPropertiesModel = PropertiesModel()
        mockPropertiesModel.onesignalId = localOneSignalId
        every { mockPropertiesModelStore.model } returns mockPropertiesModel

        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
        val subscriptionModel1 = SubscriptionModel()
        subscriptionModel1.id = localSubscriptionId1
        val subscriptionModel2 = SubscriptionModel()
        subscriptionModel2.id = localSubscriptionId2
        every { mockSubscriptionsModelStore.get(localSubscriptionId1) } returns subscriptionModel1
        every { mockSubscriptionsModelStore.get(localSubscriptionId2) } returns subscriptionModel2

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, null, null),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    localSubscriptionId1,
                    SubscriptionType.PUSH,
                    true,
                    "pushToken1",
                    SubscriptionStatus.SUBSCRIBED,
                ),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    localSubscriptionId2,
                    SubscriptionType.EMAIL,
                    true,
                    "name@company.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
            )

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS

        mockIdentityModel.onesignalId shouldBe remoteOneSignalId
        mockPropertiesModel.onesignalId shouldBe remoteOneSignalId
        subscriptionModel1.id shouldBe remoteSubscriptionId1
        subscriptionModel2.id shouldBe remoteSubscriptionId2

        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                mapOf(),
                any(),
                any(),
            )
        }
    }

    test("creating user will not hydrate when the user has changed") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(remoteSubscriptionId1, SubscriptionObjectType.ANDROID_PUSH), SubscriptionObject(remoteSubscriptionId2, SubscriptionObjectType.EMAIL)),
            )
        // Given
        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockIdentityModel = IdentityModel()
        mockIdentityModel.onesignalId = "new-local-onesignalId"
        every { mockIdentityModelStore.model } returns mockIdentityModel

        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockPropertiesModel = PropertiesModel()
        mockPropertiesModel.onesignalId = "new-local-onesignalId"
        every { mockPropertiesModelStore.model } returns mockPropertiesModel

        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
        val subscriptionModel1 = SubscriptionModel()
        subscriptionModel1.id = "new-local-subscriptionId1"
        val subscriptionModel2 = SubscriptionModel()
        subscriptionModel2.id = "new-local-subscriptionId2"
        every { mockSubscriptionsModelStore.get(localSubscriptionId1) } returns null
        every { mockSubscriptionsModelStore.get(localSubscriptionId2) } returns null

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, null, null),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    localSubscriptionId1,
                    SubscriptionType.PUSH,
                    true,
                    "pushToken1",
                    SubscriptionStatus.SUBSCRIBED,
                ),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    localSubscriptionId2,
                    SubscriptionType.EMAIL,
                    true,
                    "name@company.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
            )

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS

        mockIdentityModel.onesignalId shouldBe "new-local-onesignalId"
        mockPropertiesModel.onesignalId shouldBe "new-local-onesignalId"
        subscriptionModel1.id shouldBe "new-local-subscriptionId1"
        subscriptionModel2.id shouldBe "new-local-subscriptionId2"

        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                mapOf(),
                any(),
                any(),
            )
        }
    }

    for ((externalId, isCurrentUser, sendsPush) in listOf(
        Triple("externalId-A", false, false),
        Triple("externalId-A", true, true),
        Triple(null, false, true),
    )) {
        test("create user for externalId=$externalId, current=$isCurrentUser sends push: $sendsPush") {
            val mockUserBackendService = mockk<IUserBackendService>()
            val sentSubscriptions = slot<List<SubscriptionObject>>()
            coEvery { mockUserBackendService.createUser(any(), any(), capture(sentSubscriptions), any()) } returns
                CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())
            val mockIdentityModelStore = MockHelper.identityModelStore()
            val identityModel = IdentityModel()
            identityModel.onesignalId = if (isCurrentUser) localOneSignalId else "local-onesignalId-of-user-B"
            every { mockIdentityModelStore.model } returns identityModel
            val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
            every { mockSubscriptionsModelStore.get(any()) } returns null

            val loginUserOperationExecutor =
                LoginUserOperationExecutor(
                    mockk<IdentityOperationExecutor>(),
                    AndroidMockHelper.applicationService(),
                    MockHelper.deviceService(),
                    mockUserBackendService,
                    mockIdentityModelStore,
                    MockHelper.propertiesModelStore(),
                    mockSubscriptionsModelStore,
                    MockHelper.configModelStore(),
                    MockHelper.languageContext(),
                    getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
                )
            val operations =
                listOf<Operation>(
                    LoginUserOperation(appId, localOneSignalId, externalId, null),
                    CreateSubscriptionOperation(
                        appId, localOneSignalId, null, localSubscriptionId1, SubscriptionType.PUSH, true, "pushToken1", SubscriptionStatus.SUBSCRIBED,
                    ),
                    CreateSubscriptionOperation(
                        appId, localOneSignalId, null, localSubscriptionId2, SubscriptionType.EMAIL, true, "name@company.com", SubscriptionStatus.SUBSCRIBED,
                    ),
                )

            loginUserOperationExecutor.execute(operations).result shouldBe ExecutionResult.SUCCESS

            val sentTypes = sentSubscriptions.captured.map { it.type }
            sentTypes.contains(SubscriptionObjectType.ANDROID_PUSH) shouldBe sendsPush
            sentTypes.contains(SubscriptionObjectType.EMAIL) shouldBe true
        }
    }

    test("creating user will provide local to remote translations") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(remoteSubscriptionId1, SubscriptionObjectType.ANDROID_PUSH), SubscriptionObject(remoteSubscriptionId2, SubscriptionObjectType.EMAIL)),
            )
        // Given
        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
        every { mockSubscriptionsModelStore.get(any()) } returns null

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, null, null),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    localSubscriptionId1,
                    SubscriptionType.PUSH,
                    true,
                    "pushToken1",
                    SubscriptionStatus.SUBSCRIBED,
                ),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    null,
                    localSubscriptionId2,
                    SubscriptionType.EMAIL,
                    true,
                    "name@company.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
            )

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        response.idTranslations shouldBe mapOf(localOneSignalId to remoteOneSignalId, localSubscriptionId1 to remoteSubscriptionId1, localSubscriptionId2 to remoteSubscriptionId2)
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                mapOf(),
                any(),
                any(),
            )
        }
    }

    test("ensure anonymous login with no other operations will fail with FAIL_NORETRY") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                MockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        // anonymous Login request
        val operations = listOf<Operation>(LoginUserOperation(appId, localOneSignalId, null, null))

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.FAIL_NORETRY
        // ensure user is not created by the bad request
        coVerify(
            exactly = 0,
        ) { mockUserBackendService.createUser(appId, any(), any(), any()) }
    }

    test("create user maps subscriptions when backend order is different (match by id/token)") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        // backend returns EMAIL first (with token), then PUSH — out of order
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(
                    SubscriptionObject(id = remoteSubscriptionId2, type = SubscriptionObjectType.EMAIL, token = "name@company.com"),
                    SubscriptionObject(id = remoteSubscriptionId1, type = SubscriptionObjectType.ANDROID_PUSH, token = "pushToken2"),
                ),
            )

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
        every { mockSubscriptionsModelStore.get(any()) } returns null

        val executor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )

        // send PUSH then EMAIL (local IDs 1,2) — order differs from backend response
        val ops =
            listOf(
                LoginUserOperation(appId, localOneSignalId, null, null),
                CreateSubscriptionOperation(appId, localOneSignalId, null, localSubscriptionId1, SubscriptionType.PUSH, true, "pushToken2", SubscriptionStatus.SUBSCRIBED),
                CreateSubscriptionOperation(appId, localOneSignalId, null, localSubscriptionId2, SubscriptionType.EMAIL, true, "name@company.com", SubscriptionStatus.SUBSCRIBED),
            )

        // When
        val response = executor.execute(ops)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        // ensure local to remote mapping is correct despite different order
        response.idTranslations shouldBe
            mapOf(
                localOneSignalId to remoteOneSignalId,
                // push
                localSubscriptionId1 to remoteSubscriptionId1,
                // email
                localSubscriptionId2 to remoteSubscriptionId2,
            )
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mapOf(), any(), any()) }
    }

    test("create user maps push subscription by type when id and token don't match (case for deleted push sub)") {
        // Given
        val mockUserBackendService = mockk<IUserBackendService>()
        // simulate server-side push sub recreated with new ID and no token; must match by type
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(
                    SubscriptionObject(id = remoteSubscriptionId1, type = SubscriptionObjectType.ANDROID_PUSH, token = null),
                ),
            )

        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()
        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()

        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
        // provide a local push model so the executor can hydrate its id
        val localPushModel = SubscriptionModel().apply { id = localSubscriptionId1 }
        every { mockSubscriptionsModelStore.get(localSubscriptionId1) } returns localPushModel

        val configModelStore = MockHelper.configModelStore()
        // assume current push sub is the local one we are creating
        configModelStore.model.pushSubscriptionId = localSubscriptionId1

        val executor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                configModelStore,
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )

        val ops =
            listOf(
                LoginUserOperation(appId, localOneSignalId, null, null),
                CreateSubscriptionOperation(appId, localOneSignalId, null, localSubscriptionId1, SubscriptionType.PUSH, true, "pushToken1", SubscriptionStatus.SUBSCRIBED),
            )

        // When
        val response = executor.execute(ops)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        // should map by type and update both idTranslations and local model
        response.idTranslations shouldBe
            mapOf(
                localOneSignalId to remoteOneSignalId,
                localSubscriptionId1 to remoteSubscriptionId1,
            )
        localPushModel.id shouldBe remoteSubscriptionId1
        // pushSubscriptionId should be updated from local to remote id
        configModelStore.model.pushSubscriptionId shouldBe remoteSubscriptionId1
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mapOf(), any(), any()) }
    }

    test("IV active: loginUser with existingOnesignalId + externalId goes straight to createUser, skipping optimistic SetAliasOperation") {
        // Given: IV active. Under legacy or Phase 3 this input would hit the optimistic-merge
        // SetAliasOperation path; under IV we must skip that because IdentityOperationExecutor
        // would resolve alias to (external_id, newExternalId) and target the wrong user.
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(),
            )

        // Strict mock: if the optimistic-merge path is reached, the test fails because no
        // `execute` stub is registered on IdentityOperationExecutor.
        val mockIdentityOperationExecutor = mockk<IdentityOperationExecutor>()

        val mockIdentityModelStore = MockHelper.identityModelStore()
        val mockPropertiesModelStore = MockHelper.propertiesModelStore()
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()

        val loginUserOperationExecutor =
            LoginUserOperationExecutor(
                mockIdentityOperationExecutor,
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                mockIdentityModelStore,
                mockPropertiesModelStore,
                mockSubscriptionsModelStore,
                MockHelper.configModelStore(),
                MockHelper.languageContext(),
                getJwtTokenStore(),
                getIdentityVerificationService(newCodePathsRun = true, ivBehaviorActive = true),
                mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )

        // LoginUserOperation has existingOnesignalId AND externalId — the input shape that
        // triggers the optimistic-merge branch under legacy.
        val operations =
            listOf<Operation>(
                LoginUserOperation(appId, localOneSignalId, "new-external-id", "existing-osid"),
            )

        // When
        val response = loginUserOperationExecutor.execute(operations)

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                mapOf(IdentityConstants.EXTERNAL_ID to "new-external-id"),
                any(),
                any(),
                any(),
            )
        }
        // IdentityOperationExecutor must NOT be invoked (strict mock enforces this via kotest's
        // unstubbed-call failure; coVerify(exactly = 0) makes the expectation explicit).
        coVerify(exactly = 0) { mockIdentityOperationExecutor.execute(any()) }
    }

    fun profileExecutor(
        backend: IUserBackendService,
        subscriptions: SubscriptionModelStore = SubscriptionModelStore(MockPreferencesService()),
        identityStore: IdentityModelStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId },
        propertiesStore: PropertiesModelStore = MockHelper.propertiesModelStore { it.onesignalId = localOneSignalId },
        identityExecutor: IdentityOperationExecutor = mockk(relaxed = true),
        ivActive: Boolean = false,
    ) = LoginUserOperationExecutor(
        identityExecutor,
        AndroidMockHelper.applicationService(),
        MockHelper.deviceService(),
        backend,
        identityStore,
        propertiesStore,
        subscriptions,
        MockHelper.configModelStore(),
        MockHelper.languageContext(),
        getJwtTokenStore(),
        getIdentityVerificationService(newCodePathsRun = ivActive, ivBehaviorActive = ivActive),
        mockk(relaxed = true),
    )

    fun assertProfileSubscription(
        sub: SubscriptionObject,
        token: String,
        enabled: Boolean? = null,
        notificationTypes: Int? = null,
    ) {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        sub.token shouldBe token
        sub.enabled shouldBe enabled
        sub.notificationTypes shouldBe notificationTypes
        sub.sdk shouldNotBe null
        sub.sdk shouldBe OneSignalUtils.sdkVersion
        sub.deviceModel shouldNotBe null
        sub.deviceModel shouldBe Build.MODEL
        sub.deviceOS shouldNotBe null
        sub.deviceOS shouldBe Build.VERSION.RELEASE
        sub.rooted shouldNotBe null
        sub.rooted shouldBe RootToolsInternalMethods.isRooted
        sub.netType shouldNotBe null
        sub.netType shouldBe DeviceUtils.getNetType(context)
        // Robolectric has no carrier, so only equality is checked.
        sub.carrier shouldBe DeviceUtils.getCarrierName(context)
        sub.appVersion shouldNotBe null
        sub.appVersion shouldBe AndroidUtils.getAppVersion(context)
    }

    test("matchingBackendSubscription matches by id even when another sub has the token") {
        val remaining =
            setOf(
                SubscriptionObject(id = "by-id", type = SubscriptionObjectType.EMAIL, token = "other@b.com"),
                SubscriptionObject(id = "by-token", type = SubscriptionObjectType.EMAIL, token = "a@b.com"),
            )
        val local = SubscriptionObject(type = SubscriptionObjectType.EMAIL, token = "a@b.com")

        matchingBackendSubscription(remaining, "by-id", local)?.id shouldBe "by-id"
    }

    test("matchingBackendSubscription matches by token when ids differ") {
        val remaining =
            setOf(
                SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com"),
                SubscriptionObject(id = "push-sub", type = SubscriptionObjectType.ANDROID_PUSH, token = "push-token"),
            )
        val local = SubscriptionObject(type = SubscriptionObjectType.EMAIL, token = "a@b.com")

        matchingBackendSubscription(remaining, "local-email", local)?.id shouldBe "email-sub"
    }

    test("matchingBackendSubscription matches email tokens case-insensitively") {
        val remaining =
            setOf(
                SubscriptionObject(id = "other-email", type = SubscriptionObjectType.EMAIL, token = "other@b.com"),
                SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "A@B.COM"),
            )
        val local = SubscriptionObject(type = SubscriptionObjectType.EMAIL, token = "a@b.com")

        matchingBackendSubscription(remaining, "local-email", local)?.id shouldBe "email-sub"
    }

    test("matchingBackendSubscription matches a hashed email or SMS token") {
        val remaining =
            setOf(
                SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = PIIHasher.hash("a@b.com")),
                SubscriptionObject(id = "sms-sub", type = SubscriptionObjectType.SMS, token = PIIHasher.hash("+15555550100")),
            )
        val email = SubscriptionObject(type = SubscriptionObjectType.EMAIL, token = "a@b.com")
        val sms = SubscriptionObject(type = SubscriptionObjectType.SMS, token = "+15555550100")

        matchingBackendSubscription(remaining, "local-email", email)?.id shouldBe "email-sub"
        matchingBackendSubscription(remaining, "local-sms", sms)?.id shouldBe "sms-sub"
    }

    test("matchingBackendSubscription maps push by type when id and token do not match") {
        val remaining =
            setOf(SubscriptionObject(id = "push-sub", type = SubscriptionObjectType.ANDROID_PUSH, token = null))
        val local = SubscriptionObject(type = SubscriptionObjectType.ANDROID_PUSH, token = "push-token")

        matchingBackendSubscription(remaining, "local-push", local)?.id shouldBe "push-sub"
    }

    test("matchingBackendSubscription maps email or SMS by type only when one remains and it has no token") {
        val emailRemaining =
            setOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = null))
        val smsRemaining =
            setOf(SubscriptionObject(id = "sms-sub", type = SubscriptionObjectType.SMS, token = null))
        val email = SubscriptionObject(type = SubscriptionObjectType.EMAIL, token = "a@b.com")
        val sms = SubscriptionObject(type = SubscriptionObjectType.SMS, token = "+15555550100")

        matchingBackendSubscription(emailRemaining, "local-email", email)?.id shouldBe "email-sub"
        matchingBackendSubscription(smsRemaining, "local-sms", sms)?.id shouldBe "sms-sub"
    }

    test("matchingBackendSubscription does not take another email or SMS whose token did not match") {
        val remaining =
            setOf(
                SubscriptionObject(id = "other-email", type = SubscriptionObjectType.EMAIL, token = "other@b.com"),
                SubscriptionObject(id = "other-sms", type = SubscriptionObjectType.SMS, token = "+15555550999"),
            )
        val email = SubscriptionObject(type = SubscriptionObjectType.EMAIL, token = "a@b.com")
        val sms = SubscriptionObject(type = SubscriptionObjectType.SMS, token = "+15555550100")

        matchingBackendSubscription(remaining, "local-email", email) shouldBe null
        matchingBackendSubscription(remaining, "local-sms", sms) shouldBe null
    }

    test("matchingBackendSubscription does not type-fallback when two emails remain") {
        val remaining =
            setOf(
                SubscriptionObject(id = "blank-email", type = SubscriptionObjectType.EMAIL, token = null),
                SubscriptionObject(id = "other-email", type = SubscriptionObjectType.EMAIL, token = "other@b.com"),
            )
        val local = SubscriptionObject(type = SubscriptionObjectType.EMAIL, token = "a@b.com")

        matchingBackendSubscription(remaining, "local-email", local) shouldBe null
    }

    test("matchingBackendSubscription returns null when nothing matches") {
        val remaining =
            setOf(SubscriptionObject(id = "push-sub", type = SubscriptionObjectType.ANDROID_PUSH, token = "push-token"))
        val local = SubscriptionObject(type = SubscriptionObjectType.EMAIL, token = "a@b.com")

        matchingBackendSubscription(remaining, "local-email", local) shouldBe null
    }

    test("composite login sends the api method and identity-only login does not") {
        val profileBackend = mockk<IUserBackendService>()
        coEvery { profileBackend.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())
        profileExecutor(profileBackend).execute(
            listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile())),
        )
        coVerify(exactly = 1) {
            profileBackend.createUser(any(), any(), any(), any(), any(), LOGIN_WITH_PROFILE_METHOD)
        }

        val identityBackend = mockk<IUserBackendService>()
        coEvery { identityBackend.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())
        profileExecutor(identityBackend).execute(
            listOf(
                LoginUserOperation(appId, localOneSignalId, "externalId", null),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    localSubscriptionId2,
                    SubscriptionType.EMAIL,
                    true,
                    "name@company.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
            ),
        )
        coVerify(exactly = 1) {
            identityBackend.createUser(any(), any(), any(), any(), any(), null)
        }
    }

    test("composite login succeeds when the backend omits an unchanged email subscription") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com"))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        response.metadata shouldBe LoginWaitMetadata(remoteOneSignalId)
    }

    test("composite login with email only sends an Email subscription") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com"))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        response.metadata shouldBe LoginWaitMetadata(remoteOneSignalId, "email-sub")
        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        assertProfileSubscription(subs.captured.single { it.type == SubscriptionObjectType.EMAIL }, "a@b.com")
        subs.captured.none { it.type == SubscriptionObjectType.SMS } shouldBe true
    }

    test("composite login stores an email unsubscribed when enabled is false") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())

        val response =
            profileExecutor(mockUserBackendService, subscriptions, identityStore).execute(
                listOf(
                    LoginUserOperation(
                        appId,
                        localOneSignalId,
                        "externalId",
                        null,
                        OneSignalUserProfile(email = "a@b.com", emailEnabled = false),
                    ),
                ),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        assertProfileSubscription(
            subs.captured.single { it.type == SubscriptionObjectType.EMAIL },
            "a@b.com",
            enabled = false,
            notificationTypes = SubscriptionStatus.UNSUBSCRIBE.value,
        )
        subscriptions.list().single { it.type == SubscriptionType.EMAIL }.let {
            it.optedIn shouldBe false
            it.status shouldBe SubscriptionStatus.UNSUBSCRIBE
        }
    }

    test("composite login sends an email subscribed when enabled is true") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )

        profileExecutor(mockUserBackendService).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "a@b.com", emailEnabled = true),
                ),
            ),
        )

        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        assertProfileSubscription(
            subs.captured.single { it.type == SubscriptionObjectType.EMAIL },
            "a@b.com",
            enabled = true,
            notificationTypes = SubscriptionStatus.SUBSCRIBED.value,
        )
    }

    test("composite login sends an SMS subscribed when enabled is true") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "sms-sub", type = SubscriptionObjectType.SMS, token = "+15555550100")),
            )

        profileExecutor(mockUserBackendService).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(sms = "+15555550100", smsEnabled = true),
                ),
            ),
        )

        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        assertProfileSubscription(
            subs.captured.single { it.type == SubscriptionObjectType.SMS },
            "+15555550100",
            enabled = true,
            notificationTypes = SubscriptionStatus.SUBSCRIBED.value,
        )
    }

    test("composite login stores an SMS unsubscribed when enabled is false") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "sms-sub", type = SubscriptionObjectType.SMS, token = "+15555550100")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())

        profileExecutor(mockUserBackendService, subscriptions, identityStore).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(sms = "+15555550100", smsEnabled = false),
                ),
            ),
        )

        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        assertProfileSubscription(
            subs.captured.single { it.type == SubscriptionObjectType.SMS },
            "+15555550100",
            enabled = false,
            notificationTypes = SubscriptionStatus.UNSUBSCRIBE.value,
        )
        subscriptions.list().single { it.type == SubscriptionType.SMS }.let {
            it.optedIn shouldBe false
            it.status shouldBe SubscriptionStatus.UNSUBSCRIBE
        }
    }

    test("composite login applies the profile status to a grouped subscription for the same address") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        profileExecutor(mockUserBackendService).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "a@b.com", emailEnabled = false),
                ),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    IDManager.createLocalId(),
                    SubscriptionType.EMAIL,
                    true,
                    "a@b.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
            ),
        )

        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        subs.captured.single { it.type == SubscriptionObjectType.EMAIL }.let {
            it.token shouldBe "a@b.com"
            it.enabled shouldBe false
            it.notificationTypes shouldBe SubscriptionStatus.UNSUBSCRIBE.value
        }
    }

    test("composite login applies the profile status to the local record of a grouped subscription") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())
        val groupedId = IDManager.createLocalId()
        subscriptions.add(
            SubscriptionModel().apply {
                id = groupedId
                type = SubscriptionType.EMAIL
                address = "a@b.com"
                optedIn = true
                status = SubscriptionStatus.SUBSCRIBED
            },
        )

        profileExecutor(mockUserBackendService, subscriptions, identityStore).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "a@b.com", emailEnabled = false),
                ),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    groupedId,
                    SubscriptionType.EMAIL,
                    true,
                    "a@b.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
            ),
        )

        subscriptions.list().single { it.type == SubscriptionType.EMAIL }.let {
            it.id shouldBe "email-sub"
            it.optedIn shouldBe false
            it.status shouldBe SubscriptionStatus.UNSUBSCRIBE
        }
    }

    test("composite login overrides a grouped email that differs only by case") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        profileExecutor(mockUserBackendService).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "bob@example.com", emailEnabled = false),
                ),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    IDManager.createLocalId(),
                    SubscriptionType.EMAIL,
                    true,
                    "Bob@Example.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
            ),
        )

        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        subs.captured.single { it.type == SubscriptionObjectType.EMAIL }.let {
            it.enabled shouldBe false
            it.notificationTypes shouldBe SubscriptionStatus.UNSUBSCRIBE.value
        }
    }

    test("composite login leaves a grouped subscription for a different address alone") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(
                    SubscriptionObject(id = "other-sub", type = SubscriptionObjectType.EMAIL, token = "other@b.com"),
                    SubscriptionObject(id = "profile-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com"),
                ),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())
        val otherId = IDManager.createLocalId()
        subscriptions.add(
            SubscriptionModel().apply {
                id = otherId
                type = SubscriptionType.EMAIL
                address = "other@b.com"
                optedIn = true
                status = SubscriptionStatus.SUBSCRIBED
            },
        )

        profileExecutor(mockUserBackendService, subscriptions, identityStore).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "a@b.com", emailEnabled = false),
                ),
                CreateSubscriptionOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    otherId,
                    SubscriptionType.EMAIL,
                    true,
                    "other@b.com",
                    SubscriptionStatus.SUBSCRIBED,
                ),
            ),
        )

        subscriptions.list().single { it.address == "other@b.com" }.let {
            it.optedIn shouldBe true
            it.status shouldBe SubscriptionStatus.SUBSCRIBED
        }
    }

    test("composite login sends no status for an email or SMS when the flag is unset") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        profileExecutor(mockUserBackendService).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "a@b.com", sms = "+15555550100"),
                ),
            ),
        )

        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        assertProfileSubscription(subs.captured.single { it.type == SubscriptionObjectType.EMAIL }, "a@b.com")
        assertProfileSubscription(subs.captured.single { it.type == SubscriptionObjectType.SMS }, "+15555550100")
    }

    test("composite login with phone only sends an SMS subscription") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "sms-sub", type = SubscriptionObjectType.SMS, token = "+15555550100")),
            )

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(sms = "+15555550100"))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        assertProfileSubscription(subs.captured.single { it.type == SubscriptionObjectType.SMS }, "+15555550100")
        subs.captured.none { it.type == SubscriptionObjectType.EMAIL } shouldBe true
    }

    test("composite login with tags only forwards them on createUser") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(tags = mapOf("plan" to "pro")))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                mapOf(IdentityConstants.EXTERNAL_ID to "externalId"),
                any(),
                withArg { props ->
                    props.tags shouldBe mapOf("plan" to "pro")
                },
                any(),
                any(),
            )
        }
    }

    test("composite login with aliases includes them on identity and skips reserved labels") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(
                    LoginUserOperation(
                        appId,
                        localOneSignalId,
                        "externalId",
                        null,
                        OneSignalUserProfile(
                            aliases =
                            mapOf(
                                "facebook" to "bob",
                                IdentityConstants.ONESIGNAL_ID to "should-skip",
                                IdentityConstants.EXTERNAL_ID to "should-skip",
                            ),
                        ),
                    ),
                ),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                mapOf(
                    IdentityConstants.EXTERNAL_ID to "externalId",
                    "facebook" to "bob",
                ),
                any(),
                any(),
                any(),
                any(),
            )
        }
    }

    test("composite login alias conflict fails without retry") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } throws BackendException(409, "CONFLICT")

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(aliases = mapOf("facebook" to "bob")))),
            )

        response.result shouldBe ExecutionResult.FAIL_NORETRY
        response.httpStatusCode shouldBe 409
        response.httpResponse shouldBe "CONFLICT"
    }

    test("composite login malformed email fails without retry") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } throws BackendException(400, "INVALID EMAIL")

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "not-an-email"))),
            )

        response.result shouldBe ExecutionResult.FAIL_NORETRY
        response.httpStatusCode shouldBe 400
        response.httpResponse shouldBe "INVALID EMAIL"
    }

    test("composite login 404 fails without retry") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } throws BackendException(404, "NOT FOUND")

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com"))),
            )

        response.result shouldBe ExecutionResult.FAIL_NORETRY
        response.httpStatusCode shouldBe 404
    }

    test("IV composite login missing the claimed email is unauthorized") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } throws BackendException(401, "UNAUTHORIZED")

        val response =
            profileExecutor(mockUserBackendService, ivActive = true).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com"))),
            )

        response.result shouldBe ExecutionResult.FAIL_UNAUTHORIZED
        response.httpStatusCode shouldBe 401
        response.httpResponse shouldBe "UNAUTHORIZED"
    }

    test("composite login does not take another email when the profile address is absent") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "other-email", type = SubscriptionObjectType.EMAIL, token = "other@b.com")),
            )

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com"))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        (response.metadata as LoginWaitMetadata).emailSubscriptionId shouldBe null
    }

    test("composite login matches an email subscription case-insensitively") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(
                    SubscriptionObject(id = "other-email", type = SubscriptionObjectType.EMAIL, token = "other@b.com"),
                    SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "A@B.COM"),
                ),
            )

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com"))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        response.metadata shouldBe LoginWaitMetadata(remoteOneSignalId, "email-sub")
    }

    test("composite login skips hydration when current identity is a different user") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = "other-user" }
        val propertiesStore = MockHelper.propertiesModelStore { it.onesignalId = "other-user" }

        val response =
            profileExecutor(mockUserBackendService, identityStore = identityStore, propertiesStore = propertiesStore).execute(
                listOf(
                    LoginUserOperation(
                        appId,
                        localOneSignalId,
                        "externalId",
                        null,
                        OneSignalUserProfile(
                            email = "a@b.com",
                            tags = mapOf("plan" to "pro"),
                            aliases = mapOf("facebook" to "bob"),
                        ),
                    ),
                ),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        identityStore.model.onesignalId shouldBe "other-user"
        identityStore.model["facebook"] shouldBe null
        propertiesStore.model.tags["plan"] shouldBe null
    }

    test("composite login hydrates aliases tags and email subscription on success") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val propertiesStore = MockHelper.propertiesModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())

        val response =
            profileExecutor(mockUserBackendService, subscriptions, identityStore, propertiesStore).execute(
                listOf(
                    LoginUserOperation(
                        appId,
                        localOneSignalId,
                        "externalId",
                        null,
                        OneSignalUserProfile(
                            email = "a@b.com",
                            tags = mapOf("plan" to "pro"),
                            aliases = mapOf("facebook" to "bob"),
                        ),
                    ),
                ),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        identityStore.model.onesignalId shouldBe remoteOneSignalId
        identityStore.model["facebook"] shouldBe "bob"
        propertiesStore.model.tags["plan"] shouldBe "pro"
        subscriptions.list().single { it.type == SubscriptionType.EMAIL }.let {
            it.id shouldBe "email-sub"
            it.address shouldBe "a@b.com"
        }
    }

    test("composite login hydrates the backend tag set, not just the tags it sent") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(
                    IdentityConstants.ONESIGNAL_ID to remoteOneSignalId,
                    "crm_id" to "CRM-1",
                ),
                PropertiesObject(
                    tags = mapOf("plan" to "enterprise", "seats" to "40", "dropped" to null),
                    language = "fr",
                    country = "FR",
                ),
                listOf(),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val propertiesStore = MockHelper.propertiesModelStore { it.onesignalId = localOneSignalId }

        val response =
            profileExecutor(mockUserBackendService, identityStore = identityStore, propertiesStore = propertiesStore).execute(
                listOf(
                    LoginUserOperation(
                        appId,
                        localOneSignalId,
                        "externalId",
                        null,
                        OneSignalUserProfile(tags = mapOf("plan" to "pro"), aliases = mapOf("facebook" to "bob")),
                    ),
                ),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        propertiesStore.model.tags["plan"] shouldBe "enterprise"
        propertiesStore.model.tags["seats"] shouldBe "40"
        propertiesStore.model.tags["dropped"] shouldBe null
        propertiesStore.model.language shouldBe "fr"
        propertiesStore.model.country shouldBe "FR"
        identityStore.model["crm_id"] shouldBe "CRM-1"
    }

    test("composite login lets the backend value win over a stale local tag") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(tags = mapOf("tag1" to "value1")),
                listOf(),
            )
        val propertiesStore =
            MockHelper.propertiesModelStore {
                it.onesignalId = localOneSignalId
                it.tags["tag1"] = "value2"
            }

        val response =
            profileExecutor(mockUserBackendService, propertiesStore = propertiesStore).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(tags = mapOf("tag1" to "value3")))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        propertiesStore.model.tags["tag1"] shouldBe "value1"
    }

    test("composite login with existingOnesignalId still createUsers so the profile is sent") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityExecutor = mockk<IdentityOperationExecutor>()

        val response =
            profileExecutor(mockUserBackendService, identityExecutor = identityExecutor).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", "existing-osid", OneSignalUserProfile(email = "a@b.com"))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(exactly = 1) { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { identityExecutor.execute(any()) }
    }

    test("composite login from an anonymous user sends its onesignal_id so the user is merged") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to "existing-osid"), PropertiesObject(), listOf())

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", "existing-osid", OneSignalUserProfile(tags = mapOf("plan" to "pro")))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        response.idTranslations shouldBe mapOf(localOneSignalId to "existing-osid")
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(
                appId,
                mapOf(IdentityConstants.EXTERNAL_ID to "externalId", IdentityConstants.ONESIGNAL_ID to "existing-osid"),
                any(),
                any(),
                any(),
                any(),
            )
        }
    }

    test("composite login retries without onesignal_id when the external ID belongs to another user") {
        val mockUserBackendService = mockk<IUserBackendService>()
        val mergeIdentities = mapOf(IdentityConstants.EXTERNAL_ID to "externalId", IdentityConstants.ONESIGNAL_ID to "existing-osid")
        val plainIdentities = mapOf(IdentityConstants.EXTERNAL_ID to "externalId")
        coEvery { mockUserBackendService.createUser(appId, mergeIdentities, any(), any(), any(), any()) } throws
            BackendException(
                409,
                """{"errors":[{"code":"user-1","meta":{"conflicting_aliases":{"external_id":"externalId","onesignal_id":"existing-osid"}}}]}""",
            )
        coEvery { mockUserBackendService.createUser(appId, plainIdentities, any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", "existing-osid", OneSignalUserProfile(tags = mapOf("plan" to "pro")))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        response.idTranslations shouldBe mapOf(localOneSignalId to remoteOneSignalId)
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mergeIdentities, any(), any(), any(), any()) }
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, plainIdentities, any(), any(), any(), any()) }
    }

    test("composite login retries without onesignal_id when the merge attempt is not a conflict") {
        val mockUserBackendService = mockk<IUserBackendService>()
        val mergeIdentities = mapOf(IdentityConstants.EXTERNAL_ID to "externalId", IdentityConstants.ONESIGNAL_ID to "existing-osid")
        val plainIdentities = mapOf(IdentityConstants.EXTERNAL_ID to "externalId")
        coEvery { mockUserBackendService.createUser(appId, mergeIdentities, any(), any(), any(), any()) } throws
            BackendException(404, """{"errors":[{"code":"user-0","title":"User not found"}]}""")
        coEvery { mockUserBackendService.createUser(appId, plainIdentities, any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", "existing-osid", OneSignalUserProfile(tags = mapOf("plan" to "pro")))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        response.idTranslations shouldBe mapOf(localOneSignalId to remoteOneSignalId)
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mergeIdentities, any(), any(), any(), any()) }
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, plainIdentities, any(), any(), any(), any()) }
    }

    test("composite login does not retry a merge when the 409 is an alias conflict") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } throws
            BackendException(
                409,
                """{"errors":[{"code":"user-1","meta":{"conflicting_aliases":{"facebook":"bob","external_id":"externalId"}}}]}""",
            )

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", "existing-osid", OneSignalUserProfile(aliases = mapOf("facebook" to "bob")))),
            )

        response.result shouldBe ExecutionResult.FAIL_NORETRY
        response.httpStatusCode shouldBe 409
        coVerify(exactly = 1) { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) }
    }

    test("composite login does not retry a merge when the payload is invalid") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } throws BackendException(400, "INVALID EMAIL")

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(
                    LoginUserOperation(
                        appId,
                        localOneSignalId,
                        "externalId",
                        "existing-osid",
                        OneSignalUserProfile(email = "not-an-email"),
                    ),
                ),
            )

        response.result shouldBe ExecutionResult.FAIL_NORETRY
        response.httpStatusCode shouldBe 400
        coVerify(exactly = 1) { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) }
    }

    test("composite login does not retry a merge when the 409 is user-2") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } throws
            BackendException(409, """{"errors":[{"code":"user-2","title":"One or more Aliases claimed by another User"}]}""")

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", "existing-osid", OneSignalUserProfile(tags = mapOf("plan" to "pro")))),
            )

        response.result shouldBe ExecutionResult.FAIL_NORETRY
        response.httpStatusCode shouldBe 409
        coVerify(exactly = 1) { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) }
    }

    test("composite login retries without onesignal_id when the 409 body cannot be read") {
        val mockUserBackendService = mockk<IUserBackendService>()
        val mergeIdentities = mapOf(IdentityConstants.EXTERNAL_ID to "externalId", IdentityConstants.ONESIGNAL_ID to "existing-osid")
        val plainIdentities = mapOf(IdentityConstants.EXTERNAL_ID to "externalId")
        coEvery { mockUserBackendService.createUser(appId, mergeIdentities, any(), any(), any(), any()) } throws BackendException(409, "CONFLICT")
        coEvery { mockUserBackendService.createUser(appId, plainIdentities, any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        val response =
            profileExecutor(mockUserBackendService).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", "existing-osid", OneSignalUserProfile(tags = mapOf("plan" to "pro")))),
            )

        response.result shouldBe ExecutionResult.SUCCESS
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, mergeIdentities, any(), any(), any(), any()) }
        coVerify(exactly = 1) { mockUserBackendService.createUser(appId, plainIdentities, any(), any(), any(), any()) }
    }

    test("composite login does not merge when the anonymous user is still local, or under IV") {
        for ((existingId, ivActive) in listOf(IDManager.createLocalId() to false, "existing-osid" to true)) {
            val mockUserBackendService = mockk<IUserBackendService>()
            coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
                CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

            profileExecutor(mockUserBackendService, ivActive = ivActive).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", existingId, OneSignalUserProfile(tags = mapOf("plan" to "pro")))),
            )

            coVerify(exactly = 1) {
                mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), any(), any(), any(), any())
            }
        }
    }

    test("identity-only login still associates via SetAlias when existingOnesignalId is set") {
        val mockUserBackendService = mockk<IUserBackendService>()
        val identityExecutor = mockk<IdentityOperationExecutor>()
        coEvery { identityExecutor.execute(any()) } returns ExecutionResponse(ExecutionResult.SUCCESS)

        val response =
            profileExecutor(mockUserBackendService, identityExecutor = identityExecutor).execute(
                listOf(LoginUserOperation(appId, localOneSignalId, "externalId", "existing-osid")),
            )

        response.result shouldBe ExecutionResult.SUCCESS_STARTING_ONLY
        coVerify(exactly = 0) { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { identityExecutor.execute(any()) }
    }

    test("mergeProfileFrom keeps an earlier status when the later login states none") {
        val first =
            LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com", emailEnabled = false))
        val second = LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com"))

        first.mergeProfileFrom(second)

        first.email shouldBe "a@b.com"
        first.emailEnabled shouldBe false
    }

    test("mergeProfileFrom does not carry a status onto a different address") {
        val first =
            LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com", emailEnabled = false))
        val second = LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "c@d.com"))

        first.mergeProfileFrom(second)

        first.email shouldBe "c@d.com"
        first.emailEnabled shouldBe null
    }

    test("mergeProfileFrom does not carry an SMS status onto a different number") {
        val first =
            LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(sms = "+15555550100", smsEnabled = false))
        val second = LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(sms = "+15555550199"))

        first.mergeProfileFrom(second)

        first.sms shouldBe "+15555550199"
        first.smsEnabled shouldBe null
    }

    test("mergeProfileFrom takes an explicit status for a different address") {
        val first =
            LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com", emailEnabled = false))
        val second =
            LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "c@d.com", emailEnabled = true))

        first.mergeProfileFrom(second)

        first.email shouldBe "c@d.com"
        first.emailEnabled shouldBe true
    }

    test("mergeProfileFrom takes a later status when the later login states one") {
        val first =
            LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(sms = "+15555550100", smsEnabled = false))
        val second =
            LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(sms = "+15555550100", smsEnabled = true))

        first.mergeProfileFrom(second)

        first.smsEnabled shouldBe true
    }

    test("composite login hydrating a status does not enqueue a subscription operation") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())
        subscriptions.add(
            SubscriptionModel().apply {
                id = IDManager.createLocalId()
                type = SubscriptionType.EMAIL
                address = "a@b.com"
                optedIn = true
                status = SubscriptionStatus.SUBSCRIBED
            },
        )
        // Real listener over a mock repo: a HYDRATE write must not become a backend operation.
        val mockOpRepo = mockk<IOperationRepo>(relaxed = true)
        val listener =
            SubscriptionModelStoreListener(subscriptions, mockOpRepo, identityStore, MockHelper.configModelStore())
        listener.bootstrap()

        try {
            profileExecutor(mockUserBackendService, subscriptions, identityStore).execute(
                listOf(
                    LoginUserOperation(
                        appId,
                        localOneSignalId,
                        "externalId",
                        null,
                        OneSignalUserProfile(email = "a@b.com", emailEnabled = false),
                    ),
                ),
            )
        } finally {
            listener.close()
        }

        subscriptions.list().single { it.type == SubscriptionType.EMAIL }.optedIn shouldBe false
        verify(exactly = 0) { mockOpRepo.enqueue(any(), any()) }
    }

    test("composite login resubscribes an email that is unsubscribed in the local store") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())
        subscriptions.add(
            SubscriptionModel().apply {
                id = IDManager.createLocalId()
                type = SubscriptionType.EMAIL
                address = "a@b.com"
                optedIn = false
                status = SubscriptionStatus.UNSUBSCRIBE
            },
        )

        profileExecutor(mockUserBackendService, subscriptions, identityStore).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "a@b.com", emailEnabled = true),
                ),
            ),
        )

        subscriptions.list().single { it.type == SubscriptionType.EMAIL }.let {
            it.optedIn shouldBe true
            it.status shouldBe SubscriptionStatus.SUBSCRIBED
        }
    }

    test("composite login leaves a local email status alone when the flag is unset") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())
        subscriptions.add(
            SubscriptionModel().apply {
                id = IDManager.createLocalId()
                type = SubscriptionType.EMAIL
                address = "a@b.com"
                optedIn = false
                status = SubscriptionStatus.UNSUBSCRIBE
            },
        )

        profileExecutor(mockUserBackendService, subscriptions, identityStore).execute(
            listOf(LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile(email = "a@b.com"))),
        )

        subscriptions.list().single { it.type == SubscriptionType.EMAIL }.let {
            it.optedIn shouldBe false
            it.status shouldBe SubscriptionStatus.UNSUBSCRIBE
        }
    }

    test("composite login ignores an SMS status when no SMS was given") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId), PropertiesObject(), listOf())

        profileExecutor(mockUserBackendService).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "a@b.com", smsEnabled = false),
                ),
            ),
        )

        val subs = slot<List<SubscriptionObject>>()
        coVerify(exactly = 1) {
            mockUserBackendService.createUser(appId, mapOf(IdentityConstants.EXTERNAL_ID to "externalId"), capture(subs), any(), any(), any())
        }
        subs.captured.none { it.type == SubscriptionObjectType.SMS } shouldBe true
        assertProfileSubscription(subs.captured.single { it.type == SubscriptionObjectType.EMAIL }, "a@b.com")
    }

    test("composite login applies an unsubscribe to an email already in the local store") {
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(SubscriptionObject(id = "email-sub", type = SubscriptionObjectType.EMAIL, token = "a@b.com")),
            )
        val identityStore = MockHelper.identityModelStore { it.onesignalId = localOneSignalId }
        val subscriptions = SubscriptionModelStore(MockPreferencesService())
        subscriptions.add(
            SubscriptionModel().apply {
                id = IDManager.createLocalId()
                type = SubscriptionType.EMAIL
                address = "a@b.com"
                optedIn = true
                status = SubscriptionStatus.SUBSCRIBED
            },
        )

        profileExecutor(mockUserBackendService, subscriptions, identityStore).execute(
            listOf(
                LoginUserOperation(
                    appId,
                    localOneSignalId,
                    "externalId",
                    null,
                    OneSignalUserProfile(email = "a@b.com", emailEnabled = false),
                ),
            ),
        )

        subscriptions.list().single { it.type == SubscriptionType.EMAIL }.let {
            it.id shouldBe "email-sub"
            it.optedIn shouldBe false
            it.status shouldBe SubscriptionStatus.UNSUBSCRIBE
        }
    }

    test("LoginUserOperation profile fields survive JSON round trip") {
        val original =
            LoginUserOperation(
                appId,
                localOneSignalId,
                "externalId",
                "existing-osid",
                OneSignalUserProfile(
                    email = "a@b.com",
                    sms = "+15555550100",
                    tags = mapOf("plan" to "pro"),
                    aliases = mapOf("facebook" to "bob"),
                    emailEnabled = false,
                    smsEnabled = true,
                ),
            )

        val restored = LoginUserOperation()
        restored.initializeFromJson(original.toJSON())

        restored.email shouldBe "a@b.com"
        restored.emailEnabled shouldBe false
        restored.smsEnabled shouldBe true
        restored.sms shouldBe "+15555550100"
        restored.tags shouldBe mapOf("plan" to "pro")
        restored.aliases shouldBe mapOf("facebook" to "bob")
        restored.existingOnesignalId shouldBe "existing-osid"
        restored.profileLogin shouldBe true
    }

    test("mergeProfileFrom keeps the composite marker from either login") {
        val identity = LoginUserOperation(appId, localOneSignalId, "externalId", null)
        val composite = LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile())

        identity.profileLogin shouldBe false
        composite.profileLogin shouldBe true

        identity.mergeProfileFrom(composite)
        identity.profileLogin shouldBe true

        val reverseIdentity = LoginUserOperation(appId, localOneSignalId, "externalId", null)
        val reverseComposite = LoginUserOperation(appId, localOneSignalId, "externalId", null, OneSignalUserProfile())
        reverseComposite.mergeProfileFrom(reverseIdentity)
        reverseComposite.profileLogin shouldBe true
    }

    test("create user logs a missing local model at ERROR only for the current push subscription") {
        // Given: the config names localSubscriptionId1 as the device's push subscription, but the
        // store has no model for either queued key (a user switch replaced them after the ops were
        // queued, or the keys are stale ops from an older SDK). Logging every missing model at ERROR
        // floods remote telemetry when a long-stuck queue drains. Only the current push subscription
        // is worth an ERROR, because the config now points at a subscription id the store cannot hydrate.
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(
                    SubscriptionObject(id = remoteSubscriptionId1, type = SubscriptionObjectType.ANDROID_PUSH, token = "pushToken1"),
                    SubscriptionObject(id = remoteSubscriptionId2, type = SubscriptionObjectType.EMAIL, token = "name@company.com"),
                ),
            )
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
        every { mockSubscriptionsModelStore.get(any()) } returns null
        val configModelStore = MockHelper.configModelStore()
        configModelStore.model.pushSubscriptionId = localSubscriptionId1

        val executor =
            LoginUserOperationExecutor(
                mockk<IdentityOperationExecutor>(),
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                MockHelper.identityModelStore(),
                MockHelper.propertiesModelStore(),
                mockSubscriptionsModelStore,
                configModelStore,
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val ops =
            listOf(
                LoginUserOperation(appId, localOneSignalId, null, null),
                CreateSubscriptionOperation(appId, localOneSignalId, null, localSubscriptionId1, SubscriptionType.PUSH, true, "pushToken1", SubscriptionStatus.SUBSCRIBED),
                CreateSubscriptionOperation(appId, localOneSignalId, null, localSubscriptionId2, SubscriptionType.EMAIL, true, "name@company.com", SubscriptionStatus.SUBSCRIBED),
            )
        val capturedLogs = mutableListOf<OneSignalLogEvent>()
        val listener = ILogListener { event -> capturedLogs.add(event) }
        Logging.addListener(listener)

        // When
        val response =
            try {
                executor.execute(ops)
            } finally {
                Logging.removeListener(listener)
            }

        // Then: the log level split changes nothing else. Both keys are still translated and the
        // config push id still moves to the backend id.
        response.result shouldBe ExecutionResult.SUCCESS
        response.idTranslations shouldBe
            mapOf(
                localOneSignalId to remoteOneSignalId,
                localSubscriptionId1 to remoteSubscriptionId1,
                localSubscriptionId2 to remoteSubscriptionId2,
            )
        configModelStore.model.pushSubscriptionId shouldBe remoteSubscriptionId1

        val missingModelErrors = capturedLogs.filter { it.level == LogLevel.ERROR && it.entry.contains("missing a local subscription model") }
        missingModelErrors.size shouldBe 1
        missingModelErrors.single().entry shouldContain "for $localSubscriptionId1 (current push subscription)"
        missingModelErrors.single().entry shouldNotContain localSubscriptionId2

        val missingModelDebugLines = capturedLogs.filter { it.level == LogLevel.DEBUG && it.entry.contains("with no local model") }
        missingModelDebugLines.size shouldBe 1
        missingModelDebugLines.single().entry shouldContain "1 subscription(s)"
        missingModelDebugLines.single().entry shouldContain localSubscriptionId2
    }

    test("create user logs other missing model keys once at DEBUG, not once per key at ERROR") {
        // Given: neither queued key is the device's current push subscription and neither has a
        // model in the store, as in a batch of queued create ops whose models a later logout or
        // login already replaced. The translation still has to be recorded for every key so ops
        // that reference them get rewritten, but nothing is wrong on the device, so the batch gets
        // one DEBUG line instead of an ERROR per key.
        val mockUserBackendService = mockk<IUserBackendService>()
        coEvery { mockUserBackendService.createUser(any(), any(), any(), any()) } returns
            CreateUserResponse(
                mapOf(IdentityConstants.ONESIGNAL_ID to remoteOneSignalId),
                PropertiesObject(),
                listOf(
                    SubscriptionObject(id = remoteSubscriptionId1, type = SubscriptionObjectType.ANDROID_PUSH, token = "pushToken1"),
                    SubscriptionObject(id = remoteSubscriptionId2, type = SubscriptionObjectType.EMAIL, token = "name@company.com"),
                ),
            )
        val mockSubscriptionsModelStore = mockk<SubscriptionModelStore>()
        every { mockSubscriptionsModelStore.get(any()) } returns null
        val configModelStore = MockHelper.configModelStore()
        configModelStore.model.pushSubscriptionId = "current-push-subscriptionId"

        val executor =
            LoginUserOperationExecutor(
                mockk<IdentityOperationExecutor>(),
                AndroidMockHelper.applicationService(),
                MockHelper.deviceService(),
                mockUserBackendService,
                MockHelper.identityModelStore(),
                MockHelper.propertiesModelStore(),
                mockSubscriptionsModelStore,
                configModelStore,
                MockHelper.languageContext(),
                getJwtTokenStore(), getIdentityVerificationService(), mockk<com.onesignal.common.consistency.models.IConsistencyManager>(relaxed = true),
            )
        val ops =
            listOf(
                LoginUserOperation(appId, localOneSignalId, null, null),
                CreateSubscriptionOperation(appId, localOneSignalId, null, localSubscriptionId1, SubscriptionType.PUSH, true, "pushToken1", SubscriptionStatus.SUBSCRIBED),
                CreateSubscriptionOperation(appId, localOneSignalId, null, localSubscriptionId2, SubscriptionType.EMAIL, true, "name@company.com", SubscriptionStatus.SUBSCRIBED),
            )
        val capturedLogs = mutableListOf<OneSignalLogEvent>()
        val listener = ILogListener { event -> capturedLogs.add(event) }
        Logging.addListener(listener)

        // When
        val response =
            try {
                executor.execute(ops)
            } finally {
                Logging.removeListener(listener)
            }

        // Then
        response.result shouldBe ExecutionResult.SUCCESS
        response.idTranslations shouldBe
            mapOf(
                localOneSignalId to remoteOneSignalId,
                localSubscriptionId1 to remoteSubscriptionId1,
                localSubscriptionId2 to remoteSubscriptionId2,
            )
        // The current push subscription was not in the batch, so the config id is untouched.
        configModelStore.model.pushSubscriptionId shouldBe "current-push-subscriptionId"

        capturedLogs.none { it.level == LogLevel.ERROR && it.entry.contains("missing a local subscription model") } shouldBe true
        val missingModelDebugLines = capturedLogs.filter { it.level == LogLevel.DEBUG && it.entry.contains("with no local model") }
        missingModelDebugLines.size shouldBe 1
        missingModelDebugLines.single().entry shouldContain "2 subscription(s)"
        missingModelDebugLines.single().entry shouldContain localSubscriptionId1
        missingModelDebugLines.single().entry shouldContain localSubscriptionId2
    }
})
