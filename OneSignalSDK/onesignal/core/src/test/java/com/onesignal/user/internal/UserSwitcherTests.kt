package com.onesignal.user.internal

import android.content.Context
import com.onesignal.common.AndroidUtils
import com.onesignal.common.IDManager
import com.onesignal.common.OneSignalUtils
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.services.ServiceProvider
import com.onesignal.core.internal.application.IApplicationService
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.operations.CachedLocalUser
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.preferences.IPreferencesService
import com.onesignal.core.internal.preferences.getLegacyPlayerId
import com.onesignal.core.internal.preferences.getLegacyUserSyncValues
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.MockHelper
import com.onesignal.user.internal.backend.IdentityConstants
import com.onesignal.user.internal.identity.IdentityModel
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.operations.LoginUserFromSubscriptionOperation
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.operations.impl.listeners.SubscriptionModelStoreListener
import com.onesignal.user.internal.properties.PropertiesModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.json.JSONObject
import java.util.Collections

// Mocks used by every test in this file
private class Mocks {
    // Test constants - using consistent naming with SDKInitTests
    val appId = "appId"
    val testOneSignalId = "test-onesignal-id"
    val newOneSignalId = "new-onesignal-id"
    val testExternalId = "test-external-id"
    val testSubscriptionId = "test-subscription-id"
    val testCarrier = "test-carrier"
    val testDeviceOS = "13"
    val testAppVersion = "1.0.0"
    val legacyPlayerId = "legacy-player-id"
    val legacyUserSyncJson = """{"notification_types":1,"identifier":"test-token"}"""

    val mockContext = mockk<Context>(relaxed = true)
    val mockPreferencesService = mockk<IPreferencesService>(relaxed = true)
    val mockOperationRepo = mockk<IOperationRepo>(relaxed = true)
    val mockApplicationService =
        mockk<IApplicationService>(relaxed = true).apply {
            every { appContext } returns mockContext
        }
    val mockServices =
        mockk<ServiceProvider>(relaxed = true).apply {
            every { getService(IApplicationService::class.java) } returns mockApplicationService
        }
    val mockConfigModel = mockk<ConfigModel>(relaxed = true)
    val mockOneSignalUtils = spyk(OneSignalUtils)

    // No longer need DeviceUtils - we'll pass carrier name directly
    val mockAndroidUtils = spyk(AndroidUtils)
    val mockIdManager = mockk<IDManager>(relaxed = true)

    // Create fresh model stores for each test to avoid concurrent modification
    fun createIdentityModelStore(): IdentityModelStore {
        val store = MockHelper.identityModelStore()
        // Set up replace method to actually update the model reference
        every { store.replace(any()) } answers {
            val newModel = firstArg<IdentityModel>()
            every { store.model } returns newModel
        }
        return store
    }

    fun createPropertiesModelStore() = mockk<PropertiesModelStore>(relaxed = true)

    // Keep references to the latest created stores for verification in tests
    var identityModelStore: IdentityModelStore? = null
    var propertiesModelStore: PropertiesModelStore? = null
    var subscriptionModelStore: SubscriptionModelStore? = null

    fun createSubscriptionModelStore(): SubscriptionModelStore {
        // Use a synchronized list to prevent ConcurrentModificationException
        val subscriptionList = mutableListOf<SubscriptionModel>().let { Collections.synchronizedList(it) }
        val mockSubscriptionStore = mockk<SubscriptionModelStore>(relaxed = true)
        every { mockSubscriptionStore.list() } answers { synchronized(subscriptionList) { subscriptionList.toList() } }
        every { mockSubscriptionStore.add(any<SubscriptionModel>(), any()) } answers {
            synchronized(subscriptionList) { subscriptionList.add(firstArg()) }
        }
        every { mockSubscriptionStore.clear(any()) } answers {
            synchronized(subscriptionList) { subscriptionList.clear() }
        }
        every { mockSubscriptionStore.replaceAll(any<List<SubscriptionModel>>(), any(), any()) } answers {
            synchronized(subscriptionList) {
                subscriptionList.clear()
                subscriptionList.addAll(firstArg())
            }
        }
        return mockSubscriptionStore
    }

