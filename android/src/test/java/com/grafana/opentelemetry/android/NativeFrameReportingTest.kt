package com.grafana.opentelemetry.android

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.opentelemetry.android.OpenTelemetryRum
import io.opentelemetry.android.session.Session
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.Clock
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.FrameMetricsBuilder

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class NativeFrameReportingTest {
    private val events = mutableListOf<LogRecordData>()
    private val listeners = mutableListOf<Window.OnFrameMetricsAvailableListener>()
    private val handlers = mutableListOf<Handler>()
    private val session = FrameSession()
    private lateinit var reporting: NativeFrameReporting
    private lateinit var logs: SdkLoggerProvider
    private lateinit var activity: Activity
    private lateinit var window: Window
    private var currentSession = "first"
    private lateinit var screen: String
    private var registrationTime = { System.nanoTime() }

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        activity = mockk<Activity>()
        window = mockk<Window>()
        val decor = mockk<View>(relaxed = true)
        every { activity.window } returns window
        every { window.decorView } returns decor
        every { decor.hasWindowFocus() } returns true
        every { decor.isHardwareAccelerated } returns true
        every { window.addOnFrameMetricsAvailableListener(any(), any<Handler>()) } answers {
            listeners.add(firstArg())
            handlers.add(secondArg())
            Unit
        }
        every { window.removeOnFrameMetricsAvailableListener(any()) } returns Unit
        screen = activity.javaClass.simpleName

        val exporter = object : LogRecordExporter {
            override fun export(records: Collection<LogRecordData>): CompletableResultCode {
                events.addAll(records)
                return CompletableResultCode.ofSuccess()
            }
            override fun flush() = CompletableResultCode.ofSuccess()
            override fun shutdown() = CompletableResultCode.ofSuccess()
        }
        logs = SdkLoggerProvider.builder().addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter)).build()
        val rum = mockk<OpenTelemetryRum>()
        every { rum.openTelemetry } returns OpenTelemetrySdk.builder().setLoggerProvider(logs).build()
        every { rum.clock } returns Clock.getDefault()
        every { rum.sessionProvider.getSessionId() } answers { currentSession }
        setSession(currentSession)
        reporting = NativeFrameReporting(app, rum, session, { registrationTime() }) { screen }
    }

    @After fun close() {
        reporting.close()
        logs.shutdown()
    }

    private fun setSession(id: String) {
        val next = mockk<Session>()
        every { next.id } returns id
        currentSession = id
        session.onSessionStarted(next, mockk())
    }

    private fun deliver(
        callback: Window.OnFrameMetricsAvailableListener,
        start: Long,
        duration: Long,
        drops: Int = 0,
        drainMain: Boolean = true,
        firstDraw: Boolean = false,
    ) {
        val metrics = mockk<FrameMetrics>()
        every { metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) } returns if (firstDraw) 1L else 0L
        every { metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) } returns start
        every { metrics.getMetric(FrameMetrics.TOTAL_DURATION) } returns duration
        callback.onFrameMetricsAvailable(window, metrics, drops)
        if (drainMain) shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `frame reports can be collected while the main looper is blocked`() {
        reporting.onActivityResumed(activity)
        assertNotSame(Looper.getMainLooper(), handlers.single().looper)
    }

    @Test fun `a fully owned frozen first draw counts exactly once`() {
        reporting.onActivityResumed(activity)
        val callback = listeners.single()
        val start = System.nanoTime()
        deliver(callback, start, 900_000_000, firstDraw = true)
        deliver(callback, start + 1_000_000_000, 8_000_000)
        deliver(callback, start + 31_000_000_000, 1)

        assertEquals(listOf("faro.jank.coverage", "app.jank"), events.map { it.eventName })
        assertEquals(listOf(0L, 1L), events.map { it.attributes.get(AttributeKey.longKey("app.jank.frame_count")) })
        assertTrue(events.all { it.attributes.get(AttributeKey.longKey("faro.jank.total_frames")) == 2L })
        assertEquals(0.9, events.last().attributes.get(AttributeKey.doubleKey("faro.jank.max_duration"))!!, 0.0)
        assertEquals(0.884, events.last().attributes.get(AttributeKey.doubleKey("faro.jank.delay"))!!, 0.0)
    }

    @Config(sdk = [26, 28, 30, 34])
    @Test fun `first draws after layout changes use the same duration thresholds`() {
        reporting.onActivityResumed(activity)
        val callback = listeners.single()
        val start = System.nanoTime()
        listOf(8L, 43L, 836L).forEachIndexed { index, ms ->
            val vsync = start + index * 1_000_000_000L
            val metrics = FrameMetricsBuilder()
                .setMetric(FrameMetrics.FIRST_DRAW_FRAME, 1L)
                .setMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP, vsync)
                .setMetric(FrameMetrics.VSYNC_TIMESTAMP, vsync)
                .setMetric(FrameMetrics.DRAW_DURATION, 2_000_000L)
                .setMetric(FrameMetrics.SYNC_DURATION, (ms - 2) * 1_000_000L)
                .build()
            assertEquals(1L, metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME))
            assertEquals(2_000_000L, metrics.getMetric(FrameMetrics.DRAW_DURATION))
            assertEquals(ms * 1_000_000L, metrics.getMetric(FrameMetrics.TOTAL_DURATION))
            callback.onFrameMetricsAvailable(window, metrics, 0)
        }
        deliver(callback, start + 31_000_000_000L, 1)
        assertEquals(listOf(1L, 1L), events.map { it.attributes.get(AttributeKey.longKey("app.jank.frame_count")) })
        assertTrue(events.all { it.attributes.get(AttributeKey.longKey("faro.jank.total_frames")) == 3L })
    }

    private fun startDelivery(metrics: FrameMetrics): FutureTask<Unit> {
        val callback = listeners.single()
        val delivery = FutureTask { callback.onFrameMetricsAvailable(window, metrics, 0) }
        val worker = Thread(delivery)
        val deadline = TimeSource.Monotonic.markNow() + 5.seconds
        worker.start()
        // Wait for actual contention rather than letting a delayed worker miss the race.
        while (worker.state != Thread.State.BLOCKED && !delivery.isDone && deadline.hasNotPassedNow()) {
            Thread.yield()
        }
        assertEquals("Callback did not wait for registration", Thread.State.BLOCKED, worker.state)
        return delivery
    }

    private fun deliverDuringPublication(whileWaiting: () -> Unit = {}): FrameMetrics {
        val metrics = mockk<FrameMetrics>()
        var sampled = 0L
        every { metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) } returns 1L
        every { metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) } answers { sampled + 1 }
        every { metrics.getMetric(FrameMetrics.TOTAL_DURATION) } returns 43_000_000L
        lateinit var delivery: FutureTask<Unit>
        registrationTime = {
            sampled = System.nanoTime()
            delivery = startDelivery(metrics)
            whileWaiting()
            sampled
        }
        reporting.onActivityResumed(activity)
        delivery.get(5, TimeUnit.SECONDS)
        return metrics
    }

    @Test fun `a first draw delivered between sampling and publishing the start counts once`() {
        deliverDuringPublication()
        val callback = listeners.single()
        val start = System.nanoTime()
        deliver(callback, start + 1_000_000_000, 8_000_000)
        deliver(callback, start + 31_000_000_000, 1)
        assertEquals(listOf(1L, 0L), events.map { it.attributes.get(AttributeKey.longKey("app.jank.frame_count")) })
        assertTrue(events.all { it.attributes.get(AttributeKey.longKey("faro.jank.total_frames")) == 2L })
    }

    @Test fun `a listener detached during publication ignores the waiting callback`() {
        val metrics = deliverDuringPublication { reporting.onActivityPaused(activity) }
        verify(exactly = 0) { metrics.getMetric(any()) }
        verify(exactly = 1) { window.removeOnFrameMetricsAvailableListener(listeners.single()) }
    }

    private fun deliverDuringRegistration(endOffset: Long, fail: Boolean = false): FrameMetrics {
        val cutoff = System.nanoTime() + 1_000_000_000L
        registrationTime = { cutoff }
        val metrics = mockk<FrameMetrics>()
        every { metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) } returns cutoff + endOffset - 900_000_000L
        every { metrics.getMetric(FrameMetrics.TOTAL_DURATION) } returns 900_000_000L
        lateinit var delivery: FutureTask<Unit>
        every { window.addOnFrameMetricsAvailableListener(any(), any<Handler>()) } answers {
            listeners.add(firstArg())
            delivery = startDelivery(metrics)
            if (fail) throw IllegalStateException("Window detached during registration")
        }
        reporting.onActivityResumed(activity)
        delivery.get(5, TimeUnit.SECONDS)
        deliver(listeners.single(), cutoff + 1_000_000_000L, 8_000_000)
        deliver(listeners.single(), cutoff + 31_000_000_000L, 1)
        return metrics
    }

    @Test fun `a callback during registration ending at the cutoff prevents a false healthy window`() {
        deliverDuringRegistration(endOffset = 0)
        assertTrue("Unexpected coverage: ${events.map { it.eventName }}", events.isEmpty())
    }

    @Test fun `a callback during registration ending before the cutoff is checked but excluded`() {
        val metrics = deliverDuringRegistration(endOffset = -1)
        verify(exactly = 1) { metrics.getMetric(FrameMetrics.TOTAL_DURATION) }
        assertEquals(listOf("faro.jank.coverage", "faro.jank.coverage"), events.map { it.eventName })
        assertTrue(events.all { it.attributes.get(AttributeKey.longKey("faro.jank.total_frames")) == 1L })
    }

    @Test fun `failed registration releases the waiting callback without reading its metrics`() {
        val metrics = deliverDuringRegistration(endOffset = 0, fail = true)
        verify(exactly = 0) { metrics.getMetric(any()) }
        verify(exactly = 1) { window.removeOnFrameMetricsAvailableListener(listeners.single()) }
        assertTrue(events.isEmpty())
    }

    @Test fun `failed registration cannot clear a replacement installed after focus returns`() {
        val focus = slot<ViewTreeObserver.OnWindowFocusChangeListener>()
        val tree = window.decorView.viewTreeObserver
        every { tree.addOnWindowFocusChangeListener(capture(focus)) } returns Unit
        every { window.addOnFrameMetricsAvailableListener(any(), any<Handler>()) } answers {
            listeners.add(firstArg())
            if (listeners.size == 1) {
                focus.captured.onWindowFocusChanged(false)
                focus.captured.onWindowFocusChanged(true)
                throw IllegalStateException("Original registration failed")
            }
        }
        reporting.onActivityResumed(activity)
        assertEquals(2, listeners.size)
        val start = System.nanoTime()
        deliver(listeners.last(), start, 43_000_000)
        deliver(listeners.last(), start + 31_000_000_000, 1)
        assertEquals(listOf("app.jank", "faro.jank.coverage"), events.map { it.eventName })
    }

    @Test fun `pause during registration cannot revive a detached listener`() {
        every { window.addOnFrameMetricsAvailableListener(any(), any<Handler>()) } answers {
            listeners.add(firstArg())
            reporting.onActivityPaused(activity)
        }
        reporting.onActivityResumed(activity)
        val callback = listeners.single()
        val start = System.nanoTime()
        deliver(callback, start, 20_000_000)
        deliver(callback, start + 31_000_000_000, 1)
        assertTrue(events.isEmpty())
        verify(exactly = 1) { window.removeOnFrameMetricsAvailableListener(callback) }
    }

    @Test fun `an in-flight draw during listener installation cannot certify the new screen`() {
        var beforeInstall = 0L
        registrationTime = { beforeInstall + 1 }
        every { window.addOnFrameMetricsAvailableListener(any(), any<Handler>()) } answers {
            beforeInstall = System.nanoTime()
            listeners.add(firstArg())
        }
        reporting.onActivityResumed(activity)
        val callback = listeners.single()
        deliver(callback, beforeInstall, 900_000_000, firstDraw = true)
        deliver(callback, beforeInstall + 1_000_000_000, 1)
        deliver(callback, beforeInstall + 31_000_000_000, 1)
        assertTrue(events.isEmpty())
    }

    @Test fun `a duplicate first draw cannot certify the period`() {
        reporting.onActivityResumed(activity)
        val start = System.nanoTime()
        val callback = listeners.single()
        repeat(2) { deliver(callback, start, 20_000_000, firstDraw = true) }
        deliver(callback, start + 1_000_000_000, 1)
        deliver(callback, start + 31_000_000_000, 1)
        assertTrue(events.isEmpty())
    }

    @Test fun `a drop on a flagged boundary suppresses both periods and recovers`() {
        reporting.onActivityResumed(activity)
        val start = System.nanoTime()
        val callback = listeners.single()
        deliver(callback, start, 8_000_000)
        deliver(callback, start + 31_000_000_000, 8_000_000, drops = 1, firstDraw = true)
        deliver(callback, start + 32_000_000_000, 8_000_000)
        deliver(callback, start + 61_000_000_000, 16_000_001)
        assertTrue(events.isEmpty())
        deliver(callback, start + 91_000_000_000, 1)
        assertEquals(listOf("app.jank", "faro.jank.coverage"), events.map { it.eventName })
    }

    @Test fun `screen first confirmed at delivery cannot claim earlier draws`() {
        screen = "Previous"
        reporting.onActivityResumed(activity)
        val callback = listeners.single()
        val start = System.nanoTime()
        android.os.SystemClock.sleep(2)
        screen = activity.javaClass.simpleName
        deliver(callback, start, 900_000_000, firstDraw = true)
        deliver(callback, start + 1_000_000_000, 8_000_000)
        deliver(callback, start + 31_000_000_000, 1)
        assertTrue(events.isEmpty())
    }

    @Test fun `a screen mismatch invalidates a queued pair even after the name returns`() {
        reporting.onActivityResumed(activity)
        val callback = listeners.single()
        val start = System.nanoTime()
        deliver(callback, start, 20_000_000)
        deliver(callback, start + 31_000_000_000, 1, drainMain = false)
        screen = "Other"
        deliver(callback, start + 32_000_000_000, 1, drainMain = false)
        screen = activity.javaClass.simpleName
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.isEmpty())
    }

    @Test fun `first draw across session change cannot produce a healthy window`() {
        reporting.onActivityResumed(activity)
        val callback = listeners.single()
        setSession("second")
        val start = session.owner!!.since
        deliver(callback, start - 1, 900_000_000, firstDraw = true)
        deliver(callback, start + 1_000_000_000, 1)
        deliver(callback, start + 31_000_000_000, 1)
        assertTrue(events.isEmpty())
        deliver(callback, start + 61_000_000_000, 1)
        assertEquals(2, events.size)
        assertTrue(events.all { it.attributes.get(AttributeKey.stringKey("session.id")) == "second" })
    }

    @Test fun `a fragment host reports activity frames and starts fresh after a fragment leaves`() {
        Robolectric.buildActivity(FragmentActivity::class.java).setup().use { controller ->
            val manager = controller.get().supportFragmentManager
            val host = mockk<FragmentActivity>()
            every { host.window } returns window
            every { host.supportFragmentManager } returns manager
            screen = host.javaClass.simpleName
            val initial = Fragment()
            manager.beginTransaction().add(initial, "initial").commitNow()
            reporting.onActivityResumed(host)
            assertTrue(listeners.isEmpty())
            manager.beginTransaction().remove(initial).commitNow()
            val old = listeners.single()
            val start = System.nanoTime()
            deliver(old, start, 900_000_000)
            deliver(old, start + 31_000_000_000, 1, drainMain = false)

            // A round trip between callbacks must invalidate the queued pair even if the name matches.
            val fragment = Fragment()
            manager.beginTransaction().add(fragment, "detail").commitNow()
            verify { window.removeOnFrameMetricsAvailableListener(old) }
            assertEquals(1, listeners.size)
            manager.beginTransaction().remove(fragment).commitNow()
            assertEquals(2, listeners.size)
            val current = listeners.last()
            val resumed = System.nanoTime()
            deliver(old, resumed, 900_000_000, drops = 1, firstDraw = true)
            assertTrue(events.isEmpty())
            deliver(current, resumed, 20_000_000)
            deliver(current, resumed + 31_000_000_000, 1)
            assertEquals(listOf("app.jank", "faro.jank.coverage"), events.map { it.eventName })
            assertEquals(screen, events.first().attributes.get(AttributeKey.stringKey("app.screen.name")))
            reporting.onActivityPaused(host)
        }
    }

    @Test fun `a postponed fragment replacement cannot report a window under the activity name`() {
        Robolectric.buildActivity(FragmentActivity::class.java).setup().use { controller ->
            val manager = controller.get().supportFragmentManager
            val host = mockk<FragmentActivity>()
            every { host.window } returns window
            every { host.supportFragmentManager } returns manager
            screen = host.javaClass.simpleName
            reporting.onActivityResumed(host)
            val original = listeners.single()
            val outgoing = Fragment(android.R.layout.simple_list_item_1)
            manager.beginTransaction().add(android.R.id.content, outgoing).commitNow()
            assertTrue(outgoing.isResumed)
            verify { window.removeOnFrameMetricsAvailableListener(original) }

            val incoming = Fragment(android.R.layout.simple_list_item_1)
            incoming.postponeEnterTransition()
            manager.beginTransaction().setReorderingAllowed(true)
                .replace(android.R.id.content, incoming).commitNow()
            assertFalse(outgoing.isResumed)
            assertFalse(incoming.isResumed)
            assertNotNull(incoming.view)
            // Upstream can report the activity name throughout the postponed transition.
            val postponed = System.nanoTime()
            deliver(listeners.last(), postponed, 20_000_000)
            deliver(listeners.last(), postponed + 31_000_000_000, 1)
            assertFalse(incoming.isResumed)
            assertTrue(events.isEmpty())
            assertSame(original, listeners.single())

            // A fresh observer must also recognize views that already exist.
            reporting.onActivityPaused(host)
            reporting.onActivityResumed(host)
            assertSame(original, listeners.single())

            incoming.startPostponedEnterTransition()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(incoming.isResumed)
            manager.beginTransaction().remove(incoming).commitNow()
            val current = listeners.last()
            assertNotSame(original, current)
            val start = System.nanoTime()
            deliver(current, start, 20_000_000)
            deliver(current, start + 31_000_000_000, 1)
            assertEquals(listOf("app.jank", "faro.jank.coverage"), events.map { it.eventName })
            reporting.onActivityPaused(host)
        }
    }

    @Test fun `completed windows queued before pause or session rotation are not exported`() {
        reporting.onActivityResumed(activity)
        fun queueWindow() {
            val start = System.nanoTime()
            val callback = listeners.last()
            val handler = handlers.last()
            handler.post {
                deliver(callback, start, 20_000_000, drainMain = false)
                deliver(callback, start + 31_000_000_000, 1, drainMain = false)
            }
            shadowOf(handler.looper).idle()
            assertTrue(events.isEmpty())
        }

        queueWindow()
        reporting.onActivityPaused(activity)
        reporting.onActivityResumed(activity)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.isEmpty())
        queueWindow()
        setSession("next")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.isEmpty())
        val thread = handlers.last().looper.thread
        reporting.close()
        thread.join(3_000)
        assertFalse("Frame delivery thread survived shutdown", thread.isAlive)
    }

    @Test fun `late callback after pause or shutdown cannot contaminate the new registration`() {
        reporting.onActivityResumed(activity)
        val old = listeners.single()
        reporting.onActivityPaused(activity)
        reporting.onActivityResumed(activity)
        val current = listeners.last()
        assertNotSame(old, current)
        val start = System.nanoTime()
        deliver(current, start, 16_000_001)
        deliver(old, start + 300_000_000, 900_000_000, 9)
        deliver(current, start + 31_000_000_000, 1)
        assertEquals(listOf("app.jank", "faro.jank.coverage"), events.map { it.eventName })
        val slow = events.first().attributes
        val frozen = events.last().attributes
        assertEquals(1L, slow.get(AttributeKey.longKey("app.jank.frame_count")))
        assertEquals(0L, frozen.get(AttributeKey.longKey("app.jank.frame_count")))
        assertEquals(1L, frozen.get(AttributeKey.longKey("faro.jank.total_frames")))
        assertEquals(0.000000001, slow.get(AttributeKey.doubleKey("faro.jank.delay"))!!, 0.0)
        assertEquals(0.016000001, slow.get(AttributeKey.doubleKey("faro.jank.max_duration"))!!, 0.0)
        assertNull(frozen.get(AttributeKey.doubleKey("faro.jank.max_duration")))
        assertEquals(0.7, slow.get(AttributeKey.doubleKey("faro.jank.threshold_max"))!!, 0.0)
        assertNull(frozen.get(AttributeKey.doubleKey("faro.jank.threshold_max")))
        assertEquals(events.first().timestampEpochNanos, events.last().timestampEpochNanos)
        assertEquals(screen, slow.get(AttributeKey.stringKey("app.screen.name")))
        assertEquals("first", slow.get(AttributeKey.stringKey("session.id")))
        assertEquals(slow.get(AttributeKey.stringKey("faro.jank.window_id")),
            frozen.get(AttributeKey.stringKey("faro.jank.window_id")))
        reporting.close()
        deliver(current, start + 65_000_000_000, 900_000_000)
        assertEquals(2, events.size)
    }

    @Test fun `session rotation and unavailable screen abandon pending counts`() {
        reporting.onActivityResumed(activity)
        val current = listeners.single()
        deliver(current, System.nanoTime(), 900_000_000)
        setSession("next")
        val rotatedStart = System.nanoTime()
        deliver(current, rotatedStart, 1)
        screen = "unknown"
        deliver(current, rotatedStart + 31_000_000_000, 1)
        assertTrue(events.isEmpty())

        // The first callback for the recovered screen can carry a frame that already ended.
        val delayedEnd = System.nanoTime() - 1
        screen = activity.javaClass.simpleName
        deliver(current, delayedEnd - 900_000_000, 900_000_000)
        assertTrue(events.isEmpty())

        val recoveredStart = System.nanoTime()
        deliver(current, recoveredStart, 1)
        deliver(current, recoveredStart + 31_000_000_000, 1)
        assertEquals(2, events.size)
        assertTrue(events.all { it.eventName == "faro.jank.coverage" })
        assertTrue(events.all { it.attributes.get(AttributeKey.stringKey("session.id")) == "next" })
        assertTrue(events.all { it.attributes.get(AttributeKey.longKey("faro.jank.total_frames")) == 1L })
    }
}
