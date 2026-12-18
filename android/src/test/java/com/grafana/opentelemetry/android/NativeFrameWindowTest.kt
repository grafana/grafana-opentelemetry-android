package com.grafana.opentelemetry.android

import org.junit.Assert.*
import org.junit.Test

class NativeFrameWindowTest {
    private val start = 10_000_000_000L
    private val period = 30_000_000_000L
    private val epoch = 1_790_000_000_000_000_000L

    @Test fun `classifies raw nanoseconds once and assigns the boundary frame to its next window`() {
        val source = NativeFrameWindow(start, epoch)
        var time = start
        for (duration in listOf(16_000_000L, 16_000_001L, 700_000_000L, 700_000_001L, 850_000_000L)) {
            assertNull(source.accept(time, duration, 0))
            time += duration
        }
        val result = source.accept(start + period - 1, 1, 0)!!
        assertEquals(epoch + period, result.timestamp)
        assertEquals(5L, result.total)
        assertEquals(2L, result.slow.count)
        assertEquals(684_000_001L, result.slow.delay)
        assertEquals(700_000_000L, result.slow.maximum)
        assertEquals(2L, result.frozen.count)
        assertEquals(1_518_000_001L, result.frozen.delay)
        assertEquals(850_000_000L, result.frozen.maximum)
        val next = source.accept(start + period * 2, 1, 0)!!
        assertEquals(1L, next.total)
        assertEquals(0L, next.slow.count)
        assertEquals(0L, next.frozen.count)
        assertNotEquals(result.id, next.id)
    }

    @Test fun `a slow first draw crossing observation start invalidates the window`() {
        val source = NativeFrameWindow(start, epoch)
        source.accept(start - 1, 900_000_000, 0)
        source.accept(start + 1_000_000_000, 8_000_000, 0)
        assertNull(source.accept(start + period, 1, 0))
        assertEquals(1L, source.accept(start + 2 * period, 1, 0)!!.total)
    }

    @Test fun `a frame ending at the cut belongs only to the next period`() {
        val source = NativeFrameWindow(start, epoch)
        source.accept(start, 20_000_000, 0)
        val first = source.accept(start + period - 20_000_000, 20_000_000, 0)!!
        assertEquals(1L, first.slow.count)
        val second = source.accept(start + 2 * period, 1, 0)!!
        assertEquals(1L, second.total)
        assertEquals(1L, second.slow.count)
    }

    @Test fun `drops on the first frame in a new period invalidate both sides`() {
        val source = NativeFrameWindow(start, epoch)
        source.accept(start, 1, 0)
        assertNull(source.accept(start + period, 1, 1))
        source.accept(start + period + 2, 1, 0)
        assertNull(source.accept(start + 2 * period, 1, 0))
        assertEquals(1L, source.accept(start + 3 * period, 1, 0)!!.total)
    }

    @Test fun `overlapping UI and render thread frames count by completion time`() {
        val source = NativeFrameWindow(start, epoch)
        source.accept(start + 890_000_000, 8_000_000, 0)
        // Android reports this long UI frame after a later-starting render thread frame.
        source.accept(start + 1_000_000, 905_000_000, 0)
        source.accept(start + period - 8_000_000, 7_000_000, 0)
        val first = source.accept(start + period - 20_000_000, 21_000_000, 0)!!
        assertEquals(3L, first.total)
        assertEquals(1L, first.frozen.count)
        assertEquals(0L, first.slow.count)
        val second = source.accept(start + 2 * period, 1, 0)!!
        assertEquals(1L, second.total)
        assertEquals(1L, second.slow.count)
    }

    @Test fun `a reported gap straddling a boundary invalidates both windows then recovers`() {
        val source = NativeFrameWindow(start, epoch)
        source.accept(start, 1, 0)
        assertNull(source.accept(start + period, 1, 122))
        source.accept(start + period + 3, 1, 0)
        assertNull(source.accept(start + 2 * period, 1, 0))
        val clean = source.accept(start + 3 * period, 1, 0)!!
        assertEquals(1L, clean.total)
        assertEquals(0L, clean.frozen.count)
    }

    @Test fun `a short frame already in progress is excluded from the eligible frame total`() {
        for (duration in listOf(15_999_999L, 16_000_000L)) {
            val source = NativeFrameWindow(start, epoch)
            source.accept(start - 1, duration, 0)
            source.accept(start + 16_000_000, 16_000_000, 0)
            source.accept(start + 32_000_000, 16_000_001, 0)

            val first = source.accept(start + period, 1, 0)!!
            assertEquals(2L, first.total)
            assertEquals(1L, first.slow.count)
            assertEquals(0L, first.frozen.count)

            val next = source.accept(start + 2 * period, 1, 0)!!
            assertEquals(1L, next.total)
            assertEquals(0L, next.slow.count)
            assertEquals(0L, next.frozen.count)
        }
    }

    @Test fun `a slow frame already in progress invalidates the overlapping window`() {
        val source = NativeFrameWindow(start, epoch)
        assertNull(source.accept(start - 1, 16_000_001, 0))
        source.accept(start + 16_000_000, 16_000_000, 0)
        assertNull(source.accept(start + period, 1, 0))

        val next = source.accept(start + 2 * period, 1, 0)!!
        assertEquals(1L, next.total)
        assertEquals(0L, next.slow.count)
        assertEquals(0L, next.frozen.count)
    }

    @Test fun `idle periods emit only the last window that had eligible frames`() {
        val source = NativeFrameWindow(start, epoch)
        source.accept(start + period, 1, 0)
        val lastObserved = source.accept(start + 10 * period, 1, 0)!!
        assertEquals(epoch + 2 * period, lastObserved.timestamp)
        assertEquals(1L, lastObserved.total)
        assertNull(NativeFrameWindow(start, epoch).accept(start + 10 * period, 1, 0))
    }

    @Test fun `invalid and out-of-order observations cannot complete a later window`() {
        for (bad in listOf(Triple(start + 2, 8L, 0), Triple(start + 1, 3L, 0), Triple(start + 5, 0L, 0),
            Triple(start + 5, 2L, -1), Triple(Long.MAX_VALUE, 1L, 0))) {
            val source = NativeFrameWindow(start, epoch)
            source.accept(start + 2, 8, 0)
            assertNull(source.accept(bad.first, bad.second, bad.third))
            assertNull(source.accept(start + period, 1, 0))
        }
    }
}
