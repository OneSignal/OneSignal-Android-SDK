package com.onesignal.user.internal.operations

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.common.exceptions.BackendException
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.core.internal.operations.impl.OperationModelStore
import com.onesignal.core.internal.operations.impl.OperationRepo
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.AndroidMockHelper
import com.onesignal.mocks.MockHelper
import com.onesignal.mocks.MockPreferencesService
import com.onesignal.user.internal.UserSwitcher
import com.onesignal.user.internal.backend.CreateUserResponse
import com.onesignal.user.internal.backend.ISubscriptionBackendService
import com.onesignal.user.internal.backend.IUserBackendService
import com.onesignal.user.internal.backend.IdentityConstants
import com.onesignal.user.internal.backend.PropertiesObject
import com.onesignal.user.internal.backend.SubscriptionObject
import com.onesignal.user.internal.backend.SubscriptionObjectType
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.jwt.JwtRequirement
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getIdentityVerificationService
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getJwtTokenStore
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getNewRecordState
import com.onesignal.user.internal.operations.impl.executors.RefreshUserOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.SubscriptionOperationExecutor
import com.onesignal.user.internal.operations.impl.listeners.SubscriptionModelStoreListener
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionModelStore
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import com.onesignal.user.internal.switchUserIv
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlin.time.Duration.Companion.seconds

private const val LOST_ID = "lost-id"
private const val CREATED_ID = "created-id"
private const val OLD_TOKEN = "old-token"
private const val NEW_TOKEN = "new-token"

private data class Push(val token: String?, val types: Int?)

/** Answers like the backend: a create with a token it already has does nothing. */
private class FakePushBackend(serverTypes: Int) {
    val subscriptions = linkedMapOf(LOST_ID to Push(OLD_TOKEN, serverTypes))
    val requests = mutableListOf<String>()
    var beforeCreate: suspend () -> Unit = {}

    val subscriptionService =
        mockk<ISubscriptionBackendService>().also { service ->
            coEvery { service.createSubscription(any(), any(), any(), any(), any()) } coAnswers {
                val sent = arg<SubscriptionObject>(3)
                requests.add("POST")
                beforeCreate()
                if (subscriptions.values.any { it.token == sent.token }) {
                    null
                } else {
                    subscriptions[CREATED_ID] = Push(sent.token, sent.notificationTypes)
                    Pair(CREATED_ID, null)
                }
            }
            coEvery { service.updateSubscription(any(), any(), any(), any()) } answers {
                val sent = arg<SubscriptionObject>(2)
                requests.add("PATCH ${arg<String>(1)}")
                subscriptions[arg(1)] = Push(sent.token, sent.notificationTypes)
                null
            }
        }

    val userService =
        mockk<IUserBackendService>().also { service ->
            coEvery { service.getUser(any(), any(), any(), any()) } answers {
                requests.add("GET")
                CreateUserResponse(
                    mapOf(IdentityConstants.ONESIGNAL_ID to "onesignal-id"),
                    PropertiesObject(),
                    subscriptions.map { (id, push) ->
                        SubscriptionObject(
                            id,
                            SubscriptionObjectType.ANDROID_PUSH,
                            token = push.token,
                            enabled = push.types!! > 0,
                            notificationTypes = push.types,
                        )
                    },
                )
            }
        }
}

private class QueueHarness(serverTypes: Int) {
    val backend = FakePushBackend(serverTypes)
    val configModelStore =
        MockHelper.configModelStore {
            it.pushSubscriptionId = LOST_ID
            it.useIdentityVerification = JwtRequirement.NOT_REQUIRED
            it.opRepoPostCreateDelay = 0
        }
    private val identityModelStore =
        IdentityModelStore(MockPreferencesService()).also { it.model.onesignalId = "onesignal-id" }
    private val propertiesModelStore = MockHelper.propertiesModelStore().also { every { it.replace(any(), any()) } just runs }
    private val subscriptionModelStore = SubscriptionModelStore(MockPreferencesService())
    private val newRecordState = getNewRecordState(configModelStore)
    private val operationModelStore = OperationModelStore(MockPreferencesService())
    private val operationRepo =
        OperationRepo(
            listOf(
                RefreshUserOperationExecutor(
                    backend.userService,
                    identityModelStore,
                    propertiesModelStore,
                    subscriptionModelStore,
                    configModelStore,
                    mockk(),
                    newRecordState,
                    getJwtTokenStore(),
                    getIdentityVerificationService(),
                ),
                SubscriptionOperationExecutor(
                    backend.subscriptionService,
                    MockHelper.deviceService(),
                    AndroidMockHelper.applicationService(),
                    subscriptionModelStore,
                    configModelStore,
                    mockk(),
                    newRecordState,
                    mockk(relaxed = true),
                    getJwtTokenStore(),
                    getIdentityVerificationService(),
                ),
            ),
            operationModelStore,
            configModelStore,
            MockHelper.systemTime(),
            newRecordState,
            getJwtTokenStore(),
            getIdentityVerificationService(),
            identityModelStore,
        )

