package com.grafana.opentelemetry.android

import io.opentelemetry.api.logs.Logger
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val PERIOD_NS = 30_000_000_000L
private const val SLOW_NS = 16_000_000L
private const val FROZEN_NS = 700_000_000L
private const val NS_PER_SECOND = 1_000_000_000.0

internal data class FrameRange(val count: Long, val delay: Long, val maximum: Long)

private class FrameRangeTally {
    var count = 0L
        private set
    var delay = 0L
        private set
    var maximum = 0L
        private set

    fun add(duration: Long): Boolean {
        val excess = duration - SLOW_NS
        if (delay > Long.MAX_VALUE - excess) return false
        count++
        delay += excess
        maximum = maxOf(maximum, duration)
        return true
    }

    fun snapshot() = FrameRange(count, delay, maximum)
}

/** Counts the ordered FrameMetrics stream for one owner and surface on the frame callback thread. */
internal class NativeFrameWindow(
    private val observedFrom: Long,
    private val epochAtStart: Long,
) {
    private var start = observedFrom
    private var previousStart = -1L
    private var previousEnd = -1L
    private var reliable = true
    private var failed = false
    private var total = 0L
    private var slow = FrameRangeTally()
    private var frozen = FrameRangeTally()

    /** The returned window was closed by this frame. The frame itself belongs to its end-time window. */
    fun accept(frameStart: Long, duration: Long, dropped: Int, firstDraw: Boolean = false): CompletedFrameWindow? {
        if (failed) return null
        if (frameStart < 0 || duration <= 0 || dropped < 0 || frameStart > Long.MAX_VALUE - duration) {
            failed = true
            return null
        }
        val end = frameStart + duration
        if (end < observedFrom) return null // An older frame may still be delivered just after registration.
        // A long UI frame can finish after a later-starting render-thread animation frame.
        // Window attribution uses completion order. For equal ends keep distinct, ordered starts.
        if (end < previousEnd || (end == previousEnd && frameStart <= previousStart)) {
            // A previous or indistinguishable observation cannot prove exact counts.
            failed = true
            return null
        }
        previousStart = frameStart
        previousEnd = end
        val crossesOwnership = frameStart < observedFrom
        // First draws are exempt from jank, but still carry ordering and callback loss information.
        val lost = dropped != 0 || (!firstDraw && crossesOwnership && duration > SLOW_NS)
        if (lost) reliable = false

        var completed: CompletedFrameWindow? = null
        val elapsed = end - start
        if (elapsed >= PERIOD_NS) {
            if (reliable && total > 0) {
                completed = CompletedFrameWindow(
                    epochAtStart + (start - observedFrom) + PERIOD_NS, total, slow.snapshot(), frozen.snapshot(),
                )
            }
            // No empty windows while the app is idle. A gap can span several boundaries.
            start += elapsed / PERIOD_NS * PERIOD_NS
            reliable = !lost
            total = 0
            slow = FrameRangeTally()
            frozen = FrameRangeTally()
        }
        if (!firstDraw && !crossesOwnership && reliable) {
            total++
            when {
                duration > FROZEN_NS -> reliable = frozen.add(duration)
                duration > SLOW_NS -> reliable = slow.add(duration)
            }
        }
        return completed
    }
}

internal class CompletedFrameWindow(
    val timestamp: Long,
    val total: Long,
    val slow: FrameRange,
    val frozen: FrameRange,
) {
    // A completed window is immutable after it leaves its accumulator.
    val id: String = UUID.randomUUID().toString()

    fun emit(logger: Logger, session: String, view: String) {
        emitRange(logger, session, view, slow, true)
        emitRange(logger, session, view, frozen, false)
    }

    private fun emitRange(logger: Logger, session: String, view: String, range: FrameRange, isSlow: Boolean) {
        val record = logger.logRecordBuilder()
            .setEventName(if (range.count == 0L) "faro.jank.coverage" else "app.jank")
            .setTimestamp(timestamp, TimeUnit.NANOSECONDS)
            .setAttribute("session.id", session)
            .setAttribute("app.screen.name", view)
            .setAttribute("app.jank.frame_count", range.count)
            .setAttribute("app.jank.threshold", (if (isSlow) SLOW_NS else FROZEN_NS) / NS_PER_SECOND)
            .setAttribute("app.jank.period", PERIOD_NS / NS_PER_SECOND)
            .setAttribute("faro.jank.timing_source", "android.frame_metrics.total_duration")
            .setAttribute("faro.jank.contract_version", "1")
            .setAttribute("faro.jank.window_id", id)
            .setAttribute("faro.jank.total_frames", total)
            .setAttribute("faro.jank.delay", range.delay / NS_PER_SECOND)
        if (isSlow) record.setAttribute("faro.jank.threshold_max", FROZEN_NS / NS_PER_SECOND)
        if (range.count > 0) record.setAttribute("faro.jank.max_duration", range.maximum / NS_PER_SECOND)
        record.emit()
    }
}
