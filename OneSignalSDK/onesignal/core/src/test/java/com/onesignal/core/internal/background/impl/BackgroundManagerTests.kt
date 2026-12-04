package com.onesignal.core.internal.background.impl

import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.core.internal.background.IBackgroundService
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.MockHelper
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.Job

/**
 * Asserts that BackgroundManager.onFocus / onUnfocused route through
 * OneSignalDispatchers.launchOnSerialIO so the JobScheduler Binder call doesn't run inline on the
 * main thread (avoiding an ANR), and that rapid bursts stay in submission order.
 */
class BackgroundManagerTests : FunSpec({

    beforeEach {
        Logging.logLevel = LogLevel.NONE
    }

    afterEach {
        unmockkObject(OneSignalDispatchers)
    }

    test("onFocus routes through OneSignalDispatchers.launchOnSerialIO") {
        mockkObject(OneSignalDispatchers)
        every { OneSignalDispatchers.launchOnSerialIO(any<suspend () -> Unit>()) } returns mockk<Job>(relaxed = true)

        val backgroundManager =
            BackgroundManager(
                MockHelper.applicationService(),
                MockHelper.time(0L),
                emptyList(),
            )

        backgroundManager.onFocus(firedOnSubscribe = false)

        verify(exactly = 1) { OneSignalDispatchers.launchOnSerialIO(any<suspend () -> Unit>()) }
    }

    test("onUnfocused routes through OneSignalDispatchers.launchOnSerialIO") {
        mockkObject(OneSignalDispatchers)
        every { OneSignalDispatchers.launchOnSerialIO(any<suspend () -> Unit>()) } returns mockk<Job>(relaxed = true)

        val backgroundManager =
            BackgroundManager(
                MockHelper.applicationService(),
                MockHelper.time(0L),
                emptyList(),
            )

        backgroundManager.onUnfocused()

        verify(exactly = 1) { OneSignalDispatchers.launchOnSerialIO(any<suspend () -> Unit>()) }
    }

    test("rapid unfocus -> focus burst submits both events to the serial dispatcher in order") {
        mockkObject(OneSignalDispatchers)
        every { OneSignalDispatchers.launchOnSerialIO(any<suspend () -> Unit>()) } returns mockk<Job>(relaxed = true)

        val backgroundManager =
            BackgroundManager(
                MockHelper.applicationService(),
                MockHelper.time(0L),
                emptyList(),
            )

        // Simulate the user backgrounding then immediately foregrounding the app on the main
        // thread. Both calls must route through the same serial dispatcher so the IO worker
        // observes them in this submission order.
        backgroundManager.onUnfocused()
        backgroundManager.onFocus(firedOnSubscribe = false)

        verify(exactly = 2) { OneSignalDispatchers.launchOnSerialIO(any<suspend () -> Unit>()) }
        verifyOrder {
            OneSignalDispatchers.launchOnSerialIO(any<suspend () -> Unit>())
            OneSignalDispatchers.launchOnSerialIO(any<suspend () -> Unit>())
        }
    }

    test("runBackgroundServices runs services in backgroundRunOrder regardless of registration order") {
        val calls = mutableListOf<String>()
        val session =
            object : IBackgroundService {
                override val scheduleBackgroundRunIn: Long? = null

                override suspend fun backgroundRun() {
                    calls.add("session")
                }
            }
        val opRepo =
            object : IBackgroundService {
                override val scheduleBackgroundRunIn: Long? = null
                override val backgroundRunOrder: Int = 1

                override suspend fun backgroundRun() {
                    calls.add("opRepo")
                }
            }
        val backgroundManager =
            BackgroundManager(
                MockHelper.applicationService(),
                MockHelper.time(0L),
                listOf(opRepo, session),
            )

        backgroundManager.runBackgroundServices()

        calls shouldBe listOf("session", "opRepo")
    }
})