    private val userSwitcher =
        UserSwitcher(
            preferencesService = MockPreferencesService(),
            operationRepo = operationRepo,
            services = mockk(),
            identityModelStore = identityModelStore,
            propertiesModelStore = propertiesModelStore,
            subscriptionModelStore = subscriptionModelStore,
            configModel = configModelStore.model,
            androidUtils = mockk(relaxed = true),
            appContextProvider = { mockk() },
        )

    init {
        SubscriptionModelStoreListener(subscriptionModelStore, operationRepo, identityModelStore, configModelStore).bootstrap()
    }

    val pushModel get() = subscriptionModelStore.list().single { it.type == SubscriptionType.PUSH }

    suspend fun retrieveToken(token: String) =
        enqueueing {
            val replacement =
                SubscriptionModel().apply {
                    id = "local-replacement"
                    type = SubscriptionType.PUSH
                    optedIn = true
                    address = token
                    status = SubscriptionStatus.SUBSCRIBED
                }
            subscriptionModelStore.add(replacement, ModelChangeTags.NORMAL)
        }

    suspend fun changeToken(token: String) = enqueueing { pushModel.address = token }

    suspend fun enqueueRefresh() = enqueueing { operationRepo.enqueue(RefreshUserOperation(MockHelper.DEFAULT_APP_ID, "onesignal-id", null)) }

    suspend fun login() = enqueueing { userSwitcher.createAndSwitchToNewUser { identity, _ -> identity.externalId = "bob" } }

    suspend fun logoutWithIdentityVerification() =
        enqueueing { switchUserIv(userSwitcher, subscriptionModelStore, configModelStore.model, ivBehaviorActive = true) }

    /** Subscription ids of everything that would still be sent, now or after a restart. */
    val pendingSubscriptionIds: Set<String>
        get() =
            (operationRepo.queue.map { it.operation } + operationModelStore.list())
                .mapNotNull { (it as? CreateSubscriptionOperation)?.subscriptionId ?: (it as? UpdateSubscriptionOperation)?.subscriptionId }
                .toSet()

    /** Runs what the queue can send until the login for the new user would be needed. */
    suspend fun executeAllReady() {
        while (true) operationRepo.executeOperations(operationRepo.getNextOps(Int.MAX_VALUE) ?: return)
    }

    suspend fun executeNext() {
        val operations = operationRepo.getNextOps(Int.MAX_VALUE)!!
        operationRepo.executeOperations(operations)
    }

    /** Runs the refresh, waiting for the update it enqueues, then everything left in the queue. */
    suspend fun executeRefreshAndDrain() {
        enqueueing { executeNext() }
        while (operationRepo.queue.isNotEmpty()) executeNext()
    }

    /** The repo adds operations to its queue on its own thread, in order, so a marker shows when it is done. */
    private suspend fun enqueueing(action: suspend () -> Unit) {
        action()
        val marker = RefreshUserOperation(MockHelper.DEFAULT_APP_ID, "marker", null)
        operationRepo.enqueue(marker)
        eventually(5.seconds) {
            synchronized(operationRepo.queue) { operationRepo.queue.removeAll { it.operation === marker } } shouldBe true
        }
        operationModelStore.remove(marker.id)
    }
}

