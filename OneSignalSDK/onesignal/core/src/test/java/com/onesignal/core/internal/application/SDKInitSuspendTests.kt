package com.onesignal.core.internal.application

import android.content.Context
import androidx.test.core.app.ApplicationProvider.getApplicationContext
import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.ErrorCode
import com.onesignal.OneSignalUserProfile
import com.onesignal.common.threading.DispatcherTestHooks
import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.internal.OneSignalImp
import com.onesignal.user.internal.identity.IdentityModelStore
import com.onesignal.user.internal.jwt.JwtRequirement
import com.onesignal.user.state.IUserStateObserver
import com.onesignal.user.state.UserChangedState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList

@RobolectricTest
class SDKInitSuspendTests : FunSpec({

    beforeAny {
        Logging.logLevel = LogLevel.NONE
    }

    afterAny {
        val context = getApplicationContext<Context>()

        // AGGRESSIVE CLEANUP: Clear ALL SharedPreferences to ensure complete isolation
        val prefs = context.getSharedPreferences("OneSignal", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        // Also clear any other potential SharedPreferences files
        val otherPrefs = context.getSharedPreferences("com.onesignal", Context.MODE_PRIVATE)
        otherPrefs.edit().clear().commit()

        // Wait longer to ensure cleanup is complete
        Thread.sleep(50)
    }

    // ===== INITIALIZATION TESTS =====

    test("initWithContextSuspend with appId returns true") {
        // Given
        val context = getApplicationContext<Context>()
        val os = OneSignalImp()

        runBlocking {
            // When
            val result = os.initWithContextSuspend(context, "testAppId")

            // Then
            result shouldBe true
            os.isInitialized shouldBe true
        }
    }

    test("initWithContextSuspend with null appId fails when configModel has no appId") {
        // Fresh prefs files: other tests' background inits write the shared store, which made this flaky.
        val context = IsolatedPrefsContext(getApplicationContext())
        val os = OneSignalImp()

        runBlocking {
            os.initWithContextSuspend(context, null) shouldBe false
            os.isInitialized shouldBe false
        }
    }

    test("initWithContextSuspend is idempotent") {
        // Given
        val context = getApplicationContext<Context>()
        val os = OneSignalImp()

        runBlocking {
            // When
            val result1 = os.initWithContextSuspend(context, "testAppId")
            val result2 = os.initWithContextSuspend(context, "testAppId")
            val result3 = os.initWithContextSuspend(context, "testAppId")

            // Then
            result1 shouldBe true
            result2 shouldBe true
            result3 shouldBe true
            os.isInitialized shouldBe true
        }
    }

    // ===== LOGIN TESTS =====

    test("login after initWithContextSuspend switches to the external ID") {
        val context = getApplicationContext<Context>()
        val os = OneSignalImp()

        runBlocking {
            os.initWithContextSuspend(context, "testAppId") shouldBe true
            os.login("testUser123")
            os.user.externalId shouldBe "testUser123"
        }
    }

    test("login with a JWT after initWithContextSuspend switches to the external ID") {
        val context = getApplicationContext<Context>()
        val os = OneSignalImp()

        runBlocking {
            os.initWithContextSuspend(context, "testAppId") shouldBe true
            os.login("testUser789", "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...")
            os.user.externalId shouldBe "testUser789"
        }
    }

    test("logout after login returns to a device-scoped user") {
        val context = getApplicationContext<Context>()
        val os = OneSignalImp()

        runBlocking {
            os.initWithContextSuspend(context, "testAppId") shouldBe true
            os.login("user1")
            os.logout()
            os.user.externalId shouldBe ""
        }
    }

    test("the last of several logins wins") {
        val context = getApplicationContext<Context>()
        val os = OneSignalImp()

        runBlocking {
            os.initWithContextSuspend(context, "testAppId") shouldBe true
            os.login("user1")
            os.login("user2")
            os.login("user3")
            os.user.externalId shouldBe "user3"
        }
    }

    test("login, logout, login ends on the second user") {
        val context = getApplicationContext<Context>()
        val os = OneSignalImp()

        runBlocking {
            os.initWithContextSuspend(context, "testAppId") shouldBe true
            os.login("user1")
            os.logout()
            os.login("user2")
            os.user.externalId shouldBe "user2"
        }
    }

    test("logoutSuspend with identity verification notifies every observer even when one throws") {
        val os = OneSignalImp()
        val states = CopyOnWriteArrayList<Pair<String, String>>()
        // Missing consent holds back the remote params fetch, which would replace the requirement set below.
        os.consentRequired = true

        runBlocking {
            os.initWithContextSuspend(IsolatedPrefsContext(getApplicationContext()), "testAppId") shouldBe true
            os.getService(ConfigModelStore::class.java).model.useIdentityVerification = JwtRequirement.REQUIRED
            os.getService(IdentityModelStore::class.java).model.externalId = "user1"
            os.user.addObserver(
                object : IUserStateObserver {
                    override fun onUserStateChange(state: UserChangedState) = error("observer failure")
                },
            )
            os.user.addObserver(
                object : IUserStateObserver {
                    override fun onUserStateChange(state: UserChangedState) {
                        states.add(state.current.onesignalId to state.current.externalId)
                    }
                },
            )

            os.logoutSuspend()
            os.logoutSuspend()
        }

        os.user.externalId shouldBe ""
        states.toList() shouldBe listOf("" to "")
    }

    test("suspend login, logout and updateUserJwt are ignored without throwing when initWithContext is never called") {
        val oneSignalImp = OneSignalImp()

        runBlocking {
            oneSignalImp.loginSuspend("testUser", null)
            oneSignalImp.logoutSuspend()
            oneSignalImp.updateUserJwtSuspend("testUser", "token")
        }

        oneSignalImp.isInitialized shouldBe false
    }

    test("composite login returns NOT_INITIALIZED when initWithContext is never called") {
        val oneSignalImp = OneSignalImp()

        val result = runBlocking { oneSignalImp.login("testUser", OneSignalUserProfile()) }

        result.data shouldBe null
        result.error!!.first.code shouldBe ErrorCode.NOT_INITIALIZED
    }

    test("suspend consent accessors work before initWithContext") {
        val oneSignalImp = OneSignalImp()
        OneSignalDispatchers.unpublishPoolsForTest()
        var chosePools = false
        DispatcherTestHooks.beforePoolChoice = { chosePools = true }
        try {
            runBlocking {
                oneSignalImp.getDisableGMSMissingPrompt() shouldBe false
                oneSignalImp.setConsentRequired(true)
                oneSignalImp.setConsentGiven(true)
                oneSignalImp.setDisableGMSMissingPrompt(true)
                oneSignalImp.getConsentRequired() shouldBe true
                oneSignalImp.getConsentGiven() shouldBe true
                oneSignalImp.getDisableGMSMissingPrompt() shouldBe true
            }
            chosePools shouldBe false
        } finally {
            DispatcherTestHooks.beforePoolChoice = null
        }
    }
})
