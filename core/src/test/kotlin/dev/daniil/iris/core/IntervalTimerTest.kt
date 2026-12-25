package dev.daniil.iris.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IntervalTimerTest {
    private val origin = System.nanoTime()
    private fun now() = (System.nanoTime() - origin) / 1_000_000

    @Test fun `keeps to the rhythm, whatever a shot takes`() = runBlocking {
        val times = mutableListOf<Long>()
        IntervalTimer(::now).run(IntervalPlan(1, 3), { times += now(); delay(300); true }) {}
        assertEquals(3, times.size)
        assertTrue("$times", times[1] - times[0] in 950..1100 && times[2] - times[0] in 1950..2100)
    }

    @Test fun `skips missed moments instead of catching up`() = runBlocking {
        val times = mutableListOf<Long>()
        var last = IntervalProgress(0, 0, 0)
        IntervalTimer(::now).run(IntervalPlan(1, 2), { times += now(); delay(if (times.size == 1) 1500 else 0); true }) { last = it }
        assertTrue("$times", times[1] - times[0] in 1950..2100)
        assertEquals(2, last.taken)
        assertEquals(1, last.skipped)
    }

    @Test fun `a refused shot does not count`() = runBlocking {
        var tries = 0
        var last = IntervalProgress(0, 0, 0)
        IntervalTimer(::now).run(IntervalPlan(1, 1), { ++tries == 2 }) { last = it }
        assertEquals(IntervalProgress(1, 1, last.nextInMs), last)
    }

    @Test fun `runs until stopped`() = runBlocking {
        var shots = 0
        withTimeoutOrNull(2500) { IntervalTimer(::now).run(IntervalPlan(1, null), { shots++; true }) {} }
        assertEquals(3, shots)
    }
}