@RobolectricTest
class LostPushRecoveryQueueTests : FunSpec({
    beforeAny { Logging.logLevel = LogLevel.NONE }

    val subscribed = SubscriptionStatus.SUBSCRIBED.value
    val optedOut = SubscriptionStatus.UNSUBSCRIBE.value
    val remoteDisable = SubscriptionStatus.DISABLED_FROM_REST_API.value

    for (serverTypes in listOf(subscribed, optedOut, remoteDisable)) {
        for (token in listOf(OLD_TOKEN, NEW_TOKEN)) {
            test("a create queued behind the refresh updates the recovered subscription, server=$serverTypes token=$token") {
                val harness = QueueHarness(serverTypes)
                harness.enqueueRefresh()
                harness.retrieveToken(token)

                harness.executeRefreshAndDrain()

                harness.backend.requests shouldBe listOf("GET", "PATCH $LOST_ID")
                harness.backend.subscriptions shouldBe mapOf(LOST_ID to Push(token, serverTypes))
                harness.pushModel.id shouldBe LOST_ID
            }
        }

        test("a create sent before the refresh without a new token keeps the server's state, server=$serverTypes") {
            val harness = QueueHarness(serverTypes)
            harness.retrieveToken(OLD_TOKEN)
            harness.enqueueRefresh()
            harness.executeNext()

            harness.executeRefreshAndDrain()

            harness.backend.requests shouldBe listOf("POST", "GET", "PATCH $LOST_ID")
            harness.backend.subscriptions shouldBe mapOf(LOST_ID to Push(OLD_TOKEN, serverTypes))
        }

        test("a replacement created before the refresh leaves one enabled subscription at most, server=$serverTypes") {
            val harness = QueueHarness(serverTypes)
            harness.retrieveToken(NEW_TOKEN)
            harness.enqueueRefresh()
            harness.executeNext()

            harness.executeRefreshAndDrain()

            val retiredTypes = if (serverTypes == subscribed) optedOut else serverTypes
            harness.backend.subscriptions shouldBe
                mapOf(LOST_ID to Push(OLD_TOKEN, retiredTypes), CREATED_ID to Push(NEW_TOKEN, serverTypes))
            harness.configModelStore.model.pushSubscriptionId shouldBe CREATED_ID
            harness.pushModel.id shouldBe CREATED_ID
        }
    }

    test("a login before the refresh drops the replacement's queued create") {
        val harness = QueueHarness(subscribed)
        harness.retrieveToken(NEW_TOKEN)

        harness.login()
        harness.pendingSubscriptionIds shouldBe setOf(LOST_ID)
        harness.executeAllReady()

        harness.backend.requests shouldBe emptyList()
        harness.pushModel.id shouldBe LOST_ID
        harness.pushModel.address shouldBe NEW_TOKEN
    }

    test("an Identity Verification logout before the refresh only disables the lost subscription") {
        val harness = QueueHarness(subscribed)
        harness.retrieveToken(NEW_TOKEN)

        harness.logoutWithIdentityVerification()
        harness.pendingSubscriptionIds shouldBe setOf(LOST_ID)
        harness.executeAllReady()

        harness.backend.requests shouldBe listOf("PATCH $LOST_ID")
        harness.backend.subscriptions shouldBe mapOf(LOST_ID to Push(NEW_TOKEN, optedOut))
    }

    test("a create that fails while the user logs in is not retried") {
        val harness = QueueHarness(subscribed)
        harness.retrieveToken(NEW_TOKEN)
        harness.backend.beforeCreate = {
            harness.login()
            throw BackendException(503)
        }

        harness.executeNext()
        harness.executeAllReady()

        harness.backend.requests shouldBe listOf("POST")
        harness.pendingSubscriptionIds shouldBe setOf(LOST_ID)
    }

    test("an update queued before the refresh does not undo the server's opt-out") {
        val harness = QueueHarness(optedOut)
        harness.enqueueRefresh()
        harness.retrieveToken(OLD_TOKEN)
        harness.changeToken(NEW_TOKEN)

        harness.executeRefreshAndDrain()

        harness.backend.requests shouldBe listOf("GET", "PATCH $LOST_ID")
        harness.backend.subscriptions shouldBe mapOf(LOST_ID to Push(NEW_TOKEN, optedOut))
    }
})
