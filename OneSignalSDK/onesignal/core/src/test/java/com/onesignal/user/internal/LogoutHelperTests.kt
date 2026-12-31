package com.onesignal.user.internal

import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.operations.Operation
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.MockHelper
import com.onesignal.mocks.MockPreferencesService
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.operations.UpdateSubscriptionOperation
import com.onesignal.user.internal.operations.impl.listeners.SubscriptionModelStoreListener
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.mockk.verifyOrder

/**
 * Unit tests for the LogoutHelper class
 *
 * These tests focus on the pure business logic of user logout operations,
 * complementing the integration tests in SDKInitTests.kt which test
 * end-to-end SDK initialization and logout behavior.
 */
class LogoutHelperTests : FunSpec({
    // Test constants - using consistent naming with SDKInitTests
    val appId = "appId"
    val externalId = "current-user"
    val onesignalId = "current-onesignal-id"

    val notifyLoggedOut = mockk<() -> Unit>(relaxed = true)

    beforeEach {
        clearMocks(notifyLoggedOut)
        Logging.logLevel = LogLevel.NONE
    }

    test("logout with no external id returns early without operations") {
        // Given - anonymous user (no external ID)
        val mockIdentityModelStore =
            MockHelper.identityModelStore { model ->
                model.externalId = null
                model.onesignalId = onesignalId
            }
        val mockUserSwitcher = mockk<UserSwitcher>(relaxed = true)
        val mockOperationRepo = mockk<IOperationRepo>(relaxed = true)
        val mockConfigModel = mockk<ConfigModel>()
        every { mockConfigModel.appId } returns appId
        val logoutLock = Any()

        val logoutHelper =
            LogoutHelper(
                identityModelStore = mockIdentityModelStore,
                userSwitcher = mockUserSwitcher,
                operationRepo = mockOperationRepo,
                configModel = mockConfigModel,
                subscriptionModelStore = mockk(relaxed = true),
                identityVerificationService = mockk(relaxed = true) {
                    every { newCodePathsRun } returns false
                    every { ivBehaviorActive } returns false
                },
                lock = logoutLock,
                notifyLoggedOut = notifyLoggedOut,
            )

        // When
        val context = logoutHelper.switchUser()
        if (context != null) logoutHelper.completeLogout(context)

        // Then - should return early without any operations
        verify(exactly = 0) { mockUserSwitcher.createAndSwitchToNewUser() }
        verify(exactly = 0) { mockOperationRepo.enqueue(any()) }
        verify(exactly = 0) { notifyLoggedOut() }
    }

    test("logout with external id creates new user and enqueues operation") {
        // Given - identified user
        val mockIdentityModelStore =
            MockHelper.identityModelStore { model ->
                model.externalId = externalId
                model.onesignalId = onesignalId
            }
        val mockUserSwitcher = mockk<UserSwitcher>(relaxed = true)
        val mockOperationRepo = mockk<IOperationRepo>(relaxed = true)
        val mockConfigModel = mockk<ConfigModel>()
        every { mockConfigModel.appId } returns appId
        val logoutLock = Any()

        val logoutHelper =
            LogoutHelper(
                identityModelStore = mockIdentityModelStore,
                userSwitcher = mockUserSwitcher,
                operationRepo = mockOperationRepo,
                configModel = mockConfigModel,
                subscriptionModelStore = mockk(relaxed = true),
                identityVerificationService = mockk(relaxed = true) {
                    every { newCodePathsRun } returns false
                    every { ivBehaviorActive } returns false
                },
                lock = logoutLock,
                notifyLoggedOut = notifyLoggedOut,
            )

        // When
        val context = logoutHelper.switchUser()
        if (context != null) logoutHelper.completeLogout(context)

        // Then - should create new user and enqueue login operation for device-scoped user
        verify(exactly = 1) { mockUserSwitcher.createAndSwitchToNewUser() }
        verify(exactly = 1) {
            mockOperationRepo.enqueue(
                withArg<LoginUserOperation> { operation ->
                    operation.appId shouldBe appId
                    operation.onesignalId shouldBe onesignalId
                    operation.externalId shouldBe null // Device-scoped user after logout
                    operation.existingOnesignalId shouldBe null
                },
            )
        }
        verify(exactly = 0) { notifyLoggedOut() }
    }

    test("logout operations happen in correct order") {
        // Given - identified user
        val mockIdentityModelStore =
            MockHelper.identityModelStore { model ->
                model.externalId = externalId
                model.onesignalId = onesignalId
            }
        val mockUserSwitcher = mockk<UserSwitcher>(relaxed = true)
        val mockOperationRepo = mockk<IOperationRepo>(relaxed = true)
        val mockConfigModel = mockk<ConfigModel>()
        every { mockConfigModel.appId } returns appId
        val logoutLock = Any()

        val logoutHelper =
            LogoutHelper(
                identityModelStore = mockIdentityModelStore,
                userSwitcher = mockUserSwitcher,
                operationRepo = mockOperationRepo,
                configModel = mockConfigModel,
                subscriptionModelStore = mockk(relaxed = true),
                identityVerificationService = mockk(relaxed = true) {
                    every { newCodePathsRun } returns false
                    every { ivBehaviorActive } returns false
                },
                lock = logoutLock,
                notifyLoggedOut = notifyLoggedOut,
            )

        // When
        val context = logoutHelper.switchUser()
        if (context != null) logoutHelper.completeLogout(context)

        // Then - operations should happen in the correct order
        verifyOrder {
            mockUserSwitcher.createAndSwitchToNewUser()
            mockOperationRepo.enqueue(any<LoginUserOperation>())
        }
    }

    test("logout is thread-safe with synchronized block") {
        // Given - identified user
        val mockIdentityModelStore =
            MockHelper.identityModelStore { model ->
                model.externalId = externalId
                model.onesignalId = onesignalId
            }
        val mockUserSwitcher = mockk<UserSwitcher>(relaxed = true)
        val mockOperationRepo = mockk<IOperationRepo>(relaxed = true)
        val mockConfigModel = mockk<ConfigModel>()
        every { mockConfigModel.appId } returns appId
        val logoutLock = Any()

        val logoutHelper =
            LogoutHelper(
                identityModelStore = mockIdentityModelStore,
                userSwitcher = mockUserSwitcher,
                operationRepo = mockOperationRepo,
                configModel = mockConfigModel,
                subscriptionModelStore = mockk(relaxed = true),
                identityVerificationService = mockk(relaxed = true) {
                    every { newCodePathsRun } returns false
                    every { ivBehaviorActive } returns false
                },
                lock = logoutLock,
                notifyLoggedOut = notifyLoggedOut,
            )

        // When - call logout multiple times concurrently
        val threads =
            (1..10).map {
                Thread {
                    val context = logoutHelper.switchUser()
                    if (context != null) logoutHelper.completeLogout(context)
                }
            }

        threads.forEach { it.start() }
        threads.forEach { it.join() }

        // Then - due to synchronization, operations should complete properly
        verify(atLeast = 1) { mockUserSwitcher.createAndSwitchToNewUser() }
        verify(atLeast = 1) { mockOperationRepo.enqueue(any()) }
    }

    listOf(externalId to 1, null to 0).forEach { (currentExternalId, expectedNotifications) ->
        test("IV logout with external id $currentExternalId notifies $expectedNotifications times and enqueues nothing") {
            val lock = Any()
            val operationRepo = mockk<IOperationRepo>(relaxed = true)
            var notifiedUnderLock = false
            every { notifyLoggedOut() } answers { notifiedUnderLock = Thread.holdsLock(lock) }
            val logoutHelper =
                LogoutHelper(
                    identityModelStore = MockHelper.identityModelStore { it.externalId = currentExternalId },
                    userSwitcher = mockk(relaxed = true),
                    operationRepo = operationRepo,
                    configModel = mockk { every { pushSubscriptionId } returns null },
                    subscriptionModelStore = mockk(relaxed = true),
                    identityVerificationService = mockk {
                        every { newCodePathsRun } returns true
                        every { ivBehaviorActive } returns true
                    },
                    lock = lock,
                    notifyLoggedOut = notifyLoggedOut,
                )

            logoutHelper.switchUser()?.let { logoutHelper.completeLogout(it) }

            verify(exactly = expectedNotifications) { notifyLoggedOut() }
            verify(exactly = 0) { operationRepo.enqueue(any()) }
            notifiedUnderLock shouldBe false
        }
    }

    test("switchUserIv marks current push sub as internally disabled before switching users") {
        // Given - IV active, push sub model in store
        val pushSubId = "push-sub-id"
        val pushSubModel =
            SubscriptionModel().apply {
                id = pushSubId
                type = SubscriptionType.PUSH
            }
        val mockSubscriptionModelStore = mockk<SubscriptionModelStore>(relaxed = true)
        every { mockSubscriptionModelStore.get(pushSubId) } returns pushSubModel
        val mockUserSwitcher = mockk<UserSwitcher>(relaxed = true)
        val mockConfigModel = mockk<ConfigModel>()
        every { mockConfigModel.pushSubscriptionId } returns pushSubId

        // When
        val handled = switchUserIv(mockUserSwitcher, mockSubscriptionModelStore, mockConfigModel, ivBehaviorActive = true)

        // Then
        handled shouldBe true

        // Order: flag must be set on the OLD push sub BEFORE the user-switch — setting it
        // with the default NORMAL tag fires an UpdateSubscriptionOperation against the OLD
        // user with their still-valid JWT, telling the backend that this device's push
        // subscription is unsubscribing as the user logs out.
        verifyOrder {
            mockSubscriptionModelStore.get(pushSubId)
            mockUserSwitcher.createAndSwitchToNewUser(suppressBackendOperation = true)
        }

        // The flag is set on the model (verified via the underlying property).
        pushSubModel.isDisabledInternally shouldBe true
    }

    test("switchUserIv returns false when IV behavior is inactive") {
        // Given - Phase 3: new code path on, IV behavior off
        val mockSubscriptionModelStore = mockk<SubscriptionModelStore>(relaxed = true)
        val mockUserSwitcher = mockk<UserSwitcher>(relaxed = true)
        val mockConfigModel = mockk<ConfigModel>(relaxed = true)

        // When
        val handled = switchUserIv(mockUserSwitcher, mockSubscriptionModelStore, mockConfigModel, ivBehaviorActive = false)

        // Then - falls through to legacy logout flow; no IV-specific calls.
        handled shouldBe false
        verify(exactly = 0) { mockUserSwitcher.createAndSwitchToNewUser(suppressBackendOperation = any()) }
        verify(exactly = 0) { mockSubscriptionModelStore.get(any()) }
    }

    /** Logs out under IV with a config that names "lost-id" and a store that only has [replacement]. */
    fun logoutWithLostPushModel(
        replacement: SubscriptionModel?,
        configId: String = "lost-id",
        expectedConfigId: String = configId,
    ): List<UpdateSubscriptionOperation> {
        val subscriptionModelStore = SubscriptionModelStore(MockPreferencesService())
        replacement?.let { subscriptionModelStore.add(it, ModelChangeTags.NO_PROPOGATE) }
        val identityModelStore = MockHelper.identityModelStore { it.onesignalId = onesignalId }
        val configModelStore = MockHelper.configModelStore { it.pushSubscriptionId = configId }
        val enqueued = mutableListOf<Operation>()
        val operationRepo = mockk<IOperationRepo>(relaxed = true)
        every { operationRepo.enqueue(capture(enqueued), any()) } just runs
        SubscriptionModelStoreListener(subscriptionModelStore, operationRepo, identityModelStore, configModelStore).bootstrap()

        switchUserIv(mockk(relaxed = true), subscriptionModelStore, configModelStore.model, ivBehaviorActive = true)

        configModelStore.model.pushSubscriptionId shouldBe expectedConfigId
        val updates = enqueued.map { it as UpdateSubscriptionOperation }
        updates.forEach {
            it.onesignalId shouldBe onesignalId
            it.enabled shouldBe false
            it.status shouldBe SubscriptionStatus.UNSUBSCRIBE
        }
        return updates
    }

    fun replacementPush(replacementId: String) =
        SubscriptionModel().apply {
            id = replacementId
            type = SubscriptionType.PUSH
            optedIn = true
            address = "token"
            status = SubscriptionStatus.SUBSCRIBED
        }

    test("switchUserIv unsubscribes the config's push subscription when its model is lost") {
        logoutWithLostPushModel(null).map { it.subscriptionId } shouldBe listOf("lost-id")
    }

    test("switchUserIv also disables a local replacement for a lost push model") {
        val updates = logoutWithLostPushModel(replacementPush("local-replacement"))

        updates.map { it.subscriptionId } shouldBe listOf("local-replacement", "lost-id")
        updates.last().address shouldBe "token"
    }

    test("switchUserIv disables both a replacement the backend already created and the subscription it replaced") {
        val updates = logoutWithLostPushModel(replacementPush("replacement-id"), expectedConfigId = "replacement-id")

        updates.map { it.subscriptionId } shouldBe listOf("replacement-id", "lost-id")
        updates.map { it.address } shouldBe listOf("token", "")
    }

    test("switchUserIv sends nothing for a lost push model the backend never had") {
        logoutWithLostPushModel(null, configId = "local-lost") shouldBe emptyList()
    }
})
