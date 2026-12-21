package com.onesignal.core.internal.operations

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.common.consistency.models.IConsistencyManager
import com.onesignal.core.internal.operations.impl.OperationModelStore
import com.onesignal.core.internal.operations.impl.OperationRepo
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.AndroidMockHelper
import com.onesignal.mocks.CoreInternalMocks
import com.onesignal.mocks.MockHelper
import com.onesignal.mocks.MockPreferencesService
import com.onesignal.session.internal.session.operations.SessionStateModelStore
import com.onesignal.user.internal.backend.CreateUserResponse
import com.onesignal.user.internal.backend.IUserBackendService
import com.onesignal.user.internal.backend.IdentityConstants
import com.onesignal.user.internal.backend.PropertiesObject
import com.onesignal.user.internal.backend.SubscriptionObject
import com.onesignal.user.internal.backend.SubscriptionObjectType
import com.onesignal.user.internal.jwt.JwtRequirement
import com.onesignal.user.internal.jwt.JwtTokenStore
import com.onesignal.user.internal.operations.CreateSubscriptionOperation
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getNewRecordState
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.operations.SetPropertyOperation
import com.onesignal.user.internal.operations.TransferSubscriptionOperation
import com.onesignal.user.internal.operations.impl.executors.IdentityOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.LoginUserOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.RefreshUserOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.SubscriptionOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.UpdateUserOperationExecutor
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

private const val APP_ID = "appId"
private const val ANONYMOUS_ID = "local-anonymous"
private const val IDENTIFIED_ID = "local-identified"
private const val EXTERNAL_ID = "external-id"

/** One Create User request as the backend service received it. */
private class CreateUserRequest(
    val identities: Map<String, String>,
    val subscriptions: List<SubscriptionObject>,
)

/**
 * A real [OperationRepo] wired to the real [LoginUserOperationExecutor], so these tests see the
 * Create User request a repaired install actually sends. Only the backend service is a mock.
 */
private class RequestHarness(
    savedOperations: List<Operation>,
    cachedUser: CachedLocalUser,
    pushSubscriptionId: String,
) {
    val requests = CopyOnWriteArrayList<CreateUserRequest>()

    val identityModelStore =
        MockHelper.identityModelStore {
            it.onesignalId = cachedUser.onesignalId
            it.externalId = cachedUser.externalId
        }
    val configModelStore =
        MockHelper.configModelStore {
            it.isInitializedWithRemote = true
            it.useIdentityVerification = JwtRequirement.NOT_REQUIRED
            it.pushSubscriptionId = pushSubscriptionId
        }
    val subscriptionModelStore =
        SubscriptionModelStore(MockPreferencesService()).also { store ->
            store.add(
                SubscriptionModel().apply {
                    id = pushSubscriptionId
                    type = SubscriptionType.PUSH
                    optedIn = true
                    address = "push-token"
                    status = SubscriptionStatus.SUBSCRIBED
                },
            )
        }

    val userBackend =
        mockk<IUserBackendService>().also { backend ->
            coEvery { backend.createUser(any(), any(), any(), any(), any(), any()) } coAnswers {
                val identities = secondArg<Map<String, String>>()
                val subscriptions = thirdArg<List<SubscriptionObject>>()
                requests.add(CreateUserRequest(identities, subscriptions))
                // The server keeps the id of a subscription it already has, and assigns one otherwise.
                val pushId = subscriptions.firstOrNull()?.id ?: "backend-push-id"
                CreateUserResponse(
                    mapOf(IdentityConstants.ONESIGNAL_ID to "backend-onesignal-id") + identities,
                    PropertiesObject(),
                    listOf(SubscriptionObject(id = pushId, type = SubscriptionObjectType.ANDROID_PUSH, token = "push-token")),
                )
            }
        }

    // Reached only when a login still carries an existingOnesignalId, to give that user the alias.
    val identityOperationExecutor = mockk<IdentityOperationExecutor>()

    private val identityVerificationService = CoreInternalMocks.identityVerificationService()
    private val jwtTokenStore = JwtTokenStore(MockPreferencesService())

    private val loginExecutor =
        LoginUserOperationExecutor(
            identityOperationExecutor,
            AndroidMockHelper.applicationService(),
            MockHelper.deviceService(),
            userBackend,
            identityModelStore,
            MockHelper.propertiesModelStore(),
            subscriptionModelStore,
            configModelStore,
            MockHelper.languageContext(),
            jwtTokenStore,
            identityVerificationService,
            mockk<IConsistencyManager>(relaxed = true),
        )

    // Everything that is not a login. These tests only look at Create User.
    private val otherExecutor =
        mockk<IOperationExecutor>().also {
            every { it.operations } returns
                listOf(
                    SubscriptionOperationExecutor.CREATE_SUBSCRIPTION,
                    UpdateUserOperationExecutor.SET_PROPERTY,
                    RefreshUserOperationExecutor.REFRESH_USER,
                )
            coEvery { it.execute(any()) } returns ExecutionResponse(ExecutionResult.SUCCESS)
        }

    val operationRepo =
        OperationRepo(
            listOf(loginExecutor, otherExecutor),
            OperationModelStore(saved(savedOperations)),
            configModelStore,
            MockHelper.systemTime(),
            getNewRecordState(configModelStore),
            jwtTokenStore,
            identityVerificationService,
            identityModelStore,
            SessionStateModelStore(MockPreferencesService()),
        ).also { it.setCachedLocalUser(cachedUser) }

    private fun saved(operations: List<Operation>): MockPreferencesService {
        val prefs = MockPreferencesService()
        val jsonArray = JSONArray()
        operations.forEach {
            it.id = UUID.randomUUID().toString()
            jsonArray.put(it.toJSON())
        }
        prefs.saveString(PreferenceStores.ONESIGNAL, PreferenceOneSignalKeys.MODEL_STORE_PREFIX + "operations", jsonArray.toString())
        return prefs
    }

    suspend fun startAndAwaitFirstRequest() {
        operationRepo.start()
        withTimeout(5_000) {
            operationRepo.awaitInitialized()
            while (requests.isEmpty()) delay(5)
        }
        // Long enough for a second, unwanted request to show up.
        delay(300)
    }
}

