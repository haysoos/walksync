package com.hiddenoutlier.walksync.core

/** The treadmill's own running totals for its current session. They only go up until the treadmill resets them. */
data class Counters(val steps: Int, val distanceM: Int, val elapsedS: Int) {
    fun anyBelow(o: Counters) = steps < o.steps || distanceM < o.distanceM || elapsedS < o.elapsedS
    operator fun minus(o: Counters) = Counters(steps - o.steps, distanceM - o.distanceM, elapsedS - o.elapsedS)
}

/** A walk in progress or just finished. Totals are [last] minus [base]. Times are epoch milliseconds. */
data class Walk(
    val id: String,
    val startMs: Long,
    val lastMoveMs: Long,
    val base: Counters,
    val last: Counters,
    val speedKmh: Double = 0.0,
) {
    val totals: Counters get() = last - base
    /** End time: the last moment the belt was seen moving, at least one second after the start. */
    val endMs: Long get() = maxOf(lastMoveMs, startMs + 1000)
}

sealed interface WalkEvent {
    val walk: Walk
    data class Started(override val walk: Walk) : WalkEvent
    data class Updated(override val walk: Walk) : WalkEvent
    data class Ended(override val walk: Walk) : WalkEvent
}

/** What has to survive a crash or restart, alongside the open walk itself. */
data class TrackerState(val open: Walk?, val lastSeen: Counters?)

/**
 * Turns treadmill packets into walks. Pure logic, no Android, so it is unit tested with recorded packets.
 *
 * - A walk starts when the belt moves (speed > 0).
 * - It ends once the belt has not moved for [endAfterMs] (checked on every packet and by [onTick]).
 * - Treadmill counters are cumulative for its session. A walk's totals are the counters minus a baseline, so
 *   repeated packets, reconnects and connecting mid-walk never double count.
 * - Counters going down means the treadmill reset (a new session): the open walk ends with what it had.
 * - If the belt starts again after a walk ended without a reset, the new walk's baseline is the old totals.
 * - Connecting mid-walk with no history: the baseline is zero (the treadmill counts from its session start) and
 *   the start time is back-dated by the treadmill's elapsed time.
 */
class WalkTracker(
    private val endAfterMs: Long,
    private val newId: () -> String,
    state: TrackerState = TrackerState(null, null),
) {
    var open: Walk? = state.open
        private set
    var lastSeen: Counters? = state.lastSeen
        private set

    val state get() = TrackerState(open, lastSeen)

    fun onPacket(atMs: Long, d: TreadmillData): List<WalkEvent> {
        val steps = d.steps ?: return emptyList() // no step field: never invent steps
        val c = Counters(steps, d.distanceM ?: 0, d.elapsedS ?: 0)
        val speed = d.speedKmh ?: 0.0
        val events = mutableListOf<WalkEvent>()

        val prev = lastSeen
        if (prev != null && c.anyBelow(prev)) {
            // Treadmill reset its counters: a new treadmill session.
            open?.let { events += WalkEvent.Ended(it) }
            open = null
            lastSeen = null
        }
        // An open walk restored after a restart may have a higher baseline than these counters if the treadmill
        // reset while we were away.
        open?.let { w ->
            if (c.anyBelow(w.last)) {
                events += WalkEvent.Ended(w)
                open = null
            }
        }
        open?.let { w ->
            if (atMs - w.lastMoveMs >= endAfterMs && speed == 0.0) {
                events += WalkEvent.Ended(w)
                open = null
            }
        }

        val moving = speed > 0.0
        val w = open
        if (w == null) {
            if (moving) {
                val base = lastSeen ?: Counters(0, 0, 0)
                val sinceBase = (c.elapsedS - base.elapsedS).coerceAtLeast(0)
                val walk = Walk(newId(), atMs - sinceBase * 1000L, atMs, base, c, speed)
                open = walk
                events += WalkEvent.Started(walk)
            }
        } else {
            val progressed = c.elapsedS > w.last.elapsedS || c.steps > w.last.steps
            val updated = w.copy(last = c, speedKmh = speed, lastMoveMs = if (moving || progressed) atMs else w.lastMoveMs)
            if (updated != w) {
                open = updated
                events += WalkEvent.Updated(updated)
            }
        }
        lastSeen = c
        return events
    }

    /** Called periodically (and when the connection is lost) to end a walk the belt has stopped on. */
    fun onTick(nowMs: Long): List<WalkEvent> {
        val w = open ?: return emptyList()
        if (nowMs - w.lastMoveMs < endAfterMs) return emptyList()
        open = null
        return listOf(WalkEvent.Ended(w.copy(speedKmh = 0.0)))
    }
}
