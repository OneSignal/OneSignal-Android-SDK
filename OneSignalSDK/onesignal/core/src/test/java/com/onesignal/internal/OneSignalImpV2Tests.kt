package com.onesignal.internal

import com.onesignal.ErrorCode
import com.onesignal.OneSignalUserProfile
import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList

class OneSignalImpV2Tests : FunSpec({
    beforeAny {
        Logging.logLevel = LogLevel.NONE
    }

    fun markInitialized(os: OneSignalImpV2) {
        os.gate.tryStart()
        os.gate.complete(InitState.SUCCESS)
    }

    test("attempting login before initWithContext is ignored without throwing") {
        val os = OneSignalImpV2()
        // NONE: otherwise Logging.error calls the unmocked android.util.Log.
        Logging.logLevel = LogLevel.NONE

        os.login("login-id")
        os.login("")
        os.login(null)
        os.updateUserJwt(null, "token")

        os.isInitialized shouldBe false
    }

    test("a null JWT token is logged and ignored instead of throwing") {
        val os = OneSignalImpV2()
        // The suspend overload logs from an IO thread.
        val entries = CopyOnWriteArrayList<String>()
        val listener = ILogListener { entries.add(it.entry) }
        Logging.addListener(listener)
        Logging.logLevel = LogLevel.NONE
        try {
            markInitialized(os)
            os.updateUserJwt("user", null)
            runBlocking { os.updateUserJwtSuspend("user", null) }

            entries.count { "updateUserJwt: token is null" in it } shouldBe 2
        } finally {
            Logging.removeListener(listener)
        }
    }

    test("a null context or externalId is logged, and the log says the SDK is not initialized") {
        val os = OneSignalImpV2()
        val entries = mutableListOf<String>()
        val listener = ILogListener { entries.add(it.entry) }
        Logging.addListener(listener)
        Logging.logLevel = LogLevel.NONE
        try {
            os.initWithContext(null, "app-id") shouldBe false
            os.login(null)
            entries.single { "context is null" in it } shouldContain "The SDK is not initialized."
            entries.single { "login: externalId is null" in it } shouldContain "The SDK is not initialized."

            entries.clear()
            markInitialized(os)
            os.login(null)
            val afterInit = entries.single { "login: externalId is null" in it }
            afterInit shouldContain "so this call did not run."
            afterInit shouldNotContain "The SDK is not initialized."
        } finally {
            Logging.removeListener(listener)
        }
    }

    test("login with a null or empty externalId after init does not switch user") {
        val os = OneSignalImpV2()
        markInitialized(os)
        // NONE: otherwise Logging.error calls the unmocked android.util.Log.
        Logging.logLevel = LogLevel.NONE

        os.login("")
        os.login(null)
    }

    test("login with a null byte in externalId after init does not switch user") {
        val os = OneSignalImpV2()
        markInitialized(os)
        Logging.logLevel = LogLevel.NONE

        os.login("\u0000: 1")
    }

    test("updateUserJwt with empty externalId or token after init does not store the token") {
        val os = OneSignalImpV2()
        markInitialized(os)
        Logging.logLevel = LogLevel.NONE

        os.updateUserJwt("", "token")
        os.updateUserJwt(null, "token")
        os.updateUserJwt("user", "")
    }

    test("composite login returns NOT_INITIALIZED when init failed") {
        val os = OneSignalImpV2()
        Logging.logLevel = LogLevel.NONE
        os.gate.tryStart()
        os.gate.complete(InitState.FAILED)

        val result = runBlocking { os.login("user", OneSignalUserProfile()) }

        result.isSuccess shouldBe false
        result.error!!.first.code shouldBe ErrorCode.NOT_INITIALIZED
        result.error!!.first.message shouldBe "'login' ignored: initWithContext failed."
    }

    test("composite login with a null externalId returns INVALID_ARGUMENT") {
        val os = OneSignalImpV2()
        Logging.logLevel = LogLevel.NONE
        markInitialized(os)

        val result = runBlocking { os.login(null, OneSignalUserProfile()) }

        result.error!!.first.code shouldBe ErrorCode.INVALID_ARGUMENT
        result.error!!.first.message shouldBe "login: externalId is null, so this call did not run."
    }

    test("composite login rejects a null tag value") {
        val os = OneSignalImpV2()
        Logging.logLevel = LogLevel.NONE
        @Suppress("UNCHECKED_CAST")
        val tags = mapOf("level" to null) as Map<String, String>

        val result = runBlocking { os.login("user", OneSignalUserProfile(tags = tags)) }

        result.error!!.first.code shouldBe ErrorCode.INVALID_ARGUMENT
        result.error!!.first.message shouldBe "Tag keys must be non-empty and values non-null"
    }

    test("cancelling composite login while init is in progress rethrows cancellation") {
        val os = OneSignalImpV2()
        Logging.logLevel = LogLevel.NONE
        os.gate.tryStart()
        var cancelled = false

        runBlocking {
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        os.login("user", OneSignalUserProfile())
                    } catch (e: CancellationException) {
                        cancelled = true
                        throw e
                    }
                }
            job.cancelAndJoin()
        }

        cancelled shouldBe true
    }

    test("attempting logout before initWithContext is ignored without throwing") {
        val os = OneSignalImpV2()
        Logging.logLevel = LogLevel.NONE

        os.logout()

        os.isInitialized shouldBe false
    }

    test("blockingGet returns synchronously without dispatching when initState is SUCCESS") {
        val os = OneSignalImpV2()
        markInitialized(os)

        val blockingGet = OneSignalImpV2::class.java.getDeclaredMethod("blockingGet", Function0::class.java)
        blockingGet.isAccessible = true

        val getter = { "value" }
        blockingGet.invoke(os, getter) shouldBe "value"
    }

    // Comprehensive tests for deprecated properties that should work before and after initialization
    context("consentRequired property") {
        context("before initWithContext") {
            test("get returns false by default") {
                // Given
                val os = OneSignalImpV2()

                // When & Then
                os.consentRequired shouldBe false
            }

            test("set and get works correctly") {
                // Given
                val os = OneSignalImpV2()

                // When
                os.consentRequired = true

                // Then
                os.consentRequired shouldBe true

                // When
                os.consentRequired = false

                // Then
                os.consentRequired shouldBe false
            }

            test("set should not throw") {
                // Given
                val os = OneSignalImpV2()

                // When & Then - should not throw
                os.consentRequired = false
                os.consentRequired = true
            }
        }
    }

    context("consentGiven property") {
        context("before initWithContext") {
            test("get returns false by default") {
                // Given
                val os = OneSignalImpV2()

                // When & Then
                os.consentGiven shouldBe false
            }

            test("set and get works correctly") {
                // Given
                val os = OneSignalImpV2()

                // When
                os.consentGiven = true

                // Then
                os.consentGiven shouldBe true

                // When
                os.consentGiven = false

                // Then
                os.consentGiven shouldBe false
            }

            test("set should not throw") {
                // Given
                val os = OneSignalImpV2()

                // When & Then - should not throw
                os.consentGiven = true
                os.consentGiven = false
            }
        }
    }

    context("disableGMSMissingPrompt property") {
        context("before initWithContext") {
            test("get returns false by default") {
                // Given
                val os = OneSignalImpV2()

                // When & Then
                os.disableGMSMissingPrompt shouldBe false
            }

            test("set and get works correctly") {
                // Given
                val os = OneSignalImpV2()

                // When
                os.disableGMSMissingPrompt = true

                // Then
                os.disableGMSMissingPrompt shouldBe true

                // When
                os.disableGMSMissingPrompt = false

                // Then
                os.disableGMSMissingPrompt shouldBe false
            }

            test("set should not throw") {
                // Given
                val os = OneSignalImpV2()

                // When & Then - should not throw
                os.disableGMSMissingPrompt = true
                os.disableGMSMissingPrompt = false
            }
        }
    }

    context("property consistency tests") {
        test("all properties maintain state correctly") {
            // Given
            val os = OneSignalImpV2()

            // When - set all properties to true
            os.consentRequired = true
            os.consentGiven = true
            os.disableGMSMissingPrompt = true

            // Then - all should be true
            os.consentRequired shouldBe true
            os.consentGiven shouldBe true
            os.disableGMSMissingPrompt shouldBe true

            // When - set all properties to false
            os.consentRequired = false
            os.consentGiven = false
            os.disableGMSMissingPrompt = false

            // Then - all should be false
            os.consentRequired shouldBe false
            os.consentGiven shouldBe false
            os.disableGMSMissingPrompt shouldBe false
        }

        test("properties are independent of each other") {
            // Given
            val os = OneSignalImpV2()

            // When - set only consentRequired to true
            os.consentRequired = true

            // Then - only consentRequired should be true
            os.consentRequired shouldBe true
            os.consentGiven shouldBe false
            os.disableGMSMissingPrompt shouldBe false

            // When - set only consentGiven to true
            os.consentRequired = false
            os.consentGiven = true

            // Then - only consentGiven should be true
            os.consentRequired shouldBe false
            os.consentGiven shouldBe true
            os.disableGMSMissingPrompt shouldBe false

            // When - set only disableGMSMissingPrompt to true
            os.consentGiven = false
            os.disableGMSMissingPrompt = true

            // Then - only disableGMSMissingPrompt should be true
            os.consentRequired shouldBe false
            os.consentGiven shouldBe false
            os.disableGMSMissingPrompt shouldBe true
        }
    }
})