    init {
        // Set up default mock behaviors
        every { mockConfigModel.appId } returns appId
        every { mockConfigModel.pushSubscriptionId } returns testSubscriptionId
        every { mockIdManager.createLocalId() } returns newOneSignalId
        every { mockOneSignalUtils.sdkVersion } returns "5.0.0"
        every { mockAndroidUtils.getAppVersion(any()) } returns testAppVersion
        every { mockPreferencesService.getString(any(), any()) } returns null
        every { mockPreferencesService.getLegacyPlayerId() } returns null
        every { mockPreferencesService.getLegacyUserSyncValues() } returns legacyUserSyncJson
        every { mockOperationRepo.enqueue(any()) } just runs
    }

    fun createUserSwitcher(): UserSwitcher {
        // Create fresh instances for this test
        identityModelStore = createIdentityModelStore()
        propertiesModelStore = createPropertiesModelStore()
        subscriptionModelStore = createSubscriptionModelStore()

        return UserSwitcher(
            preferencesService = mockPreferencesService,
            operationRepo = mockOperationRepo,
            services = mockServices,
            idManager = mockIdManager,
            identityModelStore = identityModelStore!!,
            propertiesModelStore = propertiesModelStore!!,
            subscriptionModelStore = subscriptionModelStore!!,
            configModel = mockConfigModel,
            oneSignalUtils = mockOneSignalUtils,
            carrierName = testCarrier,
            deviceOS = testDeviceOS,
            androidUtils = mockAndroidUtils,
            appContextProvider = { mockContext },
        )
    }

    fun createExistingSubscription(): SubscriptionModel {
        return SubscriptionModel().apply {
            id = testSubscriptionId
            type = SubscriptionType.PUSH
            optedIn = false
            address = "existing-token"
            status = SubscriptionStatus.UNSUBSCRIBE
        }
    }

    val cachedLocalOneSignalId = "local-cached-onesignal-id"

    /**
     * A UserSwitcher over a cached user whose OneSignal ID is still local, which is what a process
     * killed before the user was created on the server leaves on disk. IDManager is a relaxed mock
     * here, so local ids are only recognized once isLocalId answers like the real one.
     */
    fun createUserSwitcherWithCachedLocalUser(pushSubscription: SubscriptionModel? = null): UserSwitcher {
        every { mockIdManager.isLocalId(any()) } answers { firstArg<String>().startsWith("local-") }
        val userSwitcher = createUserSwitcher()
        identityModelStore!!.model.onesignalId = cachedLocalOneSignalId
        if (pushSubscription != null) {
            subscriptionModelStore!!.add(pushSubscription, ModelChangeTags.NO_PROPOGATE)
        }
        return userSwitcher
    }

    fun handedOverCachedLocalUser(): CachedLocalUser {
        val handedOver = slot<CachedLocalUser>()
        verify(exactly = 1) { mockOperationRepo.setCachedLocalUser(capture(handedOver)) }
        return handedOver.captured
    }
}

/**
 * Unit tests for the UserSwitcher class
 *
 * These tests focus on the pure business logic of user switching operations,
 * complementing the integration tests in SDKInitTests.kt which test
 * end-to-end SDK initialization and user switching behavior.
 */
