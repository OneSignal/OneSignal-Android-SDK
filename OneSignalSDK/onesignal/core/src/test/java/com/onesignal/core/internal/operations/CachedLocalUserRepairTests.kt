package com.onesignal.core.internal.operations

import com.onesignal.core.internal.operations.impl.OperationModelStore
import com.onesignal.core.internal.operations.impl.OperationRepo
import com.onesignal.core.internal.operations.impl.OperationRepo.OperationQueueItem
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.OneSignalLogEvent
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.CoreInternalMocks
import com.onesignal.mocks.MockHelper
import com.onesignal.mocks.MockPreferencesService
import com.onesignal.session.internal.session.operations.SessionStateModelStore
import com.onesignal.user.internal.jwt.JwtRequirement
import com.onesignal.user.internal.jwt.JwtTokenStore
import com.onesignal.user.internal.operations.CreateSubscriptionOperation
import com.onesignal.user.internal.operations.ExecutorMocks.Companion.getNewRecordState
import com.onesignal.user.internal.operations.LoginUserFromSubscriptionOperation
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.operations.SetPropertyOperation
import com.onesignal.user.internal.operations.TrackSessionStartOperation
import com.onesignal.user.internal.operations.TransferSubscriptionOperation
import com.onesignal.user.internal.operations.impl.executors.LoginUserFromSubscriptionOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.LoginUserOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.SubscriptionOperationExecutor
import com.onesignal.user.internal.operations.impl.executors.UpdateUserOperationExecutor
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private const val APP_ID = "appId"
private const val OPERATIONS_KEY = PreferenceOneSignalKeys.MODEL_STORE_PREFIX + "operations"

// A is an anonymous user and B an identified one. Both ids are local, so neither exists on the
// server yet. The push subscription id is local as well unless a test says otherwise.
private const val ANONYMOUS_ID = "local-anonymous"
private const val IDENTIFIED_ID = "local-identified"
private const val EXTERNAL_ID = "external-id"
private const val PUSH_ID = "local-push"

private fun login(
    onesignalId: String,
    externalId: String? = null,
    existingOnesignalId: String? = null,
) = LoginUserOperation(APP_ID, onesignalId, externalId, existingOnesignalId)

private fun createPush(
    onesignalId: String,
    externalId: String? = null,
    subscriptionId: String = PUSH_ID,
) = CreateSubscriptionOperation(
    APP_ID,
    onesignalId,
    externalId,
    subscriptionId,
    SubscriptionType.PUSH,
    true,
    "push-token",
    SubscriptionStatus.SUBSCRIBED,
)

private fun setProperty(onesignalId: String) = SetPropertyOperation(APP_ID, onesignalId, null, "timezone", "Europe/Paris")

private fun pushSnapshot(
    id: String = PUSH_ID,
    enabled: Boolean = true,
    address: String = "push-token",
    status: SubscriptionStatus = SubscriptionStatus.SUBSCRIBED,
) = CachedLocalUser.PushSubscription(id, SubscriptionType.PUSH, address, enabled, status)

/** What UserSwitcher.initUser hands over for a cached user whose onesignalId is still local. */
private fun cachedUser(
    onesignalId: String,
    externalId: String? = null,
    pushSubscription: CachedLocalUser.PushSubscription? = pushSnapshot(),
    hasLegacySyncValues: Boolean = false,
) = CachedLocalUser(APP_ID, onesignalId, externalId, pushSubscription, hasLegacySyncValues)

/** The operation store as an earlier process left it on disk. */
private fun savedOperations(vararg operations: Operation): MockPreferencesService {
    val prefs = MockPreferencesService()
    val jsonArray = JSONArray()
    operations.forEach {
        it.id = UUID.randomUUID().toString()
        jsonArray.put(it.toJSON())
    }
    prefs.saveString(PreferenceStores.ONESIGNAL, OPERATIONS_KEY, jsonArray.toString())
    return prefs
}

private fun MockPreferencesService.operationsJson(): String = getString(PreferenceStores.ONESIGNAL, OPERATIONS_KEY, "[]")!!

/** "name onesignalId [subscriptionId]", for example "create-subscription local-anonymous local-push". */
private fun label(json: JSONObject): String =
    listOf("name", "onesignalId", "subscriptionId").mapNotNull { key -> json.optString(key).ifEmpty { null } }.joinToString(" ")

private fun Operation.label(): String = label(toJSON())

