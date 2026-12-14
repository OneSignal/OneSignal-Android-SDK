package com.onesignal

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.OneSignalRuntimeHook
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.concurrent.CopyOnWriteArrayList

@RobolectricTest
class OneSignalTests : FunSpec({
    fun sdkField() = Class.forName("com.onesignal.OneSignalKt").getDeclaredField("sdk").apply { isAccessible = true }

    beforeEach {
        Logging.logLevel = LogLevel.NONE
        Logging.visualLogLevel = LogLevel.NONE
        OneSignalRuntimeHook.clear()
    }

    afterEach {
        Logging.logLevel = LogLevel.NONE
        Logging.visualLogLevel = LogLevel.NONE
        OneSignalRuntimeHook.clear()
    }

    test("consent set before init is kept, and init has not run") {
        OneSignal.consentRequired = true
        OneSignal.consentGiven = true
        OneSignal.disableGMSMissingPrompt = true

        OneSignal.consentRequired shouldBe true
        OneSignal.consentGiven shouldBe true
        OneSignal.disableGMSMissingPrompt shouldBe true
        OneSignal.isInitialized shouldBe false
    }

    test("log levels set before the implementation is built survive construction") {
        Logging.logLevel = LogLevel.VERBOSE
        Logging.visualLogLevel = LogLevel.ERROR

        OneSignal.isInitialized

        Logging.logLevel shouldBe LogLevel.VERBOSE
        Logging.visualLogLevel shouldBe LogLevel.ERROR
    }

    test("a log listener that re-enters during first use sees the published implementation") {
        val seen = CopyOnWriteArrayList<Any>()
        val field = sdkField()
        val listener = ILogListener { field.get(null)?.let { seen += it } }
        Logging.addListener(listener)
        try {
            OneSignal.isInitialized
        } finally {
            Logging.removeListener(listener)
        }

        val published = field.get(null)
        seen.forEach { it shouldBeSameInstanceAs published }
    }
})