class UserSwitcherTests : FunSpec({

    beforeEach {
        Logging.logLevel = LogLevel.NONE
        // Clear mock recorded calls between tests to prevent verification issues
        // Note: We can't clear all mocks here since they're created per-test
    }

    test("createAndSwitchToNewUser creates new user with generated ID") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()

        // When
        userSwitcher.createAndSwitchToNewUser()

        // Then - verify basic user creation flow
        verify(atLeast = 1) { mocks.mockIdManager.createLocalId() }
        verify(exactly = 0) { mocks.subscriptionModelStore!!.clear(any()) }
        verify(exactly = 1) { mocks.identityModelStore!!.replace(any()) }
        verify(exactly = 1) { mocks.propertiesModelStore!!.replace(any()) }
        verify(exactly = 1) {
            mocks.subscriptionModelStore!!.replaceAll(any<List<SubscriptionModel>>(), ModelChangeTags.NO_PROPOGATE, ModelChangeTags.NORMAL)
        }
    }

    test("createAndSwitchToNewUser with modify lambda applies modifications") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()

        // When
        userSwitcher.createAndSwitchToNewUser { identityModel, _ ->
            identityModel.externalId = mocks.testExternalId
        }

        // Then - verify that the modify lambda is called and user creation happens
        verify(exactly = 1) { mocks.identityModelStore!!.replace(any()) }
        verify(exactly = 1) { mocks.propertiesModelStore!!.replace(any()) }
    }

    test("createAndSwitchToNewUser with suppressBackendOperation prevents propagation") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()

        // When
        userSwitcher.createAndSwitchToNewUser(suppressBackendOperation = true)

        // Then - should use NO_PROPOGATE tag for subscription updates
        verify(exactly = 1) {
            mocks.subscriptionModelStore!!.replaceAll(any<List<SubscriptionModel>>(), ModelChangeTags.NO_PROPOGATE, ModelChangeTags.NO_PROPOGATE)
        }
    }

    test("createAndSwitchToNewUser preserves existing subscription data") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        val existingSubscription = mocks.createExistingSubscription()
        mocks.subscriptionModelStore!!.add(existingSubscription, ModelChangeTags.NO_PROPOGATE)

        // When
        userSwitcher.createAndSwitchToNewUser()

        // Then - new subscription should be created and model stores updated
        verify(exactly = 1) { mocks.subscriptionModelStore!!.list() }
        verify(exactly = 1) {
            mocks.subscriptionModelStore!!.replaceAll(any<List<SubscriptionModel>>(), ModelChangeTags.NO_PROPOGATE, ModelChangeTags.NORMAL)
        }
    }

    test("createAndSwitchToNewUser moves the config's push subscription when the store lost its model") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()

        // When
        userSwitcher.createAndSwitchToNewUser()

        // Then
        mocks.subscriptionModelStore!!.list().single().id shouldBe mocks.testSubscriptionId
        verify { mocks.mockConfigModel.pushSubscriptionId = mocks.testSubscriptionId }
    }

    test("createAndSwitchToNewUser gives a replacement push model the config's push subscription id") {
        // Given
        val mocks = Mocks()
        every { mocks.mockIdManager.isLocalId(any()) } answers { firstArg<String>().startsWith("local-") }
        val userSwitcher = mocks.createUserSwitcher()
        val replacement =
            mocks.createExistingSubscription().apply {
                id = "local-replacement"
                optedIn = true
                status = SubscriptionStatus.SUBSCRIBED
            }
        mocks.subscriptionModelStore!!.add(replacement, ModelChangeTags.NO_PROPOGATE)

        // When
        userSwitcher.createAndSwitchToNewUser()

        // Then
        val newPushModel = mocks.subscriptionModelStore!!.list().single()
        newPushModel.id shouldBe mocks.testSubscriptionId
        newPushModel.address shouldBe "existing-token"
        newPushModel.status shouldBe SubscriptionStatus.SUBSCRIBED
        verify(exactly = 1) { mocks.mockOperationRepo.removeSubscriptionOperations("local-replacement") }
    }

    test("createAndSwitchToNewUser keeps the queued operations of a local push subscription it carries over") {
        // Given
        val mocks = Mocks()
        every { mocks.mockIdManager.isLocalId(any()) } answers { firstArg<String>().startsWith("local-") }
        every { mocks.mockConfigModel.pushSubscriptionId } returns "local-push"
        val userSwitcher = mocks.createUserSwitcher()
        mocks.subscriptionModelStore!!.add(
            mocks.createExistingSubscription().apply { id = "local-push" },
            ModelChangeTags.NO_PROPOGATE,
        )

        // When
        userSwitcher.createAndSwitchToNewUser()

        // Then
        mocks.subscriptionModelStore!!.list().single().id shouldBe "local-push"
        verify(exactly = 0) { mocks.mockOperationRepo.removeSubscriptionOperations(any()) }
    }

    test("createAndSwitchToNewUser does not keep a replacement the server created without a token") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        mocks.subscriptionModelStore!!.add(
            mocks.createExistingSubscription().apply {
                id = "server-replacement"
                address = ""
            },
            ModelChangeTags.NO_PROPOGATE,
        )

        // When
        userSwitcher.createAndSwitchToNewUser()

        // Then
        mocks.subscriptionModelStore!!.list().single().id shouldBe mocks.testSubscriptionId
    }

    test("createPushSubscriptionFromLegacySync creates subscription from legacy data") {
        // Given
        val mocks = Mocks()
        val legacyUserSyncJSON = JSONObject(mocks.legacyUserSyncJson)
        val mockConfigModel = mockk<ConfigModel>(relaxed = true)
        val mockSubscriptionModelStore = mockk<SubscriptionModelStore>(relaxed = true)
        val userSwitcher = mocks.createUserSwitcher()

        // When
        val result =
            userSwitcher.createPushSubscriptionFromLegacySync(
                legacyPlayerId = mocks.legacyPlayerId,
                legacyUserSyncJSON = legacyUserSyncJSON,
                configModel = mockConfigModel,
                subscriptionModelStore = mockSubscriptionModelStore,
                appContext = mocks.mockContext,
            )

        // Then
        result shouldBe true
        verify(exactly = 1) { mockConfigModel.pushSubscriptionId = mocks.legacyPlayerId }
        verify(exactly = 1) { mockSubscriptionModelStore.add(any(), ModelChangeTags.NO_PROPOGATE) }
    }

    test("createAndSwitchToNewUser carries a remote disable onto the new push model") {
        // Uses -22 rather than -31 so the assertions below also prove the exact recorded code
        // survives the switch instead of every remote disable collapsing to one status.
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        val disabledPushModel =
            SubscriptionModel().apply {
                id = mocks.testSubscriptionId
                type = SubscriptionType.PUSH
                address = "test-token"
                optedIn = true
                remoteDisabledReason = SubscriptionStatus.MANUALLY_UNSUBSCRIBED.value
            }
        mocks.subscriptionModelStore!!.add(disabledPushModel, ModelChangeTags.NO_PROPOGATE)

        // When
        userSwitcher.createAndSwitchToNewUser()

        // Then the login create for the new user still reports the subscription disabled
        val newPushModel = mocks.subscriptionModelStore!!.list().first { it.type == SubscriptionType.PUSH }
        newPushModel.remoteDisabledReason shouldBe SubscriptionStatus.MANUALLY_UNSUBSCRIBED.value
        val (enabled, status) = SubscriptionModelStoreListener.getSubscriptionEnabledAndStatus(newPushModel)
        enabled shouldBe false
        status shouldBe SubscriptionStatus.MANUALLY_UNSUBSCRIBED
    }

    test("createAndSwitchToNewUser carries the opt-in guard onto the new push model") {
        // The guard lives in memory rather than as a model property, so it is not carried by the
        // copy of the reason beside it. Without it, a login landing between an opt-in and its write
        // lets a fetch issued before that write record the disable the opt-in just cleared.
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        val optedInPushModel =
            SubscriptionModel().apply {
                id = mocks.testSubscriptionId
                type = SubscriptionType.PUSH
                address = "test-token"
                optedIn = true
                remoteDisableClearedByUser = true
            }
        mocks.subscriptionModelStore!!.add(optedInPushModel, ModelChangeTags.NO_PROPOGATE)

        // When
        userSwitcher.createAndSwitchToNewUser()

        // Then
        val newPushModel = mocks.subscriptionModelStore!!.list().first { it.type == SubscriptionType.PUSH }
        newPushModel.remoteDisableClearedByUser shouldBe true
    }

    test("initUser with forceCreateUser creates new user") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        mocks.identityModelStore!!.model.onesignalId = mocks.newOneSignalId

        // When
        userSwitcher.initUser(forceCreateUser = true)

        // Then - should create user and enqueue login operation
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any<LoginUserOperation>()) }
    }

    test("initUser without force create but no existing OneSignal ID creates new user") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        // Remove OneSignal ID property completely to simulate no existing user
        mocks.identityModelStore!!.model.remove(IdentityConstants.ONESIGNAL_ID)

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then - should create user because no existing OneSignal ID
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any<LoginUserOperation>()) }
    }

    test("initUser with existing OneSignal ID and no force create does nothing") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        // Set up existing OneSignal ID
        mocks.identityModelStore!!.model.onesignalId = mocks.testOneSignalId

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then - should not create new user or enqueue operations
        verify(exactly = 0) { mocks.mockOperationRepo.enqueue(any()) }
        // Note: Don't verify createLocalId count as it might be called during setup
    }

    test("initUser with legacy player ID creates user from legacy data") {
        // Given
        val mocks = Mocks()
        every { mocks.mockPreferencesService.getLegacyPlayerId() } returns mocks.legacyPlayerId
        every { mocks.mockPreferencesService.getLegacyUserSyncValues() } returns mocks.legacyUserSyncJson
        val userSwitcher = mocks.createUserSwitcher()

        // When
        userSwitcher.initUser(forceCreateUser = true)

        // Then - should handle legacy migration path
        verify(exactly = 1) { mocks.mockPreferencesService.getLegacyPlayerId() }
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any<LoginUserFromSubscriptionOperation>()) }
    }

    // New focused tests for decomposed methods

    test("createNewUser creates device-scoped user and enqueues LoginUserOperation") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        // Remove existing OneSignal ID to trigger user creation
        mocks.identityModelStore!!.model.remove(IdentityConstants.ONESIGNAL_ID)

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then - should create new user and enqueue standard login operation
        verify(atLeast = 1) { mocks.mockIdManager.createLocalId() }
        verify(exactly = 1) { mocks.identityModelStore!!.replace(any()) }
        verify(exactly = 1) { mocks.propertiesModelStore!!.replace(any()) }
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any()) }
    }

    test("migrateFromLegacyUser handles v4 to v5 migration with legacy sync data") {
        // Given
        val mocks = Mocks()
        every { mocks.mockPreferencesService.getLegacyPlayerId() } returns mocks.legacyPlayerId
        every { mocks.mockPreferencesService.getLegacyUserSyncValues() } returns mocks.legacyUserSyncJson
        every { mocks.mockPreferencesService.saveString(any(), any(), any()) } just runs
        val userSwitcher = mocks.createUserSwitcher()

        // When
        userSwitcher.initUser(forceCreateUser = true)

        // Then - should migrate legacy data and enqueue subscription-based login
        verify(exactly = 1) { mocks.mockPreferencesService.getLegacyPlayerId() }
        verify(exactly = 1) { mocks.mockPreferencesService.getLegacyUserSyncValues() }
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any()) }
        // Should clear legacy player ID after migration
        verify(exactly = 1) { mocks.mockPreferencesService.saveString(any(), any(), null) }
    }

    test("migrateFromLegacyUser handles v4 to v5 migration without legacy sync data") {
        // Given
        val mocks = Mocks()
        every { mocks.mockPreferencesService.getLegacyPlayerId() } returns mocks.legacyPlayerId
        every { mocks.mockPreferencesService.getLegacyUserSyncValues() } returns null
        every { mocks.mockPreferencesService.saveString(any(), any(), any()) } just runs
        val userSwitcher = mocks.createUserSwitcher()

        // When
        userSwitcher.initUser(forceCreateUser = true)

        // Then - should still migrate but without creating subscription from sync data
        verify(exactly = 1) { mocks.mockPreferencesService.getLegacyPlayerId() }
        verify(exactly = 1) { mocks.mockPreferencesService.getLegacyUserSyncValues() }
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any()) }
        // Should still clear legacy player ID
        verify(exactly = 1) { mocks.mockPreferencesService.saveString(any(), any(), null) }
    }

    test("initUser with forceCreateUser=true always creates new user even with existing OneSignal ID") {
        // Given
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcher()
        // Set up existing OneSignal ID
        mocks.identityModelStore!!.model.onesignalId = mocks.testOneSignalId

        // When
        userSwitcher.initUser(forceCreateUser = true)

        // Then - should create new user despite existing ID
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any()) }
        verify(atLeast = 1) { mocks.mockIdManager.createLocalId() }
    }

    test("initUser delegates to createNewUser when no legacy player ID exists") {
        // Given
        val mocks = Mocks()
        every { mocks.mockPreferencesService.getLegacyPlayerId() } returns null
        val userSwitcher = mocks.createUserSwitcher()
        mocks.identityModelStore!!.model.remove(IdentityConstants.ONESIGNAL_ID)

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then - should follow new user creation path
        verify(exactly = 1) { mocks.mockPreferencesService.getLegacyPlayerId() }
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any()) }
    }

    test("initUser delegates to migrateFromLegacyUser when legacy player ID exists") {
        // Given
        val mocks = Mocks()
        every { mocks.mockPreferencesService.getLegacyPlayerId() } returns mocks.legacyPlayerId
        every { mocks.mockPreferencesService.getLegacyUserSyncValues() } returns null
        every { mocks.mockPreferencesService.saveString(any(), any(), any()) } just runs
        val userSwitcher = mocks.createUserSwitcher()

        // When
        userSwitcher.initUser(forceCreateUser = true)

        // Then - should follow legacy migration path
        verify(exactly = 1) { mocks.mockPreferencesService.getLegacyPlayerId() }
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any()) }
    }

    // SDK-5776. A process killed within about half a second of the first initialize saves the new
    // user's identity but not the operations that create it. The next launch takes the cached-user
    // path below, which used to enqueue nothing, so the user was never created. initUser now hands
    // the operation repo a snapshot of such a user, taken here because this runs before any call
    // from the app can switch to another user.

    test("initUser hands a cached user with a local OneSignal ID to the operation repo") {
        // Given
        val mocks = Mocks()
        val subscribedPush =
            SubscriptionModel().apply {
                id = mocks.testSubscriptionId
                type = SubscriptionType.PUSH
                optedIn = true
                address = "push-token"
                status = SubscriptionStatus.SUBSCRIBED
            }
        val userSwitcher = mocks.createUserSwitcherWithCachedLocalUser(subscribedPush)
        mocks.identityModelStore!!.model.externalId = mocks.testExternalId
        every { mocks.mockPreferencesService.getLegacyUserSyncValues() } returns null

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then: the snapshot describes the user and its push subscription
        val snapshot = mocks.handedOverCachedLocalUser()
        snapshot.appId shouldBe mocks.appId
        snapshot.onesignalId shouldBe mocks.cachedLocalOneSignalId
        snapshot.externalId shouldBe mocks.testExternalId
        snapshot.hasLegacySyncValues shouldBe false
        val push = snapshot.pushSubscription!!
        push.id shouldBe mocks.testSubscriptionId
        push.type shouldBe SubscriptionType.PUSH
        push.address shouldBe "push-token"
        push.enabled shouldBe true
        push.status shouldBe SubscriptionStatus.SUBSCRIBED

        // and the cached-user path still enqueues nothing itself
        verify(exactly = 0) { mocks.mockOperationRepo.enqueue(any()) }
    }

    test("initUser reports the cached push subscription the way a create-subscription would") {
        // Given: opted out by the app, while the device-level status is still subscribed. The
        // snapshot carries the pair a subscription operation sends, not the raw model status.
        val mocks = Mocks()
        val optedOutPush =
            SubscriptionModel().apply {
                id = mocks.testSubscriptionId
                type = SubscriptionType.PUSH
                optedIn = false
                address = "push-token"
                status = SubscriptionStatus.SUBSCRIBED
            }
        val userSwitcher = mocks.createUserSwitcherWithCachedLocalUser(optedOutPush)

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then
        val snapshot = mocks.handedOverCachedLocalUser()
        snapshot.externalId shouldBe null
        val push = snapshot.pushSubscription!!
        push.enabled shouldBe false
        push.status shouldBe SubscriptionStatus.UNSUBSCRIBE
        SubscriptionModelStoreListener.getSubscriptionEnabledAndStatus(optedOutPush) shouldBe Pair(push.enabled, push.status)
    }

    test("initUser hands over a snapshot without a push subscription when its model is missing") {
        // Given: the config names a push subscription that the subscription store does not hold
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcherWithCachedLocalUser(pushSubscription = null)

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then
        val snapshot = mocks.handedOverCachedLocalUser()
        snapshot.onesignalId shouldBe mocks.cachedLocalOneSignalId
        snapshot.pushSubscription shouldBe null
    }

    test("initUser takes the first push model when the config has no push subscription id") {
        // Given: an install migrated by SDK 5.2.0-beta lost the push subscription id in its config.
        // RecoverConfigPushSubscription puts back the first push model's id, but it starts after
        // initUser. Without the same rule here, a stuck identified user would be created without its
        // push subscription, and the next launch finds a server id and repairs nothing.
        val mocks = Mocks()
        val email =
            SubscriptionModel().apply {
                id = "local-email-id"
                type = SubscriptionType.EMAIL
                optedIn = true
                address = "user@example.com"
                status = SubscriptionStatus.SUBSCRIBED
            }
        val push =
            SubscriptionModel().apply {
                id = mocks.testSubscriptionId
                type = SubscriptionType.PUSH
                optedIn = true
                address = "push-token"
                status = SubscriptionStatus.SUBSCRIBED
            }
        val userSwitcher = mocks.createUserSwitcherWithCachedLocalUser()
        mocks.subscriptionModelStore!!.add(email, ModelChangeTags.NO_PROPOGATE)
        mocks.subscriptionModelStore!!.add(push, ModelChangeTags.NO_PROPOGATE)
        every { mocks.mockConfigModel.pushSubscriptionId } returns null

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then
        val snapshot = mocks.handedOverCachedLocalUser().pushSubscription!!
        snapshot.id shouldBe mocks.testSubscriptionId
        snapshot.address shouldBe "push-token"
    }

    test("initUser records that v4 sync values are still on disk") {
        // Given: the repo needs this to recognize a v4 migration that may have been cut short
        val mocks = Mocks()
        every { mocks.mockPreferencesService.getLegacyUserSyncValues() } returns mocks.legacyUserSyncJson
        val userSwitcher = mocks.createUserSwitcherWithCachedLocalUser()

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then
        mocks.handedOverCachedLocalUser().hasLegacySyncValues shouldBe true
    }

    test("initUser hands over nothing for a cached user with a server OneSignal ID") {
        // Given: the common case. The user exists on the server, so there is nothing to repair.
        val mocks = Mocks()
        every { mocks.mockIdManager.isLocalId(any()) } answers { firstArg<String>().startsWith("local-") }
        val userSwitcher = mocks.createUserSwitcher()
        mocks.identityModelStore!!.model.onesignalId = mocks.testOneSignalId

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then
        verify(exactly = 0) { mocks.mockOperationRepo.setCachedLocalUser(any()) }
        verify(exactly = 0) { mocks.mockOperationRepo.enqueue(any()) }
    }

    test("initUser hands over nothing when it creates a new user") {
        // Given: a new user has a local id too, but its create operations are enqueued right here.
        // Only a user restored from disk can have lost them.
        val mocks = Mocks()
        every { mocks.mockIdManager.isLocalId(any()) } answers { firstArg<String>().startsWith("local-") }
        every { mocks.mockIdManager.createLocalId() } returns "local-new-onesignal-id"
        val userSwitcher = mocks.createUserSwitcher()
        mocks.identityModelStore!!.model.remove(IdentityConstants.ONESIGNAL_ID)

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any<LoginUserOperation>()) }
        verify(exactly = 0) { mocks.mockOperationRepo.setCachedLocalUser(any()) }
    }

    test("initUser hands over nothing when it is forced to create a user over a cached local one") {
        // Given: the app id changed, so the cached user is discarded and a new one is created
        val mocks = Mocks()
        val userSwitcher = mocks.createUserSwitcherWithCachedLocalUser()

        // When
        userSwitcher.initUser(forceCreateUser = true)

        // Then
        verify(exactly = 1) { mocks.mockOperationRepo.enqueue(any<LoginUserOperation>()) }
        verify(exactly = 0) { mocks.mockOperationRepo.setCachedLocalUser(any()) }
    }

    test("initUser does not fail when the cached push subscription cannot be read") {
        // Given: a saved push model without optedIn, whose getter throws. initUser runs inside
        // init, where a throw fails initialization on every launch, so the snapshot is skipped.
        val mocks = Mocks()
        val unreadablePush =
            SubscriptionModel().apply {
                id = mocks.testSubscriptionId
                type = SubscriptionType.PUSH
            }
        val userSwitcher = mocks.createUserSwitcherWithCachedLocalUser(unreadablePush)

        // When
        userSwitcher.initUser(forceCreateUser = false)

        // Then
        verify(exactly = 0) { mocks.mockOperationRepo.setCachedLocalUser(any()) }
    }
})