/**
 * SDK-5776, at the level of the request. The cases in [CachedLocalUserRepairTests] show which
 * operations the repair queues. These show what the server is then asked to do for the two stuck
 * states, which is what decides who ends up owning the device's push subscription.
 */
@RobolectricTest
class CachedLocalUserRepairRequestTests : FunSpec({

    beforeAny {
        Logging.logLevel = LogLevel.NONE
    }

    test("a repaired anonymous user is created with no identities and a new push subscription") {
        // Given: the saved identity is {A local, no external id} and nothing saved can create A.
        // The push subscription id is still local, so the server has no subscription for it yet.
        val pushId = "local-push"
        val snapshot =
            CachedLocalUser(
                APP_ID,
                ANONYMOUS_ID,
                null,
                CachedLocalUser.PushSubscription(pushId, SubscriptionType.PUSH, "push-token", true, SubscriptionStatus.SUBSCRIBED),
                hasLegacySyncValues = false,
            )
        val harness =
            RequestHarness(
                savedOperations = listOf(SetPropertyOperation(APP_ID, ANONYMOUS_ID, null, "timezone", "Europe/Paris")),
                cachedUser = snapshot,
                pushSubscriptionId = pushId,
            )

        // When
        harness.startAndAwaitFirstRequest()

        // Then: one Create User, for an anonymous user, creating the subscription
        harness.requests.size shouldBe 1
        val request = harness.requests.single()
        request.identities shouldBe emptyMap()
        request.subscriptions.size shouldBe 1
        val subscription = request.subscriptions.single()
        // A local subscription id is never sent. The server assigns one.
        subscription.id shouldBe null
        subscription.type shouldBe SubscriptionObjectType.ANDROID_PUSH
        subscription.token shouldBe "push-token"
        subscription.enabled shouldBe true
        subscription.notificationTypes shouldBe SubscriptionStatus.SUBSCRIBED.value

        // and the install is out of the stuck state, since its user and its subscription have server ids
        harness.identityModelStore.model.onesignalId shouldBe "backend-onesignal-id"
        harness.configModelStore.model.pushSubscriptionId shouldBe "backend-push-id"
        harness.subscriptionModelStore.get("backend-push-id")!!.address shouldBe "push-token"
    }

    test("a repaired identified user is upserted by external id, taking the push subscription it already has") {
        // Given: the saved identity is {B local, external id X}. B's login was saved waiting on A,
        // which nothing saved can create. The push subscription has a server id from an earlier user.
        val pushId = "live-subscription-id"
        val snapshot =
            CachedLocalUser(
                APP_ID,
                IDENTIFIED_ID,
                EXTERNAL_ID,
                CachedLocalUser.PushSubscription(pushId, SubscriptionType.PUSH, "push-token", true, SubscriptionStatus.SUBSCRIBED),
                hasLegacySyncValues = false,
            )
        val harness =
            RequestHarness(
                savedOperations =
                listOf(
                    SetPropertyOperation(APP_ID, ANONYMOUS_ID, null, "timezone", "Europe/Paris"),
                    CreateSubscriptionOperation(
                        APP_ID,
                        IDENTIFIED_ID,
                        EXTERNAL_ID,
                        pushId,
                        SubscriptionType.PUSH,
                        true,
                        "push-token",
                        SubscriptionStatus.SUBSCRIBED,
                    ),
                    LoginUserOperation(APP_ID, IDENTIFIED_ID, EXTERNAL_ID, ANONYMOUS_ID),
                ),
                cachedUser = snapshot,
                pushSubscriptionId = pushId,
            )

        // When
        harness.startAndAwaitFirstRequest()

        // Then: one Create User, keyed by the external id, naming the subscription to move to it
        harness.requests.size shouldBe 1
        val request = harness.requests.single()
        request.identities shouldBe mapOf(IdentityConstants.EXTERNAL_ID to EXTERNAL_ID)
        request.subscriptions.map { it.id } shouldBe listOf(pushId)
        request.subscriptions.single().token shouldBe "push-token"

        // and no attempt to give the alias to the anonymous user, which does not exist
        coVerify(exactly = 0) { harness.identityOperationExecutor.execute(any()) }
        harness.identityModelStore.model.onesignalId shouldBe "backend-onesignal-id"
    }

    test("a login repeated before the saved operations load creates the user with its push subscription") {
        // Given: the saved identity is {B local, external id X} and no operation was saved. The app
        // calls login(X) right after init, and that login is queued before the load.
        val pushId = "local-push"
        val snapshot =
            CachedLocalUser(
                APP_ID,
                IDENTIFIED_ID,
                EXTERNAL_ID,
                CachedLocalUser.PushSubscription(pushId, SubscriptionType.PUSH, "push-token", true, SubscriptionStatus.SUBSCRIBED),
                hasLegacySyncValues = false,
            )
        val harness = RequestHarness(savedOperations = emptyList(), cachedUser = snapshot, pushSubscriptionId = pushId)
        harness.operationRepo.enqueue(LoginUserOperation(APP_ID, IDENTIFIED_ID, EXTERNAL_ID))
        withTimeout(5_000) {
            while (synchronized(harness.operationRepo.queue) { harness.operationRepo.queue.isEmpty() }) delay(5)
        }

        // When
        harness.startAndAwaitFirstRequest()

        // Then: one Create User, with the device's push subscription in it
        harness.requests.size shouldBe 1
        val request = harness.requests.single()
        request.identities shouldBe mapOf(IdentityConstants.EXTERNAL_ID to EXTERNAL_ID)
        request.subscriptions.map { it.token } shouldBe listOf("push-token")

        // and the install ends up with a server id for its subscription. Without one it can never
        // receive a push, because nothing queued later can create it.
        harness.configModelStore.model.pushSubscriptionId shouldBe "backend-push-id"
        harness.subscriptionModelStore.get("backend-push-id")!!.address shouldBe "push-token"
    }

    test("an install that an SDK before 5.1.36 left stuck is created without sending a local subscription id") {
        // Given: the identified stuck state above, saved by an older SDK. Until 5.1.36 a login
        // queued a transfer-subscription instead of a create-subscription, and here the push
        // subscription it names was never created either. A transfer carries only the id, and the
        // server answers a Create User that has a local id in it with a 400.
        val pushId = "local-push"
        val snapshot =
            CachedLocalUser(
                APP_ID,
                IDENTIFIED_ID,
                EXTERNAL_ID,
                CachedLocalUser.PushSubscription(pushId, SubscriptionType.PUSH, "push-token", true, SubscriptionStatus.SUBSCRIBED),
                hasLegacySyncValues = false,
            )
        val harness =
            RequestHarness(
                savedOperations =
                listOf(
                    TransferSubscriptionOperation(APP_ID, pushId, IDENTIFIED_ID, null),
                    LoginUserOperation(APP_ID, IDENTIFIED_ID, EXTERNAL_ID, ANONYMOUS_ID),
                ),
                cachedUser = snapshot,
                pushSubscriptionId = pushId,
            )

        // When
        harness.startAndAwaitFirstRequest()

        // Then: one Create User, with the push subscription's values and no local id
        harness.requests.size shouldBe 1
        val request = harness.requests.single()
        request.identities shouldBe mapOf(IdentityConstants.EXTERNAL_ID to EXTERNAL_ID)
        request.subscriptions.map { it.id } shouldBe listOf(null)
        request.subscriptions.map { it.token } shouldBe listOf("push-token")
        harness.configModelStore.model.pushSubscriptionId shouldBe "backend-push-id"
    }
})
