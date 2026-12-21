package com.onesignal.inAppMessages.internal

import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.inAppMessages.IInAppMessageClickListener
import com.onesignal.inAppMessages.IInAppMessageLifecycleListener
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import java.util.concurrent.ConcurrentLinkedQueue

@RobolectricTest
class MisconfiguredIAMManagerTests : FunSpec({
    val logs = ConcurrentLinkedQueue<String>()
    val listener = ILogListener { if (it.level == LogLevel.WARN) logs.add(it.entry) }

    beforeAny {
        logs.clear()
        Logging.addListener(listener)
    }

    afterAny {
        Logging.removeListener(listener)
    }

    test("trigger and paused calls warn and do nothing instead of throwing") {
        val manager = MisconfiguredIAMManager()

        manager.paused = false
        manager.addTrigger("k", "v")
        manager.addTriggers(mapOf("k" to "v"))
        manager.removeTrigger("k")
        manager.removeTriggers(listOf("k"))
        manager.clearTriggers()

        logs.size shouldBe 6
        logs.all { it.contains("com.onesignal:in-app-messages") } shouldBe true
    }

    test("listener calls do nothing without warning") {
        val manager = MisconfiguredIAMManager()
        val click = mockk<IInAppMessageClickListener>()
        val lifecycle = mockk<IInAppMessageLifecycleListener>()

        manager.addClickListener(click)
        manager.removeClickListener(click)
        manager.addLifecycleListener(lifecycle)
        manager.removeLifecycleListener(lifecycle)

        logs.size shouldBe 0
    }

    test("paused reports true even after setting false") {
        val manager = MisconfiguredIAMManager()
        manager.paused = false

        manager.paused shouldBe true
    }
})
