package com.onesignal.core.services

import android.app.job.JobParameters
import com.onesignal.IOneSignal
import com.onesignal.OneSignal
import com.onesignal.common.services.IServiceProvider
import com.onesignal.common.threading.OneSignalDispatchers
import com.onesignal.core.internal.background.IBackgroundManager
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.IOMockHelper
import com.onesignal.mocks.IOMockHelper.awaitIO
import com.onesignal.mocks.OneSignalRuntimeHook
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking

private class Mocks {
    val syncJobService = spyk(SyncJobService(), recordPrivateCalls = true)
    val jobParameters = mockk<JobParameters>(relaxed = true)
    val mockBackgroundManager = mockk<IBackgroundManager>(relaxed = true)
}

class SyncJobServiceTests : FunSpec({
    lateinit var mocks: Mocks

    // OneSignal.getService is inline and the object mock does not reliably intercept the suspend
    // initWithContext, so both reach the real implementation. This stands in for it.
    val fakeOneSignal = mockk<IOneSignal>(relaxed = true, moreInterfaces = arrayOf(IServiceProvider::class))
    var initAnswer: () -> Boolean = { false }

    listener(IOMockHelper)

    beforeAny {
        Logging.logLevel = LogLevel.NONE
        mocks = Mocks() // fresh instance for each test
        initAnswer = { false }
        every { mocks.syncJobService.jobFinished(any(), any()) } just runs
        mockkObject(OneSignal)
        coEvery { fakeOneSignal.initWithContext(any()) } answers { initAnswer() }
        every { (fakeOneSignal as IServiceProvider).getService(IBackgroundManager::class.java) } returns mocks.mockBackgroundManager
        OneSignalRuntimeHook.publish(fakeOneSignal)
        every { OneSignal.getService<IBackgroundManager>() } returns mocks.mockBackgroundManager
        // IOMockHelper owns the OneSignalDispatchers object mock (incl. the prewarm() stub) for the
        // whole spec; every onStartJob below calls prewarm(). Clear only its recorded calls so the
        // ordering test's count starts at zero, while keeping IOMockHelper's stubbed answers.
        clearMocks(OneSignalDispatchers, answers = false)
    }

    afterAny {
        OneSignalRuntimeHook.publish(null)
        // Tear down only the mock this spec owns. OneSignalDispatchers and the ThreadUtils statics
        // are owned by IOMockHelper and torn down in its afterSpec — unmockkAll() here would strip
        // them after the first test and break the remaining ones.
        unmockkObject(OneSignal)
        // Some tests replace IOMockHelper's inline launchOnIO with a non-running stub.
        every { OneSignalDispatchers.launchOnIO(any<suspend () -> Unit>()) } answers {
            runBlocking { firstArg<suspend () -> Unit>().invoke() }
            mockk(relaxed = true)
        }
    }

    test("onStartJob calls prewarm before launchOnIO") {
        coEvery { OneSignal.initWithContext(any()) } returns false
        initAnswer = { false }

        mocks.syncJobService.onStartJob(mocks.jobParameters)

        verify(exactly = 1) { OneSignalDispatchers.prewarm(any()) }
        // prewarm() must run before the first suspendifyOnIO dispatch, otherwise the cold-init cost
        // would already be paid on the caller (main) thread by the time the helper is entered.
        verifyOrder {
            OneSignalDispatchers.prewarm(any())
            OneSignalDispatchers.launchOnIO(any<suspend () -> Unit>())
        }
    }

    test("onStartJob returns true when initWithContext fails") {
        // Given
        val syncJobService = mocks.syncJobService
        val jobParameters = mocks.jobParameters
        coEvery { OneSignal.initWithContext(any()) } returns false
        initAnswer = { false }

        // When
        val result = syncJobService.onStartJob(jobParameters)

        // Then
        result shouldBe true
    }

    test("onStartJob calls runBackgroundServices when initWithContext succeeds") {
        // Given
        val mockBackgroundManager = mocks.mockBackgroundManager
        val syncJobService = mocks.syncJobService
        val jobParameters = mocks.jobParameters
        coEvery { OneSignal.initWithContext(any()) } returns true
        initAnswer = { true }
        every { mockBackgroundManager.needsJobReschedule } returns false

        // When
        val result = syncJobService.onStartJob(jobParameters)
        awaitIO()

        // Then
        result shouldBe true
        coVerify { mockBackgroundManager.runBackgroundServices() }
        verify { syncJobService.jobFinished(jobParameters, false) }
    }

    test("onStartJob calls jobFinished with false when initWithContext failed") {
        // Given
        val syncJobService = mocks.syncJobService
        val jobParameters = mocks.jobParameters
        coEvery { OneSignal.initWithContext(any()) } returns false
        initAnswer = { false }

        // When
        syncJobService.onStartJob(jobParameters)

        // Then
        verify { syncJobService.jobFinished(jobParameters, false) }
    }

    test("onStartJob calls jobFinished with false when needsJobReschedule is false") {
        // Given
        val syncJobService = mocks.syncJobService
        val jobParameters = mocks.jobParameters
        coEvery { OneSignal.initWithContext(any()) } returns true
        initAnswer = { true }
        every { mocks.mockBackgroundManager.needsJobReschedule } returns false

        // When
        syncJobService.onStartJob(jobParameters)
        awaitIO()

        // Then
        verify { syncJobService.jobFinished(jobParameters, false) }
    }

    test("onStartJob calls jobFinished with true when needsJobReschedule is true") {
        // Given
        val mockBackgroundManager = mocks.mockBackgroundManager
        val syncJobService = mocks.syncJobService
        val jobParameters = mocks.jobParameters
        coEvery { OneSignal.initWithContext(any()) } returns true
        initAnswer = { true }
        every { mockBackgroundManager.needsJobReschedule } returns true

        // When
        syncJobService.onStartJob(jobParameters)
        awaitIO()

        // Then
        verify { syncJobService.jobFinished(jobParameters, true) }
        verify { mockBackgroundManager.needsJobReschedule = false }
    }

    test("onStartJob resets needsJobReschedule to false after reading it") {
        // Given
        val mockBackgroundManager = mocks.mockBackgroundManager
        val syncJobService = mocks.syncJobService
        val jobParameters = mocks.jobParameters
        coEvery { OneSignal.initWithContext(any()) } returns true
        initAnswer = { true }
        every { mockBackgroundManager.needsJobReschedule } returns true

        // When
        syncJobService.onStartJob(jobParameters)
        awaitIO()

        // Then
        verify { mockBackgroundManager.needsJobReschedule = false }
    }

    test("onStopJob matches distinct parameters by job id and cancels the owned coroutine") {
        val job = mockk<Job>(relaxed = true)
        val stopParameters = mockk<JobParameters>(relaxed = true)
        every { mocks.jobParameters.jobId } returns 42
        every { stopParameters.jobId } returns 42
        every { OneSignalDispatchers.launchOnIO(any<suspend () -> Unit>()) } returns job

        mocks.syncJobService.onStartJob(mocks.jobParameters)
        val result = mocks.syncJobService.onStopJob(stopParameters)

        result shouldBe true
        verify { job.cancel() }
        verify(exactly = 0) { OneSignal.getService<IBackgroundManager>() }
    }

    test("onStopJob returns false when no run is active") {
        mocks.syncJobService.onStopJob(mocks.jobParameters) shouldBe false
    }

    test("onStopJob does not cancel a different job id") {
        val job = mockk<Job>(relaxed = true)
        val stopParameters = mockk<JobParameters>(relaxed = true)
        every { mocks.jobParameters.jobId } returns 42
        every { stopParameters.jobId } returns 43
        every { OneSignalDispatchers.launchOnIO(any<suspend () -> Unit>()) } returns job

        mocks.syncJobService.onStartJob(mocks.jobParameters)

        mocks.syncJobService.onStopJob(stopParameters) shouldBe false
        verify(exactly = 0) { job.cancel() }
    }

    test("onStopJob does not reschedule a run that already completed") {
        coEvery { OneSignal.initWithContext(any()) } returns false
        initAnswer = { false }
        mocks.syncJobService.onStartJob(mocks.jobParameters)

        mocks.syncJobService.onStopJob(mocks.jobParameters) shouldBe false
    }

    test("onStartJob reschedules when runBackgroundServices throws") {
        coEvery { OneSignal.initWithContext(any()) } returns true
        initAnswer = { true }
        coEvery { mocks.mockBackgroundManager.runBackgroundServices() } throws RuntimeException("boom")

        mocks.syncJobService.onStartJob(mocks.jobParameters)
        awaitIO()

        verify(exactly = 1) { mocks.syncJobService.jobFinished(mocks.jobParameters, true) }
    }

    test("a winning onStopJob does not also call jobFinished") {
        lateinit var block: suspend () -> Unit
        every { mocks.jobParameters.jobId } returns 42
        every { OneSignalDispatchers.launchOnIO(any<suspend () -> Unit>()) } answers {
            block = firstArg()
            mockk<Job>(relaxed = true)
        }
        coEvery { OneSignal.initWithContext(any()) } throws CancellationException("stopped")
        initAnswer = { throw CancellationException("stopped") }

        mocks.syncJobService.onStartJob(mocks.jobParameters)
        mocks.syncJobService.onStopJob(mocks.jobParameters) shouldBe true
        runCatching { runBlocking { block() } }

        verify(exactly = 0) { mocks.syncJobService.jobFinished(any(), any()) }
    }

    test("onStartJob cancels the previous run's coroutine") {
        val firstJob = mockk<Job>(relaxed = true)
        val secondJob = mockk<Job>(relaxed = true)
        every { OneSignalDispatchers.launchOnIO(any<suspend () -> Unit>()) } returnsMany listOf(firstJob, secondJob)

        mocks.syncJobService.onStartJob(mocks.jobParameters)
        mocks.syncJobService.onStartJob(mocks.jobParameters)

        verify { firstJob.cancel() }
        verify(exactly = 0) { secondJob.cancel() }
    }

    test("onStartJob cancels the coroutine when stopped before the job is recorded") {
        val job = mockk<Job>(relaxed = true)
        every { mocks.jobParameters.jobId } returns 42
        every { OneSignalDispatchers.launchOnIO(any<suspend () -> Unit>()) } answers {
            mocks.syncJobService.onStopJob(mocks.jobParameters) shouldBe true
            job
        }

        mocks.syncJobService.onStartJob(mocks.jobParameters)

        verify { job.cancel() }
    }
})
