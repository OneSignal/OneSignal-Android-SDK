package com.onesignal

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.OneSignalRuntimeHook
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RobolectricTest
class OneSignalTests : FunSpec({
    fun holderField(name: String) = Class.forName("com.onesignal.OneSignalKt").getDeclaredField(name).apply { isAccessible = true }

    fun sdkField() = holderField("sdk")

    fun clearConstructHook() = holderField("afterSdkConstructedForTest").set(null, null)

    beforeEach {
        Logging.logLevel = LogLevel.NONE
        Logging.visualLogLevel = LogLevel.NONE
        OneSignalRuntimeHook.clear()
        clearConstructHook()
    }

    afterEach {
        Logging.logLevel = LogLevel.NONE
        Logging.visualLogLevel = LogLevel.NONE
        OneSignalRuntimeHook.clear()
        clearConstructHook()
    }

    test("isInitialized before first use does not build the implementation") {
        OneSignal.isInitialized shouldBe false
        sdkField().get(null) shouldBe null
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

        OneSignal.Debug

        Logging.logLevel shouldBe LogLevel.VERBOSE
        Logging.visualLogLevel shouldBe LogLevel.ERROR
    }

    test("a log listener that re-enters during first use sees the published implementation") {
        val seen = CopyOnWriteArrayList<Any>()
        val field = sdkField()
        val entered = AtomicBoolean(false)
        val listener =
            ILogListener {
                // isInitialized does not build the instance, so this is the call that re-enters.
                if (entered.compareAndSet(false, true)) OneSignal.consentRequired
                field.get(null)?.let { seen += it }
            }
        Logging.addListener(listener)
        // Construction does not log, so the hook stands in for that line while the lock is held.
        holderField("afterSdkConstructedForTest").set(null, { Logging.warn("first use") })
        try {
            OneSignal.Debug
        } finally {
            Logging.removeListener(listener)
            clearConstructHook()
        }

        val published = field.get(null)
        seen.shouldNotBeEmpty()
        seen.forEach { it shouldBeSameInstanceAs published }
    }
})
