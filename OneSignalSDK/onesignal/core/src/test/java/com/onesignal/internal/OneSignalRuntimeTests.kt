package com.onesignal.internal

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.IOneSignal
import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.OneSignalRuntimeHook
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.concurrent.CopyOnWriteArrayList

@RobolectricTest
class OneSignalRuntimeTests : FunSpec({
    fun resetChoice() {
        OneSignalRuntimeHook.clear()
        listOf("pendingConsentRequired", "pendingConsentGiven", "pendingDisableGmsMissingPrompt")
            .forEach { OneSignalRuntime::class.java.getDeclaredField(it).apply { isAccessible = true }.set(OneSignalRuntime, null) }
    }

    beforeEach {
        Logging.logLevel = LogLevel.NONE
        resetChoice()
    }

    afterEach {
        Logging.logLevel = LogLevel.NONE
        Logging.visualLogLevel = LogLevel.NONE
        resetChoice()
    }

    test("settings touched before init leave the implementation uncreated") {
        OneSignalRuntime.debug
        OneSignalRuntime.isInitialized shouldBe false
        OneSignalRuntime.consentRequired shouldBe false
        OneSignalRuntime.consentRequired = true
        OneSignalRuntime.consentGiven = true
        OneSignalRuntime.disableGMSMissingPrompt = true

        OneSignalRuntime.resolve().shouldBeInstanceOf<OneSignalImp>()
    }

    test("suspend consent accessors before init leave the implementation uncreated") {
        OneSignalRuntime.setConsentRequired(true)
        OneSignalRuntime.setConsentGiven(true)
        OneSignalRuntime.setDisableGMSMissingPrompt(true)
        OneSignalRuntime.getConsentRequired() shouldBe true
        OneSignalRuntime.getConsentGiven() shouldBe true
        OneSignalRuntime.getDisableGMSMissingPrompt() shouldBe true

        OneSignalRuntime.resolve().shouldBeInstanceOf<OneSignalImp>()
    }

    test("consent stashed before the implementation exists is applied to it") {
        OneSignalRuntime.consentRequired = true
        OneSignalRuntime.consentGiven = true
        OneSignalRuntime.disableGMSMissingPrompt = true

        val impl = OneSignalRuntime.resolve()

        impl.consentRequired shouldBe true
        impl.consentGiven shouldBe true
        impl.disableGMSMissingPrompt shouldBe true
    }

    test("a setting written after the implementation exists reaches it instead of the stash") {
        val impl = OneSignalRuntime.resolve()

        OneSignalRuntime.consentGiven = true

        impl.consentGiven shouldBe true
        OneSignalRuntime.consentGiven shouldBe true
    }

    test("log levels set before the implementation is built survive construction") {
        Logging.logLevel = LogLevel.VERBOSE
        Logging.visualLogLevel = LogLevel.ERROR

        OneSignalRuntime.resolve()

        Logging.logLevel shouldBe LogLevel.VERBOSE
        Logging.visualLogLevel shouldBe LogLevel.ERROR
    }

    test("the first implementation is kept for the rest of the process") {
        val first = OneSignalRuntime.resolve()

        OneSignalRuntime.resolve() shouldBeSameInstanceAs first
        OneSignalRuntime.resolve() shouldBeSameInstanceAs first
    }

    test("a log listener that re-enters during resolve gets the published implementation") {
        val seen = CopyOnWriteArrayList<IOneSignal>()
        val listener = ILogListener { seen += OneSignalRuntime.resolve() }
        Logging.addListener(listener)
        val impl =
            try {
                OneSignalRuntime.resolve()
            } finally {
                Logging.removeListener(listener)
            }

        seen.forEach { it shouldBeSameInstanceAs impl }
        OneSignalRuntime.resolve() shouldBeSameInstanceAs impl
        impl.shouldBeInstanceOf<OneSignalImp>()
    }
})
