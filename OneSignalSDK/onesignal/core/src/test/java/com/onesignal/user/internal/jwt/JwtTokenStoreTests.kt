package com.onesignal.user.internal.jwt

import com.onesignal.common.threading.Waiter
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.MockPreferencesService
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Holds asks' deliveries until [runAll], so a test decides what happens before they run. */
private class HeldDeliveries(store: JwtTokenStore) {
    private val held = mutableListOf<suspend () -> Unit>()

    init {
        store.launchDelivery = { held.add(it) }
    }

    fun runAll() = runBlocking { while (held.isNotEmpty()) held.removeAt(0)() }
}

class JwtTokenStoreTests : FunSpec({
    beforeEach {
        // Silence logging to avoid android.util.Log.w not-mocked failures in Logging.warn
        Logging.logLevel = LogLevel.NONE
    }

    test("getJwt returns null for an externalId never stored") {
        val store = JwtTokenStore(MockPreferencesService())

        store.getJwt("alice") shouldBe null
    }

    test("putJwt stores a token retrievable by externalId") {
        val store = JwtTokenStore(MockPreferencesService())

        store.putJwt("alice", "token-a")

        store.getJwt("alice") shouldBe "token-a"
    }

    test("putJwt replaces an existing token for the same externalId") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token-a1")

        store.putJwt("alice", "token-a2")

        store.getJwt("alice") shouldBe "token-a2"
    }

    test("putJwt with null is a no-op (invalidate is the explicit path)") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token-a")

        store.putJwt("alice", null)

        store.getJwt("alice") shouldBe "token-a"
    }

    test("invalidateJwt removes the token for externalId") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token-a")

        store.invalidateJwt("alice")

        store.getJwt("alice") shouldBe null
    }

    test("invalidateRejectedJwt removes the rejected token, or asks when none is stored") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token-a")

        store.invalidateRejectedJwt("alice", "token-a")
        store.invalidateRejectedJwt("bob", null)

        store.getJwt("alice") shouldBe null
        store.pendingTokenAsks() shouldBe listOf("alice", "bob")
    }

    test("invalidateRejectedJwt keeps a token stored after the rejected one and does not ask") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token-a2")
        store.putJwt("bob", "token-b")

        store.invalidateRejectedJwt("alice", "token-a1")
        store.invalidateRejectedJwt("bob", null)

        store.getJwt("alice") shouldBe "token-a2"
        store.getJwt("bob") shouldBe "token-b"
        store.pendingTokenAsks() shouldBe emptyList()
    }

    test("invalidateJwt on an absent externalId is a no-op (no crash)") {
        val store = JwtTokenStore(MockPreferencesService())

        store.invalidateJwt("alice")

        store.getJwt("alice") shouldBe null
    }

    test("putJwt persists to preferences and can be recovered by a fresh store instance") {
        val prefs = MockPreferencesService()
        val first = JwtTokenStore(prefs)
        first.putJwt("alice", "token-a")
        first.putJwt("bob", "token-b")

        val second = JwtTokenStore(prefs)

        second.getJwt("alice") shouldBe "token-a"
        second.getJwt("bob") shouldBe "token-b"
    }

    test("invalidateJwt persists so next launch does not see the token") {
        val prefs = MockPreferencesService()
        val first = JwtTokenStore(prefs)
        first.putJwt("alice", "token-a")
        first.invalidateJwt("alice")

        val second = JwtTokenStore(prefs)

        second.getJwt("alice") shouldBe null
    }

    test("pruneToExternalIds removes tokens whose externalId is not in the active set") {
        val prefs = MockPreferencesService()
        JwtTokenStore(prefs).apply {
            putJwt("alice", "token-a")
            putJwt("bob", "token-b")
            putJwt("chris", "token-c")
        }
        val store = JwtTokenStore(prefs)

        store.pruneToExternalIds(setOf("alice", "chris"))

        store.getJwt("alice") shouldBe "token-a"
        store.getJwt("bob") shouldBe null
        store.getJwt("chris") shouldBe "token-c"
    }

    test("pruneToExternalIds keeps a token stored this session") {
        val prefs = MockPreferencesService()
        JwtTokenStore(prefs).putJwt("alice", "token-a")
        val store = JwtTokenStore(prefs)
        store.putJwt("bob", "token-b")

        store.pruneToExternalIds(emptySet())

        store.getJwt("alice") shouldBe null
        store.getJwt("bob") shouldBe "token-b"
    }

    test("subscribers are notified when a new JWT is put") {
        val store = JwtTokenStore(MockPreferencesService())
        val calls = mutableListOf<String>()
        store.addInternalUpdateListener(
            object : IJwtUpdateListener {
                override fun onJwtUpdated(externalId: String) {
                    calls.add(externalId)
                }
            },
        )

        store.putJwt("alice", "token-a")

        calls shouldBe listOf("alice")
    }

    test("subscribers are NOT notified when putJwt does not change the stored token") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token-a")
        val calls = mutableListOf<String>()
        store.addInternalUpdateListener(
            object : IJwtUpdateListener {
                override fun onJwtUpdated(externalId: String) {
                    calls.add(externalId)
                }
            },
        )

        store.putJwt("alice", "token-a")

        calls.isEmpty() shouldBe true
    }

    test("invalidateJwt does NOT fire onJwtUpdated to internal listeners") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token-a")
        val updatedCalls = mutableListOf<String>()
        store.addInternalUpdateListener(
            object : IJwtUpdateListener {
                override fun onJwtUpdated(externalId: String) {
                    updatedCalls.add(externalId)
                }
            },
        )

        // putJwt above already fired onJwtUpdated once; invalidateJwt should not add another.
        updatedCalls.size shouldBe 0
        store.invalidateJwt("alice")
        updatedCalls.size shouldBe 0
    }

    test("invalidating a user with no stored token still asks for one") {
        val store = JwtTokenStore(MockPreferencesService())
        var firedExternalId: String? = null
        val waiter = Waiter()
        store.addUserJwtInvalidatedListener { event ->
            firedExternalId = event.externalId
            waiter.wake()
        }

        store.invalidateJwt("alice")
        waiter.waitForWake()

        firedExternalId shouldBe "alice"
    }

    test("a user is asked once until a token is stored for it") {
        val store = JwtTokenStore(MockPreferencesService())
        val deliveries = HeldDeliveries(store)
        val calls = mutableListOf<String>()
        store.addUserJwtInvalidatedListener { event -> calls.add(event.externalId) }

        store.putJwt("alice", "token-1")
        store.invalidateJwt("alice")
        store.askForToken("alice")
        deliveries.runAll()
        calls shouldBe listOf("alice")

        store.putJwt("alice", "token-2")
        store.pendingTokenAsks() shouldBe emptyList()
        store.invalidateJwt("alice")
        deliveries.runAll()
        calls shouldBe listOf("alice", "alice")
    }

    test("clearAsk lets a user be asked again") {
        val store = JwtTokenStore(MockPreferencesService())
        val deliveries = HeldDeliveries(store)
        val calls = mutableListOf<String>()
        store.addUserJwtInvalidatedListener { event -> calls.add(event.externalId) }

        store.askForToken("alice")
        deliveries.runAll()
        store.clearAsk("alice")
        store.askForToken("alice")
        deliveries.runAll()

        calls shouldBe listOf("alice", "alice")
    }

    test("a listener added before an ask is delivered hears it once") {
        val store = JwtTokenStore(MockPreferencesService())
        val deliveries = HeldDeliveries(store)
        val earlyCalls = mutableListOf<String>()
        val lateCalls = mutableListOf<String>()
        store.addUserJwtInvalidatedListener { event -> earlyCalls.add(event.externalId) }

        store.askForToken("alice")
        store.addUserJwtInvalidatedListener { event -> lateCalls.add(event.externalId) }
        deliveries.runAll()

        earlyCalls shouldBe listOf("alice")
        lateCalls shouldBe listOf("alice")
    }

    test("an ask answered before it is delivered is not delivered") {
        val store = JwtTokenStore(MockPreferencesService())
        val deliveries = HeldDeliveries(store)
        val calls = mutableListOf<String>()
        store.addUserJwtInvalidatedListener { event -> calls.add(event.externalId) }

        store.askForToken("alice")
        store.putJwt("alice", "token-a")
        deliveries.runAll()

        calls shouldBe emptyList()
    }

    test("an ask answered and made again before delivery is delivered once") {
        val store = JwtTokenStore(MockPreferencesService())
        val deliveries = HeldDeliveries(store)
        val calls = mutableListOf<String>()
        store.addUserJwtInvalidatedListener { event -> calls.add(event.externalId) }

        store.askForToken("alice")
        store.putJwt("alice", "token-a")
        store.invalidateJwt("alice")
        deliveries.runAll()

        calls shouldBe listOf("alice")
    }

    test("throwing IUserJwtInvalidatedListener subscriber is isolated; other subscribers still fire") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token-a")
        val laterCalls = mutableListOf<String>()
        val waiter = Waiter()
        store.addUserJwtInvalidatedListener { _ -> throw RuntimeException("boom") }
        store.addUserJwtInvalidatedListener { event ->
            laterCalls.add(event.externalId)
            waiter.wake()
        }

        store.invalidateJwt("alice")
        waiter.waitForWake()

        laterCalls shouldBe listOf("alice")
        store.getJwt("alice") shouldBe null
    }

    test("pruneToExternalIds fires for each removed externalId") {
        val prefs = MockPreferencesService()
        JwtTokenStore(prefs).apply {
            putJwt("alice", "token-a")
            putJwt("bob", "token-b")
            putJwt("chris", "token-c")
        }
        val store = JwtTokenStore(prefs)
        val calls = mutableListOf<String>()
        store.addInternalUpdateListener(
            object : IJwtUpdateListener {
                override fun onJwtUpdated(externalId: String) {
                    calls.add(externalId)
                }
            },
        )

        store.pruneToExternalIds(setOf("alice"))

        // Order is not deterministic across JVMs; check set semantics.
        calls.toSet() shouldBe setOf("bob", "chris")
    }

    test("unsubscribed listener is not notified") {
        val store = JwtTokenStore(MockPreferencesService())
        val calls = mutableListOf<String>()
        val listener =
            object : IJwtUpdateListener {
                override fun onJwtUpdated(externalId: String) {
                    calls.add(externalId)
                }
            }
        store.addInternalUpdateListener(listener)
        store.removeInternalUpdateListener(listener)

        store.putJwt("alice", "token-a")

        calls.isEmpty() shouldBe true
    }

    test("persisted JSON is the expected shape") {
        val prefs = MockPreferencesService()
        val store = JwtTokenStore(prefs)

        store.putJwt("alice", "token-a")
        store.putJwt("bob", "token-b")

        val raw = prefs.getString(PreferenceStores.ONESIGNAL, PreferenceOneSignalKeys.PREFS_OS_JWT_TOKENS)
        val obj = JSONObject(requireNotNull(raw))
        obj.getString("alice") shouldBe "token-a"
        obj.getString("bob") shouldBe "token-b"
    }

    test("malformed persisted JSON starts fresh without crashing") {
        val prefs =
            MockPreferencesService(
                mapOf(PreferenceOneSignalKeys.PREFS_OS_JWT_TOKENS to "{not valid json"),
            )
        val store = JwtTokenStore(prefs)

        store.getJwt("alice") shouldBe null
        // Can still store new tokens after a malformed load
        store.putJwt("alice", "token-a")
        store.getJwt("alice") shouldBe "token-a"
    }

    test("invalidateJwt fires registered IUserJwtInvalidatedListener with the externalId") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "stale-token")

        var firedExternalId: String? = null
        val waiter = Waiter()
        store.addUserJwtInvalidatedListener { event ->
            firedExternalId = event.externalId
            waiter.wake()
        }

        store.invalidateJwt("alice")
        waiter.waitForWake()

        firedExternalId shouldBe "alice"
    }

    test("a listener added later is told every ask still unanswered") {
        // Matches iOS: an ask nobody heard is replayed when a listener is added.
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "stale-token")
        store.invalidateJwt("alice")
        store.invalidateJwt("bob")
        store.invalidateJwt("chris")
        store.putJwt("chris", "fresh-token")

        val calls = CopyOnWriteArrayList<String>()
        val deliveries = HeldDeliveries(store)
        store.addUserJwtInvalidatedListener { event -> calls.add(event.externalId) }
        deliveries.runAll()

        calls shouldBe listOf("alice", "bob")
    }

    test("adding the same listener again registers it once and replays unanswered asks") {
        val store = JwtTokenStore(MockPreferencesService())
        val deliveries = HeldDeliveries(store)
        val calls = mutableListOf<String>()
        val listener = com.onesignal.IUserJwtInvalidatedListener { event -> calls.add(event.externalId) }
        store.addUserJwtInvalidatedListener(listener)
        store.askForToken("alice")
        deliveries.runAll()
        calls shouldBe listOf("alice")

        store.addUserJwtInvalidatedListener(listener)
        deliveries.runAll()
        calls shouldBe listOf("alice", "alice")

        store.askForToken("bob")
        deliveries.runAll()
        calls shouldBe listOf("alice", "alice", "bob")

        store.removeUserJwtInvalidatedListener(listener)
        store.invalidateJwt("chris")
        deliveries.runAll()
        calls shouldBe listOf("alice", "alice", "bob")
    }

    test("removeUserJwtInvalidatedListener stops further notifications") {
        val store = JwtTokenStore(MockPreferencesService())
        store.putJwt("alice", "token")

        val deliveries = HeldDeliveries(store)
        var fireCount = 0
        val listener = com.onesignal.IUserJwtInvalidatedListener { _ -> fireCount++ }
        store.addUserJwtInvalidatedListener(listener)

        store.invalidateJwt("alice")
        store.removeUserJwtInvalidatedListener(listener)
        deliveries.runAll()

        fireCount shouldBe 0
    }
})
