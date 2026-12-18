package com.onesignal.user.internal.operations

import com.onesignal.core.internal.time.ITime
import com.onesignal.mocks.MockHelper
import com.onesignal.user.internal.operations.impl.states.NewRecordsState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk

class NewRecordsStateTests : FunSpec({
    class Clock {
        var wall = 1_000_000_000L
        var elapsed = 10_000L
        val time =
            mockk<ITime>().also {
                every { it.currentTimeMillis } answers { wall }
                every { it.elapsedRealtimeMillis } answers { elapsed }
            }
    }

    fun newState(clock: Clock) =
        NewRecordsState(
            clock.time,
            MockHelper.configModelStore {
                it.opRepoPostCreateDelay = 5_000
                it.opRepoPostCreateRetryUpTo = 60_000
            },
        )

    test("a record can be accessed once the post-create delay passes on the monotonic clock") {
        // Given
        val clock = Clock()
        val state = newState(clock)
        state.add("id")

        // When
        clock.wall -= 60 * 60_000L
        clock.elapsed += 5_000

        // Then
        state.canAccess("id") shouldBe true
    }

    test("a record can't be accessed before the post-create delay even if the wall clock jumps ahead") {
        // Given
        val clock = Clock()
        val state = newState(clock)
        state.add("id")

        // When
        clock.wall += 60 * 60_000L
        clock.elapsed += 4_999

        // Then
        state.canAccess("id") shouldBe false
    }

    test("the missing retry window ends on the monotonic clock even if the wall clock was set back") {
        // Given
        val clock = Clock()
        val state = newState(clock)
        state.add("id")

        // When
        clock.wall -= 60 * 60_000L
        clock.elapsed += 60_001

        // Then
        state.isInMissingRetryWindow("id") shouldBe false
    }
})
