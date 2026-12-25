package dev.daniil.iris.core

import kotlinx.coroutines.delay

data class IntervalPlan(
    val everySeconds: Int,
    /** Null means until you stop it. */
    val count: Int?,
)

data class IntervalProgress(val taken: Int, val skipped: Int, val nextInMs: Long)

/**
 * Takes a photo every so many seconds.
 *
 * The moments are fixed when it starts: start, start + 10 s, start + 20 s ... Waiting "10 seconds
 * after each photo" would add the time the camera needs for every shot, and after an hour the
 * series would run minutes late.
 *
 * If a photo takes longer than the interval, the missed moments are skipped and not caught up,
 * because a busy camera should not get a pile of requests as soon as it is free again.
 */
class IntervalTimer(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {

    /** [shoot] returns whether the photo was really taken. Only those count towards the plan. */
    suspend fun run(plan: IntervalPlan, shoot: suspend () -> Boolean, onProgress: (IntervalProgress) -> Unit) {
        val every = plan.everySeconds * 1_000L
        val start = nowMs()
        var slot = 0L
        var taken = 0
        var skipped = 0
        while (plan.count == null || taken < plan.count) {
            val wait = start + slot * every - nowMs()
            if (wait > 0) delay(wait)
            if (shoot()) taken++ else skipped++
            val next = maxOf(slot + 1, (nowMs() - start + every - 1) / every)
            skipped += (next - slot - 1).toInt()
            slot = next
            onProgress(IntervalProgress(taken, skipped, maxOf(start + slot * every - nowMs(), 0)))
        }
    }
}
