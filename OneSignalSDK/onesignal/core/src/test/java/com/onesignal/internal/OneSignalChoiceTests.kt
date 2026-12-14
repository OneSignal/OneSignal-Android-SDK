package com.onesignal.internal

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.IOneSignal
import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.ChoiceTestHook
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.concurrent.CopyOnWriteArrayList

@RobolectricTest
class OneSignalChoiceTests : FunSpec({
    fun resetChoice() {
        ChoiceTestHook.clear()
        listOf("pendingConsentRequired", "pendingConsentGiven", "pendingDisableGmsMissingPrompt")
            .forEach { OneSignalChoice::class.java.getDeclaredField(it).apply { isAccessible = true }.set(OneSignalChoice, null) }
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
        OneSignalChoice.debug
        OneSignalChoice.isInitialized shouldBe false
        OneSignalChoice.consentRequired shouldBe false
        OneSignalChoice.consentRequired = true
        OneSignalChoice.consentGiven = true
        OneSignalChoice.disableGMSMissingPrompt = true

        OneSignalChoice.resolve().shouldBeInstanceOf<OneSignalImpV2>()
    }

    test("suspend consent accessors before init leave the implementation uncreated") {
        OneSignalChoice.setConsentRequired(true)
        OneSignalChoice.setConsentGiven(true)
        OneSignalChoice.setDisableGMSMissingPrompt(true)
        OneSignalChoice.getConsentRequired() shouldBe true
        OneSignalChoice.getConsentGiven() shouldBe true
        OneSignalChoice.getDisableGMSMissingPrompt() shouldBe true

        OneSignalChoice.resolve().shouldBeInstanceOf<OneSignalImpV2>()
    }

    test("consent stashed before the implementation exists is applied to it") {
        OneSignalChoice.consentRequired = true
        OneSignalChoice.consentGiven = true
        OneSignalChoice.disableGMSMissingPrompt = true

        val impl = OneSignalChoice.resolve()

        impl.consentRequired shouldBe true
        impl.consentGiven shouldBe true
        impl.disableGMSMissingPrompt shouldBe true
    }

    test("a setting written after the implementation exists reaches it instead of the stash") {
        val impl = OneSignalChoice.resolve()

        OneSignalChoice.consentGiven = true

        impl.consentGiven shouldBe true
        OneSignalChoice.consentGiven shouldBe true
    }

    test("log levels set before the implementation is built survive construction") {
        Logging.logLevel = LogLevel.VERBOSE
        Logging.visualLogLevel = LogLevel.ERROR

        OneSignalChoice.resolve()

        Logging.logLevel shouldBe LogLevel.VERBOSE
        Logging.visualLogLevel shouldBe LogLevel.ERROR
    }

    test("the first implementation is kept for the rest of the process") {
        val first = OneSignalChoice.resolve()

        OneSignalChoice.resolve() shouldBeSameInstanceAs first
        OneSignalChoice.resolve() shouldBeSameInstanceAs first
    }

    test("a log listener that re-enters during resolve gets the published implementation") {
        val seen = CopyOnWriteArrayList<IOneSignal>()
        val listener = ILogListener { seen += OneSignalChoice.resolve() }
        Logging.addListener(listener)
        val impl =
            try {
                OneSignalChoice.resolve()
            } finally {
                Logging.removeListener(listener)
            }

        seen.forEach { it shouldBeSameInstanceAs impl }
        OneSignalChoice.resolve() shouldBeSameInstanceAs impl
        impl.shouldBeInstanceOf<OneSignalImpV2>()
    }
})