private suspend fun waitUntil(
    what: String,
    condition: () -> Boolean,
) {
    try {
        withTimeout(5_000) {
            while (!condition()) delay(5)
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Timed out waiting until $what", e)
    }
}

/**
 * What [block] logged on the calling thread. Other specs leave operation repos running on their own
 * threads, and Logging is shared, so their lines are filtered out by the thread name each entry
 * starts with.
 */
private fun logsOfThisThread(block: () -> Unit): List<OneSignalLogEvent> {
    val logged = CopyOnWriteArrayList<OneSignalLogEvent>()
    val listener = ILogListener { event -> logged.add(event) }
    val threadPrefix = "[${Thread.currentThread().name}]"
    Logging.addListener(listener)
    try {
        block()
    } finally {
        Logging.removeListener(listener)
    }
    return logged.filter { it.entry.startsWith(threadPrefix) }
}

/** Answers a login the way the backend does, by giving its local onesignalId a server id. */
private fun createdOnServer(operations: List<Operation>): ExecutionResponse {
    val login = operations.first() as? LoginUserOperation ?: return ExecutionResponse(ExecutionResult.SUCCESS)
    return ExecutionResponse(ExecutionResult.SUCCESS, mapOf(login.onesignalId to "backend-${login.onesignalId}"))
}

/**
 * A real [OperationRepo] over a real [OperationModelStore], which is what a cold launch builds.
 * Only the executor is a mock. It records what it was asked to send.
 */
private class Harness(
    val prefs: MockPreferencesService,
    cachedUser: CachedLocalUser? = null,
    identityVerification: JwtRequirement = JwtRequirement.NOT_REQUIRED,
    val store: OperationModelStore = OperationModelStore(prefs),
    jwtPrefs: MockPreferencesService = MockPreferencesService(),
    respond: suspend (List<Operation>) -> ExecutionResponse = { createdOnServer(it) },
) {
    val configModelStore =
        MockHelper.configModelStore {
            it.isInitializedWithRemote = true
            it.useIdentityVerification = identityVerification
            // The shipped default is 60 s. Short here so a login that is still stranded fails fast.
            it.opRepoAwaitTimeout = 2_000
        }

    /** One entry per request the executor was asked to make, each a list of operation labels. */
    val batches = CopyOnWriteArrayList<List<String>>()

    /** For each login the executor received, its existingOnesignalId at that moment ("" when null). */
    val existingIdWhenSent = ConcurrentHashMap<String, String>()

    val executor: IOperationExecutor =
        mockk<IOperationExecutor>().also {
            every { it.operations } returns
                listOf(
                    LoginUserOperationExecutor.LOGIN_USER,
                    LoginUserFromSubscriptionOperationExecutor.LOGIN_USER_FROM_SUBSCRIPTION_USER,
                    SubscriptionOperationExecutor.CREATE_SUBSCRIPTION,
                    UpdateUserOperationExecutor.SET_PROPERTY,
                    UpdateUserOperationExecutor.TRACK_SESSION_START,
                )
            coEvery { it.execute(any()) } coAnswers {
                val operations = firstArg<List<Operation>>()
                operations.filterIsInstance<LoginUserOperation>().forEach { login ->
                    existingIdWhenSent[login.onesignalId] = login.existingOnesignalId ?: ""
                }
                batches.add(operations.map { op -> op.label() })
                respond(operations)
            }
        }

    val operationRepo =
        OperationRepo(
            listOf(executor),
            store,
            configModelStore,
            MockHelper.systemTime(),
            getNewRecordState(configModelStore),
            JwtTokenStore(jwtPrefs),
            CoreInternalMocks.identityVerificationService(),
            MockHelper.identityModelStore(),
            SessionStateModelStore(MockPreferencesService()),
        )

    init {
        cachedUser?.let { operationRepo.setCachedLocalUser(it) }
    }

    fun queuedOperations(): List<Operation> = synchronized(operationRepo.queue) { operationRepo.queue.map { it.operation } }

    fun queued(): List<String> = queuedOperations().map { it.label() }

    fun stored(): List<String> = store.list().map { it.label() }

    fun persisted(): List<String> {
        val saved = JSONArray(prefs.operationsJson())
        return (0 until saved.length()).map { label(saved.getJSONObject(it)) }
    }

    fun queuedLogin(onesignalId: String): LoginUserOperation =
        queuedOperations().filterIsInstance<LoginUserOperation>().single { it.onesignalId == onesignalId }

    /** Enqueues the way the SDK does before the saved operations load, and waits until it is queued. */
    suspend fun enqueueBeforeLoad(vararg operations: Operation) {
        operations.forEach { operationRepo.enqueue(it) }
        waitUntil("${operations.size} operations enqueued in this process are queued") {
            queuedOperations().containsAll(operations.toList())
        }
    }

    suspend fun startAndAwaitInitialized() {
        operationRepo.start()
        withTimeout(5_000) { operationRepo.awaitInitialized() }
    }
}

/**
 * SDK-5776. If the process dies within about half a second of the first initialize, the new user's
 * identity is on disk with a local onesignalId, but the login-user and create-subscription
 * operations that create that user on the server are not. Nothing put them back, so the install
 * stayed on a local id for good and every later login waited on a user that was never created.
 *
 * The repair runs once, when the saved operations load, and only for the user that was cached at
 * init. These tests start from what such a process leaves on disk.
 */
class CachedLocalUserRepairTests : FunSpec({

    beforeAny {
        Logging.logLevel = LogLevel.NONE
    }

    // Stuck anonymous. The saved identity is {A local, no external id}, and the saved operations
    // reference A but hold no login-user or create-subscription for it.

    test("a cached anonymous user with no create operation gets its login-user and create-subscription back") {
        // Given: what the second process sees after the first one was killed
        val prefs = savedOperations(setProperty(ANONYMOUS_ID), TrackSessionStartOperation(APP_ID, ANONYMOUS_ID, null))
        val snapshot =
            cachedUser(
                ANONYMOUS_ID,
                pushSubscription = pushSnapshot(enabled = false, address = "", status = SubscriptionStatus.NO_PERMISSION),
            )
        val harness = Harness(prefs, snapshot)

        // When
        harness.operationRepo.loadSavedOperations()

        // Then: the two operations sit right after the saved ones, in the queue and on disk
        val expected =
            listOf(
                "set-property $ANONYMOUS_ID",
                "track-session-start $ANONYMOUS_ID",
                "login-user $ANONYMOUS_ID",
                "create-subscription $ANONYMOUS_ID $PUSH_ID",
            )
        harness.queued() shouldBe expected
        harness.stored() shouldBe expected
        harness.persisted() shouldBe expected

        val login = harness.queuedLogin(ANONYMOUS_ID)
        login.appId shouldBe APP_ID
        login.externalId shouldBe null
        login.existingOnesignalId shouldBe null

        // and the create-subscription carries the values captured at init
        val create = harness.queuedOperations().filterIsInstance<CreateSubscriptionOperation>().single()
        create.appId shouldBe APP_ID
        create.externalId shouldBe null
        create.type shouldBe SubscriptionType.PUSH
        create.enabled shouldBe false
        create.address shouldBe ""
        create.status shouldBe SubscriptionStatus.NO_PERMISSION
    }

    test("the repaired anonymous user is created in one request, and a login chained to it then completes") {
        // Given
        val prefs = savedOperations(setProperty(ANONYMOUS_ID), TrackSessionStartOperation(APP_ID, ANONYMOUS_ID, null))
        val createOnTheWire = CompletableDeferred<Unit>()
        val serverAnswers = CompletableDeferred<Unit>()
        val harness =
            Harness(prefs, cachedUser(ANONYMOUS_ID)) { operations ->
                if ((operations.first() as? LoginUserOperation)?.onesignalId == ANONYMOUS_ID) {
                    createOnTheWire.complete(Unit)
                    serverAnswers.await()
                }
                createdOnServer(operations)
            }
        harness.startAndAwaitInitialized()
        withTimeout(5_000) { createOnTheWire.await() }

        // When: the app logs in, as LoginHelper does for an anonymous current user. Before the fix
        // this login waited 60 s on a user nothing would create, then failed, on every launch.
        val result =
            async {
                harness.operationRepo.enqueueAndAwaitResult(login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID))
            }
        waitUntil("the chained login is queued") { harness.queued().contains("login-user $IDENTIFIED_ID") }
        serverAnswers.complete(Unit)

        // Then: the anonymous user went out first, with its subscription, as one request
        withTimeout(5_000) { result.await() }.success shouldBe true
        harness.batches.first() shouldBe listOf("login-user $ANONYMOUS_ID", "create-subscription $ANONYMOUS_ID $PUSH_ID")
        // and the chained login ran against the id the server gave that user
        harness.existingIdWhenSent[IDENTIFIED_ID] shouldBe "backend-$ANONYMOUS_ID"
    }

    // Stuck identified. The saved identity is {B local, external id X}. The app logged in during
    // an earlier stuck launch, so B's login was saved with existingOnesignalId = A, and nothing
    // queued can create A.

    test("a cached identified user whose login waits on a user that was never created has that dependency cleared") {
        // Given: the third process
        val prefs =
            savedOperations(
                setProperty(ANONYMOUS_ID),
                createPush(IDENTIFIED_ID, EXTERNAL_ID),
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
            )
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then: nothing is added, dropped or moved
        val expected =
            listOf(
                "set-property $ANONYMOUS_ID",
                "create-subscription $IDENTIFIED_ID $PUSH_ID",
                "login-user $IDENTIFIED_ID",
            )
        harness.queued() shouldBe expected
        harness.persisted() shouldBe expected

        // and the login can start now, in memory and on disk
        val login = harness.queuedLogin(IDENTIFIED_ID)
        login.existingOnesignalId shouldBe null
        login.canStartExecute shouldBe true
        val savedLogin = JSONArray(prefs.operationsJson()).getJSONObject(2)
        savedLogin.has("existingOnesignalId") shouldBe false
        savedLogin.getString("externalId") shouldBe EXTERNAL_ID
    }

    test("a released login gets a create-subscription when an older SDK saved a transfer-subscription instead") {
        // Given: an install that an SDK before 5.1.36 left stuck. Those versions queued a
        // transfer-subscription at login instead of a create-subscription. It names the push
        // subscription by its id and nothing else, and that subscription was never created. Sent
        // as it is, Create User gets a local id and the server rejects it.
        val transfer = TransferSubscriptionOperation(APP_ID, PUSH_ID, IDENTIFIED_ID, null)
        val prefs = savedOperations(transfer, login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID))
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then: the login is released, and the create-subscription comes after the transfer, so
        // Create User sends its values
        val expected =
            listOf(
                "transfer-subscription $IDENTIFIED_ID $PUSH_ID",
                "login-user $IDENTIFIED_ID",
                "create-subscription $IDENTIFIED_ID $PUSH_ID",
            )
        harness.queued() shouldBe expected
        harness.persisted() shouldBe expected
        harness.queuedLogin(IDENTIFIED_ID).existingOnesignalId shouldBe null
    }

    test("the repaired identified user is created with its subscription, and a same-id login retry succeeds") {
        // Given
        val prefs =
            savedOperations(
                setProperty(ANONYMOUS_ID),
                createPush(IDENTIFIED_ID, EXTERNAL_ID),
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
            )
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))
        harness.startAndAwaitInitialized()

        // When: the app calls login with the same external id. LoginHelper turns that into a retry
        // without existingOnesignalId, because the current onesignalId is still local. Before the
        // fix the retry was folded into the stranded login and timed out with it.
        val result = harness.operationRepo.enqueueAndAwaitResult(login(IDENTIFIED_ID, EXTERNAL_ID))

        // Then
        result.success shouldBe true
        harness.batches.first() shouldBe listOf("login-user $IDENTIFIED_ID", "create-subscription $IDENTIFIED_ID $PUSH_ID")
        harness.existingIdWhenSent[IDENTIFIED_ID] shouldBe ""

        // and the operations on the orphaned anonymous id stay queued and are never sent
        delay(300)
        harness.queued() shouldBe listOf("set-property $ANONYMOUS_ID")
        harness.batches.flatten().filter { it.contains(ANONYMOUS_ID) } shouldBe emptyList()
    }

    // A login with no push subscription to go with it. The app can call login with the same external
    // id right after init, before the saved operations load. LoginHelper queues a plain retry for
    // the current user, without a create-subscription, because that one was queued when the user was
    // made. If the saved queue lost it, the server creates the user without the device's push
    // subscription, and nothing adds it later.

    test("a login the app repeats before the saved operations load gets the create-subscription that was lost") {
        // Given: {B local, external id X} is on disk and its create operations are not. This launch
        // calls login(X) right after init, and that login reaches the queue before the load.
        val prefs = savedOperations()
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))
        harness.enqueueBeforeLoad(login(IDENTIFIED_ID, EXTERNAL_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then: the create-subscription is there, in the queue and on disk, and the app's login is
        // neither changed nor repeated
        val expected = listOf("create-subscription $IDENTIFIED_ID $PUSH_ID", "login-user $IDENTIFIED_ID")
        harness.queued() shouldBe expected
        harness.stored() shouldBe expected
        harness.persisted() shouldBe expected

        // and it belongs to the same user, with the values captured at init
        val create = harness.queuedOperations().filterIsInstance<CreateSubscriptionOperation>().single()
        create.externalId shouldBe EXTERNAL_ID
        create.enabled shouldBe true
        create.address shouldBe "push-token"
        create.status shouldBe SubscriptionStatus.SUBSCRIBED
    }

    test("a saved login that has no create-subscription gets one") {
        // Given: an SDK without this repair went through the case above while the device was
        // offline, so the app's login was saved alone
        val prefs = savedOperations(login(IDENTIFIED_ID, EXTERNAL_ID))
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        val expected = listOf("login-user $IDENTIFIED_ID", "create-subscription $IDENTIFIED_ID $PUSH_ID")
        harness.queued() shouldBe expected
        harness.persisted() shouldBe expected
    }

    test("a v4 migration login gets no create-subscription, because it logs in from the subscription") {
        // Given: an upgrade from v4 with sync values, saved and not sent yet. The migration queues
        // nothing else, since the server already has the subscription and its user.
        val prefs = savedOperations(LoginUserFromSubscriptionOperation(APP_ID, ANONYMOUS_ID, null, "legacy-player-id"))
        val savedBefore = prefs.operationsJson()
        val snapshot = cachedUser(ANONYMOUS_ID, pushSubscription = pushSnapshot(id = "legacy-player-id"), hasLegacySyncValues = true)
        val harness = Harness(prefs, snapshot)

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe listOf("login-user-from-subscription $ANONYMOUS_ID legacy-player-id")
        prefs.operationsJson() shouldBe savedBefore
    }

    // Installs that are fine must see no change at all.

    test("a cached user whose create operations were saved is left alone") {
        // Given: the kill came after the operations reached disk, so this launch only has to send them
        val prefs = savedOperations(createPush(ANONYMOUS_ID), login(ANONYMOUS_ID), setProperty(ANONYMOUS_ID))
        val savedBefore = prefs.operationsJson()
        val harness = Harness(prefs, cachedUser(ANONYMOUS_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe
            listOf("create-subscription $ANONYMOUS_ID $PUSH_ID", "login-user $ANONYMOUS_ID", "set-property $ANONYMOUS_ID")
        prefs.operationsJson() shouldBe savedBefore
    }

    test("a cached user whose login waits on an anonymous login that is still queued is left alone") {
        // Given: a normal first launch followed by a login, killed before anything was sent. B's
        // login must keep its link to A, or the anonymous user's data would not carry over.
        val prefs =
            savedOperations(
                createPush(ANONYMOUS_ID),
                login(ANONYMOUS_ID),
                createPush(IDENTIFIED_ID, EXTERNAL_ID),
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
            )
        val savedBefore = prefs.operationsJson()
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queuedLogin(IDENTIFIED_ID).existingOnesignalId shouldBe ANONYMOUS_ID
        harness.queued().size shouldBe 4
        prefs.operationsJson() shouldBe savedBefore
    }

    test("a cached user that a v4 migration login will create is left alone") {
        // Given: an upgrade from v4 that was killed after its operations reached disk. This is the
        // migration without v4 sync values, which gives the user a new local push subscription, so
        // nothing but the queued login from the v4 subscription keeps the repair away.
        val prefs =
            savedOperations(
                createPush(ANONYMOUS_ID),
                LoginUserFromSubscriptionOperation(APP_ID, ANONYMOUS_ID, null, "legacy-player-id"),
            )
        val savedBefore = prefs.operationsJson()
        val harness = Harness(prefs, cachedUser(ANONYMOUS_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe
            listOf("create-subscription $ANONYMOUS_ID $PUSH_ID", "login-user-from-subscription $ANONYMOUS_ID legacy-player-id")
        prefs.operationsJson() shouldBe savedBefore
    }

    test("an install whose current user has a server id is left alone, leftovers included") {
        // Given: an install that got out of the stuck state on its own, by a logout and a login.
        // The current user has a server id, so initUser hands over nothing. B is a leftover. Its
        // login still waits on A, and its create-subscription carries the live subscription id.
        // That subscription belongs to the current user now, so B must not be sent.
        val prefs =
            savedOperations(
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
                createPush(IDENTIFIED_ID, EXTERNAL_ID, subscriptionId = "live-subscription-id"),
            )
        val savedBefore = prefs.operationsJson()
        val harness = Harness(prefs, cachedUser = null)

        // When
        harness.startAndAwaitInitialized()
        delay(300)

        // Then
        harness.queuedLogin(IDENTIFIED_ID).existingOnesignalId shouldBe ANONYMOUS_ID
        harness.batches shouldBe emptyList()
        prefs.operationsJson() shouldBe savedBefore
    }

    test("another user's stranded login is left alone when the cached user is healthy") {
        // Given: B is a user the install has left, with the same leftovers as above. The cached
        // user C has its own create operations saved.
        val currentId = "local-current"
        val prefs =
            savedOperations(
                createPush(IDENTIFIED_ID, EXTERNAL_ID, subscriptionId = "live-subscription-id"),
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
                createPush(currentId, subscriptionId = "live-subscription-id"),
                login(currentId),
            )
        val harness = Harness(prefs, cachedUser(currentId, pushSubscription = pushSnapshot(id = "live-subscription-id")))

        // When
        harness.startAndAwaitInitialized()
        waitUntil("the cached user is sent") { harness.batches.isNotEmpty() }
        delay(300)

        // Then: only the cached user went out
        harness.batches.toList() shouldBe listOf(listOf("login-user $currentId", "create-subscription $currentId live-subscription-id"))
        harness.queuedLogin(IDENTIFIED_ID).existingOnesignalId shouldBe ANONYMOUS_ID
    }

    test("only the cached user's own login is released when another user's login is stranded too") {
        // Given: two logins wait on anonymous users that were never created. C is the cached user.
        val currentId = "local-current"
        val prefs =
            savedOperations(
                createPush(IDENTIFIED_ID, EXTERNAL_ID, subscriptionId = "live-subscription-id"),
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
                createPush(currentId, "current-external-id", subscriptionId = "live-subscription-id"),
                login(currentId, "current-external-id", existingOnesignalId = "local-other-anonymous"),
            )
        val snapshot = cachedUser(currentId, "current-external-id", pushSubscription = pushSnapshot(id = "live-subscription-id"))
        val harness = Harness(prefs, snapshot)

        // When
        harness.startAndAwaitInitialized()
        waitUntil("the cached user is sent") { harness.batches.isNotEmpty() }
        delay(300)

        // Then
        harness.batches.toList() shouldBe listOf(listOf("login-user $currentId", "create-subscription $currentId live-subscription-id"))
        harness.queuedLogin(IDENTIFIED_ID).existingOnesignalId shouldBe ANONYMOUS_ID
    }

    // Order. The queue runs the first operation that can start, and two users' create-subscription
    // operations can carry the same subscription id. It ends up with whoever sends it last.

    test("the cached user's operations run before those of a user created in this process") {
        // Given: B's login was lost and its create-subscription was saved. The app logged out
        // right after init, so the new anonymous user D was queued before the saved operations
        // loaded. If B's login were appended, D would be created first. Only the executor leaving
        // push out of a login that is no longer current would then keep the device's subscription
        // from moving to B, the user the app just left.
        val newAnonymousId = "local-new-anonymous"
        val prefs = savedOperations(createPush(IDENTIFIED_ID, EXTERNAL_ID))
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))
        harness.enqueueBeforeLoad(createPush(newAnonymousId), login(newAnonymousId))

        // When
        harness.startAndAwaitInitialized()
        waitUntil("both users are sent") { harness.batches.size >= 2 }

        // Then
        harness.batches.take(2) shouldBe
            listOf(
                listOf("login-user $IDENTIFIED_ID", "create-subscription $IDENTIFIED_ID $PUSH_ID"),
                listOf("login-user $newAnonymousId", "create-subscription $newAnonymousId $PUSH_ID"),
            )
    }

    test("the repaired order is saved, so it holds on the next launch") {
        // Given: the same state as above
        val newAnonymousId = "local-new-anonymous"
        val prefs = savedOperations(createPush(IDENTIFIED_ID, EXTERNAL_ID))
        val firstLaunch = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))
        firstLaunch.enqueueBeforeLoad(createPush(newAnonymousId), login(newAnonymousId))

        // When: the saved operations load, and the process dies before anything is sent
        firstLaunch.operationRepo.loadSavedOperations()

        // Then: B's login went in right after the saved operations, in the queue and on disk
        val expected =
            listOf(
                "create-subscription $IDENTIFIED_ID $PUSH_ID",
                "login-user $IDENTIFIED_ID",
                "create-subscription $newAnonymousId $PUSH_ID",
                "login-user $newAnonymousId",
            )
        firstLaunch.queued() shouldBe expected
        firstLaunch.stored() shouldBe expected
        firstLaunch.persisted() shouldBe expected

        // When: the next launch runs over the same disk. Its cached user is D, which is healthy.
        val secondLaunch = Harness(prefs, cachedUser(newAnonymousId))
        secondLaunch.startAndAwaitInitialized()
        waitUntil("both users are sent") { secondLaunch.batches.size >= 2 }

        // Then
        secondLaunch.batches.take(2) shouldBe
            listOf(
                listOf("login-user $IDENTIFIED_ID", "create-subscription $IDENTIFIED_ID $PUSH_ID"),
                listOf("login-user $newAnonymousId", "create-subscription $newAnonymousId $PUSH_ID"),
            )
    }

    // Operations enqueued in this process. login and logout hand their enqueues to separate
    // coroutines on a pool with two core threads, so a login can reach the queue before the
    // anonymous user it depends on. A repair that looked at such a login would see a dependency
    // nothing can create and cut it, and the anonymous user's data would not carry over.

    test("a login enqueued in this process keeps its dependency while the cached user is repaired") {
        // Given: B is stuck, so the repair has work to do. In this process the app logged out and
        // logged in again, and D's login reached the queue before the anonymous user C it waits on.
        val newAnonymousId = "local-new-anonymous"
        val newIdentifiedId = "local-new-identified"
        val prefs =
            savedOperations(
                createPush(IDENTIFIED_ID, EXTERNAL_ID),
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
            )
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))
        harness.enqueueBeforeLoad(login(newIdentifiedId, "new-external-id", existingOnesignalId = newAnonymousId))

        // When
        harness.startAndAwaitInitialized()

        // Then: B is repaired, and D still waits on C
        waitUntil("the cached user is sent") { harness.batches.isNotEmpty() }
        harness.batches.first() shouldBe listOf("login-user $IDENTIFIED_ID", "create-subscription $IDENTIFIED_ID $PUSH_ID")
        harness.queuedLogin(newIdentifiedId).existingOnesignalId shouldBe newAnonymousId

        // When: C's operations arrive
        harness.operationRepo.enqueue(createPush(newAnonymousId))
        harness.operationRepo.enqueue(login(newAnonymousId))
        waitUntil("the login that waited is sent") { harness.existingIdWhenSent.containsKey(newIdentifiedId) }

        // Then: C was created first, and D ran against the id the server gave C
        val sent = harness.batches.map { it.first() }
        sent.indexOf("login-user $newAnonymousId") shouldBeGreaterThanOrEqual 0
        sent.indexOf("login-user $newAnonymousId") shouldBeLessThan sent.indexOf("login-user $newIdentifiedId")
        harness.existingIdWhenSent[newIdentifiedId] shouldBe "backend-$newAnonymousId"
    }

    test("the cached user's own login is left alone when it was enqueued in this process") {
        // Given: the worst case for the rule above. The login is for the cached user itself, it
        // waits on a local id that nothing queued can create yet, and it was enqueued in this
        // process. Only a login restored from disk may be changed.
        val prefs = savedOperations(setProperty(ANONYMOUS_ID))
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))
        harness.enqueueBeforeLoad(login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = "local-not-queued-yet"))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then: the dependency is kept and nothing is added next to it
        harness.queuedLogin(IDENTIFIED_ID).existingOnesignalId shouldBe "local-not-queued-yet"
        harness.queued() shouldBe listOf("set-property $ANONYMOUS_ID", "login-user $IDENTIFIED_ID")
    }

    // What is added, and what is not.

    test("no second create-subscription is added when one is already queued for that user and subscription") {
        // Given: a 4xx dropped the login and left the create-subscription queued
        val prefs = savedOperations(createPush(ANONYMOUS_ID))
        val harness = Harness(prefs, cachedUser(ANONYMOUS_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe listOf("create-subscription $ANONYMOUS_ID $PUSH_ID", "login-user $ANONYMOUS_ID")
    }

    test("a create-subscription for another subscription does not stand in for the push subscription") {
        // Given
        val createEmail =
            CreateSubscriptionOperation(
                APP_ID,
                ANONYMOUS_ID,
                null,
                "local-email",
                SubscriptionType.EMAIL,
                true,
                "name@example.com",
                SubscriptionStatus.SUBSCRIBED,
            )
        val harness = Harness(savedOperations(createEmail), cachedUser(ANONYMOUS_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe
            listOf(
                "create-subscription $ANONYMOUS_ID local-email",
                "login-user $ANONYMOUS_ID",
                "create-subscription $ANONYMOUS_ID $PUSH_ID",
            )
    }

    test("the login is added alone when the snapshot has no push subscription") {
        // Given: the model that the config's push subscription id points to was missing at init.
        // The executor drops an anonymous login that has no create-subscription in its request, so
        // this one is retried on the next launch if nothing else supplies a subscription.
        val harness = Harness(savedOperations(setProperty(ANONYMOUS_ID)), cachedUser(ANONYMOUS_ID, pushSubscription = null))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe listOf("set-property $ANONYMOUS_ID", "login-user $ANONYMOUS_ID")
    }

    // Identity Verification. With it required, a logged-out install has a local anonymous user
    // and no create operation by design, because that user cannot authenticate. Re-creating it
    // would add operations on every launch that can never be sent.

    test("an anonymous cached user is left alone when Identity Verification is required") {
        // Given
        val prefs = savedOperations()
        val savedBefore = prefs.operationsJson()
        val harness = Harness(prefs, cachedUser(ANONYMOUS_ID), identityVerification = JwtRequirement.REQUIRED)

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe emptyList()
        prefs.operationsJson() shouldBe savedBefore
    }

    test("an anonymous login gets no create-subscription when Identity Verification is required") {
        // Given: a new user made while the requirement was already cached, which happens when the
        // app id changes. enqueue drops its create-subscription and keeps its login-user.
        val prefs = savedOperations(login(ANONYMOUS_ID))
        val savedBefore = prefs.operationsJson()
        val harness = Harness(prefs, cachedUser(ANONYMOUS_ID), identityVerification = JwtRequirement.REQUIRED)

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe listOf("login-user $ANONYMOUS_ID")
        prefs.operationsJson() shouldBe savedBefore
    }

    test("an identified cached user is repaired when Identity Verification is required") {
        // Given
        val harness = Harness(savedOperations(), cachedUser(IDENTIFIED_ID, EXTERNAL_ID), identityVerification = JwtRequirement.REQUIRED)

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe listOf("login-user $IDENTIFIED_ID", "create-subscription $IDENTIFIED_ID $PUSH_ID")
        harness.queuedLogin(IDENTIFIED_ID).externalId shouldBe EXTERNAL_ID
    }

    test("the token of a user the repair puts back is kept when the app has logged them out") {
        // Given: an earlier session stored a token for B. The app logs out right after init, so B
        // is not the current user when the saved operations load. The load drops the tokens of
        // users with no work left, and B has none until the repair has run. Without the token B's
        // login would wait, and the SDK would ask the app for a token for a user who is gone.
        val jwtPrefs = MockPreferencesService()
        JwtTokenStore(jwtPrefs).putJwt(EXTERNAL_ID, "token")
        val harness =
            Harness(
                savedOperations(),
                cachedUser(IDENTIFIED_ID, EXTERNAL_ID),
                identityVerification = JwtRequirement.REQUIRED,
                jwtPrefs = jwtPrefs,
            )

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queuedLogin(IDENTIFIED_ID).externalId shouldBe EXTERNAL_ID
        JwtTokenStore(jwtPrefs).getJwt(EXTERNAL_ID) shouldBe "token"
    }

    test("an anonymous user repaired before the requirement is known is removed again when it turns out to be required") {
        // Given: a stuck install usually has no remote params yet, so the requirement is unknown
        // at load and the repair goes ahead. Nothing is sent until the params arrive.
        val prefs = savedOperations()
        val harness = Harness(prefs, cachedUser(ANONYMOUS_ID), identityVerification = JwtRequirement.UNKNOWN)
        harness.operationRepo.loadSavedOperations()
        harness.queued() shouldBe listOf("login-user $ANONYMOUS_ID", "create-subscription $ANONYMOUS_ID $PUSH_ID")

        // When: the params say Identity Verification is required, which purges anonymous operations
        harness.operationRepo.removeOperationsWithoutExternalId()

        // Then
        harness.queued() shouldBe emptyList()
        harness.persisted() shouldBe emptyList()
    }

    // The v4 upgrade. Its migration creates an anonymous user on the v4 player id and logs it in
    // from that subscription. A plain login-user would replace that user with a new one. A logout
    // that was cut short can leave the same state, and after another launch the two cannot be told
    // apart, so this one is skipped. Nothing clears the v4 sync values, so on an install that once
    // ran v4 such a logout is skipped too, on every launch until the app logs in.

    test("an anonymous cached user on a server-side push subscription is left alone when v4 sync values exist") {
        // Given
        val prefs = savedOperations()
        val snapshot = cachedUser(ANONYMOUS_ID, pushSubscription = pushSnapshot(id = "legacy-player-id"), hasLegacySyncValues = true)
        val harness = Harness(prefs, snapshot)

        // When
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe emptyList()
        harness.persisted() shouldBe emptyList()
    }

    test("only the exact v4 combination is skipped") {
        // Each of these differs from the skipped combination in one respect, and is repaired.
        val repaired =
            mapOf(
                "no v4 sync values" to
                    cachedUser(ANONYMOUS_ID, pushSubscription = pushSnapshot(id = "server-push-id"), hasLegacySyncValues = false),
                "a local push subscription id" to
                    cachedUser(ANONYMOUS_ID, pushSubscription = pushSnapshot(id = PUSH_ID), hasLegacySyncValues = true),
                "no push subscription" to
                    cachedUser(ANONYMOUS_ID, pushSubscription = null, hasLegacySyncValues = true),
                "an external id" to
                    cachedUser(IDENTIFIED_ID, EXTERNAL_ID, pushSubscription = pushSnapshot(id = "server-push-id"), hasLegacySyncValues = true),
            )

        repaired.forEach { (difference, snapshot) ->
            val harness = Harness(savedOperations(), snapshot)

            harness.operationRepo.loadSavedOperations()

            withClue("with $difference") {
                harness.queued().firstOrNull() shouldBe "login-user ${snapshot.onesignalId}"
            }
        }
    }

    // What the RecoverFromDroppedLoginBug service did until SDK-5776 removed it. It acted on a
    // logged-in user that still had a local onesignalId while no login-user at all was queued,
    // which SDK 5.0.0 to 5.1.7 could leave behind and a 4xx on Create User still does. It ran on
    // another thread once the repo was initialized, read the identity as it was by then, and
    // appended a login. These two cases replace its two tests.

    test("a logged-in cached user with no login queued gets the login the old recovery added") {
        // Given
        val harness = Harness(savedOperations(), cachedUser(IDENTIFIED_ID, EXTERNAL_ID, pushSubscription = null))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then: the same operation, with nothing for it to wait on
        harness.queued() shouldBe listOf("login-user $IDENTIFIED_ID")
        val login = harness.queuedLogin(IDENTIFIED_ID)
        login.appId shouldBe APP_ID
        login.externalId shouldBe EXTERNAL_ID
        login.existingOnesignalId shouldBe null
        login.canStartExecute shouldBe true
    }

    test("the recovered login is queued by the time initialization completes, ahead of anything enqueued after it") {
        // Given: the old service enqueued after initialization, from its own coroutine, so an
        // operation the app enqueued in between ran ahead of the login. Nothing is sent while the
        // Identity Verification requirement is unknown, which keeps the queue still here.
        val harness = Harness(savedOperations(), cachedUser(IDENTIFIED_ID, EXTERNAL_ID), identityVerification = JwtRequirement.UNKNOWN)

        // When
        harness.startAndAwaitInitialized()
        harness.operationRepo.enqueue(setProperty(IDENTIFIED_ID))
        waitUntil("the later operation is queued") { harness.queued().size == 3 }

        // Then
        harness.queued() shouldBe
            listOf("login-user $IDENTIFIED_ID", "create-subscription $IDENTIFIED_ID $PUSH_ID", "set-property $IDENTIFIED_ID")

        // When: the remote params arrive and Identity Verification is not required
        harness.configModelStore.model.useIdentityVerification = JwtRequirement.NOT_REQUIRED
        harness.operationRepo.forceExecuteOperations()

        // Then
        waitUntil("the recovered login is sent") { harness.batches.isNotEmpty() }
        harness.batches.first() shouldBe listOf("login-user $IDENTIFIED_ID", "create-subscription $IDENTIFIED_ID $PUSH_ID")
    }

    // Waking the queue. The repair does not go through internalEnqueue, which is what normally
    // wakes the loop and, in the background, asks for a run.

    test("a repaired user is sent even when nothing else wakes the queue") {
        // Given: nothing was saved and nothing is enqueued in this launch, so the only thing that
        // can start the queue is the repair itself
        val harness = Harness(savedOperations(), cachedUser(ANONYMOUS_ID))

        // When
        harness.startAndAwaitInitialized()

        // Then
        waitUntil("the repaired user is sent") { harness.batches.isNotEmpty() }
        harness.batches.first() shouldBe listOf("login-user $ANONYMOUS_ID", "create-subscription $ANONYMOUS_ID $PUSH_ID")
    }

    test("a repair made in the background asks for a background run, as an enqueue does") {
        // Given: the app is backgrounded and requests are held for SyncJob
        val backgroundRunRequests = AtomicInteger(0)
        val repaired = Harness(savedOperations(), cachedUser(ANONYMOUS_ID))
        val healthy = Harness(savedOperations(), cachedUser = null)
        listOf(repaired, healthy).forEach {
            it.operationRepo.bindHoldBackgroundHttp { true }
            it.operationRepo.bindIsInForeground { false }
        }
        repaired.operationRepo.bindRequestBackgroundSchedule { backgroundRunRequests.incrementAndGet() }
        healthy.operationRepo.bindRequestBackgroundSchedule { backgroundRunRequests.addAndGet(100) }

        // When
        healthy.operationRepo.loadSavedOperations()
        repaired.operationRepo.loadSavedOperations()

        // Then: one request, from the load that repaired
        backgroundRunRequests.get() shouldBe 1
    }

    // Guards.

    test("an operation without an onesignalId does not break the repair") {
        // The store accepts a saved login-user or login-user-from-subscription that has no
        // onesignalId, and the property getter throws on one. They are put in the queue directly
        // here, because the login dedupe in internalEnqueue already throws on such a login when it
        // loads, before the repair is reached.
        val harness = Harness(savedOperations(setProperty(ANONYMOUS_ID)), cachedUser(ANONYMOUS_ID))
        val withoutIds =
            listOf(LoginUserOperation(), LoginUserFromSubscriptionOperation(), CreateSubscriptionOperation())
                .onEach { it.id = UUID.randomUUID().toString() }
        synchronized(harness.operationRepo.queue) {
            withoutIds.forEach { harness.operationRepo.queue.add(OperationQueueItem(it, bucket = 0)) }
        }

        // When
        harness.operationRepo.loadSavedOperations()

        // Then: the repair still ran
        harness.queuedOperations().take(3).map { it.label() } shouldBe
            listOf("set-property $ANONYMOUS_ID", "login-user $ANONYMOUS_ID", "create-subscription $ANONYMOUS_ID $PUSH_ID")
        harness.queuedOperations().drop(3) shouldBe withoutIds
    }

    test("saved logins that wait on each other do not hang the load") {
        // The SDK never enqueues an anonymous login that waits on another user, so this takes a
        // damaged store. Following the two dependencies in a circle would overflow the stack, and
        // an Error is not something the guard around the repair catches.
        val prefs =
            savedOperations(
                login(ANONYMOUS_ID, existingOnesignalId = IDENTIFIED_ID),
                createPush(IDENTIFIED_ID, EXTERNAL_ID),
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
            )
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))

        // When
        harness.operationRepo.loadSavedOperations()

        // Then: neither can be created, so the cached user's login is released and the other is not
        harness.queuedLogin(IDENTIFIED_ID).existingOnesignalId shouldBe null
        harness.queuedLogin(ANONYMOUS_ID).existingOnesignalId shouldBe IDENTIFIED_ID
    }

    test("a failure inside the repair is contained, and the saved operations still run") {
        // The op-repo scope has no exception handler. A throw while the saved operations load
        // would crash the app on every cold start, which is far worse than a missed repair.
        val otherId = "local-other"
        val prefs = savedOperations(createPush(otherId), login(otherId))
        val failingStore = spyk(OperationModelStore(prefs))
        every { failingStore.add(any<Int>(), any(), any()) } throws IllegalStateException("simulated store failure")
        val harness = Harness(prefs, cachedUser(ANONYMOUS_ID), store = failingStore)

        // When
        harness.startAndAwaitInitialized()

        // Then: initialization completed, and the queue runs what was saved
        waitUntil("the saved operations are sent") { harness.batches.isNotEmpty() }
        harness.batches.first() shouldBe listOf("login-user $otherId", "create-subscription $otherId $PUSH_ID")
    }

    test("a second load in the same process adds nothing") {
        // Given
        val harness = Harness(savedOperations(setProperty(ANONYMOUS_ID)), cachedUser(ANONYMOUS_ID))
        harness.operationRepo.loadSavedOperations()
        val afterFirstLoad = harness.queued()
        afterFirstLoad.size shouldBe 3

        // When: the snapshot is handed over again and the operations load again
        harness.operationRepo.setCachedLocalUser(cachedUser(ANONYMOUS_ID))
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe afterFirstLoad
        harness.persisted() shouldBe afterFirstLoad
    }

    test("a snapshot handed over after the saved operations loaded is ignored") {
        // The repair tells saved operations from new ones by what was queued before the first
        // load. That is not known for a later load, so only the first one may repair.
        val prefs = savedOperations(setProperty(ANONYMOUS_ID))
        val savedBefore = prefs.operationsJson()
        val harness = Harness(prefs, cachedUser = null)
        harness.operationRepo.loadSavedOperations()

        // When
        harness.operationRepo.setCachedLocalUser(cachedUser(ANONYMOUS_ID))
        harness.operationRepo.loadSavedOperations()

        // Then
        harness.queued() shouldBe listOf("set-property $ANONYMOUS_ID")
        prefs.operationsJson() shouldBe savedBefore
    }

    test("the next launch finds the repaired user creatable and adds nothing") {
        // Given: a launch that repaired the user and died before anything was sent
        val prefs = savedOperations(setProperty(ANONYMOUS_ID))
        Harness(prefs, cachedUser(ANONYMOUS_ID)).operationRepo.loadSavedOperations()
        val savedAfterRepair = prefs.operationsJson()

        // When: the next launch, where the cached user is still local
        val nextLaunch = Harness(prefs, cachedUser(ANONYMOUS_ID))
        nextLaunch.operationRepo.loadSavedOperations()

        // Then
        nextLaunch.queued() shouldBe
            listOf("set-property $ANONYMOUS_ID", "login-user $ANONYMOUS_ID", "create-subscription $ANONYMOUS_ID $PUSH_ID")
        prefs.operationsJson() shouldBe savedAfterRepair
    }

    // The log line. It goes to the customer's logcat and to remote logging, so it carries the
    // local ids, which are random, and never the external id.

    test("clearing a dependency logs one warning with the local ids and without the external id") {
        // Given
        val prefs =
            savedOperations(
                createPush(IDENTIFIED_ID, EXTERNAL_ID),
                login(IDENTIFIED_ID, EXTERNAL_ID, existingOnesignalId = ANONYMOUS_ID),
            )
        val harness = Harness(prefs, cachedUser(IDENTIFIED_ID, EXTERNAL_ID))

        // When
        val logged = logsOfThisThread { harness.operationRepo.loadSavedOperations() }

        // Then
        val warnings = logged.filter { it.level == LogLevel.WARN }.map { it.entry }
        warnings.size shouldBe 1
        warnings.single() shouldContain IDENTIFIED_ID
        warnings.single() shouldContain ANONYMOUS_ID
        logged.forEach { it.entry shouldNotContain EXTERNAL_ID }
    }

    test("adding the create operations logs one warning with the local id and without the external id") {
        // Given
        val harness = Harness(savedOperations(), cachedUser(IDENTIFIED_ID, EXTERNAL_ID))

        // When
        val logged = logsOfThisThread { harness.operationRepo.loadSavedOperations() }

        // Then
        val warnings = logged.filter { it.level == LogLevel.WARN }.map { it.entry }
        warnings.size shouldBe 1
        warnings.single() shouldContain IDENTIFIED_ID
        logged.forEach { it.entry shouldNotContain EXTERNAL_ID }
    }

    test("skipping a possible v4 migration logs one warning with the local id") {
        // Given: the one state the repair leaves on a local id on purpose. On an install that once
        // ran v4 it is skipped on every launch until the app logs in, so it has to show in logcat.
        val snapshot = cachedUser(ANONYMOUS_ID, pushSubscription = pushSnapshot(id = "legacy-player-id"), hasLegacySyncValues = true)
        val harness = Harness(savedOperations(), snapshot)

        // When
        val logged = logsOfThisThread { harness.operationRepo.loadSavedOperations() }

        // Then
        val warnings = logged.filter { it.level == LogLevel.WARN }.map { it.entry }
        warnings.size shouldBe 1
        warnings.single() shouldContain ANONYMOUS_ID
        warnings.single() shouldContain "v4 migration"
    }

    test("a load that repairs nothing logs no warning") {
        // Given
        val healthy = Harness(savedOperations(createPush(ANONYMOUS_ID), login(ANONYMOUS_ID)), cachedUser(ANONYMOUS_ID))
        val skipped = Harness(savedOperations(), cachedUser(ANONYMOUS_ID), identityVerification = JwtRequirement.REQUIRED)

        // When
        val logged =
            logsOfThisThread {
                healthy.operationRepo.loadSavedOperations()
                skipped.operationRepo.loadSavedOperations()
            }

        // Then
        logged.filter { it.level == LogLevel.WARN } shouldBe emptyList()
    }
})
